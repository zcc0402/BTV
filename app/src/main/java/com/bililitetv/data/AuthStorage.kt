package com.bililitetv.data

import android.content.Context
import android.content.SharedPreferences
import com.bililitetv.model.SavedAccount
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class AuthStorage(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("bililitetv_prefs", Context.MODE_PRIVATE)

    var sessdata: String
        get() = prefs.getString("sessdata", "").orEmpty()
        set(value) = prefs.edit().putString("sessdata", value).apply()

    var biliJct: String
        get() = prefs.getString("bili_jct", "").orEmpty()
        set(value) = prefs.edit().putString("bili_jct", value).apply()

    var dedeUserId: String
        get() = prefs.getString("dede_user_id", "").orEmpty()
        set(value) = prefs.edit().putString("dede_user_id", value).apply()

    var userName: String
        get() = prefs.getString("user_name", "").orEmpty()
        set(value) = prefs.edit().putString("user_name", value).apply()

    var buvid3: String
        get() {
            val existing = prefs.getString("buvid3", "").orEmpty()
            if (existing.isNotBlank()) return existing
            val generated = "${UUID.randomUUID().toString().uppercase()}infoc"
            prefs.edit().putString("buvid3", generated).apply()
            return generated
        }
        set(value) = prefs.edit().putString("buvid3", value).apply()

    var buvid4: String
        get() = prefs.getString("buvid4", "").orEmpty()
        set(value) = prefs.edit().putString("buvid4", value).apply()

    var sponsorBlockEnabled: Boolean
        get() = prefs.getBoolean("sponsor_block_enabled", true)
        set(value) = prefs.edit().putBoolean("sponsor_block_enabled", value).apply()

    var danmakuEnabled: Boolean
        get() = prefs.getBoolean("danmaku_enabled", true)
        set(value) = prefs.edit().putBoolean("danmaku_enabled", value).apply()

    var danmakuTextSizeSp: Float
        get() = prefs.getFloat("danmaku_size_sp", 20f)
        set(value) = prefs.edit().putFloat("danmaku_size_sp", value).apply()

    var danmakuAlpha: Float
        get() = prefs.getFloat("danmaku_alpha", 0.85f)
        set(value) = prefs.edit().putFloat("danmaku_alpha", value).apply()

    var danmakuAreaRatio: Float
        get() = prefs.getFloat("danmaku_area_ratio", 0.5f)
        set(value) = prefs.edit().putFloat("danmaku_area_ratio", value).apply()

    var preferredQn: Int
        get() = prefs.getInt("preferred_qn", 120) // 120=4K, 116=1080P60, 80=1080P, 64=720P
        set(value) = prefs.edit().putInt("preferred_qn", value).apply()

    // 7=AVC(H264), 12=HEVC(H265), 13=AV1
    var preferredCodecId: Int
        get() = prefs.getInt("preferred_codec_id", 12)
        set(value) = prefs.edit().putInt("preferred_codec_id", value).apply()


    var danmakuBlockKeywords: String
        get() = prefs.getString("danmaku_block_keywords", "").orEmpty()
        set(value) = prefs.edit().putString("danmaku_block_keywords", value).apply()

    var playerSidebarAlpha: Float
        get() = prefs.getFloat("player_sidebar_alpha", 0.90f)
        set(value) = prefs.edit().putFloat("player_sidebar_alpha", value).apply()

    fun getBlockedKeywordList(): List<String> =
        danmakuBlockKeywords.split(",", "，", "\n").map { it.trim() }.filter { it.isNotBlank() }


    var directPlayOnClick: Boolean
        get() = prefs.getBoolean("direct_play_on_click", true)
        set(value) = prefs.edit().putBoolean("direct_play_on_click", value).apply()

    var githubRepo: String
        get() = prefs.getString("github_repo", "zcc0402/BTV").orEmpty()
        set(value) = prefs.edit().putString("github_repo", value.trim()).apply()

    var preferDolbyAudio: Boolean
        get() = prefs.getBoolean("prefer_dolby_audio", true)
        set(value) = prefs.edit().putBoolean("prefer_dolby_audio", value).apply()

    var autoPlayRelated: Boolean
        get() = prefs.getBoolean("auto_play_related", true)
        set(value) = prefs.edit().putBoolean("auto_play_related", value).apply()


    var subtitleEnabled: Boolean
        get() = prefs.getBoolean("subtitle_enabled", true)
        set(value) = prefs.edit().putBoolean("subtitle_enabled", value).apply()

    // 0 = 连播下一集/相关, 1 = 单集循环, 2 = 播完暂停
    var playEndMode: Int
        get() = prefs.getInt("play_end_mode", if (autoPlayRelated) 0 else 2)
        set(value) {
            prefs.edit()
                .putInt("play_end_mode", value)
                .putBoolean("auto_play_related", value == 0)
                .apply()
        }

    // 0 = 原始比例, 1 = 铺满裁切, 2 = 拉伸填充
    var videoResizeMode: Int
        get() = prefs.getInt("video_resize_mode", 0)
        set(value) = prefs.edit().putInt("video_resize_mode", value).apply()

    var danmakuBlockColorful: Boolean
        get() = prefs.getBoolean("danmaku_block_colorful", false)
        set(value) = prefs.edit().putBoolean("danmaku_block_colorful", value).apply()

    var danmakuMergeRepeat: Boolean
        get() = prefs.getBoolean("danmaku_merge_repeat", true)
        set(value) = prefs.edit().putBoolean("danmaku_merge_repeat", value).apply()

    var danmakuCloudBlockEnabled: Boolean
        get() = prefs.getBoolean("danmaku_cloud_block_enabled", true)
        set(value) = prefs.edit().putBoolean("danmaku_cloud_block_enabled", value).apply()

    // 0 = 自动, 1 = IPv4 优先, 2 = 仅 IPv4
    var ipPreference: Int
        get() = prefs.getInt("ip_preference", 0)
        set(value) = prefs.edit().putInt("ip_preference", value).apply()

    fun playEndModeLabel(): String = when (playEndMode) {
        1 -> "单集循环"
        2 -> "播完暂停"
        else -> "自动连播下一集/推荐"
    }


    var skipIntroSec: Int
        get() = prefs.getInt("skip_intro_sec", 0)
        set(value) = prefs.edit().putInt("skip_intro_sec", value).apply()

    fun cycleSkipIntroSec(): Int {
        skipIntroSec = when (skipIntroSec) {
            0 -> 30
            30 -> 60
            60 -> 90
            90 -> 120
            else -> 0
        }
        return skipIntroSec
    }

    fun cyclePlayEndMode(): Int {
        playEndMode = (playEndMode + 1) % 3
        return playEndMode
    }

    fun ipPreferenceLabel(): String = when (ipPreference) {
        1 -> "IPv4 优先（推荐）"
        2 -> "仅 IPv4"
        else -> "自动（系统默认）"
    }

    fun cycleIpPreference(): Int {
        ipPreference = (ipPreference + 1) % 3
        return ipPreference
    }

    fun getSearchHistory(): List<String> {
        val raw = prefs.getString("search_history_json", "[]").orEmpty()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    fun addSearchHistory(keyword: String) {
        val clean = keyword.trim()
        if (clean.isBlank()) return
        val next = listOf(clean) + getSearchHistory().filterNot { it.equals(clean, ignoreCase = true) }
        val arr = JSONArray()
        next.take(12).forEach { arr.put(it) }
        prefs.edit().putString("search_history_json", arr.toString()).apply()
    }


    var recommendFreshIdx: Int
        get() = prefs.getInt("rcmd_fresh_idx", 0)
        set(value) = prefs.edit().putInt("rcmd_fresh_idx", value).apply()

    var recommendFreshIdx1h: Int
        get() = prefs.getInt("rcmd_fresh_idx_1h", 0)
        set(value) = prefs.edit().putInt("rcmd_fresh_idx_1h", value).apply()

    var recommendHourWindowMs: Long
        get() = prefs.getLong("rcmd_hour_window_ms", 0L)
        set(value) = prefs.edit().putLong("rcmd_hour_window_ms", value).apply()

    fun getDislikedBvids(): Set<String> =
        prefs.getStringSet("disliked_bvids", emptySet())?.toSet() ?: emptySet()

    fun addDislikedBvid(bvid: String) {
        val next = LinkedHashSet(getDislikedBvids())
        next.add(bvid)
        val trimmed = if (next.size > 300) next.drop(next.size - 300).toSet() else next
        prefs.edit().putStringSet("disliked_bvids", trimmed).apply()
    }

    fun getBlockedUpMids(): Set<Long> =
        prefs.getStringSet("blocked_up_mids", emptySet())
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet() ?: emptySet()

    fun addBlockedUp(mid: Long, name: String) {
        val next = HashSet(prefs.getStringSet("blocked_up_mids", emptySet()) ?: emptySet())
        next.add(mid.toString())
        prefs.edit().putStringSet("blocked_up_mids", next).apply()
    }

    fun clearNegativeFeedback() {
        prefs.edit()
            .remove("disliked_bvids")
            .remove("blocked_up_mids")
            .apply()
    }

    fun clearSearchHistory() {
        prefs.edit().remove("search_history_json").apply()
    }

    fun isLoggedIn(): Boolean = sessdata.isNotBlank() && dedeUserId.isNotBlank()

    fun clearLogin() {
        prefs.edit()
            .remove("sessdata")
            .remove("bili_jct")
            .remove("dede_user_id")
            .remove("user_name")
            .apply()
    }

    fun saveAccountToList(account: SavedAccount) {
        val current = getSavedAccounts().filterNot { it.uid == account.uid }.toMutableList()
        current.add(0, account)
        val arr = JSONArray()
        for (acc in current) {
            arr.put(
                JSONObject()
                    .put("uid", acc.uid)
                    .put("uname", acc.uname)
                    .put("sessdata", acc.sessdata)
                    .put("biliJct", acc.biliJct)
            )
        }
        prefs.edit().putString("saved_accounts_json", arr.toString()).apply()
    }

    fun getSavedAccounts(): List<SavedAccount> {
        val raw = prefs.getString("saved_accounts_json", "[]").orEmpty()
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<SavedAccount>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(
                    SavedAccount(
                        uid = o.optString("uid"),
                        uname = o.optString("uname"),
                        sessdata = o.optString("sessdata"),
                        biliJct = o.optString("biliJct")
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    fun switchAccount(account: SavedAccount) {
        sessdata = account.sessdata
        biliJct = account.biliJct
        dedeUserId = account.uid
        userName = account.uname
    }

    fun buildCookieHeader(): String {
        val parts = mutableListOf<String>()
        if (buvid3.isNotBlank()) parts.add("buvid3=$buvid3")
        if (buvid4.isNotBlank()) parts.add("buvid4=$buvid4")
        if (sessdata.isNotBlank()) parts.add("SESSDATA=$sessdata")
        if (biliJct.isNotBlank()) parts.add("bili_jct=$biliJct")
        if (dedeUserId.isNotBlank()) parts.add("DedeUserID=$dedeUserId")
        return parts.joinToString("; ")
    }

    fun preferredQualityLabel(): String = qnToLabel(preferredQn)

    fun preferredCodecLabel(): String = when (preferredCodecId) {
        12 -> "HEVC (H.265)"
        13 -> "AV1"
        else -> "AVC (H.264 兼容性最佳)"
    }

    fun cyclePreferredQuality(): Int {
        val next = when (preferredQn) {
            80 -> 116
            116 -> 120
            120 -> 125
            125 -> 126
            126 -> 64
            else -> 80
        }
        preferredQn = next
        return next
    }

    fun cyclePreferredCodec(): Int {
        val next = when (preferredCodecId) {
            7 -> 12
            12 -> 13
            else -> 7
        }
        preferredCodecId = next
        return next
    }

    companion object {
        fun qnToLabel(qn: Int): String = when (qn) {
            127 -> "8K"
            126 -> "杜比视界"
            125 -> "HDR"
            120 -> "4K"
            116 -> "1080P60"
            112 -> "1080P+"
            80 -> "1080P"
            64 -> "720P"
            32 -> "480P"
            else -> "流畅"
        }
    }
}
