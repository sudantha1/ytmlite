package com.sonicpulse.music.ui

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.sonicpulse.music.R
import com.sonicpulse.music.data.lyrics.LyricsRepository
import com.sonicpulse.music.data.lyrics.LyricsSettings

/** Lyrics display options, timing and the order of the lyrics sources. */
class LyricsSettingsActivity : AppCompatActivity() {

    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        LyricsSettings.init(this)
        LyricsRepository.init(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg_dark))
            clipToPadding = false
            addView(content)
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        setContentView(scroll)
        render()
    }

    private fun render() {
        content.removeAllViews()
        header("Lyrics settings", 22f)

        header("Display", 15f)
        toggle("Prefer word-by-word sync", "Highlight each word when a source has it", LyricsSettings.preferWordSync) {
            LyricsSettings.preferWordSync = it
        }
        toggle("Show current line on player", null, LyricsSettings.showOnPlayer) { LyricsSettings.showOnPlayer = it }
        toggle("Auto scroll", null, LyricsSettings.autoScroll) { LyricsSettings.autoScroll = it }
        toggle("Tap a line to seek", null, LyricsSettings.tapToSeek) { LyricsSettings.tapToSeek = it }
        toggle("Keep screen on", "While the lyrics are open", LyricsSettings.keepScreenOn) {
            LyricsSettings.keepScreenOn = it
        }
        toggle("Centre the text", null, LyricsSettings.centered) { LyricsSettings.centered = it }
        stepper("Text size", "${LyricsSettings.textSizeSp}") { LyricsSettings.textSizeSp += it * 2 }
        stepper("Line spacing", "${LyricsSettings.lineGapDp}") { LyricsSettings.lineGapDp += it * 2 }
        stepper("Timing offset (all songs)", "%+.1fs".format(LyricsSettings.globalOffsetMs / 1000f)) {
            LyricsSettings.globalOffsetMs += it * 100
        }
        note("A positive offset shows lyrics earlier.")

        header("Sources (top is tried first)", 15f)
        val order = LyricsSettings.order
        order.forEachIndexed { index, source ->
            val row = row()
            row.addView(label(source.label, source.info), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(button("▲") {
                if (index > 0) {
                    LyricsSettings.order = order.toMutableList().apply { add(index - 1, removeAt(index)) }
                    render()
                }
            })
            row.addView(MaterialSwitch(this).apply {
                isChecked = LyricsSettings.isEnabled(source)
                setOnCheckedChangeListener { _, checked -> LyricsSettings.setEnabled(source, checked) }
            })
            content.addView(row)
        }

        header("Storage", 15f)
        content.addView(button("Clear saved lyrics") {
            LyricsRepository.clear()
            Toast.makeText(this, "Saved lyrics cleared", Toast.LENGTH_SHORT).show()
        })
    }

    private fun header(text: String, size: Float) {
        content.addView(TextView(this).apply {
            this.text = text
            textSize = size
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(16), 0, dp(6))
        })
    }

    private fun note(text: String) {
        content.addView(TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
        })
    }

    private fun row() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun label(title: String, subtitle: String?): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context).apply {
            text = title
            textSize = 14.5f
            setTextColor(getColor(R.color.text_primary))
        })
        if (subtitle != null) addView(TextView(context).apply {
            text = subtitle
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
        })
    }

    private fun toggle(title: String, subtitle: String?, value: Boolean, save: (Boolean) -> Unit) {
        val row = row()
        val switch = MaterialSwitch(this).apply {
            isChecked = value
            setOnCheckedChangeListener { _, checked -> save(checked) }
        }
        row.addView(label(title, subtitle), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(switch)
        row.setOnClickListener { switch.toggle() }
        content.addView(row)
    }

    private fun stepper(title: String, value: String, change: (Int) -> Unit) {
        val row = row()
        row.addView(label(title, null), LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button("−") { change(-1); render() })
        row.addView(TextView(this).apply {
            text = value
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.text_primary))
            minWidth = dp(56)
        })
        row.addView(button("+") { change(1); render() })
        content.addView(row)
    }

    private fun button(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(getColor(R.color.text_primary))
        setBackgroundResource(R.drawable.bg_settings_option)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
