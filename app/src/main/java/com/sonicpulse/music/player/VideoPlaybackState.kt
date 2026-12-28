package com.sonicpulse.music.player

import android.net.Uri
import androidx.media3.common.MediaItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.VideoCounterpart
import com.sonicpulse.music.data.VideoQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared single-process reactive state for the Now Playing Song / Video switch.
 *
 * Kept lightweight and lock-free via [StateFlow]s so [PlaybackService] and `NowPlayingActivity`
 * stay in instant sync across mode switches, track skips, quality changes, PiP, and fullscreen.
 */
object VideoPlaybackState {

    const val VIDEO_URI_SCHEME = "sonicpulse"
    const val VIDEO_URI_HOST = "video"

    data class ActiveVideoInfo(
        val songVideoId: String,
        val playingVideoId: String,
        val quality: VideoQuality,
        val actualHeight: Int,
        val videoWidth: Int = 16,
        val videoHeight: Int = 9,
        val firstFrameRendered: Boolean = false,
        val posterUrl: String? = null,
    ) {
        val resolutionLabel: String
            get() = if (actualHeight > 0) "${actualHeight}p" else quality.badge
    }

    private val _isVideoMode = MutableStateFlow(false)
    val isVideoMode: StateFlow<Boolean> = _isVideoMode.asStateFlow()

    private val _isLoadingVideo = MutableStateFlow(false)
    val isLoadingVideo: StateFlow<Boolean> = _isLoadingVideo.asStateFlow()

    private val _activeVideo = MutableStateFlow<ActiveVideoInfo?>(null)
    val activeVideo: StateFlow<ActiveVideoInfo?> = _activeVideo.asStateFlow()

    private val _surfaceAttached = MutableStateFlow(false)
    val surfaceAttached: StateFlow<Boolean> = _surfaceAttached.asStateFlow()

    private val _statusMessage = MutableStateFlow<Pair<Long, String>?>(null)
    val statusMessage: StateFlow<Pair<Long, String>?> = _statusMessage.asStateFlow()

    fun setVideoModeFlag(enabled: Boolean) {
        _isVideoMode.value = enabled
        if (!enabled) {
            _isLoadingVideo.value = false
            _activeVideo.value = null
        }
    }

    fun setLoading(loading: Boolean) {
        _isLoadingVideo.value = loading
    }

    fun setActiveVideo(info: ActiveVideoInfo?) {
        _activeVideo.value = info
    }

    fun updateRenderedDimensions(width: Int, height: Int) {
        val cur = _activeVideo.value ?: return
        if (width > 0 && height > 0 && (cur.videoWidth != width || cur.videoHeight != height)) {
            _activeVideo.value = cur.copy(videoWidth = width, videoHeight = height)
        }
    }

    fun markFirstFrameRendered() {
        val cur = _activeVideo.value ?: return
        if (!cur.firstFrameRendered) {
            _activeVideo.value = cur.copy(firstFrameRendered = true)
        }
    }

    fun setSurfaceAttached(attached: Boolean) {
        _surfaceAttached.value = attached
    }

    fun postMessage(message: String) {
        _statusMessage.value = System.nanoTime() to message
    }

    fun buildVideoUri(
        counterpart: VideoCounterpart,
        quality: VideoQuality,
        nonce: Long = System.currentTimeMillis(),
    ): Uri = Uri.Builder()
        .scheme(VIDEO_URI_SCHEME)
        .authority(VIDEO_URI_HOST)
        .appendPath(counterpart.videoId)
        .appendQueryParameter("origin", counterpart.songVideoId)
        .appendQueryParameter("q", quality.name)
        .appendQueryParameter("n", nonce.toString())
        .build()

    fun isVideoMediaItem(item: MediaItem?): Boolean {
        val uri = item?.localConfiguration?.uri ?: return false
        return uri.scheme == VIDEO_URI_SCHEME && uri.host == VIDEO_URI_HOST
    }

    fun extractTargetVideoId(item: MediaItem?): String? {
        val uri = item?.localConfiguration?.uri ?: return null
        if (uri.scheme != VIDEO_URI_SCHEME || uri.host != VIDEO_URI_HOST) return null
        return uri.lastPathSegment?.takeIf { it.isNotBlank() }
    }

    fun extractQuality(item: MediaItem?): VideoQuality {
        val raw = item?.localConfiguration?.uri?.getQueryParameter("q")
        return VideoQuality.fromName(raw)
    }

    fun canonicalSongId(item: MediaItem?): String {
        if (item == null) return ""
        val origin = item.localConfiguration?.uri?.getQueryParameter("origin")
        if (!origin.isNullOrBlank()) return origin
        return SongItem.extractVideoId(item.mediaId)
    }
}
