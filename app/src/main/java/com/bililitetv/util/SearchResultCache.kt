package com.bililitetv.util

import com.bililitetv.model.VideoItem

/**
 * Short-lived in-memory LRU cache for search results (keyed by keyword + type + sort)
 * and live autocomplete suggestions so switching search categories/sorts or hitting
 * Backspace on the TV keypad responds in 0ms without redundant network round-trips.
 */
object SearchResultCache {

    const val DEFAULT_TTL_MS = 180_000L
    private const val MAX_RESULT_ENTRIES = 16
    private const val MAX_SUGGEST_ENTRIES = 32
const val HOT_WORDS_TTL_MS = 600_000L
private var hotWordsCache: List<String> = emptyList()
private var hotWordsSavedAtMs: Long = 0L

    data class CachedSearchPage(
        val items: List<VideoItem>,
        val hasMore: Boolean
    )

    private data class ResultEntry(
        val savedAtMs: Long,
        val page: CachedSearchPage
    )

    private data class SuggestEntry(
        val savedAtMs: Long,
        val words: List<String>
    )

    private val resultCache = object : LinkedHashMap<String, ResultEntry>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResultEntry>?): Boolean =
            size > MAX_RESULT_ENTRIES
    }

    private val suggestCache = object : LinkedHashMap<String, SuggestEntry>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SuggestEntry>?): Boolean =
            size > MAX_SUGGEST_ENTRIES
    }

    private fun resultKey(keyword: String, type: String, order: String): String =
        "${keyword.trim().lowercase()}|${type.trim().lowercase()}|${order.trim().lowercase()}"

    private fun suggestKey(term: String): String = term.trim().lowercase()

    @Synchronized
    fun getResults(
        keyword: String,
        type: String,
        order: String,
        nowMs: Long = System.currentTimeMillis()
    ): CachedSearchPage? {
        if (keyword.isBlank()) return null
        val key = resultKey(keyword, type, order)
        val entry = resultCache[key] ?: return null
        if (nowMs < entry.savedAtMs || nowMs - entry.savedAtMs > DEFAULT_TTL_MS) {
            resultCache.remove(key)
            return null
        }
        return entry.page
    }

    @Synchronized
    fun putResults(
        keyword: String,
        type: String,
        order: String,
        items: List<VideoItem>,
        hasMore: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (keyword.isBlank() || items.isEmpty()) return
        resultCache[resultKey(keyword, type, order)] = ResultEntry(
            savedAtMs = nowMs,
            page = CachedSearchPage(items = items.toList(), hasMore = hasMore)
        )
    }

    @Synchronized
    fun getSuggestions(term: String, nowMs: Long = System.currentTimeMillis()): List<String>? {
        if (term.isBlank()) return null
        val key = suggestKey(term)
        val entry = suggestCache[key] ?: return null
        if (nowMs < entry.savedAtMs || nowMs - entry.savedAtMs > DEFAULT_TTL_MS) {
            suggestCache.remove(key)
            return null
        }
        return entry.words
    }

    @Synchronized
    fun putSuggestions(term: String, words: List<String>, nowMs: Long = System.currentTimeMillis()) {
        if (term.isBlank()) return
        suggestCache[suggestKey(term)] = SuggestEntry(savedAtMs = nowMs, words = words.toList())
    }

@Synchronized
fun getHotWords(nowMs: Long = System.currentTimeMillis()): List<String>? {
    if (hotWordsCache.isEmpty() || hotWordsSavedAtMs <= 0L) return null
    if (nowMs < hotWordsSavedAtMs || nowMs - hotWordsSavedAtMs > HOT_WORDS_TTL_MS) {
        hotWordsCache = emptyList()
        hotWordsSavedAtMs = 0L
        return null
    }
    return hotWordsCache
}

@Synchronized
fun putHotWords(words: List<String>, nowMs: Long = System.currentTimeMillis()) {
    if (words.isEmpty()) return
    hotWordsCache = words.toList()
    hotWordsSavedAtMs = nowMs
}

    @Synchronized
    fun clear() {
        resultCache.clear()
        suggestCache.clear()
hotWordsCache = emptyList()
hotWordsSavedAtMs = 0L
    }
}
