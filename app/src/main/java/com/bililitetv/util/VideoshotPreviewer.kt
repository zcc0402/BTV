package com.bililitetv.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.bililitetv.model.VideoshotMeta
import com.bililitetv.network.BiliHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Loads Bilibili videoshot sprite sheets lazily and crops exact seek-preview frames.
 */
class VideoshotPreviewer(private val httpClient: BiliHttpClient) {

    @Volatile
    private var meta: VideoshotMeta? = null

    private var cachedSheetIndex: Int = -1
    private var cachedSheetBitmap: Bitmap? = null

    @Synchronized
    fun reset(newMeta: VideoshotMeta?) {
        meta = newMeta
        cachedSheetIndex = -1
        cachedSheetBitmap = null
    }

    suspend fun getFrameAt(targetSec: Int): Bitmap? = withContext(Dispatchers.IO) {
        val m = meta ?: return@withContext null
        if (m.imageUrls.isEmpty() || m.timestampsSec.isEmpty() || m.xLen <= 0 || m.yLen <= 0) {
            return@withContext null
        }

        val frameIdx = findFrameIndex(m.timestampsSec, targetSec)
        val perSheet = m.xLen * m.yLen
        val sheetIdx = frameIdx / perSheet
        val localIdx = frameIdx % perSheet
        val sheetUrl = m.imageUrls.getOrNull(sheetIdx) ?: return@withContext null

        val sheet = loadSheet(sheetIdx, sheetUrl) ?: return@withContext null
        val col = localIdx % m.xLen
        val row = localIdx / m.xLen
        val left = (col * m.xSize).coerceIn(0, (sheet.width - 1).coerceAtLeast(0))
        val top = (row * m.ySize).coerceIn(0, (sheet.height - 1).coerceAtLeast(0))
        val w = m.xSize.coerceAtMost(sheet.width - left)
        val h = m.ySize.coerceAtMost(sheet.height - top)
        if (w <= 0 || h <= 0) return@withContext null

        runCatching { Bitmap.createBitmap(sheet, left, top, w, h) }.getOrNull()
    }

    private fun loadSheet(sheetIdx: Int, url: String): Bitmap? {
        synchronized(this) {
            if (sheetIdx == cachedSheetIndex && cachedSheetBitmap != null) {
                return cachedSheetBitmap
            }
        }
        return runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                synchronized(this) {
                    cachedSheetBitmap = bmp
                    cachedSheetIndex = sheetIdx
                }
                bmp
            }
        }.getOrNull()
    }

    private fun findFrameIndex(ts: IntArray, targetSec: Int): Int {
        var lo = 0
        var hi = ts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (ts[mid] <= targetSec) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun release() {
        reset(null)
    }
}
