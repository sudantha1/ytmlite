package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * The line-art YouTube Music paints on its mood/genre tiles: concentric arcs, a single sweep, a
 * wave or an equalizer, plus a few dots. Motifs are picked from the tile title's hash, so a tile
 * keeps the same art and colour between refreshes, and everything is drawn at the size the tile
 * actually got — no stretched bitmap.
 */
class ExploreTileArt @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var seed: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = LINE
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = DOT
    }
    private val box = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val unit = min(w, h)
        stroke.strokeWidth = (unit * 0.028f).coerceAtLeast(2f)
        drawMotif(canvas, w, h, unit, motifIndex())
    }

    /** Stable 0..3 for the tile, from the same hash that picks its colour. */
    private fun motifIndex(): Int = (if (seed < 0) -seed else seed) % MOTIF_COUNT

    private fun drawMotif(canvas: Canvas, w: Float, h: Float, unit: Float, motif: Int) {
        when (motif) {
            0 -> drawConcentricArcs(canvas, w, h, unit)
            1 -> drawSingleSweep(canvas, w, h, unit)
            2 -> drawWave(canvas, w, h)
            else -> drawEqualizer(canvas, w, h, unit)
        }
        drawDots(canvas, w, h, unit, motif)
    }

    /** Three rings anchored off the top-right corner, like the reference tiles. */
    private fun drawConcentricArcs(canvas: Canvas, w: Float, h: Float, unit: Float) {
        val cx = w * 0.86f
        val cy = h * 0.16f
        for (i in 1..3) {
            val r = unit * (0.16f + i * 0.11f)
            canvas.drawCircle(cx, cy, r, stroke)
        }
    }

    private fun drawSingleSweep(canvas: Canvas, w: Float, h: Float, unit: Float) {
        box.set(w * 0.52f, -h * 0.42f, w * 1.28f, h * 0.62f)
        canvas.drawArc(box, 20f, 140f, false, stroke)
        box.set(w * 0.68f, -h * 0.28f, w * 1.12f, h * 0.42f)
        canvas.drawArc(box, 30f, 120f, false, stroke)
    }

    private fun drawWave(canvas: Canvas, w: Float, h: Float) {
        val path = android.graphics.Path()
        val startY = h * 0.42f
        path.moveTo(w * 0.14f, startY)
        val step = w * 0.22f
        var x = w * 0.14f
        var up = true
        while (x < w * 0.86f) {
            path.cubicTo(
                x + step * 0.3f, startY + if (up) -h * 0.16f else h * 0.16f,
                x + step * 0.7f, startY + if (up) -h * 0.16f else h * 0.16f,
                x + step, startY
            )
            x += step
            up = !up
        }
        canvas.drawPath(path, stroke)
    }

    private fun drawEqualizer(canvas: Canvas, w: Float, h: Float, unit: Float) {
        val barW = unit * 0.03f
        val gap = unit * 0.075f
        val heights = floatArrayOf(0.30f, 0.46f, 0.38f, 0.58f, 0.26f)
        var cx = w * 0.60f
        val top = h * 0.14f
        for (ratio in heights) {
            val barH = h * ratio
            canvas.drawRoundRect(cx, top, cx + barW, top + barH, barW / 2f, barW / 2f, stroke)
            cx += gap
        }
    }

    private fun drawDots(canvas: Canvas, w: Float, h: Float, unit: Float, motif: Int) {
        val r = unit * 0.022f
        // Deterministic scatter derived from the same seed that chose the motif.
        var s = if (seed < 0) -seed else seed
        for (i in 0 until DOT_COUNT) {
            s = (s * 1103515245 + 12345) and 0x7FFFFFFF
            val fx = 0.10f + (s % 800) / 1000f
            s = (s * 1103515245 + 12345) and 0x7FFFFFFF
            val fy = 0.12f + (s % 620) / 1000f
            // Keep the label area (bottom-left) clear.
            if (fx < 0.42f && fy > 0.66f) continue
            canvas.drawCircle(w * fx, h * fy, if (motif % 2 == 0) r else r * 0.7f, fill)
        }
    }

    companion object {
        private const val MOTIF_COUNT = 4
        private const val DOT_COUNT = 4
        private const val LINE = 0x30FFFFFF
        private const val DOT = 0x40FFFFFF
    }
}
