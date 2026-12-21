package com.sonicpulse.music.download

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Base64
import android.util.Log
import com.sonicpulse.music.data.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ThreadLocalRandom

data class AudioExportArtwork(
    val png: ByteArray,
    val width: Int,
    val height: Int,
)

data class AudioExportMetadata(
    val title: String,
    val artist: String,
    val album: String? = null,
    val artwork: AudioExportArtwork? = null,
)

data class TaggedAudioResult(
    val file: File,
    val mimeType: String,
    val extension: String,
)

/**
 * Downloads and caches song cover art locally as PNG so both embedded audio metadata
 * (MP4 covr / Ogg METADATA_BLOCK_PICTURE) and offline UI playback always have crisp artwork.
 */
object DownloadedArtworkStore {
    private const val TAG = "DownloadedArtworkStore"
    private const val DIR_NAME = "downloaded_artwork"
    private const val MAX_ARTWORK_DIM = 600

    fun artworkFile(context: Context, videoId: String): File {
        val dir = File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }
        val safe = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir, "$safe.png")
    }

    suspend fun fetchAndRetain(
        context: Context,
        videoId: String,
        thumbnailUrl: String?,
    ): Pair<String?, AudioExportArtwork?> = withContext(Dispatchers.IO) {
        val target = artworkFile(context, videoId)
        if (target.isFile && target.length() > 0L) {
            readExportArtwork(target)?.let { return@withContext target.absolutePath to it }
        }

        val candidates = buildList {
            thumbnailUrl?.takeIf { it.isNotBlank() }?.let(::add)
            if (videoId.length == 11) {
                add("https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
            }
        }.distinct()

        for (url in candidates) {
            val result = runCatching {
                val request = Request.Builder().url(url).build()
                NetworkClient.sharedOkHttpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val rawBytes = resp.body?.bytes() ?: return@use null
                    if (rawBytes.isEmpty()) return@use null
                    val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return@use null
                    val scaled = scaleBitmapIfNeeded(decoded, MAX_ARTWORK_DIM)
                    if (scaled !== decoded) decoded.recycle()
                    val pngOut = ByteArrayOutputStream()
                    val ok = scaled.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
                    val w = scaled.width
                    val h = scaled.height
                    scaled.recycle()
                    if (!ok) return@use null
                    val pngBytes = pngOut.toByteArray()
                    val tmp = File(target.parentFile, "${target.name}.tmp")
                    tmp.writeBytes(pngBytes)
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                    }
                    val savedPath = target.takeIf { it.isFile && it.length() > 0L }?.absolutePath
                    savedPath to AudioExportArtwork(png = pngBytes, width = w, height = h)
                }
            }.onFailure {
                Log.w(TAG, "Failed to fetch artwork from $url: ${it.message}")
            }.getOrNull()

            if (result != null) return@withContext result
        }
        null to null
    }

    fun deleteArtwork(context: Context, videoId: String, artworkPath: String?) {
        runCatching { artworkFile(context, videoId).delete() }
        if (!artworkPath.isNullOrBlank()) {
            runCatching { File(artworkPath).delete() }
        }
    }

    private fun readExportArtwork(file: File): AudioExportArtwork? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        AudioExportArtwork(file.readBytes(), bounds.outWidth, bounds.outHeight)
    }.getOrNull()

    private fun scaleBitmapIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= maxDim) return src
        val ratio = maxDim.toFloat() / maxSide.toFloat()
        val w = (src.width * ratio).toInt().coerceAtLeast(1)
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }
}

/**
 * Pure-Kotlin audio remuxer & metadata tagger inspired by Metrolist's AacM4aExporter
 * and WebmOpusExporter.
 *
 * - Fragmented M4A/AAC -> unfragmented .m4a with iTunes udta/meta/ilst (title, artist, album, PNG cover art)
 * - WebM/Opus -> Ogg .opus with OpusHead + OpusTags (TITLE, ARTIST, ALBUM, METADATA_BLOCK_PICTURE PNG)
 */
object AudioMetadataExporter {
    private const val TAG = "AudioMetadataExporter"

