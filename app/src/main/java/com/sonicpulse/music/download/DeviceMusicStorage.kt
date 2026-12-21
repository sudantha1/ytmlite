package com.sonicpulse.music.download

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.sonicpulse.music.player.FileSeekableMediaSource
import com.sonicpulse.music.player.SeekableMediaSource
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

data class PublishedAudioLocation(
    val filePath: String?,
    val mediaStoreUri: String?,
    val displayFileName: String,
    val fileSizeBytes: Long,
)

/**
 * Publishes tagged audio files to phone storage (`Music/SonicPulse`) via MediaStore (API 29+)
 * or external Music directory + MediaScanner (API 26-28), with a guaranteed app-external fallback,
 * and opens downloaded files as SeekableMediaSource for instant zero-network offline playback.
 */
object DeviceMusicStorage {
    private const val TAG = "DeviceMusicStorage"
    private const val SUBFOLDER = "SonicPulse"

    fun publishToDeviceStorage(
        context: Context,
        sourceFile: File,
        title: String,
        artist: String,
        album: String?,
        durationSec: Long,
        mimeType: String,
        extension: String,
    ): PublishedAudioLocation {
        val displayName = buildSafeFileName(artist, title, extension)
        val fileSize = sourceFile.length()

        // Android 10+ (API 29+): MediaStore.Audio.Media -> Music/SonicPulse (no storage permission needed)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val published = runCatching {
                publishViaMediaStore(
                    context = context,
                    sourceFile = sourceFile,
                    displayName = displayName,
                    title = title,
                    artist = artist,
                    album = album,
                    durationSec = durationSec,
                    mimeType = mimeType,
                )
            }.onFailure {
                Log.w(TAG, "MediaStore publish failed, falling back to app music dir: ${it.message}")
            }.getOrNull()
            if (published != null) return published
        } else {
            // Android 8-9: write to public Music/SonicPulse if WRITE_EXTERNAL_STORAGE is granted
            val hasLegacyWrite = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (hasLegacyWrite) {
                val published = runCatching {
                    publishToLegacyPublicMusic(
                        context = context,
                        sourceFile = sourceFile,
                        displayName = displayName,
                        mimeType = mimeType,
                    )
                }.onFailure {
                    Log.w(TAG, "Legacy public Music publish failed: ${it.message}")
                }.getOrNull()
                if (published != null) return published
            }
        }

        // Guaranteed fallback: app external Music directory (still visible in Android/data/.../Music)
        val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            ?: File(context.filesDir, "downloads")
        fallbackDir.mkdirs()
        val destFile = uniqueFile(fallbackDir, displayName)
        sourceFile.inputStream().buffered().use { input ->
            destFile.outputStream().buffered().use { output ->
                input.copyTo(output, 64 * 1024)
            }
        }
        return PublishedAudioLocation(
            filePath = destFile.absolutePath,
            mediaStoreUri = null,
            displayFileName = destFile.name,
            fileSizeBytes = destFile.length().takeIf { it > 0L } ?: fileSize,
        )
    }

    private fun publishViaMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        title: String,
        artist: String,
        album: String?,
        durationSec: Long,
        mimeType: String,
    ): PublishedAudioLocation {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_MUSIC}/$SUBFOLDER"
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Audio.Media.TITLE, title)
            put(MediaStore.Audio.Media.ARTIST, artist)
            put(MediaStore.Audio.Media.ALBUM, album?.takeIf { it.isNotBlank() } ?: "SonicPulse Downloads")
            if (durationSec > 0L) {
                put(MediaStore.Audio.Media.DURATION, durationSec * 1000L)
            }
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore insert returned null")

        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("Could not open MediaStore output stream")
            out.buffered().use { output ->
                sourceFile.inputStream().buffered().use { input ->
                    input.copyTo(output, 64 * 1024)
                }
            }
            val finalizeValues = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(uri, finalizeValues, null, null)
            return PublishedAudioLocation(
                filePath = null,
                mediaStoreUri = uri.toString(),
                displayFileName = displayName,
                fileSizeBytes = sourceFile.length(),
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun publishToLegacyPublicMusic(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
    ): PublishedAudioLocation {
        val musicRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val dir = File(musicRoot, SUBFOLDER).apply { mkdirs() }
        val dest = uniqueFile(dir, displayName)
        sourceFile.inputStream().buffered().use { input ->
            dest.outputStream().buffered().use { output ->
                input.copyTo(output, 64 * 1024)
            }
        }
        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(dest.absolutePath),
            arrayOf(mimeType),
            null
        )
        return PublishedAudioLocation(
            filePath = dest.absolutePath,
            mediaStoreUri = null,
            displayFileName = dest.name,
            fileSizeBytes = dest.length(),
        )
    }

    fun isStoredAudioAvailable(context: Context, record: DownloadRecord): Boolean {
        if (record.status != DownloadStatus.COMPLETED) return false
        val path = record.filePath
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.isFile && file.length() > 0L) return true
        }
        val uriStr = record.mediaStoreUri
        if (!uriStr.isNullOrBlank()) {
            return runCatching {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(uriStr), "r")?.use { afd ->
                    afd.length != 0L
                } ?: false
            }.getOrDefault(false)
        }
        return false
    }

    fun openPlayableMediaSource(context: Context, record: DownloadRecord): SeekableMediaSource? {
        if (record.status != DownloadStatus.COMPLETED) return null
        val path = record.filePath
        if (!path.isNullOrBlank()) {
            val file = File(path)
            if (file.isFile && file.length() > 0L) {
                return runCatching { FileSeekableMediaSource(file) }.getOrNull()
            }
        }
        val uriStr = record.mediaStoreUri
        if (!uriStr.isNullOrBlank()) {
            return runCatching {
                ContentUriSeekableMediaSource(context.applicationContext, Uri.parse(uriStr))
            }.getOrNull()
        }
        return null
    }

    fun deleteStoredAudio(context: Context, mediaStoreUri: String?, filePath: String?) {
        if (!mediaStoreUri.isNullOrBlank()) {
            runCatching {
                context.contentResolver.delete(Uri.parse(mediaStoreUri), null, null)
            }
        }
        if (!filePath.isNullOrBlank()) {
            runCatching {
                File(filePath).delete()
            }
        }
    }

    private fun buildSafeFileName(artist: String, title: String, extension: String): String {
        val raw = if (artist.isNotBlank() && !title.contains(artist, ignoreCase = true)) {
            "$artist - $title"
        } else {
            title.ifBlank { "SonicPulse Track" }
        }
        val sanitized = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(100)
            .trimEnd('.', ' ')
            .ifBlank { "SonicPulse_Track" }
        val cleanExt = extension.trimStart('.').ifBlank { "m4a" }
        return "$sanitized.$cleanExt"
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        val candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        for (i in 1..999) {
            val numbered = File(dir, "$base ($i)$ext")
            if (!numbered.exists()) return numbered
        }
        return File(dir, "${base}_${System.currentTimeMillis()}$ext")
    }
}

