package com.sonicpulse.music.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.sonicpulse.music.R
import com.sonicpulse.music.data.LibraryDatabase
import com.sonicpulse.music.data.SongItem
import com.sonicpulse.music.player.SeekableMediaSource
import com.sonicpulse.music.ui.DownloadsActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Central download coordinator modeled after Metrolist's SongDownloadManager:
 * - Persists queue & completed metadata in LibraryDatabase (`downloads` table)
 * - Emits live StateFlow<List<DownloadTaskUi>> with downloaded bytes, total bytes,
 *   percentage, smoothed speed, and ETA
 * - Supports genuine pause/resume (keeps partial chunks), cancel, retry, and delete
 * - Drives rich foreground/paused/completed notifications with Pause/Resume/Cancel actions
 */
object SongDownloadManager {
    private const val TAG = "SongDownloadManager"

    const val CHANNEL_PROGRESS = "sonicpulse_downloads_progress"
    const val CHANNEL_COMPLETED = "sonicpulse_downloads_completed"
    const val NOTIFICATION_ID_PROGRESS = 19_999
    const val NOTIFICATION_ID_COMPLETED = 20_000
    const val NOTIFICATION_ID_PAUSED = 20_001

    private const val NOTIFICATION_THROTTLE_MS = 500L
    private const val UI_THROTTLE_MS = 250L
    private const val DB_PROGRESS_THROTTLE_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()
    private val activeControls = ConcurrentHashMap<String, DownloadTransferControl>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    private val taskMap = LinkedHashMap<String, DownloadTaskUi>()
    private val _tasks = MutableStateFlow<List<DownloadTaskUi>>(emptyList())
    val tasks: StateFlow<List<DownloadTaskUi>> = _tasks.asStateFlow()

    @Volatile
    private var lastNotificationMs = 0L

    @Volatile
    private var lastUiEmitMs = 0L

    @Volatile
    private var lastDbProgressMs = 0L

    @Volatile
    private var batchCompletedCount = 0

