package com.bililitetv

import android.app.Application
import android.os.Handler
import android.os.Looper
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.bililitetv.data.AuthStorage
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.SponsorBlockApi
import com.bililitetv.network.WbiSigner
import com.bililitetv.ui.TvToast
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.RecommendFeedEngine
import com.bililitetv.util.TvChannelFeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import java.util.concurrent.TimeUnit

class BiliApp : Application(), ImageLoaderFactory {

    companion object {
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        lateinit var authStorage: AuthStorage
            private set
        lateinit var httpClient: BiliHttpClient
            private set
        lateinit var wbiSigner: WbiSigner
            private set
        lateinit var biliApi: BiliApi
            private set
        lateinit var sponsorBlockApi: SponsorBlockApi
            private set
        val tvChannelFeed = TvChannelFeed()
        lateinit var recommendEngine: RecommendFeedEngine
            private set

        private val homeFeedPreloadLatch = java.util.concurrent.CountDownLatch(1)
        @Volatile
        private var homeFeedPreloadAccountKey: String = ""
        @Volatile
        private var homeFeedPreloadSnapshot: com.bililitetv.util.HomeFeedDiskCache.Snapshot? = null

        internal fun awaitPreloadedHomeFeed(
            accountKey: String,
            timeoutMs: Long = 120L
        ): Pair<Boolean, com.bililitetv.util.HomeFeedDiskCache.Snapshot?> {
            if (homeFeedPreloadAccountKey != accountKey) return false to null
            val ready = runCatching {
                homeFeedPreloadLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            return if (ready) {
                val snap = homeFeedPreloadSnapshot
                homeFeedPreloadSnapshot = null
                homeFeedPreloadAccountKey = ""
                true to snap
            } else {
                false to null
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        authStorage = AuthStorage(this)
        httpClient = BiliHttpClient(authStorage)
        wbiSigner = WbiSigner(httpClient, authStorage)
        biliApi = BiliApi(authStorage, httpClient, wbiSigner).apply {
            onRiskControlAlert = { code, msg ->
                CrashLogger.logError("RISK", "Bili risk control code=$code: $msg")
                Handler(Looper.getMainLooper()).post {
                    TvToast.show(this@BiliApp, msg, 3600L)
                }
            }
        }
        sponsorBlockApi = SponsorBlockApi(httpClient.sharedBaseClient)
        recommendEngine = RecommendFeedEngine(authStorage)
        com.bililitetv.util.StreamPrefetchCache.onStreamCached = { info ->
            httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
        }
        com.bililitetv.util.LiveStreamPrefetchCache.onLiveStreamCached = { info ->
            val targetUrl = info.urls.firstOrNull().orEmpty().ifBlank { info.url }
            if (targetUrl.isNotBlank()) {
                httpClient.prewarmMediaConnection(targetUrl, BiliHttpClient.LIVE_REFERER)
            }
        }
        val preloadKey = authStorage.dedeUserId.ifBlank { "guest" }
        homeFeedPreloadAccountKey = preloadKey
        appScope.launch {
            try {
                homeFeedPreloadSnapshot = com.bililitetv.util.HomeFeedDiskCache.load(cacheDir, preloadKey)
            } finally {
                homeFeedPreloadLatch.countDown()
            }
        }
        appScope.launch {
            runCatching { coil.Coil.imageLoader(this@BiliApp) }
        }
appScope.launch {
wbiSigner.prewarm()
}
    }

    override fun newImageLoader(): ImageLoader {
        // Dedicated high-concurrency image Dispatcher so 12-16 TV grid covers + avatars
        // load simultaneously from i0/i1/i2.hdslb.com instead of queueing at 5 per host.
        val imageDispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 24
        }
        val imageHttpClient = httpClient.sharedBaseClient.newBuilder()
            .dispatcher(imageDispatcher)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", BiliHttpClient.USER_AGENT)
                    .header("Referer", BiliHttpClient.REFERER)
                    .build()
                chain.proceed(req)
            }
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(imageHttpClient)
            .allowRgb565(true)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.30)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_image_cache"))
                    .maxSizeBytes(220L * 1024 * 1024) // 220 MB cap for TV flash protection
                    .build()
            }
            .crossfade(false)
            .build()
    }
}
