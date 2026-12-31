package com.bililitetv.network

import com.bililitetv.model.SkipSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

class SponsorBlockApi(baseClient: OkHttpClient = OkHttpClient()) {

    companion object {
        private const val MAX_CACHE_ENTRIES = 64
        private const val USER_AGENT = "BTV/5.14.0"
    }

    private val client = baseClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val cacheLock = Any()
    private val segmentCache = object : LinkedHashMap<String, List<SkipSegment>>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SkipSegment>>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    suspend fun fetchSkipSegments(bvid: String): List<SkipSegment> = withContext(Dispatchers.IO) {
        if (bvid.isBlank()) return@withContext emptyList()
        synchronized(cacheLock) {
            segmentCache[bvid]?.let { return@withContext it }
        }

        val url =
            "https://bsbsb.top/api/skipSegments?videoID=$bvid" +
                "&categories=%5B%22sponsor%22,%22selfpromo%22,%22intro%22,%22outro%22%5D"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        val fetched = runCatching {
            client.newCall(req).execute().use { resp ->
                if (resp.code == 404) return@use emptyList()
                if (!resp.isSuccessful) return@use null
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
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()

        if (fetched != null) {
            synchronized(cacheLock) {
                segmentCache[bvid] = fetched
            }
            fetched
        } else {
            emptyList()
        }
    }
}
