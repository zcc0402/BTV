package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import com.bililitetv.util.CodecHelper
import com.bililitetv.model.AuthExpiredException
import com.bililitetv.model.BangumiEpisode
import com.bililitetv.model.LiveDanmuInfo
import com.bililitetv.model.VideoshotMeta
import com.bililitetv.model.CommentImage
import com.bililitetv.model.ArticleBlock
import com.bililitetv.model.ArticleDetail
import com.bililitetv.model.BiliRiskControlException
import com.bililitetv.model.CookieHealthStatus
import com.bililitetv.model.UpLiveStatus
import com.bililitetv.model.VideoInteractState
import com.bililitetv.model.CommentItem
import com.bililitetv.model.CommentPageResult
import com.bililitetv.model.DanmakuItem
import com.bililitetv.model.DynamicFeedResult
import com.bililitetv.model.FavFolder
import com.bililitetv.model.HistoryFeedResult
import com.bililitetv.model.PlayStreamInfo
import com.bililitetv.model.QrCodeData
import com.bililitetv.model.QrPollResult
import com.bililitetv.model.QrPollState
import com.bililitetv.model.SavedAccount
import com.bililitetv.model.VideoDetail
import com.bililitetv.model.VideoItem
import com.bililitetv.model.VideoPage
import com.bililitetv.model.LiveStreamInfo
import com.bililitetv.model.PlayerMeta
import com.bililitetv.model.VideoChapter
import com.bililitetv.model.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater


/**
 * Authentication, QR login, buvid, and cookie health APIs.
 */
class BiliAuthApi(private val core: BiliApiCore) {

    suspend fun ensureBuvid() = withContext(Dispatchers.IO) {
        if (core.authStorage.buvid4.isNotBlank()) return@withContext
        runCatching {
            core.httpClient.get("https://api.bilibili.com/x/frontend/finger/spi").use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use
                val b3 = data.optString("b_3")
                val b4 = data.optString("b_4")
                if (b3.isNotBlank()) core.authStorage.buvid3 = b3
                if (b4.isNotBlank()) core.authStorage.buvid4 = b4
            }
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
        }
    }

    /**
     * Web homepage recommendation feed (same recommendation source as newBV).
     */

    suspend fun generateQrCode(): QrCodeData = withContext(Dispatchers.IO) {
        val url = "https://passport.bilibili.com/x/passport-login/web/qrcode/generate"
        core.httpClient.get(url).use { resp ->
            val data = JSONObject(resp.body?.string().orEmpty()).getJSONObject("data")
            QrCodeData(data.getString("url"), data.getString("qrcode_key"))
        }
    }

    suspend fun pollQrCode(qrcodeKey: String): QrPollResult = withContext(Dispatchers.IO) {
        val url = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=$qrcodeKey"
        core.httpClient.get(url).use { resp ->
            val setCookies = resp.headers("Set-Cookie")
            val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                ?: return@withContext QrPollResult(QrPollState.ERROR, "登录响应异常")

            return@withContext when (data.optInt("code", -1)) {
                0 -> {
                    extractAndSaveCookies(setCookies, data.optString("url"))
                    fetchAndSaveUserProfile()
                    QrPollResult(QrPollState.SUCCESS, "登录成功！")
                }
                86101 -> QrPollResult(QrPollState.WAITING_SCAN, "等待手机扫码…")
                86090 -> QrPollResult(QrPollState.SCANNED_WAITING_CONFIRM, "已扫码，请在手机上确认登录")
                86038 -> QrPollResult(QrPollState.EXPIRED, "二维码已失效，请刷新")
                else -> QrPollResult(QrPollState.ERROR, data.optString("message", "未知状态"))
            }
        }
    }

    suspend fun refreshUserProfile() = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn()) return@withContext
        fetchAndSaveUserProfile()
    }

    private fun fetchAndSaveUserProfile() {
        runCatching {
            core.httpClient.get("https://api.bilibili.com/x/web-interface/nav").use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use
                val uname = data.optString("uname").ifBlank { "UID_${core.authStorage.dedeUserId.takeLast(4)}" }
                val face = core.normalizeUrl(data.optString("face"))
                val vipStatus = data.optInt("vipStatus", 0)
                core.authStorage.userName = uname
                if (face.isNotBlank()) core.authStorage.userFace = face
                core.authStorage.userIsVip = (vipStatus == 1)
                if (core.authStorage.isLoggedIn()) {
                    core.authStorage.saveAccountToList(
                        SavedAccount(
                            uid = core.authStorage.dedeUserId,
                            uname = uname,
                            sessdata = core.authStorage.sessdata,
                            biliJct = core.authStorage.biliJct
                        )
                    )
                }
            }
        }
    }

    private fun extractAndSaveCookies(setCookieHeaders: List<String>, callbackUrl: String) {
        for (header in setCookieHeaders) {
            val pair = header.substringBefore(';').trim()
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx).trim()
            val value = pair.substring(eqIdx + 1).trim()
            when (key) {
                "SESSDATA" -> core.authStorage.sessdata = value
                "bili_jct" -> core.authStorage.biliJct = value
                "DedeUserID" -> core.authStorage.dedeUserId = value
            }
        }
        if (!core.authStorage.isLoggedIn() && callbackUrl.contains("?")) {
            val query = callbackUrl.substringAfter("?")
            for (part in query.split("&")) {
                val eqIdx = part.indexOf('=')
                if (eqIdx <= 0) continue
                val key = part.substring(0, eqIdx)
                val value = runCatching { URLDecoder.decode(part.substring(eqIdx + 1), "UTF-8") }.getOrDefault(part.substring(eqIdx + 1))
                when (key) {
                    "SESSDATA" -> core.authStorage.sessdata = value
                    "bili_jct" -> core.authStorage.biliJct = value
                    "DedeUserID" -> core.authStorage.dedeUserId = value
                }
            }
        }
    }

    suspend fun checkCookieStatus(): CookieHealthStatus = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn()) {
            return@withContext CookieHealthStatus(loggedIn = false, needsRefresh = false, message = "未登录")
        }
        runCatching {
            val encodedCsrf = URLEncoder.encode(core.authStorage.biliJct, "UTF-8")
            val infoUrl = "https://passport.bilibili.com/x/passport-login/web/cookie/info?csrf=$encodedCsrf"
            var needsRefresh = false
            var loggedIn = true
            core.httpClient.get(infoUrl).use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("cookie/info HTTP ${resp.code}")
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val code = root.optInt("code", -1)
                if (code == -101) {
                    loggedIn = false
                } else if (code == 0) {
                    needsRefresh = root.optJSONObject("data")?.optBoolean("refresh", false) == true
                }
            }
            val uname = core.authStorage.userName
            val msg = when {
                !loggedIn -> "登录凭证已失效，请重新扫码登录"
                needsRefresh -> "账号有效（B 站常规建议刷新 Cookie，可继续正常使用）"
                else -> "Cookie 状态正常"
            }
            CookieHealthStatus(loggedIn = loggedIn, needsRefresh = needsRefresh, uname = uname, message = msg)
        }.getOrElse { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            CookieHealthStatus(loggedIn = true, needsRefresh = false, uname = core.authStorage.userName, message = "状态检测暂不可用")
        }
    }
}
