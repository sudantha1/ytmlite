package com.sonicpulse.music

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.webkit.WebView
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.NetworkClient
import com.sonicpulse.music.data.SonicPulseEngine
import com.sonicpulse.music.player.DirectAudioCache
import okhttp3.OkHttp
import java.io.File

class SonicPulseApp : Application() {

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
        SonicPulseEngine.init(applicationContext)
    }

    private fun currentProcessName(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrDefault("")
        }
}
