package com.sonicpulse.music.data.lyrics

import android.content.Context
import android.content.SharedPreferences

/** Lyrics preferences. Positive offsets show lyrics earlier. */
object LyricsSettings {
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("sonicpulse_lyrics", Context.MODE_PRIVATE)
        }
    }

    private fun bool(key: String, default: Boolean) = prefs?.getBoolean(key, default) ?: default
    private fun int(key: String, default: Int) = prefs?.getInt(key, default) ?: default
    private fun put(block: SharedPreferences.Editor.() -> Unit) {
        prefs?.edit()?.apply(block)?.apply()
    }

    var preferWordSync: Boolean
        get() = bool("words", true)
        set(v) = put { putBoolean("words", v) }
    var showOnPlayer: Boolean
        get() = bool("on_player", true)
        set(v) = put { putBoolean("on_player", v) }
    var autoScroll: Boolean
        get() = bool("auto_scroll", true)
        set(v) = put { putBoolean("auto_scroll", v) }
    var tapToSeek: Boolean
        get() = bool("tap_seek", true)
        set(v) = put { putBoolean("tap_seek", v) }
    var keepScreenOn: Boolean
        get() = bool("screen_on", true)
        set(v) = put { putBoolean("screen_on", v) }
    var centered: Boolean
        get() = bool("centered", false)
        set(v) = put { putBoolean("centered", v) }
    var textSizeSp: Int
        get() = int("text_size", 20)
        set(v) = put { putInt("text_size", v.coerceIn(14, 32)) }
    var lineGapDp: Int
        get() = int("line_gap", 8)
        set(v) = put { putInt("line_gap", v.coerceIn(2, 24)) }
    var globalOffsetMs: Int
        get() = int("offset", 0)
        set(v) = put { putInt("offset", v.coerceIn(-10_000, 10_000)) }

    fun songOffsetMs(videoId: String): Int = int("offset_$videoId", 0)

    fun setSongOffsetMs(videoId: String, value: Int) = put {
        if (value == 0) remove("offset_$videoId") else putInt("offset_$videoId", value)
    }

    fun totalOffsetMs(videoId: String): Int = globalOffsetMs + songOffsetMs(videoId)

    var order: List<LyricsSource>
        get() {
            val saved = prefs?.getString("order", "").orEmpty().split(',')
                .mapNotNull { name -> LyricsSource.entries.firstOrNull { it.name == name } }
            return (saved + LyricsSource.entries).distinct()
        }
        set(v) = put { putString("order", v.joinToString(",") { it.name }) }

    fun isEnabled(source: LyricsSource): Boolean = bool("source_${source.name}", true)

    fun setEnabled(source: LyricsSource, enabled: Boolean) = put { putBoolean("source_${source.name}", enabled) }

    val enabledOrder: List<LyricsSource>
        get() = order.filter(::isEnabled)
}
