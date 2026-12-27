package com.sonicpulse.music.player

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.PlaybackParameters
import kotlin.math.pow

/**
 * The single source of truth for the sound chain, read by [SoundFxAudioProcessor] on the playback
 * thread and written by the Effects tab. The service and the UI run in the same process, so the
 * processor can poll [revision] instead of needing any IPC: a change is picked up on the next audio
 * block, which is why dragging a band feels immediate.
 *
 * [enabled] is the master switch. When it is off the processor copies buffers untouched and the
 * player is allowed to use hardware audio offload again.
 */
object SoundState {

    const val BAND_COUNT = 10
    val BAND_HZ = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    val BAND_LABELS = arrayOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    const val BAND_MIN = -15f
    const val BAND_MAX = 15f

    const val BASS_MAX = 12f
    const val VINYL_MIN = 0.75f
    const val VINYL_MAX = 1.25f
    const val SEMI_MIN = -6f
    const val SEMI_MAX = 6f

    /** One tap on the preset strip. Values mirror the reference screenshots band for band. */
    data class Preset(
        val key: String,
        val label: String,
        val bands: FloatArray,
        val bassBoost: Float = 0f,
        val reverb: Float = 0f,
        val drive: Float = 0f,
        val width: Float = 0f,
        val vinyl: Float = 1f,
        val tempo: Float = 1f,
        val semitones: Float = 0f,
        val d8: Boolean = false,
        val clarity: Float = 0f
    )

    val PRESETS = listOf(
        Preset("flat", "Flat", FloatArray(BAND_COUNT)),
        Preset("crystal", "Crystal clear", FloatArray(BAND_COUNT), width = 15f, clarity = 65f),
        Preset(
            "bass", "Bass boost",
            floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
            bassBoost = 4f
        ),
        Preset(
            "slowed", "Slowed + reverb",
            floatArrayOf(2f, 2f, 1f, 0f, 0f, 0f, -1f, -2f, -3f, -4f),
            reverb = 45f, vinyl = 0.88f
        ),
        Preset(
            "nightcore", "Nightcore",
            floatArrayOf(1f, 1f, 0f, 0f, 0f, 0f, 1f, 2f, 2f, 1f),
            vinyl = 1.22f
        ),
        Preset(
            "vocals", "Vocals",
            floatArrayOf(-2f, -2f, -1f, 1f, 3f, 4f, 3f, 1f, 0f, -1f)
        ),
        Preset(
            "electronic", "Electronic",
            floatArrayOf(5f, 4f, 1f, 0f, -2f, 1f, 0f, 1f, 4f, 5f)
        ),
        Preset(
            "rock", "Rock",
            floatArrayOf(4f, 3f, 2f, 0f, -1f, -1f, 0f, 2f, 3f, 4f)
        ),
        Preset(
            "lofi", "Lo-fi",
            floatArrayOf(2f, 2f, 1f, 0f, -1f, -2f, -4f, -6f, -8f, -10f),
            drive = 12f
        ),
        Preset(
            "hall", "Concert hall",
            floatArrayOf(1f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 1f, 0f),
            reverb = 70f
        ),
        Preset(
            "d8", "8D", FloatArray(BAND_COUNT),
            width = 20f, d8 = true
        )
    )

    const val TURN_MIN_SECONDS = 4f
    const val TURN_MAX_SECONDS = 24f

    private const val PREF_NAME = "sound_effects"

    private var prefs: SharedPreferences? = null

    @Volatile
    var enabled = false
        private set

    @Volatile
    var presetKey = "flat"
        private set

    /** Graphic EQ gains in dB, indexed by [BAND_LABELS]. Guarded by [guard]. */
    val bands = FloatArray(BAND_COUNT)
    private val guard = Any()

    @Volatile
    var bassBoost = 0f
        private set

    @Volatile
    var reverb = 0f
        private set

    /** 0 … 100: less low-mid mud, more presence and air. */
    @Volatile
    var clarity = 0f
        private set

    @Volatile
    var drive = 0f
        private set

    @Volatile
    var width = 0f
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

    /** True while anything at all is switched on; the service drops audio offload for this. */
    val active: Boolean get() = enabled

    /** True when there is real DSP to do — otherwise the processor just copies buffers. */
    fun anyEffect(): Boolean {
        if (!enabled) return false
        if (bassBoost > 0f || reverb > 0f || drive > 0f || width > 0f || clarity > 0f || d8On) return true
        synchronized(guard) {
            for (b in bands) if (b != 0f) return true
        }
        return false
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
        val preset = PRESETS.firstOrNull { it.key == key } ?: return
        synchronized(guard) { preset.bands.copyInto(bands) }
        presetKey = key
        bassBoost = preset.bassBoost
        reverb = preset.reverb
        drive = preset.drive
        width = preset.width
        vinyl = preset.vinyl
        tempo = preset.tempo
        semitones = preset.semitones
        d8On = preset.d8
        clarity = preset.clarity
        setEnabled(true)
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        touch()
    }

