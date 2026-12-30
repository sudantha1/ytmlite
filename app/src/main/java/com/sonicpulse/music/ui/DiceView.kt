package com.sonicpulse.music.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/** Metrolist's speed dial die: flat pips on a tinted tile that spins and squashes when rolled. */
class DiceView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var face = 5
    private var progress = 0f
    private var rolling = false

    fun roll(onDone: () -> Unit) {
        if (rolling) return
        rolling = true
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 550
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    progress = 0f
                    face = (1..6).filter { it != face }.random()
                    rolling = false
                    invalidate()
                    onDone()
                }
            })
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val side = minOf(width, height).toFloat()
        val corner = 12 * resources.displayMetrics.density
        paint.color = AppTint.scheme.pill
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), corner, corner, paint)

        val cx = width / 2f
        val cy = height / 2f
        val stretch = sin(progress * 2 * PI).toFloat()
        canvas.save()
        canvas.rotate(progress * 360f, cx, cy)
        canvas.scale(1f + stretch * 0.18f, 1f - stretch * 0.14f, cx, cy)
        paint.color = AppTint.scheme.text
        // Pips sit on a 3 x 3 grid, numbered row by row.
        val pips = when (face) {
            1 -> listOf(4)
            2 -> listOf(0, 8)
            3 -> listOf(0, 4, 8)
            4 -> listOf(0, 2, 6, 8)
            5 -> listOf(0, 2, 4, 6, 8)
            else -> listOf(0, 2, 3, 5, 6, 8)
        }
        val radius = side * (15f / 123f) / 2f
        val spacing = side * (25f / 123f)
        pips.forEach { canvas.drawCircle(cx + (it % 3 - 1) * spacing, cy + (it / 3 - 1) * spacing, radius, paint) }
        canvas.restore()
    }
}
