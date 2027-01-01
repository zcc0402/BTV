package com.bililitetv.util

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Temporary LAN HTTP server exposing CrashLogger contents for phone QR scanning.
 * Protected by a per-session random URL token and backed by a bounded worker pool.
 * Serves a mobile-friendly HTML UI with 1-tap digest copy, full .txt download, and log clear.
 */
class LanLogServer {

    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    @Volatile
    private var sessionToken: String = ""

    @Volatile
    private var running = false

    @Synchronized
    fun start(): String? {
        stop()
        val ip = getLocalIpv4() ?: return null
        return runCatching {
            val ss = try {
                ServerSocket(8989)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = ss
            val tokenBytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
            sessionToken = tokenBytes.joinToString("") { "%02x".format(it) }
            val pool = Executors.newFixedThreadPool(4) { r ->
                Thread(r, "LanLogWorker").apply { isDaemon = true }
            }
            workerPool = pool
            running = true
            val port = ss.localPort
            thread(isDaemon = true, name = "LanLogServer") {
                while (running) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    runCatching {
                        pool.execute { handleClient(client) }
                    }.onFailure {
                        runCatching { client.close() }
                    }
                }
            }
            "http://$ip:$port/$sessionToken/log"
        }.onFailure {
            stop()
        }.getOrNull()
    }

    private fun handleClient(client: Socket) {
        runCatching {
            client.use { sock ->
                sock.soTimeout = 4000
                // Drain HTTP request line + headers before writing response so iOS Safari doesn't hit TCP RST.
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine().orEmpty()
                var headerLines = 0
                while (headerLines < 64) {
                    val line = reader.readLine()
                    if (line.isNullOrEmpty()) break
                    headerLines++
                }

                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0).orEmpty().uppercase(Locale.US)
                val path = parts.getOrNull(1).orEmpty().substringBefore('?')
                val base = "/$sessionToken"
                val out = BufferedOutputStream(sock.getOutputStream())

                when {
                    path == "$base/log" && (method == "GET" || method == "HEAD") -> {
                        val html = buildHtmlPage(base)
                        writeResponse(out, "200 OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), includeBody = method != "HEAD")
                    }
                    path == "$base/raw" && (method == "GET" || method == "HEAD") -> {
                        val body = CrashLogger.readRecent(250_000).toByteArray(Charsets.UTF_8)
                        writeResponse(out, "200 OK", "text/plain; charset=utf-8", body, includeBody = method != "HEAD")
                    }
                    path == "$base/download" && method == "GET" -> {
                        val body = CrashLogger.readRecent(250_000).toByteArray(Charsets.UTF_8)
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        val extra = "Content-Disposition: attachment; filename=\"btv-log-$stamp.txt\"\r\n"
                        writeResponse(out, "200 OK", "text/plain; charset=utf-8", body, extra)
                    }
                    path == "$base/clear" && method == "POST" -> {
                        CrashLogger.clear()
                        val body = """{"ok":true}""".toByteArray(Charsets.UTF_8)
                        writeResponse(out, "200 OK", "application/json; charset=utf-8", body)
                    }
                    else -> {
                        val notFound = "404 Not Found".toByteArray(Charsets.UTF_8)
                        writeResponse(out, "404 Not Found", "text/plain; charset=utf-8", notFound)
                    }
                }
            }
        }
    }

