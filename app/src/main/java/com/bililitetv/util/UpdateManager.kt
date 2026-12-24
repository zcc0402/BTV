package com.bililitetv.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val assetName: String
)

/**
 * Checks GitHub Releases for newer APK versions, downloads to cacheDir/updates, and invokes Android TV installer.
 */
object UpdateManager {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("0.0.0")
    }

    suspend fun checkLatestRelease(context: Context, githubRepo: String): ReleaseInfo? =
        withContext(Dispatchers.IO) {
            val cleanRepo = githubRepo.trim().removePrefix("https://github.com/").trim('/')
            if (!cleanRepo.contains('/')) return@withContext null

            val url = "https://api.github.com/repos/$cleanRepo/releases/latest"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BTV-Updater")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    CrashLogger.logError("UPDATE", "GitHub release check HTTP ${resp.code} for $cleanRepo")
                    return@withContext null
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val tag = root.optString("tag_name").removePrefix("v").removePrefix("V").trim()
                val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
                if (tag.isBlank() || !isNewerVersion(tag, current)) return@withContext null

                val assets = root.optJSONArray("assets") ?: return@withContext null
                var bestUrl = ""
                var bestName = ""
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        bestUrl = a.optString("browser_download_url")
                        bestName = name
                        if (name.contains("release", ignoreCase = true)) break
                    }
                }
                if (bestUrl.isBlank()) return@withContext null
                ReleaseInfo(
                    versionName = tag,
                    notes = root.optString("body").ifBlank { "常规改进与问题修复" }.take(800),
                    apkUrl = bestUrl,
                    assetName = bestName
                )
            }
        }

    suspend fun downloadAndInstall(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Int) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates")
            if (!dir.exists()) dir.mkdirs()
            val apkFile = File(dir, "update_${release.versionName}.apk")

            val req = Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "BTV-Updater")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("下载失败 HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("安装包为空")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    apkFile.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        var readTotal = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            if (total > 0L) {
                                val pct = ((readTotal * 100L) / total).toInt()
                                if (pct != lastPct && pct % 10 == 0) {
                                    lastPct = pct
                                    withContext(Dispatchers.Main) { onProgress(pct) }
                                }
                            }
                        }
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !context.packageManager.canRequestPackageInstalls()
                ) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(permIntent)
                    throw IllegalStateException("请先在系统设置允许 BTV 安装未知来源应用，然后重试更新")
                }

                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
            }
        }
    }

    fun isNewerVersion(remote: String, local: String): Boolean {
        val r = remote.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val l = local.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(r.size, l.size)
        for (i in 0 until maxLen) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
