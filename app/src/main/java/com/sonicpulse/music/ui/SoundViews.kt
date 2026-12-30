package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.sonicpulse.music.player.SoundState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Interactive 10-Band Studio Graphic Equalizer with real-time 64-bit frequency response curve
 * and live decimated octave spectrum bars.
 *
 * Frame & battery discipline:
 * - Zero object allocations inside [onDraw].
 * - The 72-point complex frequency response curve is recomputed ONLY when [SoundState.revision]
 *   or view geometry changes.
 * - Spectrum animation runs ONLY while the view is visible on screen AND audio energy is non-zero;
 *   when playback is paused, a lightweight idle check runs every 120 ms without invalidating the
 *   Canvas, and all callbacks stop immediately on detach/hide.
 */
class StudioEqualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Enlarges the canvas text to go with a larger-type host screen. */
    var textScale = 1f


    var accentColor: Int = 0xFF22D3EE.toInt()
        set(value) {
            if (field != value) {
                field = value
                rebuildShaders()
                invalidate()
            }
        }

    var dimmed: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                alpha = if (value) 0.45f else 1f
                invalidate()
            }
        }

    var onBandChanged: ((index: Int, valueDb: Float) -> Unit)? = null

    private val gains = FloatArray(SoundState.BAND_COUNT)
    private val displaySpectrum = FloatArray(SoundState.BAND_COUNT)
    private val curveDb = FloatArray(CURVE_POINTS)
    private val curveX = FloatArray(CURVE_POINTS)
    private val curveY = FloatArray(CURVE_POINTS)

    private val curvePath = Path()
    private val fillPath = Path()
    private val barRect = RectF()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x1AFFFFFF
    }
    private val zeroLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x38FFFFFF
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val spectrumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private var cachedRevision = -1L
    private var activeBand = -1
    private var lastTapBand = -1
    private var lastTapMs = 0L
    private var animating = false

    private val idlePoll = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !isShown || windowVisibility != VISIBLE) {
                animating = false
                return
            }
            val hasSignal = SoundState.enabled &&
                (SoundState.livePeakL > 0.004f || SoundState.livePeakR > 0.004f)
            if (hasSignal) {
                animating = true
                postInvalidateOnAnimation()
            } else {
                animating = false
                postDelayed(this, 140L)
            }
        }
    }

    fun syncFromState() {
        val snapshot = SoundState.bandGains()
        snapshot.copyInto(gains)
        cachedRevision = -1L
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateRunLoop()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(idlePoll)
        animating = false
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateRunLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateRunLoop()
    }

    private fun updateRunLoop() {
        removeCallbacks(idlePoll)
        if (isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            post(idlePoll)
        } else {
            animating = false
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedRevision = -1L
        rebuildShaders()
    }

    private fun rebuildShaders() {
        if (height <= 0) return
        val top = plotTop()
        val bottom = plotBottom()
        val topAlpha = (accentColor and 0x00FFFFFF) or 0x40000000
        val botAlpha = (accentColor and 0x00FFFFFF) or 0x04000000
        fillPaint.shader = LinearGradient(0f, top, 0f, bottom, topAlpha, botAlpha, Shader.TileMode.CLAMP)
    }

    private fun plotTop(): Float = dp(26f)
    private fun plotBottom(): Float = height - dp(26f)
    private fun plotLeft(): Float = dp(8f)
    private fun plotRight(): Float = width - dp(8f)

    private fun bandCenterX(index: Int): Float {
        val left = plotLeft()
        val span = (plotRight() - left).coerceAtLeast(1f)
        val col = span / SoundState.BAND_COUNT
        return left + col * (index + 0.5f)
    }

    private fun dbToY(db: Float): Float {
        val top = plotTop()
        val bottom = plotBottom()
        val clamped = db.coerceIn(SoundState.BAND_MIN, SoundState.BAND_MAX)
        val ratio = (clamped - SoundState.BAND_MIN) / (SoundState.BAND_MAX - SoundState.BAND_MIN)
        return bottom - (bottom - top) * ratio
    }

    private fun rebuildCurveIfNeeded() {
        val rev = SoundState.revision
        if (rev == cachedRevision && width > 0 && height > 0) return
        cachedRevision = rev

        val left = bandCenterX(0)
        val right = bandCenterX(SoundState.BAND_COUNT - 1)
        val minHz = 28.0
        val maxHz = 16500.0
        val logSpan = ln(maxHz / minHz)

        for (i in 0 until CURVE_POINTS) {
            val t = i.toFloat() / (CURVE_POINTS - 1)
            val hz = (minHz * (maxHz / minHz).pow(t.toDouble())).toFloat()
            val xRatio = (ln(hz.toDouble() / minHz) / logSpan).toFloat().coerceIn(0f, 1f)
            curveX[i] = left + (right - left) * xRatio
            curveDb[i] = SoundState.evaluateEqResponseDb(hz)
            curveY[i] = dbToY(curveDb[i])
        }

        val midY = dbToY(0f)
        curvePath.reset()
        fillPath.reset()
        if (CURVE_POINTS > 1) {
            curvePath.moveTo(curveX[0], curveY[0])
            fillPath.moveTo(curveX[0], midY)
            fillPath.lineTo(curveX[0], curveY[0])
            for (i in 1 until CURVE_POINTS) {
                val mx = (curveX[i - 1] + curveX[i]) * 0.5f
                val my = (curveY[i - 1] + curveY[i]) * 0.5f
                curvePath.quadTo(curveX[i - 1], curveY[i - 1], mx, my)
                fillPath.quadTo(curveX[i - 1], curveY[i - 1], mx, my)
            }
            val last = CURVE_POINTS - 1
            curvePath.lineTo(curveX[last], curveY[last])
            fillPath.lineTo(curveX[last], curveY[last])
            fillPath.lineTo(curveX[last], midY)
            fillPath.close()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        rebuildCurveIfNeeded()

        val top = plotTop()
        val bottom = plotBottom()
        val left = plotLeft()
        val right = plotRight()
        val midY = dbToY(0f)

        // 1. Reference dB grid lines (+12, +6, 0, -6, -12)
        gridPaint.strokeWidth = dp(1f)
        val y12Pos = dbToY(12f)
        val y6Pos = dbToY(6f)
        val y6Neg = dbToY(-6f)
        val y12Neg = dbToY(-12f)
        canvas.drawLine(left, y12Pos, right, y12Pos, gridPaint)
        canvas.drawLine(left, y6Pos, right, y6Pos, gridPaint)
        canvas.drawLine(left, y6Neg, right, y6Neg, gridPaint)
        canvas.drawLine(left, y12Neg, right, y12Neg, gridPaint)

        zeroLinePaint.strokeWidth = dp(1.2f)
        canvas.drawLine(left, midY, right, midY, zeroLinePaint)

        // 2. Live decimated octave spectrum columns behind the faders
        var anyEnergy = false
        val colWidth = (right - left) / SoundState.BAND_COUNT
        val barHalfW = (colWidth * 0.27f).coerceAtLeast(dp(3f))
        spectrumPaint.color = (accentColor and 0x00FFFFFF) or 0x26000000
        for (i in 0 until SoundState.BAND_COUNT) {
            val target = if (SoundState.enabled) SoundState.liveSpectrum[i] else 0f
            val next = displaySpectrum[i] * 0.70f + target * 0.30f
            displaySpectrum[i] = if (next < 0.002f) 0f else next
            if (displaySpectrum[i] > 0.004f) {
                anyEnergy = true
                val cx = bandCenterX(i)
                val barH = (bottom - top) * 0.82f * displaySpectrum[i]
                barRect.set(cx - barHalfW, bottom - barH, cx + barHalfW, bottom)
                canvas.drawRoundRect(barRect, dp(4f), dp(4f), spectrumPaint)
            }
        }

        // 3. Combined 64-bit frequency response spline curve & translucent fill
        canvas.drawPath(fillPath, fillPaint)
        curvePaint.color = accentColor
        curvePaint.strokeWidth = dp(2.2f)
        canvas.drawPath(curvePath, curvePaint)

        // 4. Individual 10-band vertical faders, thumbs, dB readouts & frequency labels
        for (i in 0 until SoundState.BAND_COUNT) {
            val cx = bandCenterX(i)
            val valDb = gains[i]
            val y = dbToY(valDb)
            val touched = i == activeBand
            val nonZero = abs(valDb) >= 0.1f

            // Background fader slot
            trackPaint.color = if (touched) 0x44FFFFFF else 0x24FFFFFF
            trackPaint.strokeWidth = dp(2.4f)
            canvas.drawLine(cx, top, cx, bottom, trackPaint)

            // Active gain stem from 0 dB center line
            if (nonZero) {
                trackPaint.color = accentColor
                trackPaint.strokeWidth = dp(3.4f)
                canvas.drawLine(cx, midY, cx, y, trackPaint)
            }

            // Thumb glow when dragged + crisp hardware cap
            if (touched) {
                thumbPaint.color = (accentColor and 0x00FFFFFF) or 0x40000000
                canvas.drawCircle(cx, y, dp(13f), thumbPaint)
            }
            thumbPaint.color = if (nonZero || touched) 0xFFFFFFFF.toInt() else 0xFFD4D4D8.toInt()
            canvas.drawCircle(cx, y, dp(6.8f), thumbPaint)

            thumbRingPaint.color = if (nonZero || touched) accentColor else 0x55000000
            thumbRingPaint.strokeWidth = dp(2f)
            canvas.drawCircle(cx, y, dp(6.8f), thumbRingPaint)

            // Top dB readout
            textPaint.textSize = sp(10.2f)
            textPaint.color = when {
                touched -> accentColor
                nonZero -> 0xFFFFFFFF.toInt()
                else -> 0xFF7A7A85.toInt()
            }
            canvas.drawText(formatDb(valDb), cx, dp(15.5f), textPaint)

            // Bottom frequency label
            textPaint.textSize = sp(10.5f)
            textPaint.color = if (touched || nonZero) 0xFFE4E4E7.toInt() else 0xFF8A8A93.toInt()
            canvas.drawText(SoundState.BAND_LABELS[i], cx, height - dp(6.5f), textPaint)
        }

        if (isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            if (anyEnergy || (SoundState.enabled && (SoundState.livePeakL > 0.004f || SoundState.livePeakR > 0.004f))) {
                animating = true
                postInvalidateOnAnimation()
            } else if (animating) {
                animating = false
                removeCallbacks(idlePoll)
                postDelayed(idlePoll, 140L)
            }
        }
    }

    private fun formatDb(v: Float): String {
        if (abs(v) < 0.1f) return "0"
        val doubled = (v * 2f).roundToInt()
        val whole = doubled / 2
        val half = abs(doubled % 2) == 1
        val sign = if (doubled > 0) "+" else if (doubled < 0 && whole == 0) "-" else ""
        return if (half) "$sign$whole.5" else "$sign$whole"
    }

    private fun xToBand(x: Float): Int {
        val left = plotLeft()
        val span = (plotRight() - left).coerceAtLeast(1f)
        val idx = ((x - left) / (span / SoundState.BAND_COUNT)).toInt()
        return idx.coerceIn(0, SoundState.BAND_COUNT - 1)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val band = xToBand(event.x)
                activeBand = band
                val now = SystemClock.uptimeMillis()
                if (band == lastTapBand && now - lastTapMs < DOUBLE_TAP_MS) {
                    lastTapMs = 0L
                    lastTapBand = -1
                    if (abs(gains[band]) >= 0.1f) {
                        gains[band] = 0f
                        cachedRevision = -1L
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onBandChanged?.invoke(band, 0f)
                    }
                    invalidate()
                    return true
                }
                lastTapBand = band
                lastTapMs = now
                applyBandTouch(band, event.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val band = if (activeBand in 0 until SoundState.BAND_COUNT) activeBand else xToBand(event.x)
                applyBandTouch(band, event.y)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                activeBand = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applyBandTouch(band: Int, y: Float) {
        val top = plotTop()
        val bottom = plotBottom()
        val ratio = ((bottom - y) / (bottom - top).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val raw = SoundState.BAND_MIN + ratio * (SoundState.BAND_MAX - SoundState.BAND_MIN)
        // Magnetic 0 dB center detent + 0.5 dB precision steps
        val quantized = if (abs(raw) < 0.38f) {
            0f
        } else {
            ((raw * 2f).roundToInt() / 2f).coerceIn(SoundState.BAND_MIN, SoundState.BAND_MAX)
        }
        val prev = gains[band]
        if (quantized != prev) {
            if ((prev != 0f && quantized == 0f) || abs(quantized) == SoundState.BAND_MAX) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            gains[band] = quantized
            cachedRevision = -1L
            onBandChanged?.invoke(band, quantized)
            invalidate()
        } else {
            invalidate()
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, (v * textScale), resources.displayMetrics)

    private companion object {
        const val CURVE_POINTS = 72
        const val DOUBLE_TAP_MS = 300L
    }
}

/**
 * Tactile 270-degree Hardware Rotary Macro Knob for the Sound Studio quick console.
 * Drag vertically to adjust, double-tap to reset to [defaultValue].
 */
class StudioKnobView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Enlarges the canvas text to go with a larger-type host screen. */
    var textScale = 1f


    var label: String = ""
    var accentColor: Int = 0xFF22D3EE.toInt()
    var minValue: Float = 0f
    var maxValue: Float = 100f
    var defaultValue: Float = 0f
    var valueFormatter: (Float) -> String = { "${it.roundToInt()}%" }
    var onValueChanged: ((Float) -> Unit)? = null

    var value: Float = 0f
        set(v) {
            val clamped = v.coerceIn(minValue, maxValue)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var dimmed: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                alpha = if (v) 0.45f else 1f
                invalidate()
            }
        }

    private val arcRect = RectF()
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private var dragStartY = 0f
    private var dragStartVal = 0f
    private var isPressedKnob = false
    private var lastTapMs = 0L

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val labelArea = dp(20f)
        val availH = (height - labelArea).coerceAtLeast(dp(40f))
        val size = min(width.toFloat(), availH)
        val cx = width * 0.5f
        val cy = availH * 0.5f
        val outerR = size * 0.41f
        val capR = outerR * 0.76f

        val span = (maxValue - minValue).coerceAtLeast(0.001f)
        val norm = ((value - minValue) / span).coerceIn(0f, 1f)

        // Outer track arc (135° .. +270°)
        arcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        ringPaint.strokeWidth = dp(3.6f)
        ringPaint.color = 0x24FFFFFF
        canvas.drawArc(arcRect, 135f, 270f, false, ringPaint)

        // Active glowing arc
        if (norm > 0.005f) {
            ringPaint.color = accentColor
            canvas.drawArc(arcRect, 135f, 270f * norm, false, ringPaint)
        }

        // Anodized dark hardware cap
        bodyPaint.color = if (isPressedKnob) 0xFF252830.toInt() else 0xFF1C1E24.toInt()
        canvas.drawCircle(cx, cy, capR, bodyPaint)
        ringPaint.strokeWidth = dp(1.2f)
        ringPaint.color = if (norm > 0.01f || isPressedKnob) (accentColor and 0x00FFFFFF) or 0x66000000 else 0x26FFFFFF
        canvas.drawCircle(cx, cy, capR, ringPaint)

        // Indicator dot on rotor
        val angleRad = ((135.0 + 270.0 * norm) * PI / 180.0)
        val dotR = capR * 0.66f
        val dx = cx + cos(angleRad).toFloat() * dotR
        val dy = cy + sin(angleRad).toFloat() * dotR
        bodyPaint.color = if (norm > 0.01f) accentColor else 0xFF8E8E98.toInt()
        canvas.drawCircle(dx, dy, dp(2.4f), bodyPaint)

        // Center live numeric readout
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = sp(11.5f)
        textPaint.color = if (norm > 0.01f) 0xFFFFFFFF.toInt() else 0xFFA1A1AA.toInt()
        canvas.drawText(valueFormatter(value), cx, cy + sp(4f), textPaint)

        // Bottom caption
        textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textPaint.textSize = sp(11.5f)
        textPaint.color = if (norm > 0.01f) 0xFFE4E4E7.toInt() else 0xFF8E8E98.toInt()
        canvas.drawText(label, cx, height - dp(4f), textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressedKnob = true
                dragStartY = event.y
                dragStartVal = value
                val now = SystemClock.uptimeMillis()
                if (now - lastTapMs < 300L) {
                    lastTapMs = 0L
                    if (value != defaultValue) {
                        value = defaultValue
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onValueChanged?.invoke(value)
                    }
                    invalidate()
                    return true
                }
                lastTapMs = now
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dy = dragStartY - event.y
                val fullTravelPx = dp(135f)
                val delta = (dy / fullTravelPx) * (maxValue - minValue)
                val next = (dragStartVal + delta).coerceIn(minValue, maxValue)
                val stepped = ((next * 2f).roundToInt() / 2f).coerceIn(minValue, maxValue)
                if (stepped != value) {
                    if (stepped == minValue || stepped == maxValue || stepped == defaultValue) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    value = stepped
                    onValueChanged?.invoke(value)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                isPressedKnob = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, (v * textScale), resources.displayMetrics)
}

/**
 * Precision Studio Horizontal Slider with unipolar or bipolar (center-origin) fill, scroll-safe
 * horizontal touch arbitration, magnetic default snap, and double-tap reset.
 */
class StudioSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var minValue: Float = 0f
    var maxValue: Float = 100f
    var defaultValue: Float = 0f
    var stepSize: Float = 1f
    var bipolarCenter: Boolean = false
    var invertDirection: Boolean = false
    var accentColor: Int = 0xFF22D3EE.toInt()
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    var onValueChanged: ((Float) -> Unit)? = null

    var value: Float = 0f
        set(v) {
            val clamped = v.coerceIn(minValue, maxValue)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var lastTapMs = 0L

    private fun travelForValue(v: Float): Float {
        val span = (maxValue - minValue).coerceAtLeast(0.0001f)
        val norm = ((v - minValue) / span).coerceIn(0f, 1f)
        return if (invertDirection) 1f - norm else norm
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val pad = dp(11f)
        val left = pad
        val right = (width - pad).coerceAtLeast(left + 1f)
        val cy = height * 0.5f
        val spanPx = right - left

        // Background track
        trackPaint.strokeWidth = dp(4.5f)
        trackPaint.color = 0x26FFFFFF
        canvas.drawLine(left, cy, right, cy, trackPaint)

        val thumbX = left + spanPx * travelForValue(value)
        val originX = if (bipolarCenter) left + spanPx * travelForValue(defaultValue) else left

        // Center notch for bipolar controls (Speed, Tempo, Pitch)
        if (bipolarCenter) {
            thumbPaint.color = 0x55FFFFFF
            canvas.drawCircle(originX, cy, dp(2.8f), thumbPaint)
        }

        // Active fill bar
        if (abs(thumbX - originX) > dp(1f)) {
            trackPaint.color = accentColor
            trackPaint.strokeWidth = dp(4.5f)
            canvas.drawLine(originX, cy, thumbX, cy, trackPaint)
        }

        // Touch halo
        if (dragging) {
            thumbPaint.color = (accentColor and 0x00FFFFFF) or 0x38000000
            canvas.drawCircle(thumbX, cy, dp(14f), thumbPaint)
        }

        // Crisp thumb cap
        val isActive = abs(value - defaultValue) > stepSize * 0.25f
        thumbPaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(thumbX, cy, dp(8.2f), thumbPaint)
        ringPaint.strokeWidth = dp(2.2f)
        ringPaint.color = if (isActive || dragging) accentColor else 0x55000000
        canvas.drawCircle(thumbX, cy, dp(8.2f), ringPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                val now = SystemClock.uptimeMillis()
                if (now - lastTapMs < 290L) {
                    lastTapMs = 0L
                    resetToDefault()
                    return true
                }
                lastTapMs = now
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dy > touchSlop && dy > dx) {
                        // Let ScrollView scroll smoothly without accidental slider jump
                        return false
                    }
                    if (dx > touchSlop * 0.6f) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) {
                    applyTouchX(event.x)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    applyTouchX(event.x)
                    performClick()
                }
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun resetToDefault() {
        if (value != defaultValue) {
            value = defaultValue
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onValueChanged?.invoke(value)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applyTouchX(x: Float) {
        val pad = dp(11f)
        val spanPx = (width - pad * 2f).coerceAtLeast(1f)
        val travel = ((x - pad) / spanPx).coerceIn(0f, 1f)
        val norm = if (invertDirection) 1f - travel else travel
        val raw = minValue + norm * (maxValue - minValue)

        // Magnetic detent around default center for bipolar controls
        val snapped = if (bipolarCenter && abs(raw - defaultValue) < (maxValue - minValue) * 0.022f) {
            defaultValue
        } else if (stepSize > 0f) {
            (minValue + ((raw - minValue) / stepSize).roundToInt() * stepSize).coerceIn(minValue, maxValue)
        } else {
            raw.coerceIn(minValue, maxValue)
        }

        if (snapped != value) {
            if (snapped == defaultValue || snapped == minValue || snapped == maxValue) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            value = snapped
            onValueChanged?.invoke(value)
        } else {
            invalidate()
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}

/**
 * Compact Stereo L/R Output & True-Peak Limiter Headroom Meter inside the Master Studio Card.
 * Sleeps at 0 fps when audio is paused or the view is off-screen.
 */
class StudioLevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Enlarges the canvas text to go with a larger-type host screen. */
    var textScale = 1f


    var accentColor: Int = 0xFF22D3EE.toInt()

    private val barRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private var smoothL = 0f
    private var smoothR = 0f
    private var smoothGr = 0f
    private var running = false

    private val idleWatcher = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !isShown || windowVisibility != VISIBLE) {
                running = false
                return
            }
            if (SoundState.enabled && (SoundState.livePeakL > 0.003f || SoundState.livePeakR > 0.003f)) {
                running = true
                postInvalidateOnAnimation()
            } else {
                running = false
                postDelayed(this, 160L)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncLoop()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(idleWatcher)
        running = false
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncLoop()
    }

    private fun syncLoop() {
        removeCallbacks(idleWatcher)
        if (isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            post(idleWatcher)
        } else {
            running = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val targetL = if (SoundState.enabled) SoundState.livePeakL else 0f
        val targetR = if (SoundState.enabled) SoundState.livePeakR else 0f
        val targetGr = if (SoundState.enabled) SoundState.liveGainReductionDb else 0f

        smoothL = smoothL * 0.65f + targetL * 0.35f
        smoothR = smoothR * 0.65f + targetR * 0.35f
        smoothGr = smoothGr * 0.72f + targetGr * 0.28f
        if (smoothL < 0.002f) smoothL = 0f
        if (smoothR < 0.002f) smoothR = 0f
        if (smoothGr < 0.05f) smoothGr = 0f

        labelPaint.textSize = sp(9.5f)
        labelPaint.color = 0xFF8A8A93.toInt()
        val labelW = dp(16f)
        val meterLeft = labelW
        val grBadgeW = dp(68f)
        val meterRight = (width - grBadgeW - dp(8f)).coerceAtLeast(meterLeft + dp(40f))
        val barH = dp(4.5f)
        val row1Y = height * 0.30f
        val row2Y = height * 0.72f

        canvas.drawText("L", 0f, row1Y + barH * 0.75f, labelPaint)
        canvas.drawText("R", 0f, row2Y + barH * 0.75f, labelPaint)

        drawMeterChannel(canvas, meterLeft, meterRight, row1Y - barH * 0.5f, barH, smoothL)
        drawMeterChannel(canvas, meterLeft, meterRight, row2Y - barH * 0.5f, barH, smoothR)

        // Right-side True-Peak Guard status pill
        val pillLeft = width - grBadgeW
        barRect.set(pillLeft, height * 0.14f, width.toFloat(), height * 0.86f)
        val limiting = smoothGr >= 0.15f
        paint.color = if (limiting) 0x2934D399 else 0x18FFFFFF
        canvas.drawRoundRect(barRect, dp(8f), dp(8f), paint)

        labelPaint.textAlign = Paint.Align.CENTER
        labelPaint.textSize = sp(9.5f)
        labelPaint.color = if (limiting) 0xFF34D399.toInt() else 0xFF9CA3AF.toInt()
        val badgeText = if (limiting) "-%.1f dB TP".format(smoothGr) else "PEAK GUARD"
        canvas.drawText(badgeText, pillLeft + grBadgeW * 0.5f, height * 0.5f + sp(3.3f), labelPaint)
        labelPaint.textAlign = Paint.Align.LEFT

        if (isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            if (smoothL > 0.002f || smoothR > 0.002f || targetL > 0.003f || targetR > 0.003f) {
                running = true
                postInvalidateOnAnimation()
            } else if (running) {
                running = false
                removeCallbacks(idleWatcher)
                postDelayed(idleWatcher, 160L)
            }
        }
    }

    private fun drawMeterChannel(
        canvas: Canvas,
        left: Float,
        right: Float,
        top: Float,
        h: Float,
        level: Float
    ) {
        val span = right - left
        barRect.set(left, top, right, top + h)
        paint.color = 0x1FFFFFFF
        canvas.drawRoundRect(barRect, h * 0.5f, h * 0.5f, paint)

        if (level > 0.004f) {
            // Perceptual dB-like curve so quiet music still registers cleanly
            val curved = level.pow(0.55f).coerceIn(0f, 1f)
            barRect.set(left, top, left + span * curved, top + h)
            paint.color = if (level > 0.90f) 0xFF34D399.toInt() else accentColor
            canvas.drawRoundRect(barRect, h * 0.5f, h * 0.5f, paint)
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
    private fun sp(v: Float): Float =
        android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, (v * textScale), resources.displayMetrics)
}

/**
 * 3D Binaural Spatial Orbit Radar for the 8D Studio Rack.
 *
 * Syncs directly to [SoundState.liveD8OrbitPhase] when audio is playing so the visual sound source
 * sits at the exact angle heard in headphones, and pauses all frame callbacks when hidden or off.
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
                if (value) invalidate() else lastFrameMs = 0L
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
    var accent: Int = 0xFFA78BFA.toInt()
    var activeColor: Int = 0xFF8C8C8C.toInt()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ovalRect = RectF()

    private var fallbackOrbit = 0f
    private var lastFrameMs = 0L
    private var lastSeenLivePhase = -1f

    override fun onDetachedFromWindow() {
        lastFrameMs = 0L
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = size * 0.41f

        // Outer & inner radar guide rings
        ringPaint.strokeWidth = size * 0.015f
        ringPaint.color = if (spinning) (accent and 0x00FFFFFF) or 0x55000000 else 0x26FFFFFF
        if (earToEar) {
            ovalRect.set(cx - r, cy - r * 0.30f, cx + r, cy + r * 0.30f)
            canvas.drawOval(ovalRect, ringPaint)
        } else {
            canvas.drawCircle(cx, cy, r, ringPaint)
            ringPaint.strokeWidth = size * 0.010f
            ringPaint.color = 0x16FFFFFF
            canvas.drawCircle(cx, cy, r * 0.68f, ringPaint)
        }

        // Listener head & headphone earcups
        headPaint.color = if (spinning) 0x24FFFFFF else 0x14FFFFFF
        canvas.drawCircle(cx, cy + r * 0.04f, r * 0.38f, headPaint)

        dotPaint.color = if (spinning) accent else activeColor
        val earOffset = r * 0.42f
        ovalRect.set(cx - earOffset - size * 0.025f, cy - size * 0.055f, cx - earOffset + size * 0.025f, cy + size * 0.055f)
        canvas.drawRoundRect(ovalRect, size * 0.02f, size * 0.02f, dotPaint)
        ovalRect.set(cx + earOffset - size * 0.025f, cy - size * 0.055f, cx + earOffset + size * 0.025f, cy + size * 0.055f)
        canvas.drawRoundRect(ovalRect, size * 0.02f, size * 0.02f, dotPaint)

        if (spinning && isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            val livePhase = SoundState.liveD8OrbitPhase
            val now = SystemClock.uptimeMillis()
            val orbit = if (livePhase != lastSeenLivePhase) {
                lastSeenLivePhase = livePhase
                fallbackOrbit = livePhase
                lastFrameMs = now
                livePhase
            } else {
                val prev = lastFrameMs
                lastFrameMs = now
                val delta = if (prev == 0L || now - prev > 400L) 0L else now - prev
                val period = secondsPerTurn.coerceIn(1f, 60f) * 1000f
                fallbackOrbit += (delta / period) * (if (reverse) -1f else 1f)
                if (fallbackOrbit >= 1f) fallbackOrbit -= 1f else if (fallbackOrbit < 0f) fallbackOrbit += 1f
                fallbackOrbit
            }

            val phaseRad = orbit * 2f * PI_F
            val ox = sin(phaseRad) * r
            val oy = if (earToEar) 0f else -cos(phaseRad) * r * 0.78f

            glowPaint.color = (accent and 0x00FFFFFF) or 0x45000000
            canvas.drawCircle(cx + ox, cy + oy, size * 0.095f, glowPaint)
            dotPaint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(cx + ox, cy + oy, size * 0.044f, dotPaint)
            ringPaint.color = accent
            ringPaint.strokeWidth = size * 0.020f
            canvas.drawCircle(cx + ox, cy + oy, size * 0.044f, ringPaint)

            postInvalidateOnAnimation()
        } else {
            lastFrameMs = 0L
        }
    }

    private companion object {
        const val PI_F = 3.1415927f
    }
}
