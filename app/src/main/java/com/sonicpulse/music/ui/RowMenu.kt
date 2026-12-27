package com.sonicpulse.music.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.sonicpulse.music.R

/** One line of a row menu: label, glyph, glyph colour, and what pressing it does. */
data class RowAction(
    val label: String,
    @DrawableRes val iconRes: Int,
    val tint: Int,
    val run: () -> Unit
)

/**
 * The app's rounded row menu: one place for the card, the row tints and the dismiss behaviour.
 *
 * Extracted from NowPlayingActivity rather than reimplemented here because the details are what make it
 * read as designed rather than as a default popup: the card shape goes on the window background (that is
 * what PopupWindow draws its shadow and clipped backdrop from, so putting it on the content view gives a
 * flat rectangle with no depth), the panel is right-aligned against the three-dot button so it grows into
 * the list instead of off the screen edge, and `PopupMenu` itself is not used at all because its layout
 * cannot be restyled.
 */
object RowMenu {

    private const val WIDTH_DP = 216

    fun show(activity: Activity, anchor: View, actions: List<RowAction>) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        // (View, int, int, boolean) is the signature that takes a focusable flag — the three-argument
        // (int, int, boolean) overload does not exist.
        val popup = PopupWindow(
            card, dp(WIDTH_DP), ViewGroup.LayoutParams.WRAP_CONTENT, true
        ).apply {
            setBackgroundDrawable(ContextCompat.getDrawable(activity, R.drawable.bg_menu_card))
            elevation = dp(16).toFloat()
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        }
        val rippleId = android.util.TypedValue().let { outValue ->
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            outValue.resourceId
        }
        actions.forEachIndexed { index, action ->
            if (index > 0) {
                card.addView(
                    View(activity).apply { setBackgroundColor(0x14FFFFFF) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        topMargin = dp(3); bottomMargin = dp(3)
                        marginStart = dp(10); marginEnd = dp(10)
                    }
                )
            }
            card.addView(
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    if (rippleId != 0) setBackgroundResource(rippleId) else setBackgroundColor(Color.TRANSPARENT)
                    setPadding(dp(12), dp(13), dp(14), dp(13))
                    addView(
                        ImageView(activity).apply {
                            setImageResource(action.iconRes)
                            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(action.tint))
                        },
                        LinearLayout.LayoutParams(dp(19), dp(19))
                    )
                    addView(
                        TextView(activity).apply {
                            text = action.label
                            textSize = 15f
                            setTextColor(Color.WHITE)
                            setPadding(dp(13), 0, 0, 0)
                        },
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    )
                    setOnClickListener {
                        popup.dismiss()
                        action.run()
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        // Right-aligned on the anchor rather than left-aligned, so the card grows into the list instead of
        // off the edge of the screen.
        if (!com.sonicpulse.music.ui.motion.Motion.enabled) popup.animationStyle = 0
        popup.showAsDropDown(anchor, -(dp(WIDTH_DP) - anchor.width), -dp(12))
        card.startAnimation(android.view.animation.AlphaAnimation(0f, 1f).apply { duration = com.sonicpulse.music.ui.motion.Motion.ms(130L) })
    }
}
