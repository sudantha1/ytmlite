package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * A three-row wheel for the sleep timer sheet.
 *
 * android.widget.NumberPicker was tried first and abandoned: its text size lives in a private
 * styleable, so the digits came out at the platform's default instead of the large centre digit the
 * reference shows, and scaling the view afterwards only magnified whichever single row fitted inside
 * the widget's own bounds — the dimmed neighbours never drew at all. Drawing the three rows directly
 * is less code than fighting that, gives the reference's typography (big centre digit, small cut-off
 * neighbours), and keeps the same interaction: drag vertically to change the value, or tap a neighbour
 * to step to it.
 *
 * The view owns no background on purpose. The sheet puts it inside a black card and clips it, so the
 * outer rows are trimmed by the card edge the way the reference trims them.
 */
class SleepWheelView(
    context: Context,
    private val label: String
) : LinearLayout(context) {

    private val rowHeight = dp(46)
    private val pitch = rowHeight.toFloat()

    private val aboveRow = wheelRow(24f, 0.34f, Typeface.NORMAL)
    private val centerRow = wheelRow(42f, 1f, Typeface.BOLD)
    private val belowRow = wheelRow(24f, 0.34f, Typeface.NORMAL)

    private var lowest = 0
    private var highest = 23
    private var current = 0

    /** Cumulative drag distance not yet rounded into a step. */
    private var pending = 0f
    private var lastY = 0f

    /** Fired after every committed change so the caller can react without polling. */
    var onValueChanged: ((Int) -> Unit)? = null

    val value: Int
        get() = current

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        isClickable = true
        contentDescription = label
        addView(aboveRow, rowParams())
        addView(centerRow, rowParams())
        addView(belowRow, rowParams())
    }

    fun setRange(from: Int, to: Int, initial: Int) {
        lowest = from
        highest = to.coerceAtLeast(from)
        current = initial.coerceIn(lowest, highest)
        render()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        isClickable = enabled
        alpha = if (enabled) 1f else 0.4f
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pending = 0f
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                // Dragging up pulls the row underneath into place, hence the negated delta.
                pending += lastY - event.y
                lastY = event.y
                val steps = (pending / pitch).roundToInt()
                if (steps != 0) {
                    pending -= steps * pitch
                    applySteps(steps)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                // A tap on a neighbour steps one place; a tap on the centre does nothing, which keeps
                // the wheel from moving when someone is only trying to focus the sheet.
                val third = height / 3f
                if (event.y < third) applySteps(-1)
                else if (event.y > 2 * third) applySteps(1)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    // A clickable view without an explicit handler still needs this for accessibility services.
    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applySteps(steps: Int) {
        val span = highest - lowest + 1
        if (span <= 1) return
        // The reference wheel wraps: 23 is followed by 0 and preceded by 22, so the value can only
        // ever land inside the range without any clamping bookkeeping.
        val next = (((current + steps - lowest) % span) + span) % span + lowest
        if (next == current) return
        current = next
        render()
        onValueChanged?.invoke(current)
    }

    private fun render() {
        centerRow.text = format(current)
        aboveRow.text = format(wrapped(current - 1))
        belowRow.text = format(wrapped(current + 1))
    }

    private fun wrapped(v: Int): Int {
        val span = highest - lowest + 1
        if (span <= 1) return lowest
        return (((v - lowest) % span) + span) % span + lowest
    }

    /** Both wheels read two digits in the reference ("23 / 00 / 01"), which also stops the column
     *  width from jittering as the values pass through single digits. */
    private fun format(v: Int): String = "%02d".format(v)

    private fun wheelRow(size: Float, rowAlpha: Float, style: Int) = TextView(context).apply {
        setTextColor(Color.WHITE)
        alpha = rowAlpha
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTypeface(typeface, style)
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
    }

    private fun rowParams() = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()
}
