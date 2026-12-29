package com.sonicpulse.music.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.sonicpulse.music.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The breathing two-layer blob with a microphone in it. [level] (0..1) is the current loudness. */
class MicBlobView(context: Context, private val outer: Int, private val inner: Int, private val ink: Int) :
    View(context) {
    var level = 0f
    var active = false
    private var phase = 0f
    private var smooth = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val mic = ContextCompat.getDrawable(context, R.drawable.ic_mic)!!.mutate().apply { setTint(ink) }
    private val animator = ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
        duration = 4_000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            smooth += (level - smooth) * 0.2f
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    private fun blob(canvas: Canvas, radius: Float, wobble: Float, shift: Float, color: Int) {
        path.reset()
        val steps = 72
        for (i in 0..steps) {
            val a = 2 * PI.toFloat() * i / steps
            val r = radius * (1f + wobble * (sin(2 * a + phase + shift) + 0.6f * sin(3 * a - phase * 2 + shift)))
            val x = width / 2f + r * cos(a)
            val y = height / 2f + r * sin(a)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        paint.color = color
        canvas.drawPath(path, paint)
    }

    override fun onDraw(canvas: Canvas) {
        val base = min(width, height) / 2f * 0.8f
        val grow = if (active) 1f + smooth * 0.14f else 1f
        val wobble = if (active) 0.025f + smooth * 0.04f else 0.012f
        blob(canvas, base * grow, wobble, 0f, outer)
        blob(canvas, base * 0.62f * grow, wobble, 2f, inner)
        val size = (base * 0.42f).toInt()
        mic.setBounds((width - size) / 2, (height - size) / 2, (width + size) / 2, (height + size) / 2)
        mic.draw(canvas)
    }
}

/** A row of rounded bars that follows the microphone. */
class LevelBarsView(context: Context, private val color: Int) : View(context) {
    private val levels = FloatArray(21)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun push(level: Float) {
        System.arraycopy(levels, 1, levels, 0, levels.size - 1)
        levels[levels.size - 1] = level
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        paint.color = color
        val slot = width / levels.size.toFloat()
        val bar = slot * 0.55f
        levels.forEachIndexed { i, level ->
            val h = height * (0.3f + 0.7f * level.coerceIn(0f, 1f))
            val x = i * slot + (slot - bar) / 2
            canvas.drawRoundRect(x, (height - h) / 2, x + bar, (height + h) / 2, bar / 2, bar / 2, paint)
        }
    }
}
