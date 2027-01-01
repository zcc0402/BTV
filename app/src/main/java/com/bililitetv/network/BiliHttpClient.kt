package com.bililitetv.network

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.bililitetv.data.AuthStorage
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class BiliHttpClient(private val authStorage: AuthStorage) {

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        const val REFERER = "https://www.bilibili.com/"
        const val LIVE_REFERER = "https://live.bilibili.com/"
        internal const val PREWARM_HOST_COOLDOWN_MS = 45_000L

        internal fun shouldPrewarmMediaHost(
            host: String,
            nowMs: Long,
            lastWarmedMs: Long?,
            cooldownMs: Long = PREWARM_HOST_COOLDOWN_MS
        ): Boolean {
            if (host.isBlank()) return false
            if (lastWarmedMs == null) return true
            return nowMs < lastWarmedMs || (nowMs - lastWarmedMs) >= cooldownMs
        } 
        internal fun collectDistinctPrewarmUrls(videoUrl: String?, audioUrl: String?): List<String> {
            val result = ArrayList<String>(2)
            val seenHosts = HashSet<String>(2)
            for (raw in listOf(videoUrl, audioUrl)) {
                val trimmed = raw?.trim().orEmpty()
if (trimmed.isEmpty()) continue
val host = trimmed.toHttpUrlOrNull()?.host?.lowercase() ?: continue
                if (seenHosts.add(host)) {
                    result.add(trimmed)
                }
            }
            return result
        }
        
    }

    /**
     * Shared base OkHttpClient providing a high-concurrency Dispatcher and ConnectionPool
     * across API calls, Coil image loading, SponsorBlock, and OTA updates.
     */
    val sharedBaseClient: OkHttpClient = OkHttpClient.Builder()
        .dns(IpPreferenceDns(authStorage))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 20
            }
        )
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * Dedicated HTTP/2 media streaming client for ExoPlayer (VOD DASH + Live HLS/FLV).
     * Inherits IpPreferenceDns (IPv4/IPv6 setting) and maintains a warm connection pool
     * without leaking Bilibili auth cookies to third-party CDN hosts.
     */
    val mediaHttpClient: OkHttpClient = sharedBaseClient.newBuilder()
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val prewarmedHosts = ConcurrentHashMap<String, Long>()

    @OptIn(UnstableApi::class)
    fun createMediaDataSourceFactory(referer: String = REFERER): DataSource.Factory {
        return OkHttpDataSource.Factory(mediaHttpClient)
            .setUserAgent(USER_AGENT)
            .setDefaultRequestProperties(
                mapOf(
                    "Referer" to referer,
                    "User-Agent" to USER_AGENT
                )
            )
    }

    /**
     * Fires a non-blocking 1-byte Range probe to warm DNS + TCP + TLS/HTTP2 in mediaHttpClient's
     * connection pool right after stream URL prefetching, eliminating cold CDN handshake lag on play.
     */
    fun prewarmMediaConnection(streamUrl: String, referer: String = REFERER) {
        val httpUrl = streamUrl.trim().toHttpUrlOrNull() ?: return
        val host = httpUrl.host.lowercase()
        val now = System.currentTimeMillis()
        if (!shouldPrewarmMediaHost(host, now, prewarmedHosts[host])) return
        if (prewarmedHosts.size >= 32) {
            prewarmedHosts.clear()
        }
        prewarmedHosts[host] = now
        val req = Request.Builder()
            .url(httpUrl)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Range", "bytes=0-0")
            .get()
            .build()
        mediaHttpClient.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) {
                runCatching { response.close() }
            }
        })
    }

    fun prewarmStreamConnections(videoUrl: String?, audioUrl: String?, referer: String = REFERER) {
        collectDistinctPrewarmUrls(videoUrl, audioUrl).forEach { url ->
            prewarmMediaConnection(url, referer)
        }
    }
    
    val okHttpClient: OkHttpClient = sharedBaseClient.newBuilder()
        .addInterceptor { chain ->
            val original = chain.request()
            val host = original.url.host.lowercase()
            val isBiliHost = host == "bilibili.com" || host.endsWith(".bilibili.com")
            val isLiveHost = host == "live.bilibili.com" || host.endsWith(".live.bilibili.com")
            val builder = original.newBuilder()
                .header("User-Agent", USER_AGENT)

            if (isBiliHost) {
                val referer = if (isLiveHost) LIVE_REFERER else REFERER
                val origin = if (isLiveHost) "https://live.bilibili.com" else "https://www.bilibili.com"
                builder
                    .header("Referer", referer)
                    .header("Origin", origin)
                val cookie = authStorage.buildCookieHeader()
                if (cookie.isNotBlank()) {
                    builder.header("Cookie", cookie)
                }
            }
            chain.proceed(builder.build())
        }
        .build()

    fun get(url: String): Response {
        val req = Request.Builder().url(url).get().build()
        return okHttpClient.newCall(req).execute()
    }

    fun postForm(url: String, formFields: Map<String, String>): Response {
        val bodyBuilder = FormBody.Builder()
        for ((k, v) in formFields) {
            bodyBuilder.add(k, v)
        }
        val req = Request.Builder().url(url).post(bodyBuilder.build()).build()
        return okHttpClient.newCall(req).execute()
    }
}