    @Volatile
    private var batchFailedCount = 0

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val ctx = context.applicationContext
            appContext = ctx
            createNotificationChannels(ctx)
            initialized = true
        }
        scope.launch {
            restoreFromDatabase()
        }
    }

    private suspend fun restoreFromDatabase() {
        val ctx = appContext ?: return
        val db = LibraryDatabase.get(ctx)
        val saved = runCatching { db.getAllDownloads() }.getOrDefault(emptyList())
        stateMutex.withLock {
            taskMap.clear()
            for (record in saved) {
                // Any task that was mid-download when process died becomes PAUSED so the user
                // can resume cleanly without surprise background data usage.
                val normalized = if (record.status == DownloadStatus.DOWNLOADING || record.status == DownloadStatus.TAGGING) {
                    val paused = record.copy(status = DownloadStatus.PAUSED, errorMessage = null)
                    runCatching { db.upsertDownload(paused) }
                    paused
                } else {
                    record
                }
                taskMap[normalized.videoId] = DownloadTaskUi(normalized)
            }
            emitSnapshotLocked()
        }
    }

    fun getTask(videoId: String): DownloadTaskUi? {
        val id = SongItem.extractVideoId(videoId)
        return _tasks.value.firstOrNull { it.videoId == id }
    }

    fun getCompletedRecord(videoId: String): DownloadRecord? {
        val id = SongItem.extractVideoId(videoId)
        val inMem = _tasks.value.firstOrNull { it.videoId == id && it.status == DownloadStatus.COMPLETED }?.record
        if (inMem != null) return inMem
        val ctx = appContext ?: return null
        return runCatching {
            LibraryDatabase.get(ctx).getDownload(id)?.takeIf { it.status == DownloadStatus.COMPLETED }
        }.getOrNull()
    }

    fun openDownloadedMediaSource(context: Context, videoId: String): SeekableMediaSource? {
        val record = getCompletedRecord(videoId) ?: return null
        return DeviceMusicStorage.openPlayableMediaSource(context, record)
    }

    fun hasRunnableDownloads(): Boolean =
        _tasks.value.any { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.TAGGING }

    fun hasPausedDownloads(): Boolean =
        _tasks.value.any { it.status == DownloadStatus.PAUSED }

    fun enqueue(song: SongItem) {
        val ctx = appContext ?: return
        val videoId = SongItem.extractVideoId(song.videoId.ifBlank { song.url })
        if (videoId.isBlank()) return

        scope.launch {
            val shouldStartService = stateMutex.withLock {
                val existing = taskMap[videoId]
                if (existing != null) {
                    if (existing.status == DownloadStatus.COMPLETED &&
                        DeviceMusicStorage.isStoredAudioAvailable(ctx, existing.record)
                    ) {
                        return@withLock false
                    }
                    if (existing.status == DownloadStatus.QUEUED || existing.status == DownloadStatus.DOWNLOADING || existing.status == DownloadStatus.TAGGING) {
                        return@withLock true
                    }
                    val updated = existing.record.copy(
                        title = song.title.ifBlank { existing.record.title },
                        artist = song.artist.ifBlank { existing.record.artist },
                        thumbnailUrl = song.thumbnailUrl ?: existing.record.thumbnailUrl,
                        durationSec = song.durationSec.takeIf { it > 0L } ?: existing.record.durationSec,
                        status = DownloadStatus.QUEUED,
                        errorMessage = null,
                    )
                    LibraryDatabase.get(ctx).upsertDownload(updated)
                    taskMap[videoId] = DownloadTaskUi(updated)
                    emitSnapshotLocked()
                    return@withLock true
                }

                val record = DownloadRecord(
                    videoId = videoId,
                    url = SongItem.normalizeUrl(song.url.ifBlank { videoId }),
                    title = song.title.ifBlank { "Unknown Track" },
                    artist = song.artist.ifBlank { "Unknown Artist" },
                    thumbnailUrl = song.thumbnailUrl,
                    durationSec = song.durationSec,
                    status = DownloadStatus.QUEUED,
                    createdAt = System.currentTimeMillis(),
                )
                LibraryDatabase.get(ctx).upsertDownload(record)
                taskMap[videoId] = DownloadTaskUi(record)
                emitSnapshotLocked()
                true
            }

            if (shouldStartService) {
                cancelPausedNotification(ctx)
                DownloadService.start(ctx)
            }
        }
    }

    /** Queues a whole album or playlist in its own order. Already stored songs are left alone. */
    fun enqueueAll(songs: List<SongItem>) {
        val ctx = appContext ?: return
        scope.launch {
            val start = System.currentTimeMillis()
            var queued = false
            stateMutex.withLock {
                val db = LibraryDatabase.get(ctx)
                songs.forEachIndexed { index, song ->
                    val videoId = SongItem.extractVideoId(song.videoId.ifBlank { song.url })
                    if (videoId.isBlank()) return@forEachIndexed
                    val existing = taskMap[videoId]
                    if (existing != null) {
                        if (existing.status.isActive) {
                            queued = true
                            return@forEachIndexed
                        }
                        if (existing.status == DownloadStatus.COMPLETED &&
                            DeviceMusicStorage.isStoredAudioAvailable(ctx, existing.record)
                        ) return@forEachIndexed
                    }
                    val record = existing?.record?.copy(status = DownloadStatus.QUEUED, errorMessage = null)
                        ?: DownloadRecord(
                            videoId = videoId,
                            url = SongItem.normalizeUrl(song.url.ifBlank { videoId }),
                            title = song.title.ifBlank { "Unknown Track" },
                            artist = song.artist.ifBlank { "Unknown Artist" },
                            thumbnailUrl = song.thumbnailUrl,
                            durationSec = song.durationSec,
                            status = DownloadStatus.QUEUED,
                            createdAt = start + index,
                        )
                    db.upsertDownload(record)
                    taskMap[videoId] = DownloadTaskUi(record)
                    queued = true
                }
                emitSnapshotLocked()
            }
            if (queued) {
                cancelPausedNotification(ctx)
                DownloadService.start(ctx)
            }
        }
    }

    fun pause(videoId: String) {
        val ctx = appContext ?: return
        val id = SongItem.extractVideoId(videoId)
        scope.launch {
            activeControls[id]?.requestPause()
            stateMutex.withLock {
                val existing = taskMap[id] ?: return@withLock
                if (existing.status == DownloadStatus.QUEUED || existing.status == DownloadStatus.DOWNLOADING) {
                    val paused = existing.record.copy(status = DownloadStatus.PAUSED, errorMessage = null)
                    LibraryDatabase.get(ctx).upsertDownload(paused)
                    taskMap[id] = DownloadTaskUi(paused)
                    emitSnapshotLocked()
                }
            }
            refreshNotifications(force = true)
        }
    }

    fun pauseAll() {
        val ctx = appContext ?: return
        scope.launch {
            activeControls.values.forEach { it.requestPause() }
            stateMutex.withLock {
                val db = LibraryDatabase.get(ctx)
                taskMap.keys.toList().forEach { id ->
                    val task = taskMap[id] ?: return@forEach
                    if (task.status == DownloadStatus.QUEUED || task.status == DownloadStatus.DOWNLOADING) {
                        val paused = task.record.copy(status = DownloadStatus.PAUSED, errorMessage = null)
                        db.upsertDownload(paused)
                        taskMap[id] = DownloadTaskUi(paused)
                    }
                }
                emitSnapshotLocked()
            }
            refreshNotifications(force = true)
        }
    }

    fun resume(videoId: String) {
        val ctx = appContext ?: return
        val id = SongItem.extractVideoId(videoId)
        scope.launch {
            val started = stateMutex.withLock {
                val existing = taskMap[id] ?: return@withLock false
                if (existing.status == DownloadStatus.PAUSED || existing.status == DownloadStatus.FAILED) {
                    val queued = existing.record.copy(status = DownloadStatus.QUEUED, errorMessage = null)
                    LibraryDatabase.get(ctx).upsertDownload(queued)
                    taskMap[id] = DownloadTaskUi(queued)
                    emitSnapshotLocked()
                    true
                } else {
                    false
                }
            }
            if (started) {
                cancelPausedNotification(ctx)
                DownloadService.start(ctx)
            }
        }
    }

    fun resumeAll() {
        val ctx = appContext ?: return
        scope.launch {
            var anyResumed = false
            stateMutex.withLock {
                val db = LibraryDatabase.get(ctx)
                taskMap.keys.toList().forEach { id ->
                    val task = taskMap[id] ?: return@forEach
                    if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
                        val queued = task.record.copy(status = DownloadStatus.QUEUED, errorMessage = null)
                        db.upsertDownload(queued)
                        taskMap[id] = DownloadTaskUi(queued)
                        anyResumed = true
                    }
                }
                if (anyResumed) emitSnapshotLocked()
            }
            if (anyResumed) {
                cancelPausedNotification(ctx)
                DownloadService.start(ctx)
            }
        }
    }

    fun retry(videoId: String) = resume(videoId)

    fun cancel(videoId: String) {
        val ctx = appContext ?: return
        val id = SongItem.extractVideoId(videoId)
        scope.launch {
            activeControls[id]?.requestCancel()
            val removed = stateMutex.withLock {
                val existing = taskMap.remove(id)
                LibraryDatabase.get(ctx).deleteDownload(id)
                emitSnapshotLocked()
                existing
            }
            DownloadTransferEngine.cleanupTempFiles(ctx, id)
            if (removed != null && removed.status != DownloadStatus.COMPLETED) {
                DownloadedArtworkStore.deleteArtwork(ctx, id, removed.record.artworkPath)
            }
            refreshNotifications(force = true)
        }
    }

    fun cancelAllActive() {
        val ctx = appContext ?: return
        scope.launch {
            activeControls.values.forEach { it.requestCancel() }
            val removedIds = stateMutex.withLock {
                val db = LibraryDatabase.get(ctx)
                val toRemove = taskMap.values.filter { it.status.isPending }.map { it.record }
                toRemove.forEach { rec ->
                    taskMap.remove(rec.videoId)
                    db.deleteDownload(rec.videoId)
                }
                emitSnapshotLocked()
                toRemove
            }
            removedIds.forEach { rec ->
                DownloadTransferEngine.cleanupTempFiles(ctx, rec.videoId)
                DownloadedArtworkStore.deleteArtwork(ctx, rec.videoId, rec.artworkPath)
            }
            cancelAllNotifications(ctx)
        }
    }

    fun deleteDownloaded(videoId: String) {
        val ctx = appContext ?: return
        val id = SongItem.extractVideoId(videoId)
        scope.launch {
            activeControls[id]?.requestCancel()
            val removed = stateMutex.withLock {
                val existing = taskMap.remove(id)
                LibraryDatabase.get(ctx).deleteDownload(id)
                emitSnapshotLocked()
                existing
            }
            DownloadTransferEngine.cleanupTempFiles(ctx, id)
            if (removed != null) {
                DeviceMusicStorage.deleteStoredAudio(ctx, removed.record.mediaStoreUri, removed.record.filePath)
                DownloadedArtworkStore.deleteArtwork(ctx, id, removed.record.artworkPath)
            }
        }
    }

    fun deleteAllDownloads() {
        val ctx = appContext ?: return
        scope.launch {
            val completed = stateMutex.withLock {
                val db = LibraryDatabase.get(ctx)
                val list = taskMap.values.filter { it.status == DownloadStatus.COMPLETED }.map { it.record }
                list.forEach { rec ->
                    taskMap.remove(rec.videoId)
                    db.deleteDownload(rec.videoId)
                }
                emitSnapshotLocked()
                list
            }
            completed.forEach { rec ->
                DeviceMusicStorage.deleteStoredAudio(ctx, rec.mediaStoreUri, rec.filePath)
                DownloadedArtworkStore.deleteArtwork(ctx, rec.videoId, rec.artworkPath)
            }
        }
    }

    /**
     * Called sequentially by DownloadService's worker loop.
     * Picks the oldest QUEUED item, downloads it with 4-way range / SABR engine,
     * embeds cover art & metadata tags, and publishes to phone storage (`Music/SonicPulse`).
     *
     * @return true if a task was processed, false if no QUEUED tasks remain.
     */
    internal suspend fun processNextQueuedTask(service: DownloadService): Boolean {
        val ctx = appContext ?: service.applicationContext
        val db = LibraryDatabase.get(ctx)

        val nextRecord = stateMutex.withLock {
            val candidate = taskMap.values
                .filter { it.status == DownloadStatus.QUEUED }
                .minByOrNull { it.record.createdAt }
                ?.record
                ?: return@withLock null
            val running = candidate.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null)
            db.upsertDownload(running)
            taskMap[running.videoId] = DownloadTaskUi(running)
            emitSnapshotLocked()
            running
        } ?: return false

        val videoId = nextRecord.videoId
        val control = DownloadTransferControl()
        activeControls[videoId] = control

        try {
            refreshNotifications(force = true)

            // 1. Download raw audio (with real pause/resume + live speed/ETA telemetry)
            val rawAudio = DownloadTransferEngine.downloadAudio(
                context = ctx,
                videoId = videoId,
                control = control,
                onProgress = { prog ->
                    handleTransferProgress(ctx, videoId, prog)
                }
            )

            control.checkState()

            // 2. Transition to TAGGING state (fetch artwork + embed tags + publish to phone Music)
            updateTaskRecord(ctx, videoId) { rec ->
                rec.copy(
                    status = DownloadStatus.TAGGING,
                    downloadedBytes = rawAudio.sizeBytes,
                    totalBytes = rawAudio.sizeBytes,
                )
            }
            refreshNotifications(force = true)

            val (artworkPath, exportArtwork) = DownloadedArtworkStore.fetchAndRetain(
                context = ctx,
                videoId = videoId,
                thumbnailUrl = nextRecord.thumbnailUrl,
            )

            val tagged = AudioMetadataExporter.prepareTaggedAudio(
                source = rawAudio.file,
                mimeType = rawAudio.mimeType,
                metadata = AudioExportMetadata(
                    title = nextRecord.title,
                    artist = nextRecord.artist,
                    album = nextRecord.album,
                    artwork = exportArtwork,
                ),
            )

            val published = DeviceMusicStorage.publishToDeviceStorage(
                context = ctx,
                sourceFile = tagged.file,
                title = nextRecord.title,
                artist = nextRecord.artist,
                album = nextRecord.album,
                durationSec = nextRecord.durationSec,
                mimeType = tagged.mimeType,
                extension = tagged.extension,
            )

            // Clean up temp .part & intermediate tagged file
            DownloadTransferEngine.cleanupTempFiles(ctx, videoId)

            // 3. Mark COMPLETED in DB & state
            val now = System.currentTimeMillis()
            updateTaskRecord(ctx, videoId) { rec ->
                rec.copy(
                    status = DownloadStatus.COMPLETED,
                    artworkPath = artworkPath ?: rec.artworkPath,
                    downloadedBytes = published.fileSizeBytes,
                    totalBytes = published.fileSizeBytes,
                    filePath = published.filePath,
                    mediaStoreUri = published.mediaStoreUri,
                    mimeType = tagged.mimeType,
                    displayFileName = published.displayFileName,
                    errorMessage = null,
                    completedAt = now,
                )
            }
            batchCompletedCount++
            refreshNotifications(force = true)
        } catch (_: DownloadPausedException) {
            updateTaskRecord(ctx, videoId) { rec ->
                if (rec.status == DownloadStatus.COMPLETED) rec
                else rec.copy(status = DownloadStatus.PAUSED, errorMessage = null)
            }
            refreshNotifications(force = true)
        } catch (_: DownloadCancelledException) {
            DownloadTransferEngine.cleanupTempFiles(ctx, videoId)
            refreshNotifications(force = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Download failed for $videoId", e)
            val msg = classifyErrorMessage(e)
            updateTaskRecord(ctx, videoId) { rec ->
                rec.copy(status = DownloadStatus.FAILED, errorMessage = msg)
            }
            batchFailedCount++
            refreshNotifications(force = true)
        } finally {
            activeControls.remove(videoId)
        }
        return true
    }

    internal fun onServiceDrainFinished(context: Context) {
        val currentTasks = _tasks.value
        val hasPaused = currentTasks.any { it.status == DownloadStatus.PAUSED }
        if (hasPaused) {
            showPausedNotification(context)
        } else {
            cancelPausedNotification(context)
            if (batchCompletedCount > 0 || batchFailedCount > 0) {
                showCompletionSummaryNotification(context, batchCompletedCount, batchFailedCount)
                batchCompletedCount = 0
                batchFailedCount = 0
            }
        }
    }

    internal fun onServiceUnavailable() {
        pauseAll()
    }

    private fun handleTransferProgress(context: Context, videoId: String, prog: TransferProgress) {
        val now = SystemClock.elapsedRealtime()
        val shouldEmitUi = now - lastUiEmitMs >= UI_THROTTLE_MS ||
            (prog.totalBytes > 0L && prog.downloadedBytes >= prog.totalBytes)
        val shouldPersistDb = now - lastDbProgressMs >= DB_PROGRESS_THROTTLE_MS

        scope.launch {
            stateMutex.withLock {
                val current = taskMap[videoId] ?: return@withLock
                if (current.status != DownloadStatus.DOWNLOADING) return@withLock
                val updatedRec = current.record.copy(
                    downloadedBytes = prog.downloadedBytes,
                    totalBytes = prog.totalBytes.takeIf { it > 0L } ?: current.record.totalBytes,
                )
                taskMap[videoId] = DownloadTaskUi(
                    record = updatedRec,
                    speedBytesPerSec = prog.speedBytesPerSec,
                    etaSeconds = prog.etaSeconds,
                )
                if (shouldPersistDb) {
                    lastDbProgressMs = now
                    runCatching { LibraryDatabase.get(context).upsertDownload(updatedRec) }
                }
                if (shouldEmitUi) {
                    lastUiEmitMs = now
                    emitSnapshotLocked()
                }
            }
            if (now - lastNotificationMs >= NOTIFICATION_THROTTLE_MS) {
                refreshNotifications(force = false)
            }
        }
    }

    private suspend fun updateTaskRecord(
        context: Context,
        videoId: String,
        transform: (DownloadRecord) -> DownloadRecord,
    ) {
        stateMutex.withLock {
            val current = taskMap[videoId] ?: return@withLock
            val updated = transform(current.record)
            runCatching { LibraryDatabase.get(context).upsertDownload(updated) }
            taskMap[videoId] = DownloadTaskUi(updated)
            emitSnapshotLocked()
        }
    }

    private fun emitSnapshotLocked() {
        _tasks.value = taskMap.values.sortedWith(
            compareBy<DownloadTaskUi>(
                {
                    when (it.status) {
                        DownloadStatus.DOWNLOADING -> 0
                        DownloadStatus.TAGGING -> 1
                        DownloadStatus.QUEUED -> 2
                        DownloadStatus.PAUSED -> 3
                        DownloadStatus.FAILED -> 4
                        DownloadStatus.COMPLETED -> 5
                    }
                },
                { if (it.status == DownloadStatus.COMPLETED) -it.record.completedAt else it.record.createdAt }
            )
        )
    }

    private fun classifyErrorMessage(e: Throwable): String = when {
        e is InsufficientStorageException || e.message?.contains("ENOSPC", ignoreCase = true) == true ->
            "Storage full — free up space and retry"
        e is SecurityException ->
            "Storage permission denied"
        e is IOException && e.message?.contains("Unable to resolve host", ignoreCase = true) == true ->
            "No internet connection"
        else -> e.message?.takeIf { it.isNotBlank() }?.take(80) ?: "Download failed"
    }

    // ---- Notifications ----

    fun buildForegroundNotification(context: Context): Notification {
        val current = _tasks.value
        val active = current.firstOrNull { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.TAGGING }
            ?: current.firstOrNull { it.status == DownloadStatus.QUEUED }
        val pendingCount = current.count { it.status.isActive }

        val title = when {
            active == null -> "Preparing downloads…"
            pendingCount > 1 -> "${active.record.title} (+${pendingCount - 1} more)"
            else -> active.record.title
        }

        val contentText = active?.formatTelemetryLine() ?: "Starting download…"
        val percent = active?.progressPercent ?: -1
        val indeterminate = active == null || active.status == DownloadStatus.QUEUED || active.status == DownloadStatus.TAGGING || percent < 0

        val openIntent = PendingIntent.getActivity(
            context,
            1001,
            Intent(context, DownloadsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val pauseIntent = PendingIntent.getBroadcast(
            context,
            1002,
            Intent(context, DownloadNotificationReceiver::class.java).apply {
                action = DownloadNotificationReceiver.ACTION_PAUSE_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val cancelIntent = PendingIntent.getBroadcast(
            context,
            1003,
            Intent(context, DownloadNotificationReceiver::class.java).apply {
                action = DownloadNotificationReceiver.ACTION_CANCEL_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val subText = if (percent >= 0 && !indeterminate) "$percent%" else null

        return NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSubText(subText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                if (active != null && active.record.artist.isNotBlank()) {
                    "${active.record.artist}\n$contentText"
                } else {
                    contentText
                }
            ))
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_pause, "Pause", pauseIntent)
            .addAction(R.drawable.ic_close, "Cancel", cancelIntent)
            .build()
    }

    private fun refreshNotifications(force: Boolean) {
        val ctx = appContext ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationMs < NOTIFICATION_THROTTLE_MS) return
        lastNotificationMs = now

        if (!canPostNotifications(ctx)) return
        val nm = NotificationManagerCompat.from(ctx)
        if (hasRunnableDownloads()) {
            nm.cancel(NOTIFICATION_ID_PAUSED)
            nm.notify(NOTIFICATION_ID_PROGRESS, buildForegroundNotification(ctx))
        } else if (hasPausedDownloads()) {
            showPausedNotification(ctx)
        }
    }

    private fun showPausedNotification(context: Context) {
        if (!canPostNotifications(context)) return
        val paused = _tasks.value.filter { it.status == DownloadStatus.PAUSED }
        if (paused.isEmpty()) return

        val first = paused.first()
        val title = if (paused.size == 1) {
            "Paused: ${first.record.title}"
        } else {
            "Downloads paused (${paused.size} songs)"
        }
        val text = first.formatTelemetryLine()

        val openIntent = PendingIntent.getActivity(
            context,
            1011,
            Intent(context, DownloadsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val resumeIntent = PendingIntent.getBroadcast(
            context,
            1012,
            Intent(context, DownloadNotificationReceiver::class.java).apply {
                action = DownloadNotificationReceiver.ACTION_RESUME_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getBroadcast(
            context,
            1013,
            Intent(context, DownloadNotificationReceiver::class.java).apply {
                action = DownloadNotificationReceiver.ACTION_CANCEL_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_play, "Resume", resumeIntent)
            .addAction(R.drawable.ic_close, "Cancel", cancelIntent)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_PAUSED, notification)
    }

    private fun showCompletionSummaryNotification(context: Context, completed: Int, failed: Int) {
        if (!canPostNotifications(context)) return
        val title = when {
            completed > 0 && failed == 0 ->
                if (completed == 1) "Download complete" else "$completed songs downloaded"
            completed > 0 && failed > 0 ->
                "$completed downloaded, $failed failed"
            else ->
                if (failed == 1) "Download failed" else "$failed downloads failed"
        }
        val latest = _tasks.value.firstOrNull { it.status == DownloadStatus.COMPLETED }
        val text = when {
            completed == 1 && failed == 0 && latest != null ->
                "${latest.record.title} — ${latest.record.artist} • Saved to Music/SonicPulse"
            completed > 0 -> "Saved to Music/SonicPulse with cover art"
            else -> "Tap to view downloads and retry"
        }

        val openIntent = PendingIntent.getActivity(
            context,
            1021,
            Intent(context, DownloadsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_COMPLETED)
            .setSmallIcon(if (failed == 0) R.drawable.ic_download_done else R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openIntent)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_COMPLETED, notification)
    }

    private fun cancelPausedNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_PAUSED) }
    }

    private fun cancelAllNotifications(context: Context) {
        runCatching {
            val nm = NotificationManagerCompat.from(context)
            nm.cancel(NOTIFICATION_ID_PROGRESS)
            nm.cancel(NOTIFICATION_ID_PAUSED)
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROGRESS,
                "Active Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows live download progress, speed, and time remaining"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_COMPLETED,
                "Completed Downloads",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Notifies when song downloads finish"
            }
        )
    }
}
