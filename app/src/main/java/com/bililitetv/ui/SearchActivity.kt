package com.bililitetv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivitySearchBinding
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.LanSearchServer
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SearchActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_QUERY = "extra_query"
    }

    private val searchTypes = listOf(
        "video" to "视频",
        "article" to "专栏",
        "media_ft" to "影视",
        "media_bangumi" to "番剧",
        "bili_user" to "UP 主",
        "live_room" to "直播"
    )
    private val videoSortOptions = listOf(
        "totalrank" to "综合",
        "click" to "最多播放",
        "pubdate" to "最新发布",
        "dm" to "最多弹幕",
        "stow" to "最多收藏"
    )
    private val articleSortOptions = listOf(
        "totalrank" to "综合",
        "pubdate" to "最新发布",
        "click" to "最多阅读",
        "stow" to "最多收藏"
    )

    private lateinit var binding: ActivitySearchBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private lateinit var typeAdapter: ChipAdapter
    private lateinit var chipAdapter: ChipAdapter
    private lateinit var resultAdapter: VideoCardAdapter

    private var activeType = "video"
    private var sortIndex = 0
    private var lastKeyword = ""
    private var searchPage = 1
    private var isSearching = false
    private var hasMoreResults = true
    private var totalLoaded = 0
    private var hotWords: List<String> = emptyList()
    private var suggestJob: Job? = null
    private var searchJob: Job? = null
    private var lanSearchServer: LanSearchServer? = null
    private var phoneQrDialog: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        typeAdapter = ChipAdapter(selectOnFocus = true) { pos, _ ->
            typeAdapter.setSelected(pos)
            activeType = searchTypes[pos].first
            sortIndex = 0
            updateSortButtonUi()
            if (lastKeyword.isNotBlank()) doSearch(lastKeyword, reset = true)
        }
        binding.rvSearchTypes.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSearchTypes.adapter = typeAdapter
        typeAdapter.submit(searchTypes.map { it.second })
        typeAdapter.setSelected(0)
        updateSortButtonUi()

        chipAdapter = ChipAdapter { _, word ->
            val clean = word.removePrefix("历史 · ").removePrefix("🕒 ").removePrefix("🔍 ")
            binding.etSearch.setText(clean)
            doSearch(clean, reset = true)
        }
        binding.rvHotWords.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvHotWords.adapter = chipAdapter

        resultAdapter = VideoCardAdapter(
            onClick = { item -> openItem(item, forceDetail = false) },
            onLongClick = { item -> openItem(item, forceDetail = true) },
            onNearEnd = {
                if (lastKeyword.isNotBlank() && !isSearching && hasMoreResults) {
                    doSearch(lastKeyword, reset = false)
                }
            }
        )
        val gridLm = TvGridLayoutManager(this, if (authStorage.largeFontModeEnabled) 3 else 4, trapHorizontalEdges = true).apply { initialPrefetchItemCount = 8 }
        binding.rvSearchResults.layoutManager = gridLm
        binding.rvSearchResults.setHasFixedSize(true)
        binding.rvSearchResults.setItemViewCacheSize(12)
        binding.rvSearchResults.adapter = resultAdapter
        (binding.rvSearchTypes.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvHotWords.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvSearchResults.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.btnDoSearch.setOnClickListener { doSearch(binding.etSearch.text.toString().trim(), reset = true) }
        binding.btnPhoneInput.setOnClickListener { openPhoneQrSearch() }
        binding.btnSearchRetry.setOnClickListener { if (lastKeyword.isNotBlank()) doSearch(lastKeyword, reset = true) }
        binding.btnSearchSort.setOnClickListener {
            val opts = currentSortOptions()
            if (opts.isEmpty()) return@setOnClickListener
            sortIndex = (sortIndex + 1) % opts.size
            updateSortButtonUi()
            if (lastKeyword.isNotBlank()) doSearch(lastKeyword, reset = true)
        }
        binding.btnClearHistory.setOnClickListener {
            authStorage.clearSearchHistory()
            refreshDiscoveryChips()
            TvToast.show(this, "搜索历史已清空")
        }
        binding.etSearch.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND
            val isEnterKey = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (isAction || isEnterKey) {
                doSearch(binding.etSearch.text.toString().trim(), reset = true)
                true
            } else false
        }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val term = s?.toString()?.trim().orEmpty()
                suggestJob?.cancel()
                if (term.isBlank()) {
                    refreshDiscoveryChips()
                    return
                }
                suggestJob = lifecycleScope.launch {
                    delay(260L)
                    val suggestions = biliApi.fetchSearchSuggest(term)
                    if (suggestions.isNotEmpty()) {
                        binding.rvHotWords.visibility = View.VISIBLE
                        chipAdapter.submit(suggestions)
                    }
                }
            }
        })

        val initialQuery = intent.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
        if (initialQuery.isNotBlank()) {
            binding.etSearch.setText(initialQuery)
            doSearch(initialQuery, reset = true)
        }
        lifecycleScope.launch {
            hotWords = biliApi.fetchHotSearchWords()
            if (lastKeyword.isBlank()) refreshDiscoveryChips()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val f = currentFocus
                val inTop = f === binding.etSearch || f === binding.btnDoSearch ||
                    f === binding.btnPhoneInput || f === binding.btnClearHistory
                if (!inTop) {
                    binding.rvSearchResults.scrollToPosition(0)
                    binding.etSearch.requestFocus()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            var cur = currentFocus
            var itemRoot: View? = null
            while (cur != null && cur.parent is View) {
                if (cur.parent === binding.rvSearchResults) { itemRoot = cur; break }
                cur = cur.parent as View
            }
            if (itemRoot != null) {
                val pos = binding.rvSearchResults.getChildAdapterPosition(itemRoot)
                if (pos in 0 until 4) {
                    if (binding.rvHotWords.visibility == View.VISIBLE && (binding.rvHotWords.adapter?.itemCount ?: 0) > 0) {
                        binding.rvHotWords.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.etSearch.requestFocus()
                    } else {
                        val sel = typeAdapter.getSelectedPos().coerceIn(0, (typeAdapter.itemCount - 1).coerceAtLeast(0))
                        binding.rvSearchTypes.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                            ?: binding.etSearch.requestFocus()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun currentSortOptions(): List<Pair<String, String>> = when (activeType) {
        "video" -> videoSortOptions
        "article" -> articleSortOptions
        else -> emptyList()
    }

    private fun updateSortButtonUi() {
        val opts = currentSortOptions()
        if (opts.isEmpty()) {
            binding.btnSearchSort.visibility = View.GONE
        } else {
            val safeIdx = sortIndex.coerceIn(0, opts.lastIndex)
            sortIndex = safeIdx
            binding.btnSearchSort.visibility = View.VISIBLE
            binding.btnSearchSort.text = "排序 · ${opts[safeIdx].second}"
        }
    }

    private fun openPhoneQrSearch() {
        lanSearchServer?.stop()
        val server = LanSearchServer { query ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    phoneQrDialog?.dismiss()
                    when (val target = com.bililitetv.util.BiliPushLinkParser.parse(query)) {
                        is com.bililitetv.util.BiliPushLinkParser.PushTarget.Video -> {
                            TvToast.show(this, "收到手机推片，正在打开 ${target.bvid}")
                            val cls = if (authStorage.directPlayOnClick) PlayerActivity::class.java else DetailActivity::class.java
                            startActivity(Intent(this, cls).apply {
                                putExtra(if (authStorage.directPlayOnClick) PlayerActivity.EXTRA_BVID else DetailActivity.EXTRA_BVID, target.bvid)
                            })
                        }
                        is com.bililitetv.util.BiliPushLinkParser.PushTarget.LiveRoom -> {
                            TvToast.show(this, "收到手机推送，正在进入直播间 ${target.roomId}")
                            startActivity(Intent(this, LivePlayerActivity::class.java).apply {
                                putExtra(LivePlayerActivity.EXTRA_ROOM_ID, target.roomId)
                                putExtra(LivePlayerActivity.EXTRA_TITLE, "直播间 ${target.roomId}")
                            })
                        }
                        is com.bililitetv.util.BiliPushLinkParser.PushTarget.Article -> {
                            TvToast.show(this, "收到手机推送，正在打开专栏 ${target.cvId}")
                            ArticleReaderDialog.show(
                                this,
                                biliApi,
                                CommentLink(CommentLinkType.ARTICLE, target.cvId, target.cvId)
                            )
                        }
                        is com.bililitetv.util.BiliPushLinkParser.PushTarget.SearchQuery -> {
                            binding.etSearch.setText(target.query)
                            doSearch(target.query, reset = true)
                        }
                    }
                }
            }
        }
        val url = server.start()
        if (url == null) {
            TvToast.show(this, "局域网服务启动失败")
            return
        }
        lanSearchServer = server
        lifecycleScope.launch {
            val qr = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                renderQrBitmap(url, 320)
            }
            if (isFinishing || isDestroyed) return@launch
            phoneQrDialog = TvDarkModal.showQrPrompt(
                context = this@SearchActivity,
                title = "手机扫码搜片 / 推片直播",
                subtitle = "用手机微信/浏览器扫描左侧二维码（需与电视在同一 Wi-Fi）：\n\n$url\n\n支持直接粘贴 B站分享链接、BV 号或直播间链接秒推电视播放，也可输入关键词搜片！",
                qrBitmap = qr
            ) {
                lanSearchServer?.stop()
                lanSearchServer = null
            }
        }
    }

    private fun renderQrBitmap(content: String, sizePx: Int): Bitmap? = runCatching {
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val offset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[offset + x] = if (bitMatrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }.getOrNull()

    override fun onDestroy() {
        phoneQrDialog?.dismiss()
        lanSearchServer?.stop()
        super.onDestroy()
    }

    private fun refreshDiscoveryChips() {
        val history = authStorage.getSearchHistory()
        binding.btnClearHistory.visibility = if (history.isNotEmpty()) View.VISIBLE else View.GONE
        val merged = history.map { "历史 · $it" } + hotWords.filterNot { hw -> history.any { it.equals(hw, true) } }
        binding.rvHotWords.visibility = if (merged.isEmpty()) View.GONE else View.VISIBLE
        chipAdapter.submit(merged)
    }

    private fun openItem(item: VideoItem, forceDetail: Boolean) {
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
        if (item.upMid > 0L && item.bvid.startsWith("up_")) {
            startActivity(
                Intent(this, SpaceActivity::class.java).apply {
                    putExtra(SpaceActivity.EXTRA_MID, item.upMid)
                    putExtra(SpaceActivity.EXTRA_NAME, item.title)
                }
            )
            return
        }
        if (item.seasonId > 0L) {
            lifecycleScope.launch {
                val eps = runCatching { biliApi.fetchBangumiEpisodes(item.seasonId) }.getOrDefault(emptyList())
                if (eps.isEmpty()) {
                    TvToast.show(this@SearchActivity, "暂无可播放剧集")
                    return@launch
                }
                startActivity(
                    Intent(this@SearchActivity, PlayerActivity::class.java).apply {
                        putExtra(PlayerActivity.EXTRA_BVID, eps.first().bvid)
                        putExtra(PlayerActivity.EXTRA_AID, eps.first().aid)
                        putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                        putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                        putExtra(PlayerActivity.EXTRA_BVIDS, eps.map { it.bvid }.toTypedArray())
                        putExtra(PlayerActivity.EXTRA_AIDS, eps.map { it.aid }.toLongArray())
                        putExtra(PlayerActivity.EXTRA_EP_IDS, eps.map { it.epId }.toLongArray())
                        putExtra(PlayerActivity.EXTRA_CIDS, eps.map { it.cid }.toLongArray())
                        putExtra(PlayerActivity.EXTRA_PART_TITLES, eps.map { it.title }.toTypedArray())
                    }
                )
            }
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
                    putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, item.pubDateSec)
                }
            )
        } else {
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_BVID, item.bvid)
                    putExtra(DetailActivity.EXTRA_TITLE, item.title)
                    putExtra(DetailActivity.EXTRA_AUTHOR, item.author)
                    putExtra(DetailActivity.EXTRA_COVER, item.coverUrl)
                }
            )
        }
    }

    private fun doSearch(keyword: String, reset: Boolean) {
        if (keyword.isBlank()) return
        if (!reset && (isSearching || !hasMoreResults)) return

        lastKeyword = keyword
        if (reset) {
            authStorage.addSearchHistory(keyword)
            binding.btnSearchRetry.visibility = View.GONE
            when (val direct = com.bililitetv.util.SearchInputResolver.resolve(keyword)) {
                is com.bililitetv.util.SearchDirectTarget.Video -> {
                    if (direct.startSec > 0) {
                        startActivity(
                            Intent(this, PlayerActivity::class.java).apply {
                                putExtra(PlayerActivity.EXTRA_BVID, direct.bvid)
                                putExtra(PlayerActivity.EXTRA_START_SEC, direct.startSec)
                            }
                        )
                    } else {
                        startActivity(
                            Intent(this, DetailActivity::class.java).apply {
                                putExtra(DetailActivity.EXTRA_BVID, direct.bvid)
                            }
                        )
                    }
                    return
                }
                is com.bililitetv.util.SearchDirectTarget.Article -> {
                    val link = CommentLink(CommentLinkType.ARTICLE, direct.cvId, direct.cvId, "https://www.bilibili.com/read/${direct.cvId}")
                    ArticleReaderDialog.show(this, biliApi, link)
                    return
                }
                is com.bililitetv.util.SearchDirectTarget.Dynamic -> {
                    val link = CommentLink(CommentLinkType.DYNAMIC, "动态 ${direct.opusId}", direct.opusId, "https://www.bilibili.com/opus/${direct.opusId}")
                    ArticleReaderDialog.show(this, biliApi, link)
                    return
                }
                is com.bililitetv.util.SearchDirectTarget.LiveRoom -> {
                    startActivity(
                        Intent(this, LivePlayerActivity::class.java).apply {
                            putExtra(LivePlayerActivity.EXTRA_ROOM_ID, direct.roomId)
                            putExtra(LivePlayerActivity.EXTRA_TITLE, "直播间 ${direct.roomId}")
                        }
                    )
                    return
                }
                is com.bililitetv.util.SearchDirectTarget.UpSpace -> {
                    startActivity(
                        Intent(this, SpaceActivity::class.java).apply {
                            putExtra(SpaceActivity.EXTRA_MID, direct.mid)
                            putExtra(SpaceActivity.EXTRA_NAME, "UP主 ${direct.mid}")
                        }
                    )
                    return
                }
                null -> Unit
            }
            searchPage = 1
            hasMoreResults = true
            totalLoaded = 0
            searchJob?.cancel()
        } else {
            searchPage += 1
        }

        val typeLabel = searchTypes.firstOrNull { it.first == activeType }?.second ?: "视频"
        val orderParam = currentSortOptions().getOrNull(sortIndex)?.first ?: "totalrank"
        val orderLabel = currentSortOptions().getOrNull(sortIndex)?.second
        val suffix = if (orderLabel != null) " · $orderLabel" else ""

        isSearching = true
        binding.tvSearchStatus.text = if (reset) {
            "正在搜索 $typeLabel “$keyword”…"
        } else {
            "已加载 $totalLoaded 条$typeLabel$suffix · 正在加载第 $searchPage 页…"
        }

        val targetPage = searchPage
        searchJob = lifecycleScope.launch {
            runCatching { biliApi.searchByType(keyword, activeType, page = targetPage, order = orderParam) }
                .onSuccess { list ->
                    isSearching = false
                    if (reset) {
                        totalLoaded = list.size
                        hasMoreResults = list.size >= 15
                        binding.tvSearchStatus.text = if (list.isEmpty()) {
                            "未找到与“$keyword”相关的${typeLabel}，可换词或切换分类"
                        } else {
                            "已加载 $totalLoaded 条${typeLabel}结果$suffix" + if (!hasMoreResults) "（已到底）" else ""
                        }
                        resultAdapter.submitNewList(list)
                        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
                        if (list.isNotEmpty()) {
                            binding.rvSearchResults.post {
                                binding.rvSearchResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            }
                        } else {
                            binding.etSearch.requestFocus()
                        }
                    } else {
                        if (list.isEmpty()) {
                            hasMoreResults = false
                            binding.tvSearchStatus.text = "共 $totalLoaded 条${typeLabel}结果$suffix（已到底）"
                        } else {
                            totalLoaded += list.size
                            if (list.size < 10) hasMoreResults = false
                            resultAdapter.appendItems(list)
                            binding.tvSearchStatus.text = "已加载 $totalLoaded 条${typeLabel}结果$suffix" + if (!hasMoreResults) "（已到底）" else ""
                        }
                    }
                }
                .onFailure { err ->
                    isSearching = false
                    if (reset) {
                        binding.tvSearchStatus.text = "搜索失败: ${err.message}"
                        binding.btnSearchRetry.visibility = View.VISIBLE
                        binding.btnSearchRetry.requestFocus()
                    } else {
                        searchPage = (searchPage - 1).coerceAtLeast(1)
                        TvToast.show(this@SearchActivity, "加载更多失败: ${err.message}")
                    }
                }
        }
    }

    override fun onResume() {
        super.onResume()
        val targetSpan = if (authStorage.largeFontModeEnabled) 3 else 4
        val lm = binding.rvSearchResults.layoutManager as? androidx.recyclerview.widget.GridLayoutManager
        if (lm != null && lm.spanCount != targetSpan) {
            lm.spanCount = targetSpan
            resultAdapter.notifyDataSetChanged()
        }
        resultAdapter.syncWatchProgress()
    }
}
