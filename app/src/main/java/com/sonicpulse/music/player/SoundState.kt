package com.sonicpulse.music.player

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.PlaybackParameters
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Single source of truth for the SonicPulse Crystal Mastering DSP chain.
 *
 * Read lock-free (via [revision]) by [SoundFxAudioProcessor] on the audio playback thread and
 * mutated by the Studio Effects tab (or Now Playing quick studio sheet). All DSP parameters persist
 * across restarts, while transient A/B hold-to-compare ([previewBypass]) and live visual telemetry
 * stay strictly in memory with zero background overhead when hidden.
 */
object SoundState {

    const val BAND_COUNT = 10
    val BAND_HZ = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    val BAND_LABELS = arrayOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    const val BAND_MIN = -15f
    const val BAND_MAX = 15f

    const val BASS_MAX = 12f
    const val VINYL_MIN = 0.70f
    const val VINYL_MAX = 1.35f
    const val SEMI_MIN = -12f
    const val SEMI_MAX = 12f

    const val TURN_MIN_SECONDS = 4f
    const val TURN_MAX_SECONDS = 24f

    const val MAX_CUSTOM_PRESETS = 6
    private const val PITCH_432_RATIO = 432.0 / 440.0

    /**
     * Studio preset definition spanning all DSP modules:
     * 10-band EQ, Bass Shelf, Psychoacoustic Sub-Bass, Crystal Air Exciter, Transient Punch,
     * Vocal Presence, Asymmetric Tube Drive, Velvet Chorus, Stereo Width, BS2B Headphone Crossfeed,
     * Dattorro Reverb + Room Size, Speed/Tempo/Pitch, 432 Hz Natural Tuning, and 8D Binaural Orbit.
     */
    data class Preset(
        val key: String,
        val label: String,
        val category: String,
        val subtitle: String,
        val bands: FloatArray,
        val bassBoost: Float = 0f,
        val subBass: Float = 0f,
        val clarity: Float = 0f,
        val punch: Float = 0f,
        val vocalPresence: Float = 0f,
        val drive: Float = 0f,
        val chorus: Float = 0f,
        val width: Float = 0f,
        val crossfeed: Float = 0f,
        val reverb: Float = 0f,
        val reverbSize: Float = 45f,
        val vinyl: Float = 1f,
        val tempo: Float = 1f,
        val semitones: Float = 0f,
        val tuning432Hz: Boolean = false,
        val d8: Boolean = false,
        val isCustom: Boolean = false
    )

