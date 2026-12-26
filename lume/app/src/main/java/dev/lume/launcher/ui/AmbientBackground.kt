package dev.lume.launcher.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils

/**
 * Luz ambiente: fundo preto com uma luz suave na cor do app em foco.
 * A cor cruza em 400 ms quando o foco muda.
 */
class AmbientBackground @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val base = Color.parseColor("#060A13")
    private var color = Color.parseColor("#00E5FF")
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var animator: ValueAnimator? = null

    fun setColor(target: Int) {
        if (target == color && animator?.isRunning != true) return
        animator?.cancel()
        if (!Motion.enabled()) {
            color = target; invalidate(); return
        }
        val from = color
        animator = ValueAnimator.ofObject(ArgbEvaluator(), from, target).apply {
            duration = Motion.COLOR
            interpolator = Motion.SMOOTH_OUT
            addUpdateListener { color = it.animatedValue as Int; invalidate() }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return
        canvas.drawColor(base)
        // Luz principal, alta e à direita, atrás do relógio e da fileira de favoritos.
        val soft = ColorUtils.setAlphaComponent(color, 0x70)
        glowPaint.shader = RadialGradient(
            w * 0.72f, h * 0.05f, w * 0.75f,
            intArrayOf(soft, ColorUtils.setAlphaComponent(color, 0x18), Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        // Reflexo fraco embaixo à esquerda, para a cor "encher" a sala.
        fillPaint.shader = RadialGradient(
            w * 0.1f, h * 1.05f, w * 0.55f,
            intArrayOf(ColorUtils.setAlphaComponent(color, 0x2A), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, fillPaint)
    }
}
