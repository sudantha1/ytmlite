package com.sonicpulse.music.player

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Fragmented AAC/M4A to a plain, taggable M4A.
 *
 * YouTube's `audio/mp4` streams (itag 140 and friends) are *fragmented*: the movie header is a template
 * and the real byte ranges live in `moof`/`mdat` pairs scattered through the file. That is exactly the
 * container every downloader gets wrong. Tagging one by growing `moov` and re-writing the sample table is
 * a trap — the offsets that need fixing are not all in `stco`, and a file that gets it wrong starts
 * playing and then stops mid-track, which the user experiences as a corrupt download.
 *
 * So the stream is remuxed first: [MediaExtractor] demuxes whatever Android can read of the source,
 * [MediaMuxer] writes the same AAC packets into a normal progressive MP4 with `moov` at the end, and only
 * then is the tag block appended. No re-encode, no quality loss, and the output is a file every player
 * understands.
 *
 * [tag] then writes the iTunes `udta`/`ilst` tree without ever invalidating a sample offset:
 *
 *  - `moov` ends the file (MediaMuxer's shape) → grow it in place. The payload never moves, so `stco`
 *    entries stay correct, and nothing after it needs rewriting.
 *  - `moov` sits before the media (a fast-start file) → copy its payload to the end of the file, write the
 *    new header plus tags there, and turn the old box into a `free` box by overwriting its four type
 *    bytes. The media bytes stay exactly where they were, so the sample table still describes the file.
 *
 * A still-fragmented input is rejected outright rather than half-patched.
 */
object M4aExporter {

    fun export(
        source: File,
        target: File,
        metadata: AudioExportMetadata
    ): Boolean = runCatching {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
            } ?: return false
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val writer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                .also { muxer = it }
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
                val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, extractor.sampleTime, flags)
                writer.writeSampleData(outputTrack, buffer, info)
                samples++
                if (!extractor.advance()) break
            }
            check(samples > 0) { "No AAC samples to export" }
            writer.stop()
            writer.release()
            muxer = null
            tag(target, metadata)
            true
        } finally {
            try {
                muxer?.release()
            } finally {
                runCatching { extractor.release() }
            }
        }
    }.getOrDefault(false)

    private const val BOX_MOOV = 0x6D6F6F76 // "moov"
    private const val BOX_MOOF = 0x6D6F6F66 // "moof"

    internal fun tag(
        target: File,
        metadata: AudioExportMetadata
    ) {
        val tags = metadataBox(metadata)
        RandomAccessFile(target, "rw").use { file ->
            val originalLength = file.length()
            var movieOffset = -1L
            var movieSize = 0L
            var movieHeaderSize = 0
            var offset = 0L
            while (offset < originalLength) {
                check(originalLength - offset >= 8) { "Truncated MP4 box" }
                file.seek(offset)
                val shortSize = file.readInt().toLong() and 0xFFFFFFFFL
                val type = file.readInt()
                val headerSize = if (shortSize == 1L) 16 else 8
                check(originalLength - offset >= headerSize) { "Truncated MP4 header" }
                val size = when (shortSize) {
                    0L -> originalLength - offset // box runs to end of file; the real size is unknown
                    1L -> file.readLong()
                    else -> shortSize
                }
                check(size >= headerSize && size <= originalLength - offset) { "Invalid MP4 box size" }
                check(type != BOX_MOOF) { "Fragmented MP4 must be remuxed before tagging" }
                if (type == BOX_MOOV) {
                    check(movieOffset < 0) { "Multiple MP4 movie boxes" }
                    movieOffset = offset
                    movieSize = size
                    movieHeaderSize = headerSize
                }
                if (shortSize == 0L) {
                    // A size of zero has to become a real number before anything is appended after it.
                    check(size <= 0xFFFFFFFFL) { "MP4 box is too large" }
                    file.seek(offset)
                    file.writeInt(size.toInt())
                }
                offset += size
            }
            check(movieOffset >= 0) { "Missing MP4 movie box" }
            val payloadSize = movieSize - movieHeaderSize
            val taggedSize = 8L + payloadSize + tags.size
            check(taggedSize <= 0xFFFFFFFFL) { "MP4 movie box is too large" }
            // Grow the header in place when it already ends the file; otherwise move only the header's
            // payload to the end so every media byte keeps its original offset.
            val destination =
                if (movieOffset + movieSize == originalLength && movieHeaderSize == 8) movieOffset else originalLength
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
                file.writeBytes("free") // the old header is now padding, still counted in file size
            }
            file.seek(destination)
            file.writeInt(taggedSize.toInt())
            file.writeBytes("moov")
            file.seek(destination + 8 + payloadSize)
            file.write(tags)
        }
    }

    /**
     * `udta > meta > ilst` with the iTunes fourcc tags.
     *
     * `meta` is a FullBox, so it carries four version/flag bytes that are not part of any other container
     * here, and its children start at +12 rather than +8 — a reader that assumes the ordinary layout walks
     * into garbage. The `hdlr` child names `mdir` as its handler, which is what makes Apple's own tools
     * accept the block. Text atoms use data flag 1 (UTF-8), a JPEG cover uses 13, PNG uses 14.
     *
     * The leading byte of `©nam` and `©ART` is 0xA9, which ISO-8859-1 spells as the copyright sign, so the
     * names read correctly in source and encode to the fourcc the format actually wants.
     */
    internal fun metadataBox(metadata: AudioExportMetadata): ByteArray {
        fun text(type: String, value: String): ByteArray =
            box(type, box("data", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0) + value.toByteArray(Charsets.UTF_8)))

        val items = ByteArrayOutputStream().apply {
            if (metadata.title.isNotBlank()) write(text("©nam", metadata.title))
            if (metadata.artist.isNotBlank()) write(text("©ART", metadata.artist))
            if (metadata.albumArtist.isNotBlank()) write(text("aART", metadata.albumArtist.orEmpty()))
            metadata.album?.takeIf { it.isNotBlank() }?.let { write(text("©alb", it)) }
            metadata.year?.takeIf { it.isNotBlank() }?.let { write(text("©day", it)) }
            metadata.artwork?.let { artwork ->
                write(
                    box(
                        "covr",
                        box(
                            "data",
                            byteArrayOf(0, 0, 0, artwork.covrFlag.toByte(), 0, 0, 0, 0) + artwork.bytes
                        )
                    )
                )
            }
        }.toByteArray()
        val handler = box("hdlr", ByteArray(8) + "mdir".toByteArray(Charsets.ISO_8859_1) + ByteArray(13))
        return box("udta", box("meta", ByteArray(4) + handler + box("ilst", items)))
    }

    private fun box(type: String, payload: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(8 + payload.size)
                write(type.toByteArray(Charsets.ISO_8859_1))
                write(payload)
            }
        }.toByteArray()
}
