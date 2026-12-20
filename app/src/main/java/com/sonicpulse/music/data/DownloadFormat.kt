package com.sonicpulse.music.data

import java.util.Locale

/**
 * One place to turn download numbers into text.
 *
 * The Downloads list and the notification have to agree — a row that says 4.2 MB/s next to a notification
 * saying 4.4 MB/s looks like one of them is lying — so both call these functions instead of formatting
 * locally.
 */
object DownloadFormat {

    fun bytes(value: Long): String {
        if (value <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        val v = value.toDouble()
        return when {
            v >= gb -> String.format(Locale.US, "%.2f GB", v / gb)
            v >= mb -> if (v / mb >= 100.0) String.format(Locale.US, "%.0f MB", v / mb)
            else String.format(Locale.US, "%.1f MB", v / mb)
            v >= kb -> String.format(Locale.US, "%.0f KB", v / kb)
            else -> "$value B"
        }
    }

    fun speed(bytesPerSecond: Long): String =
        if (bytesPerSecond <= 0L) "—" else "${bytes(bytesPerSecond)}/s"

    /** Remaining time, rounded the way a person reads it rather than to the second. */
    fun eta(seconds: Long): String {
        if (seconds < 0L) return "calculating…"
        if (seconds < 5L) return "moments"
        val h = seconds / 3600L
        val m = (seconds % 3600L) / 60L
        val s = seconds % 60L
        return when {
            h > 0L -> String.format(Locale.US, "%dh %02dm", h, m)
            m >= 10L -> "${m}m"
            m > 0L -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }

    /** "12.4 MB of 48.1 MB" — or the honest version when the total is an estimate. */
    fun progressLine(task: DownloadTask): String {
        val done = bytes(task.doneBytes)
        if (task.totalBytes <= 0L) return "$done downloaded"
        val total = if (task.sizeIsEstimated) "~${bytes(task.totalBytes)}" else bytes(task.totalBytes)
        return "$done of $total"
    }

    /** Compact subtitle for a row: size, and speed/ETA only while it is actually moving. */
    fun detailLine(task: DownloadTask): String = when (task.state) {
        DownloadState.RUNNING -> buildString {
            append(progressLine(task))
            if (task.speedBps > 0L) append("  ·  ").append(speed(task.speedBps))
            if (task.etaSec >= 0L) append("  ·  ").append(eta(task.etaSec)).append(" left")
        }
        DownloadState.QUEUED -> if (task.totalBytes > 0L) {
            "${bytes(task.totalBytes)}  ·  waiting for a slot"
        } else "waiting for a slot"
        DownloadState.PAUSED -> buildString {
            append(if (task.totalBytes > 0L) progressLine(task) else bytes(task.doneBytes) + " saved so far")
            append("  ·  paused")
        }
        DownloadState.DONE -> buildString {
            append(bytes(if (task.totalBytes > 0L) task.totalBytes else task.doneBytes))
            task.error?.takeIf { it.isNotBlank() }?.let { append("  ·  ").append(it) }
        }
        DownloadState.FAILED -> task.error?.takeIf { it.isNotBlank() } ?: "download failed"
    }

    /** h:mm:ss clock for a finished track. */
    fun clock(seconds: Long): String {
        if (seconds <= 0L) return "0:00"
        val h = seconds / 3600L
        val m = (seconds % 3600L) / 60L
        val s = seconds % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }
}
