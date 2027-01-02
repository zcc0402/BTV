package com.bililitetv.util

import com.bililitetv.model.SubtitleCue
import com.bililitetv.model.SubtitleTrack
import com.bililitetv.network.BiliHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Fetches and performs O(log N) binary-search lookup on Bilibili CC / AI JSON subtitles.
 */
class SubtitleManager(private val httpClient: BiliHttpClient) {

    @Volatile
    private var cues: List<SubtitleCue> = emptyList()

    @Volatile
    private var maxCueDurationSec: Double = 0.0

    private val selectionSeq = AtomicLong(0L)

    private val cacheLock = Any()
    private val trackCueCache = object : LinkedHashMap<String, List<SubtitleCue>>(MAX_CACHED_TRACKS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SubtitleCue>>?): Boolean =
            size > MAX_CACHED_TRACKS
    }

    var tracks: List<SubtitleTrack> = emptyList()
        private set

    @Volatile
    var activeTrack: SubtitleTrack? = null
        private set

    fun reset(newTracks: List<SubtitleTrack>) {
        selectionSeq.incrementAndGet()
        tracks = newTracks.filter { it.url.isNotBlank() }
        activeTrack = null
        cues = emptyList()
        maxCueDurationSec = 0.0
    }

    fun clearActiveTrack() {
        selectionSeq.incrementAndGet()
        activeTrack = null
        cues = emptyList()
        maxCueDurationSec = 0.0
    }

    suspend fun selectTrack(track: SubtitleTrack): Boolean = withContext(Dispatchers.IO) {
        val reqSeq = selectionSeq.incrementAndGet()
        val raw = track.url.trim()
        val url = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://") -> "https://${raw.removePrefix("http://")}"
            else -> raw
        }
        if (!url.startsWith("https://", ignoreCase = true)) return@withContext false

        val cached = synchronized(cacheLock) { trackCueCache[url] }
        val loaded = cached ?: try {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use emptyList<SubtitleCue>()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("body")
                    ?: return@use emptyList()
                val list = ArrayList<SubtitleCue>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = o.optString("content").trim()
                    val fromSec = o.optDouble("from", 0.0)
                    val toSec = o.optDouble("to", 0.0)
                    if (text.isNotEmpty() && toSec >= fromSec) {
                        list.add(SubtitleCue(fromSec, toSec, text))
                    }
                }
                list.sortBy { it.fromSec }
                list
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }

        if (cached == null && loaded.isNotEmpty()) {
            synchronized(cacheLock) {
                trackCueCache[url] = loaded
            }
        }

        // Ignore stale responses if user switched tracks or reset while fetching.
        if (reqSeq != selectionSeq.get()) return@withContext false
        if (loaded.isEmpty()) return@withContext false

        activeTrack = track
        maxCueDurationSec = loaded.maxOfOrNull { (it.toSec - it.fromSec).coerceAtLeast(0.0) } ?: 0.0
        cues = loaded
        true
    }

    fun pickPreferredTrack(mode: Int = 0, videoTitle: String = ""): SubtitleTrack? {
        if (tracks.isEmpty() || mode == 3) return null
        val humanTracks = tracks.filterNot { it.lang.startsWith("ai-", ignoreCase = true) }
        val humanZh = humanTracks.firstOrNull {
            it.lang.startsWith("zh", ignoreCase = true) || it.langDoc.contains("中文")
        }
        val aiZh = tracks.firstOrNull { it.lang.startsWith("ai-zh", ignoreCase = true) }
        val hasForeignAi = tracks.any {
            it.lang.startsWith("ai-", ignoreCase = true) && !it.lang.startsWith("ai-zh", ignoreCase = true)
        }
        val titleLooksForeign = videoTitle.isNotBlank() && videoTitle.none { it in '一'..'鿿' }

        return when (mode) {
            // 0: Smart mode — always prefer human CC; auto-enable AI zh only for foreign videos
            0 -> humanZh ?: humanTracks.firstOrNull() ?: if (hasForeignAi || titleLooksForeign) aiZh else null
            // 1: Always auto-enable (including AI zh)
            1 -> humanZh ?: aiZh ?: humanTracks.firstOrNull() ?: tracks.firstOrNull()
            // 2: Human CC only
            2 -> humanZh ?: humanTracks.firstOrNull()
            else -> null
        }
    }

    fun cueAt(posSec: Double): String? = resolveCueAt(cues, posSec, maxCueDurationSec)

    companion object {
        internal const val MAX_CACHED_TRACKS = 8

        fun resolveCueAt(list: List<SubtitleCue>, posSec: Double, maxDurationSec: Double = Double.POSITIVE_INFINITY): String? {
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
            var firstHit: String? = null
            var multiHits: ArrayList<String>? = null
            var idx = candidate
            while (idx >= 0) {
                val cue = list[idx]
                if (posSec - cue.fromSec > maxDurationSec) break
                if (posSec <= cue.toSec) {
                    if (firstHit == null) {
                        firstHit = cue.content
                    } else {
                        val hits = multiHits ?: ArrayList<String>(3).also {
                            it.add(firstHit)
                            multiHits = it
                        }
                        hits.add(cue.content)
                    }
                }
                idx--
            }
            val hits = multiHits ?: return firstHit
            hits.reverse()
            return hits.joinToString("\n")
        }
    }
}
