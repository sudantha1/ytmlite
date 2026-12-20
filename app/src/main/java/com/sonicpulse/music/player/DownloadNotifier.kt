package com.sonicpulse.music.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.sonicpulse.music.R
import com.sonicpulse.music.ui.DownloadsActivity
import com.sonicpulse.music.data.DownloadFormat
import com.sonicpulse.music.data.DownloadState
import com.sonicpulse.music.data.DownloadStore
import com.sonicpulse.music.data.DownloadTask

/**
 * Download progress as notifications.
 *
 * Everything is one group rather than one notification per song: two songs are two children under a single
 * summary, and ten songs must not be ten banners. That summary is what the foreground service runs on, so
 * there is exactly one ongoing notification while transfers are in flight.
 *
 * Each line carries the four numbers the user asked for — bytes down, total size, speed, time left — plus
 * the percentage, because a bar and a number are the only parts of a progress report a glance can read.
 * When the total is an estimate the "~" follows it into the notification too; a lock screen must not look
 * more precise than the app does.
 *
 * A download notification is silent and alert-once. Progress updates arrive a few times a second, and a
 * channel that buzzed with them would be unusable.
 */
object DownloadNotifier {

    private const val CHANNEL_PROGRESS = "downloads_progress"
    private const val CHANNEL_DONE = "downloads_complete"
    private const val GROUP_KEY = "com.sonicpulse.music.DOWNLOADS"
    private const val SUMMARY_ID = 4299
    private const val DONE_ID = 4400
    private const val CHILD_ID_BASE = 4300
    private const val ACTION_PAUSE = "com.sonicpulse.music.DOWNLOAD_PAUSE"
    private const val ACTION_RESUME = "com.sonicpulse.music.DOWNLOAD_RESUME"
    private const val ACTION_CANCEL = "com.sonicpulse.music.DOWNLOAD_CANCEL"
    private const val EXTRA_VIDEO_ID = "video_id"
    const val DEEP_LINK_DOWNLOADS = "sonicpulse://downloads"