/**
 * SeekableMediaSource backed by a MediaStore content:// URI using FileChannel positional reads,
 * allowing ExoPlayer to play & seek downloaded songs from public device storage with zero network.
 */
class ContentUriSeekableMediaSource(
    context: Context,
    uri: Uri,
) : SeekableMediaSource {
    private val lock = Any()
    private val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IOException("Cannot open downloaded audio URI: $uri")
    private val fis = FileInputStream(pfd.fileDescriptor)
    private val channel = fis.channel

    @Volatile
    private var closed = false

    override val mediaSize: Long = pfd.statSize.takeIf { it > 0L } ?: runCatching { channel.size() }.getOrDefault(0L)
    override val streamFailure: Throwable? = null

    override fun readAtMediaPosition(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed || position >= mediaSize) return -1
        if (length == 0) return 0
        synchronized(lock) {
            if (closed) return -1
            val toRead = minOf(length.toLong(), mediaSize - position).toInt()
            val bb = ByteBuffer.wrap(buffer, offset, toRead)
            val read = channel.read(bb, position)
            return if (read <= 0) -1 else read
        }
    }

    override fun seekToMediaPosition(position: Long): Long = position.coerceIn(0L, mediaSize)

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { channel.close() }
            runCatching { fis.close() }
            runCatching { pfd.close() }
        }
    }
}
