package com.bililitetv.network

import android.util.Log
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Optional persistent store for WBI mixinKey so returning cold starts reuse a valid
 * same-day key in 0ms instead of blocking on a serial /x/web-interface/nav round-trip.
 */
interface WbiKeyStore {
    fun loadWbiKey(): Pair<String, Long>?
    fun saveWbiKey(mixinKey: String, cachedAtMs: Long)
    fun clearWbiKey()
}

class WbiSigner(
    private val httpClient: BiliHttpClient,
    private val keyStore: WbiKeyStore? = null
) {

    companion object {
        private val md5Local = ThreadLocal.withInitial { MessageDigest.getInstance("MD5") }
        const val KEY_TTL_MS = 6L * 60L * 60L * 1000L
        private const val CST_OFFSET_MS = 8L * 60L * 60L * 1000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        
        /**
         * Bilibili rotates WBI keys daily at 00:00 CST (UTC+8). Reuse a cached key only when
         * it is 32 chars, within [KEY_TTL_MS], and was fetched on the same UTC+8 calendar day.
         */
        fun isFreshKey(key: String?, cachedAtMs: Long, nowMs: Long): Boolean {
            if (key.isNullOrBlank() || key.length != 32 || cachedAtMs <= 0L) return false
            val age = nowMs - cachedAtMs
            if (age < 0L || age >= KEY_TTL_MS) return false
            return (cachedAtMs + CST_OFFSET_MS) / DAY_MS == (nowMs + CST_OFFSET_MS) / DAY_MS
        }

        /** Bilibili error codes that may indicate a stale/rotated WBI signature key. */
        fun isWbiRetryableCode(code: Int): Boolean = code == -403 || code == -400 || code == -352

        internal fun stripWbiChars(value: String): String {
            var sb: StringBuilder? = null
            for (i in value.indices) {
                val c = value[i]
                if (c == '!' || c == '\'' || c == '(' || c == ')' || c == '*') {
                    if (sb == null) {
                        sb = StringBuilder(value.length - 1)
                        sb.append(value, 0, i)
                    }
                } else {
                    sb?.append(c)
                }
            }
            return sb?.toString() ?: value
        }

        internal fun encodeUri(value: String): String {
            for (i in value.indices) {
                val c = value[i]
                val unreserved = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') ||
                    c == '-' || c == '.' || c == '_' || c == '~'
                if (!unreserved) {
                    return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
                }
            }
            return value
        }
    }

    private val mixinKeyEncTab = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    @Volatile
    private var cachedMixinKey: String? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    @Volatile
    private var loggedFirstKeyPerf: Boolean = false

    private val refreshLock = ReentrantLock()

    private fun logFirstKeyPerf(source: String, elapsedMs: Long) {
        if (loggedFirstKeyPerf) return
        loggedFirstKeyPerf = true
        runCatching {
            Log.i("BTV_PERF", "wbi_key_ms=$elapsedMs source=$source")
        }
    }

    fun invalidate() {
        refreshLock.lock()
        try {
            cachedMixinKey = null
            cachedAtMs = 0L
            runCatching { keyStore?.clearWbiKey() }
        } finally {
            refreshLock.unlock()
        }
    }
    fun prewarm() {
        runCatching { getMixinKey() }
    }
    
    private fun getMixinKey(): String {
        val now = System.currentTimeMillis()
        val fast = cachedMixinKey
        if (isFreshKey(fast, cachedAtMs, now)) {
            return fast!!
        }

        refreshLock.lock()
        try {
            val recheckNow = System.currentTimeMillis()
            val existing = cachedMixinKey
            if (isFreshKey(existing, cachedAtMs, recheckNow)) {
                return existing!!
            }

            // Fast disk-cache hydration on returning cold starts (0ms instead of /nav RTT).
            val persisted = runCatching { keyStore?.loadWbiKey() }.getOrNull()
            if (persisted != null && isFreshKey(persisted.first, persisted.second, recheckNow)) {
                cachedMixinKey = persisted.first
                cachedAtMs = persisted.second
                logFirstKeyPerf("disk", 0L)
                return persisted.first
            }

            val fetchStartMs = System.currentTimeMillis()
            try {
                httpClient.get("https://api.bilibili.com/x/web-interface/nav").use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("WBI /nav HTTP ${resp.code}")
                    }
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val wbiImg = root.optJSONObject("data")?.optJSONObject("wbi_img")
                        ?: throw IllegalStateException("Missing wbi_img in /nav")
                    val imgKey = extractKey(wbiImg.optString("img_url"))
                    val subKey = extractKey(wbiImg.optString("sub_url"))
                    val raw = imgKey + subKey
                    if (raw.length < 64) {
                        throw IllegalStateException("Incomplete WBI keys (len=${raw.length})")
                    }

                    val sb = StringBuilder(32)
                    for (i in 0 until 32) {
                        val idx = mixinKeyEncTab[i]
                        if (idx < raw.length) sb.append(raw[idx])
                    }
                    val mixin = sb.toString()
                    if (mixin.length != 32) {
                        throw IllegalStateException("Invalid WBI mixinKey length=${mixin.length}")
                    }
                    cachedMixinKey = mixin
                    cachedAtMs = recheckNow
                    runCatching { keyStore?.saveWbiKey(mixin, recheckNow) }
                    logFirstKeyPerf("network", (System.currentTimeMillis() - fetchStartMs).coerceAtLeast(0L))
                    return mixin
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                if (!existing.isNullOrBlank() && existing.length == 32) {
                    return existing
                }
                if (persisted != null && persisted.first.length == 32) {
                    return persisted.first
                }
                throw t
            }
        } finally {
            refreshLock.unlock()
        }
    }

    private fun extractKey(url: String): String =
        url.substringAfterLast('/').substringBefore('.')

    fun signParams(params: Map<String, String>): String {
        val mixinKey = getMixinKey()
        val sorted = TreeMap<String, String>()
        for ((k, v) in params) {
            sorted[k] = stripWbiChars(v)
        }
        sorted["wts"] = (System.currentTimeMillis() / 1000L).toString()

        val sb = StringBuilder(params.size * 24 + 48)
        var first = true
        for ((k, v) in sorted) {
            if (!first) sb.append('&')
            first = false
            sb.append(encodeUri(k)).append('=').append(encodeUri(v))
        }
        val query = sb.toString()
        val wRid = md5Hex(query + mixinKey)
        return "$query&w_rid=$wRid"
    }

    private fun md5Hex(input: String): String {
        val md = md5Local.get()!!
        md.reset()
        val digest = md.digest(input.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
