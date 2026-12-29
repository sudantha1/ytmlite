package com.sonicpulse.music.data

import android.content.Context

/** Disliked songs and blocked artists: kept out of radio queues and skipped when autoplay reaches them. */
object BlockedStore {
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs() = appContext?.getSharedPreferences("sonicpulse_blocked", Context.MODE_PRIVATE)

    private fun set(key: String): Set<String> = prefs()?.getStringSet(key, emptySet()).orEmpty()

    private fun change(key: String, value: String, add: Boolean) {
        val next = set(key).toMutableSet()
        if (add) next.add(value) else next.remove(value)
        prefs()?.edit()?.putStringSet(key, next)?.apply()
    }

    private fun names(artist: String) =
        artist.split('•', ',', '&').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun isDisliked(videoId: String) = videoId in set("songs")

    fun setDisliked(videoId: String, disliked: Boolean) = change("songs", videoId, disliked)

    fun isArtistBlocked(artist: String) = names(artist).firstOrNull()?.let { it in set("artists") } == true

    fun setArtistBlocked(artist: String, blocked: Boolean) {
        names(artist).firstOrNull()?.let { change("artists", it, blocked) }
    }

    fun isBlocked(videoId: String, artist: String): Boolean {
        val artists = set("artists")
        return isDisliked(videoId) || (artists.isNotEmpty() && names(artist).any { it in artists })
    }
}