    val PRESETS = listOf(
        Preset(
            key = "flat",
            label = "Flat",
            category = "Reference",
            subtitle = "Bit-transparent studio reference",
            bands = FloatArray(BAND_COUNT)
        ),
        Preset(
            key = "crystal_hifi",
            label = "Crystal Hi-Fi",
            category = "Audiophile",
            subtitle = "Hi-Res harmonic air, punch & tight sub extension",
            bands = floatArrayOf(2.0f, 2.5f, 1.0f, -0.5f, -0.5f, 0.5f, 1.5f, 2.5f, 3.5f, 4.0f),
            subBass = 28f,
            clarity = 58f,
            punch = 32f,
            width = 18f
        ),
        Preset(
            key = "studio_master",
            label = "Studio Master",
            category = "Audiophile",
            subtitle = "Mastering console polish with subtle plate depth",
            bands = floatArrayOf(1.5f, 2.0f, 0.5f, -1.0f, -0.5f, 0.5f, 1.0f, 2.0f, 2.5f, 3.0f),
            subBass = 20f,
            clarity = 44f,
            punch = 36f,
            drive = 16f,
            crossfeed = 24f,
            reverb = 12f,
            reverbSize = 28f
        ),
        Preset(
            key = "bass",
            label = "Deep Sub Bass",
            category = "Bass",
            subtitle = "Psychoacoustic sub-bass slam with clean vocals",
            bands = floatArrayOf(4.5f, 6.0f, 4.0f, 0.5f, -1.0f, -1.0f, -0.5f, 0.5f, 1.5f, 2.0f),
            bassBoost = 4.5f,
            subBass = 56f,
            punch = 38f,
            clarity = 24f
        ),
        Preset(
            key = "vocals",
            label = "Vocal Crystal",
            category = "Audiophile",
            subtitle = "Intimate center voice presence & silky breath",
            bands = floatArrayOf(-2.0f, -2.0f, -1.0f, 0.5f, 2.5f, 3.5f, 3.0f, 2.0f, 2.5f, 2.5f),
            vocalPresence = 62f,
            clarity = 48f,
            reverb = 14f,
            reverbSize = 32f
        ),
        Preset(
            key = "headphone_stage",
            label = "Headphone Stage",
            category = "Spatial",
            subtitle = "Bauer BS2B speaker stage without headphone fatigue",
            bands = floatArrayOf(2.0f, 2.5f, 1.0f, 0.0f, -0.5f, 0.0f, 1.0f, 1.5f, 2.0f, 2.5f),
            subBass = 24f,
            clarity = 32f,
            crossfeed = 58f,
            reverb = 10f,
            reverbSize = 22f
        ),
        Preset(
            key = "surround_3d",
            label = "3D Surround",
            category = "Spatial",
            subtitle = "Holographic wide soundstage & velvet dimension",
            bands = floatArrayOf(2.5f, 2.0f, 0.5f, -0.5f, 0.0f, 0.5f, 1.5f, 2.5f, 3.0f, 3.5f),
            subBass = 30f,
            clarity = 42f,
            chorus = 34f,
            width = 65f,
            reverb = 22f,
            reverbSize = 48f
        ),
        Preset(
            key = "d8",
            label = "8D Orbit",
            category = "Spatial",
            subtitle = "Binaural 360° head orbit with anchored bass",
            bands = floatArrayOf(1.5f, 1.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f, 1.5f, 2.0f, 2.5f),
            clarity = 28f,
            width = 24f,
            d8 = true
        ),
        Preset(
            key = "slowed",
            label = "Slowed + Reverb",
            category = "Creative",
            subtitle = "Lush Dattorro dream-plate & 0.88x varispeed",
            bands = floatArrayOf(2.5f, 2.5f, 1.5f, 0.0f, -0.5f, -0.5f, -1.0f, -1.5f, -2.0f, -2.5f),
            subBass = 26f,
            width = 26f,
            reverb = 50f,
            reverbSize = 74f,
            vinyl = 0.88f
        ),
        Preset(
            key = "nightcore",
            label = "Nightcore",
            category = "Creative",
            subtitle = "1.20x high-energy varispeed with crisp punch",
            bands = floatArrayOf(1.5f, 1.5f, 0.5f, 0.0f, 0.0f, 0.5f, 1.5f, 2.0f, 2.5f, 2.0f),
            clarity = 28f,
            punch = 28f,
            vinyl = 1.20f
        ),
        Preset(
            key = "electronic",
            label = "Electronic / EDM",
            category = "Genre",
            subtitle = "Club sub impact, transient snap & sparkling highs",
            bands = floatArrayOf(5.0f, 4.5f, 1.5f, -1.0f, -2.0f, 0.0f, 1.0f, 2.5f, 4.0f, 4.5f),
            bassBoost = 3.0f,
            subBass = 46f,
            clarity = 46f,
            punch = 48f,
            width = 32f
        ),
        Preset(
            key = "hiphop",
            label = "Hip-Hop / 808",
            category = "Genre",
            subtitle = "Deep 808 authority, snare crack & vocal forwardness",
            bands = floatArrayOf(5.5f, 5.0f, 2.0f, -1.0f, -1.5f, 1.0f, 2.0f, 2.5f, 3.5f, 4.0f),
            bassBoost = 3.5f,
            subBass = 52f,
            clarity = 36f,
            punch = 50f,
            vocalPresence = 30f
        ),
        Preset(
            key = "rock",
            label = "Rock & Metal",
            category = "Genre",
            subtitle = "Tight kick attack, tube guitar bite & cymbal air",
            bands = floatArrayOf(3.5f, 3.5f, 2.0f, -0.5f, -1.5f, 0.5f, 2.0f, 3.0f, 3.5f, 3.5f),
            clarity = 36f,
            punch = 46f,
            drive = 22f,
            width = 22f
        ),
        Preset(
            key = "acoustic",
            label = "Acoustic & Jazz",
            category = "Genre",
            subtitle = "Warm triode body, pluck detail & intimate room",
            bands = floatArrayOf(1.5f, 2.0f, 1.0f, 0.0f, 0.5f, 1.0f, 1.5f, 2.0f, 3.0f, 3.5f),
            clarity = 38f,
            punch = 26f,
            drive = 14f,
            width = 20f,
            reverb = 18f,
            reverbSize = 36f
        ),
        Preset(
            key = "tube_warmth",
            label = "Tube Analog",
            category = "Audiophile",
            subtitle = "Sweet 2nd-harmonic triode warmth & smooth stage",
            bands = floatArrayOf(2.0f, 3.0f, 2.0f, 1.0f, 0.5f, 0.0f, -0.5f, -0.5f, 1.0f, 1.5f),
            subBass = 24f,
            drive = 44f,
            chorus = 16f,
            crossfeed = 22f
        ),
        Preset(
            key = "lofi",
            label = "Lo-Fi Tape",
            category = "Creative",
            subtitle = "Warm analog saturation, velvet chorus & rolled highs",
            bands = floatArrayOf(2.0f, 2.5f, 1.5f, 0.5f, -0.5f, -1.5f, -3.5f, -5.5f, -7.5f, -9.5f),
            drive = 30f,
            chorus = 32f,
            reverb = 24f,
            reverbSize = 42f,
            vinyl = 0.96f
        ),
        Preset(
            key = "hall",
            label = "Concert Hall",
            category = "Spatial",
            subtitle = "Grand modulated hall tail with crystal front clarity",
            bands = floatArrayOf(1.5f, 1.5f, 0.5f, 0.0f, -0.5f, 0.0f, 0.5f, 1.5f, 2.0f, 2.5f),
            clarity = 28f,
            width = 40f,
            reverb = 64f,
            reverbSize = 84f
        ),
        Preset(
            key = "zen_432",
            label = "432 Hz Zen",
            category = "Audiophile",
            subtitle = "Natural A4=432 Hz concert pitch with gentle air",
            bands = floatArrayOf(1.5f, 1.5f, 0.5f, 0.0f, 0.0f, 0.5f, 1.0f, 1.5f, 2.5f, 3.0f),
            clarity = 32f,
            width = 25f,
            reverb = 20f,
            reverbSize = 46f,
            tuning432Hz = true
        )
    )

