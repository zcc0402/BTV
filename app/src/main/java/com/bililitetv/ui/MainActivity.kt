package com.bililitetv.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.data.PartitionCatalog
import com.bililitetv.databinding.ActivityMainBinding
import com.bililitetv.model.AuthExpiredException
import com.bililitetv.model.FavFolder
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.AmbientBackdropHelper
import com.bililitetv.util.FeedSnapshotStack
import com.bililitetv.util.UpdateManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private var cachedRecommendItems: List<VideoItem> = emptyList()
    }

    private enum class Section { RECOMMEND, DISCOVER, DYNAMIC, MEDIA, LIBRARY }

    private lateinit var binding: ActivityMainBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private lateinit var adapter: VideoCardAdapter
    private lateinit var ambientBackdrop: AmbientBackdropHelper
    private lateinit var subTabAdapter: ChipAdapter

    private var currentSection = Section.RECOMMEND
    private var discoverSubIndex = 0 // 0 = 热门, 1..N = PartitionCatalog
    private var dynamicUps: List<Pair<Long, String>> = emptyList()
    private var selectedDynamicUpMid = 0L
    private var mediaSubIndex = 0 // 0 = 追番, 1 = 热门直播, 2 = 关注直播
    private var librarySubIndex = 0 // 0 = 历史, 1 = 稍后再看, 2+ = 收藏夹
    private var favFolders: List<FavFolder> = emptyList()

    private var pageIndex = 1
    private var dynamicOffset = ""
    private var historyMax = 0L
    private var historyViewAt = 0L
    private var isLoading = false
    private var hasMore = true
    private var isOpeningBangumi = false
    private var loadJob: Job? = null
    private var lastBackPressMs = 0L
    private var recommendLastFocusedPos = 0
    private val recommendHistory = FeedSnapshotStack<VideoItem>(maxDepth = 10)

    private val subScreenLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            updateAccountLabel()
            if (res.resultCode == RESULT_OK) reloadCurrentSection()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        setupLists()
        setupTopNav()
        setupBackNavigation()
        updateAccountLabel()

        lifecycleScope.launch {
            biliApi.ensureBuvid()
            if (cachedRecommendItems.isNotEmpty()) {
                currentSection = Section.RECOMMEND
                binding.navRecommend.isSelected = true
                binding.rvFavFolders.visibility = View.GONE
                binding.tvSectionHint.text = "推荐 · 菜单键刷新"
                adapter.submitNewList(cachedRecommendItems)
                binding.rvVideos.post {
                    binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        ?: binding.navRecommend.requestFocus()
                }
            } else {
                binding.navRecommend.requestFocus()
                selectSection(Section.RECOMMEND)
            }
        }
        checkForUpdatesSilently()
        checkCookieHealthSilently()
    }

    private fun checkCookieHealthSilently() {
        if (!authStorage.isLoggedIn()) return
        lifecycleScope.launch {
            val status = biliApi.checkCookieStatus()
            if (!status.loggedIn || status.needsRefresh) {
                TvToast.show(this@MainActivity, status.message, 4200L)
            }
        }
    }

    private fun checkForUpdatesSilently() {
        if (authStorage.githubRepo.isBlank()) return
        lifecycleScope.launch {
            val info = runCatching {
                UpdateManager.checkLatestRelease(this@MainActivity, authStorage.githubRepo)
            }.getOrNull() ?: return@launch
            TvDarkModal.showMessage(
                context = this@MainActivity,
                title = "发现新版本 v${info.versionName}",
                message = info.notes,
                positiveLabel = "立即下载并安装"
            ) {
                lifecycleScope.launch {
                    val res = UpdateManager.downloadAndInstall(this@MainActivity, info) { pct ->
                        TvToast.show(this@MainActivity, "更新下载中 $pct%")
                    }
                    res.onFailure { err ->
                        CrashLogger.logError("UPDATE", "Auto update failed", err)
                        TvToast.show(this@MainActivity, "更新失败: ${err.message}", 3200L)
                    }
                }
            }
        }
    }

    private fun setupLists() {
        ambientBackdrop = AmbientBackdropHelper(this, lifecycleScope, binding.root)
        adapter = VideoCardAdapter(
            onClick = { item -> handleCardClick(item, forceDetail = false) },
            onLongClick = { item -> showCardContextMenu(item) },
            onNearEnd = { loadNextPage() },
            onItemFocused = { item ->
                if (authStorage.ambientBackdropEnabled) ambientBackdrop.onFocusCover(item.coverUrl)
                if (currentSection == Section.RECOMMEND) {
                    val idx = adapter.currentItems().indexOfFirst { it.bvid == item.bvid }
                    if (idx >= 0) recommendLastFocusedPos = idx
                }
            },
            onRequestHoverPreview = { item, onReady ->
                if (authStorage.hoverPreviewEnabled) {
                    loadHoverPreviewFrames(item.bvid, onReady)
                }
            }
        )
        val gridLm = TvGridLayoutManager(this, 4).apply {
            initialPrefetchItemCount = 8
        }
        binding.rvVideos.layoutManager = gridLm
        binding.rvVideos.setHasFixedSize(true)
        binding.rvVideos.setItemViewCacheSize(12)
        binding.rvVideos.adapter = adapter
        (binding.rvVideos.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.btnMainRetry.setOnClickListener {
            if (requiresLoginForCurrentView() && !authStorage.isLoggedIn()) {
                subScreenLauncher.launch(Intent(this, LoginActivity::class.java))
            } else {
                reloadCurrentSection()
            }
        }
        binding.btnUndoRefresh.setOnClickListener { undoRecommendRefresh() }

        subTabAdapter = ChipAdapter { pos, _ ->
            subTabAdapter.setSelected(pos)
            when (currentSection) {
                Section.DISCOVER -> {
                    discoverSubIndex = pos
                    reloadCurrentSection()
                }
                Section.DYNAMIC -> {
                    selectedDynamicUpMid = if (pos == 0) 0L else dynamicUps.getOrNull(pos - 1)?.first ?: 0L
                    reloadCurrentSection()
                }
                Section.MEDIA -> {
                    mediaSubIndex = pos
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
    }

    private fun setupTopNav() {
        listOf(
            binding.navTvMode, binding.navRecommend, binding.navDiscover,
            binding.navDynamic, binding.navMedia, binding.navLibrary,
            binding.navSearch, binding.navSettings
        ).forEach { pill ->
            pill.setOnFocusChangeListener { v, hasFocus ->
                val s = if (hasFocus) 1.045f else 1.0f
                v.animate().cancel()
                v.animate()
                    .scaleX(s)
                    .scaleY(s)
                    .setDuration(if (hasFocus) 180L else 140L)
                    .setInterpolator(
                        if (hasFocus) android.view.animation.OvershootInterpolator(1.15f)
                        else android.view.animation.DecelerateInterpolator(1.4f)
                    )
                    .start()
            }
        }
        binding.navRecommend.setOnClickListener {
            if (currentSection == Section.RECOMMEND) quickRefreshRecommend() else selectSection(Section.RECOMMEND)
        }
        binding.navTvMode.setOnClickListener { launchTvChannelMode() }
        binding.navDiscover.setOnClickListener { selectSection(Section.DISCOVER) }
        binding.navDynamic.setOnClickListener { selectSection(Section.DYNAMIC) }
        binding.navMedia.setOnClickListener { selectSection(Section.MEDIA) }
        binding.navLibrary.setOnClickListener { selectSection(Section.LIBRARY) }

        binding.navSearch.setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        binding.navSettings.setOnClickListener { subScreenLauncher.launch(Intent(this, SettingsActivity::class.java)) }
        binding.navAccount.setOnClickListener { subScreenLauncher.launch(Intent(this, LoginActivity::class.java)) }
    }

    private fun updateAccountLabel() {
        binding.navAccount.text = if (authStorage.isLoggedIn()) {
            authStorage.userName.ifBlank { "UID ${authStorage.dedeUserId.takeLast(4)}" }
        } else {
            "扫码登录"
        }
    }

    private fun getActiveNavView(): View = when (currentSection) {
        Section.RECOMMEND -> binding.navRecommend
        Section.DISCOVER -> binding.navDiscover
        Section.DYNAMIC -> binding.navDynamic
        Section.MEDIA -> binding.navMedia
        Section.LIBRARY -> binding.navLibrary
    }

    private fun selectSection(section: Section) {
        currentSection = section
        binding.navRecommend.isSelected = section == Section.RECOMMEND
        binding.navDiscover.isSelected = section == Section.DISCOVER
        binding.navDynamic.isSelected = section == Section.DYNAMIC
        binding.navMedia.isSelected = section == Section.MEDIA
        binding.navLibrary.isSelected = section == Section.LIBRARY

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
                subTabAdapter.submit(chips, discoverSubIndex)
            }
            Section.DYNAMIC -> {
                selectedDynamicUpMid = 0L
                binding.rvFavFolders.visibility = View.VISIBLE
                subTabAdapter.submit(listOf("全部动态") + dynamicUps.map { it.second }, 0)
                binding.tvSectionHint.text = "关注动态 · 顶部芯片可按 UP 主筛选"
                lifecycleScope.launch {
                    val ups = biliApi.fetchDynamicPortalUps()
                    if (ups.isNotEmpty() && currentSection == Section.DYNAMIC) {
                        val changed = ups != dynamicUps
                        dynamicUps = ups
                        if (changed) {
                            val keepIdx = if (selectedDynamicUpMid == 0L) 0 else {
                                (ups.indexOfFirst { it.first == selectedDynamicUpMid } + 1).coerceAtLeast(0)
                            }
                            subTabAdapter.submit(listOf("全部动态") + ups.map { it.second }, keepIdx)
                        }
                    }
                }
            }
            Section.MEDIA -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                subTabAdapter.submit(listOf("我的追番", "我的追剧", "电影", "电视剧", "纪录片", "热门直播", "关注直播"), mediaSubIndex)
                binding.tvSectionHint.text = "大会员电影 · 电视剧 · 纪录片 · 追番追剧与实时弹幕直播"
            }
            Section.LIBRARY -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                refreshLibraryChips()
                binding.tvSectionHint.text = "历史记录 · 稍后再看（点击队列连播） · 我的关注（点进空间） · 我的收藏夹"
                lifecycleScope.launch {
                    val created = runCatching { biliApi.fetchFavFolders() }.getOrDefault(emptyList())
                    val collected = runCatching { biliApi.fetchCollectedFavFolders() }.getOrDefault(emptyList())
                    if (currentSection == Section.LIBRARY) {
                        favFolders = created + collected
                        refreshLibraryChips()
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
            isLoading = false
            binding.layoutSkeleton.visibility = View.GONE
            binding.layoutLoading.visibility = View.GONE
            binding.btnMainRetry.visibility = View.GONE
            adapter.submitNewList(cachedRecommendItems)
            val targetPos = recommendLastFocusedPos.coerceIn(0, (cachedRecommendItems.size - 1).coerceAtLeast(0))
            binding.rvVideos.scrollToPosition(targetPos)
            binding.rvVideos.post {
                binding.rvVideos.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
            }
            return
        }
        reloadCurrentSection()
    }

    private fun refreshLibraryChips() {
        val chips = listOf("历史记录", "稍后再看", "我的关注") + favFolders.map { (if (it.isCollected) "" else "") + "${it.title} (${it.mediaCount})" }
        librarySubIndex = librarySubIndex.coerceIn(0, chips.lastIndex)
        subTabAdapter.submit(chips, librarySubIndex)
    }

    private fun reloadCurrentSection() {
        pageIndex = 1
        dynamicOffset = ""
        historyMax = 0L
        historyViewAt = 0L
        loadJob?.cancel()
        isLoading = false
        hasMore = true
        fetchPage(reset = true)
    }

    private fun loadNextPage() {
        if (isLoading || !hasMore) return
        if (currentSection == Section.LIBRARY && librarySubIndex == 1) return // 稍后再看一次返回全量
        pageIndex += 1
        fetchPage(reset = false)
    }

    private fun requiresLoginForCurrentView(): Boolean = when (currentSection) {
        Section.DYNAMIC -> true
        Section.MEDIA -> mediaSubIndex == 0 || mediaSubIndex == 1 || mediaSubIndex == 6
        Section.LIBRARY -> true
        else -> false
    }

    private fun loginPromptForCurrentView(): String = when (currentSection) {
        Section.DYNAMIC -> "登录后即可查看已关注 UP 主的最新动态"
        Section.MEDIA -> when (mediaSubIndex) {
            0 -> "登录后即可同步我的追番列表"
            1 -> "登录后即可同步我的追剧列表"
            else -> "登录后即可查看已关注的直播间"
        }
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
            isLoading = false
            hasMore = false
            binding.layoutSkeleton.animate().cancel()
            binding.layoutSkeleton.visibility = View.GONE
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
            binding.rvVideos.visibility = View.INVISIBLE
            binding.layoutSkeleton.visibility = View.VISIBLE
            binding.layoutSkeleton.alpha = 0.45f
            binding.layoutSkeleton.animate().alpha(0.85f).setDuration(260L).start()
            binding.layoutLoading.visibility = View.GONE
            binding.btnMainRetry.text = "重试"
            binding.btnMainRetry.visibility = View.GONE
        }

        loadJob = lifecycleScope.launch {
            runCatching {
                when (currentSection) {
                    Section.RECOMMEND -> {
                        val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
                        val blockedKws = authStorage.getBlockedTitleKeywordList()
                        BiliApp.recommendEngine.filterFresh(
                            biliApi.fetchWebRecommendations(freshIdx = idx, freshIdx1h = idx1h)
                        ).filter { v ->
                            blockedKws.isEmpty() || blockedKws.none { kw -> v.title.contains(kw, ignoreCase = true) }
                        }
                    }
                    Section.DISCOVER -> {
                        if (discoverSubIndex == 0) {
                            biliApi.fetchPopular(page = pageIndex)
                        } else {
                            val enabledParts = authStorage.getEnabledDiscoverPartitions()
                            val rid = enabledParts.getOrNull(discoverSubIndex - 1)?.rid ?: 1
                            biliApi.fetchPartitionVideos(rid, page = pageIndex)
                        }
                    }
                    Section.DYNAMIC -> {
                        val res = biliApi.fetchDynamicVideos(offset = dynamicOffset, hostMid = selectedDynamicUpMid)
                        dynamicOffset = res.nextOffset
                        if (dynamicOffset.isBlank()) hasMore = false
                        res.items
                    }
                    Section.MEDIA -> when (mediaSubIndex) {
                        0 -> biliApi.fetchFollowBangumi(page = pageIndex, followType = 1)
                        1 -> biliApi.fetchFollowBangumi(page = pageIndex, followType = 2)
                        2 -> biliApi.fetchPgcIndex(seasonType = 2, page = pageIndex) // 电影
                        3 -> biliApi.fetchPgcIndex(seasonType = 5, page = pageIndex) // 电视剧
                        4 -> biliApi.fetchPgcIndex(seasonType = 3, page = pageIndex) // 纪录片
                        5 -> biliApi.fetchLiveRooms(followedOnly = false, page = pageIndex)
                        else -> biliApi.fetchLiveRooms(followedOnly = true, page = pageIndex)
                    }
                    Section.LIBRARY -> when (librarySubIndex) {
                        0 -> {
                            val res = biliApi.fetchHistory(maxId = historyMax, viewAt = historyViewAt)
                            historyMax = res.maxId
                            historyViewAt = res.viewAt
                            if (historyMax <= 0L) hasMore = false
                            res.items
                        }
                        1 -> biliApi.fetchToView()
                        2 -> biliApi.fetchFollowings(page = pageIndex)
                        else -> {
                            val folder = favFolders.getOrNull(librarySubIndex - 3)
                            when {
                                folder == null -> emptyList()
                                folder.isSeason -> biliApi.fetchFavSeasonVideos(folder.id, pageIndex)
                                else -> biliApi.fetchFavVideos(folder.id, pageIndex)
                            }
                        }
                    }
                }
            }.onSuccess { videos ->
                binding.layoutSkeleton.animate().cancel()
                binding.layoutSkeleton.visibility = View.GONE
                if (reset) {
                    binding.rvVideos.alpha = 0f
                    binding.rvVideos.visibility = View.VISIBLE
                    binding.rvVideos.animate()
                        .alpha(1f)
                        .setDuration(220L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                } else {
                    binding.rvVideos.visibility = View.VISIBLE
                }
                binding.layoutLoading.visibility = View.GONE
                if (reset) {
                    adapter.submitNewList(videos)
                    binding.rvVideos.scrollToPosition(0)
                    if (videos.isEmpty()) {
                        binding.layoutLoading.visibility = View.VISIBLE
                        binding.pbMainLoading.visibility = View.GONE
                        binding.tvStatus.text = if (currentSection == Section.LIBRARY && librarySubIndex == 2 && !authStorage.isLoggedIn()) {
                            "请先扫码登录查看我的关注"
                        } else {
                            "暂无内容"
                        }
                    }
                } else {
                    if (videos.isEmpty()) hasMore = false
                    adapter.appendItems(videos)
                }
                if (currentSection == Section.RECOMMEND) {
                    val wasEmpty = cachedRecommendItems.isEmpty()
                    cachedRecommendItems = adapter.currentItems()
                    if (wasEmpty && currentSection == Section.RECOMMEND && currentFocus === binding.navRecommend) {
                        binding.rvVideos.post {
                            binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    }
                }
            }.onFailure { err ->
                binding.layoutSkeleton.animate().cancel()
                binding.layoutSkeleton.visibility = View.GONE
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
                    binding.btnMainRetry.requestFocus()
                }
            }
            isLoading = false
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
                    val ok = when {
                        isHistory -> biliApi.deleteHistoryItem(item.aid)
                        isToView -> biliApi.removeFromToView(item.aid)
                        activeFavFolder != null -> biliApi.removeVideoFromFavFolder(item.aid, activeFavFolder.id)
                        else -> biliApi.addToView(item.aid)
                    }
                    val msg = when {
                        canDelete && ok -> "已删除该条记录"
                        !canDelete && ok -> "已加入稍后再看"
                        else -> "操作失败或未登录"
                    }
                    TvToast.show(this@MainActivity, msg)
                    if (canDelete && ok) adapter.removeByBvid(item.bvid)
                }
                else -> {
                    val label = options.getOrNull(which).orEmpty()
                    when {
                        label.startsWith("从此视频") -> startTvChannelFrom(item)
                        label.startsWith("不感兴趣") -> {
                            BiliApp.recommendEngine.dislikeVideo(item.bvid)
                            adapter.removeByBvid(item.bvid)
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
            startActivity(
                Intent(this, LivePlayerActivity::class.java).apply {
                    putExtra(LivePlayerActivity.EXTRA_ROOM_ID, item.roomId)
                    putExtra(LivePlayerActivity.EXTRA_TITLE, item.title)
                    putExtra(LivePlayerActivity.EXTRA_UNAME, item.author)
                }
            )
            return
        }
        if (item.seasonId > 0L) {
            if (isOpeningBangumi) return
            isOpeningBangumi = true
            TvToast.show(this, "正在加载剧集…")
            lifecycleScope.launch {
                runCatching { biliApi.fetchBangumiEpisodes(item.seasonId) }
                    .onSuccess { eps ->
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
                        TvToast.show(this@MainActivity, "加载剧集失败: ${err.message}", 3200L)
                    }
                isOpeningBangumi = false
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
                }
            )
            return
        }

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
        loadJob?.cancel()
        isLoading = false
        binding.layoutLoading.visibility = View.GONE
        adapter.submitNewList(prev)
        cachedRecommendItems = prev
        binding.rvVideos.scrollToPosition(0)
        binding.rvVideos.post { binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        updateUndoButton()
        TvToast.show(this, "已回溯到上次刷新前的推荐（剩余可回溯 ${recommendHistory.size} 次）")
    }

    private fun updateUndoButton() {
        val visible = (currentSection == Section.RECOMMEND && !recommendHistory.isEmpty())
        binding.btnUndoRefresh.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) binding.btnUndoRefresh.text = "↩ 回溯上次刷新 (${recommendHistory.size})"
    }

    private fun launchTvChannelMode() {
        val seedList = if (currentSection == Section.RECOMMEND) adapter.currentItems() else emptyList()
        BiliApp.tvChannelFeed.seed(seedList, 0, shuffleAll = true)
        TvToast.show(this, "正在进入「随心看」无缝换台模式…")
        lifecycleScope.launch {
            val ready = BiliApp.tvChannelFeed.ensureSeeded(biliApi)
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
                    putExtra(PlayerActivity.EXTRA_TV_CHANNEL_MODE, true)
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        binding.root.setBackgroundResource(authStorage.homeThemeDrawableRes())
        binding.tvMainClock.visibility = if (authStorage.showClockEnabled) View.VISIBLE else View.GONE
        if (currentSection == Section.DISCOVER) {
            val enabledParts = authStorage.getEnabledDiscoverPartitions()
            val chips = listOf("全站热门") + enabledParts.map { it.name }
            discoverSubIndex = discoverSubIndex.coerceIn(0, chips.lastIndex)
            subTabAdapter.submit(chips, discoverSubIndex)
        }
        val d = resources.displayMetrics.density
        if (authStorage.overscanSafeMarginEnabled) {
            binding.root.setPadding((52 * d).toInt(), (30 * d).toInt(), (52 * d).toInt(), (24 * d).toInt())
        } else {
            binding.root.setPadding((28 * d).toInt(), (16 * d).toInt(), (28 * d).toInt(), (10 * d).toInt())
        }
    }

    private fun switchSectionByDelta(delta: Int): Boolean {
        val browsable = listOf(Section.RECOMMEND, Section.DISCOVER, Section.DYNAMIC, Section.MEDIA, Section.LIBRARY)
        val curIdx = browsable.indexOf(currentSection)
        if (curIdx < 0) return false
        val nextIdx = curIdx + delta
        if (nextIdx !in browsable.indices) return false
        selectSection(browsable[nextIdx])
        binding.rvVideos.post {
            binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                ?: getActiveNavView().requestFocus()
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (currentSection == Section.RECOMMEND) {
                quickRefreshRecommend()
            } else {
                reloadCurrentSection()
                TvToast.show(this, "已刷新列表")
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND && currentSection == Section.RECOMMEND) {
            undoRecommendRefresh()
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
        hoverPreviewJob?.cancel()
        hoverPreviewCache.evictAll()
        ambientBackdrop.release()
        super.onDestroy()
    }

    private var hoverPreviewJob: Job? = null
    // Byte-bounded 6MB LRU cache so hover preview frames never starve ExoPlayer buffers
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
                    val bytes = com.bililitetv.BiliApp.httpClient.okHttpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.bytes()
                    } ?: return@runCatching emptyList<Bitmap>()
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
                }.getOrDefault(emptyList())
            }
            if (frames.isNotEmpty()) {
                hoverPreviewCache.put(bvid, frames)
                onReady(frames)
            }
        }
    }
}
