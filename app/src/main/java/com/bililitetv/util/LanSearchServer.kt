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
import kotlin.concurrent.thread

/**
 * Lightweight LAN HTTP server for zero-latency phone-to-TV search input.
 * Phone scans the QR code on TV -> types query in mobile browser -> TV searches immediately.
 */
class LanSearchServer(
    private val onQueryReceived: (String) -> Unit
) {

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(): String? {
        stop()
        return runCatching {
            val sock = ServerSocket(0)
            serverSocket = sock
            running = true
            thread(name = "BtvLanSearch", isDaemon = true) {
                while (running) {
                    val client = runCatching { sock.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handleClient(client) }
                }
            }
            val ip = findLanIpv4() ?: "127.0.0.1"
            "http://$ip:${sock.localPort}/"
        }.getOrNull()
    }

    fun stop() {
        running = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 4000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val path = parts.getOrNull(1).orEmpty()

            if (path.startsWith("/search")) {
                val rawQuery = path.substringAfter("q=", "").substringBefore("&")
                val decoded = runCatching { URLDecoder.decode(rawQuery, "UTF-8") }.getOrDefault("").trim()
                if (decoded.isNotBlank()) {
                    mainHandler.post { onQueryReceived(decoded) }
                }
                writeResponse(s, "application/json; charset=utf-8", """{"ok":true}""")
            } else {
                writeResponse(s, "text/html; charset=utf-8", MOBILE_HTML)
            }
        }
    }

    private fun writeResponse(socket: Socket, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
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

    companion object {
        private const val MOBILE_HTML = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>BTV 手机搜片</title>
<style>
body{margin:0;background:#0B0F17;color:#F2F5FA;font-family:-apple-system,BlinkMacSystemFont,sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;padding:20px;box-sizing:border-box}
.card{width:100%;max-width:420px;background:#141B29;border-radius:18px;padding:24px;box-shadow:0 12px 32px rgba(0,0,0,.45)}
h2{margin:0 0 8px;font-size:20px}p{margin:0 0 18px;color:#8E9DB5;font-size:13px}
input{width:100%;box-sizing:border-box;padding:14px 16px;border-radius:12px;border:1px solid #2A3850;background:#0E1420;color:#fff;font-size:16px;outline:none}
input:focus{border-color:#FB7299}
button{width:100%;margin-top:14px;padding:14px;border:none;border-radius:12px;background:#FB7299;color:#fff;font-size:16px;font-weight:600;cursor:pointer}
.tip{margin-top:12px;text-align:center;font-size:13px;color:#6BE39B;min-height:18px}
</style></head><body><div class="card">
<h2>📺 BTV 手机快捷搜片</h2><p>输入关键词或 BV 号，电视端立即开始搜索</p>
<form onsubmit="go(event)"><input id="q" placeholder="输入片名、UP 主或 BV 号…" autofocus required>
<button type="submit">发送到电视搜索</button></form><div class="tip" id="tip"></div></div>
<script>
function go(e){e.preventDefault();var v=document.getElementById('q').value.trim();if(!v)return;
fetch('/search?q='+encodeURIComponent(v)).then(function(){document.getElementById('tip').textContent='✓ 已发送到电视：'+v;document.getElementById('q').select();});}
</script></body></html>"""
    }
}
