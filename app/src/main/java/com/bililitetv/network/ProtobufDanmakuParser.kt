package com.bililitetv.network

import com.bililitetv.model.DanmakuItem

/**
 * Zero-dependency Protobuf wire-format parser for Bilibili DmSegMobileReply (/x/v2/dm/web/seg.so).
 * Uses a single reusable cursor to avoid per-varint Pair/Long/Int boxing during video playback.
 */
object ProtobufDanmakuParser {

    private class Cursor(var pos: Int = 0, var value: Long = 0L)

    fun parseSegment(bytes: ByteArray): List<DanmakuItem> {
        if (bytes.isEmpty()) return emptyList()
        val result = ArrayList<DanmakuItem>(64)
        val cursor = Cursor()
        val size = bytes.size
        while (cursor.pos < size) {
            val tagStart = cursor.pos
            if (!readVarint(bytes, cursor, size) || cursor.pos <= tagStart) break
            val tag = cursor.value
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum == 1 && wireType == 2) {
                val lenStart = cursor.pos
                if (!readVarint(bytes, cursor, size) || cursor.pos <= lenStart) break
                val len = cursor.value
                val bodyStart = cursor.pos
                val remaining = (size - bodyStart).toLong()
                if (len < 0L || len > remaining) break
                val end = bodyStart + len.toInt()
                parseElem(bytes, bodyStart, end, cursor)?.let { result.add(it) }
                if (end <= lenStart) break
                cursor.pos = end
            } else {
                val skipStart = cursor.pos
                val next = skipField(bytes, cursor, wireType, size)
                if (next <= skipStart) break
                cursor.pos = next
            }
        }
        result.sortBy { it.timeSec }
        return result
    }

    private fun parseElem(bytes: ByteArray, start: Int, end: Int, cursor: Cursor): DanmakuItem? {
        cursor.pos = start
        var progressMs = 0L
        var mode = 1
        var color = 0xFFFFFF
        var content = ""

        while (cursor.pos < end) {
            val tagStart = cursor.pos
            if (!readVarint(bytes, cursor, end) || cursor.pos <= tagStart || cursor.pos > end) break
            val tag = cursor.value
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNum == 2 && wireType == 0 -> {
                    val vStart = cursor.pos
                    if (!readVarint(bytes, cursor, end) || cursor.pos <= vStart || cursor.pos > end) break
                    progressMs = cursor.value
                }
                fieldNum == 3 && wireType == 0 -> {
                    val vStart = cursor.pos
                    if (!readVarint(bytes, cursor, end) || cursor.pos <= vStart || cursor.pos > end) break
                    mode = cursor.value.toInt()
                }
                fieldNum == 5 && wireType == 0 -> {
                    val vStart = cursor.pos
                    if (!readVarint(bytes, cursor, end) || cursor.pos <= vStart || cursor.pos > end) break
                    color = cursor.value.toInt()
                }
                fieldNum == 7 && wireType == 2 -> {
                    val lenStart = cursor.pos
                    if (!readVarint(bytes, cursor, end) || cursor.pos <= lenStart || cursor.pos > end) break
                    val len = cursor.value
                    val s = cursor.pos
                    val remaining = (end - s).toLong()
                    if (len < 0L || len > remaining) break
                    val e = s + len.toInt()
                    content = String(bytes, s, e - s, Charsets.UTF_8).trim()
                    if (e <= lenStart) break
                    cursor.pos = e
                }
                else -> {
                    val skipStart = cursor.pos
                    val next = skipField(bytes, cursor, wireType, end)
                    if (next <= skipStart || next > end) break
                    cursor.pos = next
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

    private fun readVarint(bytes: ByteArray, cursor: Cursor, limit: Int): Boolean {
        val safeLimit = limit.coerceAtMost(bytes.size)
        var shift = 0
        var value = 0L
        var i = cursor.pos
        if (i >= safeLimit) return false
        while (i < safeLimit && shift < 64) {
            val b = bytes[i++].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        cursor.value = value
        cursor.pos = i
        return true
    }

    private fun skipField(bytes: ByteArray, cursor: Cursor, wireType: Int, limit: Int): Int {
        val safeLimit = limit.coerceAtMost(bytes.size)
        return when (wireType) {
            0 -> {
                readVarint(bytes, cursor, safeLimit)
                cursor.pos
            }
            1 -> (cursor.pos + 8).coerceAtMost(safeLimit)
            2 -> {
                if (!readVarint(bytes, cursor, safeLimit)) return safeLimit
                val len = cursor.value
                val s = cursor.pos
                val remaining = (safeLimit - s).toLong()
                if (len < 0L || s > safeLimit || len > remaining) safeLimit else s + len.toInt()
            }
            5 -> (cursor.pos + 4).coerceAtMost(safeLimit)
            else -> safeLimit
        }
    }
}
