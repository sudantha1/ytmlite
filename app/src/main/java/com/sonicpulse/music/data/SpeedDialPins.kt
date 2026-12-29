package com.sonicpulse.music.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Songs the user pinned to the front of the speed dial, newest last. */
object SpeedDialPins {
    private const val MAX = 18

    private fun prefs(context: Context) =
        context.getSharedPreferences("sonicpulse_speed_dial", Context.MODE_PRIVATE)

    fun list(context: Context): List<SongItem> = runCatching {
        val array = JSONArray(prefs(context).getString("pins", "[]"))
        (0 until array.length()).map { index ->
            val o = array.getJSONObject(index)
            SongItem(
                o.getString("videoId"), o.getString("title"), o.getString("artist"), o.getString("url"),
                o.optString("thumbnail").ifEmpty { null }, o.optLong("duration")
            )
        }
    }.getOrDefault(emptyList())

    fun toggle(context: Context, song: SongItem) {
        val current = list(context)
        val next = if (current.any { it.videoId == song.videoId }) {
            current.filterNot { it.videoId == song.videoId }
        } else {
            (current + song).takeLast(MAX)
        }
        val array = JSONArray()
        next.forEach {
            array.put(
                JSONObject().put("videoId", it.videoId).put("title", it.title).put("artist", it.artist)
                    .put("url", it.url).put("thumbnail", it.thumbnailUrl.orEmpty()).put("duration", it.durationSec)
            )
        }
        prefs(context).edit().putString("pins", array.toString()).apply()
    }
}
