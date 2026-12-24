package com.bililitetv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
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
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.AmbientBackdropHelper
import com.bililitetv.util.FeedSnapshotStack
import com.bililitetv.util.UpdateManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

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
        updateAccountLabel()

        lifecycleScope.launch {
            biliApi.ensureBuvid()
            selectSection(Section.RECOMMEND)
        }
        checkForUpdatesSilently()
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
                        Toast.makeText(this@MainActivity, "更新下载中 $pct%", Toast.LENGTH_SHORT).show()
                    }
                    res.onFailure { err ->
                        CrashLogger.logError("UPDATE", "Auto update failed", err)
                        Toast.makeText(this@MainActivity, "更新失败: ${err.message}", Toast.LENGTH_LONG).show()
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
            onItemFocused = { item -> ambientBackdrop.onFocusCover(item.coverUrl) }
        )
        binding.rvVideos.layoutManager = GridLayoutManager(this, 4)
        binding.rvVideos.adapter = adapter
        binding.btnMainRetry.setOnClickListener { reloadCurrentSection() }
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
    }

    private fun setupTopNav() {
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
                binding.tvSectionHint.text = "菜单键/频道+ 刷新 · 频道-/回退键 回溯 · 长按不感兴趣或开启随心看"
            }
            Section.DISCOVER -> {
                binding.rvFavFolders.visibility = View.VISIBLE
                val chips = listOf("全站热门") + PartitionCatalog.items.map { it.name }
                subTabAdapter.submit(chips, discoverSubIndex.coerceIn(0, chips.lastIndex))
                binding.tvSectionHint.text = "全站热门与 15 个细分分区"
            }
            Section.DYNAMIC -> {
                selectedDynamicUpMid = 0L
                binding.rvFavFolders.visibility = View.VISIBLE
                subTabAdapter.submit(listOf("全部动态") + dynamicUps.map { it.second }, 0)
                binding.tvSectionHint.text = "关注动态 · 顶部芯片可按 UP 主筛选"
                lifecycleScope.launch {
                    val ups = biliApi.fetchDynamicPortalUps()
                    if (ups.isNotEmpty() && currentSection == Section.DYNAMIC) {
                        dynamicUps = ups
                        subTabAdapter.submit(listOf("全部动态") + ups.map { it.second }, 0)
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
        reloadCurrentSection()
    }

    private fun refreshLibraryChips() {
        val chips = listOf("历史记录", "稍后再看", "我的关注") + favFolders.map { (if (it.isCollected) "📑 " else "") + "${it.title} (${it.mediaCount})" }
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

    private fun fetchPage(reset: Boolean) {
        if (isLoading) return
        isLoading = true
        if (reset) {
            binding.layoutLoading.visibility = View.VISIBLE
            binding.pbMainLoading.visibility = View.VISIBLE
            binding.btnMainRetry.visibility = View.GONE
            binding.tvStatus.text = "正在加载…"
        }

        loadJob = lifecycleScope.launch {
            runCatching {
                when (currentSection) {
                    Section.RECOMMEND -> {
                        val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
                        BiliApp.recommendEngine.filterFresh(
                            biliApi.fetchWebRecommendations(freshIdx = idx, freshIdx1h = idx1h)
                        )
                    }
                    Section.DISCOVER -> {
                        if (discoverSubIndex == 0) {
                            biliApi.fetchPopular(page = pageIndex)
                        } else {
                            val rid = PartitionCatalog.items.getOrNull(discoverSubIndex - 1)?.rid ?: 1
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
            }.onFailure { err ->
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
        val focused = currentFocus ?: return false
        var p: android.view.ViewParent? = focused.parent
        while (p is View) {
            if (p.id == binding.layoutTopBar.id) return true
            p = (p as View).parent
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
        val options = buildList {
            add("查看视频详情")
            add(
                when {
                    activeFavFolder != null -> "从当前收藏夹移出"
                    canDelete -> "从当前列表删除此条记录"
                    else -> "加入稍后再看"
                }
            )
            if (currentSection == Section.RECOMMEND) {
                add("📺 从此视频开启「随心看」换台")
                add("👎 不感兴趣（隐藏此视频）")
                if (item.upMid > 0L) add("🚫 屏蔽此 UP 主 (${item.author.take(10)})")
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
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    if (canDelete && ok) adapter.removeByBvid(item.bvid)
                }
                else -> {
                    val label = options.getOrNull(which).orEmpty()
                    when {
                        label.startsWith("📺") -> startTvChannelFrom(item)
                        label.startsWith("👎") -> {
                            BiliApp.recommendEngine.dislikeVideo(item.bvid)
                            adapter.removeByBvid(item.bvid)
                            Toast.makeText(this, "已标记不感兴趣，后续不再推荐", Toast.LENGTH_SHORT).show()
                        }
                        label.startsWith("🚫") -> {
                            BiliApp.recommendEngine.blockUp(item.upMid, item.author)
                            adapter.removeByUpMid(item.upMid)
                            Toast.makeText(this, "已屏蔽 UP 主「${item.author}」", Toast.LENGTH_SHORT).show()
                        }
                        label.startsWith("↩") -> undoRecommendRefresh()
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
            Toast.makeText(this, "正在加载剧集…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                runCatching { biliApi.fetchBangumiEpisodes(item.seasonId) }
                    .onSuccess { eps ->
                        if (eps.isEmpty()) {
                            Toast.makeText(this@MainActivity, "未找到可播放剧集", Toast.LENGTH_SHORT).show()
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
                        Toast.makeText(this@MainActivity, "加载剧集失败: ${err.message}", Toast.LENGTH_LONG).show()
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
                    putExtra(PlayerActivity.EXTRA_START_SEC, item.progressSec)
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
                    putExtra(PlayerActivity.EXTRA_START_SEC, item.progressSec)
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
        Toast.makeText(this, "已刷新推荐（可按回退/频道-键回溯）", Toast.LENGTH_SHORT).show()
    }

    private fun undoRecommendRefresh() {
        val prev = recommendHistory.pop()
        if (prev == null) {
            Toast.makeText(this, "没有更早的刷新记录了", Toast.LENGTH_SHORT).show()
            updateUndoButton()
            return
        }
        loadJob?.cancel()
        isLoading = false
        binding.layoutLoading.visibility = View.GONE
        adapter.submitNewList(prev)
        binding.rvVideos.scrollToPosition(0)
        binding.rvVideos.post { binding.rvVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        updateUndoButton()
        Toast.makeText(this, "已回溯到上次刷新前的推荐（剩余可回溯 ${recommendHistory.size} 次）", Toast.LENGTH_SHORT).show()
    }

    private fun updateUndoButton() {
        val visible = (currentSection == Section.RECOMMEND && !recommendHistory.isEmpty())
        binding.btnUndoRefresh.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) binding.btnUndoRefresh.text = "↩ 回溯上次刷新 (${recommendHistory.size})"
    }

    private fun launchTvChannelMode() {
        val seedList = if (currentSection == Section.RECOMMEND) adapter.currentItems() else emptyList()
        BiliApp.tvChannelFeed.seed(seedList, 0)
        Toast.makeText(this, "正在进入「随心看」无缝换台模式…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val ready = BiliApp.tvChannelFeed.ensureSeeded(biliApi)
            val first = BiliApp.tvChannelFeed.current()
            if (!ready || first == null) {
                Toast.makeText(this@MainActivity, "获取推荐频道失败，请稍后重试", Toast.LENGTH_SHORT).show()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_CHANNEL_UP) {
            if (currentSection == Section.RECOMMEND) {
                quickRefreshRecommend()
            } else {
                reloadCurrentSection()
                Toast.makeText(this, "已刷新列表", Toast.LENGTH_SHORT).show()
            }
            return true
        }
        if ((keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) && currentSection == Section.RECOMMEND) {
            undoRecommendRefresh()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (!isFocusInTopBar()) {
                binding.rvVideos.scrollToPosition(0)
                getActiveNavView().requestFocus()
                return true
            }
            val now = System.currentTimeMillis()
            if (now - lastBackPressMs > 2000L) {
                lastBackPressMs = now
                Toast.makeText(this, "再按一次返回键退出", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        ambientBackdrop.release()
        super.onDestroy()
    }
}
