package com.sonicpulse.music.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Speed dial pins (songs, albums, playlists, artists) and which home shelves are hidden. */
object HomePrefs {
    private const val MAX_PINS = 18

    private fun prefs(context: Context) = context.getSharedPreferences("sonicpulse_home", Context.MODE_PRIVATE)

    fun idOf(item: Any): String = when (item) {
        is SongItem -> item.videoId
        is BrowseCardItem -> item.browseId
        else -> ""
    }

    fun pins(context: Context): List<Any> = runCatching {
        val array = JSONArray(prefs(context).getString("pins", "[]"))
        (0 until array.length()).map { index ->
            val o = array.getJSONObject(index)
            val image = o.optString("thumbnail").ifEmpty { null }
            if (o.has("browseId")) {
                BrowseCardItem(
                    o.getString("browseId"), o.getString("title"), o.optString("subtitle"), image,
                    isAlbum = o.optBoolean("album"), isArtist = o.optBoolean("artist")
                )
            } else {
                SongItem(
                    o.getString("videoId"), o.getString("title"), o.getString("by"), o.getString("url"),
                    image, o.optLong("duration")
                )
            }
        }
    }.getOrDefault(emptyList())

    fun togglePin(context: Context, item: Any) {
        val current = pins(context)
        val id = idOf(item)
        val next = if (current.any { idOf(it) == id }) {
            current.filterNot { idOf(it) == id }
        } else {
            (current + item).takeLast(MAX_PINS)
        }
        val array = JSONArray()
        next.forEach { pin ->
            val o = JSONObject()
            if (pin is SongItem) {
                o.put("videoId", pin.videoId).put("title", pin.title).put("by", pin.artist).put("url", pin.url)
                    .put("thumbnail", pin.thumbnailUrl.orEmpty()).put("duration", pin.durationSec)
            } else if (pin is BrowseCardItem) {
                o.put("browseId", pin.browseId).put("title", pin.title).put("subtitle", pin.subtitle)
                    .put("thumbnail", pin.thumbnailUrl.orEmpty()).put("album", pin.isAlbum).put("artist", pin.isArtist)
            }
            array.put(o)
        }
        prefs(context).edit().putString("pins", array.toString()).apply()
    }

    const val SPEED_DIAL = "Speed dial"

    fun keyOf(section: HomeSection): String = when {
        section.label?.contains("similar", ignoreCase = true) == true -> "Similar to"
        else -> section.title
    }

    fun hidden(context: Context): Set<String> = prefs(context).getStringSet("hidden", emptySet()).orEmpty()

    fun setHidden(context: Context, key: String, hide: Boolean) {
        val next = hidden(context).toMutableSet()
        if (hide) next.add(key) else next.remove(key)
        prefs(context).edit().putStringSet("hidden", next).apply()
    }

    /** Shelf names met so far, so the settings list matches what this account is actually served. */
    fun known(context: Context): List<String> =
        prefs(context).getString("known", "").orEmpty().split('\n').filter { it.isNotBlank() }

    fun remember(context: Context, keys: List<String>) {
        val old = known(context)
        val next = (old + keys).distinct().takeLast(40)
        if (next != old) prefs(context).edit().putString("known", next.joinToString("\n")).apply()
    }
}
