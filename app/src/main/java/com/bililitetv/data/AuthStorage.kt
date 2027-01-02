package com.bililitetv.data

import android.content.Context
import android.content.SharedPreferences
import com.bililitetv.model.SavedAccount
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class AuthStorage(context: Context) : com.bililitetv.network.WbiKeyStore {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("bililitetv_prefs", Context.MODE_PRIVATE)

    @Volatile
    private var cachedCookieHeader: String? = null
    @Volatile
    private var cachedIpPref: Int? = null
    @Volatile
    private var cachedBlockedDmKeys: Set<String>? = null
    @Volatile
    private var cachedBlockedKeywords: List<String>? = null
    @Volatile
    private var cachedBlockedTitleKeywords: List<String>? = null

    var sessdata: String
        get() = prefs.getString("sessdata", "").orEmpty()
        set(value) {
            prefs.edit().putString("sessdata", value).apply()
            cachedCookieHeader = null
        }

    var biliJct: String
        get() = prefs.getString("bili_jct", "").orEmpty()
        set(value) {
            prefs.edit().putString("bili_jct", value).apply()
            cachedCookieHeader = null
        }

    var dedeUserId: String
        get() = prefs.getString("dede_user_id", "").orEmpty()
        set(value) {
            prefs.edit().putString("dede_user_id", value).apply()
            cachedCookieHeader = null
        }

    var userName: String
        get() = prefs.getString("user_name", "").orEmpty()
        set(value) = prefs.edit().putString("user_name", value).apply()

    var userFace: String
        get() = prefs.getString("user_face", "").orEmpty()
        set(value) = prefs.edit().putString("user_face", value).apply()

    var userIsVip: Boolean
        get() = prefs.getBoolean("user_is_vip", false)
        set(value) = prefs.edit().putBoolean("user_is_vip", value).apply()

    var buvid3: String
        get() {
            val existing = prefs.getString("buvid3", "").orEmpty()
            if (existing.isNotBlank()) return existing
            val generated = "${UUID.randomUUID().toString().uppercase()}infoc"
            prefs.edit().putString("buvid3", generated).apply()
            cachedCookieHeader = null
            return generated
        }
        set(value) {
            prefs.edit().putString("buvid3", value).apply()
            cachedCookieHeader = null
        }

    var buvid4: String
        get() = prefs.getString("buvid4", "").orEmpty()
        set(value) {
            prefs.edit().putString("buvid4", value).apply()
            cachedCookieHeader = null
        }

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
        set(value) {
            prefs.edit().putString("danmaku_block_keywords", value).apply()
            cachedBlockedKeywords = null
        }

    var playerSidebarAlpha: Float
        get() = prefs.getFloat("player_sidebar_alpha", 0.90f)
        set(value) = prefs.edit().putFloat("player_sidebar_alpha", value).apply()

    fun getBlockedKeywordList(): List<String> {
        cachedBlockedKeywords?.let { return it }
        val raw = danmakuBlockKeywords
        val parsed = if (raw.isBlank()) {
            emptyList()
        } else {
            raw.split(",", "，", "\n").map { it.trim() }.filter { it.isNotBlank() }
        }
        cachedBlockedKeywords = parsed
        return parsed
    }

    fun addBlockedKeyword(kw: String) {
        val clean = kw.trim()
        if (clean.isEmpty()) return
        val cur = getBlockedKeywordList().toMutableList()
        if (cur.none { it.equals(clean, ignoreCase = true) }) {
            cur.add(clean)
            danmakuBlockKeywords = cur.joinToString(",")
        }
    }

    // 0 = 关闭, 1 = 标准(6秒去重+防重复字符), 2 = 强力(12秒去重+拦截抽奖/打卡+限流3条/秒)
    var liveAntiSpamMode: Int
        get() = prefs.getInt("live_anti_spam_mode", 1).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("live_anti_spam_mode", value.coerceIn(0, 2)).apply()

    fun liveAntiSpamModeLabel(): String = when (liveAntiSpamMode) {
        0 -> "关闭"
        2 -> "强力（去重+防抽奖+限流）"
        else -> "标准（防刷屏复读）"
    }

    fun getBlockedLiveDanmakuUsers(): List<Pair<String, String>> {
        val raw = prefs.getString("blocked_live_dm_users_json", "[]").orEmpty()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<Pair<String, String>>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("k").trim()
                val name = o.optString("n").trim().ifBlank { key }
                if (key.isNotEmpty()) out.add(key to name)
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun getBlockedLiveDanmakuKeySet(): Set<String> {
        cachedBlockedDmKeys?.let { return it }
        val keys = getBlockedLiveDanmakuUsers().mapTo(HashSet()) { it.first }
        cachedBlockedDmKeys = keys
        return keys
    }

    fun isLiveDanmakuUserBlocked(uid: Long, uname: String): Boolean {
        val keys = getBlockedLiveDanmakuKeySet()
        if (keys.isEmpty()) return false
        if (uid > 0L && "uid:$uid" in keys) return true
        val normName = uname.trim().lowercase()
        if (normName.isNotEmpty() && "name:$normName" in keys) return true
        return false
    }

    fun blockLiveDanmakuUser(uid: Long, uname: String): Boolean {
        val cleanName = uname.trim()
        val key = when {
            uid > 0L -> "uid:$uid"
            cleanName.isNotEmpty() -> "name:${cleanName.lowercase()}"
            else -> return false
        }
        val displayName = cleanName.ifBlank { "UID $uid" }
        val cur = getBlockedLiveDanmakuUsers().filterNot { it.first == key }.toMutableList()
        cur.add(0, key to displayName)
        val trimmed = if (cur.size > 500) cur.subList(0, 500) else cur
        val arr = JSONArray()
        for ((k, n) in trimmed) {
            arr.put(JSONObject().put("k", k).put("n", n))
        }
        prefs.edit().putString("blocked_live_dm_users_json", arr.toString()).apply()
        cachedBlockedDmKeys = null
        return true
    }

    fun unblockLiveDanmakuUser(key: String) {
        val cur = getBlockedLiveDanmakuUsers().filterNot { it.first == key }
        val arr = JSONArray()
        for ((k, n) in cur) {
            arr.put(JSONObject().put("k", k).put("n", n))
        }
        prefs.edit().putString("blocked_live_dm_users_json", arr.toString()).apply()
        cachedBlockedDmKeys = null
    }


    var directPlayOnClick: Boolean
        get() = prefs.getBoolean("direct_play_on_click", true)
        set(value) = prefs.edit().putBoolean("direct_play_on_click", value).apply()

    var githubRepo: String
        get() = prefs.getString("github_repo", "zcc0402/BTV").orEmpty()
        set(value) = prefs.edit().putString("github_repo", value.trim()).apply()

    var autoCheckUpdateEnabled: Boolean
        get() = prefs.getBoolean("auto_check_update_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_check_update_enabled", value).apply()

    var skippedUpdateVersion: String
        get() = prefs.getString("skipped_update_version", "").orEmpty()
        set(value) = prefs.edit().putString("skipped_update_version", value.trim()).apply()

    var preferDolbyAudio: Boolean
        get() = prefs.getBoolean("prefer_dolby_audio", true)
        set(value) = prefs.edit().putBoolean("prefer_dolby_audio", value).apply()

    var autoPlayRelated: Boolean
        get() = prefs.getBoolean("auto_play_related", true)
        set(value) = prefs.edit().putBoolean("auto_play_related", value).apply()


    var subtitleEnabled: Boolean
        get() = prefs.getBoolean("subtitle_enabled", false)
        set(value) = prefs.edit().putBoolean("subtitle_enabled", value).apply()

    // 0 = 智能开启(人工CC优先, 外语自动开AI中字, 普通中文不叠AI字), 1 = 总是开启(含AI), 2 = 仅人工CC, 3 = 默认关闭
    var subtitleAutoMode: Int
        get() = prefs.getInt("subtitle_auto_mode", if (subtitleEnabled) 0 else 3)
        set(value) {
            prefs.edit()
                .putInt("subtitle_auto_mode", value)
                .putBoolean("subtitle_enabled", value != 3)
                .apply()
        }

    fun subtitleAutoModeLabel(): String = when (subtitleAutoMode) {
        0 -> "智能（人工CC优先 · 外语自动开AI）"
        1 -> "总是自动开启（含 AI 字幕）"
        2 -> "仅开启人工 CC 字幕"
        else -> "默认关闭"
    }

    fun cycleSubtitleAutoMode(): Int {
        subtitleAutoMode = (subtitleAutoMode + 1) % 4
        return subtitleAutoMode
    }

    var rememberPlaybackSpeed: Boolean
        get() = prefs.getBoolean("remember_playback_speed", false)
        set(value) = prefs.edit().putBoolean("remember_playback_speed", value).apply()

    var lastPlaybackSpeed: Float
        get() = prefs.getFloat("last_playback_speed", 1.0f)
        set(value) = prefs.edit().putFloat("last_playback_speed", value).apply()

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

    // 0.7f=慢, 1.0f=正常, 1.3f=快, 1.6f=极速
    var danmakuSpeedFactor: Float
        get() = prefs.getFloat("danmaku_speed_factor", 1.0f)
        set(value) = prefs.edit().putFloat("danmaku_speed_factor", value).apply()

    // 15=稀疏, 30=适中, 45=标准, 80=密集
    var danmakuMaxCount: Int
        get() = prefs.getInt("danmaku_max_count", 45)
        set(value) = prefs.edit().putInt("danmaku_max_count", value).apply()

    // 1.5f=细, 3.0f=标准, 4.5f=粗
    var danmakuStrokeWidth: Float
        get() = prefs.getFloat("danmaku_stroke_width", 3.0f)
        set(value) = prefs.edit().putFloat("danmaku_stroke_width", value).apply()

    var danmakuBold: Boolean
        get() = prefs.getBoolean("danmaku_bold", true)
        set(value) = prefs.edit().putBoolean("danmaku_bold", value).apply()

    // 1.15f=紧凑, 1.32f=标准, 1.55f=宽松
    var danmakuLineSpacing: Float
        get() = prefs.getFloat("danmaku_line_spacing", 1.32f)
        set(value) = prefs.edit().putFloat("danmaku_line_spacing", value).apply()

    var danmakuBlockTop: Boolean
        get() = prefs.getBoolean("danmaku_block_top", false)
        set(value) = prefs.edit().putBoolean("danmaku_block_top", value).apply()

    var danmakuBlockBottom: Boolean
        get() = prefs.getBoolean("danmaku_block_bottom", false)
        set(value) = prefs.edit().putBoolean("danmaku_block_bottom", value).apply()

    var danmakuBlockScroll: Boolean
        get() = prefs.getBoolean("danmaku_block_scroll", false)
        set(value) = prefs.edit().putBoolean("danmaku_block_scroll", value).apply()

    var hoverPreviewEnabled: Boolean
        get() = prefs.getBoolean("hover_preview_enabled", false)
        set(value) = prefs.edit().putBoolean("hover_preview_enabled", value).apply()

    var upNextCountdownEnabled: Boolean
        get() = prefs.getBoolean("up_next_countdown_enabled", true)
        set(value) = prefs.edit().putBoolean("up_next_countdown_enabled", value).apply()

    var showOnlineWatchingEnabled: Boolean
        get() = prefs.getBoolean("show_online_watching_enabled", true)
        set(value) = prefs.edit().putBoolean("show_online_watching_enabled", value).apply()

    var showChapterMarkersEnabled: Boolean
        get() = prefs.getBoolean("show_chapter_markers_enabled", true)
        set(value) = prefs.edit().putBoolean("show_chapter_markers_enabled", value).apply()

    var ambientBackdropEnabled: Boolean
        get() = prefs.getBoolean("ambient_backdrop_enabled", true)
        set(value) = prefs.edit().putBoolean("ambient_backdrop_enabled", value).apply()

    var autoRefreshRecommendOnSwitch: Boolean
        get() = prefs.getBoolean("auto_refresh_recommend_on_switch", false)
        set(value) = prefs.edit().putBoolean("auto_refresh_recommend_on_switch", value).apply()

    var showClockEnabled: Boolean
        get() = prefs.getBoolean("show_clock_enabled", true)
        set(value) = prefs.edit().putBoolean("show_clock_enabled", value).apply()

    var miniProgressBarEnabled: Boolean
        get() = prefs.getBoolean("mini_progress_bar_enabled", false)
        set(value) = prefs.edit().putBoolean("mini_progress_bar_enabled", value).apply()

    var confirmBackToExit: Boolean
        get() = prefs.getBoolean("confirm_back_to_exit", false)
        set(value) = prefs.edit().putBoolean("confirm_back_to_exit", value).apply()

    // 0 = 深黑, 1 = 高级灰, 2 = 蓝灰
    var homeThemeMode: Int
        get() = prefs.getInt("home_theme_mode", 0)
        set(value) = prefs.edit().putInt("home_theme_mode", value.coerceIn(0, 2)).apply()

    fun homeThemeLabel(): String = when (homeThemeMode) {
        1 -> "高级灰"
        2 -> "深海蓝灰"
        else -> "深邃炭黑（默认）"
    }

    fun cycleHomeThemeMode(): Int {
        homeThemeMode = (homeThemeMode + 1) % 3
        return homeThemeMode
    }

    fun homeThemeDrawableRes(): Int = when (homeThemeMode) {
        1 -> com.bililitetv.R.drawable.bg_theme_graphite
        2 -> com.bililitetv.R.drawable.bg_theme_slate
        else -> com.bililitetv.R.drawable.apple_ambient_bg
    }

    var blurEffectEnabled: Boolean
        get() = prefs.getBoolean("blur_effect_enabled", true)
        set(value) = prefs.edit().putBoolean("blur_effect_enabled", value).apply()

    var blockedTitleKeywords: String
        get() = prefs.getString("blocked_title_keywords", "").orEmpty()
        set(value) {
            prefs.edit().putString("blocked_title_keywords", value).apply()
            cachedBlockedTitleKeywords = null
        }

    fun getBlockedTitleKeywordList(): List<String> {
        cachedBlockedTitleKeywords?.let { return it }
        val raw = blockedTitleKeywords
        val parsed = if (raw.isBlank()) {
            emptyList()
        } else {
            raw.split(",", "，", "\n").map { it.trim() }.filter { it.isNotEmpty() }
        }
        cachedBlockedTitleKeywords = parsed
        return parsed
    }

    fun addBlockedTitleKeyword(kw: String) {
        val clean = kw.trim()
        if (clean.isEmpty()) return
        val cur = getBlockedTitleKeywordList().toMutableList()
        if (cur.none { it.equals(clean, ignoreCase = true) }) {
            cur.add(clean)
            blockedTitleKeywords = cur.joinToString(",")
        }
    }

    fun clearBlockedTitleKeywords() {
        blockedTitleKeywords = ""
    }

    private var hiddenPartitionRids: Set<Int>
        get() = prefs.getString("hidden_partition_rids", "").orEmpty()
            .split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
        set(value) = prefs.edit().putString("hidden_partition_rids", value.joinToString(",")).apply()

    private var pinnedPartitionRids: List<Int>
        get() = prefs.getString("pinned_partition_rids", "").orEmpty()
            .split(",").mapNotNull { it.trim().toIntOrNull() }
        set(value) = prefs.edit().putString("pinned_partition_rids", value.joinToString(",")).apply()

    fun isPartitionHidden(rid: Int): Boolean = rid in hiddenPartitionRids

    fun togglePartitionHidden(rid: Int): Boolean {
        val cur = hiddenPartitionRids.toMutableSet()
        return if (rid in cur) {
            cur.remove(rid)
            hiddenPartitionRids = cur
            false
        } else {
            // Keep at least 1 partition enabled
            if (cur.size >= PartitionCatalog.items.size - 1) return false
            cur.add(rid)
            hiddenPartitionRids = cur
            true
        }
    }

    fun pinPartitionFirst(rid: Int) {
        val cur = pinnedPartitionRids.toMutableList()
        cur.remove(rid)
        cur.add(0, rid)
        pinnedPartitionRids = cur
        val hidden = hiddenPartitionRids.toMutableSet()
        if (hidden.remove(rid)) hiddenPartitionRids = hidden
    }

    fun resetDiscoverPartitions() {
        hiddenPartitionRids = emptySet()
        pinnedPartitionRids = emptyList()
    }

    fun getEnabledDiscoverPartitions(): List<PartitionItem> {
        val hidden = hiddenPartitionRids
        val pinned = pinnedPartitionRids
        val all = PartitionCatalog.items
        val ordered = mutableListOf<PartitionItem>()
        for (rid in pinned) {
            all.firstOrNull { it.rid == rid && it.rid !in hidden }?.let { ordered.add(it) }
        }
        for (item in all) {
            if (item.rid !in hidden && ordered.none { it.rid == item.rid }) ordered.add(item)
        }
        return ordered.ifEmpty { listOf(all.first()) }
    }

    var seekStepSec: Int
        get() = prefs.getInt("seek_step_sec", 10).coerceIn(5, 60)
        set(value) = prefs.edit().putInt("seek_step_sec", value.coerceIn(5, 60)).apply()

    fun cycleSeekStepSec(): Int {
        val steps = listOf(5, 10, 15, 30)
        val idx = steps.indexOf(seekStepSec)
        val next = steps[(idx + 1) % steps.size]
        seekStepSec = next
        return next
    }

    var subtitleTextSizeSp: Float
        get() = prefs.getFloat("subtitle_text_size_sp", 22f).coerceIn(16f, 34f)
        set(value) = prefs.edit().putFloat("subtitle_text_size_sp", value.coerceIn(16f, 34f)).apply()

    fun cycleSubtitleTextSizeSp(): Float {
        val steps = listOf(18f, 22f, 26f, 30f)
        val idx = steps.indexOfFirst { kotlin.math.abs(it - subtitleTextSizeSp) < 0.5f }
        val next = steps[(idx + 1) % steps.size]
        subtitleTextSizeSp = next
        return next
    }

    var overscanSafeMarginEnabled: Boolean
        get() = prefs.getBoolean("overscan_safe_margin_enabled", false)
        set(value) = prefs.edit().putBoolean("overscan_safe_margin_enabled", value).apply()

    var largeFontModeEnabled: Boolean
        get() = prefs.getBoolean("large_font_mode_enabled", false)
        set(value) = prefs.edit().putBoolean("large_font_mode_enabled", value).apply()

    // 0 = 自动, 1 = IPv4 优先, 2 = 仅 IPv4
    var ipPreference: Int
        get() = cachedIpPref ?: prefs.getInt("ip_preference", 0).also { cachedIpPref = it }
        set(value) {
            cachedIpPref = value
            prefs.edit().putInt("ip_preference", value).apply()
        }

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

    fun addBlockedUp(mid: Long, @Suppress("UNUSED_PARAMETER") name: String) {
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
            .remove("user_face")
            .remove("user_is_vip")
            .apply()
        cachedCookieHeader = null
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
        prefs.edit()
            .putString("sessdata", account.sessdata)
            .putString("bili_jct", account.biliJct)
            .putString("dede_user_id", account.uid)
            .putString("user_name", account.uname)
            .putString("user_face", "")
            .putBoolean("user_is_vip", false)
            .apply()
        cachedCookieHeader = null
    }

    fun buildCookieHeader(): String {
        cachedCookieHeader?.let { return it }
        val b3 = buvid3
        val b4 = buvid4
        val s = sessdata
        val jct = biliJct
        val uid = dedeUserId
        val parts = mutableListOf<String>()
        if (b3.isNotBlank()) parts.add("buvid3=$b3")
        if (b4.isNotBlank()) parts.add("buvid4=$b4")
        if (s.isNotBlank()) parts.add("SESSDATA=$s")
        if (jct.isNotBlank()) parts.add("bili_jct=$jct")
        if (uid.isNotBlank()) parts.add("DedeUserID=$uid")
        return parts.joinToString("; ").also { cachedCookieHeader = it }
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

    var readerFontIndex: Int
        get() = prefs.getInt("reader_font_index", 1).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("reader_font_index", value.coerceIn(0, 2)).apply()

    var readerWidthIndex: Int
        get() = prefs.getInt("reader_width_index", 1).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("reader_width_index", value.coerceIn(0, 2)).apply()

    fun updateRecommendFreshCounters(idx: Int, idx1h: Int, windowStartMs: Long) {
        prefs.edit()
            .putInt("rcmd_fresh_idx", idx)
            .putInt("rcmd_fresh_idx_1h", idx1h)
            .putLong("rcmd_hour_window_ms", windowStartMs)
            .apply()
    }

    override fun loadWbiKey(): Pair<String, Long>? {
        val key = prefs.getString("wbi_mixin_key", "").orEmpty()
        val ts = prefs.getLong("wbi_cached_at_ms", 0L)
        return if (key.length == 32 && ts > 0L) key to ts else null
    }

    override fun saveWbiKey(mixinKey: String, cachedAtMs: Long) {
        if (mixinKey.length != 32 || cachedAtMs <= 0L) return
        prefs.edit()
            .putString("wbi_mixin_key", mixinKey)
            .putLong("wbi_cached_at_ms", cachedAtMs)
            .apply()
    }

    override fun clearWbiKey() {
        prefs.edit()
            .remove("wbi_mixin_key")
            .remove("wbi_cached_at_ms")
            .apply()
    }
}