    private const val PREF_NAME = "sound_effects"
    private const val KEY_USER_PRESETS = "user_presets_v1"

    private var prefs: SharedPreferences? = null

    @Volatile
    var enabled = false
        private set

    /**
     * Transient A/B compare bypass (never persisted). While held down in the Studio UI, dry audio
     * passes through at 1.0x so the listener can immediately compare raw vs. mastered audio.
     */
    @Volatile
    var previewBypass = false
        private set

    @Volatile
    var presetKey = "flat"
        private set

    /** Graphic EQ gains in dB (-15 .. +15), indexed by [BAND_LABELS]. Guarded by [guard]. */
    val bands = FloatArray(BAND_COUNT)
    private val guard = Any()

    private val customPresetsList = ArrayList<Preset>()

    @Volatile
    var bassBoost = 0f
        private set

    @Volatile
    var subBass = 0f
        private set

    @Volatile
    var clarity = 0f
        private set

    @Volatile
    var punch = 0f
        private set

    @Volatile
    var vocalPresence = 0f
        private set

    @Volatile
    var reverb = 0f
        private set

    @Volatile
    var reverbSize = 45f
        private set

    @Volatile
    var drive = 0f
        private set

    @Volatile
    var chorus = 0f
        private set

    @Volatile
    var width = 0f
        private set

    @Volatile
    var crossfeed = 0f
        private set

    @Volatile
    var vinyl = 1f
        private set

    @Volatile
    var tempo = 1f
        private set

    @Volatile
    var semitones = 0f
        private set

    @Volatile
    var tuning432Hz = false
        private set

    @Volatile
    var d8On = false
        private set

    @Volatile
    var d8EarToEar = false
        private set

    @Volatile
    var d8Amount = 100f
        private set

    @Volatile
    var d8TurnSeconds = 8f
        private set

    @Volatile
    var d8RiseFall = 30f
        private set

    @Volatile
    var d8Room = 50f
        private set

    @Volatile
    var d8BassMiddle = true
        private set

    @Volatile
    var d8Reverse = false
        private set

    /** Bumped on every mutation so the audio thread knows when to rebuild its coefficients. */
    @Volatile
    var revision = 0L
        private set

    // ---------------- Lock-free Live Telemetry (computed ONLY while Studio UI is visible) ----------------

    private val visualizerRefCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    var visualizerVisible = false
        private set

    fun acquireVisualizer() {
        if (visualizerRefCount.incrementAndGet() > 0) {
            visualizerVisible = true
        }
    }

