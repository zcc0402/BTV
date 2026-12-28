package com.bililitetv.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.bililitetv.model.VideoshotMeta
import com.bililitetv.network.BiliHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Loads Bilibili videoshot sprite sheets lazily with per-sheet deduplication,
 * safe decode bounds, and generation guards preventing cross-episode cache pollution.
 */
class VideoshotPreviewer(private val httpClient: BiliHttpClient) {

    companion object {
        private const val MAX_SHEET_BYTES = 4 * 1024 * 1024
        private const val MAX_SHEET_PIXELS = 4096L * 4096L
    }

    @Volatile
    private var meta: VideoshotMeta? = null

    private val generation = AtomicLong(0L)
    private var cachedSheetIndex: Int = -1
    private var cachedSheetBitmap: Bitmap? = null
    private val sheetLocks = ConcurrentHashMap<Int, Any>()

    @Synchronized
    fun reset(newMeta: VideoshotMeta?) {
        generation.incrementAndGet()
        meta = newMeta
        cachedSheetIndex = -1
        val old = cachedSheetBitmap
        cachedSheetBitmap = null
        if (old != null && !old.isRecycled) {
            runCatching { old.recycle() }
        }
        sheetLocks.clear()
    }

    suspend fun getFrameAt(targetSec: Int): Bitmap? = withContext(Dispatchers.IO) {
        val gen = generation.get()
        val m = meta ?: return@withContext null
        if (m.imageUrls.isEmpty() || m.timestampsSec.isEmpty() || m.xLen <= 0 || m.yLen <= 0) {
            return@withContext null
        }

        val frameIdx = findFrameIndex(m.timestampsSec, targetSec)
        val perSheet = m.xLen * m.yLen
        val sheetIdx = frameIdx / perSheet
        val localIdx = frameIdx % perSheet
        val sheetUrl = m.imageUrls.getOrNull(sheetIdx) ?: return@withContext null

        val sheet = loadSheet(gen, sheetIdx, sheetUrl) ?: return@withContext null
        if (gen != generation.get() || sheet.isRecycled) return@withContext null
        val col = localIdx % m.xLen
        val row = localIdx / m.xLen
        val left = (col * m.xSize).coerceIn(0, (sheet.width - 1).coerceAtLeast(0))
        val top = (row * m.ySize).coerceIn(0, (sheet.height - 1).coerceAtLeast(0))
        val w = m.xSize.coerceAtMost(sheet.width - left)
        val h = m.ySize.coerceAtMost(sheet.height - top)
        if (w <= 0 || h <= 0) return@withContext null

        synchronized(this) {
            if (gen != generation.get() || sheet.isRecycled) return@withContext null
            runCatching { Bitmap.createBitmap(sheet, left, top, w, h) }.getOrNull()
        }
    }

    private fun loadSheet(gen: Long, sheetIdx: Int, url: String): Bitmap? {
        synchronized(this) {
            if (gen != generation.get()) return null
            val existing = cachedSheetBitmap
            if (sheetIdx == cachedSheetIndex && existing != null && !existing.isRecycled) {
                return existing
            }
        }
        val lock = sheetLocks.computeIfAbsent(sheetIdx) { Any() }
        synchronized(lock) {
            synchronized(this) {
                if (gen != generation.get()) return null
                val existing = cachedSheetBitmap
                if (sheetIdx == cachedSheetIndex && existing != null && !existing.isRecycled) {
                    return existing
                }
            }
            return runCatching {
                httpClient.get(url).use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    if (bytes.isEmpty() || bytes.size > MAX_SHEET_BYTES) return@use null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || pixels > MAX_SHEET_PIXELS) {
                        return@use null
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                    synchronized(this) {
                        // Drop stale in-flight download if user already switched episodes.
                        if (gen != generation.get()) {
                            bmp.recycle()
                            return@use null
                        }
                        val prev = cachedSheetBitmap
                        cachedSheetBitmap = bmp
                        cachedSheetIndex = sheetIdx
                        if (prev != null && prev !== bmp && !prev.isRecycled) {
                            runCatching { prev.recycle() }
                        }
                    }
                    bmp
                }
            }.getOrNull()
        }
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
