package com.bililitetv.util

import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Lightweight LAN HTTP server for zero-latency phone-to-TV search input.
 * Bounded thread pool + full HTTP header drain for Safari + per-session random URL token.
 */
class LanSearchServer(
    private val onQueryReceived: (String) -> Unit
) {

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    @Volatile
    private var sessionToken: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    @Synchronized
    fun start(): String? {
        stop()
        val ip = findLanIpv4() ?: return null
        return runCatching {
            val sock = ServerSocket(0)
            serverSocket = sock
            val tokenBytes = ByteArray(6).also { SecureRandom().nextBytes(it) }
            sessionToken = tokenBytes.joinToString("") { "%02x".format(it) }
            val pool = Executors.newFixedThreadPool(4) { r ->
                Thread(r, "BtvLanSearchWorker").apply { isDaemon = true }
            }
            workerPool = pool
            running = true
            thread(name = "BtvLanSearch", isDaemon = true) {
                while (running) {
                    val client = runCatching { sock.accept() }.getOrNull() ?: break
                    runCatching {
                        pool.execute { runCatching { handleClient(client) } }
                    }.onFailure {
                        runCatching { client.close() }
                    }
                }
            }
            "http://$ip:${sock.localPort}/$sessionToken/"
        }.onFailure {
            stop()
        }.getOrNull()
    }

    @Synchronized
    fun stop() {
        running = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 4000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            // Drain remaining HTTP headers so iOS Safari does not receive TCP RST.
            var headerLines = 0
            while (headerLines < 64) {
                val hdr = reader.readLine()
                if (hdr.isNullOrEmpty()) break
                headerLines++
            }
            val parts = requestLine.split(" ")
            val path = parts.getOrNull(1).orEmpty()
            val prefix = "/$sessionToken"

            when {
                path.startsWith("$prefix/search") -> {
                    val queryPart = path.substringAfter("?", "")
                    val rawQuery = queryPart.split("&")
                        .firstOrNull { it.startsWith("q=") }
                        ?.removePrefix("q=")
                        .orEmpty()
                    val decoded = runCatching { URLDecoder.decode(rawQuery.take(2048), "UTF-8") }.getOrDefault("").trim().take(400)
                    if (running && decoded.isNotBlank()) {
                        mainHandler.post { if (running) onQueryReceived(decoded) }
                    }
                    writeResponse(s, "200 OK", "application/json; charset=utf-8", """{"ok":true}""")
                }
                path == prefix || path == "$prefix/" -> {
                    writeResponse(s, "200 OK", "text/html; charset=utf-8", buildMobileHtml(prefix))
                }
                else -> {
                    writeResponse(s, "404 Not Found", "text/plain; charset=utf-8", "404 Not Found")
                }
            }
        }
    }

    private fun writeResponse(socket: Socket, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun findLanIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList()
            ?.filter { it.isUp && !it.isLoopback }
            ?.flatMap { it.inetAddresses.toList() }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    private fun buildMobileHtml(prefix: String): String = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>BTV 手机搜片 / 推片</title>
<style>
body{margin:0;background:#000000;color:#F5F5F7;font-family:-apple-system,BlinkMacSystemFont,sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;padding:20px;box-sizing:border-box}
.card{width:100%;max-width:420px;background:#1C1C1E;border-radius:20px;padding:24px;box-shadow:0 16px 40px rgba(0,0,0,.65)}
h2{margin:0 0 8px;font-size:20px;font-weight:600}p{margin:0 0 18px;color:#8E8E93;font-size:13px}
input{width:100%;box-sizing:border-box;padding:14px 16px;border-radius:12px;border:1px solid #3A3A3C;background:#2C2C2E;color:#fff;font-size:16px;outline:none}
input:focus{border-color:#22D3EE}
button{width:100%;margin-top:14px;padding:14px;border:none;border-radius:12px;background:#22D3EE;color:#000;font-size:16px;font-weight:600;cursor:pointer}
.tip{margin-top:12px;text-align:center;font-size:13px;color:#22D3EE;min-height:18px}
</style></head><body><div class="card">
<h2>BTV 手机搜片 / 推片</h2><p>直接粘贴 B站 App 分享链接、BV 号或直播间链接即可秒推电视播放，也可输入关键词搜片</p>
<form onsubmit="go(event)"><input id="q" placeholder="粘贴 B站分享链接 / BV 号 / 直播间号 / 搜索词…" autofocus required>
<button type="submit">发送到电视</button></form><div class="tip" id="tip"></div></div>
<script>
function go(e){e.preventDefault();var v=document.getElementById('q').value.trim();if(!v)return;
var tip=document.getElementById('tip');tip.style.color='#22D3EE';tip.textContent='正在发送到电视…';
fetch('$prefix/search?q='+encodeURIComponent(v)).then(function(r){if(!r.ok)throw new Error(r.status);tip.style.color='#22D3EE';tip.textContent='已发送到电视：'+v;document.getElementById('q').select();}).catch(function(){tip.style.color='#FF6B6B';tip.textContent='发送失败：电视端已退出或二维码已过期，请重新扫码';});}
</script></body></html>"""
}
