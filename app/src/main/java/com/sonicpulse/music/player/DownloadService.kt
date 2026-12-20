package com.sonicpulse.music.player

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps downloads alive while the app is in the background or the screen is off.
 *
 * It exists for one reason: a transfer that dies the moment the activity stops is not a download. The
 * service type is `dataSync`, and it posts [DownloadNotifier]'s group summary as its ongoing notification,
 * so the same numbers the user sees in the app are the ones in the shade.
 *
 * It stops itself a few seconds after the queue drains — the grace period is there so pausing one song and
 * immediately resuming another does not tear the service down and back up.
 */
class DownloadService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var foregrounded = false

    private val idleCheck = object : Runnable {
        override fun run() {
            if (DownloadEngine.tasks.value.none { it.isInFlight }) {
                stopEverything()
            } else {
                handler.postDelayed(this, CHECK_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DownloadNotifier.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The notification's Pause / Resume / Remove buttons come back through here.
        DownloadNotifier.handleCommand(this, intent)
        goForeground()
        handler.removeCallbacks(idleCheck)
        handler.postDelayed(idleCheck, IDLE_GRACE_MS)
        return START_NOT_STICKY
    }

    private fun goForeground() {
        if (foregrounded) return
        val notification = runCatching { DownloadNotifier.buildServiceNotification(this) }.getOrNull() ?: return
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
        // On Android 12+ a background start can be refused outright; the transfer still runs in the
        // process, and the plain notifications still update, so a refusal is not a failed download.
        if (started) foregrounded = true
    }

    private fun stopEverything() {
        handler.removeCallbacks(idleCheck)
        DownloadNotifier.dismissProgress(this)
        if (foregrounded) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            foregrounded = false
        }
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleCheck)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 4299
        private const val IDLE_GRACE_MS = 10_000L
        private const val CHECK_MS = 3_000L

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(context, intent)
                else context.startService(intent)
            }
        }
    }
}
