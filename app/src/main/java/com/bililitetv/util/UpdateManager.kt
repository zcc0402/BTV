package com.bililitetv.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val assetName: String,
    val assetSizeBytes: Long = 0L,
    val verifiedRouteLabel: String = "",
    val verifiedDownloadUrl: String = ""
)

data class DownloadProgress(
    val percent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val routeLabel: String,
    val statusMessage: String
)

/**
 * Checks GitHub Releases for newer APK versions, downloads atomically with multi-route failover
 * and real-time progress reporting to cacheDir/updates, verifies APK integrity, and invokes
 * the Android TV installer.
 */
object UpdateManager {

    private const val MIN_VALID_APK_BYTES = 100_000L
    private const val MAX_VALID_APK_BYTES = 150L * 1024L * 1024L
    private const val GITHUB_PREFIX = "https://github.com/"

    private val client: OkHttpClient by lazy {
        com.bililitetv.BiliApp.httpClient.sharedBaseClient.newBuilder()
            .dns(Dns.SYSTEM)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("0.0.0")
    }

    /**
     * Pure helper for ordered HTTPS download candidates: direct GitHub Release first,
     * followed by safe HTTPS mirrors when the URL is a github.com release asset.
     */
    private val noRedirectClient: OkHttpClient by lazy {
        com.bililitetv.BiliApp.httpClient.sharedBaseClient.newBuilder()
            .dns(Dns.SYSTEM)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun checkLatestReleaseViaWebRedirect(context: Context, cleanRepo: String): ReleaseInfo? {
        val latestPageUrl = "https://github.com/$cleanRepo/releases/latest"
        val location = runCatching {
            val req = Request.Builder()
                .url(latestPageUrl)
                .header("User-Agent", "Mozilla/5.0 (Android TV)")
                .head()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                resp.header("Location").orEmpty()
            }
        }.getOrDefault("")

        val rawTag = location.substringAfter("/releases/tag/", "").substringBefore("?").substringBefore("#").trim()
        if (rawTag.isBlank()) return null

        val tag = rawTag.removePrefix("v").removePrefix("V").trim()
        val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
        if (tag.isBlank() || !isNewerVersion(tag, current)) return null

        val apkUrl = "https://github.com/$cleanRepo/releases/download/$rawTag/app-release.apk"
        val notes = runCatching {
            val noteReq = Request.Builder()
                .url("https://raw.githubusercontent.com/$cleanRepo/$rawTag/RELEASE_NOTES.md")
                .header("User-Agent", "BTV-Updater")
                .get()
                .build()
            probeClient.newCall(noteReq).execute().use { r ->
                if (r.isSuccessful) r.body?.string().orEmpty().trim() else ""
            }
        }.getOrDefault("").ifBlank { "发现新版本 v$tag（常规改进与问题修复）" }.take(800)

        return ReleaseInfo(
            versionName = tag,
            notes = notes,
            apkUrl = apkUrl,
            assetName = "app-release.apk",
            assetSizeBytes = 0L
        )
    }

    private val probeClient: OkHttpClient by lazy {
        com.bililitetv.BiliApp.httpClient.sharedBaseClient.newBuilder()
            .dns(Dns.SYSTEM)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(true)
            .build()
    }

