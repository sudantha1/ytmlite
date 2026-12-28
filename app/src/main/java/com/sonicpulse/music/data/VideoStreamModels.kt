package com.sonicpulse.music.data

/**
 * User-selectable video streaming resolution tier.
 * Defaults to [P360] (360p) for instant keyframe startup and balanced mobile data usage.
 */
enum class VideoQuality(
    val maxHeight: Int,
    val maxWidth: Int,
    val badge: String,
    val title: String,
    val description: String,
) {
    P144(
        maxHeight = 144,
        maxWidth = 256,
        badge = "144p",
        title = "144p (Ultra Data Saver)",
        description = "Minimum data usage · ~80–120 kbps video"
    ),
    P240(
        maxHeight = 240,
        maxWidth = 426,
        badge = "240p",
        title = "240p (Low)",
        description = "Light mobile data usage on slow links"
    ),
    P360(
        maxHeight = 360,
        maxWidth = 640,
        badge = "360p",
        title = "360p (Standard · Default)",
        description = "Instant startup & balanced clarity"
    ),
    P480(
        maxHeight = 480,
        maxWidth = 854,
        badge = "480p",
        title = "480p (SD)",
        description = "Crisp standard definition for phone screens"
    ),
    P720(
        maxHeight = 720,
        maxWidth = 1280,
        badge = "720p HD",
        title = "720p (HD)",
        description = "Sharp high-definition music videos"
    ),
    P1080(
        maxHeight = 1080,
        maxWidth = 1920,
        badge = "1080p FHD",
        title = "1080p (Full HD)",
        description = "Maximum detail · best on fast Wi-Fi"
    );

    companion object {
        val DEFAULT = P360

        fun fromName(raw: String?): VideoQuality =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * Maps a song (which may be a static square Art Track Video, ATV) to its real playable
 * Music Video (OMV / UGC) counterpart on YouTube.
 */
data class VideoCounterpart(
    val songVideoId: String,
    val videoId: String,
    val title: String,
    val durationSec: Long,
    val thumbnailUrl: String?,
    val isSameTrack: Boolean = songVideoId == videoId,
)

/**
 * One direct HTTPS media track (muxed video+audio, video-only fMP4/WebM, or audio-only M4A/WebM)
 * ready for bounded-range streaming through HttpRangeInputStream.
 */
data class DirectMediaTrack(
    val videoId: String,
    val url: String,
    val headers: Map<String, String>,
    val contentLengthBytes: Long?,
    val itag: Int,
    val mimeType: String,
    val bitrate: Int,
    val width: Int = 0,
    val height: Int = 0,
    val nominalHeight: Int = 0,
    val durationSeconds: Long? = null,
    val clientName: String = "unknown",
)

/**
 * Resolved playable video stream for a track at a requested [VideoQuality].
 *
 * - [MuxedProgressive]: Single interleaved MP4 stream (e.g. itag 18 at 360p) — fastest 1-connection startup.
 * - [AdaptiveMerged]: Separate video + audio fMP4/WebM tracks paired via Media3 MergingMediaSource.
 * - [Hls]: Multi-variant HLS (.m3u8) manifest constrained by max video dimensions.
 */
sealed class ResolvedVideoStream(
    open val videoId: String,
    open val requestedQuality: VideoQuality,
    open val actualHeight: Int,
    open val width: Int,
    open val durationSeconds: Long?,
    open val expiresAtMs: Long,
    open val clientName: String,
) {
    val resolutionBadge: String
        get() = if (actualHeight > 0) "${actualHeight}p" else requestedQuality.badge

    data class MuxedProgressive(
        override val videoId: String,
        override val requestedQuality: VideoQuality,
        val track: DirectMediaTrack,
        override val actualHeight: Int,
        override val width: Int,
        override val durationSeconds: Long?,
        override val expiresAtMs: Long,
        override val clientName: String,
    ) : ResolvedVideoStream(videoId, requestedQuality, actualHeight, width, durationSeconds, expiresAtMs, clientName)

    data class AdaptiveMerged(
        override val videoId: String,
        override val requestedQuality: VideoQuality,
        val videoTrack: DirectMediaTrack,
        val audioTrack: DirectMediaTrack,
        override val actualHeight: Int,
        override val width: Int,
        override val durationSeconds: Long?,
        override val expiresAtMs: Long,
        override val clientName: String,
    ) : ResolvedVideoStream(videoId, requestedQuality, actualHeight, width, durationSeconds, expiresAtMs, clientName)

    data class Hls(
        override val videoId: String,
        override val requestedQuality: VideoQuality,
        val hlsUrl: String,
        val headers: Map<String, String>,
        val maxHeight: Int,
        val maxWidth: Int,
        override val durationSeconds: Long?,
        override val expiresAtMs: Long,
        override val clientName: String,
    ) : ResolvedVideoStream(videoId, requestedQuality, maxHeight, maxWidth, durationSeconds, expiresAtMs, clientName)
}
