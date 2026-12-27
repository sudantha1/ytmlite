package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * One vertical band of the graphic equalizer, drawn the way the reference app does it: the dB value
 * sits above the track, the frequency below, the filled part runs out from the centre line and the
 * thumb is a plain white dot. Dragging is continuous and a double-tap returns the band to 0 dB,
 * which is the only way to zero a single band without reaching for the keyboard.
 */
class BandSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var valueDb: Float = 0f
        set(value) {
            val clamped = value.coerceIn(rangeMin, rangeMax)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var rangeMin: Float = -15f
    var rangeMax: Float = 15f
    var caption: String = ""
    var accent: Int = 0xFFFFFFFF.toInt()
    var dimmed: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                alpha = if (value) 0.45f else 1f
                invalidate()
            }
        }

    var onValueChange: ((Float) -> Unit)? = null
    var onReset: (() -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB3B3B3.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val box = RectF()
    private var lastTapAtMs = 0L
    private var dragged = false

    /** Track geometry: value label on top, frequency label underneath. */
    private fun trackBounds(): Pair<Float, Float> {
        val labelTop = textPaint.textSize * 0.9f
        val labelBottom = height - textPaint.textSize * 1.5f
        return labelTop to labelBottom
    }

    private fun centerY(): Float {
        val (top, bottom) = trackBounds()
        val span = rangeMax - rangeMin
        val ratio = if (span <= 0f) 0.5f else (valueDb - rangeMin) / span
        return bottom - (bottom - top) * ratio
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val (top, bottom) = trackBounds()
        val cx = width / 2f
        val mid = top + (bottom - top) * ((0f - rangeMin) / (rangeMax - rangeMin))

        trackPaint.color = TRACK
        trackPaint.strokeWidth = dp(2.5f)
        canvas.drawRoundRect(box.applySet(cx, top, bottom), 0f, 0f, trackPaint)

        val y = centerY()
        trackPaint.color = if (dimmed) TRACK_ACCENT else accent
        trackPaint.strokeWidth = dp(3.5f)
        val from = if (valueDb >= 0f) y else mid
        val to = if (valueDb >= 0f) mid else y
        if (to - from > dp(1f)) {
            canvas.drawLine(cx, from, cx, to, trackPaint)
        }

        canvas.drawCircle(cx, y, dp(9f), thumbPaint)

        textPaint.textSize = sp(11f)
        textPaint.color = if (valueDb == 0f) TEXT_MUTED else TEXT_BRIGHT
        canvas.drawText(format(valueDb), cx, textPaint.textSize * 0.95f, textPaint)
        textPaint.textSize = sp(11f)
        textPaint.color = TEXT_MUTED
        canvas.drawText(caption, cx, height - dp(3f), textPaint)
    }

    private fun RectF.applySet(cx: Float, top: Float, bottom: Float): RectF {
        val half = dp(1.4f)
        set(cx - half, top, cx + half, bottom)
        return this
    }

    private fun format(value: Float): String {
        val rounded = value.roundToInt()
        return when {
            rounded > 0 -> "+$rounded"
            rounded < 0 -> rounded.toString()
            else -> "0"
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragged = false
                val now = System.currentTimeMillis()
                if (now - lastTapAtMs < DOUBLE_TAP_MS) {
                    lastTapAtMs = 0L
                    if (valueDb != 0f) {
                        valueDb = 0f
                        onValueChange?.invoke(valueDb)
                    }
                    onReset?.invoke()
                    performClick()
                    return true
                }
                lastTapAtMs = now
                applyTouch(event.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                dragged = true
                applyTouch(event.y)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!dragged) performClick()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applyTouch(y: Float) {
        val (top, bottom) = trackBounds()
        val ratio = ((bottom - y) / (bottom - top)).coerceIn(0f, 1f)
        val next = rangeMin + ratio * (rangeMax - rangeMin)
        val snapped = next.roundToInt().toFloat()
        if (snapped != valueDb) {
            valueDb = snapped
            onValueChange?.invoke(valueDb)
        } else {
            invalidate()
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
    private fun sp(value: Float): Float = value * resources.displayMetrics.scaledDensity

    companion object {
        private const val TRACK = 0x33FFFFFF
        private const val TRACK_ACCENT = 0x55FFFFFF
        private val TEXT_BRIGHT = 0xFFFFFFFF.toInt()
        private val TEXT_MUTED = 0xFF8C8C8C.toInt()
        private const val DOUBLE_TAP_MS = 280L
    }
}

/**
 * The 8D dials: a head seen from above with a source orbiting it.
 *
 * The dot used to read its angle out of `System.currentTimeMillis() % period`, which meant it was
 * never the audio's angle, always travelled the same way whatever `Turn the other way` said, and
 * teleported back to the start line every period - so the orbit looked like it skipped, and looked
 * faster or slower than the sound actually turning. It now accumulates elapsed time between frames
 * from a monotonic clock, so it advances at exactly `secondsPerTurn` per lap, in the same direction
 * as the audio, and never jumps.
 */
class HeadRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var spinning: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var earToEar: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var secondsPerTurn: Float = 8f
    var reverse: Boolean = false
    var accent: Int = 0xFFFF5B54.toInt()
    var activeColor: Int = 0xFF8C8C8C.toInt()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x3FFFFFFF
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x14FFFFFF
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x55FFFFFF
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** 0 … 1 around the ring, accumulated per frame; see the class comment. */
    private var orbit = 0f
    private var lastFrameMs = 0L

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val r = size * 0.42f

        ringPaint.strokeWidth = size * 0.012f
        ringPaint.color = if (spinning) 0x66FFFFFF else 0x33FFFFFF
        canvas.drawCircle(cx, cy, r, ringPaint)

        headPaint.color = if (spinning) 0x1FFFFFFF else 0x14FFFFFF
        canvas.drawCircle(cx, cy + r * 0.06f, r * 0.46f, headPaint)
        dotPaint.color = if (spinning) accent else activeColor
        val ear = r * 0.30f
        canvas.drawCircle(cx - ear, cy, size * 0.028f, dotPaint)
        canvas.drawCircle(cx + ear, cy, size * 0.028f, dotPaint)

        if (spinning) {
            val now = android.os.SystemClock.uptimeMillis()
            val previous = lastFrameMs
            lastFrameMs = now
            // A frame gap this long means the view was stopped (screen off, scrolled away): skip it
            // rather than let the dot leap across the ring.
            val delta = if (previous == 0L || now - previous > 400L) 0L else now - previous
            val period = secondsPerTurn.coerceIn(1f, 60f) * 1000f
            orbit += delta / period * (if (reverse) -1f else 1f)
            if (orbit >= 1f) orbit -= 1f else if (orbit < 0f) orbit += 1f
            val phase = orbit * 2f * PI_F
            // sin() is the ear-to-ear axis, matching the horizontal component of the audio LFO.
            val ox = sin(phase) * r
            val oy = if (earToEar) 0f else -cos(phase) * r * 0.35f
            glowPaint.color = (accent and 0x00FFFFFF) or 0x55000000
            canvas.drawCircle(cx + ox, cy + oy, size * 0.075f, glowPaint)
            dotPaint.color = accent
            canvas.drawCircle(cx + ox, cy + oy, size * 0.042f, dotPaint)
            if (com.sonicpulse.music.ui.motion.Motion.enabled) postInvalidateOnAnimation()
        } else {
            lastFrameMs = 0L
        }
    }

    private companion object {
        const val PI_F = 6.2831855f / 2f
    }
}
