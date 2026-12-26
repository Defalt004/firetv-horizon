package dev.lume.launcher.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.round

/**
 * Brilho diagonal que atravessa o cartão ao receber foco. Portado do React Bits
 * (Animations/GlareHover, MIT + Commons Clause): perfil "streak", ângulo -45°, opacidade 0,5,
 * mistura "screen", 650 ms com easing (1 - cos πt) / 2.
 */
class GlareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    }
    private val shaderMatrix = Matrix()
    private var shader: LinearGradient? = null
    private var pos = -1f
    private var animator: ValueAnimator? = null

    fun sweep() {
        animator?.cancel()
        if (!Motion.enabled()) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DURATION
            interpolator = android.animation.TimeInterpolator { t -> ((1 - cos(PI * t)) / 2).toFloat() }
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    pos = -1f; invalidate()
                }
            })
            start()
        }
    }

    fun cancel() {
        animator?.cancel()
        pos = -1f
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val band = hypot(w.toFloat(), h.toFloat()) * SIZE
        val colors = IntArray(33) { i ->
            val a = min(1f, streak(i / 32f) * OPACITY)
            Color.argb(round(a * 255).toInt(), 255, 255, 255)
        }
        shader = LinearGradient(-band / 2, 0f, band / 2, 0f, colors, null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val s = shader ?: return
        if (pos < 0f) return
        val w = width.toFloat(); val h = height.toFloat()
        val diag = hypot(w, h)
        val band = diag * SIZE
        // Atravessa a diagonal de fora a fora, de cima-esquerda para baixo-direita.
        val travel = -band + (diag + 2 * band) * pos
        shaderMatrix.reset()
        shaderMatrix.postTranslate(travel - diag / 2, 0f)
        shaderMatrix.postRotate(ANGLE)
        shaderMatrix.postTranslate(w / 2, h / 2)
        s.setLocalMatrix(shaderMatrix)
        paint.shader = s
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    private fun bump(t: Float, center: Float, half: Float): Float {
        val d = abs(t - center)
        if (d >= half) return 0f
        val x = 1 - d / half
        return x * x * x * (x * (x * 6 - 15) + 10)
    }

    /** Perfil "streak" do componente original, com softness 0,6. */
    private fun streak(t: Float) = bump(t, 0.5f, 0.06f + 0.16f * SOFTNESS) + 0.32f * bump(t, 0.5f, 0.5f)

    companion object {
        private const val DURATION = 650L
        private const val OPACITY = 0.5f
        private const val SOFTNESS = 0.6f
        private const val SIZE = 0.3f
        private const val ANGLE = 45f
    }
}
