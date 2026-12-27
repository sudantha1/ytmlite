package com.sonicpulse.music.ui.motion

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatSeekBar
import kotlin.math.PI
import kotlin.math.sin

/**
 * The signature control: the played part is a travelling wave while music plays and settles flat
 * when paused or while the listener is dragging. Touch handling and accessibility stay SeekBar's.
 */
class WaveSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatSeekBar(context, attrs) {
    private val density = resources.displayMetrics.density
    private val played = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 4f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val rest = Paint(played).apply { color = 0x3DFFFFFF }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val path = Path()

    private var phase = 0f
    private var amplitude = 0f
    private var dragging = false
    private var amplitudeAnimator: ValueAnimator? = null
    private val travel = ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
        duration = 1300L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    var waveColor: Int
        get() = played.color
        set(value) {
            played.color = value
            knob.color = value
            invalidate()
        }

    var isWaving: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            update()
        }

    private fun update() {
        val on = isWaving && !dragging && Motion.enabled
        if (on && isAttachedToWindow && !travel.isStarted) travel.start()
        amplitudeAnimator?.cancel()
        amplitudeAnimator = ValueAnimator.ofFloat(amplitude, if (on) 1f else 0f).apply {
            duration = 320L
            addUpdateListener {
                amplitude = it.animatedValue as Float
                if (!on && amplitude == 0f) travel.cancel()
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isWaving) update()
    }

    override fun onDetachedFromWindow() {
        travel.cancel()
        amplitudeAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val pressedNow = isPressed
        // AppCompat calls this from its constructor, before the fields above exist.
        @Suppress("SENSELESS_COMPARISON")
        if (travel != null && pressedNow != dragging) {
            dragging = pressedNow
            update()
        }
    }

    @Synchronized
    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val mid = height / 2f
        val fraction = if (max > 0) progress.toFloat() / max else 0f
        val x = left + (right - left) * fraction

        if (x < right) canvas.drawLine(x, mid, right, mid, rest)

        path.reset()
        path.moveTo(left, mid)
        val length = 34f * density
        val swing = 4.5f * density * amplitude
        var px = left
        while (px < x) {
            // Ease the wave in from the start so the line does not begin mid-swing.
            val ramp = ((px - left) / length).coerceAtMost(1f)
            path.lineTo(px, mid + sin((px - left) / length * 2 * PI.toFloat() - phase) * swing * ramp)
            px += 2f * density
        }
        canvas.drawPath(path, played)

        val knobW = if (dragging) 4.5f * density else 3f * density
        val knobH = if (dragging) 14f * density else 10f * density
        canvas.drawRoundRect(x - knobW, mid - knobH, x + knobW, mid + knobH, knobW, knobW, knob)
    }
}
