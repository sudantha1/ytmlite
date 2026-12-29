package com.sonicpulse.music.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.widget.ImageView
import android.widget.LinearLayout
import com.sonicpulse.music.R

/** The one back control for screens built in code: a Material arrow in a soft round touch target. */
fun backButton(context: Context, onClick: () -> Unit): ImageView {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
    return ImageView(context).apply {
        setImageResource(R.drawable.ic_arrow_back)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), circle(0x14FFFFFF), circle(-1))
        contentDescription = "Back"
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        setOnClickListener { onClick() }
    }
}
