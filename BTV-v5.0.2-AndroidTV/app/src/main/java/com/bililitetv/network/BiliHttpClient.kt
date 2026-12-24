package com.bililitetv.network

import com.bililitetv.data.AuthStorage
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
    }

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(IpPreferenceDns(authStorage))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .addInterceptor { chain ->
            val original = chain.request()
            val builder = original.newBuilder()
                .header("User-Agent", USER_AGENT)
                .header("Referer", REFERER)
                .header("Origin", "https://www.bilibili.com")

            val cookie = authStorage.buildCookieHeader()
            if (cookie.isNotBlank()) {
                builder.header("Cookie", cookie)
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
