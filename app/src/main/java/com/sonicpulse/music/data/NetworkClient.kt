package com.sonicpulse.music.data

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.InetAddress
import java.net.URLDecoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object NetworkClient {

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val cloudflareDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://1.1.1.1/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("1.0.0.1")
            )
            .build()
    }

    private val googleDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://8.8.8.8/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("8.8.8.8"),
                InetAddress.getByName("8.8.4.4")
            )
            .build()
    }

    private val smartDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return try {
                Dns.SYSTEM.lookup(hostname)
            } catch (systemError: UnknownHostException) {
                try {
                    cloudflareDoh.lookup(hostname)
                } catch (_: Exception) {
                    try {
                        googleDoh.lookup(hostname)
                    } catch (_: Exception) {
                        throw systemError
                    }
                }
            }
        }
    }

    // Clean client with Smart DoH DNS — NO web cookies injected (used for ANDROID_VR, IOS, ExoPlayer, NewPipe)
    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(smartDns)
            .retryOnConnectionFailure(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // Alias kept for OkHttpDownloader (clean unauthenticated requests)
    val httpClient: OkHttpClient
        get() = baseClient

    private val ytmAuthInterceptor = Interceptor { chain ->
        val original = chain.request()
        val builder = original.newBuilder()

        if (original.header("User-Agent") == null) {
            builder.header("User-Agent", USER_AGENT)
        }

        val savedCookie = AccountPrefs.cookie
        if (savedCookie.isNotBlank() && original.header("Cookie") == null) {
            builder.header("Cookie", savedCookie)
            AccountPrefs.buildSapisidHashHeader("https://music.youtube.com")?.let { authHeader ->
                builder.header("Authorization", authHeader)
                builder.header("X-Origin", "https://music.youtube.com")
                builder.header("Origin", "https://music.youtube.com")
            }
        }

        val cleanVisitor = decodeVisitorData(AccountPrefs.visitorData)
        if (cleanVisitor.isNotBlank() && original.header("X-Goog-Visitor-Id") == null) {
            builder.header("X-Goog-Visitor-Id", cleanVisitor)
        }

        chain.proceed(builder.build())
    }

    // Dedicated authenticated client ONLY for music.youtube.com WEB_REMIX APIs (Home Feed / Library)
    val ytmAuthClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .addInterceptor(ytmAuthInterceptor)
            .build()
    }

    fun decodeVisitorData(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.contains("%")) {
            runCatching { URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
        } else {
            trimmed
        }
    }
}
