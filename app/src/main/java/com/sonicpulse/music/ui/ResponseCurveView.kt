package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import com.sonicpulse.music.player.SoundState
import com.sonicpulse.music.ui.motion.Motion
import kotlin.math.exp
import kotlin.math.ln

/**
 * A live picture of the tone shape: bands, bass boost and clarity summed across 31 Hz to 16 kHz.
 * It is an illustration of the settings, not a measurement of the output.
 */
class ResponseCurveView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFFFFFF.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grid = Paint().apply { color = 0x14FFFFFF; strokeWidth = density }
    private val path = Path()
    private val area = Path()
    private val shown = FloatArray(POINTS)
    private val target = FloatArray(POINTS)

    fun update(enabled: Boolean) {
        val gains = SoundState.bandGains()
        val bass = SoundState.bassBoost
        val clarity = SoundState.clarity / 100f
        for (p in 0 until POINTS) {
            val band = p.toFloat() / (POINTS - 1) * (SoundState.BAND_COUNT - 1) // in octaves
            var db = 0f
            if (enabled) {
                for (i in gains.indices) db += gains[i] * bell(band - i, 0.6f)
                db += bass * (1f / (1f + exp((band - 2f) * 2.2f)))
                db += clarity * (-2.5f * bell(band - 3.3f, 0.7f) + 2.2f * bell(band - 6.7f, 0.8f) +
                    4f / (1f + exp(-(band - 8.2f) * 2.5f)))
            }
            target[p] = db.coerceIn(-RANGE, RANGE)
        }
        if (!Motion.enabled || !isShown) target.copyInto(shown)
        invalidate()
    }

    private fun bell(distance: Float, width: Float) =
        exp(-distance * distance / (2f * width * width) * ln(2f) * 2f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        fill.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0x55FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val mid = h / 2f
        canvas.drawLine(0f, mid, w, mid, grid)
        for (i in 1..3) canvas.drawLine(w * i / 4f, 0f, w * i / 4f, h, grid)
        var moving = false
        path.rewind()
        for (p in 0 until POINTS) {
            val gap = target[p] - shown[p]
            if (kotlin.math.abs(gap) > 0.05f) {
                shown[p] += gap * 0.25f
                moving = true
            } else {
                shown[p] = target[p]
            }
            val x = w * p / (POINTS - 1)
            val y = mid - shown[p] / RANGE * (mid - 4f * density)
            if (p == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        area.set(path)
        area.lineTo(w, h)
        area.lineTo(0f, h)
        area.close()
        canvas.drawPath(area, fill)
        canvas.drawPath(path, line)
        if (moving) postInvalidateOnAnimation()
    }

    private companion object {
        const val POINTS = 90
        const val RANGE = 18f
    }
}
