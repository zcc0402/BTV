package com.bililitetv

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.bililitetv.data.AuthStorage
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.IpPreferenceDns
import com.bililitetv.network.SponsorBlockApi
import com.bililitetv.network.WbiSigner
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.RecommendFeedEngine
import com.bililitetv.util.TvChannelFeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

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
    }

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        authStorage = AuthStorage(this)
        httpClient = BiliHttpClient(authStorage)
        wbiSigner = WbiSigner(httpClient)
        biliApi = BiliApi(authStorage, httpClient, wbiSigner)
        sponsorBlockApi = SponsorBlockApi()
        recommendEngine = RecommendFeedEngine(authStorage)
    }

    override fun newImageLoader(): ImageLoader {
        val imageHttpClient = OkHttpClient.Builder()
            .dns(IpPreferenceDns(authStorage))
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
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_image_cache"))
                    .maxSizeBytes(200L * 1024 * 1024) // 200 MB cap for TV flash protection
                    .build()
            }
            .crossfade(true)
            .build()
    }
}
