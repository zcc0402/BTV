package com.bililitetv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.bililitetv.BiliApp
import com.bililitetv.databinding.ActivitySpaceBinding
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.model.UpLiveStatus
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.ImageUrlOptimizer
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

class SpaceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MID = "extra_mid"
        const val EXTRA_NAME = "extra_name"

        internal fun clampSpaceFocusPos(targetPos: Int, itemCount: Int): Int {
            if (itemCount <= 0) return -1
            return targetPos.coerceIn(0, itemCount - 1)
        }

        internal fun nextVisibleHeaderIndex(currentIdx: Int, count: Int, delta: Int): Int {
            if (count <= 0) return -1
            return (currentIdx + delta).coerceIn(0, count - 1)
        }

        internal fun spacePrefetchTargetKeys(currentKey: String): List<String> = when (currentKey) {
            "VIDEOS_0" -> listOf("DYNAMICS", "VIDEOS_1")
            "VIDEOS_1" -> listOf("DYNAMICS", "VIDEOS_2")
            "VIDEOS_2" -> listOf("DYNAMICS", "VIDEOS_0")
            "DYNAMICS" -> listOf("ARTICLES", "VIDEOS_0")
            "ARTICLES" -> listOf("DYNAMICS", "VIDEOS_0")
            else -> listOf("DYNAMICS", "VIDEOS_0")
        }
    }

    private val prefetchedSpaceCovers = LinkedHashSet<String>()
    private var focusStreamPrefetchJob: kotlinx.coroutines.Job? = null
    private var spaceTabPrefetchJob: kotlinx.coroutines.Job? = null

    private fun prefetchSpaceCoversAhead(focusedPos: Int) {
        if (isFinishing || isDestroyed || focusedPos < 0) return
        val items = adapter.currentItems()
        if (items.isEmpty()) return
        val span = (binding.rvUpVideos.layoutManager as? GridLayoutManager)?.spanCount ?: 4
        val start = focusedPos + 1
        val end = (start + span * 2).coerceAtMost(items.size)
         for (i in start until end) {
            enqueueSpaceCoverPrefetch(items[i].coverUrl)
        }
    }

    private fun enqueueSpaceCoverPrefetch(rawUrl: String) {
        val cover = ImageUrlOptimizer.forCardCover(rawUrl)
        if (cover.isBlank() || !prefetchedSpaceCovers.add(cover)) return
        if (prefetchedSpaceCovers.size > 192) {
            val iter = prefetchedSpaceCovers.iterator()
            repeat(48) { if (iter.hasNext()) { iter.next(); iter.remove() } }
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

    private fun scheduleFocusStreamPrefetch(item: VideoItem) {
        focusStreamPrefetchJob?.cancel()
        if (item.roomId > 0L || item.seasonId > 0L) return
        if (!item.bvid.startsWith("BV", ignoreCase = true)) return
        val qn = BiliApp.authStorage.preferredQn
        if (item.cid > 0L && com.bililitetv.util.StreamPrefetchCache.containsFresh(item.bvid, item.cid, qn)) return
        if (item.cid <= 0L && com.bililitetv.util.StreamPrefetchCache.containsFreshForBvid(item.bvid, qn)) return
        focusStreamPrefetchJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(260L)
            if (isFinishing || isDestroyed) return@launch
            runCatching {
                val cid = if (item.cid > 0L) item.cid else biliApi.fetchVideoDetail(item.bvid).cid
                if (cid <= 0L || isFinishing || isDestroyed) return@runCatching
                if (com.bililitetv.util.StreamPrefetchCache.containsFresh(item.bvid, cid, qn)) return@runCatching
                val info = biliApi.fetchPlayStream(item.bvid, cid, qn)
                if (!isFinishing && !isDestroyed) {
                    com.bililitetv.util.StreamPrefetchCache.put(item.bvid, cid, qn, info)
                    BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
            }
        }
    }

    private enum class SpaceTab(val label: String) {
        VIDEOS("投稿视频"),
        DYNAMICS("动态"),
        ARTICLES("专栏")
    }

    private data class SpaceTabCache(
        val items: List<VideoItem>,
        val page: Int,
        val dynamicOffset: String,
        val hasMore: Boolean,
        val lastFocusedPos: Int = 0
    )

    private lateinit var binding: ActivitySpaceBinding
    private lateinit var biliApi: BiliApi
    private lateinit var adapter: VideoCardAdapter
    private lateinit var tabAdapter: ChipAdapter

    private var mid = 0L
    private var upName = ""
    private var currentTab = SpaceTab.VIDEOS
    private var page = 1
    private var dynamicOffset = ""
    private var isLoading = false
    private var spaceLoadJob: kotlinx.coroutines.Job? = null
    private var spaceLoadSeq: Long = 0L
    private var hasMore = true
    private var isFollowing = false
    private var isModifyingFollow = false
    private var liveStatus: UpLiveStatus = UpLiveStatus(false)
    private val sortOptions = listOf("pubdate" to "最新发布", "click" to "最多播放", "stow" to "最多收藏")
    private var sortIndex = 0
    private val tabCache = HashMap<String, SpaceTabCache>()
    private var focusGridAfterInitialLoad = true
    private var lastFocusedVideoPos = 0
    private var pendingFocusGridPos = -1

    private fun currentCacheKey(): String =
        if (currentTab == SpaceTab.VIDEOS) "VIDEOS_$sortIndex" else currentTab.name

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySpaceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mid = intent.getLongExtra(EXTRA_MID, 0L)
        upName = intent.getStringExtra(EXTRA_NAME).orEmpty()
        if (mid <= 0L) {
            finish()
            return
        }

        val authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        binding.tvUpName.text = upName.ifBlank { "UP 主空间" }
        binding.tvUpUid.text = "UID: $mid"

        tabAdapter = ChipAdapter(selectOnFocus = true) { pos, _ ->
            val target = SpaceTab.entries.getOrNull(pos) ?: return@ChipAdapter
            if (target == currentTab) return@ChipAdapter
            saveCurrentCache()
            currentTab = target
            focusGridAfterInitialLoad = false
            tabAdapter.setSelected(pos)
            binding.btnSortSpace.visibility = if (currentTab == SpaceTab.VIDEOS) View.VISIBLE else View.GONE
            loadTabWithCache()
        }
        binding.rvSpaceTabs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSpaceTabs.adapter = tabAdapter
        (binding.rvSpaceTabs.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        tabAdapter.submit(SpaceTab.entries.map { it.label }, 0)

        adapter = VideoCardAdapter(
            onClick = { item -> handleItemClick(item, authStorage.directPlayOnClick) },
            onLongClick = { item -> handleItemClick(item, directPlay = false) },
            onNearEnd = { loadPage(reset = false) },
            onItemFocusedAt = { item, pos ->
                lastFocusedVideoPos = pos
                prefetchSpaceCoversAhead(pos)
                scheduleFocusStreamPrefetch(item)
            }
        )
        val gridLm = TvGridLayoutManager(this, if (authStorage.largeFontModeEnabled) 3 else 4, trapHorizontalEdges = true).apply {
            initialPrefetchItemCount = 8
        }
        binding.rvUpVideos.layoutManager = gridLm
        binding.rvUpVideos.setHasFixedSize(true)
        binding.rvUpVideos.setItemViewCacheSize(16)
        binding.rvUpVideos.recycledViewPool.setMaxRecycledViews(0, 24)
        binding.btnSpaceRetry.setOnClickListener { loadPage(reset = true) }
        binding.rvUpVideos.adapter = adapter
        (binding.rvUpVideos.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.btnUpLive.setOnClickListener {
            if (liveStatus.isLive && liveStatus.roomId > 0L) {
                startActivity(
                    Intent(this, LivePlayerActivity::class.java).apply {
                        putExtra(LivePlayerActivity.EXTRA_ROOM_ID, liveStatus.roomId)
                        putExtra(LivePlayerActivity.EXTRA_TITLE, liveStatus.title.ifBlank { "$upName 的直播间" })
                        putExtra(LivePlayerActivity.EXTRA_UNAME, upName)
                    }
                )
            }
        }

        binding.btnSpaceHome.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            finish()
        }
        binding.btnSortSpace.setOnClickListener {
            saveCurrentCache()
            sortIndex = (sortIndex + 1) % sortOptions.size
            binding.btnSortSpace.text = "排序 · ${sortOptions[sortIndex].second}"
            focusGridAfterInitialLoad = false
            loadTabWithCache()
        }

        binding.btnFollowUp.setOnClickListener {
            if (!authStorage.isLoggedIn()) {
                TvDarkModal.showMessage(
                    context = this,
                    title = "需要登录",
                    message = "扫码登录后即可关注 $upName，是否前往登录？",
                    positiveLabel = "立即扫码登录"
                ) {
                    startActivity(Intent(this, LoginActivity::class.java))
                }
                return@setOnClickListener
            }
            if (isModifyingFollow) return@setOnClickListener
            isModifyingFollow = true
            lifecycleScope.launch {
                try {
                    val target = !isFollowing
                    val ok = try {
                        biliApi.modifyFollow(mid, target)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        isFollowing = target
                        updateFollowButton()
                        TvToast.show(this@SpaceActivity, if (isFollowing) "已关注" else "已取消关注")
                    } else {
                        TvToast.show(this@SpaceActivity, "操作失败，请稍后重试")
                    }
                } finally {
                    isModifyingFollow = false
                }
            }
        }

        lifecycleScope.launch {
            val following = runCatching { biliApi.checkFollowing(mid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(false)
            if (isFinishing || isDestroyed) return@launch
            isFollowing = following
            updateFollowButton()
        }
        lifecycleScope.launch {
            val st = runCatching { biliApi.fetchUpLiveStatus(mid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(UpLiveStatus(false))
            if (isFinishing || isDestroyed) return@launch
            liveStatus = st
            if (st.isLive && st.roomId > 0L) {
                binding.btnUpLive.text = if (st.title.isNotBlank()) "直播中 · ${st.title.take(14)}" else "直播中 · 进入直播间"
                binding.btnUpLive.visibility = View.VISIBLE
                val targetRoomId = st.roomId
                val liveQn = 10000
                if (!com.bililitetv.util.LiveStreamPrefetchCache.containsFresh(targetRoomId, liveQn)) {
                    lifecycleScope.launch {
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
                }
            }
        }
        loadPage(reset = true)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val itemRoot = findRecyclerChild(binding.rvUpVideos, currentFocus)
                val pos = if (itemRoot != null) binding.rvUpVideos.getChildAdapterPosition(itemRoot) else -1
                val span = (binding.rvUpVideos.layoutManager as? GridLayoutManager)?.spanCount ?: 4
                if (pos >= span) {
                    binding.rvUpVideos.scrollToPosition(0)
                    binding.rvUpVideos.post {
                        if (isFinishing || isDestroyed) return@post
                        binding.rvUpVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.btnFollowUp.requestFocus()
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU && currentTab == SpaceTab.VIDEOS) {
            saveCurrentCache()
            sortIndex = (sortIndex + 1) % sortOptions.size
            binding.btnSortSpace.text = "排序 · ${sortOptions[sortIndex].second}"
            focusGridAfterInitialLoad = false
            if (findRecyclerChild(binding.rvUpVideos, currentFocus) != null) pendingFocusGridPos = 0
            loadTabWithCache()
            TvToast.show(this, "排序 · ${sortOptions[sortIndex].second}")
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
            val tabs = SpaceTab.entries
            val delta = if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) +1 else -1
            val nextIdx = MainActivity.nextSectionOrdinal(currentTab.ordinal, tabs.size, delta)
            val target = tabs[nextIdx]
            if (target != currentTab) {
                val wasInGrid = findRecyclerChild(binding.rvUpVideos, currentFocus) != null
                saveCurrentCache()
                currentTab = target
                if (wasInGrid) pendingFocusGridPos = tabCache[currentCacheKey()]?.lastFocusedPos ?: 0
                focusGridAfterInitialLoad = false
                tabAdapter.setSelected(nextIdx)
                binding.rvSpaceTabs.smoothScrollToPosition(nextIdx)
                binding.btnSortSpace.visibility = if (currentTab == SpaceTab.VIDEOS) View.VISIBLE else View.GONE
                loadTabWithCache()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun saveCurrentCache() {
        val items = adapter.currentItems()
        if (items.isEmpty()) return
        tabCache[currentCacheKey()] = SpaceTabCache(
            items = items,
            page = page,
            dynamicOffset = dynamicOffset,
            hasMore = hasMore,
            lastFocusedPos = lastFocusedVideoPos
        )
    }

    private fun scheduleSpaceTabPrefetch(currentKey: String) {
        spaceTabPrefetchJob?.cancel()
        val targets = spacePrefetchTargetKeys(currentKey).filter { it != currentKey && !tabCache.containsKey(it) }
        if (targets.isEmpty()) return
        spaceTabPrefetchJob = lifecycleScope.launch {
            delay(350L)
            if (isFinishing || isDestroyed) return@launch
            coroutineScope {
                targets.map { targetKey ->
                    async {
                        if (isFinishing || isDestroyed || tabCache.containsKey(targetKey)) return@async
                        runCatching {
                            val entry = when (targetKey) {
                                "VIDEOS_0" -> {
                                    val items = biliApi.fetchUpSpaceVideos(mid, 1, sortOptions[0].first)
                                    SpaceTabCache(items, page = 1, dynamicOffset = "", hasMore = items.isNotEmpty())
                                }
                                "VIDEOS_1" -> {
                                    val items = biliApi.fetchUpSpaceVideos(mid, 1, sortOptions[1].first)
                                    SpaceTabCache(items, page = 1, dynamicOffset = "", hasMore = items.isNotEmpty())
                                }
                                "VIDEOS_2" -> {
                                    val items = biliApi.fetchUpSpaceVideos(mid, 1, sortOptions[2].first)
                                    SpaceTabCache(items, page = 1, dynamicOffset = "", hasMore = items.isNotEmpty())
                                }
                                "DYNAMICS" -> {
                                    val res = biliApi.fetchUpSpaceDynamics(mid, "")
                                    SpaceTabCache(res.items, page = 1, dynamicOffset = res.nextOffset, hasMore = res.nextOffset.isNotBlank())
                                }
                                "ARTICLES" -> {
                                    val items = biliApi.fetchUpSpaceArticles(mid, 1)
                                    SpaceTabCache(items, page = 1, dynamicOffset = "", hasMore = items.isNotEmpty())
                                }
                                else -> null
                            }
                            if (entry != null && !isFinishing && !isDestroyed && !tabCache.containsKey(targetKey)) {
                                tabCache[targetKey] = entry
                            }
                        }.onFailure { err ->
                            if (err is kotlinx.coroutines.CancellationException) throw err
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun visibleHeaderButtons(): List<View> =
        listOf(binding.btnUpLive, binding.btnSpaceHome, binding.btnSortSpace, binding.btnFollowUp)
            .filter { it.visibility == View.VISIBLE }

    private fun focusGridAt(targetPos: Int) {
        val clamped = clampSpaceFocusPos(targetPos, adapter.itemCount)
        if (clamped < 0) return
        binding.rvUpVideos.scrollToPosition(clamped)
        binding.rvUpVideos.post {
            if (isFinishing || isDestroyed) return@post
            binding.rvUpVideos.findViewHolderForAdapterPosition(clamped)?.itemView?.requestFocus()
                ?: binding.rvUpVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
        }
    }

    private fun loadTabWithCache() {
        val cached = tabCache[currentCacheKey()]
        if (cached != null && cached.items.isNotEmpty()) {
            spaceLoadJob?.cancel()
            spaceLoadSeq++
            isLoading = false
            page = cached.page
            dynamicOffset = cached.dynamicOffset
            hasMore = cached.hasMore
            binding.btnSpaceRetry.visibility = View.GONE
            binding.tvSpaceStatus.text = currentTab.label
            prefetchCovers(cached.items)
            adapter.submitNewList(cached.items)
            val targetPos = if (pendingFocusGridPos >= 0) pendingFocusGridPos else cached.lastFocusedPos
            val clamped = clampSpaceFocusPos(targetPos, cached.items.size)
            if (clamped >= 0) binding.rvUpVideos.scrollToPosition(clamped)
            if (pendingFocusGridPos >= 0) {
                pendingFocusGridPos = -1
                focusGridAt(targetPos)
            }
            return
        }
        loadPage(reset = true)
    }

    private fun prefetchCovers(items: List<VideoItem>) {
        if (isFinishing || isDestroyed) return
         items.take(12).forEach { item ->
            enqueueSpaceCoverPrefetch(item.coverUrl)
         }
    }

    private fun findRecyclerChild(rv: androidx.recyclerview.widget.RecyclerView, focused: View?): View? {
        var cur: View? = focused
        while (cur != null) {
            if (cur.parent === rv) return cur
            cur = cur.parent as? View
        }
        return null
    }

    private fun isFocusInTabsOrHeader(): Boolean {
        val f = currentFocus ?: return false
        if (findRecyclerChild(binding.rvSpaceTabs, f) != null) return true
        return f === binding.btnFollowUp || f === binding.btnSortSpace || f === binding.btnSpaceHome || f === binding.btnUpLive
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val focused = currentFocus
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val itemRoot = findRecyclerChild(binding.rvUpVideos, focused)
                    if (itemRoot != null) {
                        val pos = binding.rvUpVideos.getChildAdapterPosition(itemRoot)
                        val span = (binding.rvUpVideos.layoutManager as? GridLayoutManager)?.spanCount ?: 4
                        if (pos in 0 until span && tabAdapter.itemCount > 0) {
                            val sel = tabAdapter.getSelectedPos().coerceIn(0, tabAdapter.itemCount - 1)
                            binding.rvSpaceTabs.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                                ?: binding.btnFollowUp.requestFocus()
                            return true
                        }
                    }
                    if (findRecyclerChild(binding.rvSpaceTabs, focused) != null) {
                        if (binding.btnSortSpace.visibility == View.VISIBLE) {
                            binding.btnSortSpace.requestFocus()
                        } else {
                            binding.btnFollowUp.requestFocus()
                        }
                        return true
                    }
                    if (visibleHeaderButtons().any { it === focused }) return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (focused === binding.btnFollowUp || focused === binding.btnSortSpace || focused === binding.btnSpaceHome || focused === binding.btnUpLive) {
                        if (tabAdapter.itemCount > 0) {
                            val sel = tabAdapter.getSelectedPos().coerceIn(0, tabAdapter.itemCount - 1)
                            binding.rvSpaceTabs.scrollToPosition(sel)
                            binding.rvSpaceTabs.post {
                                if (!isFinishing && !isDestroyed) {
                                    binding.rvSpaceTabs.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                                }
                            }
                            return true
                        }
                    }
                    val tabChild = findRecyclerChild(binding.rvSpaceTabs, focused)
                    if (tabChild != null) {
                        val pos = binding.rvSpaceTabs.getChildAdapterPosition(tabChild)
                        if (pos >= 0 && pos != tabAdapter.getSelectedPos()) {
                            pendingFocusGridPos = tabCache[currentCacheKey()]?.lastFocusedPos ?: 0
                            tabAdapter.commitFocusedOrPending(pos)
                            if (!isLoading && adapter.itemCount > 0) {
                                val target = pendingFocusGridPos
                                pendingFocusGridPos = -1
                                focusGridAt(target)
                            }
                            return true
                        }
                        if (isLoading) {
                            pendingFocusGridPos = 0
                            return true
                        }
                        if (adapter.itemCount > 0) {
                            focusGridAt(tabCache[currentCacheKey()]?.lastFocusedPos ?: 0)
                            return true
                        } else if (binding.btnSpaceRetry.visibility == View.VISIBLE) {
                            binding.btnSpaceRetry.requestFocus()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val headerBtns = visibleHeaderButtons()
                    val headerIdx = headerBtns.indexOfFirst { it === focused }
                    if (headerIdx >= 0) {
                        val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) +1 else -1
                        val nextIdx = nextVisibleHeaderIndex(headerIdx, headerBtns.size, delta)
                        if (nextIdx != headerIdx) headerBtns[nextIdx].requestFocus()
                        return true
                    }
                    // Clamp horizontal focus inside the 3 space tabs so Right on 专栏 never jumps into retry/grid
                    val tabChild = findRecyclerChild(binding.rvSpaceTabs, focused)
                    if (tabChild != null) {
                        val pos = binding.rvSpaceTabs.getChildAdapterPosition(tabChild)
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && pos == 0) return true
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && pos == tabAdapter.itemCount - 1) return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleItemClick(item: VideoItem, directPlay: Boolean) {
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
        if (directPlay) {
            startActivity(
                Intent(this, PlayerActivity::class.java).apply {
                    putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                    putExtra(PlayerActivity.EXTRA_AID, item.aid)
                    putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                    putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                    putExtra(PlayerActivity.EXTRA_COVER, item.coverUrl)
                    putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, item.pubDateSec)
                }
            )
        } else {
            openDetail(item)
        }
    }

    private fun openDetail(item: VideoItem) {
        startActivity(
            Intent(this, DetailActivity::class.java).apply {
                putExtra(DetailActivity.EXTRA_BVID, item.bvid)
                putExtra(DetailActivity.EXTRA_TITLE, item.title)
                putExtra(DetailActivity.EXTRA_AUTHOR, item.author)
                putExtra(DetailActivity.EXTRA_COVER, item.coverUrl)
            }
        )
    }

    private fun updateFollowButton() {
        binding.btnFollowUp.text = if (isFollowing) "✓ 已关注 UP 主" else "+ 关注 UP 主"
    }

    private fun loadPage(reset: Boolean) {
        if (reset) {
            spaceLoadJob?.cancel()
            if (findRecyclerChild(binding.rvUpVideos, currentFocus) != null) {
                if (pendingFocusGridPos < 0) pendingFocusGridPos = 0
                val sel = tabAdapter.getSelectedPos().coerceIn(0, (tabAdapter.itemCount - 1).coerceAtLeast(0))
                binding.rvSpaceTabs.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                    ?: binding.btnFollowUp.requestFocus()
            }
            isLoading = false
            page = 1
            dynamicOffset = ""
            hasMore = true
            binding.btnSpaceRetry.visibility = View.GONE
            binding.tvSpaceStatus.text = "正在加载${currentTab.label}…"
        } else {
            if (isLoading || !hasMore) return
            page += 1
        }
        isLoading = true

        val tabSnapshot = currentTab
        val cacheKeySnapshot = currentCacheKey()
        val sortKeySnapshot = sortOptions[sortIndex].first
        val reqPage = page
        val reqOffset = dynamicOffset
        val mySeq = ++spaceLoadSeq
        spaceLoadJob = lifecycleScope.launch {
            var nextDynOffset = reqOffset
            var dynHasMore = hasMore
            runCatching {
                when (tabSnapshot) {
                    SpaceTab.VIDEOS -> biliApi.fetchUpSpaceVideos(mid, reqPage, sortKeySnapshot)
                    SpaceTab.ARTICLES -> biliApi.fetchUpSpaceArticles(mid, reqPage)
                    SpaceTab.DYNAMICS -> {
                        val res = biliApi.fetchUpSpaceDynamics(mid, reqOffset)
                        nextDynOffset = res.nextOffset
                        if (nextDynOffset.isBlank()) dynHasMore = false
                        res.items
                    }
                }
            }.onSuccess { list ->
                if (isFinishing || isDestroyed || mySeq != spaceLoadSeq || tabSnapshot != currentTab || cacheKeySnapshot != currentCacheKey()) {
                    return@onSuccess
                }
                if (tabSnapshot == SpaceTab.DYNAMICS) {
                    dynamicOffset = nextDynOffset
                    hasMore = dynHasMore
                }
                binding.tvSpaceStatus.text = if (list.isEmpty() && reset) "暂无${tabSnapshot.label}" else tabSnapshot.label
                if (reset) {
                    prefetchCovers(list)
                    adapter.submitNewList(list)
                    binding.rvUpVideos.scrollToPosition(0)
                    if (pendingFocusGridPos >= 0) {
                        val target = pendingFocusGridPos
                        pendingFocusGridPos = -1
                        focusGridAfterInitialLoad = false
                        if (list.isNotEmpty()) {
                            focusGridAt(target)
                        } else {
                            val sel = tabAdapter.getSelectedPos().coerceIn(0, (tabAdapter.itemCount - 1).coerceAtLeast(0))
                            binding.rvSpaceTabs.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                                ?: binding.btnFollowUp.requestFocus()
                        }
                    } else
                    // ONLY auto-focus the first card on initial page open; NEVER steal focus when switching tabs!
                    if (focusGridAfterInitialLoad && !isFocusInTabsOrHeader()) {
                        focusGridAfterInitialLoad = false
                        binding.rvUpVideos.post {
                            if (isFinishing || isDestroyed) return@post
                            if (!isFocusInTabsOrHeader()) {
                                binding.rvUpVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                                    ?: binding.btnFollowUp.requestFocus()
                            }
                        }
                    } else {
                        focusGridAfterInitialLoad = false
                    }
                } else {
                    if (list.isEmpty()) hasMore = false
                    prefetchCovers(list)
                    adapter.appendItems(list)
                }
                saveCurrentCache()
                if (reset) scheduleSpaceTabPrefetch(cacheKeySnapshot)
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                if (isFinishing || isDestroyed || mySeq != spaceLoadSeq || tabSnapshot != currentTab || cacheKeySnapshot != currentCacheKey()) {
                    return@onFailure
                }
                if (reset) {
                    adapter.submitNewList(emptyList())
                    binding.tvSpaceStatus.text = "加载失败: ${err.message}"
                    binding.btnSpaceRetry.visibility = View.VISIBLE
                    if (!isFocusInTabsOrHeader()) {
                        binding.btnSpaceRetry.requestFocus()
                    }
                } else {
                    page = (page - 1).coerceAtLeast(1)
                    if (!isFinishing && !isDestroyed) {
                        TvToast.show(this@SpaceActivity, "加载更多失败，请稍后重试")
                    }
                }
            }
            if (mySeq == spaceLoadSeq) {
                isLoading = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val targetSpan = if (BiliApp.authStorage.largeFontModeEnabled) 3 else 4
        val lm = binding.rvUpVideos.layoutManager as? GridLayoutManager
        if (lm != null && lm.spanCount != targetSpan) {
            lm.spanCount = targetSpan
            adapter.notifyDataSetChanged()
        }
        adapter.syncWatchProgress()
        if (currentFocus == null && adapter.itemCount > 0) focusGridAt(lastFocusedVideoPos)
    }
}
