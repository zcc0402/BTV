package com.bililitetv.util

import com.bililitetv.model.SubtitleCue
import com.bililitetv.model.SubtitleTrack
import com.bililitetv.network.BiliHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Fetches and performs O(log N) binary-search lookup on Bilibili CC / AI JSON subtitles.
 */
class SubtitleManager(private val httpClient: BiliHttpClient) {

    @Volatile
    private var cues: List<SubtitleCue> = emptyList()

    var tracks: List<SubtitleTrack> = emptyList()
        private set

    var activeTrack: SubtitleTrack? = null
        private set

    fun reset(newTracks: List<SubtitleTrack>) {
        tracks = newTracks
        activeTrack = null
        cues = emptyList()
    }

    fun clearActiveTrack() {
        activeTrack = null
        cues = emptyList()
    }

    suspend fun selectTrack(track: SubtitleTrack): Boolean = withContext(Dispatchers.IO) {
        val url = if (track.url.startsWith("//")) "https:${track.url}" else track.url
        val loaded = runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use emptyList<SubtitleCue>()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("body")
                    ?: return@use emptyList()
                val list = ArrayList<SubtitleCue>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = o.optString("content").trim()
                    if (text.isNotEmpty()) {
                        list.add(SubtitleCue(o.optDouble("from", 0.0), o.optDouble("to", 0.0), text))
                    }
                }
                list.sortBy { it.fromSec }
                list
            }
        }.getOrDefault(emptyList())
        activeTrack = track
        cues = loaded
        loaded.isNotEmpty()
    }

    fun pickPreferredTrack(): SubtitleTrack? {
        return tracks.firstOrNull { it.lang.equals("zh-CN", ignoreCase = true) }
            ?: tracks.firstOrNull { it.lang.equals("zh-Hans", ignoreCase = true) }
            ?: tracks.firstOrNull { it.lang.startsWith("ai-zh", ignoreCase = true) }
            ?: tracks.firstOrNull()
    }

    fun cueAt(posSec: Double): String? {
        val list = cues
        if (list.isEmpty()) return null
        var low = 0
        var high = list.lastIndex
        var candidate = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (list[mid].fromSec <= posSec) {
                candidate = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (candidate < 0) return null
        val cue = list[candidate]
        return if (posSec <= cue.toSec) cue.content else null
    }
}