    fun releaseVisualizer() {
        val next = visualizerRefCount.decrementAndGet()
        if (next <= 0) {
            visualizerRefCount.set(0)
            visualizerVisible = false
            clearTelemetry()
        }
    }

    @Volatile
    var livePeakL = 0f

    @Volatile
    var livePeakR = 0f

    @Volatile
    var liveGainReductionDb = 0f

    @Volatile
    var liveD8OrbitPhase = 0f

    val liveSpectrum = FloatArray(BAND_COUNT)

    fun clearTelemetry() {
        livePeakL = 0f
        livePeakR = 0f
        liveGainReductionDb = 0f
        for (i in 0 until BAND_COUNT) liveSpectrum[i] = 0f
    }

    /** True while master switch is on; the service disables hardware offload while active. */
    val active: Boolean get() = enabled

    /** Effective processing state after accounting for momentary A/B compare bypass. */
    val effectivelyEnabled: Boolean get() = enabled && !previewBypass

    /** True when there is real PCM DSP to run — otherwise the processor copies buffers untouched. */
    fun anyEffect(): Boolean {
        if (!effectivelyEnabled) return false
        if (bassBoost > 0f || subBass > 0f || clarity > 0f || punch > 0f ||
            vocalPresence > 0f || reverb > 0f || drive > 0f || chorus > 0f ||
            width > 0f || crossfeed > 0f || d8On
        ) return true
        synchronized(guard) {
            for (b in bands) if (b != 0f) return true
        }
        return false
    }

    /** Count of currently active DSP modules, displayed as a status summary in the Studio UI. */
    fun activeModuleCount(): Int {
        if (!enabled) return 0
        var count = 0
        if (synchronized(guard) { bands.any { abs(it) >= 0.1f } }) count++
        if (bassBoost > 0.05f || subBass > 0.5f) count++
        if (clarity > 0.5f) count++
        if (punch > 0.5f) count++
        if (vocalPresence > 0.5f) count++
        if (drive > 0.5f) count++
        if (chorus > 0.5f) count++
        if (width > 0.5f || crossfeed > 0.5f) count++
        if (reverb > 0.5f) count++
        if (d8On) count++
        if (abs(vinyl - 1f) > 0.005f || abs(tempo - 1f) > 0.005f || abs(semitones) >= 0.1f || tuning432Hz) count++
        return count
    }

    fun allPresets(): List<Preset> = synchronized(guard) {
        val list = ArrayList<Preset>(PRESETS.size + customPresetsList.size)
        list.addAll(PRESETS)
        list.addAll(customPresetsList)
        list
    }

    fun customPresets(): List<Preset> = synchronized(guard) { customPresetsList.toList() }

    fun activePresetLabel(): String {
        val key = presetKey
        if (key == "custom" || key.isBlank()) return "Custom"
        return allPresets().firstOrNull { it.key == key }?.label ?: "Custom"
    }

    fun bandGains(): FloatArray = synchronized(guard) { bands.copyOf() }

