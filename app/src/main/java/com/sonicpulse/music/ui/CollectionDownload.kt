package com.sonicpulse.music.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.sonicpulse.music.R
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.download.DownloadStatus
import com.sonicpulse.music.download.SongDownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** "Download the whole album / playlist": queues every track and keeps the button's label current. */
object CollectionDownload {

    fun requestPermissions(activity: Activity) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }.filter { ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(activity, needed.toTypedArray(), 9022)
    }

    /** Queues all tracks without any button of its own (row menus). */
    fun start(activity: Activity, scope: CoroutineScope, loadAll: suspend () -> List<SongItem>) {
        SongDownloadManager.init(activity.applicationContext)
        requestPermissions(activity)
        toast(activity, "Preparing download…")
        scope.launch {
            val songs = runCatching { loadAll() }.getOrDefault(emptyList())
            if (songs.isEmpty()) return@launch toast(activity, "Nothing to download")
            SongDownloadManager.enqueueAll(songs)
            toast(activity, "Downloading ${songs.size} songs")
        }
    }

    /** Wires [button] for one collection. Cancel the returned job when the button goes away. */
    fun attach(
        activity: Activity,
        scope: CoroutineScope,
        button: TextView,
        initial: List<SongItem>,
        loadAll: suspend () -> List<SongItem>
    ): Job {
        SongDownloadManager.init(activity.applicationContext)
        var songs = initial
        var done = 0
        var active = 0

        fun render() {
            val byId = SongDownloadManager.tasks.value.associateBy { it.videoId }
            val statuses = songs.map { byId[SongItem.extractVideoId(it.videoId)]?.status }
            done = statuses.count { it == DownloadStatus.COMPLETED }
            active = statuses.count { it?.isActive == true }
            val complete = songs.isNotEmpty() && done == songs.size
            button.text = when {
                complete -> "Downloaded"
                active > 0 -> "Downloading $done/${songs.size}"
                else -> "Download"
            }
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (complete) R.drawable.ic_download_done else R.drawable.ic_download, 0, 0, 0
            )
        }

        button.setOnClickListener {
            when {
                songs.isNotEmpty() && done == songs.size -> AlertDialog.Builder(activity)
                    .setTitle("Remove download?")
                    .setMessage("${songs.size} songs will be deleted from this phone.")
                    .setPositiveButton("Remove") { _, _ ->
                        songs.forEach { SongDownloadManager.deleteDownloaded(it.videoId) }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                active > 0 -> toast(activity, "Already downloading. Pause or cancel from Downloads.")
                else -> {
                    requestPermissions(activity)
                    button.isEnabled = false
                    button.text = "Preparing…"
                    scope.launch {
                        // The first page is all the screen holds; long playlists continue past it.
                        songs = runCatching { loadAll() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: songs
                        SongDownloadManager.enqueueAll(songs)
                        button.isEnabled = true
                        render()
                        toast(activity, "Downloading ${songs.size} songs")
                    }
                }
            }
        }
        render()
        return scope.launch { SongDownloadManager.tasks.collect { if (button.isEnabled) render() } }
    }

    private fun toast(activity: Activity, message: String) =
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
