package com.sonicpulse.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.sonicpulse.music.R
import com.sonicpulse.music.player.SoundState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Redesigned SonicPulse Sound Studio (Effects Tab & Quick Studio Sheet).
 *
 * Exposes the 64-bit Crystal Mastering DSP chain with:
 * - Instant A/B Hold-to-Compare dry/wet auditioning
 * - Master Engine card with live stereo L/R output & True-Peak Guard telemetry
 * - 18 researched audiophile/spatial/genre presets + user-saved custom presets
 * - Zero-latency rack category filter pills (All, EQ & Macro, Crystal & Voice, Deep Bass,
 *   Space & Stage, 8D Orbit, Speed & 432Hz)
 * - 4-dial tactile hardware macro console + 10-band live frequency-response spline & spectrum EQ
 * - Detailed precision racks with scroll-safe sliders and double-tap reset on every parameter
 */
class SoundTabView(
    context: Context,
    private val showDoneButton: Boolean = false
) : ScrollView(context) {

    /** Fires after any edit so the host Activity syncs PlaybackParameters & offload state. */
    var onSoundChanged: (() -> Unit)? = null

    /** Optional close callback when hosted inside a modal sheet. */
    var onDone: (() -> Unit)? = null

    // The Effect tab follows the search tab and tab bar: the cover's tint and larger type.
    // The quick sheet over the player (with a Done button) keeps the dark studio look.
    val scheme: AppTint.Scheme? = if (showDoneButton) null else AppTint.scheme
    private val textScale = if (showDoneButton) 1f else 1.15f

    private fun studio(id: Int, tinted: (AppTint.Scheme) -> Int) =
        scheme?.let(tinted) ?: ContextCompat.getColor(context, id)

    private fun soft(color: Int) = (color and 0x00FFFFFF) or 0x29000000

    private val cardColor = studio(R.color.studio_card) { it.card }
    private val cardElevated = studio(R.color.studio_card_elevated) {
        androidx.core.graphics.ColorUtils.blendARGB(it.card, it.pill, 0.45f)
    }
    private val cardStroke = studio(R.color.studio_stroke) { Color.TRANSPARENT }

    private val cyan = studio(R.color.studio_cyan) { it.accent }
    private val cyanSoft = studio(R.color.studio_cyan_soft) { soft(it.accent) }
    private val coral = studio(R.color.studio_coral) { it.strong }
    private val coralSoft = studio(R.color.studio_coral_soft) { soft(it.strong) }
    private val violet = studio(R.color.studio_violet) { it.accent }
    private val violetSoft = studio(R.color.studio_violet_soft) { soft(it.accent) }
    private val mint = studio(R.color.studio_mint) { it.accent }
    private val mintSoft = studio(R.color.studio_mint_soft) { soft(it.accent) }

    private val textPrimary = studio(R.color.text_primary) { it.text }
    private val textSecondary = studio(R.color.text_secondary) { it.muted }
    private val textMuted = studio(R.color.text_muted) { it.muted }
    private val pillDarkText = studio(R.color.accent_on_pill) { it.onAccent }
    private val body = LinearLayout(context)
    private val sections = LinearLayout(context)
    private val presetStripContainer = LinearLayout(context)

    private val rows = LinkedHashMap<String, SliderRow>()
    private val presetChipViews = ArrayList<Pair<String, TextView>>()
    private var cachedCustomPresetSignature = ""
    private var lastPaintedPresetKey = ""
    private var lastPaintedPresetEnabled: Boolean? = null
    private val categoryTabs = ArrayList<Pair<StudioCategory, TextView>>()
    private val rackSections = ArrayList<Pair<Set<StudioCategory>, View>>()
    private val speedQuickChips = ArrayList<Pair<Float, TextView>>()

    private lateinit var tvHeaderStatus: TextView
    private lateinit var btnAbCompare: TextView
    private lateinit var masterSwitch: SwitchCompat
    private lateinit var tvChainSummary: TextView
    private lateinit var levelMeter: StudioLevelMeterView
    private lateinit var tvPresetSubtitle: TextView

    private lateinit var knobClarity: StudioKnobView
    private lateinit var knobSubBass: StudioKnobView
    private lateinit var knobPunch: StudioKnobView
    private lateinit var knobReverb: StudioKnobView
    private lateinit var eqView: StudioEqualizerView

    private lateinit var headRing: HeadRingView
    private lateinit var btnD8Pill: TextView
    private lateinit var segmentRound: TextView
    private lateinit var segmentEar: TextView
    private lateinit var bassMiddleSwitch: SwitchCompat
    private lateinit var reverseSwitch: SwitchCompat
    private lateinit var tuning432Switch: SwitchCompat

    private var activeCategory = StudioCategory.ALL
    private var suppress = false
    private var visualizerAcquired = false

    private enum class StudioCategory(val label: String) {
        ALL("All Racks"),
        EQ_MACRO("EQ & Macro"),
        CRYSTAL("Crystal & Voice"),
        BASS("Deep Bass"),
        SPACE("Space & Stage"),
        D8("8D Orbit"),
        SPEED("Speed & 432Hz")
    }

    private class SliderRow(
        val valueLabel: TextView,
        val slider: StudioSliderView,
        val accent: Int,
        val show: (Float) -> String,
        val read: () -> Float
    )

    init {
        SoundState.init(context)
        scheme?.let { setBackgroundColor(it.background) }
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
        setPadding(0, 0, 0, dp(if (showDoneButton) 44 else 148))

        body.orientation = LinearLayout.VERTICAL
        sections.orientation = LinearLayout.VERTICAL

        body.addView(buildTopHeader())
        body.addView(buildMasterEngineCard())
        body.addView(sections)
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        sections.addView(buildPresetSection())
        sections.addView(buildCategoryBar())

        registerRack(setOf(StudioCategory.EQ_MACRO), buildMacroConsoleCard())
        registerRack(setOf(StudioCategory.EQ_MACRO), buildEqualizerCard())
        registerRack(setOf(StudioCategory.CRYSTAL), buildCrystalDynamicsCard())
        registerRack(setOf(StudioCategory.BASS), buildDeepBassCard())
        registerRack(setOf(StudioCategory.SPACE), buildSpatialStageCard())
        registerRack(setOf(StudioCategory.D8), buildEightDCard())
        registerRack(setOf(StudioCategory.SPEED), buildSpeedTuningCard())

        applyCategoryFilter()
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncVisualizerSubscription()
    }

    override fun onDetachedFromWindow() {
        if (SoundState.previewBypass) {
            SoundState.setPreviewBypass(false)
            onSoundChanged?.invoke()
        }
        releaseVisualizerIfHeld()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncVisualizerSubscription()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncVisualizerSubscription()
    }

    private fun syncVisualizerSubscription() {
        val visibleNow = isAttachedToWindow && isShown && windowVisibility == VISIBLE
        if (visibleNow && !visualizerAcquired) {
            SoundState.acquireVisualizer()
            visualizerAcquired = true
        } else if (!visibleNow && visualizerAcquired) {
            releaseVisualizerIfHeld()
        }
    }

    private fun releaseVisualizerIfHeld() {
        if (visualizerAcquired) {
            SoundState.releaseVisualizer()
            visualizerAcquired = false
        }
    }

    private fun registerRack(categories: Set<StudioCategory>, view: View) {
        rackSections.add(categories to view)
        sections.addView(view)
    }

    // ================================================================ 1. STUDIO TOP BAR

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTopHeader(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(8))
        }

        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = "Sound Studio"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = -0.02f
        })
        tvHeaderStatus = TextView(context).apply {
            text = "64-bit Crystal Mastering DSP"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * textScale)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvHeaderStatus)
        row.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Momentary A/B Hold-to-Compare pill button
        btnAbCompare = pillActionButton("A/B", textSecondary, cardElevated).apply {
            contentDescription = "Hold to compare raw dry audio"
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (SoundState.enabled) {
                            SoundState.setPreviewBypass(true)
                            paintAbButton(holding = true)
                            notifyChanged()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (SoundState.previewBypass) {
                            SoundState.setPreviewBypass(false)
                            paintAbButton(holding = false)
                            notifyChanged()
                        }
                        if (ev.actionMasked == MotionEvent.ACTION_UP) performClick()
                        true
                    }
                    else -> false
                }
            }
        }
        row.addView(btnAbCompare, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
        ).apply { marginEnd = dp(8) })

        val btnReset = pillActionButton("Reset", textSecondary, cardElevated).apply {
            setOnClickListener {
                SoundState.resetAll()
                refresh()
                notifyChanged()
                Toast.makeText(context, "Studio reset to Flat reference", Toast.LENGTH_SHORT).show()
            }
        }
        row.addView(btnReset, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
        ).apply { if (showDoneButton) marginEnd = dp(8) })

        if (showDoneButton) {
            val btnClose = pillActionButton("Done", pillDarkText, cyan, bold = true).apply {
                setOnClickListener { onDone?.invoke() }
            }
            row.addView(btnClose, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)
            ))
        }

        return row
    }

    private fun paintAbButton(holding: Boolean) {
        if (holding) {
            btnAbCompare.text = "DRY"
            btnAbCompare.setTextColor(pillDarkText)
            btnAbCompare.background = roundedRect(dp(17f), coral)
        } else {
            btnAbCompare.text = "A/B"
            btnAbCompare.setTextColor(if (SoundState.enabled) cyan else textMuted)
            btnAbCompare.background = roundedRect(
                dp(17f),
                if (SoundState.enabled) cyanSoft else cardElevated,
                strokeColor = if (SoundState.enabled) (cyan and 0x00FFFFFF) or 0x55000000 else cardStroke
            )
        }
    }

    private fun pillActionButton(
        label: String,
        textColor: Int,
        bgColor: Int,
        bold: Boolean = true
    ) = TextView(context).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * textScale)
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        gravity = Gravity.CENTER
        setPadding(dp(13), 0, dp(13), 0)
        background = roundedRect(dp(17f), bgColor, strokeColor = cardStroke)
        isClickable = true
        isFocusable = true
    }

    // ================================================================ 2. MASTER ENGINE HERO CARD

    private fun buildMasterEngineCard(): View {
        val card = studioCard(topMarginDp = 4)

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val leftCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        leftCol.addView(TextView(context).apply {
            text = "Crystal Mastering Engine"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * textScale)
            typeface = Typeface.DEFAULT_BOLD
        })
        tvChainSummary = TextView(context).apply {
            text = "Hardware offload active while bypassed"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * textScale)
            setPadding(0, dp(2), 0, 0)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        leftCol.addView(tvChainSummary)

        masterSwitch = studioSwitch(cyan, cyanSoft) { checked ->
            SoundState.setEnabled(checked)
            refresh()
            notifyChanged()
        }

        topRow.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(masterSwitch, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(10) })
        card.addView(topRow, matchWrap())

        levelMeter = StudioLevelMeterView(context).apply {
            textScale = this@SoundTabView.textScale
            accentColor = cyan
        }
        card.addView(levelMeter, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(28)
        ).apply { topMargin = dp(12) })

        return card
    }

    // ================================================================ 3. PRESET CAROUSEL + CUSTOM SAVE

    private fun buildPresetSection(): View {
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(2))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), 0, dp(18), dp(6))
        }
        header.addView(TextView(context).apply {
            text = "STUDIO PRESETS"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        tvPresetSubtitle = TextView(context).apply {
            text = ""
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * textScale)
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(tvPresetSubtitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f))
        wrap.addView(header, matchWrap())

        presetStripContainer.apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(2), dp(14), dp(4))
        }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            clipToPadding = false
            addView(presetStripContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        wrap.addView(scroll, matchWrap())
        rebuildPresetChips()
        return wrap
    }

    private fun customSignature(): String =
        SoundState.customPresets().joinToString("|") { "${it.key}:${it.label}" }

    private fun rebuildPresetChips() {
        presetStripContainer.removeAllViews()
        presetChipViews.clear()
        cachedCustomPresetSignature = customSignature()
        lastPaintedPresetKey = ""
        lastPaintedPresetEnabled = null

        // "+ Save" custom preset pill
        val saveBtn = TextView(context).apply {
            text = "+ Save"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(cyan)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = roundedRect(dp(20f), cyanSoft, strokeColor = (cyan and 0x00FFFFFF) or 0x55000000)
            isClickable = true
            setOnClickListener { promptSaveCustomPreset() }
        }
        presetStripContainer.addView(saveBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) })

        val all = SoundState.allPresets()
        all.forEach { preset ->
            val chip = TextView(context).apply {
                text = if (preset.isCustom) "\u2605 ${preset.label}" else preset.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f * textScale)
                setPadding(dp(15), dp(9), dp(15), dp(9))
                maxLines = 1
                isClickable = true
                setOnClickListener {
                    SoundState.applyPreset(preset.key)
                    refresh()
                    notifyChanged()
                }
                if (preset.isCustom) {
                    setOnLongClickListener {
                        confirmDeleteCustomPreset(preset)
                        true
                    }
                }
            }
            presetChipViews.add(preset.key to chip)
            presetStripContainer.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) })
        }
        refreshPresetChipStyles()
    }

    private fun refreshPresetChipStyles() {
        if (customSignature() != cachedCustomPresetSignature || presetChipViews.isEmpty()) {
            rebuildPresetChips()
            return
        }
        val currentKey = SoundState.presetKey
        val isOn = SoundState.enabled
        if (currentKey == lastPaintedPresetKey && isOn == lastPaintedPresetEnabled) return
        lastPaintedPresetKey = currentKey
        lastPaintedPresetEnabled = isOn

        presetChipViews.forEach { (key, chip) ->
            val selected = isOn && key == currentKey
            chip.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            chip.setTextColor(if (selected) pillDarkText else textPrimary)
            chip.background = if (selected) {
                roundedRect(dp(20f), cyan)
            } else {
                roundedRect(dp(20f), cardElevated, strokeColor = cardStroke)
            }
        }
    }

    private fun promptSaveCustomPreset() {
        val input = EditText(context).apply {
            hint = "e.g. My IEM Crystal"
            setTextColor(textPrimary)
            setHintTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * textScale)
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(22))
            setBackgroundResource(R.drawable.bg_dialog_input)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(TextView(context).apply {
                text = "Saves your current EQ curve and all studio effect settings. Long-press any saved chip to delete it."
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * textScale)
                setPadding(0, 0, 0, dp(10))
            })
            addView(input, matchWrap())
        }
        AlertDialog.Builder(context)
            .setTitle("Save Studio Preset")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val saved = SoundState.saveCustomPreset(input.text?.toString().orEmpty())
                refresh()
                notifyChanged()
                Toast.makeText(context, "Saved \"${saved.label}\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteCustomPreset(preset: SoundState.Preset) {
        AlertDialog.Builder(context)
            .setTitle("Delete \"${preset.label}\"?")
            .setMessage("Remove this custom studio preset?")
            .setPositiveButton("Delete") { _, _ ->
                SoundState.deleteCustomPreset(preset.key)
                refresh()
                Toast.makeText(context, "Deleted \"${preset.label}\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ================================================================ 4. RACK CATEGORY BAR

    private fun buildCategoryBar(): View {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(8), dp(14), dp(4))
        }
        StudioCategory.entries.forEach { cat ->
            val tab = TextView(context).apply {
                text = cat.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * textScale)
                setPadding(dp(13), dp(7), dp(13), dp(7))
                maxLines = 1
                isClickable = true
                setOnClickListener {
                    if (activeCategory != cat) {
                        activeCategory = cat
                        applyCategoryFilter()
                    }
                }
            }
            categoryTabs.add(cat to tab)
            bar.addView(tab, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            clipToPadding = false
            addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
    }

    private fun applyCategoryFilter() {
        categoryTabs.forEach { (cat, view) ->
            val sel = cat == activeCategory
            view.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            view.setTextColor(if (sel) textPrimary else textMuted)
            view.background = if (sel) {
                roundedRect(dp(16f), cardElevated, strokeColor = (cyan and 0x00FFFFFF) or 0x66000000)
            } else {
                roundedRect(dp(16f), Color.TRANSPARENT)
            }
        }
        rackSections.forEach { (cats, view) ->
            val show = activeCategory == StudioCategory.ALL || activeCategory in cats
            view.visibility = if (show) VISIBLE else GONE
        }
    }

    // ================================================================ 5. MACRO 4-KNOB CONSOLE

    private fun buildMacroConsoleCard(): View {
        val card = studioCard()
        card.addView(cardHeader(
            title = "Quick Mastering Console",
            badge = "MACRO",
            badgeColor = cyan,
            badgeBg = cyanSoft,
            subtitle = "Drag dials vertically • Double-tap any dial to reset"
        ))

        val dialRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }

        knobClarity = createMacroKnob("Crystal Air", cyan) { v ->
            SoundState.setClarity(v)
            ensureMasterArmedIfNonZero(v)
            syncSingleRow("clarity")
            eqView.syncFromState()
            refreshHeaderAndPresetsOnly()
            notifyChanged()
        }
        knobSubBass = createMacroKnob("Sub-Bass", coral) { v ->
            SoundState.setSubBass(v)
            ensureMasterArmedIfNonZero(v)
            syncSingleRow("sub_bass")
            refreshHeaderAndPresetsOnly()
            notifyChanged()
        }
        knobPunch = createMacroKnob("Punch", cyan) { v ->
            SoundState.setPunch(v)
            ensureMasterArmedIfNonZero(v)
            syncSingleRow("punch")
            refreshHeaderAndPresetsOnly()
            notifyChanged()
        }
        knobReverb = createMacroKnob("Lush Space", violet) { v ->
            SoundState.setReverb(v)
            ensureMasterArmedIfNonZero(v)
            syncSingleRow("reverb")
            refreshHeaderAndPresetsOnly()
            notifyChanged()
        }

        listOf(knobClarity, knobSubBass, knobPunch, knobReverb).forEach { knob ->
            dialRow.addView(knob, LinearLayout.LayoutParams(0, dp(if (showDoneButton) 96 else 106), 1f))
        }
        card.addView(dialRow, matchWrap())
        return card
    }

    private fun ensureMasterArmedIfNonZero(v: Float) {
        if (!SoundState.enabled && v > 0f) {
            suppress = true
            SoundState.setEnabled(true)
            masterSwitch.isChecked = true
            sections.alpha = 1f
            knobClarity.dimmed = false
            knobSubBass.dimmed = false
            knobPunch.dimmed = false
            knobReverb.dimmed = false
            eqView.dimmed = false
            paintAbButton(false)
            suppress = false
        }
    }

    private fun syncSingleRow(key: String) {
        val row = rows[key] ?: return
        val v = row.read()
        suppress = true
        row.slider.value = v
        paintValueBadge(row.valueLabel, v, row.slider.defaultValue, row.slider.stepSize, row.accent, row.show(v))
        suppress = false
    }

    private fun createMacroKnob(
        title: String,
        color: Int,
        onChange: (Float) -> Unit
    ) = StudioKnobView(context).apply {
        textScale = this@SoundTabView.textScale
        label = title
        accentColor = color
        minValue = 0f
        maxValue = 100f
        defaultValue = 0f
        onValueChanged = onChange
    }

    // ================================================================ 6. 10-BAND SPLINE EQUALIZER

    private fun buildEqualizerCard(): View {
        val card = studioCard()

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = "10-Band Mastering EQ"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f * textScale)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(context).apply {
            text = "64-bit proportional-Q • Live response & spectrum"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * textScale)
        })
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnFlatten = TextView(context).apply {
            text = "Flatten"
            setTextColor(cyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = roundedRect(dp(14f), cyanSoft)
            isClickable = true
            setOnClickListener {
                SoundState.flattenBands()
                refresh()
                notifyChanged()
            }
        }
        headerRow.addView(btnFlatten)
        card.addView(headerRow, matchWrap())

        eqView = StudioEqualizerView(context).apply {
            textScale = if (showDoneButton) 1f else 1.1f
            accentColor = cyan
            onBandChanged = { index, valueDb ->
                SoundState.setBand(index, valueDb)
                ensureMasterArmedIfNonZero(abs(valueDb))
                refreshHeaderAndPresetsOnly()
                notifyChanged()
            }
        }
        card.addView(eqView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(228)
        ).apply { topMargin = dp(8) })

        card.addView(TextView(context).apply {
            text = "Drag any band in 0.5 dB steps. Double-tap a band to zero it."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * textScale)
            setPadding(dp(2), dp(6), dp(2), 0)
        })
        return card
    }

    // ================================================================ 7. CRYSTAL, DYNAMICS & TUBE

    private fun buildCrystalDynamicsCard(): View {
        val card = studioCard()
        card.addView(cardHeader(
            title = "Crystal Clarity & Dynamics",
            badge = "EXCITER",
            badgeColor = cyan,
            badgeBg = cyanSoft,
            subtitle = "Harmonic air restoration, transient snap, vocal focus & tube body"
        ))

        addStudioSlider(
            parent = card,
            key = "clarity",
            label = "Crystalizer & Air",
            desc = "11.5 kHz air shelf + dynamic harmonic exciter with sibilance guard",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = cyan,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setClarity(it); knobClarity.value = it; eqView.syncFromState() },
            read = { SoundState.clarity }
        )
        addStudioSlider(
            parent = card,
            key = "punch",
            label = "Transient Punch",
            desc = "SPL differential envelope shaper for crisp drum & pluck impact",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = cyan,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setPunch(it); knobPunch.value = it },
            read = { SoundState.punch }
        )
        addStudioSlider(
            parent = card,
            key = "vocal",
            label = "Center Vocal Focus",
            desc = "Lifts lead vocals forward via Mid-channel formant presence",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = cyan,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setVocalPresence(it) },
            read = { SoundState.vocalPresence }
        )
        addStudioSlider(
            parent = card,
            key = "drive",
            label = "Triode Tube Warmth",
            desc = "Asymmetric vacuum tube 2nd-harmonic saturation & analog density",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = coral,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setDrive(it) },
            read = { SoundState.drive }
        )
        return card
    }

    // ================================================================ 8. DEEP BASS ARCHITECTURE

    private fun buildDeepBassCard(): View {
        val card = studioCard()
        card.addView(cardHeader(
            title = "Deep Bass Architecture",
            badge = "SUB",
            badgeColor = coral,
            badgeBg = coralSoft,
            subtitle = "Protected by a 22 Hz subsonic filter for clean, mud-free authority"
        ))

        addStudioSlider(
            parent = card,
            key = "bass",
            label = "Mastering Bass Shelf",
            desc = "95 Hz low-shelf weight without upper-bass vocal bleed",
            min = 0f, max = SoundState.BASS_MAX, default = 0f, step = 0.5f, accent = coral,
            show = { "+%.1f dB".format(it) },
            write = { SoundState.setBassBoost(it); eqView.syncFromState() },
            read = { SoundState.bassBoost }
        )
        addStudioSlider(
            parent = card,
            key = "sub_bass",
            label = "Psychoacoustic Sub-Bass",
            desc = "Synthesizes 38–92 Hz natural harmonics for deep chest punch on earbuds",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = coral,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setSubBass(it); knobSubBass.value = it },
            read = { SoundState.subBass }
        )
        return card
    }

    // ================================================================ 9. SPACE, CHORUS & STAGE

    private fun buildSpatialStageCard(): View {
        val card = studioCard()
        card.addView(cardHeader(
            title = "Space, Chorus & Soundstage",
            badge = "DATTORRO",
            badgeColor = violet,
            badgeBg = violetSoft,
            subtitle = "Modulated stereo plate/hall tank, Dimension chorus & BS2B speaker stage"
        ))

        addStudioSlider(
            parent = card,
            key = "reverb",
            label = "Lush Plate / Hall Reverb",
            desc = "Jon Dattorro figure-8 modulated 14-tap stereo reverberator",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setReverb(it); knobReverb.value = it },
            read = { SoundState.reverb }
        )
        addStudioSlider(
            parent = card,
            key = "reverb_size",
            label = "Room Size & Decay",
            desc = "Scales pre-delay (10–42 ms) & tail from studio booth to cathedral",
            min = 0f, max = 100f, default = 45f, step = 1f, accent = violet,
            show = { sizeLabel(it) },
            write = { SoundState.setReverbSize(it) },
            read = { SoundState.reverbSize }
        )
        addStudioSlider(
            parent = card,
            key = "chorus",
            label = "Velvet Stereo Chorus",
            desc = "Dimension-D quadrature spatial widening above 220 Hz",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setChorus(it) },
            read = { SoundState.chorus }
        )
        addStudioSlider(
            parent = card,
            key = "width",
            label = "Stereo Widener",
            desc = "Expands stereo panorama while anchoring sub-bass dead center",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setWidth(it) },
            read = { SoundState.width }
        )
        addStudioSlider(
            parent = card,
            key = "crossfeed",
            label = "Headphone Crossfeed (BS2B)",
            desc = "Bauer 700 Hz + 280 µs studio monitor stage to eliminate ear fatigue",
            min = 0f, max = 100f, default = 0f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setCrossfeed(it) },
            read = { SoundState.crossfeed }
        )
        return card
    }

    private fun sizeLabel(v: Float): String {
        val pct = v.roundToInt()
        val tag = when {
            pct < 22 -> "Booth"
            pct < 48 -> "Plate"
            pct < 75 -> "Hall"
            else -> "Cathedral"
        }
        return "$tag · $pct%"
    }

    // ================================================================ 10. 8D BINAURAL ORBIT

    private fun buildEightDCard(): View {
        val card = studioCard()
        card.addView(cardHeader(
            title = "8D Binaural Spatial Audio",
            badge = "BINAURAL",
            badgeColor = violet,
            badgeBg = violetSoft,
            subtitle = "Hermite ITD delay + frontal presence & rear pinna air shadow"
        ))

        val hero = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(12))
        }

        headRing = HeadRingView(context).apply {
            accent = violet
            isClickable = true
            contentDescription = "Toggle 8D spatial orbit"
            setOnClickListener { toggleD8() }
        }
        hero.addView(headRing, LinearLayout.LayoutParams(dp(86), dp(86)).apply { marginEnd = dp(14) })

        val heroCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        heroCol.addView(TextView(context).apply {
            text = "Best experienced on headphones. Tap the radar or button to engage 360° binaural motion."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * textScale)
        })
        btnD8Pill = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(6), dp(14), dp(6))
            isClickable = true
            setOnClickListener { toggleD8() }
        }
        heroCol.addView(btnD8Pill, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        hero.addView(heroCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(hero, matchWrap())

        // Segmented orbit geometry selector
        val segment = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedRect(dp(16f), cardElevated, strokeColor = cardStroke)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        segmentRound = buildSegmentTab("360° Head Orbit", earToEar = false)
        segmentEar = buildSegmentTab("Ear-to-Ear Glide", earToEar = true)
        segment.addView(segmentRound, LinearLayout.LayoutParams(0, dp(38), 1f))
        segment.addView(segmentEar, LinearLayout.LayoutParams(0, dp(38), 1f))
        card.addView(segment, matchWrap().apply { bottomMargin = dp(4) })

        addStudioSlider(
            parent = card,
            key = "d8_amount",
            label = "Orbit Depth",
            desc = null,
            min = 0f, max = 100f, default = 100f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setD8Amount(it) },
            read = { SoundState.d8Amount }
        )
        addStudioSlider(
            parent = card,
            key = "d8_turn",
            label = "Rotation Speed",
            desc = null,
            min = SoundState.TURN_MIN_SECONDS, max = SoundState.TURN_MAX_SECONDS,
            default = 8f, step = 0.5f, accent = violet, invert = true,
            show = { "%.1f s / lap".format(it) },
            write = {
                SoundState.setD8TurnSeconds(it)
                headRing.secondsPerTurn = it
            },
            read = { SoundState.d8TurnSeconds }
        )
        addStudioSlider(
            parent = card,
            key = "d8_rise",
            label = "Front / Rear Distance",
            desc = null,
            min = 0f, max = 100f, default = 30f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setD8RiseFall(it) },
            read = { SoundState.d8RiseFall }
        )
        addStudioSlider(
            parent = card,
            key = "d8_room",
            label = "8D Spatial Room",
            desc = null,
            min = 0f, max = 100f, default = 50f, step = 1f, accent = violet,
            show = { "%d%%".format(it.roundToInt()) },
            write = { SoundState.setD8Room(it) },
            read = { SoundState.d8Room }
        )

        bassMiddleSwitch = studioSwitch(violet, violetSoft) { checked ->
            SoundState.setD8BassMiddle(checked)
            notifyChanged()
        }
        card.addView(buildSwitchRow(
            "Anchor Sub-Bass in Center",
            "Keeps kick & sub weight locked between your ears while instruments orbit",
            bassMiddleSwitch
        ))

        reverseSwitch = studioSwitch(violet, violetSoft) { checked ->
            SoundState.setD8Reverse(checked)
            headRing.reverse = checked
            notifyChanged()
        }
        card.addView(buildSwitchRow("Reverse Orbit Direction", null, reverseSwitch))
        return card
    }

    private fun toggleD8() {
        val next = !SoundState.d8On
        SoundState.setD8(next)
        if (next && !SoundState.enabled) SoundState.setEnabled(true)
        refresh()
        notifyChanged()
    }

    private fun buildSegmentTab(label: String, earToEar: Boolean) = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * textScale)
        gravity = Gravity.CENTER
        maxLines = 1
        isClickable = true
        setOnClickListener {
            SoundState.setD8EarToEar(earToEar)
            if (!SoundState.d8On) SoundState.setD8(true)
            if (!SoundState.enabled) SoundState.setEnabled(true)
            refresh()
            notifyChanged()
        }
    }

    // ================================================================ 11. SPEED, PITCH & 432 HZ

    private fun buildSpeedTuningCard(): View {
        val card = studioCard()

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(cardHeader(
            title = "Speed, Pitch & 432 Hz Tuning",
            badge = "PITCH",
            badgeColor = mint,
            badgeBg = mintSoft,
            subtitle = "Independent varispeed, time-stretch, octave pitch & concert calibration"
        ), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(headerRow, matchWrap())

        // Quick speed preset pills
        val quickStrip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(2))
        }
        val quickRates = listOf(
            0.80f to "0.80× Deep",
            0.88f to "0.88× Slowed",
            1.00f to "1.00× Normal",
            1.12f to "1.12× Upbeat",
            1.20f to "1.20× Nightcore"
        )
        speedQuickChips.clear()
        quickRates.forEach { (rate, label) ->
            val chip = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f * textScale)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                maxLines = 1
                isClickable = true
                setOnClickListener {
                    SoundState.setVinyl(rate)
                    if (rate != 1.0f && !SoundState.enabled) SoundState.setEnabled(true)
                    refresh()
                    notifyChanged()
                }
            }
            speedQuickChips.add(rate to chip)
            quickStrip.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }
        card.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(quickStrip)
        }, matchWrap())

        addStudioSlider(
            parent = card,
            key = "vinyl",
            label = "Vinyl Varispeed",
            desc = "Shifts speed and pitch together like an analog turntable",
            min = SoundState.VINYL_MIN, max = SoundState.VINYL_MAX,
            default = 1.00f, step = 0.01f, accent = mint, bipolar = true,
            show = { "%.2f\u00d7".format(it) },
            write = { SoundState.setVinyl(it); refreshSpeedQuickChips() },
            read = { SoundState.vinyl }
        )
        addStudioSlider(
            parent = card,
            key = "tempo",
            label = "Tempo (Pitch Preserved)",
            desc = "Changes rhythm speed without altering vocal key",
            min = SoundState.VINYL_MIN, max = SoundState.VINYL_MAX,
            default = 1.00f, step = 0.01f, accent = mint, bipolar = true,
            show = { "%.2f\u00d7".format(it) },
            write = { SoundState.setTempo(it) },
            read = { SoundState.tempo }
        )
        addStudioSlider(
            parent = card,
            key = "pitch",
            label = "Pitch Transpose",
            desc = "Full ±12 semitone octave range in 0.5-semitone steps",
            min = SoundState.SEMI_MIN, max = SoundState.SEMI_MAX,
            default = 0f, step = 0.5f, accent = mint, bipolar = true,
            show = { formatSemitones(it) },
            write = { SoundState.setSemitones(it) },
            read = { SoundState.semitones }
        )

        tuning432Switch = studioSwitch(mint, mintSoft) { checked ->
            SoundState.setTuning432Hz(checked)
            if (checked && !SoundState.enabled) SoundState.setEnabled(true)
            refresh()
            notifyChanged()
        }
        card.addView(buildSwitchRow(
            "432 Hz Natural Concert Tuning",
            "Calibrates standard A4 = 440 Hz down by -31.8 cents to warm 432.0 Hz",
            tuning432Switch
        ))
        return card
    }

    private fun formatSemitones(v: Float): String {
        if (abs(v) < 0.1f) return "0 st"
        val doubled = (v * 2f).roundToInt()
        val sign = if (doubled > 0) "+" else ""
        return if (abs(doubled % 2) == 1) {
            "$sign%.1f st".format(doubled / 2f)
        } else {
            "$sign%d st".format(doubled / 2)
        }
    }

    // ================================================================ SHARED STUDIO BUILDING BLOCKS

    private fun studioCard(topMarginDp: Int = 12) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedRect(dp(24f), cardColor, strokeColor = cardStroke)
        setPadding(dp(16), dp(15), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(14)
            marginEnd = dp(14)
            topMargin = dp(topMarginDp)
        }
    }

    private fun cardHeader(
        title: String,
        badge: String,
        badgeColor: Int,
        badgeBg: Int,
        subtitle: String
    ): LinearLayout {
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(context).apply {
            text = title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f * textScale)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        row.addView(TextView(context).apply {
            text = badge
            setTextColor(badgeColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundedRect(dp(10f), badgeBg)
        })
        col.addView(row, matchWrap())

        col.addView(TextView(context).apply {
            text = subtitle
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f * textScale)
            setPadding(0, dp(2), 0, 0)
        })
        return col
    }

    private fun addStudioSlider(
        parent: LinearLayout,
        key: String,
        label: String,
        desc: String?,
        min: Float,
        max: Float,
        default: Float,
        step: Float,
        accent: Int,
        bipolar: Boolean = false,
        invert: Boolean = false,
        show: (Float) -> String,
        write: (Float) -> Unit,
        read: () -> Float
    ) {
        val block = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val labelCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labelCol.addView(TextView(context).apply {
            text = label
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f * textScale)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        })
        if (desc != null) {
            labelCol.addView(TextView(context).apply {
                text = desc
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f * textScale)
                maxLines = 2
            })
        }

        lateinit var sliderRef: StudioSliderView
        val valueBadge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * textScale)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.END
            setPadding(dp(9), dp(3), dp(9), dp(3))
            isClickable = true
            contentDescription = "Tap to reset $label"
            setOnClickListener { sliderRef.resetToDefault() }
        }

        top.addView(labelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(valueBadge, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        block.addView(top, matchWrap())

        sliderRef = StudioSliderView(context).apply {
            minValue = min
            maxValue = max
            defaultValue = default
            stepSize = step
            bipolarCenter = bipolar
            invertDirection = invert
            accentColor = accent
            onValueChanged = { mapped ->
                paintValueBadge(valueBadge, mapped, default, step, accent, show(mapped))
                if (!suppress) {
                    write(mapped)
                    if (!SoundState.enabled && abs(mapped - default) > step * 0.4f) {
                        SoundState.setEnabled(true)
                        masterSwitch.isChecked = true
                        sections.alpha = 1f
                    }
                    refreshHeaderAndPresetsOnly()
                    notifyChanged()
                }
            }
        }
        block.addView(sliderRef, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(32)
        ).apply { topMargin = dp(2) })

        rows[key] = SliderRow(valueBadge, sliderRef, accent, show, read)
        parent.addView(block, matchWrap())
    }

    private fun paintValueBadge(
        badge: TextView,
        value: Float,
        default: Float,
        step: Float,
        accent: Int,
        formatted: String
    ) {
        val modified = abs(value - default) > step * 0.25f
        badge.text = formatted
        badge.setTextColor(if (modified) accent else textMuted)
        badge.background = roundedRect(
            dp(10f),
            if (modified) (accent and 0x00FFFFFF) or 0x22000000 else 0x12FFFFFF
        )
    }

    private fun buildSwitchRow(label: String, sub: String?, toggle: SwitchCompat): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(13), 0, dp(2))
            isClickable = true
            setOnClickListener { toggle.toggle() }
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(context).apply {
            text = label
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f * textScale)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        if (sub != null) {
            labels.addView(TextView(context).apply {
                text = sub
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.3f * textScale)
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(toggle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(10) })
        return row
    }

    private fun studioSwitch(activeColor: Int, softColor: Int, onToggle: (Boolean) -> Unit) =
        SwitchCompat(context).apply {
            setOnCheckedChangeListener { _, checked -> if (!suppress) onToggle(checked) }
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            )
            thumbTintList = ColorStateList(states, intArrayOf(activeColor, 0xFFD4D4D8.toInt()))
            trackTintList = ColorStateList(states, intArrayOf(softColor, 0x26FFFFFF))
        }

    private fun roundedRect(
        radiusPx: Float,
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT
    ) = GradientDrawable().apply {
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeColor != Color.TRANSPARENT) {
            setStroke(maxOf(1, dp(1)), strokeColor)
        }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    // ================================================================ STATE REFRESH

    /** Re-pulls every value from [SoundState] and updates all widgets without triggering writes. */
    fun refresh() {
        suppress = true
        val on = SoundState.enabled
        masterSwitch.isChecked = on
        sections.alpha = if (on) 1f else 0.62f

        knobClarity.value = SoundState.clarity
        knobClarity.dimmed = !on
        knobSubBass.value = SoundState.subBass
        knobSubBass.dimmed = !on
        knobPunch.value = SoundState.punch
        knobPunch.dimmed = !on
        knobReverb.value = SoundState.reverb
        knobReverb.dimmed = !on

        eqView.dimmed = !on
        eqView.syncFromState()

        rows.values.forEach { row ->
            val v = row.read()
            row.slider.value = v
            paintValueBadge(
                row.valueLabel,
                v,
                row.slider.defaultValue,
                row.slider.stepSize,
                row.accent,
                row.show(v)
            )
        }

        bassMiddleSwitch.isChecked = SoundState.d8BassMiddle
        reverseSwitch.isChecked = SoundState.d8Reverse
        tuning432Switch.isChecked = SoundState.tuning432Hz

        val d8Active = on && SoundState.d8On
        headRing.spinning = d8Active
        headRing.earToEar = SoundState.d8EarToEar
        headRing.secondsPerTurn = SoundState.d8TurnSeconds
        headRing.reverse = SoundState.d8Reverse

        btnD8Pill.text = if (SoundState.d8On) "8D ORBIT ACTIVE" else "ENABLE 8D ORBIT"
        btnD8Pill.setTextColor(if (SoundState.d8On) pillDarkText else violet)
        btnD8Pill.background = roundedRect(
            dp(14f),
            if (SoundState.d8On) violet else violetSoft
        )

        paintSegment(segmentRound, !SoundState.d8EarToEar)
        paintSegment(segmentEar, SoundState.d8EarToEar)
        refreshSpeedQuickChips()
        refreshHeaderAndPresetsOnly()
        paintAbButton(SoundState.previewBypass)
        suppress = false
    }

    private fun refreshHeaderAndPresetsOnly() {
        val on = SoundState.enabled
        val activeCount = SoundState.activeModuleCount()
        val presetName = SoundState.activePresetLabel()
        tvHeaderStatus.text = if (!on) {
            "Bypassed • Settings preserved"
        } else if (activeCount == 0) {
            "$presetName • Bit-transparent reference"
        } else {
            "$presetName • $activeCount ${if (activeCount == 1) "module" else "modules"} active"
        }

        tvChainSummary.text = buildActiveChainSummary()

        val matchedPreset = SoundState.allPresets().firstOrNull { it.key == SoundState.presetKey }
        tvPresetSubtitle.text = matchedPreset?.subtitle ?: "Custom mastering curve"
        refreshPresetChipStyles()
    }

    private fun buildActiveChainSummary(): String {
        if (!SoundState.enabled) return "Master bypassed • Hardware audio offload eligible"
        val tags = ArrayList<String>(8)
        if (SoundState.bandGains().any { abs(it) >= 0.1f }) tags.add("10-Band EQ")
        if (SoundState.clarity >= 1f) tags.add("Crystal ${SoundState.clarity.roundToInt()}%")
        if (SoundState.subBass >= 1f) tags.add("Sub ${SoundState.subBass.roundToInt()}%")
        if (SoundState.bassBoost >= 0.2f) tags.add("Bass +${"%.1f".format(SoundState.bassBoost)}dB")
        if (SoundState.punch >= 1f) tags.add("Punch ${SoundState.punch.roundToInt()}%")
        if (SoundState.vocalPresence >= 1f) tags.add("Vocal ${SoundState.vocalPresence.roundToInt()}%")
        if (SoundState.drive >= 1f) tags.add("Tube ${SoundState.drive.roundToInt()}%")
        if (SoundState.reverb >= 1f) tags.add("Reverb ${SoundState.reverb.roundToInt()}%")
        if (SoundState.chorus >= 1f) tags.add("Chorus ${SoundState.chorus.roundToInt()}%")
        if (SoundState.width >= 1f) tags.add("Width ${SoundState.width.roundToInt()}%")
        if (SoundState.crossfeed >= 1f) tags.add("BS2B ${SoundState.crossfeed.roundToInt()}%")
        if (SoundState.d8On) tags.add("8D Orbit")
        if (SoundState.tuning432Hz) tags.add("432 Hz")
        if (abs(SoundState.vinyl - 1f) >= 0.01f) tags.add("%.2f×".format(SoundState.vinyl))
        if (abs(SoundState.semitones) >= 0.1f) tags.add(formatSemitones(SoundState.semitones))
        return if (tags.isEmpty()) "Engine armed • All stages at unity reference"
        else tags.joinToString(" · ")
    }

    private fun refreshSpeedQuickChips() {
        val currentVinyl = SoundState.vinyl
        speedQuickChips.forEach { (rate, chip) ->
            val sel = abs(currentVinyl - rate) < 0.008f
            chip.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            chip.setTextColor(if (sel) pillDarkText else textSecondary)
            chip.background = roundedRect(
                dp(14f),
                if (sel) mint else cardElevated,
                strokeColor = if (sel) Color.TRANSPARENT else cardStroke
            )
        }
    }

    private fun paintSegment(tab: TextView, selected: Boolean) {
        tab.setTextColor(if (selected) textPrimary else textMuted)
        tab.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        tab.background = if (selected) {
            roundedRect(dp(13f), violetSoft, strokeColor = (violet and 0x00FFFFFF) or 0x66000000)
        } else null
    }

    private fun notifyChanged() {
        SoundState.init(context)
        onSoundChanged?.invoke()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
