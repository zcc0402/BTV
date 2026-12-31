package com.bililitetv.network

import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.locks.ReentrantLock

class WbiSigner(private val httpClient: BiliHttpClient) {

    companion object {
        private val WBI_FILTER_REGEX = Regex("[!'()*]")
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

    private val refreshLock = ReentrantLock()

    private fun getMixinKey(): String {
        val now = System.currentTimeMillis()
        val fast = cachedMixinKey
        if (!fast.isNullOrBlank() && fast.length == 32 && (now - cachedAtMs) < 6 * 60 * 60 * 1000L) {
            return fast
        }

        refreshLock.lock()
        try {
            val recheckNow = System.currentTimeMillis()
            val existing = cachedMixinKey
            if (!existing.isNullOrBlank() && existing.length == 32 && (recheckNow - cachedAtMs) < 6 * 60 * 60 * 1000L) {
                return existing
            }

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
                    return mixin
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                if (!existing.isNullOrBlank() && existing.length == 32) {
                    return existing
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
            sorted[k] = v.replace(WBI_FILTER_REGEX, "")
        }
        sorted["wts"] = (System.currentTimeMillis() / 1000L).toString()

        val query = sorted.entries.joinToString("&") { (k, v) ->
            "${encodeUri(k)}=${encodeUri(v)}"
        }
        val wRid = md5Hex(query + mixinKey)
        return "$query&w_rid=$wRid"
    }

    private fun encodeUri(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
