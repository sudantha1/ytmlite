package com.sonicpulse.music

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.webkit.WebView
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.DirectAudioCache
import com.sonicpulse.music.player.DownloadEngine
import com.sonicpulse.music.player.DownloadNotifier
import com.sonicpulse.music.player.PlaybackStateStore
import okhttp3.OkHttp
import java.io.File

class SonicPulseApp : Application(), ImageLoaderFactory {

    override fun attachBaseContext(base: Context) {
        val process = currentProcessName()
        super.attachBaseContext(base)
        if (process == "${base.packageName}:potoken" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WebView.setDataDirectorySuffix("potoken")
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectNetwork()
                    .detectCustomSlowCalls()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build()
            )
        }

        OkHttp.initialize(this)
        NetworkClient.init(applicationContext)
        val process = currentProcessName()
        if (process == "$packageName:potoken") {
            return
        }
        AccountPrefs.init(applicationContext)
        DirectAudioCache.init(applicationContext)
        // Downloads resume across reboots, so the queue is loaded before the UI can ask for it. The
        // channel is created here rather than at first download so a stalled task from a previous session
        // can post its "paused" notification without the service being started first.
        DownloadEngine.init(applicationContext)
        DownloadNotifier.ensureChannel(applicationContext)
        SonicPulseEngine.init(applicationContext)

        // Warm the resume snapshot (so the mini-player can show the exact stop position the
        // moment the UI binds) and re-apply the cache budget if it changed while the process was
        // dead. Both are disk work, so keep them off the main thread.
        Thread {
            runCatching { PlaybackStateStore.load(applicationContext) }
            runCatching { DirectAudioCache.applyMaxSize() }
        }.apply {
            isDaemon = true
            name = "sonicpulse-restore"
        }.start()
    }

    /**
     * Global Coil ImageLoader backed by NetworkClient.sharedOkHttpClient (Smart DoH DNS fallback)
     * so album & song cover art on lh3.googleusercontent.com / i.ytimg.com always loads reliably.
     */
    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { NetworkClient.sharedOkHttpClient }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "image_cache"))
                    .maxSizeBytes(32L * 1024L * 1024L)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
    }

    private fun currentProcessName(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrDefault("")
        }
}
