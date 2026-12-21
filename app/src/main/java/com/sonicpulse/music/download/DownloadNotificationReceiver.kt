package com.sonicpulse.music.download

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles Pause / Resume / Cancel action buttons tapped directly from download notifications.
 */
class DownloadNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        SongDownloadManager.init(context.applicationContext)
        when (intent?.action) {
            ACTION_PAUSE_ALL -> SongDownloadManager.pauseAll()
            ACTION_RESUME_ALL -> SongDownloadManager.resumeAll()
            ACTION_CANCEL_ALL -> SongDownloadManager.cancelAllActive()
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "com.sonicpulse.music.download.ACTION_PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.sonicpulse.music.download.ACTION_RESUME_ALL"
        const val ACTION_CANCEL_ALL = "com.sonicpulse.music.download.ACTION_CANCEL_ALL"
    }
}
