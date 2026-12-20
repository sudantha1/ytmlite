package com.sonicpulse.music.player

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * WebM/Opus to Ogg/Opus, sample for sample.
 *
 * YouTube's best pure-audio stream is almost always `audio/webm; codecs=opus` (itag 251). The bytes are
 * fine; the wrapper is not. Android's media database refuses `audio/webm` for the audio collection, so a
 * download either had to be mislabelled as another container or kept in app-private storage where no other
 * player can see it — and a file the user cannot find in their own Music folder is not a download.
 *
 * Ogg carries the identical Opus packets, so this is not a transcode. [MediaExtractor] reads the WebM
 * demuxer's output and [OggPageWriter] emits it as Ogg pages: an `OpusHead` first (taken straight from the
 * track's `csd-0`, which is where Android stores it, already in OpusHead form), then an `OpusTags` packet
 * with the title, artist, album and an embedded picture, then one page group per sample.
 *
 * The detail that makes seek bars work is the granule position. Opus stores samples, not time, so each
 * page must say how many 48 kHz samples have elapsed since the start of the *stream*, minus the encoder's
 * pre-skip — read from bytes 10 and 11 of the head, little-endian. Sample timestamps come from the
 * extractor in microseconds; where a run of samples has no usable timestamp, the duration of the previous
 * packet is inferred instead of silently writing a wrong value.
 */
object WebmOpusExporter {

    fun export(
        source: File,
        target: File,
        metadata: AudioExportMetadata
    ): Boolean = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_OPUS
            } ?: return false
            val format = extractor.getTrackFormat(trackIndex)
            val opusHead = format.getByteBuffer("csd-0")
                ?.let { OggFormat.remaining(it) }
                ?.takeIf { it.size >= 19 && OggFormat.startsWith(it, OggFormat.HEAD_PATTERN) }
                ?: return false
            val preSkip = (opusHead[10].toInt() and 0xff) or ((opusHead[11].toInt() and 0xff) shl 8)
            val durationUs = format.longOr(MediaFormat.KEY_DURATION, 0L)
            val maxPacket = format.integerOr(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                .coerceIn(4 * 1024, 1024 * 1024)
            val packetBuffer = ByteBuffer.allocate(maxPacket)

            extractor.selectTrack(trackIndex)
            BufferedOutputStream(target.outputStream()).use { output ->
                val writer = OggPageWriter(output)
                writer.writePacket(opusHead, granulePosition = 0L, beginningOfStream = true)
                writer.writePacket(tagsPacket(metadata), granulePosition = 0L)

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
                    val inferredUs = (sampleTimeUs - previousTimeUs).takeIf { it > 0L } ?: OggFormat.FALLBACK_PACKET_US
                    val endUs = when {
                        nextTimeUs >= sampleTimeUs -> nextTimeUs
                        durationUs > sampleTimeUs -> durationUs
                        else -> sampleTimeUs + inferredUs
                    }
                    val samples = ((endUs - firstTimeUs).coerceAtLeast(0L) * OggFormat.SAMPLE_RATE) / 1_000_000L
                    writer.writePacket(packet, granulePosition = preSkip + samples, endOfStream = nextTimeUs < 0L)
                    previousTimeUs = sampleTimeUs
                }
                check(firstTimeUs >= 0L) { "No Opus samples to export" }
            }
            check(target.length() > 0L)
            true
        } finally {
            runCatching { extractor.release() }
        }
    }.getOrDefault(false)

    /**
     * The Ogg `OpusTags` packet: magic, vendor string, then comment pairs as `KEY=value`.
     *
     * Comments are UTF-8 and length-prefixed little-endian, and the picture travels as a base64
     * `METADATA_BLOCK_PICTURE` — the Flac picture block, byte-for-byte, which is how Ogg/Opus defines
     * cover art. Both are written without line breaks because a newline inside a comment would end it.
     */
    internal fun tagsPacket(metadata: AudioExportMetadata): ByteArray {
        val vendor = "SonicPulse".toByteArray(Charsets.UTF_8)
        val comments = buildList {
            if (metadata.title.isNotBlank()) add("TITLE=${metadata.title}")
            if (metadata.artist.isNotBlank()) add("ARTIST=${metadata.artist}")
            metadata.album?.takeIf { it.isNotBlank() }?.let { add("ALBUM=$it") }
            metadata.albumArtist?.takeIf { it.isNotBlank() }?.let { add("ALBUMARTIST=$it") }
            metadata.year?.takeIf { it.isNotBlank() }?.let { add("DATE=${metadata.year}") }
            metadata.artwork?.let { picture ->
                add("METADATA_BLOCK_PICTURE=${Base64.encodeToString(pictureBlock(picture), Base64.NO_WRAP)}")
            }
        }.map { it.toByteArray(Charsets.UTF_8) }
        return ByteArrayOutputStream().apply {
            write(OggFormat.TAGS_PATTERN)
            write(OggFormat.littleEndian(vendor.size))
            write(vendor)
            write(OggFormat.littleEndian(comments.size))
            comments.forEach { comment ->
                write(OggFormat.littleEndian(comment.size))
                write(comment)
            }
        }.toByteArray()
    }

    /** A Flac METADATA_BLOCK_PICTURE: type 3 (front cover), then mime, description, dimensions, data. */
    internal fun pictureBlock(artwork: AudioExportArtwork): ByteArray {
        val mime = artwork.mimeType.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            val data = DataOutputStream(this)
            data.writeInt(3)
            data.writeInt(mime.size)
            write(mime)
            data.writeInt(0) // no description
            data.writeInt(artwork.width)
            data.writeInt(artwork.height)
            data.writeInt(32)
            data.writeInt(0) // no colour palette
            data.writeInt(artwork.bytes.size)
            write(artwork.bytes)
        }.toByteArray()
    }

    private fun MediaFormat.longOr(key: String, fallback: Long): Long =
        if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(fallback) else fallback

    private fun MediaFormat.integerOr(key: String, fallback: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(fallback) else fallback
}
