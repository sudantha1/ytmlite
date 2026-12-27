package com.sonicpulse.music.ui.motion

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable

/** Foreground of the mini player: a wash of the cover colour plus a thin progress line. */
class MiniGlowDrawable(private val density: Float) : Drawable() {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.5f * density
    }
    private val wash = Paint(Paint.ANTI_ALIAS_FLAG)

    var accent: Int = 0xFFFFFFFF.toInt()
        set(value) {
            field = value
            rebuild()
            invalidateSelf()
        }

    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidateSelf()
        }

    override fun onBoundsChange(bounds: android.graphics.Rect) = rebuild()

    private fun rebuild() {
        line.color = accent
        wash.shader = LinearGradient(
            0f, 0f, bounds.width() * 0.75f, 0f,
            (accent and 0x00FFFFFF) or 0x30000000, accent and 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, 26f * density, 26f * density, wash)
        val inset = 24f * density
        val y = h - 3f * density
        if (progress > 0f) canvas.drawLine(inset, y, inset + (w - inset * 2) * progress, y, line)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
