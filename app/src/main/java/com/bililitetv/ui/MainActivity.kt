package com.bililitetv.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil.imageLoader
import coil.load
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.transform.CircleCropTransformation
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivityMainBinding
import com.bililitetv.model.AuthExpiredException
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.model.FavFolder
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.AmbientBackdropHelper
import com.bililitetv.util.FeedSnapshotStack
import com.bililitetv.util.ImageUrlOptimizer
import com.bililitetv.util.TabBoundaryHelper
import com.bililitetv.util.UpdateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private var cachedRecommendItems: List<VideoItem> = emptyList()
        private const val LIVE_CACHE_TTL_MS = 3L * 60_000L
        private const val DEFAULT_CACHE_TTL_MS = 10L * 60_000L
        private const val PREFETCH_COVER_LIMIT = 16
        private val DYNAMIC_FILTER_CHIPS = listOf("全部")

internal fun limitPrefetchTargets(targets: List<Pair<Int, Int>>, maxCount: Int = 3): List<Pair<Int, Int>> = targets.distinct().take(maxCount.coerceAtLeast(0))

        internal fun nextSectionOrdinal(currentOrdinal: Int, totalSections: Int, delta: Int): Int {
            if (totalSections <= 1) return 0
            return (currentOrdinal + delta).mod(totalSections)
        }

        internal fun clampRestoreFocusPos(requestedPos: Int, itemCount: Int): Int {
            if (itemCount <= 0) return -1
            return requestedPos.coerceIn(0, itemCount - 1)
        }

        internal fun shouldShowUndoButton(historySize: Int): Boolean = historySize > 0

        private const val TAB_META_TTL_MS = 5L * 60_000L

        internal fun shouldRefreshMetaCache(
            hasCachedItems: Boolean,
            syncedAtMs: Long,
            nowMs: Long,
            ttlMs: Long = TAB_META_TTL_MS
        ): Boolean {
            if (!hasCachedItems || syncedAtMs <= 0L) return true
            val age = nowMs - syncedAtMs
            return age < 0L || age >= ttlMs
        }
    }

    private enum class Section { RECOMMEND, DISCOVER, DYNAMIC, BANGUMI, LIVE, LIBRARY }

    private lateinit var binding: ActivityMainBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private lateinit var adapter: VideoCardAdapter
    private lateinit var ambientBackdrop: AmbientBackdropHelper
    private lateinit var subTabAdapter: ChipAdapter
    private lateinit var topSectionTabMap: Map<View, Section>

    private var currentSection = Section.RECOMMEND
    private var discoverSubIndex = 0 // 0 = 热门, 1..N = PartitionCatalog
    private var dynamicUps: List<Pair<Long, String>> = emptyList()
    private var selectedDynamicUpMid = 0L
    private var dynamicTypeFilter = "all" // "all" | "video" | "opus"
    private var bangumiSubIndex = 0
    private var liveSubIndex = 0
    private var liveAreaTabs: List<com.bililitetv.model.LiveAreaTab> = com.bililitetv.network.BiliLiveApi.DEFAULT_AREA_TABS
    private var liveAreasSynced = false
    private var librarySubIndex = 0 // 0 = 历史, 1 = 稍后再看, 2 = 我的关注, 3+ = 收藏夹
    private var favFolders: List<FavFolder> = emptyList()
    private var dynamicUpsSyncedAtMs: Long = 0L
    private var favFoldersSyncedAtMs: Long = 0L
    private var syncedMetaAccountKey: String = ""

    private var pageIndex = 1
    private var dynamicOffset = ""
    private var historyMax = 0L
    private var historyViewAt = 0L
    private var isLoading = false
    private var hasMore = true
    private var isOpeningBangumi = false
    private var loadJob: Job? = null
    private var loadSeq: Long = 0L
    private var prefetchJob: Job? = null
    private var focusStreamPrefetchJob: Job? = null
    private var silentRefreshJob: Job? = null
    private var tvChannelLaunchJob: Job? = null
    private var pendingTopTabRunnable: Runnable? = null
    private var lastBackPressMs = 0L
    private var recommendLastFocusedPos = 0

    private data class TabCacheEntry(
        val items: List<VideoItem>,
        val pageIndex: Int,
        val dynamicOffset: String,
        val historyMax: Long,
        val historyViewAt: Long,
        val hasMore: Boolean,
        var lastFocusedPos: Int = 0,
        val cachedAtMs: Long = SystemClock.elapsedRealtime()
    )

    private val tabCache = HashMap<String, TabCacheEntry>()
    private var suppressCacheOnNextReload = false
    private var needsHistoryRefreshOnResume = false

    private fun dynamicTypeLabel(): String = when (dynamicTypeFilter) {
        "video" -> "视频 ▾"
        "opus" -> "图文 ▾"
        else -> "全部 ▾"
    }

    private fun updateDynamicTypeToggleUi() {
        val show = currentSection == Section.DYNAMIC
        binding.btnDynamicTypeToggle.visibility = if (show) View.VISIBLE else View.GONE
        binding.viewDynamicFilterDivider.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            binding.btnDynamicTypeToggle.text = dynamicTypeLabel()
        }
    }

    private fun currentDynamicChipIndex(): Int {
        if (selectedDynamicUpMid > 0L) {
            val upIdx = dynamicUps.indexOfFirst { it.first == selectedDynamicUpMid }
            if (upIdx >= 0) return upIdx + DYNAMIC_FILTER_CHIPS.size
        }
        return 0
    }

    private fun tabCacheKeyFor(section: Section, subIdx: Int = 0): String = when (section) {
        Section.RECOMMEND -> "RECOMMEND"
        Section.DISCOVER -> "DISCOVER_$subIdx"
        Section.DYNAMIC -> {
            val mid = if (subIdx <= 0) 0L else (dynamicUps.getOrNull(subIdx - DYNAMIC_FILTER_CHIPS.size)?.first ?: 0L)
            "DYNAMIC_${dynamicTypeFilter}_$mid"
        }
        Section.BANGUMI -> "BANGUMI_$subIdx"
        Section.LIVE -> "LIVE_$subIdx"
        Section.LIBRARY -> "LIBRARY_$subIdx"
    }

    private fun currentTabCacheKey(): String = when (currentSection) {
        Section.RECOMMEND -> "RECOMMEND"
        Section.DISCOVER -> "DISCOVER_$discoverSubIndex"
        Section.DYNAMIC -> "DYNAMIC_${dynamicTypeFilter}_$selectedDynamicUpMid"
        Section.BANGUMI -> "BANGUMI_$bangumiSubIndex"
        Section.LIVE -> "LIVE_$liveSubIndex"
        Section.LIBRARY -> "LIBRARY_$librarySubIndex"
    }

    private fun cacheTtlFor(section: Section): Long =
        if (section == Section.LIVE) LIVE_CACHE_TTL_MS else DEFAULT_CACHE_TTL_MS

    private fun saveCurrentTabCache() {
        val items = adapter.currentItems()
        if (items.isEmpty()) return
        val key = currentTabCacheKey()
        val existing = tabCache[key]
        tabCache[key] = TabCacheEntry(
            items = items,
            pageIndex = pageIndex,
            dynamicOffset = dynamicOffset,
            historyMax = historyMax,
            historyViewAt = historyViewAt,
            hasMore = hasMore,
            lastFocusedPos = existing?.lastFocusedPos ?: 0,
            cachedAtMs = SystemClock.elapsedRealtime()
        )
    }

    private var pendingFocusContentAfterLoad = false
    private var pendingRestoreGridPos = 0
    private var coldStartAtMs: Long = 0L
    private var loggedColdStartPerf: Boolean = false
    private val prefetchedCoverUrls = LinkedHashSet<String>()
    private val recommendHistory = FeedSnapshotStack<VideoItem>(maxDepth = 10)

    private fun currentAccountKey(): String = authStorage.dedeUserId.ifBlank { "guest" }

    private val subScreenLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            updateAccountLabel()
            if (res.resultCode == RESULT_OK) reloadCurrentSection()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        coldStartAtMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        setupLists()
        setupTopNav()
        setupBackNavigation()
        updateAccountLabel()

        // Warm buvid4 in the background without blocking first-screen render or recommend feed fetch.
        if (authStorage.buvid4.isBlank()) {
            lifecycleScope.launch { biliApi.ensureBuvid() }
        }
        val diskSnap = if (cachedRecommendItems.isEmpty()) {
            val accountKey = currentAccountKey()
            val (preloaded, snap) = BiliApp.awaitPreloadedHomeFeed(accountKey)
            if (preloaded) snap else com.bililitetv.util.HomeFeedDiskCache.load(cacheDir, accountKey)
        } else null
        if (cachedRecommendItems.isNotEmpty() || diskSnap != null) {
            val perfSource = if (cachedRecommendItems.isNotEmpty()) "memory_cache" else "disk_cache"
            if (diskSnap != null) {
                cachedRecommendItems = diskSnap.items
            }
            currentSection = Section.RECOMMEND
            binding.navRecommend.isSelected = true
            binding.layoutSubBar.visibility = View.GONE
            binding.rvFavFolders.visibility = View.GONE
            binding.layoutSkeleton.visibility = View.GONE
            binding.rvVideos.visibility = View.VISIBLE
            binding.tvSectionHint.text = "推荐 · 菜单键刷新"
            adapter.submitNewList(cachedRecommendItems)
            logColdStartFirstFeedIfNeeded(perfSource, cachedRecommendItems.size)
            prefetchCovers(cachedRecommendItems)
            postFocusIfAlive(binding.rvVideos) {
                binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.navRecommend.requestFocus()
            }
            scheduleNeighborTabPrefetch()
            if (diskSnap != null && System.currentTimeMillis() - diskSnap.savedAtMs >= com.bililitetv.util.HomeFeedDiskCache.STALE_REFRESH_MS) {
                silentRefreshRecommendAfterDiskColdStart()
            }
        } else {
            binding.navRecommend.requestFocus()
            selectSection(Section.RECOMMEND)
        }

        // Stagger non-critical startup network checks so first-screen feed + covers own full bandwidth.
        lifecycleScope.launch {
            kotlinx.coroutines.delay(1500L)
            if (!isFinishing && !isDestroyed) checkCookieHealthSilently()
            kotlinx.coroutines.delay(1000L)
            if (!isFinishing && !isDestroyed) checkForUpdatesSilently(force = true)
        }
    }

    private fun logColdStartFirstFeedIfNeeded(source: String, count: Int) {
        if (loggedColdStartPerf || count <= 0 || coldStartAtMs <= 0L) return
        loggedColdStartPerf = true
        val elapsed = SystemClock.elapsedRealtime() - coldStartAtMs
        Log.i("BTV_PERF", "cold_start_first_feed_ms=$elapsed source=$source items=$count")
    }

    private fun scheduleFocusStreamPrefetch(item: VideoItem) {
        focusStreamPrefetchJob?.cancel()
        if (item.roomId > 0L) {
            val targetRoomId = item.roomId
            val liveQn = 10000
            if (com.bililitetv.util.LiveStreamPrefetchCache.containsFresh(targetRoomId, liveQn)) return
            focusStreamPrefetchJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(260L)
                if (isFinishing || isDestroyed) return@launch
                if (com.bililitetv.util.LiveStreamPrefetchCache.containsFresh(targetRoomId, liveQn)) return@launch
                runCatching {
                    val info = biliApi.fetchLiveStreamInfo(targetRoomId, liveQn)
                    if (!isFinishing && !isDestroyed && info.liveStatus != 0) {
                        com.bililitetv.util.LiveStreamPrefetchCache.put(targetRoomId, liveQn, info)
                        BiliApp.httpClient.prewarmMediaConnection(info.url, com.bililitetv.network.BiliHttpClient.LIVE_REFERER)
                    }
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                }
            }
            return
        }
        if (item.seasonId > 0L) return
        if (!item.bvid.startsWith("BV", ignoreCase = true)) return
        val qn = authStorage.preferredQn
        if (item.cid > 0L && com.bililitetv.util.StreamPrefetchCache.containsFresh(item.bvid, item.cid, qn)) return
        if (item.cid <= 0L && com.bililitetv.util.StreamPrefetchCache.containsFreshForBvid(item.bvid, qn)) return
        focusStreamPrefetchJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(260L)
            if (isFinishing || isDestroyed) return@launch
            runCatching {
                val resolvedCid = if (item.cid > 0L) item.cid else biliApi.fetchVideoDetail(item.bvid).cid
                if (resolvedCid <= 0L || isFinishing || isDestroyed) return@runCatching
                if (com.bililitetv.util.StreamPrefetchCache.containsFresh(item.bvid, resolvedCid, qn)) return@runCatching
                val info = biliApi.fetchPlayStream(item.bvid, resolvedCid, qn)
                if (!isFinishing && !isDestroyed) {
                    com.bililitetv.util.StreamPrefetchCache.put(item.bvid, resolvedCid, qn, info)
                    BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
            }
        }
    }

    private fun enqueueCoverPrefetch(rawCoverUrl: String) {
        val cover = ImageUrlOptimizer.forCardCover(rawCoverUrl)
        if (cover.isBlank() || !prefetchedCoverUrls.add(cover)) return
        if (prefetchedCoverUrls.size > 256) {
            val iter = prefetchedCoverUrls.iterator()
            repeat(64) { if (iter.hasNext()) { iter.next(); iter.remove() } }
        }
        applicationContext.imageLoader.enqueue(
            ImageRequest.Builder(applicationContext)
                .data(cover)
                .size(VideoCardAdapter.COVER_WIDTH, VideoCardAdapter.COVER_HEIGHT)
                .allowRgb565(true)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED)
                .build()
        )
    }

    private fun prefetchCovers(items: List<VideoItem>, limit: Int = PREFETCH_COVER_LIMIT) {
        if (isFinishing || isDestroyed || items.isEmpty()) return
        items.take(limit).forEach { item -> enqueueCoverPrefetch(item.coverUrl) }
    }

    private fun prefetchCoversAhead(focusedPos: Int) {
        if (isFinishing || isDestroyed || focusedPos < 0) return
        val items = adapter.currentItems()
        if (items.isEmpty()) return
        val span = (binding.rvVideos.layoutManager as? GridLayoutManager)?.spanCount ?: 4
        val start = focusedPos + 1
        val end = (start + span * 2).coerceAtMost(items.size)
        for (i in start until end) {
            enqueueCoverPrefetch(items[i].coverUrl)
        }
    }

    private fun silentRefreshRecommendAfterDiskColdStart() {
        silentRefreshJob?.cancel()
        silentRefreshJob = lifecycleScope.launch {
            val fresh = runCatching { fetchFirstPageForPrefetch(Section.RECOMMEND, 0) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull().orEmpty()
            if (fresh.isEmpty() || isFinishing || isDestroyed) return@launch
            com.bililitetv.util.HomeFeedDiskCache.saveAsync(cacheDir, currentAccountKey(), fresh)
            if (currentSection == Section.RECOMMEND && recommendLastFocusedPos <= 0) {
                cachedRecommendItems = fresh
                prefetchCovers(fresh)
                adapter.submitNewList(fresh)
                pageIndex = 1
                hasMore = true
                saveCurrentTabCache()
            }
        }
    }

    private fun scheduleNeighborTabPrefetch() {
        prefetchJob?.cancel()
        val snapSection = currentSection
        val snapDiscoverIdx = discoverSubIndex
        val snapDynamicIdx = currentDynamicChipIndex()
        val snapBangumiIdx = bangumiSubIndex
        val snapLiveIdx = liveSubIndex
        val snapLibraryIdx = librarySubIndex
        val loggedIn = authStorage.isLoggedIn()

        prefetchJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(350L)
            val targets = mutableListOf<Pair<Section, Int>>()
            when (snapSection) {
                Section.RECOMMEND -> {
                    targets.add(Section.DISCOVER to 0)
if (loggedIn) targets.add(Section.DYNAMIC to snapDynamicIdx)
                    targets.add(Section.LIVE to 0)
                }
                Section.DISCOVER -> {
                    val maxIdx = authStorage.getEnabledDiscoverPartitions().size
                    if (snapDiscoverIdx + 1 <= maxIdx) targets.add(Section.DISCOVER to (snapDiscoverIdx + 1))
                    if (snapDiscoverIdx + 2 <= maxIdx) targets.add(Section.DISCOVER to (snapDiscoverIdx + 2))
                    if (snapDiscoverIdx - 1 >= 0) targets.add(Section.DISCOVER to (snapDiscoverIdx - 1))
                    if (loggedIn) targets.add(Section.DYNAMIC to snapDynamicIdx) else targets.add(Section.BANGUMI to bangumiSubIndex)
                }
                Section.DYNAMIC -> {
                    if (loggedIn) {
                        val maxDyn = DYNAMIC_FILTER_CHIPS.size + dynamicUps.size - 1
                        if (snapDynamicIdx + 1 <= maxDyn) targets.add(Section.DYNAMIC to (snapDynamicIdx + 1))
                        if (snapDynamicIdx - 1 >= 0) targets.add(Section.DYNAMIC to (snapDynamicIdx - 1))
                    }
                    targets.add(Section.BANGUMI to bangumiSubIndex)
                }
                Section.BANGUMI -> {
                    for (next in listOf(snapBangumiIdx + 1, snapBangumiIdx - 1)) {
                        if (next in 0..4 && (loggedIn || next >= 2)) {
                            targets.add(Section.BANGUMI to next)
                        }
                    }
                    targets.add(Section.LIVE to liveSubIndex)
                }
                Section.LIVE -> {
                    val maxLive = liveAreaTabs.lastIndex
                    for (next in listOf(snapLiveIdx + 1, snapLiveIdx + 2, snapLiveIdx - 1)) {
                        if (next in 0..maxLive) {
                            val tab = liveAreaTabs[next]
                            if (!tab.followedOnly || loggedIn) {
                                targets.add(Section.LIVE to next)
                            }
                        }
                    }
                }
                Section.LIBRARY -> {
                    if (loggedIn) {
                        val maxLib = 2 + favFolders.size
                        if (snapLibraryIdx + 1 <= maxLib) targets.add(Section.LIBRARY to (snapLibraryIdx + 1))
                        if (snapLibraryIdx - 1 >= 0) targets.add(Section.LIBRARY to (snapLibraryIdx - 1))
                    }
                }
            }

            coroutineScope {
                targets.distinct().take(3).map { (sec, subIdx) ->
                    async {
                ensureActive()
                val key = tabCacheKeyFor(sec, subIdx)
                val existing = tabCache[key]
                val now = SystemClock.elapsedRealtime()
                if (existing != null && existing.items.isNotEmpty() && now - existing.cachedAtMs < cacheTtlFor(sec)) {
                    prefetchCovers(existing.items, limit = 8)
                    return@async
                }
                val fetched = runCatching { fetchFirstPageForPrefetch(sec, subIdx) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull().orEmpty()
                if (fetched.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed && !tabCache.containsKey(key)) {
                            tabCache[key] = TabCacheEntry(
                                items = fetched,
                                pageIndex = 1,
                                dynamicOffset = "",
                                historyMax = 0L,
                                historyViewAt = 0L,
                                hasMore = true,
                                lastFocusedPos = 0,
                                cachedAtMs = SystemClock.elapsedRealtime()
                            )
                        }
                        prefetchCovers(fetched, limit = PREFETCH_COVER_LIMIT)
                    }
                }
            }
                }.awaitAll()
            }
        }
    }

    private suspend fun fetchFirstPageForPrefetch(section: Section, subIdx: Int): List<VideoItem> = when (section) {
        Section.DISCOVER -> {
            if (subIdx == 0) {
                biliApi.fetchPopular(page = 1)
            } else {
                val enabledParts = authStorage.getEnabledDiscoverPartitions()
                val rid = enabledParts.getOrNull(subIdx - 1)?.rid ?: 1
                biliApi.fetchPartitionVideos(rid, page = 1)
            }
        }
        Section.DYNAMIC -> {
            if (!authStorage.isLoggedIn()) emptyList()
            else {
                val mid = if (subIdx <= 0) 0L else (dynamicUps.getOrNull(subIdx - DYNAMIC_FILTER_CHIPS.size)?.first ?: 0L)
                biliApi.fetchDynamicVideos(offset = "", hostMid = mid, filterType = dynamicTypeFilter).items
            }
        }
        Section.BANGUMI -> when (subIdx) {
            0 -> if (authStorage.isLoggedIn()) biliApi.fetchFollowBangumi(page = 1, followType = 1) else emptyList()
            1 -> if (authStorage.isLoggedIn()) biliApi.fetchFollowBangumi(page = 1, followType = 2) else emptyList()
            2 -> biliApi.fetchPgcIndex(seasonType = 2, page = 1)
            3 -> biliApi.fetchPgcIndex(seasonType = 5, page = 1)
            else -> biliApi.fetchPgcIndex(seasonType = 3, page = 1)
        }
        Section.LIVE -> {
            val tab = liveAreaTabs.getOrNull(subIdx)
            if (tab?.followedOnly == true && !authStorage.isLoggedIn()) emptyList()
            else biliApi.fetchLiveRooms(
                followedOnly = tab?.followedOnly == true,
                page = 1,
                parentAreaId = tab?.parentAreaId ?: 0,
                sortType = tab?.sortType ?: "online"
            )
        }
        Section.LIBRARY -> {
            if (!authStorage.isLoggedIn()) emptyList()
            else when (subIdx) {
                0 -> biliApi.fetchHistory(maxId = 0L, viewAt = 0L).items
                1 -> biliApi.fetchToView()
                2 -> biliApi.fetchFollowings(page = 1)
                else -> {
                    val folder = favFolders.getOrNull(subIdx - 3)
                    when {
                        folder == null -> emptyList()
                        folder.isSeason -> biliApi.fetchFavSeasonVideos(folder.id, 1)
                        else -> biliApi.fetchFavVideos(folder.id, 1)
                    }
                }
            }
        }
        Section.RECOMMEND -> emptyList()
    }

    private fun checkCookieHealthSilently() {
        if (!authStorage.isLoggedIn()) return
        lifecycleScope.launch {
            val status = biliApi.checkCookieStatus()
            // B 站 cookie/info 的 data.refresh=true 属于每日例行轮换提示，账号实际仍有效；
            // 仅在登录态真正失效（code=-101）时首页主动弹窗提醒，避免每次启动刷屏。
            if (!status.loggedIn && !isFinishing && !isDestroyed) {
                TvToast.show(this@MainActivity, status.message, 4200L)
            }
        }
    }

    private var lastAutoUpdateCheckMs: Long = 0L
    private var autoUpdateCheckRunning: Boolean = false
    private var pendingAutoUpdateRelease: com.bililitetv.util.ReleaseInfo? = null

    private fun showAutoUpdatePromptIfResumed(info: com.bililitetv.util.ReleaseInfo) {
        if (info.versionName == authStorage.skippedUpdateVersion) return
        if (isFinishing || isDestroyed) return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            pendingAutoUpdateRelease = info
            return
        }
        pendingAutoUpdateRelease = null
        UpdateProgressDialog.show(
            activity = this,
            release = info,
            isAutoPrompt = true,
            onSkipVersion = { skippedVer ->
                authStorage.skippedUpdateVersion = skippedVer
                pendingAutoUpdateRelease = null
            }
        )
    }

    private fun checkForUpdatesSilently(force: Boolean = false) {
        if (!authStorage.autoCheckUpdateEnabled) return
        if (authStorage.githubRepo.isBlank()) return
        if (autoUpdateCheckRunning) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastAutoUpdateCheckMs > 0L && now - lastAutoUpdateCheckMs < 15L * 60_000L) return
        autoUpdateCheckRunning = true
        lifecycleScope.launch {
            try {
                val checkRes = UpdateManager.checkLatestReleaseResult(
                    context = this@MainActivity,
                    githubRepo = authStorage.githubRepo
                )
                val baseInfo = checkRes.getOrNull()
                if (checkRes.isSuccess) {
                    lastAutoUpdateCheckMs = SystemClock.elapsedRealtime()
                }
                if (baseInfo == null) return@launch
                if (baseInfo.versionName == authStorage.skippedUpdateVersion) return@launch
                showAutoUpdatePromptIfResumed(baseInfo)
            } finally {
                autoUpdateCheckRunning = false
            }
        }
    }

    private fun setupLists() {
        ambientBackdrop = AmbientBackdropHelper(this, lifecycleScope, binding.root)
        adapter = VideoCardAdapter(
            onClick = { item -> handleCardClick(item, forceDetail = false) },
            onLongClick = { item -> showCardContextMenu(item) },
            onNearEnd = { loadNextPage() },
            onRequestHoverPreview = { item, onReady ->
                if (authStorage.hoverPreviewEnabled) {
                    loadHoverPreviewFrames(item.bvid, onReady)
                }
            },
            onItemFocusedAt = { item, idx ->
                if (authStorage.ambientBackdropEnabled) ambientBackdrop.onFocusCover(item.coverUrl)
                tabCache[currentTabCacheKey()]?.lastFocusedPos = idx
                if (currentSection == Section.RECOMMEND) recommendLastFocusedPos = idx
                scheduleFocusStreamPrefetch(item)
                prefetchCoversAhead(idx)
            }
        )
        val gridLm = TvGridLayoutManager(this, if (authStorage.largeFontModeEnabled) 3 else 4).apply {
            initialPrefetchItemCount = 8
        }
        binding.rvVideos.layoutManager = gridLm
        binding.rvVideos.setHasFixedSize(true)
        binding.rvVideos.setItemViewCacheSize(16)
        binding.rvVideos.recycledViewPool.setMaxRecycledViews(0, 24)
        binding.rvVideos.adapter = adapter
        (binding.rvVideos.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.btnMainRetry.setOnClickListener {
            if (requiresLoginForCurrentView() && !authStorage.isLoggedIn()) {
                subScreenLauncher.launch(Intent(this, LoginActivity::class.java))
            } else {
                suppressCacheOnNextReload = true
                reloadCurrentSection()
            }
        }
        binding.btnUndoRefresh.setOnClickListener { undoRecommendRefresh() }

        subTabAdapter = ChipAdapter(selectOnFocus = true) { pos, _ ->
            pendingFocusContentAfterLoad = false
            saveCurrentTabCache()
            subTabAdapter.setSelected(pos)
            when (currentSection) {
                Section.DISCOVER -> {
                    discoverSubIndex = pos
                    reloadCurrentSection()
                }
                Section.DYNAMIC -> {
                    selectedDynamicUpMid = if (pos <= 0) 0L else (dynamicUps.getOrNull(pos - DYNAMIC_FILTER_CHIPS.size)?.first ?: 0L)
                    reloadCurrentSection()
                }
                Section.BANGUMI -> {
                    bangumiSubIndex = pos
                    reloadCurrentSection()
                }
                Section.LIVE -> {
                    liveSubIndex = pos
                    reloadCurrentSection()
                }
                Section.LIBRARY -> {
                    librarySubIndex = pos
                    reloadCurrentSection()
                }
                Section.RECOMMEND -> Unit
            }
        }
        binding.rvFavFolders.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvFavFolders.adapter = subTabAdapter
        (binding.rvFavFolders.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.btnDynamicTypeToggle.setOnClickListener {
            dynamicTypeFilter = when (dynamicTypeFilter) {
                "all" -> "video"
                "video" -> "opus"
                else -> "all"
            }
            updateDynamicTypeToggleUi()
            reloadCurrentSection()
        }
        binding.btnDynamicTypeToggle.setOnFocusChangeListener { v, hasFocus ->
            v.animate().cancel()
            val s = if (hasFocus) 1.04f else 1.0f
            v.animate().scaleX(s).scaleY(s).setDuration(90L).start()
        }
    }

    private fun cancelPendingTopTabSwitch() {
        pendingTopTabRunnable?.let { binding.root.removeCallbacks(it) }
        pendingTopTabRunnable = null
    }

    private fun setupTopNav() {
        topSectionTabMap = mapOf(
            binding.navRecommend to Section.RECOMMEND,
            binding.navDiscover to Section.DISCOVER,
            binding.navDynamic to Section.DYNAMIC,
            binding.navBangumi to Section.BANGUMI,
            binding.navLive to Section.LIVE,
            binding.navLibrary to Section.LIBRARY
        )
        listOf(
            binding.navTvMode, binding.navRecommend, binding.navDiscover,
            binding.navDynamic, binding.navBangumi, binding.navLive, binding.navLibrary,
            binding.btnUndoRefresh, binding.navSearch, binding.navSettings, binding.navAccount
        ).forEach { pill ->
            pill.setOnFocusChangeListener { v, hasFocus ->
                val s = if (hasFocus) 1.045f else 1.0f
                v.animate().cancel()
                v.animate()
                    .scaleX(s)
                    .scaleY(s)
                    .setDuration(if (hasFocus) 110L else 95L)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
                    .start()
                cancelPendingTopTabSwitch()
                if (hasFocus && topSectionTabMap[v] == null) {
                    pendingFocusContentAfterLoad = false
                }
                val targetSection = topSectionTabMap[v]
                if (hasFocus && targetSection != null) {
                    // Immediately sync visual selected state so the previous tab never shows a pink ghost underline/text during the 110ms debounce
                    topSectionTabMap.keys.forEach { tab -> tab.isSelected = (tab === v) }
                    if (currentSection != targetSection) {
                        val runnable = Runnable {
                            pendingTopTabRunnable = null
                            if (!isFinishing && !isDestroyed && v.isAttachedToWindow && v.hasFocus() && currentSection != targetSection) {
                                pendingFocusContentAfterLoad = false
                                selectSection(targetSection)
                            }
                        }
                        pendingTopTabRunnable = runnable
                        binding.root.postDelayed(runnable, 110L)
                    }
                } else if (!hasFocus && targetSection != null) {
                    // When focus leaves a top tab to content/utility buttons, restore selected state strictly to currentSection
                    v.post {
                        if (isFinishing || isDestroyed) return@post
                        if (topSectionTabMap.keys.none { it.hasFocus() }) {
                            topSectionTabMap.forEach { (tab, sec) -> tab.isSelected = (sec == currentSection) }
                        }
                    }
                }
            }
        }
        binding.navRecommend.setOnClickListener {
            cancelPendingTopTabSwitch()
            pendingFocusContentAfterLoad = false
            if (currentSection == Section.RECOMMEND) quickRefreshRecommend() else selectSection(Section.RECOMMEND)
        }
        binding.navTvMode.setOnClickListener { cancelPendingTopTabSwitch(); launchTvChannelMode() }
        binding.navDiscover.setOnClickListener { cancelPendingTopTabSwitch(); pendingFocusContentAfterLoad = false; selectSection(Section.DISCOVER) }
        binding.navDynamic.setOnClickListener { cancelPendingTopTabSwitch(); pendingFocusContentAfterLoad = false; selectSection(Section.DYNAMIC) }
        binding.navBangumi.setOnClickListener { cancelPendingTopTabSwitch(); pendingFocusContentAfterLoad = false; selectSection(Section.BANGUMI) }
        binding.navLive.setOnClickListener { cancelPendingTopTabSwitch(); pendingFocusContentAfterLoad = false; selectSection(Section.LIVE) }
        binding.navLibrary.setOnClickListener { cancelPendingTopTabSwitch(); pendingFocusContentAfterLoad = false; selectSection(Section.LIBRARY) }

        binding.navSearch.setOnClickListener { cancelPendingTopTabSwitch(); startActivity(Intent(this, SearchActivity::class.java)) }
        binding.navSettings.setOnClickListener { cancelPendingTopTabSwitch(); subScreenLauncher.launch(Intent(this, SettingsActivity::class.java)) }
        binding.navAccount.setOnClickListener { cancelPendingTopTabSwitch(); subScreenLauncher.launch(Intent(this, LoginActivity::class.java)) }
    }

    private fun updateAccountLabel() {
        binding.navAccount.contentDescription = if (authStorage.isLoggedIn()) {
            authStorage.userName.ifBlank { "UID ${authStorage.dedeUserId.takeLast(4)}" }
        } else {
            "扫码登录"
        }
        if (authStorage.isLoggedIn()) {
            if (authStorage.userFace.isNotBlank()) {
                binding.ivMainUserAvatar.visibility = View.VISIBLE
                binding.ivMainAccountIcon.visibility = View.GONE
                applyOvalAvatarOutline(binding.ivMainUserAvatar)
                binding.ivMainUserAvatar.load(ImageUrlOptimizer.forAvatar(authStorage.userFace)) {
                    size(96, 96)
                    crossfade(false)
                    allowRgb565(true)
                }
            } else {
                binding.ivMainUserAvatar.visibility = View.GONE
                binding.ivMainAccountIcon.visibility = View.VISIBLE
                lifecycleScope.launch {
                    biliApi.refreshUserProfile()
                    if (authStorage.userFace.isNotBlank() && !isFinishing && !isDestroyed) {
                        binding.ivMainUserAvatar.visibility = View.VISIBLE
                        binding.ivMainAccountIcon.visibility = View.GONE
                        applyOvalAvatarOutline(binding.ivMainUserAvatar)
                        binding.ivMainUserAvatar.load(ImageUrlOptimizer.forAvatar(authStorage.userFace)) {
                            size(96, 96)
                            crossfade(false)
                            allowRgb565(true)
                        }
                    }
                }
            }
        } else {
            binding.ivMainUserAvatar.visibility = View.GONE
            binding.ivMainAccountIcon.visibility = View.VISIBLE
        }
    }

    private fun applyOvalAvatarOutline(view: View) {
        if (view.clipToOutline) return
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                outline.setOval(0, 0, v.width, v.height)
            }
        }
        view.clipToOutline = true
    }

    private fun getActiveNavView(): View = when (currentSection) {
        Section.RECOMMEND -> binding.navRecommend
        Section.DISCOVER -> binding.navDiscover
        Section.DYNAMIC -> binding.navDynamic
        Section.BANGUMI -> binding.navBangumi
        Section.LIVE -> binding.navLive
        Section.LIBRARY -> binding.navLibrary
    }

    private fun isFocusOnUtilityTopButton(): Boolean {
        val f = currentFocus ?: return false
        return f === binding.navTvMode || f === binding.btnUndoRefresh || f === binding.navSearch || f === binding.navSettings || f === binding.navAccount
    }

    private fun submitSubTabsPreservingFocus(chips: List<String>, selectedIdx: Int) {
        val wasFocusedInSubTabs = currentFocus != null && isDescendantOf(currentFocus!!, binding.rvFavFolders)
        val safeIdx = selectedIdx.coerceIn(0, (chips.size - 1).coerceAtLeast(0))
        subTabAdapter.submit(chips, safeIdx)
        if (wasFocusedInSubTabs && chips.isNotEmpty()) {
            postFocusIfAlive(binding.rvFavFolders) {
                binding.rvFavFolders.findViewHolderForAdapterPosition(safeIdx)?.itemView?.requestFocus()
            }
        }
    }

    private fun selectSection(section: Section) {
        saveCurrentTabCache()
        silentRefreshJob?.cancel()
        currentSection = section
        binding.navRecommend.isSelected = section == Section.RECOMMEND
        binding.navDiscover.isSelected = section == Section.DISCOVER
        binding.navDynamic.isSelected = section == Section.DYNAMIC
        binding.navBangumi.isSelected = section == Section.BANGUMI
        binding.navLive.isSelected = section == Section.LIVE
        binding.navLibrary.isSelected = section == Section.LIBRARY

        updateDynamicTypeToggleUi()
        binding.layoutSubBar.visibility = if (section == Section.RECOMMEND) View.GONE else View.VISIBLE
        when (section) {
            Section.RECOMMEND -> {
                binding.rvFavFolders.visibility = View.GONE
                binding.tvSectionHint.text = "推荐 · 菜单键刷新"
            }
            Section.DISCOVER -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                val enabledParts = authStorage.getEnabledDiscoverPartitions()
                val chips = listOf("全站热门") + enabledParts.map { it.name }
                discoverSubIndex = discoverSubIndex.coerceIn(0, chips.lastIndex)
                submitSubTabsPreservingFocus(chips, discoverSubIndex)
                binding.tvSectionHint.text = "发现 · 全站热门与自选分区"
            }
            Section.DYNAMIC -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                val initIdx = currentDynamicChipIndex()
                submitSubTabsPreservingFocus(DYNAMIC_FILTER_CHIPS + dynamicUps.map { it.second }, initIdx)
                binding.tvSectionHint.text = "关注动态 · 左侧独立切换 全部 / 视频 / 图文，右侧直选 UP 主"
                val accountKey = currentAccountKey()
                if (accountKey != syncedMetaAccountKey) {
                    dynamicUpsSyncedAtMs = 0L
                    favFoldersSyncedAtMs = 0L
                    syncedMetaAccountKey = accountKey
                }
                if (shouldRefreshMetaCache(dynamicUps.isNotEmpty(), dynamicUpsSyncedAtMs, SystemClock.elapsedRealtime())) {
                    lifecycleScope.launch {
                        val ups = runCatching { biliApi.fetchDynamicPortalUps() }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrDefault(emptyList())
                        if (!isFinishing && !isDestroyed && ups.isNotEmpty()) {
                            dynamicUpsSyncedAtMs = SystemClock.elapsedRealtime()
                            if (currentSection == Section.DYNAMIC) {
                                val changed = ups != dynamicUps
                                dynamicUps = ups
                                if (changed) {
                                    submitSubTabsPreservingFocus(DYNAMIC_FILTER_CHIPS + ups.map { it.second }, currentDynamicChipIndex())
                                }
                            }
                        }
                    }
                }
            }
            Section.BANGUMI -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                submitSubTabsPreservingFocus(listOf("我的追番", "我的追剧", "电影", "电视剧", "纪录片"), bangumiSubIndex)
                binding.tvSectionHint.text = "大会员电影 · 电视剧 · 纪录片 · 我的追番与追剧"
            }
            Section.LIVE -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                liveSubIndex = liveSubIndex.coerceIn(0, liveAreaTabs.lastIndex)
                submitSubTabsPreservingFocus(liveAreaTabs.map { it.name }, liveSubIndex)
                binding.tvSectionHint.text = "实时弹幕直播 · 热门 · 关注 · 全部直播与全部分区"
                if (!liveAreasSynced) {
                    liveAreasSynced = true
                    lifecycleScope.launch {
                        val fetched = runCatching { biliApi.fetchLiveAreaTabs() }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrDefault(com.bililitetv.network.BiliLiveApi.DEFAULT_AREA_TABS)
                        if (!isFinishing && !isDestroyed && fetched.isNotEmpty() && currentSection == Section.LIVE) {
                            liveAreaTabs = fetched
                            liveSubIndex = liveSubIndex.coerceIn(0, liveAreaTabs.lastIndex)
                            submitSubTabsPreservingFocus(liveAreaTabs.map { it.name }, liveSubIndex)
                        }
                    }
                }
            }
            Section.LIBRARY -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                refreshLibraryChips()
                binding.tvSectionHint.text = "历史记录 · 稍后再看（点击队列连播） · 我的关注（点进空间） · 我的收藏夹"
                val accountKey = currentAccountKey()
                if (accountKey != syncedMetaAccountKey) {
                    dynamicUpsSyncedAtMs = 0L
                    favFoldersSyncedAtMs = 0L
                    syncedMetaAccountKey = accountKey
                }
                if (shouldRefreshMetaCache(favFolders.isNotEmpty(), favFoldersSyncedAtMs, SystemClock.elapsedRealtime())) {
                    lifecycleScope.launch {
                        val (created, collected) = coroutineScope {
                            val createdDeferred = async {
                                runCatching { biliApi.fetchFavFolders() }
                                    .onFailure { if (it is CancellationException) throw it }
                                    .getOrDefault(emptyList())
                            }
                            val collectedDeferred = async {
                                runCatching { biliApi.fetchCollectedFavFolders() }
                                    .onFailure { if (it is CancellationException) throw it }
                                    .getOrDefault(emptyList())
                            }
                            createdDeferred.await() to collectedDeferred.await()
                        }
                        if (!isFinishing && !isDestroyed) {
                            val merged = created + collected
                            if (merged.isNotEmpty()) {
                                favFoldersSyncedAtMs = SystemClock.elapsedRealtime()
                            }
                            if (currentSection == Section.LIBRARY) {
                                favFolders = merged
                                refreshLibraryChips()
                            }
                        }
                    }
                }
            }
        }
        updateUndoButton()
        if (section == Section.RECOMMEND &&
            !authStorage.autoRefreshRecommendOnSwitch &&
            cachedRecommendItems.isNotEmpty()
        ) {
            loadJob?.cancel()
            loadSeq++
            isLoading = false
            binding.layoutSkeleton.visibility = View.GONE
            binding.layoutLoading.visibility = View.GONE
            binding.btnMainRetry.visibility = View.GONE
            binding.rvVideos.animate().cancel()
            binding.rvVideos.alpha = 1f
            binding.rvVideos.visibility = View.VISIBLE
            adapter.submitNewList(cachedRecommendItems)
            prefetchCovers(cachedRecommendItems)
            val targetPos = recommendLastFocusedPos.coerceIn(0, (cachedRecommendItems.size - 1).coerceAtLeast(0))
            binding.rvVideos.scrollToPosition(targetPos)
            if ((pendingFocusContentAfterLoad || !isFocusInTopBar()) && !isFocusOnUtilityTopButton()) {
                pendingFocusContentAfterLoad = false
                postFocusIfAlive(binding.rvVideos) {
                    binding.rvVideos.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                }
            }
            scheduleNeighborTabPrefetch()
            return
        }
        reloadCurrentSection()
    }

    private fun refreshLibraryChips() {
        val chips = listOf("历史记录", "稍后再看", "我的关注") + favFolders.map { "${it.title} (${it.mediaCount})" }
        librarySubIndex = librarySubIndex.coerceIn(0, chips.lastIndex)
        submitSubTabsPreservingFocus(chips, librarySubIndex)
    }

    private fun isDescendantOf(child: View, ancestor: View): Boolean {
        var cur: View? = child
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun reloadCurrentSection() {
        silentRefreshJob?.cancel()
        val key = currentTabCacheKey()
        val cached = if (!suppressCacheOnNextReload) tabCache[key] else null
        suppressCacheOnNextReload = false
        if (cached != null && cached.items.isNotEmpty()) {
            loadJob?.cancel()
            loadSeq++
            isLoading = false
            pageIndex = cached.pageIndex
            dynamicOffset = cached.dynamicOffset
            historyMax = cached.historyMax
            historyViewAt = cached.historyViewAt
            hasMore = cached.hasMore
            binding.layoutSkeleton.visibility = View.GONE
            binding.layoutLoading.visibility = View.GONE
            binding.btnMainRetry.visibility = View.GONE
            binding.rvVideos.animate().cancel()
            binding.rvVideos.alpha = 1f
            binding.rvVideos.visibility = View.VISIBLE
            adapter.submitNewList(cached.items)
            prefetchCovers(cached.items)
            val targetPos = cached.lastFocusedPos.coerceIn(0, cached.items.lastIndex)
            binding.rvVideos.scrollToPosition(targetPos)
            if (pendingFocusContentAfterLoad && !isFocusOnUtilityTopButton()) {
                pendingFocusContentAfterLoad = false
                postFocusIfAlive(binding.rvVideos) {
                    binding.rvVideos.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                        ?: getActiveNavView().requestFocus()
                }
            }
            val ageMs = SystemClock.elapsedRealtime() - cached.cachedAtMs
            if (ageMs > cacheTtlFor(currentSection) && currentSection != Section.RECOMMEND) {
                silentRefreshCurrentTab(key)
            }
            scheduleNeighborTabPrefetch()
            return
        }
        pageIndex = 1
        dynamicOffset = ""
        historyMax = 0L
        historyViewAt = 0L
        loadJob?.cancel()
        loadSeq++
        isLoading = false
        hasMore = true
        fetchPage(reset = true)
    }

    private fun silentRefreshCurrentTab(expectedKey: String) {
        val snapSection = currentSection
        val snapSubIdx = when (snapSection) {
            Section.DISCOVER -> discoverSubIndex
            Section.DYNAMIC -> currentDynamicChipIndex()
            Section.BANGUMI -> bangumiSubIndex
            Section.LIVE -> liveSubIndex
            Section.LIBRARY -> librarySubIndex
            else -> 0
        }
        silentRefreshJob?.cancel()
        silentRefreshJob = lifecycleScope.launch {
            val fresh = runCatching { fetchFirstPageForPrefetch(snapSection, snapSubIdx) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull().orEmpty()
            if (fresh.isNotEmpty() && currentTabCacheKey() == expectedKey && !isFinishing && !isDestroyed) {
                prefetchCovers(fresh)
                adapter.submitNewList(fresh)
                pageIndex = 1
                hasMore = true
                saveCurrentTabCache()
                if (snapSection == Section.RECOMMEND) {
                    cachedRecommendItems = fresh
                    com.bililitetv.util.HomeFeedDiskCache.saveAsync(cacheDir, currentAccountKey(), fresh)
                }
            }
        }
    }

    private fun loadNextPage() {
        if (isLoading || !hasMore) return
        if (currentSection == Section.LIBRARY && librarySubIndex == 1) return
        pageIndex += 1
        fetchPage(reset = false)
    }

    private fun requiresLoginForCurrentView(): Boolean = when (currentSection) {
        Section.DYNAMIC -> true
        Section.BANGUMI -> bangumiSubIndex == 0 || bangumiSubIndex == 1
        Section.LIVE -> liveAreaTabs.getOrNull(liveSubIndex)?.followedOnly == true
        Section.LIBRARY -> true
        else -> false
    }

    private fun loginPromptForCurrentView(): String = when (currentSection) {
        Section.DYNAMIC -> "登录后即可查看已关注 UP 主的最新动态"
        Section.BANGUMI -> when (bangumiSubIndex) {
            0 -> "登录后即可同步我的追番列表"
            else -> "登录后即可同步我的追剧列表"
        }
        Section.LIVE -> "登录后即可查看已关注的直播间"
        Section.LIBRARY -> when (librarySubIndex) {
            0 -> "登录后即可同步云端观看历史"
            1 -> "登录后即可查看稍后再看列表"
            2 -> "登录后即可查看我的关注"
            else -> "登录后即可查看我的收藏夹"
        }
        else -> "请先扫码登录"
    }

    private fun fetchPage(reset: Boolean) {
        if (reset && requiresLoginForCurrentView() && !authStorage.isLoggedIn()) {
            loadJob?.cancel()
            loadSeq++
            isLoading = false
            hasMore = false
            binding.layoutSkeleton.visibility = View.GONE
            binding.rvVideos.animate().cancel()
            binding.rvVideos.alpha = 1f
            adapter.submitNewList(emptyList())
            binding.rvVideos.visibility = View.VISIBLE
            binding.layoutLoading.visibility = View.VISIBLE
            binding.pbMainLoading.visibility = View.GONE
            binding.tvStatus.text = loginPromptForCurrentView()
            binding.btnMainRetry.text = "立即扫码登录"
            binding.btnMainRetry.visibility = View.VISIBLE
            if (!isFocusInTopBar()) binding.btnMainRetry.requestFocus()
            return
        }
        if (reset) {
            loadJob?.cancel()
            isLoading = false
        } else if (isLoading) {
            return
        }
        isLoading = true
        if (reset) {
            val wasFocusInGrid = currentFocus != null && isDescendantOf(currentFocus!!, binding.rvVideos)
            if (wasFocusInGrid) {
                pendingFocusContentAfterLoad = true
                // Park focus on the active section tab before hiding rvVideos so Android never
                // dumps focus onto navTvMode ("随心看") and cancels grid focus restoration.
                getActiveNavView().requestFocus()
            }
            binding.rvVideos.animate().cancel()
            binding.rvVideos.visibility = View.INVISIBLE
            binding.layoutSkeleton.alpha = 0.72f
            binding.layoutSkeleton.visibility = View.VISIBLE
            binding.layoutLoading.visibility = View.GONE
            binding.btnMainRetry.text = "重试"
            binding.btnMainRetry.visibility = View.GONE
        }

        // Request-Key Guard: ensures a slow response from a previous tab can NEVER overwrite the current tab
        val reqKey = currentTabCacheKey()
        val reqSection = currentSection
        val reqDiscoverSub = discoverSubIndex
        val reqDynamicFilter = dynamicTypeFilter
        val reqDynamicUpMid = selectedDynamicUpMid
        val reqBangumiSub = bangumiSubIndex
        val reqLiveTab = liveAreaTabs.getOrNull(liveSubIndex)
        val reqLibrarySub = librarySubIndex
        val reqPage = pageIndex
        val reqDynOffset = dynamicOffset
        val reqHistMax = historyMax
        val reqHistViewAt = historyViewAt

        val myLoadSeq = ++loadSeq
        loadJob = lifecycleScope.launch {
            var nextDynOffset = reqDynOffset
            var nextHistMax = reqHistMax
            var nextHistViewAt = reqHistViewAt
            var nextHasMore = hasMore

            runCatching {
                when (reqSection) {
                    Section.RECOMMEND -> {
                        val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
                        val blockedKws = authStorage.getBlockedTitleKeywordList()
                        BiliApp.recommendEngine.filterFresh(
                            biliApi.fetchWebRecommendations(
                                freshIdx = idx,
                                freshIdx1h = idx1h,
                                fetchRow = BiliApp.recommendEngine.nextFetchRow(reset),
                                lastShowlist = BiliApp.recommendEngine.buildLastShowlistParam()
                            )
                        ).filter { v ->
                            blockedKws.isEmpty() || blockedKws.none { kw -> v.title.contains(kw, ignoreCase = true) }
                        }
                    }
                    Section.DISCOVER -> {
                        if (reqDiscoverSub == 0) {
                            biliApi.fetchPopular(page = reqPage)
                        } else {
                            val enabledParts = authStorage.getEnabledDiscoverPartitions()
                            val rid = enabledParts.getOrNull(reqDiscoverSub - 1)?.rid ?: 1
                            biliApi.fetchPartitionVideos(rid, page = reqPage)
                        }
                    }
                    Section.DYNAMIC -> {
                        val res = biliApi.fetchDynamicVideos(offset = reqDynOffset, hostMid = reqDynamicUpMid, filterType = reqDynamicFilter)
                        nextDynOffset = res.nextOffset
                        if (nextDynOffset.isBlank()) nextHasMore = false
                        res.items
                    }
                    Section.BANGUMI -> when (reqBangumiSub) {
                        0 -> biliApi.fetchFollowBangumi(page = reqPage, followType = 1)
                        1 -> biliApi.fetchFollowBangumi(page = reqPage, followType = 2)
                        2 -> biliApi.fetchPgcIndex(seasonType = 2, page = reqPage)
                        3 -> biliApi.fetchPgcIndex(seasonType = 5, page = reqPage)
                        else -> biliApi.fetchPgcIndex(seasonType = 3, page = reqPage)
                    }
                    Section.LIVE -> {
                        biliApi.fetchLiveRooms(
                            followedOnly = reqLiveTab?.followedOnly == true,
                            page = reqPage,
                            parentAreaId = reqLiveTab?.parentAreaId ?: 0,
                            sortType = reqLiveTab?.sortType ?: "online"
                        )
                    }
                    Section.LIBRARY -> when (reqLibrarySub) {
                        0 -> {
                            val res = biliApi.fetchHistory(maxId = reqHistMax, viewAt = reqHistViewAt)
                            nextHistMax = res.maxId
                            nextHistViewAt = res.viewAt
                            if (nextHistMax <= 0L) nextHasMore = false
                            res.items
                        }
                        1 -> biliApi.fetchToView()
                        2 -> {
                            val list = biliApi.fetchFollowings(page = reqPage)
                            if (list.size < 50) nextHasMore = false
                            list
                        }
                        else -> {
                            val folder = favFolders.getOrNull(reqLibrarySub - 3)
                            when {
                                folder == null -> emptyList()
                                folder.isSeason -> biliApi.fetchFavSeasonVideos(folder.id, reqPage)
                                else -> biliApi.fetchFavVideos(folder.id, reqPage)
                            }
                        }
                    }
                }
            }.onSuccess { videos ->
                if (myLoadSeq != loadSeq || currentTabCacheKey() != reqKey) {
                    return@onSuccess
                }
                dynamicOffset = nextDynOffset
                historyMax = nextHistMax
                historyViewAt = nextHistViewAt
                hasMore = nextHasMore

                binding.layoutSkeleton.visibility = View.GONE
                binding.rvVideos.animate().cancel()
                binding.rvVideos.alpha = 1f
                binding.rvVideos.visibility = View.VISIBLE
                binding.layoutLoading.visibility = View.GONE
                if (reset) {
                    prefetchCovers(videos)
                    adapter.submitNewList(videos)
                    if (videos.isNotEmpty()) logColdStartFirstFeedIfNeeded("network", videos.size)
                    binding.rvVideos.scrollToPosition(0)
                    if (videos.isEmpty()) {
                        binding.layoutLoading.visibility = View.VISIBLE
                        binding.pbMainLoading.visibility = View.GONE
                        binding.tvStatus.text = if (currentSection == Section.LIBRARY && librarySubIndex == 2 && !authStorage.isLoggedIn()) {
                            "请先扫码登录查看我的关注"
                        } else {
                            "暂无内容"
                        }
                        if (pendingFocusContentAfterLoad && !isFocusOnUtilityTopButton()) {
                            pendingFocusContentAfterLoad = false
                            getActiveNavView().requestFocus()
                        }
                    } else if (pendingFocusContentAfterLoad && !isFocusOnUtilityTopButton()) {
                        pendingFocusContentAfterLoad = false
                        val targetPos = clampRestoreFocusPos(pendingRestoreGridPos, videos.size).coerceAtLeast(0)
                        pendingRestoreGridPos = 0
                        binding.rvVideos.scrollToPosition(targetPos)
                        postFocusIfAlive(binding.rvVideos) {
                            binding.rvVideos.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                                ?: binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                                ?: getActiveNavView().requestFocus()
                        }
                    }
                } else {
                    if (videos.isEmpty()) hasMore = false
                    prefetchCovers(videos, limit = 8)
                    adapter.appendItems(videos)
                }
                saveCurrentTabCache()
                if (currentSection == Section.RECOMMEND) {
                    val wasEmpty = cachedRecommendItems.isEmpty()
                    cachedRecommendItems = adapter.currentItems()
                    com.bililitetv.util.HomeFeedDiskCache.saveAsync(cacheDir, currentAccountKey(), cachedRecommendItems)
                    if (wasEmpty && currentSection == Section.RECOMMEND && currentFocus === binding.navRecommend) {
                        postFocusIfAlive(binding.rvVideos) {
                            binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    }
                }
                if (reset) scheduleNeighborTabPrefetch()
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                if (myLoadSeq != loadSeq || currentTabCacheKey() != reqKey) {
                    return@onFailure
                }
                pendingFocusContentAfterLoad = false
                binding.layoutSkeleton.visibility = View.GONE
                binding.rvVideos.animate().cancel()
                binding.rvVideos.alpha = 1f
                if (reset) {
                    adapter.submitNewList(emptyList())
                }
                binding.rvVideos.visibility = View.VISIBLE
                if (err is AuthExpiredException) {
                    binding.layoutLoading.visibility = View.VISIBLE
                    binding.pbMainLoading.visibility = View.GONE
                    binding.tvStatus.text = err.message ?: "请先登录"
                    promptReLogin(err.message ?: "登录已失效，请重新扫码登录")
                } else if (reset) {
                    binding.layoutLoading.visibility = View.VISIBLE
                    binding.pbMainLoading.visibility = View.GONE
                    binding.tvStatus.text = "加载失败: ${err.message}"
                    binding.btnMainRetry.visibility = View.VISIBLE
                    if (!isFocusInTopBar() && !isDescendantOf(currentFocus ?: binding.root, binding.rvFavFolders)) {
                        binding.btnMainRetry.requestFocus()
                    }
                }
            }
            if (myLoadSeq == loadSeq) {
                isLoading = false
            }
        }
    }

    private fun isFocusInTopBar(): Boolean {
        var cur: View? = currentFocus?.parent as? View
        while (cur != null) {
            if (cur.id == binding.layoutTopBar.id) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun promptReLogin(message: String) {
        TvDarkModal.showMessage(
            context = this,
            title = "登录提醒",
            message = message,
            positiveLabel = "立即扫码登录"
        ) {
            subScreenLauncher.launch(Intent(this, LoginActivity::class.java))
        }
    }

    private fun showCardContextMenu(item: VideoItem) {
        if (item.roomId > 0L || item.seasonId > 0L || (item.upMid > 0L && item.bvid.startsWith("up_"))) {
            handleCardClick(item, forceDetail = false)
            return
        }
        val isHistory = currentSection == Section.LIBRARY && librarySubIndex == 0
        val isToView = currentSection == Section.LIBRARY && librarySubIndex == 1
        val activeFavFolder = if (currentSection == Section.LIBRARY && librarySubIndex >= 3) {
            favFolders.getOrNull(librarySubIndex - 3)?.takeIf { !it.isCollected }
        } else null
        val canDelete = isHistory || isToView || activeFavFolder != null
        val options = buildList<String> {
            add("查看视频详情")
            add(
                when {
                    activeFavFolder != null -> "从当前收藏夹移出"
                    canDelete -> "从当前列表删除此条记录"
                    else -> "加入稍后再看"
                }
            )
            if (currentSection == Section.RECOMMEND) {
                add("从此视频开启「随心看」换台")
                add("不感兴趣（隐藏此视频）")
                if (item.upMid > 0L) add("屏蔽此 UP 主 (${item.author.take(10)})")
                if (!recommendHistory.isEmpty()) add("↩ 回溯到上次刷新前的推荐")
            }
        }
        TvDarkModal.showChoiceList(this, item.title.take(24), options) { which ->
            when (which) {
                0 -> handleCardClick(item, forceDetail = true)
                1 -> lifecycleScope.launch {
                    val ok = runCatching {
                        when {
                            isHistory -> biliApi.deleteHistoryItem(item.aid)
                            isToView -> biliApi.removeFromToView(item.aid)
                            activeFavFolder != null -> biliApi.removeVideoFromFavFolder(item.aid, activeFavFolder.id)
                            else -> biliApi.addToView(item.aid)
                        }
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        false
                    }
                    if (isFinishing || isDestroyed) return@launch
                    val msg = when {
                        canDelete && ok -> "已删除该条记录"
                        !canDelete && ok -> "已加入稍后再看"
                        else -> "操作失败或未登录"
                    }
                    TvToast.show(this@MainActivity, msg)
                    if (canDelete && ok) removeVideoAndKeepFocus(item.bvid)
                }
                else -> {
                    val label = options.getOrNull(which).orEmpty()
                    when {
                        label.startsWith("从此视频") -> startTvChannelFrom(item)
                        label.startsWith("不感兴趣") -> {
                            BiliApp.recommendEngine.dislikeVideo(item.bvid)
                            removeVideoAndKeepFocus(item.bvid)
                            TvToast.show(this, "已标记不感兴趣，后续不再推荐")
                        }
                        label.startsWith("屏蔽此") -> {
                            BiliApp.recommendEngine.blockUp(item.upMid, item.author)
                            adapter.removeByUpMid(item.upMid)
                            TvToast.show(this, "已屏蔽 UP 主「${item.author}」")
                        }
                        label.contains("回溯") -> undoRecommendRefresh()
                    }
                }
            }
        }
    }

    private fun startTvChannelFrom(item: VideoItem) {
        val list = adapter.currentItems()
        val idx = list.indexOfFirst { it.bvid == item.bvid }.coerceAtLeast(0)
        BiliApp.tvChannelFeed.seed(list, idx)
        startActivity(
            Intent(this, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                putExtra(PlayerActivity.EXTRA_AID, item.aid)
                putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                putExtra(PlayerActivity.EXTRA_COVER, item.coverUrl)
                putExtra(PlayerActivity.EXTRA_CIDS, if (item.cid > 0L) longArrayOf(item.cid) else longArrayOf())
                putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, item.pubDateSec)
                putExtra(PlayerActivity.EXTRA_TV_CHANNEL_MODE, true)
            }
        )
    }

    private fun handleCardClick(item: VideoItem, forceDetail: Boolean) {
        if (item.bvid.startsWith("cv", ignoreCase = true)) {
            val link = CommentLink(
                type = CommentLinkType.ARTICLE,
                label = item.title,
                target = item.bvid,
                url = "https://www.bilibili.com/read/${item.bvid}"
            )
            ArticleReaderDialog.show(this, biliApi, link)
            return
        }
        if (item.bvid.startsWith("opus_")) {
            val opusId = item.bvid.removePrefix("opus_")
            val link = CommentLink(
                type = CommentLinkType.DYNAMIC,
                label = item.title,
                target = opusId,
                url = "https://www.bilibili.com/opus/$opusId"
            )
            ArticleReaderDialog.show(this, biliApi, link)
            return
        }
        if (item.upMid > 0L && item.bvid.startsWith("up_")) {
            startActivity(
                Intent(this, SpaceActivity::class.java).apply {
                    putExtra(SpaceActivity.EXTRA_MID, item.upMid)
                    putExtra(SpaceActivity.EXTRA_NAME, item.title)
                }
            )
            return
        }
        if (item.roomId > 0L) {
            val liveQueue = adapter.currentItems().filter { it.roomId > 0L }
            val startIdx = liveQueue.indexOfFirst { it.roomId == item.roomId }.coerceAtLeast(0)
            startActivity(
                Intent(this, LivePlayerActivity::class.java).apply {
                    putExtra(LivePlayerActivity.EXTRA_ROOM_ID, item.roomId)
                    putExtra(LivePlayerActivity.EXTRA_TITLE, item.title)
                    putExtra(LivePlayerActivity.EXTRA_UNAME, item.author)
                    if (liveQueue.size > 1) {
                        putExtra(LivePlayerActivity.EXTRA_ROOM_IDS, liveQueue.map { it.roomId }.toLongArray())
                        putExtra(LivePlayerActivity.EXTRA_ROOM_TITLES, liveQueue.map { it.title }.toTypedArray())
                        putExtra(LivePlayerActivity.EXTRA_ROOM_UNAMES, liveQueue.map { it.author }.toTypedArray())
                        putExtra(LivePlayerActivity.EXTRA_ROOM_INDEX, startIdx)
                    }
                }
            )
            return
        }
        if (item.seasonId > 0L) {
            if (isOpeningBangumi) return
            isOpeningBangumi = true
            TvToast.show(this, "正在加载剧集…")
            lifecycleScope.launch {
                try {
                    runCatching { biliApi.fetchBangumiEpisodes(item.seasonId) }
                        .onSuccess { eps ->
                            if (isFinishing || isDestroyed) return@onSuccess
                            if (eps.isEmpty()) {
                                TvToast.show(this@MainActivity, "未找到可播放剧集")
                            } else {
                                val first = eps.first()
                                startActivity(
                                    Intent(this@MainActivity, PlayerActivity::class.java).apply {
                                        putExtra(PlayerActivity.EXTRA_BVID, first.bvid)
                                        putExtra(PlayerActivity.EXTRA_AID, first.aid)
                                        putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                                        putExtra(PlayerActivity.EXTRA_AUTHOR, "番剧")
                                        putExtra(PlayerActivity.EXTRA_BVIDS, eps.map { it.bvid }.toTypedArray())
                                        putExtra(PlayerActivity.EXTRA_AIDS, eps.map { it.aid }.toLongArray())
                                        putExtra(PlayerActivity.EXTRA_EP_IDS, eps.map { it.epId }.toLongArray())
                                        putExtra(PlayerActivity.EXTRA_CIDS, eps.map { it.cid }.toLongArray())
                                        putExtra(PlayerActivity.EXTRA_PART_TITLES, eps.map { it.title }.toTypedArray())
                                        putExtra(PlayerActivity.EXTRA_PART_INDEX, 0)
                                    }
                                )
                            }
                        }
                        .onFailure { err ->
                            if (err is CancellationException) throw err
                            if (isFinishing || isDestroyed) return@onFailure
                            TvToast.show(this@MainActivity, "加载剧集失败: ${err.message}", 3200L)
                        }
                } finally {
                    isOpeningBangumi = false
                }
            }
            return
        }

        BiliApp.recommendEngine.markWatched(item.bvid)
        val isToViewQueue = !forceDetail && currentSection == Section.LIBRARY && librarySubIndex == 1
        if (isToViewQueue && authStorage.directPlayOnClick) {
            val queue = adapter.currentItems().filter { it.bvid.isNotBlank() }
            val startIdx = queue.indexOfFirst { it.bvid == item.bvid }.coerceAtLeast(0)
            startActivity(
                Intent(this, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                    putExtra(PlayerActivity.EXTRA_AID, item.aid)
                    putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                    putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                    putExtra(PlayerActivity.EXTRA_COVER, item.coverUrl)
                    putExtra(PlayerActivity.EXTRA_BVIDS, queue.map { it.bvid }.toTypedArray())
                    putExtra(PlayerActivity.EXTRA_AIDS, queue.map { it.aid }.toLongArray())
                    putExtra(PlayerActivity.EXTRA_CIDS, queue.map { it.cid }.toLongArray())
                    putExtra(PlayerActivity.EXTRA_PART_TITLES, queue.map { it.title }.toTypedArray())
                    putExtra(PlayerActivity.EXTRA_PART_INDEX, startIdx)
                    putExtra(PlayerActivity.EXTRA_START_SEC, item.progressSec.coerceAtLeast(0))
                    putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, item.pubDateSec)
                }
            )
            return
        }

        needsHistoryRefreshOnResume = true
        if (!forceDetail && authStorage.directPlayOnClick) {
            startActivity(
                Intent(this, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                    putExtra(PlayerActivity.EXTRA_AID, item.aid)
                    putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                    putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                    putExtra(PlayerActivity.EXTRA_COVER, item.coverUrl)
                    putExtra(PlayerActivity.EXTRA_CIDS, if (item.cid > 0L) longArrayOf(item.cid) else longArrayOf())
                    putExtra(PlayerActivity.EXTRA_START_SEC, item.progressSec.coerceAtLeast(0))
                    putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, item.pubDateSec)
                }
            )
        } else {
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_BVID, item.bvid)
                    putExtra(DetailActivity.EXTRA_CID, item.cid)
                    putExtra(DetailActivity.EXTRA_TITLE, item.title)
                    putExtra(DetailActivity.EXTRA_AUTHOR, item.author)
                    putExtra(DetailActivity.EXTRA_COVER, item.coverUrl)
                    putExtra(DetailActivity.EXTRA_PROGRESS_SEC, item.progressSec)
                }
            )
        }
    }

    private fun quickRefreshRecommend() {
        val snapshot = adapter.currentItems()
        if (snapshot.isNotEmpty()) {
            recommendHistory.push(snapshot)
            updateUndoButton()
        }
        recommendLastFocusedPos = 0
        tabCache[currentTabCacheKey()]?.lastFocusedPos = 0
        val focusInGrid = currentFocus != null && isDescendantOf(currentFocus!!, binding.rvVideos)
        pendingRestoreGridPos = 0
        if (focusInGrid) {
            pendingFocusContentAfterLoad = true
        }
        suppressCacheOnNextReload = true
        reloadCurrentSection()
        TvToast.show(this, "已刷新推荐（可点击顶部「回溯」按钮恢复）")
    }

    private fun undoRecommendRefresh() {
        val prev = recommendHistory.pop()
        if (prev == null) {
            TvToast.show(this, "没有更早的刷新记录了")
            updateUndoButton()
            return
        }
        cancelPendingTopTabSwitch()
        loadJob?.cancel()
        silentRefreshJob?.cancel()
        isLoading = false
        if (currentSection != Section.RECOMMEND) {
            currentSection = Section.RECOMMEND
            topSectionTabMap.forEach { (tab, sec) -> tab.isSelected = (sec == Section.RECOMMEND) }
            binding.layoutSubBar.visibility = View.GONE
            binding.rvFavFolders.visibility = View.GONE
            binding.btnDynamicTypeToggle.visibility = View.GONE
            binding.tvSectionHint.text = "推荐 · 菜单键刷新"
        }
        binding.layoutSkeleton.visibility = View.GONE
        binding.layoutLoading.visibility = View.GONE
        binding.btnMainRetry.visibility = View.GONE
        binding.rvVideos.animate().cancel()
        binding.rvVideos.alpha = 1f
        binding.rvVideos.visibility = View.VISIBLE
        recommendLastFocusedPos = 0
        tabCache[currentTabCacheKey()]?.lastFocusedPos = 0
        adapter.submitNewList(prev)
        cachedRecommendItems = prev
        saveCurrentTabCache()
        binding.rvVideos.scrollToPosition(0)
        postFocusIfAlive(binding.rvVideos) { binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        updateUndoButton()
        TvToast.show(this, "已回溯到上次刷新前的推荐（剩余可回溯 ${recommendHistory.size} 次）")
    }

    private fun updateUndoButton() {
        val visible = shouldShowUndoButton(recommendHistory.size)
        binding.btnUndoRefresh.visibility = if (visible) View.VISIBLE else View.GONE
        binding.navLibrary.nextFocusRightId = if (visible) binding.btnUndoRefresh.id else binding.navSearch.id
        binding.navSearch.nextFocusLeftId = if (visible) binding.btnUndoRefresh.id else binding.navLibrary.id
        binding.btnUndoRefresh.nextFocusLeftId = binding.navLibrary.id
        binding.btnUndoRefresh.nextFocusRightId = binding.navSearch.id
        if (visible) binding.btnUndoRefresh.contentDescription = "回溯上次刷新 (${recommendHistory.size})"
    }

    private fun launchTvChannelMode() {
        if (tvChannelLaunchJob?.isActive == true) return
        val seedList = if (currentSection == Section.RECOMMEND) adapter.currentItems() else emptyList()
        BiliApp.tvChannelFeed.seed(seedList, 0, shuffleAll = true)
        TvToast.show(this, "正在进入「随心看」无缝换台模式…")
        tvChannelLaunchJob = lifecycleScope.launch {
            val ready = runCatching { BiliApp.tvChannelFeed.ensureSeeded(biliApi) }
                .getOrElse { err ->
                    if (err is CancellationException) throw err
                    false
                }
            if (isFinishing || isDestroyed) return@launch
            val first = BiliApp.tvChannelFeed.current()
            if (!ready || first == null) {
                TvToast.show(this@MainActivity, "获取推荐频道失败，请稍后重试")
                return@launch
            }
            startActivity(
                Intent(this@MainActivity, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_BVID, first.bvid)
                    putExtra(PlayerActivity.EXTRA_AID, first.aid)
                    putExtra(PlayerActivity.EXTRA_TITLE, first.title)
                    putExtra(PlayerActivity.EXTRA_AUTHOR, first.author)
                    putExtra(PlayerActivity.EXTRA_COVER, first.coverUrl)
                    putExtra(PlayerActivity.EXTRA_CIDS, if (first.cid > 0L) longArrayOf(first.cid) else longArrayOf())
                    putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, first.pubDateSec)
                    putExtra(PlayerActivity.EXTRA_TV_CHANNEL_MODE, true)
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        binding.root.setBackgroundResource(authStorage.homeThemeDrawableRes())
        binding.tvMainClock.visibility = if (authStorage.showClockEnabled) View.VISIBLE else View.GONE
        val targetSpan = if (authStorage.largeFontModeEnabled) 3 else 4
        val lm = binding.rvVideos.layoutManager as? GridLayoutManager
        if (lm != null && lm.spanCount != targetSpan) {
            lm.spanCount = targetSpan
            adapter.notifyDataSetChanged()
        }
        adapter.syncWatchProgress()
        val pendingRel = pendingAutoUpdateRelease
        if (pendingRel != null) {
            showAutoUpdatePromptIfResumed(pendingRel)
        } else {
            checkForUpdatesSilently(force = false)
        }
        if (needsHistoryRefreshOnResume && currentSection == Section.LIBRARY && librarySubIndex == 0) {
            needsHistoryRefreshOnResume = false
            suppressCacheOnNextReload = true
            reloadCurrentSection()
        } else {
            needsHistoryRefreshOnResume = false
        }
        if (currentSection == Section.DISCOVER) {
            val enabledParts = authStorage.getEnabledDiscoverPartitions()
            val chips = listOf("全站热门") + enabledParts.map { it.name }
            discoverSubIndex = discoverSubIndex.coerceIn(0, chips.lastIndex)
            submitSubTabsPreservingFocus(chips, discoverSubIndex)
        }
        val d = resources.displayMetrics.density
        if (authStorage.overscanSafeMarginEnabled) {
            binding.root.setPadding((52 * d).toInt(), (30 * d).toInt(), (52 * d).toInt(), (24 * d).toInt())
        } else {
            binding.root.setPadding((28 * d).toInt(), (16 * d).toInt(), (28 * d).toInt(), (10 * d).toInt())
        }
    }

    private fun switchSectionByDelta(delta: Int): Boolean {
        val browsable = listOf(Section.RECOMMEND, Section.DISCOVER, Section.DYNAMIC, Section.BANGUMI, Section.LIVE, Section.LIBRARY)
        val curIdx = browsable.indexOf(currentSection)
        if (curIdx < 0) return false
        val nextIdx = curIdx + delta
        if (nextIdx !in browsable.indices) return false
        cancelPendingTopTabSwitch()
        pendingFocusContentAfterLoad = true
        selectSection(browsable[nextIdx])
        if (tabCache[currentTabCacheKey()] == null) {
            getActiveNavView().requestFocus()
        }
        return true
    }

    private fun findRecyclerChild(rv: androidx.recyclerview.widget.RecyclerView, focused: View?): View? {
        var cur: View? = focused
        while (cur != null) {
            val parent = cur.parent
            if (parent === rv) return cur
            cur = parent as? View
        }
        return null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val focused = currentFocus
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val videoChild = findRecyclerChild(binding.rvVideos, focused)
                    if (videoChild != null) {
                        val pos = binding.rvVideos.getChildAdapterPosition(videoChild)
                        val span = (binding.rvVideos.layoutManager as? GridLayoutManager)?.spanCount ?: 4
                        if (pos in 0 until span) {
                            if (binding.rvFavFolders.visibility == View.VISIBLE && subTabAdapter.itemCount > 0) {
                                val sel = subTabAdapter.getSelectedPos().coerceIn(0, subTabAdapter.itemCount - 1)
                                binding.rvFavFolders.scrollToPosition(sel)
                                postFocusIfAlive(binding.rvFavFolders) {
                                    binding.rvFavFolders.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                                        ?: getActiveNavView().requestFocus()
                                }
                            } else {
                                getActiveNavView().requestFocus()
                            }
                            return true
                        }
                    }
                    if (focused === binding.btnDynamicTypeToggle || findRecyclerChild(binding.rvFavFolders, focused) != null) {
                        getActiveNavView().requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isFocusInTopBar()) {
                        // Commit-on-Down: if focused on a top nav tab that hasn't committed yet, switch immediately!
                        val targetSection = focused?.let { topSectionTabMap[it] }
                        if (targetSection != null && targetSection != currentSection) {
                            cancelPendingTopTabSwitch()
                            pendingFocusContentAfterLoad = false
                            selectSection(targetSection)
                        }
                        if (binding.rvFavFolders.visibility == View.VISIBLE && subTabAdapter.itemCount > 0) {
                            val sel = subTabAdapter.getSelectedPos().coerceIn(0, subTabAdapter.itemCount - 1)
                            binding.rvFavFolders.scrollToPosition(sel)
                            postFocusIfAlive(binding.rvFavFolders) {
                                binding.rvFavFolders.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                                    ?: focusCurrentGridRemembered()
                            }
                            return true
                        } else if (adapter.itemCount > 0 && binding.rvVideos.visibility == View.VISIBLE) {
                            focusCurrentGridRemembered()
                            return true
                        } else if (binding.btnMainRetry.visibility == View.VISIBLE) {
                            binding.btnMainRetry.requestFocus()
                            return true
                        }
                    }
                    if (focused === binding.btnDynamicTypeToggle) {
                        if (adapter.itemCount > 0 && binding.rvVideos.visibility == View.VISIBLE) {
                            focusCurrentGridRemembered()
                            return true
                        } else if (binding.btnMainRetry.visibility == View.VISIBLE) {
                            binding.btnMainRetry.requestFocus()
                            return true
                        }
                    }

                    val chipChild = findRecyclerChild(binding.rvFavFolders, focused)
                    if (chipChild != null) {
                        val pos = binding.rvFavFolders.getChildAdapterPosition(chipChild)
                        val switched = if (pos >= 0) subTabAdapter.commitFocusedOrPending(pos) else false
                        if (switched && binding.rvVideos.visibility != View.VISIBLE) {
                            // Newly committed uncached sub-tab is loading -> move focus to grid once loaded
                            pendingFocusContentAfterLoad = true
                            return true
                        }
                        if (adapter.itemCount > 0 && binding.rvVideos.visibility == View.VISIBLE) {
                            focusCurrentGridRemembered()
                            return true
                        } else if (binding.btnMainRetry.visibility == View.VISIBLE) {
                            binding.btnMainRetry.requestFocus()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val isLeft = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                    val isRight = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

                    if (isLeft && focused === binding.navTvMode) return true
                    if (isRight && focused === binding.navAccount) return true
                    if (binding.btnUndoRefresh.visibility == View.VISIBLE) {
                        if (isRight && focused === binding.navLibrary) {
                            binding.btnUndoRefresh.requestFocus()
                            return true
                        }
                        if (isLeft && focused === binding.navSearch) {
                            binding.btnUndoRefresh.requestFocus()
                            return true
                        }
                        if (isLeft && focused === binding.btnUndoRefresh) {
                            binding.navLibrary.requestFocus()
                            return true
                        }
                        if (isRight && focused === binding.btnUndoRefresh) {
                            binding.navSearch.requestFocus()
                            return true
                        }
                    }

                    val videoChild = findRecyclerChild(binding.rvVideos, focused)
                    if (videoChild != null) {
                        val pos = binding.rvVideos.getChildAdapterPosition(videoChild)
                        val span = (binding.rvVideos.layoutManager as? GridLayoutManager)?.spanCount ?: 4
                        val delta = TabBoundaryHelper.gridBoundaryDelta(isLeft, isRight, pos, adapter.itemCount, span)
                        if (delta != 0) {
                            return true
                        }
                    }

                    if (focused === binding.btnDynamicTypeToggle) {
                        if (isLeft) return true
                        if (isRight && binding.rvFavFolders.visibility == View.VISIBLE && subTabAdapter.itemCount > 0) {
                            binding.rvFavFolders.scrollToPosition(0)
                            postFocusIfAlive(binding.rvFavFolders) {
                                binding.rvFavFolders.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            }
                            return true
                        }
                    }

                    val chipChild = findRecyclerChild(binding.rvFavFolders, focused)
                    if (chipChild != null) {
                        val pos = binding.rvFavFolders.getChildAdapterPosition(chipChild)
                        val delta = TabBoundaryHelper.linearBoundaryDelta(isLeft, isRight, pos, subTabAdapter.itemCount)
                        if (delta == -1 && binding.btnDynamicTypeToggle.visibility == View.VISIBLE) {
                            binding.btnDynamicTypeToggle.requestFocus()
                            return true
                        }
                        if (delta != 0) {
                            return true
                        }
                    }

                    if (focused === binding.btnMainRetry) {
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun postFocusIfAlive(targetView: View, action: () -> Unit) {
        targetView.post {
            if (!isFinishing && !isDestroyed && targetView.isAttachedToWindow) {
                action()
            }
        }
    }

    private fun focusCurrentGridRemembered() {
        val count = adapter.itemCount
        if (count <= 0) return
        val saved = (tabCache[currentTabCacheKey()]?.lastFocusedPos ?: 0).coerceIn(0, count - 1)
        binding.rvVideos.scrollToPosition(saved)
        postFocusIfAlive(binding.rvVideos) {
            binding.rvVideos.findViewHolderForAdapterPosition(saved)?.itemView?.requestFocus()
                ?: binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
        }
    }

    private fun removeVideoAndKeepFocus(bvid: String) {
        val prevIdx = adapter.indexOfBvid(bvid)
        adapter.removeByBvid(bvid)
        if (prevIdx >= 0) {
            val newCount = adapter.itemCount
            if (newCount > 0) {
                val target = prevIdx.coerceAtMost(newCount - 1)
                postFocusIfAlive(binding.rvVideos) {
                    binding.rvVideos.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
                }
            } else {
                getActiveNavView().requestFocus()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (currentSection == Section.RECOMMEND) {
                quickRefreshRecommend()
            } else {
                val videoChild = findRecyclerChild(binding.rvVideos, currentFocus)
                if (videoChild != null) {
                    val pos = binding.rvVideos.getChildAdapterPosition(videoChild)
                    pendingRestoreGridPos = if (pos >= 0) pos else 0
                    pendingFocusContentAfterLoad = true
                } else {
                    pendingRestoreGridPos = 0
                }
                suppressCacheOnNextReload = true
                reloadCurrentSection()
                TvToast.show(this, "已刷新列表")
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND && currentSection == Section.RECOMMEND) {
            undoRecommendRefresh()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            cancelPendingTopTabSwitch()
            startActivity(Intent(this, SearchActivity::class.java))
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
            cancelPendingTopTabSwitch()
            val sections = Section.values()
            val delta = if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) +1 else -1
            val nextIdx = nextSectionOrdinal(currentSection.ordinal, sections.size, delta)
            selectSection(sections[nextIdx])
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isFocusInTopBar()) {
                    binding.rvVideos.scrollToPosition(0)
                    getActiveNavView().requestFocus()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs > 2000L) {
                    lastBackPressMs = now
                    TvToast.show(this@MainActivity, "再按一次返回键退出")
                } else {
                    finish()
                }
            }
        })
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            hoverPreviewCache.evictAll()
        }
    }

    override fun onDestroy() {
        cancelPendingTopTabSwitch()
        prefetchJob?.cancel()
        silentRefreshJob?.cancel()
        hoverPreviewJob?.cancel()
        hoverPreviewCache.evictAll()
        ambientBackdrop.release()
        super.onDestroy()
    }

    private var hoverPreviewJob: Job? = null
    private val hoverPreviewCache = object : android.util.LruCache<String, List<Bitmap>>(6 * 1024) {
        override fun sizeOf(key: String, value: List<Bitmap>): Int {
            val bytes = value.sumOf { it.allocationByteCount }
            return (bytes / 1024).coerceAtLeast(1)
        }
    }

    private fun loadHoverPreviewFrames(bvid: String, onReady: (List<Bitmap>) -> Unit) {
        hoverPreviewCache.get(bvid)?.let {
            onReady(it)
            return
        }
        hoverPreviewJob?.cancel()
        hoverPreviewJob = lifecycleScope.launch {
            val frames = withContext(Dispatchers.IO) {
                runCatching {
                    val meta = biliApi.fetchVideoshot(bvid) ?: return@runCatching emptyList<Bitmap>()
                    val sheetUrl = meta.imageUrls.firstOrNull() ?: return@runCatching emptyList<Bitmap>()
                    val req = okhttp3.Request.Builder()
                        .url(sheetUrl)
                        .header("Referer", com.bililitetv.network.BiliHttpClient.REFERER)
                        .build()
                    val bytes = BiliApp.httpClient.okHttpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.bytes()
                    } ?: return@runCatching emptyList<Bitmap>()
                    ensureActive()
                    if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) return@runCatching emptyList<Bitmap>()
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                        bounds.outWidth.toLong() * bounds.outHeight.toLong() > 4096L * 4096L
                    ) return@runCatching emptyList<Bitmap>()
                    val sheet = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching emptyList<Bitmap>()
                    try {
                        val cols = meta.xLen.coerceAtLeast(1)
                        val rows = meta.yLen.coerceAtLeast(1)
                        val cellW = (sheet.width / cols).coerceAtLeast(1)
                        val cellH = (sheet.height / rows).coerceAtLeast(1)
                        val total = (cols * rows).coerceAtMost(meta.timestampsSec.size.coerceAtLeast(1))
                        val step = (total / 6).coerceAtLeast(1)
                        val out = mutableListOf<Bitmap>()
                        var idx = 0
                        while (idx < total && out.size < 6) {
                            val r = idx / cols
                            val c = idx % cols
                            val x = c * cellW
                            val y = r * cellH
                            if (x + cellW <= sheet.width && y + cellH <= sheet.height) {
                                out.add(Bitmap.createBitmap(sheet, x, y, cellW, cellH))
                            }
                            idx += step
                        }
                        out
                    } finally {
                        sheet.recycle()
                    }
                }.onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())
            }
            if (isFinishing || isDestroyed) return@launch
            if (frames.isNotEmpty()) {
                hoverPreviewCache.put(bvid, frames)
                onReady(frames)
            }
        }
    }
}
