package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

class BiliHttpClient(private val authStorage: AuthStorage) {

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        const val REFERER = "https://www.bilibili.com/"
        const val LIVE_REFERER = "https://live.bilibili.com/"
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
