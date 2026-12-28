package com.sonicpulse.music.player

import android.net.Uri
import android.view.TextureView
import androidx.media3.common.MediaItem
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.data.VideoCounterpart
import com.sonicpulse.music.data.VideoQuality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/**
 * Shared single-process reactive state for the Now Playing Song / Video switch.
 *
 * Kept lightweight and lock-free via [StateFlow]s plus a direct main-thread [TextureView] binder so
 * [PlaybackService] and `NowPlayingActivity` stay in instant sync across mode switches, Mini Player
 * <-> Full Player transitions, track skips, quality changes, PiP, and fullscreen.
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

    /** Updated by PlaybackService so SabrInputStream readahead always knows the live playhead. */
    @Volatile
    var livePlaybackPositionMs: Long = 0L

    private val _isVideoMode = MutableStateFlow(false)
    val isVideoMode: StateFlow<Boolean> = _isVideoMode.asStateFlow()

    private val _isLoadingVideo = MutableStateFlow(false)
    val isLoadingVideo: StateFlow<Boolean> = _isLoadingVideo.asStateFlow()

    private val _activeVideo = MutableStateFlow<ActiveVideoInfo?>(null)
    val activeVideo: StateFlow<ActiveVideoInfo?> = _activeVideo.asStateFlow()

    private val _surfaceAttached = MutableStateFlow(false)
    val surfaceAttached: StateFlow<Boolean> = _surfaceAttached.asStateFlow()

    /** Increments every time ExoPlayer renders the first frame onto a newly attached TextureView. */
    private val _renderedFrameSeq = MutableStateFlow(0L)
    val renderedFrameSeq: StateFlow<Long> = _renderedFrameSeq.asStateFlow()

    private val _statusMessage = MutableStateFlow<Pair<Long, String>?>(null)
    val statusMessage: StateFlow<Pair<Long, String>?> = _statusMessage.asStateFlow()

    private var activeTextureViewRef: WeakReference<TextureView>? = null
    private var surfaceBinder: ((attach: TextureView?, clear: TextureView?) -> Unit)? = null

    fun registerPlayerSurfaceBinder(binder: ((attach: TextureView?, clear: TextureView?) -> Unit)?) {
        surfaceBinder = binder
        val existing = activeTextureViewRef?.get()
        if (binder != null && existing != null) {
            binder(existing, null)
        }
    }

    /**
     * Binds [textureView] directly to [PlaybackService]'s ExoPlayer on the main thread with zero
     * Binder IPC delay. Immune to overlapping Activity A `onStop` / Activity B `onStart` races.
     */
    fun attachTextureView(textureView: TextureView) {
        val prev = activeTextureViewRef?.get()
        // The UI calls this on every state change. Re-binding the same view makes ExoPlayer build a
        // new Surface and swap the decoder output again, which can stall a playing video.
        if (prev === textureView && _surfaceAttached.value) return
        activeTextureViewRef = WeakReference(textureView)
        _surfaceAttached.value = true
        surfaceBinder?.invoke(textureView, if (prev != null && prev !== textureView) prev else null)
    }

    fun detachTextureView(textureView: TextureView) {
        val current = activeTextureViewRef?.get()
        if (current === textureView || current == null) {
            activeTextureViewRef = null
            _surfaceAttached.value = false
            surfaceBinder?.invoke(null, textureView)
        }
    }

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
        _renderedFrameSeq.value = _renderedFrameSeq.value + 1L
        val cur = _activeVideo.value ?: return
        if (!cur.firstFrameRendered) {
            _activeVideo.value = cur.copy(firstFrameRendered = true)
        }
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
