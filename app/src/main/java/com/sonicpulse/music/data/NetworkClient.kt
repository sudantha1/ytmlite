package com.sonicpulse.music.data

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object NetworkClient {

    @Volatile
    private var appCacheDir: File? = null

    fun init(context: Context) {
        appCacheDir = context.applicationContext.cacheDir
    }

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

    // Smart DoH fallback: System DNS -> Cloudflare 1.1.1.1 -> Google 8.8.8.8
    val smartDns: Dns = object : Dns {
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

    val sharedOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(smartDns)
            .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    val apiOkHttpClient: OkHttpClient by lazy {
        val cacheParent = appCacheDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        sharedOkHttpClient.newBuilder()
            .cache(Cache(File(cacheParent, "http_cache"), 25L * 1024L * 1024L))
            .build()
    }

    val directMediaHttpClient: OkHttpClient by lazy {
        sharedOkHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(DirectMediaRedirectInterceptor)
            .retryOnConnectionFailure(true)
            .build()
    }

    val sharedHttpEngine: HttpClientEngine by lazy {
        OkHttp.create { preconfigured = apiOkHttpClient }
    }

    val sharedJson: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    fun createKtorClient(): HttpClient = HttpClient(sharedHttpEngine) {
        install(ContentNegotiation) {
            json(sharedJson)
        }
        install(ContentEncoding) {
            gzip(0.9f)
            deflate(0.8f)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 30_000
        }
        expectSuccess = false
    }
}

internal object DirectMediaRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        repeat(6) {
            val url = request.url
            if (!isTrustedDirectMediaEndpoint(url)) {
                throw IOException("Direct media redirect is not a trusted HTTPS endpoint")
            }
            val response = chain.proceed(request)
            if (!response.isRedirect) return response
            val target = response.header("Location")?.let(url::resolve) ?: return response
            response.close()
            request = request.newBuilder().url(target).build()
        }
        throw IOException("Direct media exceeded the redirect limit")
    }
}

internal fun isTrustedDirectMediaEndpoint(url: HttpUrl): Boolean =
    url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
        (
            url.host == "googlevideo.com" || url.host.endsWith(".googlevideo.com") ||
                url.host == "youtube.com" || url.host.endsWith(".youtube.com")
        ) &&
        url.encodedPath == "/videoplayback"