    fun prepareTaggedAudio(
        source: File,
        mimeType: String?,
        metadata: AudioExportMetadata,
    ): TaggedAudioResult {
        val detectedCodec = detectAudioCodec(source, mimeType)
        return when (detectedCodec) {
            DetectedCodec.AAC -> {
                val target = File(source.parentFile, "${source.nameWithoutExtension}_tagged.m4a")
                if (exportAacM4a(source, target, metadata) && target.length() > 0L) {
                    TaggedAudioResult(target, "audio/mp4", "m4a")
                } else {
                    target.delete()
                    TaggedAudioResult(source, "audio/mp4", "m4a")
                }
            }

            DetectedCodec.OPUS -> {
                val target = File(source.parentFile, "${source.nameWithoutExtension}_tagged.opus")
                if (exportWebmOpus(source, target, metadata) && target.length() > 0L) {
                    TaggedAudioResult(target, "audio/ogg", "opus")
                } else {
                    target.delete()
                    TaggedAudioResult(source, "audio/webm", "webm")
                }
            }

            DetectedCodec.UNKNOWN -> {
                val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                val ext = when {
                    cleanMime.contains("mp4") || cleanMime.contains("m4a") || cleanMime.contains("aac") -> "m4a"
                    cleanMime.contains("ogg") || cleanMime.contains("opus") -> "opus"
                    cleanMime.contains("webm") -> "webm"
                    else -> "m4a"
                }
                val finalMime = cleanMime.ifBlank { "audio/mp4" }
                TaggedAudioResult(source, finalMime, ext)
            }
        }
    }

    private enum class DetectedCodec { AAC, OPUS, UNKNOWN }