    fun init(context: Context) {
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    readFromPrefs()
                }
            }
        }
    }

    fun applyPreset(key: String) {
        val preset = allPresets().firstOrNull { it.key == key } ?: return
        synchronized(guard) { preset.bands.copyInto(bands) }
        presetKey = key
        bassBoost = preset.bassBoost
        subBass = preset.subBass
        clarity = preset.clarity
        punch = preset.punch
        vocalPresence = preset.vocalPresence
        reverb = preset.reverb
        reverbSize = preset.reverbSize
        drive = preset.drive
        chorus = preset.chorus
        width = preset.width
        crossfeed = preset.crossfeed
        vinyl = preset.vinyl
        tempo = preset.tempo
        semitones = preset.semitones
        tuning432Hz = preset.tuning432Hz
        d8On = preset.d8
        previewBypass = false
        setEnabled(true)
    }

    fun saveCustomPreset(rawName: String): Preset {
        val cleanName = rawName.trim()
            .replace("|", " ")
            .replace(";", " ")
            .replace(",", " ")
            .take(22)
            .ifBlank { "My Studio ${customPresets().size + 1}" }
        val key = "user_" + cleanName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
            .ifBlank { System.currentTimeMillis().toString() }
        val preset = Preset(
            key = key,
            label = cleanName,
            category = "Saved",
            subtitle = "User custom studio preset",
            bands = bandGains(),
            bassBoost = bassBoost,
            subBass = subBass,
            clarity = clarity,
            punch = punch,
            vocalPresence = vocalPresence,
            drive = drive,
            chorus = chorus,
            width = width,
            crossfeed = crossfeed,
            reverb = reverb,
            reverbSize = reverbSize,
            vinyl = vinyl,
            tempo = tempo,
            semitones = semitones,
            tuning432Hz = tuning432Hz,
            d8 = d8On,
            isCustom = true
        )
        synchronized(guard) {
            val existingIdx = customPresetsList.indexOfFirst { it.key == key }
            if (existingIdx >= 0) {
                customPresetsList[existingIdx] = preset
            } else {
                if (customPresetsList.size >= MAX_CUSTOM_PRESETS) {
                    customPresetsList.removeAt(0)
                }
                customPresetsList.add(preset)
            }
        }
        presetKey = key
        enabled = true
        touch()
        return preset
    }

    fun deleteCustomPreset(key: String): Boolean {
        val removed = synchronized(guard) {
            val idx = customPresetsList.indexOfFirst { it.key == key }
            if (idx >= 0) {
                customPresetsList.removeAt(idx)
                true
            } else false
        }
        if (removed) {
            if (presetKey == key) presetKey = "custom"
            touch()
        }
        return removed
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) previewBypass = false
        touch()
    }

    fun setPreviewBypass(bypass: Boolean) {
        if (previewBypass != bypass) {
            previewBypass = bypass
            revision++
        }
    }

    /** Snaps to 0.5 dB steps and leaves named presets on direct edit. */
    fun setBand(index: Int, valueDb: Float) {
        if (index !in 0 until BAND_COUNT) return
        val quantized = ((valueDb * 2f).roundToInt() / 2f).coerceIn(BAND_MIN, BAND_MAX)
        synchronized(guard) { bands[index] = quantized }
        presetKey = "custom"
        touch()
    }

    fun flattenBands() {
        synchronized(guard) { bands.fill(0f) }
        presetKey = "custom"
        touch()
    }

    fun setBassBoost(value: Float) {
        bassBoost = value.coerceIn(0f, BASS_MAX); presetKey = "custom"; touch()
    }

    fun setSubBass(value: Float) {
        subBass = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setClarity(value: Float) {
        clarity = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setPunch(value: Float) {
        punch = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setVocalPresence(value: Float) {
        vocalPresence = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setReverb(value: Float) {
        reverb = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setReverbSize(value: Float) {
        reverbSize = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setDrive(value: Float) {
        drive = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setChorus(value: Float) {
        chorus = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setWidth(value: Float) {
        width = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setCrossfeed(value: Float) {
        crossfeed = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setVinyl(value: Float) {
        vinyl = value.coerceIn(VINYL_MIN, VINYL_MAX); presetKey = "custom"; touch()
    }

    fun setTempo(value: Float) {
        tempo = value.coerceIn(VINYL_MIN, VINYL_MAX); presetKey = "custom"; touch()
    }

    fun setSemitones(value: Float) {
        semitones = value.coerceIn(SEMI_MIN, SEMI_MAX); presetKey = "custom"; touch()
    }

    fun setTuning432Hz(value: Boolean) {
        tuning432Hz = value; presetKey = "custom"; touch()
    }

    fun setD8(on: Boolean) {
        d8On = on; presetKey = "custom"; touch()
    }

    fun setD8EarToEar(value: Boolean) {
        d8EarToEar = value; touch()
    }

    fun setD8Amount(value: Float) {
        d8Amount = value.coerceIn(0f, 100f); touch()
    }

    fun setD8TurnSeconds(value: Float) {
        d8TurnSeconds = value.coerceIn(TURN_MIN_SECONDS, TURN_MAX_SECONDS); touch()
    }

    fun setD8RiseFall(value: Float) {
        d8RiseFall = value.coerceIn(0f, 100f); touch()
    }

    fun setD8Room(value: Float) {
        d8Room = value.coerceIn(0f, 100f); touch()
    }

    fun setD8BassMiddle(value: Boolean) {
        d8BassMiddle = value; touch()
    }

    fun setD8Reverse(value: Boolean) {
        d8Reverse = value; touch()
    }

    fun resetSpeedAndPitch() {
        vinyl = 1f
        tempo = 1f
        semitones = 0f
        tuning432Hz = false
        presetKey = "custom"
        touch()
    }

    fun resetAll() {
        val wasEnabled = enabled
        synchronized(guard) { bands.fill(0f) }
        bassBoost = 0f
        subBass = 0f
        clarity = 0f
        punch = 0f
        vocalPresence = 0f
        reverb = 0f
        reverbSize = 45f
        drive = 0f
        chorus = 0f
        width = 0f
        crossfeed = 0f
        vinyl = 1f
        tempo = 1f
        semitones = 0f
        tuning432Hz = false
        d8On = false
        d8EarToEar = false
        d8Amount = 100f
        d8TurnSeconds = 8f
        d8RiseFall = 30f
        d8Room = 50f
        d8BassMiddle = true
        d8Reverse = false
        previewBypass = false
        presetKey = "flat"
        enabled = wasEnabled
        touch()
    }

    /**
     * Media3's Sonic treats `speed` as a tempo-only factor (pitch preserved) and `pitch` as a pure
     * frequency multiplier, so a vinyl-style control sets both at once. 432 Hz tuning multiplies
     * pitch by 432/440 (-31.77 cents) while keeping rhythm exact.
     */
    fun playbackParameters(): PlaybackParameters {
        if (!effectivelyEnabled) return PlaybackParameters(1f, 1f)
        val rate = (vinyl * tempo).coerceIn(0.1f, 4f)
        val tuningMul = if (tuning432Hz) PITCH_432_RATIO else 1.0
        val pitch = (vinyl * 2.0.pow((semitones / 12.0)) * tuningMul).toFloat().coerceIn(0.1f, 4f)
        return PlaybackParameters(rate, pitch)
    }

    fun isNeutral(): Boolean =
        !enabled || (
            bassBoost == 0f && subBass == 0f && clarity == 0f && punch == 0f &&
                vocalPresence == 0f && reverb == 0f && drive == 0f && chorus == 0f &&
                width == 0f && crossfeed == 0f && !d8On &&
                vinyl == 1f && tempo == 1f && semitones == 0f && !tuning432Hz &&
                bandGains().all { it == 0f }
            )

    /**
     * Exact combined frequency response (in dB) of the 10 proportional-Q EQ bands + 95 Hz Bass
     * Low-Shelf + 11.5 kHz Crystal Air High-Shelf at [freqHz]. Used by the Studio EQ graph so the
     * visual curve matches the real 64-bit biquad cascade.
     */
    fun evaluateEqResponseDb(freqHz: Float, sampleRate: Int = 48000): Float {
        val sr = sampleRate.coerceAtLeast(8000).toDouble()
        val f = freqHz.toDouble().coerceIn(16.0, sr * 0.48)
        val w = 2.0 * PI * f / sr
        val c = cos(w)
        val s = sin(w)
        val c2 = c * c - s * s
        val s2 = 2.0 * c * s

        val gains = bandGains()
        var re = 1.0
        var im = 0.0

        fun multiplyBiquad(b0: Double, b1: Double, b2: Double, a1: Double, a2: Double) {
            val nre = b0 + b1 * c + b2 * c2
            val nim = -(b1 * s + b2 * s2)
            val dre = 1.0 + a1 * c + a2 * c2
            val dim = -(a1 * s + a2 * s2)
            val d2 = dre * dre + dim * dim
            if (d2 > 1e-15) {
                val hr = (nre * dre + nim * dim) / d2
                val hi = (nim * dre - nre * dim) / d2
                val nr = re * hr - im * hi
                val ni = re * hi + im * hr
                re = nr
                im = ni
            }
        }

        for (i in 0 until BAND_COUNT) {
            val g = gains[i].toDouble()
            val hz = BAND_HZ[i].toDouble()
            if (abs(g) >= 0.05 && hz < sr * 0.49) {
                val q = 1.22 + 0.022 * abs(g)
                val w0 = 2.0 * PI * hz / sr
                val cw = cos(w0)
                val sw = sin(w0)
                val a = 10.0.pow(g / 40.0)
                val alpha = sw / (2.0 * q)
                val a0 = 1.0 + alpha / a
                multiplyBiquad(
                    (1.0 + alpha * a) / a0,
                    (-2.0 * cw) / a0,
                    (1.0 - alpha * a) / a0,
                    (-2.0 * cw) / a0,
                    (1.0 - alpha / a) / a0
                )
            }
        }

        val bass = bassBoost.toDouble()
        if (bass > 0.05) {
            val w0 = 2.0 * PI * 95.0 / sr
            val cw = cos(w0)
            val sw = sin(w0)
            val a = 10.0.pow(bass / 40.0)
            val inner = ((a + 1.0 / a) * (1.0 / 0.72 - 1.0) + 2.0).coerceAtLeast(0.05)
            val alpha = sw / 2.0 * sqrt(inner)
            val cross = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) + (a - 1.0) * cw + cross
            multiplyBiquad(
                a * ((a + 1.0) - (a - 1.0) * cw + cross) / a0,
                2.0 * a * ((a - 1.0) - (a + 1.0) * cw) / a0,
                a * ((a + 1.0) - (a - 1.0) * cw - cross) / a0,
                -2.0 * ((a - 1.0) + (a + 1.0) * cw) / a0,
                ((a + 1.0) + (a - 1.0) * cw - cross) / a0
            )
        }

        val airDb = (clarity / 100.0) * 4.2
        if (airDb > 0.05 && 11500.0 < sr * 0.49) {
            val w0 = 2.0 * PI * 11500.0 / sr
            val cw = cos(w0)
            val sw = sin(w0)
            val a = 10.0.pow(airDb / 40.0)
            val inner = ((a + 1.0 / a) * (1.0 / 0.68 - 1.0) + 2.0).coerceAtLeast(0.05)
            val alpha = sw / 2.0 * sqrt(inner)
            val cross = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cw + cross
            multiplyBiquad(
                a * ((a + 1.0) + (a - 1.0) * cw + cross) / a0,
                -2.0 * a * ((a - 1.0) + (a + 1.0) * cw) / a0,
                a * ((a + 1.0) + (a - 1.0) * cw - cross) / a0,
                2.0 * ((a - 1.0) - (a + 1.0) * cw) / a0,
                ((a + 1.0) - (a - 1.0) * cw - cross) / a0
            )
        }

        val mag2 = (re * re + im * im).coerceAtLeast(1e-9)
        return (10.0 * ln(mag2) / 2.302585092994046).toFloat()
    }

    private fun touch() {
        revision++
        writeToPrefs()
    }

    private fun readFromPrefs() {
        val p = prefs ?: return
        enabled = p.getBoolean("enabled", false)
        presetKey = p.getString("preset", "flat").orEmpty().ifBlank { "flat" }
        val stored = p.getString("bands", null)
        if (stored != null) {
            val parts = stored.split(",")
            for (i in 0 until BAND_COUNT) {
                val v = parts.getOrNull(i)?.toFloatOrNull() ?: 0f
                bands[i] = v.coerceIn(BAND_MIN, BAND_MAX)
            }
        }
        bassBoost = p.getFloat("bass", 0f).coerceIn(0f, BASS_MAX)
        subBass = p.getFloat("sub_bass", 0f).coerceIn(0f, 100f)
        clarity = p.getFloat("clarity", 0f).coerceIn(0f, 100f)
        punch = p.getFloat("punch", 0f).coerceIn(0f, 100f)
        vocalPresence = p.getFloat("vocal_presence", 0f).coerceIn(0f, 100f)
        reverb = p.getFloat("reverb", 0f).coerceIn(0f, 100f)
        reverbSize = p.getFloat("reverb_size", 45f).coerceIn(0f, 100f)
        drive = p.getFloat("drive", 0f).coerceIn(0f, 100f)
        chorus = p.getFloat("chorus", 0f).coerceIn(0f, 100f)
        width = p.getFloat("width", 0f).coerceIn(0f, 100f)
        crossfeed = p.getFloat("crossfeed", 0f).coerceIn(0f, 100f)
        vinyl = p.getFloat("vinyl", 1f).coerceIn(VINYL_MIN, VINYL_MAX)
        tempo = p.getFloat("tempo", 1f).coerceIn(VINYL_MIN, VINYL_MAX)
        semitones = p.getFloat("semitones", 0f).coerceIn(SEMI_MIN, SEMI_MAX)
        tuning432Hz = p.getBoolean("tuning_432", false)
        d8On = p.getBoolean("d8", false)
        d8EarToEar = p.getBoolean("d8_ear", false)
        d8Amount = p.getFloat("d8_amount", 100f).coerceIn(0f, 100f)
        d8TurnSeconds = p.getFloat("d8_turn", 8f).coerceIn(TURN_MIN_SECONDS, TURN_MAX_SECONDS)
        d8RiseFall = p.getFloat("d8_rise", 30f).coerceIn(0f, 100f)
        d8Room = p.getFloat("d8_room", 50f).coerceIn(0f, 100f)
        d8BassMiddle = p.getBoolean("d8_bass", true)
        d8Reverse = p.getBoolean("d8_reverse", false)
        decodeCustomPresets(p.getString(KEY_USER_PRESETS, null))
        revision++
    }

    private fun writeToPrefs() {
        val p = prefs ?: return
        val snapshot = bandGains()
        val encodedCustom = encodeCustomPresets()
        p.edit()
            .putBoolean("enabled", enabled)
            .putString("preset", presetKey)
            .putString("bands", snapshot.joinToString(","))
            .putFloat("bass", bassBoost)
            .putFloat("sub_bass", subBass)
            .putFloat("clarity", clarity)
            .putFloat("punch", punch)
            .putFloat("vocal_presence", vocalPresence)
            .putFloat("reverb", reverb)
            .putFloat("reverb_size", reverbSize)
            .putFloat("drive", drive)
            .putFloat("chorus", chorus)
            .putFloat("width", width)
            .putFloat("crossfeed", crossfeed)
            .putFloat("vinyl", vinyl)
            .putFloat("tempo", tempo)
            .putFloat("semitones", semitones)
            .putBoolean("tuning_432", tuning432Hz)
            .putBoolean("d8", d8On)
            .putBoolean("d8_ear", d8EarToEar)
            .putFloat("d8_amount", d8Amount)
            .putFloat("d8_turn", d8TurnSeconds)
            .putFloat("d8_rise", d8RiseFall)
            .putFloat("d8_room", d8Room)
            .putBoolean("d8_bass", d8BassMiddle)
            .putBoolean("d8_reverse", d8Reverse)
            .putString(KEY_USER_PRESETS, encodedCustom)
            .apply()
    }

    private fun encodeCustomPresets(): String = synchronized(guard) {
        customPresetsList.joinToString(";") { cp ->
            listOf(
                cp.key,
                cp.label,
                cp.bands.joinToString(","),
                cp.bassBoost,
                cp.subBass,
                cp.clarity,
                cp.punch,
                cp.vocalPresence,
                cp.drive,
                cp.chorus,
                cp.width,
                cp.crossfeed,
                cp.reverb,
                cp.reverbSize,
                cp.vinyl,
                cp.tempo,
                cp.semitones,
                if (cp.tuning432Hz) 1 else 0,
                if (cp.d8) 1 else 0
            ).joinToString("|")
        }
    }

    private fun decodeCustomPresets(raw: String?) {
        synchronized(guard) {
            customPresetsList.clear()
            if (raw.isNullOrBlank()) return
            raw.split(";").forEach { entry ->
                val f = entry.split("|")
                if (f.size >= 19) {
                    val bandParts = f[2].split(",")
                    val b = FloatArray(BAND_COUNT) { idx ->
                        (bandParts.getOrNull(idx)?.toFloatOrNull() ?: 0f).coerceIn(BAND_MIN, BAND_MAX)
                    }
                    customPresetsList.add(
                        Preset(
                            key = f[0],
                            label = f[1],
                            category = "Saved",
                            subtitle = "User custom studio preset",
                            bands = b,
                            bassBoost = (f[3].toFloatOrNull() ?: 0f).coerceIn(0f, BASS_MAX),
                            subBass = (f[4].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            clarity = (f[5].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            punch = (f[6].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            vocalPresence = (f[7].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            drive = (f[8].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            chorus = (f[9].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            width = (f[10].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            crossfeed = (f[11].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            reverb = (f[12].toFloatOrNull() ?: 0f).coerceIn(0f, 100f),
                            reverbSize = (f[13].toFloatOrNull() ?: 45f).coerceIn(0f, 100f),
                            vinyl = (f[14].toFloatOrNull() ?: 1f).coerceIn(VINYL_MIN, VINYL_MAX),
                            tempo = (f[15].toFloatOrNull() ?: 1f).coerceIn(VINYL_MIN, VINYL_MAX),
                            semitones = (f[16].toFloatOrNull() ?: 0f).coerceIn(SEMI_MIN, SEMI_MAX),
                            tuning432Hz = f[17] == "1",
                            d8 = f[18] == "1",
                            isCustom = true
                        )
                    )
                }
            }
        }
    }
}
