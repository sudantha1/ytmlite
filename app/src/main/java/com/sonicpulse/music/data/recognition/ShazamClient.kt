package com.sonicpulse.music.data.recognition

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

data class RecognizedTrack(
    val title: String,
    val artist: String,
    val album: String,
    val artworkUrl: String,
    val videoId: String
)

/** Looks a fingerprint up with Shazam's unauthenticated discovery endpoint, as Metrolist does. */
object ShazamClient {
    private val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

    /** Null means Shazam does not know the clip. */
    suspend fun recognize(signature: String, sampleMs: Long): RecognizedTrack? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis() / 1000
        // The endpoint expects a location; a fixed placeholder is sent, never the phone's.
        val body = JSONObject()
            .put("geolocation", JSONObject().put("altitude", 300).put("latitude", 45).put("longitude", 2))
            .put("signature", JSONObject().put("samplems", sampleMs).put("timestamp", now).put("uri", signature))
            .put("timestamp", now)
            .put("timezone", TimeZone.getDefault().id)
        val language = Locale.getDefault().language.ifBlank { "en" }
        val country = Locale.getDefault().country.ifBlank { "US" }
        val request = Request.Builder()
            .url(
                "https://amp.shazam.com/discovery/v5/$language/$country/android/-/tag/" +
                    "${UUID.randomUUID().toString().uppercase()}/${UUID.randomUUID()}" +
                    "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3&sharehub=true&video=v3"
            )
            .header("User-Agent", "Dalvik/2.1.0 (Linux; U; Android 13)")
            .header("Content-Language", "${language}_$country")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) throw IOException("Recognition service error (HTTP ${response.code})")
            parse(response.body.string())
        }
    }

    private fun parse(text: String): RecognizedTrack? {
        val track = JSONObject(text).optJSONObject("track") ?: return null
        val title = track.optString("title")
        if (title.isBlank()) return null
        var album = ""
        val sections = track.optJSONArray("sections")
        for (i in 0 until (sections?.length() ?: 0)) {
            val metadata = sections!!.optJSONObject(i)?.optJSONArray("metadata") ?: continue
            for (j in 0 until metadata.length()) {
                val item = metadata.optJSONObject(j) ?: continue
                if (item.optString("title") == "Album") album = item.optString("text")
            }
        }
        val videoId = Regex("""(?:youtu\.be/|[?&]v=)([A-Za-z0-9_-]{11})""")
            .find(track.optJSONObject("hub")?.toString().orEmpty().replace("\\/", "/"))
            ?.groupValues?.get(1).orEmpty()
        val images = track.optJSONObject("images")
        val art = images?.optString("coverarthq").orEmpty().ifBlank { images?.optString("coverart").orEmpty() }
        return RecognizedTrack(title, track.optString("subtitle"), album, art, videoId)
    }
}
