package com.rishaan.jarvis.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** The glowing "arc reactor" core. Spins while Jarvis is speaking; cyan when connected, grey when offline. */
class ArcReactorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var phase = 0f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1400
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    var active: Boolean = false
        set(value) {
            field = value
            if (value) {
                if (!animator.isStarted) animator.start()
            } else {
                animator.cancel()
                phase = 0f
                invalidate()
            }
        }

    var connected: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) * 0.95f
        val base = if (connected) Color.rgb(0, 229, 255) else Color.rgb(90, 110, 130)
        val pulse = if (active) 0.5f + 0.5f * sin(phase * 2f * PI.toFloat()) else 0f

        // glow
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(alpha(base, (110 + 80 * pulse).toInt()), alpha(base, 0)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = null

        // rings
        paint.style = Paint.Style.STROKE
        paint.color = base
        paint.strokeWidth = r * 0.05f
        canvas.drawCircle(cx, cy, r * 0.80f, paint)
        paint.strokeWidth = r * 0.025f
        canvas.drawCircle(cx, cy, r * 0.56f, paint)

        // rotating segments
        paint.strokeWidth = r * 0.09f
        paint.strokeCap = Paint.Cap.BUTT
        val rr = r * 0.68f
        rect.set(cx - rr, cy - rr, cx + rr, cy + rr)
        val spin = phase * 360f
        for (i in 0 until 10) canvas.drawArc(rect, i * 36f + spin, 22f, false, paint)

        // core
        paint.style = Paint.Style.FILL
        paint.color = if (connected) Color.rgb(224, 255, 255) else Color.rgb(160, 175, 190)
        canvas.drawCircle(cx, cy, r * (0.30f + 0.05f * pulse), paint)
    }

    private fun alpha(c: Int, a: Int) =
        Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
}