    private fun detectAudioCodec(source: File, mimeType: String?): DetectedCodec {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val trackMime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (trackMime == MediaFormat.MIMETYPE_AUDIO_AAC) return DetectedCodec.AAC
                if (trackMime == MediaFormat.MIMETYPE_AUDIO_OPUS) return DetectedCodec.OPUS
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaExtractor probe failed: ${e.message}")
        } finally {
            runCatching { extractor.release() }
        }
        val clean = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return when {
            clean.contains("webm") || clean.contains("opus") -> DetectedCodec.OPUS
            clean.contains("mp4") || clean.contains("m4a") || clean.contains("aac") -> DetectedCodec.AAC
            else -> DetectedCodec.UNKNOWN
        }
    }

    fun exportAacM4a(
        source: File,
        target: File,
        metadata: AudioExportMetadata,
    ): Boolean = runCatching {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val track = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
            }
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val writer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            val outputTrack = writer.addTrack(format)
            writer.start()
            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var samples = 0
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                check(size > 0 && size <= buffer.capacity()) { "Invalid AAC sample size" }
                check(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) { "Encrypted AAC sample" }
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, extractor.sampleTime, flags)
                writer.writeSampleData(outputTrack, buffer, info)
                samples++
                if (!extractor.advance()) break
            }
            check(samples > 0) { "No AAC samples to export" }
            writer.stop()
            writer.release()
            muxer = null
            tagMuxedM4a(target, metadata)
            true
        } finally {
            try {
                muxer?.release()
            } finally {
                extractor.release()
            }
        }
    }.onFailure {
        Log.w(TAG, "exportAacM4a failed: ${it.message}")
    }.getOrDefault(false)

    private fun tagMuxedM4a(target: File, metadata: AudioExportMetadata) {
        val tags = m4aMetadataBox(metadata)
        RandomAccessFile(target, "rw").use { file ->
            val originalLength = file.length()
            var movieOffset = -1L
            var movieSize = 0L
            var movieHeaderSize = 0
            var offset = 0L
            while (offset < originalLength) {
                check(originalLength - offset >= 8) { "Truncated MP4 box" }
                file.seek(offset)
                val shortSize = file.readInt().toLong() and 0xffffffffL
                val type = file.readInt()
                val headerSize = if (shortSize == 1L) 16 else 8
                check(originalLength - offset >= headerSize) { "Truncated MP4 header" }
                val size = when (shortSize) {
                    0L -> originalLength - offset
                    1L -> file.readLong()
                    else -> shortSize
                }
                check(size >= headerSize && size <= originalLength - offset) { "Invalid MP4 box size" }
                check(type != 0x6d6f6f66) { "Fragmented MP4 must be remuxed before tagging" }
                if (type == 0x6d6f6f76) {
                    check(movieOffset < 0) { "Multiple MP4 movie boxes" }
                    movieOffset = offset
                    movieSize = size
                    movieHeaderSize = headerSize
                }
                if (shortSize == 0L) {
                    check(size <= 0xffffffffL) { "MP4 box is too large" }
                    file.seek(offset)
                    file.writeInt(size.toInt())
                }
                offset += size
            }
            check(movieOffset >= 0) { "Missing MP4 movie box" }
            val payloadSize = movieSize - movieHeaderSize
            val taggedSize = 8L + payloadSize + tags.size
            check(taggedSize <= 0xffffffffL) { "MP4 movie box is too large" }
            val destination = if (movieOffset + movieSize == originalLength && movieHeaderSize == 8) movieOffset else originalLength
            if (destination != movieOffset) {
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                while (copied < payloadSize) {
                    val count = minOf(buffer.size.toLong(), payloadSize - copied).toInt()
                    file.seek(movieOffset + movieHeaderSize + copied)
                    file.readFully(buffer, 0, count)
                    file.seek(destination + 8 + copied)
                    file.write(buffer, 0, count)
                    copied += count
                }
                file.seek(movieOffset + 4)
                file.writeBytes("free")
            }
            file.seek(destination)
            file.writeInt(taggedSize.toInt())
            file.writeBytes("moov")
            file.seek(destination + 8 + payloadSize)
            file.write(tags)
        }
    }

    private fun m4aMetadataBox(metadata: AudioExportMetadata): ByteArray {
        fun textTag(type: String, value: String): ByteArray =
            mp4Box(type, mp4Box("data", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0) + value.encodeToByteArray()))

        val items = textTag("©nam", metadata.title) +
            textTag("©ART", metadata.artist) +
            (metadata.album?.takeIf(String::isNotBlank)?.let { textTag("©alb", it) } ?: byteArrayOf()) +
            (metadata.artwork?.let {
                mp4Box("covr", mp4Box("data", byteArrayOf(0, 0, 0, 14, 0, 0, 0, 0) + it.png))
            } ?: byteArrayOf())
        val handler = mp4Box("hdlr", ByteArray(8) + "mdir".encodeToByteArray() + ByteArray(13))
        return mp4Box("udta", mp4Box("meta", ByteArray(4) + handler + mp4Box("ilst", items)))
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(8 + payload.size)
                write(type.toByteArray(Charsets.ISO_8859_1))
                write(payload)
            }
        }.toByteArray()

    fun exportWebmOpus(
        source: File,
        target: File,
        metadata: AudioExportMetadata,
    ): Boolean = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS
            } ?: return false
            val format = extractor.getTrackFormat(trackIndex)
            val opusHead = format.getByteBuffer("csd-0")
                ?.remainingBytes()
                ?.takeIf { it.size >= 19 && it.startsWith(OPUS_HEAD) }
                ?: return false
            val preSkip = (opusHead[10].toInt() and 0xff) or ((opusHead[11].toInt() and 0xff) shl 8)
            val durationUs = format.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)
            val maxPacketBytes = format.getIntegerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                .coerceIn(4 * 1024, 1024 * 1024)
            val packetBuffer = ByteBuffer.allocate(maxPacketBytes)

            extractor.selectTrack(trackIndex)
            BufferedOutputStream(target.outputStream()).use { output ->
                val writer = OggPageWriter(output)
                writer.writePacket(opusHead, granulePosition = 0L, beginningOfStream = true)
                writer.writePacket(opusTagsPacket(metadata), granulePosition = 0L)

                var firstTimeUs = -1L
                var previousTimeUs = -1L
                while (true) {
                    packetBuffer.clear()
                    val packetSize = extractor.readSampleData(packetBuffer, 0)
                    if (packetSize < 0) break
                    val sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                    if (firstTimeUs < 0L) firstTimeUs = sampleTimeUs
                    val packet = ByteArray(packetSize)
                    packetBuffer.position(0)
                    packetBuffer.get(packet)
                    extractor.advance()
                    val nextTimeUs = extractor.sampleTime
                    val inferredDurationUs = (sampleTimeUs - previousTimeUs).takeIf { it > 0L } ?: DEFAULT_PACKET_DURATION_US
                    val endTimeUs = when {
                        nextTimeUs >= sampleTimeUs -> nextTimeUs
                        durationUs > sampleTimeUs -> durationUs
                        else -> sampleTimeUs + inferredDurationUs
                    }
                    val granule = preSkip + ((endTimeUs - firstTimeUs).coerceAtLeast(0L) * OPUS_SAMPLE_RATE / 1_000_000L)
                    writer.writePacket(packet, granulePosition = granule, endOfStream = nextTimeUs < 0L)
                    previousTimeUs = sampleTimeUs
                }
                check(firstTimeUs >= 0L) { "No Opus samples to export" }
            }
            check(target.length() > 0L)
            true
        } finally {
            extractor.release()
        }
    }.onFailure {
        Log.w(TAG, "exportWebmOpus failed: ${it.message}")
    }.getOrDefault(false)

    private fun opusTagsPacket(metadata: AudioExportMetadata): ByteArray {
        val vendor = "SonicPulse".encodeToByteArray()
        val comments = buildList {
            add("TITLE=${metadata.title}")
            add("ARTIST=${metadata.artist}")
            metadata.album?.takeIf(String::isNotBlank)?.let { add("ALBUM=$it") }
            metadata.artwork?.let { artwork ->
                val picture = ByteArrayOutputStream()
                DataOutputStream(picture).use { output ->
                    val mime = "image/png".encodeToByteArray()
                    output.writeInt(3) // Front cover
                    output.writeInt(mime.size)
                    output.write(mime)
                    output.writeInt(0)
                    output.writeInt(artwork.width)
                    output.writeInt(artwork.height)
                    output.writeInt(32)
                    output.writeInt(0)
                    output.writeInt(artwork.png.size)
                    output.write(artwork.png)
                }
                val encoded = Base64.encodeToString(picture.toByteArray(), Base64.NO_WRAP)
                add("METADATA_BLOCK_PICTURE=$encoded")
            }
        }.map(String::encodeToByteArray)

        return ByteArrayOutputStream().apply {
            write(OPUS_TAGS)
            writeLittleEndian(vendor.size)
            write(vendor)
            writeLittleEndian(comments.size)
            comments.forEach { comment ->
                writeLittleEndian(comment.size)
                write(comment)
            }
        }.toByteArray()
    }

    private class OggPageWriter(
        private val output: OutputStream,
        private val serialNumber: Int = ThreadLocalRandom.current().nextInt(),
    ) {
        private var sequenceNumber = 0

        fun writePacket(
            packet: ByteArray,
            granulePosition: Long,
            beginningOfStream: Boolean = false,
            endOfStream: Boolean = false,
        ) {
            val totalSegments = packet.size / 255 + 1
            var segmentOffset = 0
            var packetOffset = 0
            while (segmentOffset < totalSegments) {
                val segmentCount = minOf(255, totalSegments - segmentOffset)
                val lastPage = segmentOffset + segmentCount == totalSegments
                val payloadSize = if (lastPage) packet.size - packetOffset else segmentCount * 255
                val page = ByteArrayOutputStream().apply {
                    write(OGG_CAPTURE)
                    write(0)
                    write(
                        (if (segmentOffset > 0) 1 else 0) or
                            (if (beginningOfStream && segmentOffset == 0) 2 else 0) or
                            (if (endOfStream && lastPage) 4 else 0)
                    )
                    writeLittleEndian(if (lastPage) granulePosition else -1L)
                    writeLittleEndian(serialNumber)
                    writeLittleEndian(sequenceNumber++)
                    writeLittleEndian(0)
                    write(segmentCount)
                    repeat(segmentCount) { index ->
                        write(if (lastPage && index == segmentCount - 1) packet.size % 255 else 255)
                    }
                    write(packet, packetOffset, payloadSize)
                }.toByteArray()
                val checksum = oggCrc(page)
                repeat(4) { index -> page[22 + index] = (checksum ushr (index * 8)).toByte() }
                output.write(page)
                segmentOffset += segmentCount
                packetOffset += payloadSize
            }
        }
    }

    private fun oggCrc(bytes: ByteArray): Int {
        var crc = 0
        bytes.forEach { byte ->
            crc = crc xor ((byte.toInt() and 0xff) shl 24)
            repeat(8) {
                crc = if (crc < 0) (crc shl 1) xor OGG_CRC_POLYNOMIAL else crc shl 1
            }
        }
        return crc
    }

    private fun ByteArrayOutputStream.writeLittleEndian(value: Int) =
        repeat(Int.SIZE_BYTES) { index -> write(value ushr (index * 8)) }

    private fun ByteArrayOutputStream.writeLittleEndian(value: Long) =
        repeat(Long.SIZE_BYTES) { index -> write((value ushr (index * 8)).toInt()) }

    private fun ByteBuffer.remainingBytes(): ByteArray = ByteArray(remaining()).also(::get)

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun MediaFormat.getLongOrDefault(key: String, default: Long): Long =
        if (containsKey(key)) getLong(key) else default

    private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
        if (containsKey(key)) getInteger(key) else default

    private val OGG_CAPTURE = "OggS".encodeToByteArray()
    private val OPUS_HEAD = "OpusHead".encodeToByteArray()
    private val OPUS_TAGS = "OpusTags".encodeToByteArray()
    private const val OGG_CRC_POLYNOMIAL = 0x04c11db7
    private const val OPUS_SAMPLE_RATE = 48_000L
    private const val DEFAULT_PACKET_DURATION_US = 20_000L
}
