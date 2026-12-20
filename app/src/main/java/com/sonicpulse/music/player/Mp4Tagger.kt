package com.sonicpulse.music.player

import com.sonicpulse.music.data.DownloadTask
import java.io.File
import java.io.RandomAccessFile

/**
 * Writes iTunes-style metadata into an M4A/MP4 file so the saved copy carries its own cover art,
 * artist and title.
 *
 * Why this exists: a progressive stream from the resolver is bare audio. Inside SonicPulse the row looks
 * right because the app knows the title from its own library, but the moment the user opens
 * `Music/SonicPulse` in the Files app, a gallery, or another player, the track is an untitled clip with a
 * generic note icon. MP3 has the same problem and ID3 fixes it there ([Id3Tagger]); MP4 needs the
 * `udta` → `meta` → `ilst` tree with `©nam` / `©ART` / `aART` / `©alb` / `covr` items, which is this.
 *
 * The part that makes it non-trivial: metadata lives *inside* `moov`, and in these files `moov` sits
 * before `mdat`. Growing `moov` by N bytes shifts every sample after it, so the absolute chunk offsets in
 * each `stco` / `co64` must grow by the same N — skip that and the file plays briefly, then outputs
 * garbage. That repair walks the box tree (trak → mdia → minf → stbl) rather than pattern-matching bytes,
 * because a random 32-bit value in some unrelated box can look exactly like a `stco` header, and only
 * offsets at or beyond the moved region are touched, which is also what keeps a fast-start file (mdat
 * first) valid: in that layout nothing moved, so nothing may change.
 *
 * `©` in an atom name is the single byte 0xA9, not UTF-8, so names are built from bytes explicitly.
 */
object Mp4Tagger {

    private const val MAX_MOOV_BYTES = 12L * 1024 * 1024

    /** A temp file with the tags written, or null when the layout is not understood. */
    fun withTags(source: File, task: DownloadTask, cover: ByteArray?): File? {
        return runCatching {
            val boxes = readTopLevelBoxes(source)
            val moov = boxes.firstOrNull { it.type == "moov" } ?: return@runCatching null
            if (moov.size < 16 || moov.size > MAX_MOOV_BYTES) return@runCatching null
            // A fragmented file (sidx / moof present) stores its byte ranges somewhere other than stco, so
            // shifting samples without repairing those tables would leave a file that stops mid-track.
            // Untagged beats broken: bail and let the caller publish the original bytes.
            if (boxes.any { it.type == "sidx" || it.type == "moof" }) return@runCatching null

            val payload = RandomAccessFile(source, "r").use { raf ->
                raf.seek(moov.start + 8)
                ByteArray((moov.size - 8).toInt()).also { raf.readFully(it) }
            }
            // Replace any existing udta instead of appending a second one: readers pick an arbitrary child,
            // and two udta boxes means two different answers to "who is the artist".
            val kept = splitChildren(payload, 0, payload.size)
                .filter { it.type != "udta" }
                .map { payload.copyOfRange(it.start, it.end) }
            val rebuilt = buildBox("moov", kept + buildUdta(task, cover))
            val delta = rebuilt.size.toLong() - moov.size
            if (delta != 0L) repairRegion(rebuilt, 8, rebuilt.size, delta, moov.start + moov.size)

            val out = File(source.parentFile, source.name + ".mp4tag")
            RandomAccessFile(source, "r").use { input ->
                out.outputStream().buffered(128 * 1024).use { sink ->
                    copyRange(input, sink, 0L, moov.start)
                    sink.write(rebuilt)
                    copyRange(input, sink, moov.start + moov.size, source.length())
                }
            }
            if (out.isFile && out.length() == source.length() + delta) out else {
                runCatching { out.delete() }
                null
            }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- container parsing

    private class Box(val type: String, val start: Long, val size: Long)
    private class Slice(val type: String, val start: Int, val end: Int)

    private fun readTopLevelBoxes(file: File): List<Box> {
        val out = ArrayList<Box>()
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            var position = 0L
            val header = ByteArray(16)
            while (position + 8 <= length) {
                raf.seek(position)
                raf.readFully(header, 0, 8)
                var size = readUInt(header, 0)
                val type = String(header, 4, 4, Charsets.ISO_8859_1)
                if (size == 1L) {
                    raf.readFully(header, 0, 8)
                    size = 0L
                    for (i in 0..7) size = (size shl 8) or (header[i].toLong() and 0xFF)
                } else if (size == 0L) {
                    size = length - position // the box runs to end of file
                }
                if (size < 8 || position + size > length) break
                out.add(Box(type, position, size))
                position += size
            }
        }
        return out
    }

    /** Immediate children of a box payload, as [start, end) ranges within [data]. */
    private fun splitChildren(data: ByteArray, from: Int, to: Int): List<Slice> {
        val out = ArrayList<Slice>()
        var offset = from
        while (offset + 8 <= to) {
            var size = readUInt(data, offset)
            val type = String(data, offset + 4, 4, Charsets.ISO_8859_1)
            if (size == 0L) size = (to - offset).toLong()
            if (size < 8 || offset + size > to) break
            val end = (offset + size).toInt()
            out.add(Slice(type, offset, end))
            offset = end
        }
        return out
    }

    /**
     * Walks the tree and shifts the chunk offsets.
     *
     * `meta` is a FullBox, so its children start four bytes later than a plain box's; every other box here
     * is a plain container.
     */
    private fun repairRegion(data: ByteArray, from: Int, to: Int, delta: Long, movedFrom: Long) {
        splitChildren(data, from, to).forEach { child ->
            when (child.type) {
                "stco" -> patchEntries(data, child.start, child.end, delta, movedFrom, wide = false)
                "co64" -> patchEntries(data, child.start, child.end, delta, movedFrom, wide = true)
                "meta" -> repairRegion(data, child.start + 12, child.end, delta, movedFrom)
                "trak", "mdia", "minf", "stbl", "udta" ->
                    repairRegion(data, child.start + 8, child.end, delta, movedFrom)
            }
        }
    }

    /** stco/co64: size(4) type(4) version+flags(4) entry_count(4) entries(4 or 8 bytes each). */
    private fun patchEntries(
        data: ByteArray,
        at: Int,
        end: Int,
        delta: Long,
        movedFrom: Long,
        wide: Boolean
    ) {
        val stride = if (wide) 8 else 4
        val entries = at + 16
        if (entries + stride > end) return
        val count = readUInt(data, at + 12).toInt()
        if (count <= 0 || entries + count.toLong() * stride > end) return
        for (index in 0 until count) {
            val slot = entries + index * stride
            val value = if (wide) {
                var v = 0L
                for (i in 0..7) v = (v shl 8) or (data[slot + i].toLong() and 0xFF)
                v
            } else {
                readUInt(data, slot)
            }
            if (value < movedFrom) continue // fast-start: this sample did not move
            val repaired = value + delta
            if (wide) {
                for (i in 0..7) data[slot + i] = (repaired shr ((7 - i) * 8)).toByte()
            } else {
                for (i in 0..3) data[slot + i] = (repaired shr ((3 - i) * 8)).toByte()
            }
        }
    }

    private fun copyRange(input: RandomAccessFile, sink: java.io.OutputStream, from: Long, to: Long) {
        if (to <= from) return
        input.seek(from)
        var remaining = to - from
        val buffer = ByteArray(128 * 1024)
        while (remaining > 0L) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            sink.write(buffer, 0, read)
            remaining -= read
        }
    }