    private fun writeResponse(
        out: BufferedOutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: String = "",
        includeBody: Boolean = true
    ) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            if (extraHeaders.isNotEmpty()) append(extraHeaders)
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        out.write(header)
        if (includeBody) out.write(body)
        out.flush()
    }

    private fun escapeHtml(input: String): String {
        val sb = StringBuilder(input.length + 32)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '\u0022' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun buildHtmlPage(basePath: String): String {
        val digest = CrashLogger.buildDigest(10_000)
        val rawKb = String.format(Locale.US, "%.1f", CrashLogger.getLogSizeBytes() / 1024.0)
        val digestKb = String.format(Locale.US, "%.1f", digest.toByteArray(Charsets.UTF_8).size / 1024.0)
        val escapedDigest = escapeHtml(digest)
        return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>BTV 诊断日志</title>
<style>
*{box-sizing:border-box}
body{margin:0;padding:16px;background:#0f1115;color:#eef1f6;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC",sans-serif}
.wrap{max-width:860px;margin:0 auto}
.hd{display:flex;justify-content:space-between;align-items:baseline;gap:8px;margin-bottom:12px;flex-wrap:wrap}
h1{margin:0;font-size:19px;font-weight:700}
.meta{font-size:12px;color:#9aa3b2}
.btns{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-bottom:12px}
.btn{appearance:none;border:0;border-radius:12px;padding:13px 12px;font-size:15px;font-weight:600;cursor:pointer;text-align:center;text-decoration:none;display:inline-flex;align-items:center;justify-content:center}
.btn-primary{grid-column:1 / -1;background:#22D3EE;color:#000}
.btn-primary:active{background:#e05a82}
.btn-sec{background:#1f2430;color:#eef1f6;border:1px solid #303748}
.btn-danger{background:#261a1e;color:#ff8ea8;border:1px solid #5a2a38}
.tabs{display:flex;gap:8px;margin-bottom:10px}
.tab{flex:1;padding:9px;border-radius:10px;border:1px solid #2b3242;background:#161a22;color:#9aa3b2;font-size:14px;font-weight:600;cursor:pointer}
.tab.active{background:#242b3a;color:#fff;border-color:#22D3EE}
pre{margin:0;padding:14px;background:#161a22;border:1px solid #262c3a;border-radius:12px;font-size:12px;line-height:1.5;white-space:pre-wrap;word-break:break-word;overflow-x:auto;max-height:68vh;overflow-y:auto}
#toast{position:fixed;left:50%;bottom:24px;transform:translateX(-50%);background:#232936;color:#fff;padding:10px 18px;border-radius:999px;font-size:14px;border:1px solid #3b4459;opacity:0;pointer-events:none;transition:opacity .2s}
#toast.show{opacity:1}
</style>
</head>
<body>
<div class="wrap">
  <div class="hd">
    <h1>BTV 诊断日志</h1>
    <span class="meta">精简摘要 ${digestKb} KB · 原始日志 ${rawKb} KB</span>
  </div>
  <div class="btns">
    <button class="btn btn-primary" id="btnCopy" onclick="copyCurrent()">一键复制精简摘要</button>
    <a class="btn btn-sec" href="$basePath/download">下载完整日志 (.txt)</a>
    <button class="btn btn-danger" onclick="clearLogs()">清空电视日志</button>
  </div>
  <div class="tabs">
    <button class="tab active" id="tabDigest" onclick="switchTab('digest')">精简摘要（推荐）</button>
    <button class="tab" id="tabRaw" onclick="switchTab('raw')">完整日志</button>
  </div>
  <pre id="boxDigest">$escapedDigest</pre>
  <pre id="boxRaw" style="display:none">正在加载完整日志...</pre>
</div>
<div id="toast"></div>
<script>
var currentTab = 'digest';
var rawLoaded = false;
function showToast(msg){
  var t = document.getElementById('toast');
  t.textContent = msg;
  t.className = 'show';
  clearTimeout(window._tt);
  window._tt = setTimeout(function(){ t.className = ''; }, 2200);
}
function switchTab(tab){
  currentTab = tab;
  document.getElementById('tabDigest').className = tab === 'digest' ? 'tab active' : 'tab';
  document.getElementById('tabRaw').className = tab === 'raw' ? 'tab active' : 'tab';
  document.getElementById('boxDigest').style.display = tab === 'digest' ? 'block' : 'none';
  document.getElementById('boxRaw').style.display = tab === 'raw' ? 'block' : 'none';
  document.getElementById('btnCopy').textContent = tab === 'digest' ? '一键复制精简摘要' : '一键复制完整日志';
  if(tab === 'raw' && !rawLoaded){
    fetch('$basePath/raw').then(function(r){ return r.text(); }).then(function(txt){
      document.getElementById('boxRaw').textContent = txt;
      rawLoaded = true;
    }).catch(function(){
      document.getElementById('boxRaw').textContent = '加载失败，请点击“下载完整日志”';
    });
  }
}
function copyTextFallback(text){
  var ta = document.createElement('textarea');
  ta.value = text;
  ta.setAttribute('readonly', '');
  ta.style.position = 'fixed';
  ta.style.top = '-9999px';
  document.body.appendChild(ta);
  ta.focus();
  ta.select();
  ta.setSelectionRange(0, text.length);
  var ok = false;
  try { ok = document.execCommand('copy'); } catch(e) { ok = false; }
  document.body.removeChild(ta);
  return ok;
}
function copyCurrent(){
  var el = document.getElementById(currentTab === 'digest' ? 'boxDigest' : 'boxRaw');
  var text = el.textContent || '';
  var label = currentTab === 'digest' ? '精简摘要' : '完整日志';
  if(navigator.clipboard && window.isSecureContext){
    navigator.clipboard.writeText(text).then(function(){
      showToast('已复制' + label + '，可直接粘贴发送');
    }).catch(function(){
      showToast(copyTextFallback(text) ? ('已复制' + label) : '复制受限，请直接点“下载完整日志”');
    });
  } else {
    showToast(copyTextFallback(text) ? ('已复制' + label + '，可直接粘贴发送') : '浏览器限制自动复制，请点“下载完整日志”');
  }
}
function clearLogs(){
  if(!confirm('确认清空电视上的诊断日志？')) return;
  fetch('$basePath/clear', { method: 'POST' }).then(function(){
    document.getElementById('boxDigest').textContent = '暂无诊断日志';
    document.getElementById('boxRaw').textContent = '暂无诊断日志';
    rawLoaded = true;
    showToast('已清空电视日志');
  }).catch(function(){
    showToast('清空失败，请检查电视是否还在扫码页');
  });
}
</script>
</body>
</html>"""
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    private fun getLocalIpv4(): String? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }
}
