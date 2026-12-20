package com.sonicpulse.music.player

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ThreadLocalRandom

/**
 * A minimal Ogg page writer, sufficient for a single Opus track.
 *
 * This exists because Android has no Ogg muxer: MediaMuxer only writes MP4 and WebM. Turning YouTube's
 * `audio/webm` Opus stream into an Ogg file — the one Opus container every player and Android's own media
 * database will index — therefore has to be done a page at a time, here.
 *
 * A page is the capture pattern, version, header flags, granule position, serial number, sequence number,
 * a checksum computed over the page with its own checksum field zeroed, then the segment table and body.
 * Packets longer than 255 bytes spill across pages through the segment table: a run of 255s means
 * "continues", anything shorter ends the packet. The segment table itself is capped at 255 entries per
 * page, which is why both loops below are needed rather than one.
 */
class OggPageWriter(
    private val output: OutputStream,
    private val serialNumber: Int = ThreadLocalRandom.current().nextInt()
) {
    private var sequenceNumber = 0

    /**
     * [granulePosition] is the sample count at the end of the packet; continuation pages get -1, because
     * their packet's true end is not known until the final page is written.
     */
    fun writePacket(
        packet: ByteArray,
        granulePosition: Long,
        beginningOfStream: Boolean = false,
        endOfStream: Boolean = false
    ) {
        val totalSegments = packet.size / 255 + 1
        var segmentOffset = 0
        var packetOffset = 0
        while (segmentOffset < totalSegments) {
            val segmentCount = minOf(255, totalSegments - segmentOffset)
            val lastPage = segmentOffset + segmentCount == totalSegments
            val payloadSize = if (lastPage) packet.size - packetOffset else segmentCount * 255
            val page = ByteArrayOutputStream().apply {
                write(OggFormat.CAPTURE_PATTERN)
                write(0)
                write(
                    (if (segmentOffset > 0) FLAG_CONTINUED else 0) or
                        (if (beginningOfStream && segmentOffset == 0) FLAG_BEGIN else 0) or
                        (if (endOfStream && lastPage) FLAG_END else 0)
                )
                writeLittleEndian(if (lastPage) granulePosition else -1L)
                writeLittleEndian(serialNumber)
                writeLittleEndian(sequenceNumber++)
                writeLittleEndian(0) // placeholder, patched with the real checksum below
                write(segmentCount)
                repeat(segmentCount) { index ->
                    write(if (lastPage && index == segmentCount - 1) packet.size % 255 else 255)
                }
                write(packet, packetOffset, payloadSize)
            }.toByteArray()
            val checksum = OggFormat.checksum(page)
            repeat(4) { index -> page[22 + index] = (checksum ushr (index * 8)).toByte() }
            output.write(page)
            segmentOffset += segmentCount
            packetOffset += payloadSize
        }
    }

    private fun ByteArrayOutputStream.writeLittleEndian(value: Int) =
        repeat(4) { index -> write(value ushr (index * 8)) }

    private fun ByteArrayOutputStream.writeLittleEndian(value: Long) =
        repeat(8) { index -> write((value ushr (index * 8)).toInt()) }

    private companion object {
        const val FLAG_CONTINUED = 1
        const val FLAG_BEGIN = 2
        const val FLAG_END = 4
    }
}

/** Ogg/Opus constants, plus the helpers both the page writer and the exporter need. */
object OggFormat {
    val CAPTURE_PATTERN = "OggS".toByteArray(Charsets.ISO_8859_1)
    val HEAD_PATTERN = "OpusHead".toByteArray(Charsets.ISO_8859_1)
    val TAGS_PATTERN = "OpusTags".toByteArray(Charsets.ISO_8859_1)

    const val SAMPLE_RATE = 48_000L
    const val FALLBACK_PACKET_US = 20_000L
    private const val POLYNOMIAL = 0x04c11db7

    /**
     * Ogg's checksum: input bytes taken most-significant-bit first against polynomial 0x04c11db7, no
     * initial or final inversion. `java.util.zip.CRC32` is reflected with a different polynomial, so every
     * Ogg reader rejects a file whose pages were stamped with it — this loop has to be written out.
     */
    fun checksum(bytes: ByteArray): Int {
        var crc = 0
        bytes.forEach { byte ->
            crc = crc xor ((byte.toInt() and 0xff) shl 24)
            repeat(8) {
                crc = if (crc < 0) (crc shl 1) xor POLYNOMIAL else crc shl 1
            }
        }
        return crc
    }

    fun littleEndian(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    fun remaining(buffer: ByteBuffer): ByteArray =
        ByteArray(buffer.remaining()).also { buffer.get(it) }

    fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }
}