    // ---------------------------------------------------------------- atoms

    private fun buildBox(type: String, body: ByteArray): ByteArray {
        val size = body.size + 8
        val out = ByteArray(size)
        writeUInt(out, 0, size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        body.copyInto(out, 8)
        return out
    }

    private fun buildBox(type: String, children: List<ByteArray>): ByteArray {
        val total = children.sumOf { it.size }
        val out = ByteArray(total + 8)
        writeUInt(out, 0, out.size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        var at = 8
        children.forEach { child -> child.copyInto(out, at); at += child.size }
        return out
    }

    /** iTunes `meta` is a FullBox (version+flags before children) and wants an `mdir` handler. */
    private fun buildUdta(task: DownloadTask, cover: ByteArray?): ByteArray {
        val items = ArrayList<ByteArray>()
        textItem("©nam", task.title)?.let { items.add(it) }
        textItem("©ART", task.artist)?.let { items.add(it) }
        textItem("aART", task.artist)?.let { items.add(it) }
        if (task.album.isNotBlank()) textItem("©alb", task.album)?.let { items.add(it) }
        if (cover != null && cover.isNotEmpty()) pictureItem(cover)?.let { items.add(it) }
        if (items.isEmpty()) return buildBox("udta", ByteArray(0))

        val handler = ByteArray(33).also { h ->
            writeUInt(h, 0, h.size.toLong())
            "hdlr".toByteArray(Charsets.ISO_8859_1).copyInto(h, 4)
            // version+flags and predefined stay zero; handler type is mdir; reserved zero; empty name.
            "mdir".toByteArray(Charsets.ISO_8859_1).copyInto(h, 16)
        }
        val ilst = buildBox("ilst", items)
        val meta = buildBox("meta", ByteArray(4) + handler + ilst)
        return buildBox("udta", meta)
    }

    /**
     * `data` = size(4) 'data'(4) version+flags(4) reserved(4) payload.
     *
     * The atom *type* lives in the low byte of the version+flags word — byte 11 of the box, not 9. Getting
     * this wrong is the usual way to end up with artwork no reader will show.
     */
    private fun dataBox(flags: Int, payload: ByteArray): ByteArray {
        val box = buildBox("data", ByteArray(8) + payload)
        box[11] = (flags and 0xFF).toByte()
        return box
    }

    private fun textItem(name: String, value: String): ByteArray? {
        if (value.isBlank()) return null
        val text = value.trim().toByteArray(Charsets.UTF_8)
        return buildBox(name, dataBox(1, text)) // 1 = UTF-8
    }

    private fun pictureItem(bytes: ByteArray): ByteArray? {
        if (bytes.isEmpty() || bytes.size > 3 * 1024 * 1024) return null
        val png = bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        // 13 = JPEG, 14 = PNG
        return buildBox("covr", dataBox(if (png) 14 else 13, bytes))
    }

    private fun readUInt(bytes: ByteArray, at: Int): Long =
        ((bytes[at].toLong() and 0xFF) shl 24) or
            ((bytes[at + 1].toLong() and 0xFF) shl 16) or
            ((bytes[at + 2].toLong() and 0xFF) shl 8) or
            (bytes[at + 3].toLong() and 0xFF)

    private fun writeUInt(target: ByteArray, at: Int, value: Long) {
        for (i in 0..3) target[at + i] = ((value shr ((3 - i) * 8)) and 0xFF).toByte()
    }
}
