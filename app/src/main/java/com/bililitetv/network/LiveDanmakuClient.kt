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
import java.util.Timer
import java.util.TimerTask
import java.util.zip.Inflater

/**
 * Lightweight Bilibili Live WebSocket danmaku client (op=7 auth, op=2 heartbeat, op=5 DANMU_MSG).
 */
class LiveDanmakuClient(
    private val okHttpClient: OkHttpClient,
    private val onDanmaku: (DanmakuItem) -> Unit
) {

    @Volatile
    private var closed = false
    private var webSocket: WebSocket? = null
    private var heartbeatTimer: Timer? = null

    fun connect(roomId: Long, uid: Long, info: LiveDanmuInfo) {
        disconnect()
        closed = false
        val req = Request.Builder()
            .url(info.wsUrl)
            .header("User-Agent", BiliHttpClient.USER_AGENT)
            .build()

        webSocket = okHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (closed) {
                    ws.cancel()
                    return
                }
                val authJson = JSONObject()
                    .put("uid", uid)
                    .put("roomid", roomId)
                    .put("protover", 2)
                    .put("platform", "web")
                    .put("type", 2)
                    .put("key", info.token)
                    .toString()
                ws.send(packPacket(op = 7, body = authJson.toByteArray(Charsets.UTF_8)).toByteString())
                startHeartbeat(ws)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (!closed) parseFrame(bytes.toByteArray())
            }
        })
    }

    fun disconnect() {
        closed = true
        heartbeatTimer?.cancel()
        heartbeatTimer = null
        runCatching {
            webSocket?.close(1000, "closed")
            webSocket?.cancel()
        }
        webSocket = null
    }

    private fun startHeartbeat(ws: WebSocket) {
        heartbeatTimer?.cancel()
        heartbeatTimer = Timer("LiveDmHeartbeat", true).apply {
            scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    runCatching {
                        ws.send(packPacket(op = 2, body = "[object Object]".toByteArray()).toByteString())
                    }
                }
            }, 25_000L, 30_000L)
        }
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

    private fun parseFrame(data: ByteArray) {
        var offset = 0
        while (offset + 16 <= data.size) {
            val buf = ByteBuffer.wrap(data, offset, 16)
            val packetLen = buf.int
            val headerLen = buf.short.toInt() and 0xFFFF
            val protoVer = buf.short.toInt() and 0xFFFF
            val op = buf.int
            if (packetLen <= headerLen || offset + packetLen > data.size) break

            val bodyStart = offset + headerLen
            val bodyLen = packetLen - headerLen
            if (op == 5) {
                when (protoVer) {
                    2 -> inflateZlib(data, bodyStart, bodyLen)?.let { parseFrame(it) }
                    0, 1 -> handleCommandJson(String(data, bodyStart, bodyLen, Charsets.UTF_8))
                }
            }
            offset += packetLen
        }
    }

    private fun handleCommandJson(raw: String) {
        runCatching {
            val root = JSONObject(raw)
            val cmd = root.optString("cmd")
            if (!cmd.startsWith("DANMU_MSG")) return
            val info = root.optJSONArray("info") ?: return
            val text = info.optString(1).trim()
            if (text.isBlank()) return
            val metaArr = info.optJSONArray(0)
            val rgb = metaArr?.optInt(3, 0xFFFFFF) ?: 0xFFFFFF
            onDanmaku(
                DanmakuItem(
                    timeSec = 0.0,
                    mode = 1,
                    color = (0xFF000000.toInt() or (rgb and 0xFFFFFF)),
                    text = text
                )
            )
        }
    }

    private fun inflateZlib(src: ByteArray, offset: Int, len: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(src, offset, len)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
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