    /** Any direct tweak leaves the preset strip: the state no longer matches a named preset. */
    fun setBand(index: Int, valueDb: Float) {
        if (index !in 0 until BAND_COUNT) return
        synchronized(guard) { bands[index] = valueDb.coerceIn(BAND_MIN, BAND_MAX) }
        presetKey = "custom"
        touch()
    }

    fun setBassBoost(value: Float) {
        bassBoost = value.coerceIn(0f, BASS_MAX); presetKey = "custom"; touch()
    }

    fun setReverb(value: Float) {
        reverb = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setClarity(value: Float) {
        clarity = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setDrive(value: Float) {
        drive = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
    }

    fun setWidth(value: Float) {
        width = value.coerceIn(0f, 100f); presetKey = "custom"; touch()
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
        // Two seconds a lap is a shudder, not an orbit, and thirty is a standstill: this is the
        // window a source can actually be heard travelling around a head in.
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

    fun resetAll() {
        applyPreset("flat")
        setD8EarToEar(false)
        setD8Amount(100f)
        setD8TurnSeconds(8f)
        setD8RiseFall(30f)
        setD8Room(50f)
        setD8BassMiddle(true)
        setD8Reverse(false)
        presetKey = "flat"
        touch()
    }

    /**
     * Media3's Sonic treats `speed` as a tempo-only factor (pitch preserved) and `pitch` as a pure
     * frequency multiplier, so a vinyl-style control is both at once: with speed == pitch the
     * time-stretch cancels out and only the resampling remains.
     */
    fun playbackParameters(): PlaybackParameters {
        // The master switch means 'play this track as it is'. Everything the audio processor does is
        // bypassed inside the processor, but speed and pitch are applied by the player itself, so the
        // gate has to be here too: with it missing, a track loaded through 'Slowed + reverb' carried on
        // at 0.88x after the switch was turned off, which is exactly the effect the listener asked to
        // remove. The knob values are untouched, so switching back on restores them.
        if (!enabled) return PlaybackParameters(1f, 1f)
        val rate = (vinyl * tempo).coerceIn(0.1f, 4f)
        val pitch = (vinyl * 2.0.pow((semitones / 12.0).toDouble())).toFloat().coerceIn(0.1f, 4f)
        return PlaybackParameters(rate, pitch)
    }

    /** Default when nothing is active, so the caller can tell "neutral" from "applied". */
    fun isNeutral(): Boolean =
        !enabled || (
            bassBoost == 0f && reverb == 0f && drive == 0f && width == 0f && clarity == 0f && !d8On &&
                vinyl == 1f && tempo == 1f && semitones == 0f &&
                bandGains().all { it == 0f }
            )

    /** Publishes a change: bump the revision, then persist. */
    private fun touch() {
        revision++
        writeToPrefs()
    }

    private fun readFromPrefs() {
        val p = prefs ?: return
        enabled = p.getBoolean("enabled", false)
        presetKey = p.getString("preset", "flat").orEmpty()
        val stored = p.getString("bands", null)
        if (stored != null) {
            val parts = stored.split(",")
            for (i in 0 until BAND_COUNT) {
                val v = parts.getOrNull(i)?.toFloatOrNull() ?: 0f
                bands[i] = v.coerceIn(BAND_MIN, BAND_MAX)
            }
        }
        bassBoost = p.getFloat("bass", 0f)
        reverb = p.getFloat("reverb", 0f)
        drive = p.getFloat("drive", 0f)
        width = p.getFloat("width", 0f)
        vinyl = p.getFloat("vinyl", 1f)
        tempo = p.getFloat("tempo", 1f)
        semitones = p.getFloat("semitones", 0f)
        d8On = p.getBoolean("d8", false)
        clarity = p.getFloat("clarity", 0f)
        d8EarToEar = p.getBoolean("d8_ear", false)
        d8Amount = p.getFloat("d8_amount", 100f)
        d8TurnSeconds = p.getFloat("d8_turn", 8f).coerceIn(TURN_MIN_SECONDS, TURN_MAX_SECONDS)
        d8RiseFall = p.getFloat("d8_rise", 30f)
        d8Room = p.getFloat("d8_room", 50f)
        d8BassMiddle = p.getBoolean("d8_bass", true)
        d8Reverse = p.getBoolean("d8_reverse", false)
        revision++
    }

    private fun writeToPrefs() {
        val p = prefs ?: return
        val snapshot = bandGains()
        p.edit()
            .putBoolean("enabled", enabled)
            .putString("preset", presetKey)
            .putString("bands", snapshot.joinToString(","))
            .putFloat("bass", bassBoost)
            .putFloat("reverb", reverb)
            .putFloat("drive", drive)
            .putFloat("width", width)
            .putFloat("vinyl", vinyl)
            .putFloat("tempo", tempo)
            .putFloat("semitones", semitones)
            .putBoolean("d8", d8On)
            .putFloat("clarity", clarity)
            .putBoolean("d8_ear", d8EarToEar)
            .putFloat("d8_amount", d8Amount)
            .putFloat("d8_turn", d8TurnSeconds)
            .putFloat("d8_rise", d8RiseFall)
            .putFloat("d8_room", d8Room)
            .putBoolean("d8_bass", d8BassMiddle)
            .putBoolean("d8_reverse", d8Reverse)
            .apply()
    }
}
