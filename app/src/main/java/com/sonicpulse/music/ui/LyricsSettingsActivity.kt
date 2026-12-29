package com.sonicpulse.music.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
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

    /** The rounded card that new rows are added to. */
    private lateinit var card: LinearLayout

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
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        val scroll = ScrollView(this).apply { addView(content) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg_dark))
            addView(scroll, LinearLayout.LayoutParams(-1, -1))
        }
        // Padding the root keeps the list clear of the status and navigation bars while scrolling.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
        render()
    }

    private fun render() {
        content.removeAllViews()
        titleBar()

        section("Behaviour")
        toggle("Word-by-word sync", "Highlight each word when a source has it", LyricsSettings.preferWordSync) {
            LyricsSettings.preferWordSync = it
        }
        toggle("Line on player", "Show the current line under the artwork", LyricsSettings.showOnPlayer) {
            LyricsSettings.showOnPlayer = it
        }
        toggle("Auto scroll", "Follow the song", LyricsSettings.autoScroll) { LyricsSettings.autoScroll = it }
        toggle("Tap to seek", "Tap a line to jump there", LyricsSettings.tapToSeek) { LyricsSettings.tapToSeek = it }
        toggle("Keep screen on", "While the lyrics are open", LyricsSettings.keepScreenOn) {
            LyricsSettings.keepScreenOn = it
        }

        section("Appearance")
        toggle("Centre the text", null, LyricsSettings.centered) {
            LyricsSettings.centered = it
            render()
        }
        stepper("Text size", "${LyricsSettings.textSizeSp}") { LyricsSettings.textSizeSp += it * 2 }
        stepper("Line spacing", "${LyricsSettings.lineGapDp}") { LyricsSettings.lineGapDp += it * 2 }
        add(TextView(this).apply {
            text = "The quick brown fox\nජීවිතය ලස්සනයි"
            textSize = LyricsSettings.textSizeSp.toFloat()
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_primary))
            gravity = if (LyricsSettings.centered) Gravity.CENTER_HORIZONTAL else Gravity.START
            setLineSpacing(dp(LyricsSettings.lineGapDp) * 2f, 1f)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        })

        section("Timing")
        stepper("Offset for all songs", "%+.1fs".format(LyricsSettings.globalOffsetMs / 1000f)) {
            LyricsSettings.globalOffsetMs += it * 100
        }
        note("A positive offset shows lyrics earlier.")

        section("Sources")
        note("All enabled sources are asked at once. When two answer equally well, the higher one wins.")
        val order = LyricsSettings.order
        fun move(from: Int, to: Int) {
            if (to !in order.indices) return
            LyricsSettings.order = order.toMutableList().apply { add(to, removeAt(from)) }
            render()
        }
        order.forEachIndexed { index, source ->
            val row = row()
            row.addView(TextView(this).apply {
                text = "${index + 1}"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(getColor(R.color.text_secondary))
            }, LinearLayout.LayoutParams(dp(24), -2))
            row.addView(label(source.label, source.info), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(button("▲") { move(index, index - 1) })
            row.addView(button("▼") { move(index, index + 1) })
            row.addView(MaterialSwitch(this).apply {
                isChecked = LyricsSettings.isEnabled(source)
                setOnCheckedChangeListener { _, checked -> LyricsSettings.setEnabled(source, checked) }
            })
            add(row)
        }

        section("Storage")
        add(row().apply {
            addView(label("Clear saved lyrics", "They are downloaded again next time"), LinearLayout.LayoutParams(0, -2, 1f))
            setOnClickListener {
                LyricsRepository.clear()
                Toast.makeText(context, "Saved lyrics cleared", Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun titleBar() {
        content.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
            addView(button("‹") { finish() }.apply { textSize = 24f }, LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(TextView(context).apply {
                text = "Lyrics"
                textSize = 24f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(getColor(R.color.text_primary))
                setPadding(dp(14), 0, 0, 0)
            })
        })
    }

    private fun section(title: String) {
        content.addView(TextView(this).apply {
            text = title.uppercase()
            textSize = 12f
            letterSpacing = 0.08f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text_secondary))
            setPadding(dp(6), dp(22), 0, dp(8))
        })
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0x14FFFFFF, 22)
            setPadding(0, dp(4), 0, dp(4))
        }
        content.addView(card)
    }

    private fun add(view: View) {
        card.addView(view)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    private fun note(text: String) {
        add(TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(dp(16), dp(6), dp(16), dp(10))
        })
    }

    private fun row() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(58)
        setPadding(dp(16), dp(8), dp(12), dp(8))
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
        add(row)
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
        add(row)
    }

    private fun button(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(getColor(R.color.text_primary))
        background = rounded(0x1FFFFFFF, 18)
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
