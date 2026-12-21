package com.sonicpulse.music.download

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that drains SongDownloadManager's download queue sequentially,
 * keeping downloads alive in the background with live notification progress, speed, and ETA.
 */
class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainLock = Any()
    private var draining = false
    private var drainRequested = false
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        SongDownloadManager.init(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!enterForeground()) {
            SongDownloadManager.onServiceUnavailable()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val shouldLaunch = synchronized(drainLock) {
            latestStartId = startId
            drainRequested = true
            if (draining) {
                false
            } else {
                draining = true
                true
            }
        }
        if (shouldLaunch) {
            serviceScope.launch { drainQueue() }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached; pausing remaining downloads")
        SongDownloadManager.onServiceUnavailable()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun enterForeground(): Boolean = try {
        val notification = SongDownloadManager.buildForegroundNotification(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            SongDownloadManager.NOTIFICATION_ID_PROGRESS,
            notification,
            type,
        )
        true
    } catch (e: RuntimeException) {
        Log.e(TAG, "Failed to enter foreground for DownloadService", e)
        false
    }

    private suspend fun drainQueue() {
        while (true) {
            synchronized(drainLock) { drainRequested = false }
            while (SongDownloadManager.processNextQueuedTask(this)) {
                // Keep draining until no QUEUED tasks remain
            }
            val finishedStartId = synchronized(drainLock) {
                if (drainRequested || SongDownloadManager.hasRunnableDownloads()) {
                    null
                } else {
                    draining = false
                    latestStartId
                }
            }
            if (finishedStartId != null) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                SongDownloadManager.onServiceDrainFinished(applicationContext)
                stopSelfResult(finishedStartId)
                return
            }
        }
    }

    companion object {
        private const val TAG = "DownloadService"

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, DownloadService::class.java)
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Could not start DownloadService", e)
                SongDownloadManager.onServiceUnavailable()
            }
        }
    }
}
