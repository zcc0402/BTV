package com.bililitetv.network

import com.bililitetv.model.DanmakuItem
import com.bililitetv.model.LiveDanmuInfo
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/**
 * Resilient Bilibili Live WebSocket danmaku client:
 * - Synchronized connect/disconnect lifecycle (prevents orphan heartbeat timer leaks)
 * - Automatic exponential-backoff reconnect on WebSocket failure/drop (up to 3 retries)
 * - 4MB decompression circuit breaker to prevent OOM on malformed zlib frames
 */
class LiveDanmakuClient(
    private val okHttpClient: OkHttpClient,
    private val onDanmaku: (DanmakuItem) -> Unit
) {

    companion object {
        private const val MAX_INFLATE_BYTES = 4 * 1024 * 1024
        private const val MAX_RECONNECT_ATTEMPTS = 8

        internal fun isLikelyDanmuCommand(raw: String): Boolean = raw.contains("\"DANMU_MSG")

        internal fun readIntBE(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)

        internal fun readShortBE(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or
                (data[offset + 1].toInt() and 0xFF)
    }

    private val stateLock = Any()

    @Volatile
    private var closed = false
    private var webSocket: WebSocket? = null
    private var scheduler: java.util.concurrent.ScheduledExecutorService? = null

    private fun ensureSchedulerLocked(): java.util.concurrent.ScheduledExecutorService {
        val current = scheduler
        if (current != null && !current.isShutdown) return current
        return Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "LiveDmScheduler").apply { isDaemon = true }
        }.also { scheduler = it }
    }
    private var sessionGen: Long = 0L
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var reconnectCount = 0
    private var lastRoomId = 0L
    private var lastUid = 0L
    private var lastInfo: LiveDanmuInfo? = null

    fun connect(roomId: Long, uid: Long, info: LiveDanmuInfo) {
        synchronized(stateLock) {
            disconnectLocked()
            closed = false
            reconnectCount = 0
            lastRoomId = roomId
            lastUid = uid
            lastInfo = info
            openSocketLocked(roomId, uid, info)
        }
    }

    fun disconnect() {
        synchronized(stateLock) {
            disconnectLocked()
            runCatching { scheduler?.shutdownNow() }
            scheduler = null
        }
    }

    private fun disconnectLocked() {
        closed = true
        sessionGen += 1L
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        reconnectFuture?.cancel(false)
        reconnectFuture = null
        runCatching {
            webSocket?.close(1000, "closed")
            webSocket?.cancel()
        }
        webSocket = null
    }

    private fun openSocketLocked(roomId: Long, uid: Long, info: LiveDanmuInfo) {
        val req = Request.Builder()
            .url(info.wsUrl)
            .header("User-Agent", BiliHttpClient.USER_AGENT)
            .build()

        webSocket = okHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(stateLock) {
                    if (closed || this@LiveDanmakuClient.webSocket !== webSocket) {
                        webSocket.cancel()
                        return
                    }
                    reconnectCount = 0
                    val authJson = JSONObject()
                        .put("uid", uid)
                        .put("roomid", roomId)
                        .put("protover", 2)
                        .put("platform", "web")
                        .put("type", 2)
                        .put("key", info.token)
                        .toString()
                    webSocket.send(packPacket(op = 7, body = authJson.toByteArray(Charsets.UTF_8)).toByteString())
                    startHeartbeatLocked(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!closed && this@LiveDanmakuClient.webSocket === webSocket) {
                    parseFrame(bytes.toByteArray())
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduleReconnectIfNeeded(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnectIfNeeded(webSocket)
            }
        })
    }

    private fun scheduleReconnectIfNeeded(failedSocket: WebSocket) {
        synchronized(stateLock) {
            if (closed || this.webSocket !== failedSocket) return
            heartbeatFuture?.cancel(false)
            heartbeatFuture = null
            if (reconnectCount >= MAX_RECONNECT_ATTEMPTS) return
            val info = lastInfo ?: return
            reconnectCount += 1
            val expectedGen = sessionGen
            val delayMs = ((1L shl reconnectCount.coerceAtMost(4)) * 1500L).coerceAtMost(30_000L)
            reconnectFuture?.cancel(false)
            reconnectFuture = ensureSchedulerLocked().schedule({
                synchronized(stateLock) {
                    if (!closed && sessionGen == expectedGen) {
                        openSocketLocked(lastRoomId, lastUid, info)
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun startHeartbeatLocked(ws: WebSocket) {
        val expectedGen = sessionGen
        heartbeatFuture?.cancel(false)
        heartbeatFuture = ensureSchedulerLocked().scheduleAtFixedRate({
            val active = synchronized(stateLock) { !closed && sessionGen == expectedGen && webSocket === ws }
            if (!active) return@scheduleAtFixedRate
            val sent = runCatching {
                ws.send(packPacket(op = 2, body = "[object Object]".toByteArray()).toByteString())
            }.getOrDefault(false)
            if (!sent) {
                runCatching { ws.cancel() }
                scheduleReconnectIfNeeded(ws)
            }
        }, 25_000L, 30_000L, TimeUnit.MILLISECONDS)
    }

    private fun packPacket(op: Int, body: ByteArray): ByteArray {
        val totalLen = 16 + body.size
        val buf = ByteBuffer.allocate(totalLen)
        buf.putInt(totalLen)
        buf.putShort(16)
        buf.putShort(1)
        buf.putInt(op)
        buf.putInt(1)
        buf.put(body)
        return buf.array()
    }

    private fun parseFrame(data: ByteArray, depth: Int = 0) {
        if (depth > 4) return
        var offset = 0
        while (offset + 16 <= data.size) {
            val packetLen = readIntBE(data, offset)
            val headerLen = readShortBE(data, offset + 4)
            val protoVer = readShortBE(data, offset + 6)
            val op = readIntBE(data, offset + 8)
            if (packetLen <= headerLen || offset + packetLen > data.size) break

            val bodyStart = offset + headerLen
            val bodyLen = packetLen - headerLen
            if (op == 5) {
                when (protoVer) {
                    2 -> inflateZlib(data, bodyStart, bodyLen)?.let { parseFrame(it, depth + 1) }
                    0, 1 -> handleCommandJson(String(data, bodyStart, bodyLen, Charsets.UTF_8))
                }
            }
            offset += packetLen
        }
    }

    private fun handleCommandJson(raw: String) {
        if (!isLikelyDanmuCommand(raw)) return
        runCatching {
            val root = JSONObject(raw)
            val cmd = root.optString("cmd")
            if (!cmd.startsWith("DANMU_MSG")) return
            val info = root.optJSONArray("info") ?: return
            val text = info.optString(1).trim()
            if (text.isBlank()) return
            val metaArr = info.optJSONArray(0)
            val rgb = metaArr?.optInt(3, 0xFFFFFF) ?: 0xFFFFFF
            val userArr = info.optJSONArray(2)
            val senderUid = userArr?.optLong(0, 0L) ?: 0L
            val senderName = userArr?.optString(1).orEmpty().trim()
            onDanmaku(
                DanmakuItem(
                    timeSec = 0.0,
                    mode = 1,
                    color = (0xFF000000.toInt() or (rgb and 0xFFFFFF)),
                    text = text,
                    senderUid = senderUid,
                    senderName = senderName
                )
            )
        }
    }

    private fun inflateZlib(src: ByteArray, offset: Int, len: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(src, offset, len)
            val out = ByteArrayOutputStream((len * 3).coerceIn(1024, 65536))
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += n
                    if (total > MAX_INFLATE_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }
}