    fun buildDownloadCandidates(directUrl: String): List<Pair<String, String>> {
        val clean = directUrl.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) return emptyList()
        val list = mutableListOf("直连 GitHub" to clean)
        if (clean.startsWith(GITHUB_PREFIX, ignoreCase = true)) {
            list.add("加速镜像 1" to "https://gh-proxy.com/$clean")
            list.add("加速镜像 2" to "https://ghfast.top/$clean")
        }
        return list
    }

    fun orderCandidatesWithVerified(release: ReleaseInfo): List<Pair<String, String>> {
        val base = buildDownloadCandidates(release.apkUrl)
        if (release.verifiedDownloadUrl.isBlank()) return base
        val verifiedPair = (release.verifiedRouteLabel.ifBlank { "已探活线路" }) to release.verifiedDownloadUrl
        return listOf(verifiedPair) + base.filterNot { it.second == release.verifiedDownloadUrl }
    }

    /**
     * Concurrently probes all HTTPS download candidates with a lightweight 4-byte Range GET
     * (verifying HTTP 200/206 + ZIP/APK magic header PK\x03\x04) so auto-update only prompts
     * when a real, reachable APK package is confirmed available.
     */
    suspend fun probeBestDownloadRoute(release: ReleaseInfo): Pair<String, String>? = withContext(Dispatchers.IO) {
        val candidates = buildDownloadCandidates(release.apkUrl)
        if (candidates.isEmpty()) return@withContext null
        coroutineScope {
            val jobs = candidates.map { pair ->
                async {
                    if (probeSingleUrl(pair.second)) pair else null
                }
            }
            for (job in jobs) {
                val ok = runCatching { job.await() }.getOrNull()
                if (ok != null) {
                    jobs.forEach { if (it !== job) it.cancel() }
                    return@coroutineScope ok
                }
            }
            null
        }
    }

    private fun probeSingleUrl(url: String): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "BTV-Updater")
                .header("Range", "bytes=0-3")
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.code != 200 && resp.code != 206) return@use false
                val bytes = ByteArray(4)
                val stream = resp.body?.byteStream() ?: return@use false
                var filled = 0
                while (filled < 4) {
                    val n = stream.read(bytes, filled, 4 - filled)
                    if (n <= 0) break
                    filled += n
                }
                filled == 4 &&
                    bytes[0] == 0x50.toByte() &&
                    bytes[1] == 0x4B.toByte() &&
                    bytes[2] == 0x03.toByte() &&
                    bytes[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    suspend fun checkLatestRelease(
        context: Context,
        githubRepo: String,
        requireReachableApk: Boolean = true
    ): ReleaseInfo? {
        val info = checkLatestReleaseResult(context, githubRepo).getOrNull() ?: return null
        val verified = probeBestDownloadRoute(info)
        if (verified != null) {
            return info.copy(verifiedRouteLabel = verified.first, verifiedDownloadUrl = verified.second)
        }
        return if (requireReachableApk) null else info
    }

    suspend fun checkLatestReleaseResult(context: Context, githubRepo: String): Result<ReleaseInfo?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanRepo = githubRepo.trim().removePrefix(GITHUB_PREFIX).trim('/')
                if (!cleanRepo.contains('/')) return@runCatching null

                val url = "https://api.github.com/repos/$cleanRepo/releases/latest"
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "BTV-Updater")
                    .get()
                    .build()

                val apiResp = runCatching { client.newCall(req).execute() }.getOrNull()
                if (apiResp == null || !apiResp.isSuccessful) {
                    val code = apiResp?.code ?: -1
                    apiResp?.close()
                    CrashLogger.logError("UPDATE", "GitHub API check HTTP $code for $cleanRepo, falling back to web redirect")
                    val fallback = checkLatestReleaseViaWebRedirect(context, cleanRepo)
                    if (fallback != null) return@runCatching fallback
                    if (code == 403 || code == 429) {
                        return@runCatching null
                    }
                    throw IllegalStateException("GitHub 接口返回 HTTP $code")
                }
                apiResp.use { resp ->
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val tag = root.optString("tag_name").removePrefix("v").removePrefix("V").trim()
                    val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
                    if (tag.isBlank() || !isNewerVersion(tag, current)) return@runCatching null

                    val assets = root.optJSONArray("assets") ?: return@runCatching null
                    var bestUrl = ""
                    var bestName = ""
                    var bestSize = 0L
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        val dlUrl = a.optString("browser_download_url")
                        if (name.endsWith(".apk", ignoreCase = true) && dlUrl.startsWith("https://", ignoreCase = true)) {
                            bestUrl = dlUrl
                            bestName = name
                            bestSize = a.optLong("size", 0L)
                            if (name.contains("release", ignoreCase = true)) break
                        }
                    }
                    if (bestUrl.isBlank()) return@runCatching null
                    ReleaseInfo(
                        versionName = tag,
                        notes = root.optString("body").ifBlank { "常规改进与问题修复" }.take(800),
                        apkUrl = bestUrl,
                        assetName = bestName,
                        assetSizeBytes = bestSize
                    )
                }
            }
        }

    suspend fun downloadAndInstall(
        context: Context,
        release: ReleaseInfo,
        onProgress: (DownloadProgress) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                withContext(Dispatchers.Main) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(permIntent)
                }
                return@withContext Result.failure(
                    IllegalStateException("请先在系统设置允许 BTV 安装未知来源应用，然后重试更新")
                )
            }

            val dir = File(context.cacheDir, "updates")
            if (!dir.exists()) dir.mkdirs()
            val safeVer = release.versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
            val apkFile = File(dir, "update_${safeVer}.apk")
            val tmpFile = File(dir, "update_${safeVer}.apk.tmp")
            dir.listFiles()?.filter {
                (it.name.endsWith(".apk") || it.name.endsWith(".tmp")) && it.name != apkFile.name
            }?.forEach {
                runCatching { it.delete() }
            }

            val candidates = orderCandidatesWithVerified(release)
            if (candidates.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("更新包地址无效（仅允许 HTTPS）"))
            }

            var lastError: Throwable? = null
            var downloadedOk = false

            for ((idx, pair) in candidates.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (routeLabel, candidateUrl) = pair
                val connectMsg = if (idx == 0) {
                    "正在连接 $routeLabel…"
                } else {
                    "上一线路超时，已自动切换至 $routeLabel…"
                }
                withContext(Dispatchers.Main) {
                    onProgress(
                        DownloadProgress(
                            percent = 0,
                            downloadedBytes = 0L,
                            totalBytes = release.assetSizeBytes,
                            speedBytesPerSec = 0L,
                            routeLabel = routeLabel,
                            statusMessage = connectMsg
                        )
                    )
                }
                try {
                    downloadSingleCandidate(
                        url = candidateUrl,
                        routeLabel = routeLabel,
                        expectedSize = release.assetSizeBytes,
                        tmpFile = tmpFile,
                        onProgress = onProgress
                    )
                    downloadedOk = true
                    break
                } catch (ce: CancellationException) {
                    runCatching { tmpFile.delete() }
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { tmpFile.delete() }
                    CrashLogger.logError("UPDATE", "Route [$routeLabel] failed: ${t.message}")
                }
            }

            if (!downloadedOk) {
                val reason = when (lastError) {
                    is SocketTimeoutException -> "所有线路连接均超时，请检查电视网络或稍后再试"
                    is IOException -> "网络波动导致下载中断（${lastError.message ?: "连接失败"}）"
                    else -> lastError?.message ?: "下载失败"
                }
                return@withContext Result.failure(IllegalStateException(reason))
            }

            if (apkFile.exists()) apkFile.delete()
            if (!tmpFile.renameTo(apkFile)) {
                tmpFile.copyTo(apkFile, overwrite = true)
                tmpFile.delete()
            }

            withContext(Dispatchers.Main) {
                onProgress(
                    DownloadProgress(
                        percent = 100,
                        downloadedBytes = apkFile.length(),
                        totalBytes = apkFile.length(),
                        speedBytesPerSec = 0L,
                        routeLabel = "校验通过",
                        statusMessage = "APK 校验完成，正在唤起系统安装器…"
                    )
                )
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(installIntent)
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun downloadSingleCandidate(
        url: String,
        routeLabel: String,
        expectedSize: Long,
        tmpFile: File,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BTV-Updater")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("安装包为空")
            val total = body.contentLength().takeIf { it > 0L } ?: expectedSize
            var readTotal = 0L
            val magic = ByteArray(4)
            var magicFilled = 0
            val startMs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L

            body.byteStream().use { input ->
                tmpFile.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (magicFilled < 4) {
                            val copyLen = minOf(4 - magicFilled, n)
                            System.arraycopy(buf, 0, magic, magicFilled, copyLen)
                            magicFilled += copyLen
                        }
                        readTotal += n
                        if (readTotal > MAX_VALID_APK_BYTES) {
                            throw IllegalStateException("安装包体积异常超过上限")
                        }
                        output.write(buf, 0, n)

                        val nowMs = SystemClock.elapsedRealtime()
                        if (nowMs - lastEmitMs >= 160L || (total > 0L && readTotal >= total)) {
                            lastEmitMs = nowMs
                            val elapsedSec = ((nowMs - startMs).coerceAtLeast(250L)) / 1000.0
                            val speed = (readTotal / elapsedSec).toLong()
                            val pct = if (total > 0L) ((readTotal * 100L) / total).toInt().coerceIn(0, 99) else 0
                            withContext(Dispatchers.Main) {
                                onProgress(
                                    DownloadProgress(
                                        percent = pct,
                                        downloadedBytes = readTotal,
                                        totalBytes = total,
                                        speedBytesPerSec = speed,
                                        routeLabel = routeLabel,
                                        statusMessage = "正在通过 $routeLabel 下载更新…"
                                    )
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }
            if (body.contentLength() > 0L && readTotal != body.contentLength()) {
                throw IllegalStateException("安装包下载不完整（$readTotal / ${body.contentLength()} 字节）")
            }
            if (readTotal < MIN_VALID_APK_BYTES ||
                magicFilled < 4 ||
                magic[0] != 0x50.toByte() ||
                magic[1] != 0x4B.toByte() ||
                magic[2] != 0x03.toByte() ||
                magic[3] != 0x04.toByte()
            ) {
                throw IllegalStateException("安装包校验失败，文件可能已损坏")
            }
        }
    }

    internal fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