    private val childIds = HashMap<String, Int>()
    private var nextChildId = CHILD_ID_BASE

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_PROGRESS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_PROGRESS,
                    "Downloads",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Size, speed, percentage and time remaining for each download"
                    setShowBadge(false)
                }
            )
        }
        if (manager.getNotificationChannel(CHANNEL_DONE) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DONE,
                    "Download finished",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "One alert when a song reaches your Music folder" }
            )
        }
    }

    // ---------------------------------------------------------------- plumbing

    private fun notify(context: Context, id: Int, notification: Notification) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(id, notification) }
    }

    private fun cancelNotification(context: Context, id: Int) {
        runCatching { NotificationManagerCompat.from(context).cancel(id) }
    }

    private fun flags(): Int =
        if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    private fun commandIntent(context: Context, action: String, videoId: String, requestId: Int): PendingIntent {
        val intent = Intent(context, DownloadService::class.java).apply {
            this.action = action
            putExtra(EXTRA_VIDEO_ID, videoId)
        }
        return PendingIntent.getService(context, requestId, intent, flags())
    }

    /**
     * Every notification opens the Downloads page itself.
     *
     * Routing through MainActivity and asking it to notice a magic uri meant two files had to agree on one
     * string, and a tap that landed on the home tab read as a broken notification.
     */
    private fun openDownloadsIntent(context: Context, requestId: Int): PendingIntent {
        val intent = Intent(context, DownloadsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            data = Uri.parse(DEEP_LINK_DOWNLOADS)
        }
        return PendingIntent.getActivity(context, requestId, intent, flags())
    }

    private fun childIdFor(videoId: String): Int = childIds.getOrPut(videoId) { nextChildId++ }

    private fun savedFolder() = "Music/${DownloadStore.PUBLISHED_FOLDER}"

    // ---------------------------------------------------------------- content

    private class Summary(val headline: String, val body: String, val percent: Int)

    private fun summarize(tasks: List<DownloadTask>): Summary {
        val down = tasks.sumOf { it.doneBytes.coerceAtLeast(0L) }
        val total = tasks.sumOf { if (it.totalBytes > 0L) it.totalBytes else 0L }
        val speed = tasks.filter { it.state == DownloadState.RUNNING }.sumOf { it.speedBps }
        val eta = tasks.map { it.etaSec }.filter { it >= 0L }.maxOrNull() ?: -1L
        val percent = if (tasks.isEmpty()) 0 else
            (tasks.sumOf { (it.fraction * 100f).toInt() } / tasks.size).coerceIn(0, 100)
        val headline = when {
            tasks.isEmpty() -> "Downloads"
            tasks.size == 1 -> "Downloading ${tasks.first().title}"
            else -> "Downloading ${tasks.size} songs"
        }
        val body = buildString {
            if (total > 0L) {
                append(DownloadFormat.bytes(down)).append(" of ")
                if (tasks.any { it.sizeIsEstimated }) append('~')
                append(DownloadFormat.bytes(total)).append("  · ")
            } else {
                append(DownloadFormat.bytes(down)).append(" saved  · ")
            }
            append(DownloadFormat.speed(speed)).append("  · ")
            append(DownloadFormat.eta(eta)).append(" left")
        }
        return Summary(headline, body, percent)
    }

    private fun buildSummary(context: Context, tasks: List<DownloadTask>): Notification {
        val info = summarize(tasks)
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(info.headline)
            .setContentText(info.body)
            .setSubText("${info.percent}%")
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openDownloadsIntent(context, SUMMARY_ID))
        if (totalOf(tasks) > 0L) builder.setProgress(100, info.percent, false)
        else builder.setProgress(0, 0, true)
        val style = NotificationCompat.InboxStyle()
        tasks.take(4).forEach { style.addLine("${it.percent}%  ${it.title} — ${DownloadFormat.detailLine(it)}") }
        if (tasks.size > 1) builder.setStyle(style) else builder.setStyle(
            NotificationCompat.BigTextStyle().bigText(info.body)
        )
        return builder.build()
    }

    private fun totalOf(tasks: List<DownloadTask>): Long = tasks.sumOf { if (it.totalBytes > 0L) it.totalBytes else 0L }

    private fun buildChild(context: Context, task: DownloadTask, allowActions: Boolean): Notification {
        val id = childIdFor(task.videoId)
        val line1 = DownloadFormat.progressLine(task)
        val line2 = when (task.state) {
            DownloadState.RUNNING -> "${DownloadFormat.speed(task.speedBps)}  ·  " +
                if (task.etaSec >= 0L) "${DownloadFormat.eta(task.etaSec)} left" else "working out time left"
            DownloadState.QUEUED -> "Waiting for a free slot"
            DownloadState.PAUSED -> "Paused — resume picks up where it stopped"
            DownloadState.FAILED -> task.error?.takeIf { it.isNotBlank() } ?: "Failed — tap retry"
            DownloadState.DONE -> "Saved to ${savedFolder()}"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(if (task.artist.isNotBlank()) "${task.title} — ${task.artist}" else task.title)
            .setContentText(line1)
            .setSubText("${task.percent}%")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText("${task.title}\n$line1\n$line2")
            )
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOngoing(task.isInFlight)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setGroup(GROUP_KEY)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openDownloadsIntent(context, id))
            .setDeleteIntent(commandIntent(context, ACTION_CANCEL, task.videoId, id + 1000))
        if (task.totalBytes > 0L) builder.setProgress(100, task.percent, false)
        else if (task.state == DownloadState.RUNNING) builder.setProgress(0, 0, true)
        if (allowActions) {
            if (task.state == DownloadState.RUNNING || task.state == DownloadState.QUEUED) {
                builder.addAction(0, "Pause", commandIntent(context, ACTION_PAUSE, task.videoId, id))
            } else if (task.state != DownloadState.DONE) {
                builder.addAction(
                    0,
                    if (task.state == DownloadState.FAILED) "Retry" else "Resume",
                    commandIntent(context, ACTION_RESUME, task.videoId, id)
                )
            }
            builder.addAction(0, "Remove", commandIntent(context, ACTION_CANCEL, task.videoId, id + 500))
        }
        return builder.build()
    }

    // ---------------------------------------------------------------- public

    /** What the foreground service posts as its ongoing notification. */
    fun buildServiceNotification(context: Context): Notification {
        ensureChannel(context)
        return buildSummary(context, DownloadEngine.tasks.value.filter { it.isInFlight })
    }

    /**
     * Refreshes the whole group. Children are updated in place and stale ones cancelled, so a finished or
     * removed song never leaves a frozen percentage on the shade.
     */
    fun update(context: Context, tasks: List<DownloadTask>) {
        ensureChannel(context)
        val inFlight = tasks.filter { it.isInFlight || it.state == DownloadState.FAILED }
        if (inFlight.isEmpty()) {
            dismissProgress(context)
            return
        }
        val shown = inFlight.take(4)
        val shownIds = HashSet<Int>()
        shown.forEachIndexed { index, task ->
            val id = childIdFor(task.videoId)
            shownIds.add(id)
            notify(context, id, buildChild(context, task, index < 2))
        }
        childIds.filterValues { it !in shownIds }.keys.toList().forEach { stale ->
            cancelNotification(context, childIds[stale] ?: return@forEach)
            childIds.remove(stale)
        }
        notify(context, SUMMARY_ID, buildSummary(context, shown))
    }

    fun completed(context: Context, title: String, artist: String) {
        ensureChannel(context)
        val label = if (artist.isBlank()) title else "$title — $artist"
        val notification = NotificationCompat.Builder(context, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_download_done)
            .setContentTitle("Download finished")
            .setContentText(label)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$label is saved to ${savedFolder()} and plays offline.")
            )
            .setAutoCancel(true)
            .setContentIntent(openDownloadsIntent(context, DONE_ID))
            .build()
        notify(context, DONE_ID, notification)
    }

    fun handleCommand(context: Context, intent: Intent?) {
        val videoId = intent?.getStringExtra(EXTRA_VIDEO_ID) ?: return
        when (intent.action) {
            ACTION_PAUSE -> DownloadEngine.pause(videoId)
            ACTION_RESUME -> DownloadEngine.resume(videoId)
            ACTION_CANCEL -> DownloadEngine.cancel(videoId)
        }
    }

    /** Hands a finished file to whatever other player the user prefers. */
    fun openExternally(context: Context, uri: String?) {
        val parsed = uri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(parsed, "audio/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(intent) }
    }

    fun dismissProgress(context: Context) {
        childIds.values.toList().forEach { cancelNotification(context, it) }
        childIds.clear()
        cancelNotification(context, SUMMARY_ID)
    }

    fun dismissIfIdle(context: Context) {
        if (DownloadEngine.tasks.value.none { it.isInFlight || it.state == DownloadState.FAILED }) {
            dismissProgress(context)
        }
    }
}
