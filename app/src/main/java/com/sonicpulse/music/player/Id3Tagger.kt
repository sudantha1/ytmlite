package com.sonicpulse.music.player

import com.sonicpulse.music.data.DownloadTask
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Writes an ID3v2.3 tag onto an MP3 so the copy in the user's Music folder carries its own identity.
 *
 * This exists because artwork and titles otherwise live only inside SonicPulse: the gallery, the Files
 * app and every other player would show a generic note icon and a filename. MP4 and Opus are skipped —
 * they already carry metadata in their container, and appending an ID3 tag to an MP4 would put frames
 * where no parser expects them.
 *
 * ID3v2 is deliberately small and explicit rather than pulled in as a library: four frame types, a
 * synchsafe size field, and a copy. Getting the synchsafe encoding wrong is the classic way to write a
 * tag every reader silently ignores, so it is asserted rather than trusted.
 */
object Id3Tagger {

    private const val MAX_TAG_BYTES = 6L * 1024 * 1024

    /** Returns a temp file with the tag prepended; the caller keeps ownership of [source]. */
    fun withCover(source: File, task: DownloadTask, cover: ByteArray): File {
        val tag = buildTag(task, cover)
        val out = File(source.parentFile, source.name + ".tagged")
        out.outputStream().buffered().use { write ->
            write.write(tag)
            source.inputStream().buffered().use { input ->
                // Copy from the first audio byte: an old tag would otherwise end up twice.
                val audioStart = skipExistingId3v2(input, source.length())
                var remaining = if (audioStart > 0L) {
                    advanceTo(input, audioStart)
                    source.length() - audioStart
                } else {
                    input.reset()
                    source.length()
                }
                val buffer = ByteArray(64 * 1024)
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) break
                    write.write(buffer, 0, read)
                    remaining -= read
                }
            }
        }
        return out
    }

    private fun buildTag(task: DownloadTask, cover: ByteArray): ByteArray {
        val frames = ByteArrayOutputStream()
        writeTextFrame(frames, "TIT2", task.title)
        writeTextFrame(frames, "TPE1", task.artist.ifBlank { "Unknown Artist" })
        if (task.album.isNotBlank()) writeTextFrame(frames, "TALB", task.album)
        writePictureFrame(frames, cover)
        val body = frames.toByteArray()
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3 // v2.3
        header[4] = 0
        val size = body.size.toLong()
        require(size < (1L shl 28)) { "ID3v2 tag too large: $size" }
        // Synchsafe: seven bits per byte, which is what makes the tag readable at all.
        header[5] = ((size shr 21) and 0x7F).toByte()
        header[6] = ((size shr 14) and 0x7F).toByte()
        header[7] = ((size shr 7) and 0x7F).toByte()
        header[8] = (size and 0x7F).toByte()
        header[9] = 0
        return header + body
    }

    private fun writeTextFrame(out: ByteArrayOutputStream, id: String, value: String) {
        if (value.isBlank()) return
        val text = value.toByteArray(Charsets.UTF_8)
        val data = ByteArray(1 + text.size)
        data[0] = 3 // UTF-8
        text.copyInto(data, 1)
        writeFrame(out, id, data)
    }

    private fun writePictureFrame(out: ByteArrayOutputStream, cover: ByteArray) {
        if (cover.size > MAX_TAG_BYTES) return
        val mime = "image/jpeg".toByteArray(Charsets.ISO_8859_1)
        val data = ByteArrayOutputStream(cover.size + mime.size + 4)
        data.write(3) // UTF-8 description
        data.write(mime)
        data.write(0)
        data.write(3) // 3 = cover (front)
        data.write(0) // empty description, null-terminated
        data.write(cover)
        writeFrame(out, "APIC", data.toByteArray())
    }

    private fun writeFrame(out: ByteArrayOutputStream, id: String, data: ByteArray) {
        val idBytes = id.toByteArray(Charsets.ISO_8859_1)
        require(idBytes.size == 4) { "ID3 frame id must be 4 chars" }
        out.write(idBytes)
        val size = data.size
        out.write((size shr 24) and 0xFF)
        out.write((size shr 16) and 0xFF)
        out.write((size shr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(0)
        out.write(0)
        out.write(data)
    }

    private fun advanceTo(input: java.io.BufferedInputStream, position: Long) {
        var need = position - 10L // the header read above already consumed 10 bytes
        while (need > 0L) {
            val skipped = runCatching { input.skip(need) }.getOrDefault(0L)
            if (skipped <= 0L) break
            need -= skipped
        }
    }

    /**
     * Finds where the audio actually starts.
     *
     * Progressive audio URLs from the stream resolver are raw, but a file that was already tagged must not
     * gain a second tag, so an existing ID3v2 header is skipped. Uses mark/reset because the caller hands a
     * buffered stream; returns -1 when the file does not begin with a tag.
     */
    private fun skipExistingId3v2(input: java.io.BufferedInputStream, fileLength: Long): Long {
        return try {
            input.mark(10)
            val header = ByteArray(10)
            if (input.read(header) != 10) return -1L
            if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) {
                return -1L
            }
            val size = ((header[6].toInt() and 0x7F) shl 21) or
                ((header[7].toInt() and 0x7F) shl 14) or
                ((header[8].toInt() and 0x7F) shl 7) or
                (header[9].toInt() and 0x7F)
            val skip = 10L + size + (if (header[5].toInt() and 0x40 != 0) 10L else 0L) // + footer when flagged
            if (size <= 0 || skip >= fileLength) -1L else skip
        } catch (_: Throwable) {
            -1L
        }
    }
}
