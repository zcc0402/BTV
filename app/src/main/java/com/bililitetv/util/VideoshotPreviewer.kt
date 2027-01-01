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
 * 3-sheet RGB_565 LRU caching, safe decode bounds, and generation guards preventing
 * cross-episode cache pollution.
 */
class VideoshotPreviewer(private val httpClient: BiliHttpClient) {

    companion object {
        private const val MAX_SHEET_BYTES = 4 * 1024 * 1024
        private const val MAX_SHEET_PIXELS = 4096L * 4096L
        internal const val MAX_CACHED_SHEETS = 3

        internal data class SheetLocation(val sheetIdx: Int, val col: Int, val row: Int)

        internal fun resolveSheetLocation(
            timestampsSec: IntArray,
            targetSec: Int,
            xLen: Int,
            yLen: Int
        ): SheetLocation? {
            if (timestampsSec.isEmpty() || xLen <= 0 || yLen <= 0) return null
            var lo = 0
            var hi = timestampsSec.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (timestampsSec[mid] <= targetSec) lo = mid else hi = mid - 1
            }
            val perSheet = xLen * yLen
            val sheetIdx = lo / perSheet
            val localIdx = lo % perSheet
            return SheetLocation(sheetIdx, localIdx % xLen, localIdx / xLen)
        }
    }

    @Volatile
    private var meta: VideoshotMeta? = null

    private val generation = AtomicLong(0L)
    private val cachedSheets = LinkedHashMap<Int, Bitmap>(4, 0.75f, true)
    private val sheetLocks = ConcurrentHashMap<Int, Any>()

    @Synchronized
    fun reset(newMeta: VideoshotMeta?) {
        generation.incrementAndGet()
        meta = newMeta
        for (bmp in cachedSheets.values) {
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        cachedSheets.clear()
        sheetLocks.clear()
    }

    suspend fun getFrameAt(targetSec: Int): Bitmap? = withContext(Dispatchers.IO) {
        val gen = generation.get()
        val m = meta ?: return@withContext null
        if (m.imageUrls.isEmpty()) return@withContext null

        val loc = resolveSheetLocation(m.timestampsSec, targetSec, m.xLen, m.yLen)
            ?: return@withContext null
        val sheetUrl = m.imageUrls.getOrNull(loc.sheetIdx) ?: return@withContext null

        val sheet = loadSheet(gen, loc.sheetIdx, sheetUrl) ?: return@withContext null

        synchronized(this) {
            if (gen != generation.get() || sheet.isRecycled) return@withContext null
            val left = (loc.col * m.xSize).coerceIn(0, (sheet.width - 1).coerceAtLeast(0))
            val top = (loc.row * m.ySize).coerceIn(0, (sheet.height - 1).coerceAtLeast(0))
            val w = m.xSize.coerceAtMost(sheet.width - left)
            val h = m.ySize.coerceAtMost(sheet.height - top)
            if (w <= 0 || h <= 0) return@withContext null
            runCatching { Bitmap.createBitmap(sheet, left, top, w, h) }.getOrNull()
        }
    }

    private fun loadSheet(gen: Long, sheetIdx: Int, url: String): Bitmap? {
        synchronized(this) {
            if (gen != generation.get()) return null
            val existing = cachedSheets[sheetIdx]
            if (existing != null && !existing.isRecycled) {
                return existing
            }
        }
        val lock = sheetLocks.computeIfAbsent(sheetIdx) { Any() }
        synchronized(lock) {
            synchronized(this) {
                if (gen != generation.get()) return null
                val existing = cachedSheets[sheetIdx]
                if (existing != null && !existing.isRecycled) {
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
                    val decodeOpts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                        ?: return@use null
                    synchronized(this) {
                        // Drop stale in-flight download if user already switched episodes.
                        if (gen != generation.get()) {
                            bmp.recycle()
                            return@use null
                        }
                        val prev = cachedSheets.put(sheetIdx, bmp)
                        if (prev != null && prev !== bmp && !prev.isRecycled) {
                            runCatching { prev.recycle() }
                        }
                        while (cachedSheets.size > MAX_CACHED_SHEETS) {
                            val iter = cachedSheets.iterator()
                            val oldest = iter.next()
                            iter.remove()
                            if (!oldest.value.isRecycled) {
                                runCatching { oldest.value.recycle() }
                            }
                        }
                    }
                    bmp
                }
            }.getOrNull()
        }
    }

    fun release() {
        reset(null)
    }
}
