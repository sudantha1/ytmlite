package com.sonicpulse.music.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.sonicpulse.music.R
import com.sonicpulse.music.player.SoundState
import com.sonicpulse.music.ui.motion.Motion
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The Effects tab, laid out against the reference screenshots: master switch, preset strip, ten-band
 * equalizer, Tone, Speed and the 8D room.
 *
 * It is built in code rather than XML because eleven of the controls are the same three widgets
 * (label, value, slider) with different ranges and formatters. State lives in [SoundState], which
 * also persists it, so this view holds no truth of its own: [refresh] re-pulls everything and can be
 * called at any time. Every edit funnels through [notifyChanged] so the player and the audio chain
 * are updated from one place.
 */
class SoundTabView(context: Context) : ScrollView(context) {

    /** Fires after any edit; the activity pushes the change to the playback service. */
    var onSoundChanged: (() -> Unit)? = null

    /** The "Done" button in the header — the activity decides where to go. */
    var onDone: (() -> Unit)? = null

    private val accent = ContextCompat.getColor(context, R.color.sound_accent)
    private val accentSoft = ContextCompat.getColor(context, R.color.sound_accent_soft)
    private val textPrimary = ContextCompat.getColor(context, R.color.text_primary)
    private val textSecondary = ContextCompat.getColor(context, R.color.text_secondary)
    private val textMuted = ContextCompat.getColor(context, R.color.text_muted)
    private val pillText = ContextCompat.getColor(context, R.color.accent_on_pill)
    private val surface = ContextCompat.getColor(context, R.color.surface_elevated)

    private val body = LinearLayout(context)
    private val sections = LinearLayout(context)
    private val bandViews = ArrayList<BandSliderView>(SoundState.BAND_COUNT)
    private val chipViews = ArrayList<TextView>(SoundState.PRESETS.size)
    private val rows = LinkedHashMap<String, Row>()

    private lateinit var masterSwitch: SwitchCompat
    private lateinit var curve: ResponseCurveView
    private val chipShapes = ArrayList<GradientDrawable>()
    private var pushQueued = false
    private lateinit var bassMiddleSwitch: SwitchCompat
    private lateinit var reverseSwitch: SwitchCompat
    private lateinit var headRing: HeadRingView
    private lateinit var segmentRound: TextView
    private lateinit var segmentEar: TextView
    private var suppress = false

    /** One labelled slider: its value text, its bar and how to translate between the two. */
    private class Row(
        val value: TextView,
        val bar: SeekBar,
        val min: Float,
        val max: Float,
        val show: (Float) -> String,
        val write: (Float) -> Unit,
        val read: () -> Float,
        /** When true, dragging right moves the value down (used by 'Speed of the turn'). */
        val invert: Boolean = false
    )

    init {
        isVerticalScrollBarEnabled = false
        clipToPadding = false
        setPadding(0, 0, 0, dp(150))
        body.orientation = LinearLayout.VERTICAL
        sections.orientation = LinearLayout.VERTICAL
        body.addView(headerRow())
        body.addView(masterRow())
        body.addView(sections)
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        sections.addView(presetStrip())
        sections.addView(sectionTitle("Crystal clarity"))
        sections.addView(clarityCard())
        sections.addView(sectionTitle("Equalizer"))
        sections.addView(equalizerCard())
        sections.addView(hint("Drag a band up or down. Double-tap it to set it back to 0."))
        sections.addView(sectionTitle("Tone"))
        sections.addView(toneCard())
        sections.addView(sectionTitle("Speed"))
        sections.addView(speedCard())
        sections.addView(sectionTitle("8D"))
        sections.addView(eightDCard())
        refresh()
    }

    /** Cards rise in one after another each time the tab is opened. */
    fun playEntrance() {
        for (i in 0 until minOf(sections.childCount, 6)) {
            Motion.enter(sections.getChildAt(i), dyDp = 32f, delay = i * 45L)
        }
    }

