package com.bililitetv.network

import com.bililitetv.model.DanmakuItem

/**
 * Zero-dependency Protobuf wire-format parser for Bilibili DmSegMobileReply (/x/v2/dm/web/seg.so).
 * Avoids Gradle protoc plugin issues while delivering full segmented danmaku for long videos.
 */
object ProtobufDanmakuParser {

    fun parseSegment(bytes: ByteArray): List<DanmakuItem> {
        val result = mutableListOf<DanmakuItem>()
        var idx = 0
        while (idx < bytes.size) {
            val (tag, nextIdx) = readVarint(bytes, idx)
            if (nextIdx <= idx) break
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum == 1 && wireType == 2) {
                val (len, bodyStart) = readVarint(bytes, idx)
                val remaining = (bytes.size - bodyStart).toLong()
                if (len < 0L || len > remaining) break
                val end = bodyStart + len.toInt()
                parseElem(bytes, bodyStart, end)?.let { result.add(it) }
                if (end <= idx) break
                idx = end
            } else {
                val next = skipField(bytes, idx, wireType)
                if (next <= idx) break
                idx = next
            }
        }
        return result.sortedBy { it.timeSec }
    }

    private fun parseElem(bytes: ByteArray, start: Int, end: Int): DanmakuItem? {
        var idx = start
        var progressMs = 0L
        var mode = 1
        var color = 0xFFFFFF
        var content = ""

        while (idx < end) {
            val (tag, nextIdx) = readVarint(bytes, idx)
            if (nextIdx <= idx) break
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNum == 2 && wireType == 0 -> {
                    val (v, n) = readVarint(bytes, idx)
                    progressMs = v
                    idx = n
                }
                fieldNum == 3 && wireType == 0 -> {
                    val (v, n) = readVarint(bytes, idx)
                    mode = v.toInt()
                    idx = n
                }
                fieldNum == 5 && wireType == 0 -> {
                    val (v, n) = readVarint(bytes, idx)
                    color = v.toInt()
                    idx = n
                }
                fieldNum == 7 && wireType == 2 -> {
                    val (len, s) = readVarint(bytes, idx)
                    val remaining = (end - s).toLong()
                    if (len < 0L || s > end || len > remaining) break
                    val e = s + len.toInt()
                    content = String(bytes, s, e - s, Charsets.UTF_8).trim()
                    if (e <= idx) break
                    idx = e
                }
                else -> {
                    val next = skipField(bytes, idx, wireType)
                    if (next <= idx) break
                    idx = next
                }
            }
        }
        if (content.isBlank()) return null
        return DanmakuItem(
            timeSec = progressMs / 1000.0,
            mode = mode,
            color = (0xFF000000.toInt() or (color and 0xFFFFFF)),
            text = content
        )
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int> {
        var shift = 0
        var value = 0L
        var i = start
        while (i < bytes.size && shift < 64) {
            val b = bytes[i++].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return value to i
    }

    private fun skipField(bytes: ByteArray, start: Int, wireType: Int): Int = when (wireType) {
        0 -> readVarint(bytes, start).second
        1 -> (start + 8).coerceAtMost(bytes.size)
        2 -> {
            val (len, s) = readVarint(bytes, start)
            val remaining = (bytes.size - s).toLong()
            if (len < 0L || len > remaining) bytes.size else s + len.toInt()
        }
        5 -> (start + 4).coerceAtMost(bytes.size)
        else -> bytes.size
    }
}
