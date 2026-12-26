package dev.lume.launcher.ui

import android.content.Context
import android.graphics.Color
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Fundo "Aurora", portado do React Bits (Backgrounds/Aurora, MIT + Commons Clause, uso pessoal).
 * Shader original de David Haz, adaptado para GLES 3 nativo: fundo opaco, sem ponteiro,
 * 3 paradas de cor derivadas do app em foco e troca de cor em 400 ms.
 * Renderiza em 320×180 com 1 camada e a 24 fps para caber no Fire TV.
 */
class AuroraView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : GLSurfaceView(context, attrs), Choreographer.FrameCallback {

    /** Chamado na thread principal se o driver recusar o shader; a Activity troca pelo fundo simples. */
    var onFailure: (() -> Unit)? = null

    private val renderer = AuroraRenderer { post { onFailure?.invoke() } }
    private var running = false
    private var lastFrame = 0L

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        // Degradê suave: 320×180 ampliado pelo compositor fica igual e custa 1/36 dos pixels de 1080p.
        holder.setFixedSize(320, 180)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        // Solta o contexto GL quando outro app está na tela: a GPU fica livre para o vídeo.
        preserveEGLContextOnPause = false
    }

    /** Muda a cor da aurora para a cor do app (cruza em 400 ms). */
    fun setColor(color: Int) {
        val target = stopsFor(color)
        queueEvent { renderer.retarget(target, if (Motion.enabled()) Motion.COLOR else 0L) }
        requestRender()
    }

    private var artKey: String? = null

    /**
     * Arte do app em foco, desfocada, no alto à direita ("top shelf"). Vai para o shader como
     * textura de 10×6: o filtro bilinear da GPU faz o desfoque e o crossfade é um uniform.
     * Desenhar isso com views (camada de 1240×660 px) levou a 70% de quadros atrasados.
     */
    fun setArt(key: String, art: android.graphics.Bitmap?) {
        if (key == artKey) return
        artKey = key
        val small = art?.let {
            android.graphics.Bitmap.createScaledBitmap(it, 10, 6, true)
                .copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        }
        queueEvent { renderer.setArt(small, if (Motion.enabled()) Motion.COLOR else 0L) }
        requestRender()
    }

    fun start() {
        onResume()
        running = true
        lastFrame = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        onPause()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        // 24 fps: a aurora é lenta e isso poupa a GPU do Stick para o foco dos cartões.
        if (frameTimeNanos - lastFrame >= 40_000_000L) {
            lastFrame = frameTimeNanos
            renderer.animate = Motion.enabled()
            requestRender()
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    private class AuroraRenderer(private val fail: () -> Unit) : Renderer {
        private var program = 0
        private var vbo = 0
        private var width = 1
        private var height = 1
        private var failed = false
        // Começa a contar no primeiro quadro, para a entrada de 2,4 s aparecer inteira.
        private var start = 0L
        @Volatile var animate = true
        private var frozenTime = 0f

        private var from = stopsFor(Color.parseColor("#00E5FF"))
        private var to = from
        private var mixStart = 0L
        private var mixDuration = 0L

        private var uResolution = 0
        private var uTime = 0
        private var uStops = 0
        private var uStopCount = 0
        private var uReveal = 0
        private var uBase = 0
        private var uArtMix = 0
        private var uHas0 = 0
        private var uHas1 = 0

        // Duas texturas de arte: [front] é a visível; a nova entra em 1 - front e cruza.
        private val artTex = IntArray(2)
        private val artBmp = arrayOfNulls<android.graphics.Bitmap>(2)
        private var front = 0
        private var artStart = 0L
        private var artDuration = 0L

        fun setArt(bmp: android.graphics.Bitmap?, durationMs: Long) {
            val back = 1 - front
            artBmp[back] = bmp
            if (artTex[0] != 0) upload(back)
            // Começa a cruzar da arte atual para a nova.
            front = back
            artStart = SystemClock.uptimeMillis()
            artDuration = durationMs
        }

        private fun upload(slot: Int) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, artTex[slot])
            val bmp = artBmp[slot] ?: return
            android.opengl.GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        }

        /** 0 = só a arte antiga, 1 = só a nova (a de [front]). */
        private fun artMix(): Float {
            if (artDuration <= 0L) return 1f
            val t = ((SystemClock.uptimeMillis() - artStart).toFloat() / artDuration).coerceIn(0f, 1f)
            return Motion.SMOOTH_OUT.getInterpolation(t)
        }

        fun retarget(target: FloatArray, durationMs: Long) {
            from = current()
            to = target
            mixStart = SystemClock.uptimeMillis()
            mixDuration = durationMs
        }

        private fun current(): FloatArray {
            if (mixDuration <= 0L) return to
            val t = ((SystemClock.uptimeMillis() - mixStart).toFloat() / mixDuration).coerceIn(0f, 1f)
            val e = Motion.SMOOTH_OUT.getInterpolation(t)
            return FloatArray(from.size) { i -> from[i] + (to[i] - from[i]) * e }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            program = runCatching { link(VERTEX, FRAGMENT) }.getOrElse {
                failed = true
                fail()
                return
            }
            GLES30.glUseProgram(program)
            val quad = floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)
            val buf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().put(quad).also { it.position(0) }
            val ids = IntArray(1)
            GLES30.glGenBuffers(1, ids, 0)
            vbo = ids[0]
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, buf, GLES30.GL_STATIC_DRAW)
            val loc = GLES30.glGetAttribLocation(program, "aPosition")
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, 2, GLES30.GL_FLOAT, false, 0, 0)

            uResolution = GLES30.glGetUniformLocation(program, "uResolution")
            uTime = GLES30.glGetUniformLocation(program, "uTime")
            uStops = GLES30.glGetUniformLocation(program, "uStops")
            uStopCount = GLES30.glGetUniformLocation(program, "uStopCount")
            uReveal = GLES30.glGetUniformLocation(program, "uReveal")
            uBase = GLES30.glGetUniformLocation(program, "uBase")
            // Parâmetros padrão do componente: amplitude 1, blend 0.5, height 0.45, scale 1, glow 0.6.
            set1("uAmplitude", 1f); set1("uBlend", 0.5f); set1("uHeight", 0.45f)
            set1("uScale", 1f); set1("uGlow", 0.6f); set1("uBrightness", 0.6f)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLayers"), 1)
            GLES30.glUniform3f(uBase, 10f / 255f, 10f / 255f, 13f / 255f)

            uArtMix = GLES30.glGetUniformLocation(program, "uArtMix")
            uHas0 = GLES30.glGetUniformLocation(program, "uHas0")
            uHas1 = GLES30.glGetUniformLocation(program, "uHas1")
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uArt0"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uArt1"), 1)
            // Contexto novo (o GL é solto fora da tela): recria texturas e reenvia a arte guardada.
            GLES30.glGenTextures(2, artTex, 0)
            for (slot in 0..1) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, artTex[slot])
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                upload(slot)
            }
        }

        private fun set1(name: String, v: Float) =
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, name), v)

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            width = w; height = h
            GLES30.glViewport(0, 0, w, h)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (failed) return
            if (start == 0L) start = SystemClock.uptimeMillis()
            val seconds = (SystemClock.uptimeMillis() - start) / 1000f
            if (animate) frozenTime = seconds
            GLES30.glUseProgram(program)
            GLES30.glUniform2f(uResolution, width.toFloat(), height.toFloat())
            GLES30.glUniform1f(uTime, frozenTime)
            // Entrada da aurora (INTRO_SECONDS = 2.4 no componente original).
            val reveal = if (animate) (seconds / 2.4f).coerceIn(0f, 1f) else 1f
            GLES30.glUniform1f(uReveal, reveal * reveal * (3f - 2f * reveal))
            GLES30.glUniform3fv(uStops, 3, current(), 0)
            GLES30.glUniform1i(uStopCount, 3)
            // Unidade 0 = arte antiga, unidade 1 = arte nova (front).
            val old = 1 - front
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, artTex[old])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, artTex[front])
            GLES30.glUniform1f(uHas0, if (artBmp[old] != null) 1f else 0f)
            GLES30.glUniform1f(uHas1, if (artBmp[front] != null) 1f else 0f)
            GLES30.glUniform1f(uArtMix, artMix())
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }

        private fun link(vs: String, fs: String): Int {
            fun compile(type: Int, src: String): Int {
                val s = GLES30.glCreateShader(type)
                GLES30.glShaderSource(s, src)
                GLES30.glCompileShader(s)
                val ok = IntArray(1)
                GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { GLES30.glGetShaderInfoLog(s) }
                return s
            }
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(p)
            val linked = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, linked, 0)
            check(linked[0] != 0) { GLES30.glGetProgramInfoLog(p) }
            return p
        }
    }

    companion object {
        /** Três paradas OKLCH: tom mais escuro e deslocado, a cor do app, tom mais claro e deslocado. */
        fun stopsFor(color: Int): FloatArray {
            val (l, c, h) = toOklch(color)
            val chroma = c.coerceAtLeast(0.06f)
            return floatArrayOf(
                (l * 0.75f).coerceIn(0.25f, 0.8f), chroma, h - 0.45f,
                l.coerceIn(0.45f, 0.85f), chroma, h,
                (l * 1.05f).coerceIn(0.5f, 0.9f), chroma * 0.8f, h + 0.45f,
            )
        }

        /** Mesma conversão do `toOklch` do componente original. */
        fun toOklch(color: Int): Triple<Float, Float, Float> {
            fun lin(v: Int): Double {
                val c = v / 255.0
                return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            val r = lin(Color.red(color)); val g = lin(Color.green(color)); val b = lin(Color.blue(color))
            val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
            val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
            val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
            val L = 0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s
            val A = 1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s
            val B = 0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s
            return Triple(L.toFloat(), hypot(A, B).toFloat(), atan2(B, A).toFloat())
        }

        private const val VERTEX = """#version 300 es
in vec2 aPosition;
void main() { gl_Position = vec4(aPosition, 0.0, 1.0); }"""

        // Fragment shader do React Bits Aurora; mudanças: sem ponteiro/light mode/flip,
        // saída opaca sobre uBase (o fundo preto do Lume).
        private const val FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
uniform vec2 uResolution;
uniform float uTime;
uniform vec3 uStops[3];
uniform int uStopCount;
uniform float uAmplitude;
uniform float uBlend;
uniform float uHeight;
uniform float uScale;
uniform float uGlow;
uniform float uBrightness;
uniform int uLayers;
uniform float uReveal;
uniform vec3 uBase;
uniform sampler2D uArt0;
uniform sampler2D uArt1;
uniform float uHas0;
uniform float uHas1;
uniform float uArtMix;
out vec4 outColor;
vec3 permute(vec3 x) { return mod(((x * 34.0) + 1.0) * x, 289.0); }
float snoise(vec2 v) {
  const vec4 C = vec4(0.211324865405187, 0.366025403784439, -0.577350269189626, 0.024390243902439);
  vec2 i = floor(v + dot(v, C.yy));
  vec2 x0 = v - i + dot(i, C.xx);
  vec2 i1 = (x0.x > x0.y) ? vec2(1.0, 0.0) : vec2(0.0, 1.0);
  vec4 x12 = x0.xyxy + C.xxzz;
  x12.xy -= i1;
  i = mod(i, 289.0);
  vec3 p = permute(permute(i.y + vec3(0.0, i1.y, 1.0)) + i.x + vec3(0.0, i1.x, 1.0));
  vec3 m = max(0.5 - vec3(dot(x0, x0), dot(x12.xy, x12.xy), dot(x12.zw, x12.zw)), 0.0);
  m = m * m;
  m = m * m;
  vec3 x = 2.0 * fract(p * C.www) - 1.0;
  vec3 h = abs(x) - 0.5;
  vec3 ox = floor(x + 0.5);
  vec3 a0 = x - ox;
  m *= 1.79284291400159 - 0.85373472095314 * (a0 * a0 + h * h);
  vec3 g;
  g.x = a0.x * x0.x + h.x * x0.y;
  g.yz = a0.yz * x12.xz + h.yz * x12.yw;
  return 130.0 * dot(m, g);
}
float smootherstep(float edge0, float edge1, float x) {
  float t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0);
  return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
}
vec3 oklabToLinear(vec3 c) {
  float l = c.x + 0.3963377774 * c.y + 0.2158037573 * c.z;
  float m = c.x - 0.1055613458 * c.y - 0.0638541728 * c.z;
  float s = c.x - 0.0894841775 * c.y - 1.2914855480 * c.z;
  l = l * l * l; m = m * m * m; s = s * s * s;
  return vec3(
    4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
    -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
    -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s);
}
vec3 toSrgb(vec3 c) {
  c = clamp(c, 0.0, 1.0);
  return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}
vec3 ramp(float t) {
  float x = clamp(t, 0.0, 1.0) * float(uStopCount - 1);
  int i = int(min(floor(x), float(uStopCount - 2)));
  float f = x - float(i);
  f = f * f * (3.0 - 2.0 * f);
  vec3 lch = mix(uStops[i], uStops[i + 1], f);
  return toSrgb(oklabToLinear(vec3(lch.x, lch.y * cos(lch.z), lch.y * sin(lch.z))));
}
float hash(vec2 p) {
  p = fract(p * vec2(123.34, 456.21));
  p += dot(p, p + 45.32);
  return fract(p.x * p.y);
}
void main() {
  vec2 frag = gl_FragCoord.xy;
  float y = 1.0 - frag.y / uResolution.y;
  float u = frag.x / uResolution.x;
  float X = (frag.x - uResolution.x * 0.5) / uResolution.y;
  float t = uTime;
  vec3 glow = vec3(0.0);
  float cover = 0.0;
  for (int k = 0; k < 3; k++) {
    if (k >= uLayers) break;
    float layer = float(k);
    float seed = layer * 13.7;
    float pace = t * (1.0 - layer * 0.18);
    float warp = snoise(vec2(X * 0.45 * uScale + pace * 0.02 + seed, pace * 0.05 + seed));
    float wave = snoise(vec2(X * 0.75 * uScale + warp * 0.35 - pace * 0.03 + seed, pace * 0.07 - seed)) * 0.72
      + snoise(vec2(X * 1.6 * uScale + warp * 0.5 + pace * 0.04 - seed, pace * 0.1 + seed * 0.5)) * 0.28;
    float hem = uHeight + layer * 0.07 + wave * 0.15 * uAmplitude;
    hem = mix(-0.25, hem, uReveal);
    float soft = (0.04 + uBlend * 0.16) * (1.0 + layer * 0.9);
    float rise = hem - y;
    float low = -soft - uGlow * 0.14;
    float high = 0.26 + soft * 0.6;
    float body = pow(smootherstep(low, high, rise), 1.5 + uGlow * 0.6);
    float lobes = 0.86 + 0.14 * snoise(vec2(X * 0.9 * uScale - pace * 0.025 + seed, y * 0.3 + pace * 0.04));
    float alpha = clamp(body * lobes * (layer < 0.5 ? 1.0 : 0.32 / layer), 0.0, 1.0);
    vec3 tint = ramp(u + 0.05 * sin(pace * 0.08 + layer * 2.3) + layer * 0.1 + max(rise, 0.0) * 0.05);
    glow = 1.0 - (1.0 - glow) * (1.0 - tint * alpha);
    cover = 1.0 - (1.0 - cover) * (1.0 - alpha);
  }
  float fade = smootherstep(0.0, 0.7, uReveal);
  float strength = clamp(uBrightness, 0.0, 2.0);
  glow *= fade * min(strength, 1.0);
  cover *= fade * min(strength, 1.0);
  glow = 1.0 - pow(1.0 - glow, vec3(max(strength, 1.0)));
  float dither = (hash(frag) - 0.5) / 255.0;
  // Arte do app em foco no alto à direita, fundida ao preto à esquerda (texto) e embaixo (fileiras).
  vec2 auv = vec2((u - 0.36) / 0.64, y / 0.64);
  float w = smoothstep(0.0, 0.5, auv.x) * (1.0 - smoothstep(0.45, 1.0, auv.y));
  vec2 c = clamp(auv, 0.0, 1.0);
  vec4 art = mix(vec4(texture(uArt0, c).rgb, uHas0), vec4(texture(uArt1, c).rgb, uHas1), uArtMix);
  vec3 base = mix(uBase, art.rgb * 0.75, w * art.a * 0.8);
  outColor = vec4(base * (1.0 - cover) + glow + dither, 1.0);
}"""
    }
}