    private fun clarityCard(): View {
        val card = card()
        card.addView(TextView(context).apply {
            text = "Clears low-mid mud and opens up vocals and treble."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        addRow(card, "clarity", "Amount", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = {
                SoundState.setClarity(it)
                if (!SoundState.enabled) {
                    SoundState.setEnabled(true)
                    post { refresh() }
                }
            },
            read = { SoundState.clarity })
        return card
    }

    // ---------------------------------------------------------------- header

    private fun headerRow(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(10), dp(2))
        }
        row.addView(TextView(context).apply {
            text = "Effects"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = -0.02f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(textButton("Reset", textSecondary, 14f, bold = true) {
            SoundState.resetAll()
            refresh()
            notifyChanged()
        })
        row.addView(textButton("Done", textPrimary, 14f, bold = true) { onDone?.invoke() })
        return row
    }

    private fun textButton(
        label: String,
        color: Int,
        sizeSp: Float,
        bold: Boolean = false,
        onClick: () -> Unit
    ) = TextView(context).apply {
        text = label
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun masterRow(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(context).apply {
            text = "Sound effects"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        labels.addView(TextView(context).apply {
            text = "Your settings stay when this is off."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(2), 0, 0)
        })
        masterSwitch = toggle { checked ->
            SoundState.setEnabled(checked)
            refresh()
            notifyChanged()
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(masterSwitch, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return row
    }

    // ---------------------------------------------------------------- presets

    private fun presetStrip(): View {
        val strip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(6), dp(14), dp(2))
        }
        SoundState.PRESETS.forEach { preset ->
            val shape = GradientDrawable().apply { cornerRadius = dp(14).toFloat() }
            val chip = TextView(context).apply {
                text = preset.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.BOTTOM or Gravity.START
                setPadding(dp(12), dp(10), dp(12), dp(10))
                maxLines = 2
                background = shape
                isClickable = true
                setOnClickListener {
                    Motion.pop(it, from = 0.9f)
                    SoundState.applyPreset(preset.key)
                    refresh()
                    notifyChanged()
                }
            }
            chipShapes.add(shape)
            chipViews.add(chip)
            strip.addView(chip, LinearLayout.LayoutParams(dp(108), dp(68)).apply { marginEnd = dp(8) })
        }
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(strip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
    }

    // ---------------------------------------------------------------- equalizer

    private fun equalizerCard(): View {
        val card = card()
        curve = ResponseCurveView(context)
        card.addView(curve, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110)))
        val bandRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), dp(8), dp(2), dp(4))
        }
        SoundState.BAND_LABELS.forEachIndexed { index, label ->
            val band = BandSliderView(context).apply {
                caption = label
                accent = this@SoundTabView.accent
                rangeMin = SoundState.BAND_MIN
                rangeMax = SoundState.BAND_MAX
                onValueChange = { value ->
                    SoundState.setBand(index, value)
                    refreshChips()
                    notifyChanged()
                }
            }
            bandViews.add(band)
            bandRow.addView(band, LinearLayout.LayoutParams(0, dp(194), 1f))
        }
        card.addView(bandRow, matchWrap())
        return card
    }

    // ---------------------------------------------------------------- tone / speed

    private fun toneCard(): View {
        val card = card()
        addRow(card, "bass", "Bass boost", 0f, SoundState.BASS_MAX,
            show = { "+%.1f dB".format(it) },
            write = { SoundState.setBassBoost(it) },
            read = { SoundState.bassBoost })
        addRow(card, "reverb", "Reverb", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setReverb(it) },
            read = { SoundState.reverb })
        addRow(card, "drive", "Drive", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setDrive(it) },
            read = { SoundState.drive })
        addRow(card, "width", "Stereo width", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setWidth(it) },
            read = { SoundState.width })
        return card
    }

    private fun speedCard(): View {
        val card = card()
        addRow(card, "vinyl", "Speed (played faster/slower)", SoundState.VINYL_MIN, SoundState.VINYL_MAX,
            show = { "%.2f\u00d7".format(it) },
            write = { SoundState.setVinyl(it) },
            read = { SoundState.vinyl })
        addRow(card, "tempo", "Tempo (pitch kept)", SoundState.VINYL_MIN, SoundState.VINYL_MAX,
            show = { "%.2f\u00d7".format(it) },
            write = { SoundState.setTempo(it) },
            read = { SoundState.tempo })
        addRow(card, "pitch", "Pitch", SoundState.SEMI_MIN, SoundState.SEMI_MAX,
            show = { value ->
                val rounded = value.roundToInt()
                if (rounded == 0) "0 semitones"
                else "%+d %s".format(rounded, if (abs(rounded) == 1) "semitone" else "semitones")
            },
            write = { SoundState.setSemitones(it) },
            read = { SoundState.semitones })
        return card
    }

    // ---------------------------------------------------------------- 8D

    private fun eightDCard(): View {
        val card = card()

        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRing = HeadRingView(context).apply {
            accent = this@SoundTabView.accent
            isClickable = true
            contentDescription = "Toggle 8D"
            setOnClickListener {
                SoundState.setD8(!SoundState.d8On)
                if (SoundState.d8On) SoundState.setEnabled(true)
                refresh()
                notifyChanged()
            }
        }
        head.addView(headRing, LinearLayout.LayoutParams(dp(84), dp(84)).apply { marginEnd = dp(14) })
        head.addView(TextView(context).apply {
            text = "Made for headphones. Tap the circle to turn 8D on or off."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(head, matchWrap().apply { bottomMargin = dp(14) })

        val segment = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(accentSoft)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        segmentRound = segmentTab("Round your head", earToEar = false)
        segmentEar = segmentTab("Ear to ear", earToEar = true)
        segment.addView(segmentRound, LinearLayout.LayoutParams(0, dp(40), 1f))
        segment.addView(segmentEar, LinearLayout.LayoutParams(0, dp(40), 1f))
        card.addView(segment, matchWrap().apply { bottomMargin = dp(4) })

        addRow(card, "d8_amount", "Amount", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setD8Amount(it) },
            read = { SoundState.d8Amount })
        addRow(card, "d8_turn", "Speed of the turn",
            SoundState.TURN_MIN_SECONDS, SoundState.TURN_MAX_SECONDS,
            show = { "%d s a turn".format(it.roundToInt()) },
            write = { SoundState.setD8TurnSeconds(it) },
            read = { SoundState.d8TurnSeconds },
            // The value is a period, so an ordinary slider would read backwards: right has to mean
            // faster. The text still shows the seconds, which is what the number actually is.
            invert = true)
        addRow(card, "d8_rise", "Rise and fall", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setD8RiseFall(it) },
            read = { SoundState.d8RiseFall })
        addRow(card, "d8_room", "Room", 0f, 100f,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setD8Room(it) },
            read = { SoundState.d8Room })

        bassMiddleSwitch = toggle { checked ->
            SoundState.setD8BassMiddle(checked)
            notifyChanged()
        }
        card.addView(switchRow(
            "Bass in the middle",
            "The beat keeps its weight while the rest moves",
            bassMiddleSwitch
        ))
        reverseSwitch = toggle { checked ->
            SoundState.setD8Reverse(checked)
            headRing.reverse = checked
            notifyChanged()
        }
        card.addView(switchRow("Turn the other way", null, reverseSwitch))
        return card
    }

    private fun segmentTab(label: String, earToEar: Boolean) = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        gravity = Gravity.CENTER
        maxLines = 1
        isClickable = true
        setOnClickListener {
            SoundState.setD8EarToEar(earToEar)
            if (!SoundState.d8On) SoundState.setD8(true)
            SoundState.setEnabled(true)
            refresh()
            notifyChanged()
        }
    }

    private fun switchRow(label: String, sub: String?, toggle: SwitchCompat): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(2))
            isClickable = true
            setOnClickListener { toggle.toggle() }
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(context).apply {
            text = label
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        })
        if (sub != null) {
            labels.addView(TextView(context).apply {
                text = sub
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(toggle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return row
    }

    // ---------------------------------------------------------------- shared widgets

    private fun sectionTitle(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        letterSpacing = -0.02f
        setPadding(dp(18), dp(20), dp(18), dp(8))
    }

    private fun hint(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(textMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(dp(18), dp(8), dp(18), 0)
    }

    private fun card() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_settings_card)
        setPadding(dp(16), dp(16), dp(16), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(14); marginEnd = dp(14) }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun toggle(onToggle: (Boolean) -> Unit) = SwitchCompat(context).apply {
        setOnCheckedChangeListener { _, checked -> if (!suppress) onToggle(checked) }
        thumbTintList = ColorStateList.valueOf(textPrimary)
        trackTintList = ColorStateList.valueOf(accentSoft)
    }

    private fun addRow(
        parent: LinearLayout,
        key: String,
        label: String,
        min: Float,
        max: Float,
        show: (Float) -> String,
        write: (Float) -> Unit,
        read: () -> Float,
        invert: Boolean = false
    ) {
        val block = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val value = TextView(context).apply {
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.END
            setPadding(dp(10), 0, 0, 0)
        }
        top.addView(TextView(context).apply {
            text = label
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(value, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        block.addView(top)

        val bar = SeekBar(context).apply {
            // this.max: the enclosing addRow() also has a `max` parameter, and locals shadow
            // an implicit receiver in Kotlin.
            this.max = SLIDER_STEPS
            progressDrawable = ContextCompat.getDrawable(
                this@SoundTabView.context, R.drawable.seekbar_sound
            )
            thumb = ContextCompat.getDrawable(this@SoundTabView.context, R.drawable.thumb_sound)
            splitTrack = false
            setPadding(0, dp(10), 0, dp(4))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    val mapped = if (invert) max - (max - min) * progress / SLIDER_STEPS
                    else min + (max - min) * progress / SLIDER_STEPS
                    value.text = show(mapped)
                    if (fromUser && !suppress) {
                        write(mapped)
                        refreshChips()
                        notifyChanged()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        block.addView(bar, matchWrap())
        rows[key] = Row(value, bar, min, max, show, write, read, invert)
        parent.addView(block, matchWrap())
    }

    // ---------------------------------------------------------------- state

    /** Re-pulls every value from [SoundState] and repaints, without firing any callback. */
    fun refresh() {
        suppress = true
        val on = SoundState.enabled
        masterSwitch.isChecked = on
        sections.animate().alpha(if (on) 1f else 0.55f).setDuration(Motion.ms(220L)).start()
        val gains = SoundState.bandGains()
        bandViews.forEachIndexed { index, view ->
            view.valueDb = gains[index]
            view.dimmed = !on
        }
        rows.values.forEach { row ->
            val value = row.read()
            val span = row.max - row.min
            val travel = if (row.invert) (row.max - value) / span else (value - row.min) / span
            row.bar.progress = (travel * SLIDER_STEPS).roundToInt().coerceIn(0, SLIDER_STEPS)
            row.value.text = row.show(value)
        }
        bassMiddleSwitch.isChecked = SoundState.d8BassMiddle
        reverseSwitch.isChecked = SoundState.d8Reverse
        headRing.spinning = on && SoundState.d8On
        headRing.earToEar = SoundState.d8EarToEar
        headRing.secondsPerTurn = SoundState.d8TurnSeconds
        headRing.reverse = SoundState.d8Reverse
        paintSegment(segmentRound, !SoundState.d8EarToEar)
        paintSegment(segmentEar, SoundState.d8EarToEar)
        refreshChips()
        suppress = false
    }

    private fun paintSegment(tab: TextView, selected: Boolean) {
        tab.setTextColor(if (selected) textPrimary else textMuted)
        tab.setTypeface(
            tab.typeface,
            if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
        tab.background = if (selected) GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(surface)
        } else null
    }

    private fun refreshChips() {
        val current = SoundState.presetKey
        chipViews.forEachIndexed { index, chip ->
            val selected = SoundState.enabled && SoundState.PRESETS[index].key == current
            chip.setTextColor(if (selected) pillText else textPrimary)
            chipShapes[index].setColor(if (selected) textPrimary else surface)
        }
        curve.update(SoundState.enabled)
    }

    /** Sliders fire many times per frame; the player only needs to hear about it once. */
    private fun notifyChanged() {
        if (pushQueued) return
        pushQueued = true
        postOnAnimation {
            pushQueued = false
            onSoundChanged?.invoke()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val SLIDER_STEPS = 1000
    }
}
