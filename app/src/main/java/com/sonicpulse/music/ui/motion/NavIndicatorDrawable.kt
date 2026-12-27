package com.sonicpulse.music.ui.motion

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** The pill behind the selected tab. It stretches toward the next tab, then catches up. */
class NavIndicatorDrawable(private val density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2EFFFFFF }
    private val current = RectF()
    private var animator: ValueAnimator? = null

    var color: Int
        get() = paint.color
        set(value) {
            paint.color = value
            invalidateSelf()
        }

    fun moveTo(target: RectF, animate: Boolean) {
        animator?.cancel()
        if (!animate || current.isEmpty || !Motion.enabled) {
            current.set(target)
            invalidateSelf()
            return
        }
        val start = RectF(current)
        val forward = target.centerX() > start.centerX()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            addUpdateListener {
                val t = it.animatedValue as Float
                val lead = Motion.emphasized.getInterpolation(t)
                val trail = t * t * (3f - 2f * t)
                current.left = start.left + (target.left - start.left) * (if (forward) trail else lead)
                current.right = start.right + (target.right - start.right) * (if (forward) lead else trail)
                current.top = target.top
                current.bottom = target.bottom
                invalidateSelf()
            }
            start()
        }
    }

    override fun draw(canvas: Canvas) {
        val radius = current.height() / 2f
        canvas.drawRoundRect(current, radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
