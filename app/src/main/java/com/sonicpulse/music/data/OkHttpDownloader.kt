package com.sonicpulse.music.data

import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

class OkHttpDownloader private constructor() : Downloader() {

    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBody: RequestBody? = when {
            dataToSend != null -> dataToSend.toRequestBody(null)
            httpMethod == "POST" || httpMethod == "PUT" -> ByteArray(0).toRequestBody(null)
            else -> null
        }

        val requestBuilder = okhttp3.Request.Builder()
            .method(httpMethod, requestBody)
            .url(url)
            .header("User-Agent", NetworkClient.USER_AGENT)

        for ((headerName, headerValues) in headers) {
            requestBuilder.removeHeader(headerName)
            for (headerValue in headerValues) {
                requestBuilder.addHeader(headerName, headerValue)
            }
        }

        NetworkClient.httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", url)
            }
            val bodyString = response.body?.string() ?: ""
            val latestUrl = response.request.url.toString()
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                bodyString,
                latestUrl
            )
        }
    }

    companion object {
        val instance: OkHttpDownloader by lazy { OkHttpDownloader() }
    }
}
