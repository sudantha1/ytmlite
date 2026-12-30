package com.sonicpulse.music.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Songs, albums, artists and playlists last opened from search ("From recent searches"). */
object RecentItems {
    private const val PREFS = "search_recent_items"
    private const val KEY = "items"

    private fun idOf(item: SearchResultItem) = when (item) {
        is SearchResultItem.Song -> item.song.videoId
        is SearchResultItem.Collection -> item.card.browseId
    }

    fun load(context: Context): List<SearchResultItem> = runCatching {
        val array = JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]"))
        List(array.length()) { index ->
            val o = array.getJSONObject(index)
            val thumb = o.optString("thumb").takeIf { it.isNotBlank() }
            if (o.has("videoId")) {
                SearchResultItem.Song(
                    SongItem.fromVideoId(
                        videoId = o.getString("videoId"),
                        title = o.getString("title"),
                        artist = o.optString("subtitle"),
                        thumbnailUrl = thumb,
                        durationSec = o.optLong("duration")
                    )
                )
            } else {
                SearchResultItem.Collection(
                    BrowseCardItem(
                        browseId = o.getString("browseId"),
                        title = o.getString("title"),
                        subtitle = o.optString("subtitle"),
                        thumbnailUrl = thumb,
                        isAlbum = o.optBoolean("album"),
                        isArtist = o.optBoolean("artist")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    fun add(context: Context, item: SearchResultItem) =
        save(context, (listOf(item) + load(context)).distinctBy(::idOf).take(10))

    fun remove(context: Context, item: SearchResultItem) =
        save(context, load(context).filterNot { idOf(it) == idOf(item) })

    fun clear(context: Context) = save(context, emptyList())

    private fun save(context: Context, items: List<SearchResultItem>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                when (item) {
                    is SearchResultItem.Song -> JSONObject()
                        .put("videoId", item.song.videoId)
                        .put("title", item.song.title)
                        .put("subtitle", item.song.artist)
                        .put("thumb", item.song.thumbnailUrl.orEmpty())
                        .put("duration", item.song.durationSec)
                    is SearchResultItem.Collection -> JSONObject()
                        .put("browseId", item.card.browseId)
                        .put("title", item.card.title)
                        .put("subtitle", item.card.subtitle)
                        .put("thumb", item.card.thumbnailUrl.orEmpty())
                        .put("album", item.card.isAlbum)
                        .put("artist", item.card.isArtist)
                }
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
    }
}
