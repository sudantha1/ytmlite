package com.sonicpulse.music.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * What a finished download should carry inside the file itself.
 *
 * A downloaded song leaves SonicPulse's hands and lands in the user's Music folder, where the Files app,
 * a car head unit, and three other players all read it without asking us anything. If the container has no
 * title, artist or picture, the file is an unnamed clip to every one of them — which is the entire
 * complaint about "the saved song looks wrong". So the tags are written into the bytes, per container, by
 * [WebmOpusExporter] and [M4aExporter], rather than only into MediaStore's index.
 */
data class AudioExportMetadata(
    val title: String,
    val artist: String,
    val album: String? = null,
    val albumArtist: String? = null,
    val year: String? = null,
    val artwork: AudioExportArtwork? = null
) {
    val isUsable: Boolean
        get() = title.isNotBlank() || artist.isNotBlank() || artwork != null
}

/** A picture ready to embed: the encoded bytes, their real mime type, and the pixel size both formats need. */
data class AudioExportArtwork(
    val bytes: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int
) {
    /** 13 for JPEG, 14 for PNG — the only two values the iTunes `covr` atom defines. */
    val covrFlag: Int
        get() = if (mimeType == "image/png") 14 else 13

    companion object {
        /**
         * Wraps whatever bytes the thumbnail request returned.
         *
         * YouTube serves both JPEG and WebP. JPEG and PNG go in as they are — re-encoding a JPEG to PNG
         * would triple the file size for nothing — but WebP is not a defined `covr` image type and most
         * desktop taggers ignore an Ogg picture block that names it, so that one case is decoded and
         * re-compressed to PNG. Returns null when the bytes are not a decodable image at all, because a
         * corrupt picture in the header is worse than no picture.
         */
        fun of(source: ByteArray?): AudioExportArtwork? {
            if (source == null || source.size < 16) return null
            val mime = sniff(source) ?: return null
            if (mime != "image/webp") {
                val bounds = boundsOf(source) ?: return null
                return AudioExportArtwork(source, mime, bounds.first, bounds.second)
            }
            return runCatching {
                val bitmap = BitmapFactory.decodeByteArray(source, 0, source.size) ?: return null
                var scaled = bitmap
                try {
                    scaled = scaleToFit(bitmap, MAX_ARTWORK_EDGE)
                    val out = ByteArrayOutputStream()
                    if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                    AudioExportArtwork(out.toByteArray(), "image/png", scaled.width, scaled.height)
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                    bitmap.recycle()
                }
            }.getOrNull()
        }

        private const val MAX_ARTWORK_EDGE = 544

        private fun sniff(bytes: ByteArray): String? = when {
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte() -> "image/jpeg"

            OggFormat.startsWith(bytes, PNG_MAGIC) -> "image/png"
            bytes.size >= 12 && OggFormat.startsWith(bytes, RIFF) && OggFormat.startsWith(bytes, WEBP) -> "image/webp"
            else -> null
        }

        private fun boundsOf(bytes: ByteArray): Pair<Int, Int>? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            return options.outWidth to options.outHeight
        }

        private fun scaleToFit(bitmap: Bitmap, edge: Int): Bitmap {
            val longest = maxOf(bitmap.width, bitmap.height)
            if (longest <= edge) return bitmap
            val ratio = edge.toFloat() / longest.toFloat()
            return Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        }

        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        private val RIFF = "RIFF".toByteArray(Charsets.ISO_8859_1)
        private val WEBP = "WEBP".toByteArray(Charsets.ISO_8859_1)
    }
}

/**
 * Turns downloaded bytes into a file that belongs in a music library.
 *
 * YouTube hands back `audio/webm` Opus and fragmented `audio/mp4` AAC. Neither is what a Music folder
 * wants: the media database refuses `audio/webm` outright, and a fragmented MP4 keeps its sample ranges in
 * boxes that no tagger can safely grow, so tagging it corrupts playback partway through the track.
 *
 * Rather than patch those containers, both are *remuxed* — decoded at the sample level and rewritten by
 * Android's own muxer into the same codec, unfragmented, with the metadata already in place. Nothing is
 * re-encoded, so quality and file size are untouched and it costs a pass over the bytes rather than a
 * codec session. A failure is fatal to the export, and the caller keeps the original bytes instead of
 * losing a completed transfer.
 */
object AudioExporter {

    /** The container a downloaded stream should become, or null when its bytes are already publishable. */
    fun export(
        source: File,
        mimeType: String?,
        metadata: AudioExportMetadata?
    ): Pair<File, String>? {
        val base = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val extension: String
        val storedMime: String
        val exporter: (File, File, AudioExportMetadata) -> Boolean
        when (base) {
            "audio/webm" -> {
                extension = "opus"
                storedMime = "audio/ogg"
                exporter = WebmOpusExporter::export
            }
            "audio/mp4", "audio/x-m4a", "audio/aac", "audio/mp4a-latm" -> {
                extension = "m4a"
                storedMime = "audio/mp4"
                exporter = M4aExporter::export
            }
            else -> return null
        }
        val target = File(source.parentFile, "${source.nameWithoutExtension}.$extension.tmp")
        return try {
            val meta = metadata ?: AudioExportMetadata("", "")
            check(exporter(source, target, meta) && target.length() > 0L) { "Audio export failed" }
            target to storedMime
        } catch (error: Throwable) {
            runCatching { target.delete() }
            throw error
        }
    }

    /** Extension for a container name, matching what [export] produces. */
    fun extensionFor(mimeType: String?): String = when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
        "audio/ogg", "audio/opus" -> ".opus"
        "audio/mp4", "audio/x-m4a" -> ".m4a"
        "audio/mpeg", "audio/mp3" -> ".mp3"
        "audio/webm" -> ".webm"
        "audio/flac" -> ".flac"
        else -> ".audio"
    }
}
