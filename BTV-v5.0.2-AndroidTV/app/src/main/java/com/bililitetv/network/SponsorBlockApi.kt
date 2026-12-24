package com.bililitetv.network

import com.bililitetv.model.SkipSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

class SponsorBlockApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    suspend fun fetchSkipSegments(bvid: String): List<SkipSegment> = withContext(Dispatchers.IO) {
        val url =
            "https://bsbsb.top/api/skipSegments?videoID=$bvid" +
                "&categories=%5B%22sponsor%22,%22selfpromo%22,%22intro%22,%22outro%22%5D"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BTV/1.0.0")
            .get()
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = JSONArray(resp.body?.string().orEmpty())
                val list = mutableListOf<SkipSegment>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val seg = obj.optJSONArray("segment") ?: continue
                    if (seg.length() < 2) continue
                    val start = seg.optDouble(0, -1.0)
                    val end = seg.optDouble(1, -1.0)
                    val category = obj.optString("category", "sponsor")
                    if (start >= 0.0 && end > start) {
                        list.add(SkipSegment(start, end, category))
                    }
                }
                list.sortedBy { it.startSec }
            }
        }.getOrDefault(emptyList())
    }
}
