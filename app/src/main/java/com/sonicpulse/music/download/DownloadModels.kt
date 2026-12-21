package com.sonicpulse.music.download

import com.sonicpulse.music.data.SongItem
import java.io.File
import java.util.Locale

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    TAGGING,
    COMPLETED,
    FAILED;

    val isActive: Boolean
        get() = this == QUEUED || this == DOWNLOADING || this == TAGGING

    val isPending: Boolean
        get() = this != COMPLETED

    companion object {
        fun fromName(name: String?): DownloadStatus =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: FAILED
    }
}

data class DownloadRecord(
    val videoId: String,
    val url: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val thumbnailUrl: String? = null,
    val artworkPath: String? = null,
    val durationSec: Long = 0L,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val filePath: String? = null,
    val mediaStoreUri: String? = null,
    val mimeType: String? = null,
    val displayFileName: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long = 0L,
) {
    /**
     * Prefers the locally retained artwork file so completed downloads show cover art
     * even when the device is completely offline.
     */
    fun bestArtworkModel(): Any? {
        val local = artworkPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        return local ?: thumbnailUrl
    }

    fun bestArtworkUriString(): String? {
        val local = artworkPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        return local?.toURI()?.toString() ?: thumbnailUrl
    }

    fun toSongItem(): SongItem = SongItem(
        videoId = videoId,
        title = title,
        artist = artist,
        url = SongItem.normalizeUrl(url.ifBlank { videoId }),
        thumbnailUrl = bestArtworkUriString(),
        durationSec = durationSec,
    )
}

data class DownloadTaskUi(
    val record: DownloadRecord,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long? = null,
) {
    val videoId: String get() = record.videoId
    val status: DownloadStatus get() = record.status
    val downloadedBytes: Long get() = record.downloadedBytes
    val totalBytes: Long get() = record.totalBytes

    /** 0..100 when totalBytes is known, or -1 for indeterminate progress. */
    val progressPercent: Int
        get() = when {
            status == DownloadStatus.COMPLETED -> 100
            status == DownloadStatus.TAGGING -> 100
            totalBytes > 0L -> ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            else -> -1
        }

    fun formatTelemetryLine(): String = when (status) {
        DownloadStatus.QUEUED -> {
            if (downloadedBytes > 0L && totalBytes > 0L) {
                "Waiting • ${DownloadFormatters.formatBytes(downloadedBytes)} / ${DownloadFormatters.formatBytes(totalBytes)} (${progressPercent.coerceAtLeast(0)}%)"
            } else {
                "Waiting in queue…"
            }
        }

        DownloadStatus.TAGGING -> "Embedding cover art & saving to Music…"

        DownloadStatus.DOWNLOADING -> buildString {
            if (totalBytes > 0L) {
                append(DownloadFormatters.formatBytes(downloadedBytes))
                append(" / ")
                append(DownloadFormatters.formatBytes(totalBytes))
                append(" (")
                append(progressPercent.coerceAtLeast(0))
                append("%)")
            } else if (downloadedBytes > 0L) {
                append(DownloadFormatters.formatBytes(downloadedBytes))
            } else {
                append("Starting…")
            }
            if (speedBytesPerSec > 0L) {
                append(" • ")
                append(DownloadFormatters.formatSpeed(speedBytesPerSec))
            }
            etaSeconds?.let { eta ->
                append(" • ")
                append(DownloadFormatters.formatEta(eta))
            }
        }

        DownloadStatus.PAUSED -> buildString {
            append("Paused")
            if (totalBytes > 0L) {
                append(" • ")
                append(DownloadFormatters.formatBytes(downloadedBytes))
                append(" / ")
                append(DownloadFormatters.formatBytes(totalBytes))
                append(" (")
                append(progressPercent.coerceAtLeast(0))
                append("%)")
            } else if (downloadedBytes > 0L) {
                append(" • ")
                append(DownloadFormatters.formatBytes(downloadedBytes))
            }
        }

        DownloadStatus.FAILED -> record.errorMessage?.takeIf { it.isNotBlank() } ?: "Download failed"

        DownloadStatus.COMPLETED -> buildString {
            val dur = DownloadFormatters.formatDuration(record.durationSec)
            if (dur.isNotEmpty()) append(dur)
            val sizeBytes = record.totalBytes.takeIf { it > 0L } ?: record.downloadedBytes
            if (sizeBytes > 0L) {
                if (isNotEmpty()) append(" • ")
                append(DownloadFormatters.formatBytes(sizeBytes))
            }
        }
    }
}

object DownloadFormatters {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 KB/s"
        val kb = 1024.0
        val mb = kb * 1024.0
        return when {
            bytesPerSec >= mb -> String.format(Locale.US, "%.2f MB/s", bytesPerSec / mb)
            bytesPerSec >= kb -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / kb)
            else -> "$bytesPerSec B/s"
        }
    }

    fun formatEta(seconds: Long?): String {
        if (seconds == null || seconds < 0L) return ""
        val clamped = seconds.coerceAtMost(99 * 3600L)
        val hrs = clamped / 3600L
        val mins = (clamped % 3600L) / 60L
        val secs = clamped % 60L
        return when {
            hrs > 0L -> String.format(Locale.US, "%dh %02dm left", hrs, mins)
            mins > 0L -> String.format(Locale.US, "%dm %02ds left", mins, secs)
            else -> String.format(Locale.US, "%ds left", secs.coerceAtLeast(1L))
        }
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return ""
        val hrs = seconds / 3600L
        val mins = (seconds % 3600L) / 60L
        val secs = seconds % 60L
        return if (hrs > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
        }
    }

    fun formatTotalDuration(totalSeconds: Long): String {
        if (totalSeconds <= 0L) return ""
        val hrs = totalSeconds / 3600L
        val mins = (totalSeconds % 3600L) / 60L
        return when {
            hrs > 0L && mins > 0L -> "$hrs hr $mins min"
            hrs > 0L -> "$hrs hr"
            mins > 0L -> "$mins min"
            else -> "<1 min"
        }
    }
}
