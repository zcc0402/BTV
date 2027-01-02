package com.bililitetv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.bililitetv.BiliApp
import com.bililitetv.R
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivitySearchBinding
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.ImageUrlOptimizer
import com.bililitetv.util.LanSearchServer
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

class SearchActivity : AppCompatActivity() {

    companion object {
        internal fun nextTypeIndex(currentIdx: Int, total: Int, delta: Int): Int {
            if (total <= 1) return 0
            return (currentIdx + delta).mod(total)
        }
        internal fun neighborSearchTypes(
            currentType: String,
            allTypes: List<String>,
            maxCount: Int = 2
        ): List<String> {
            if (maxCount <= 0 || allTypes.size <= 1) return emptyList()
            val curIdx = allTypes.indexOf(currentType)
            if (curIdx < 0) return allTypes.take(maxCount)
            val candidates = linkedSetOf<String>()
            val nextIdx = nextTypeIndex(curIdx, allTypes.size, +1)
            if (nextIdx != curIdx) candidates.add(allTypes[nextIdx])
            val prevIdx = nextTypeIndex(curIdx, allTypes.size, -1)
            if (prevIdx != curIdx) candidates.add(allTypes[prevIdx])
            return candidates.take(maxCount)
        }
        internal fun shouldFocusResultsAfterReset(
            autoFocusResults: Boolean,
            pendingFocusResults: Boolean,
            focusOnTabBar: Boolean
        ): Boolean = pendingFocusResults || (autoFocusResults && !focusOnTabBar)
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
    private val keypadKeys: List<String> = ('A'..'Z').map { it.toString() } + ('0'..'9').map { it.toString() }

    private lateinit var binding: ActivitySearchBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private lateinit var typeAdapter: ChipAdapter
    private lateinit var suggestionAdapter: ChipAdapter
    private lateinit var historyAdapter: ChipAdapter
    private lateinit var hotWordAdapter: HotWordAdapter
    private lateinit var resultAdapter: VideoCardAdapter

    private var activeType = "video"
    private var sortIndex = 0
    private var lastKeyword = ""
    private var searchPage = 1
    private var isSearching = false
    private var pendingFocusResults = false
    private var lastFocusedResultPos = 0
    private var hasMoreResults = true
    private var totalLoaded = 0
    private var activeSearchRequestKey = ""
    private var hotWords: List<String> = emptyList()
    private var suggestJob: Job? = null
    private var searchJob: Job? = null
    private var tabPrefetchJob: Job? = null
    private var bangumiOpenJob: Job? = null
    private var searchSeq: Long = 0L
    private var lanSearchServer: LanSearchServer? = null
    private var lanSearchUrl: String? = null
    private var lanStartJob: Job? = null
    private var phoneQrJob: Job? = null
    private var phoneQrDialog: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        // Built-in 6-column A-Z / 0-9 keypad on left panel
        binding.rvKeypad.layoutManager = GridLayoutManager(this, 6)
        binding.rvKeypad.adapter = KeypadAdapter(keypadKeys) { key ->
            val cur = binding.etSearch.text?.toString().orEmpty()
            val next = cur + key
            binding.etSearch.setText(next)
            binding.etSearch.setSelection(next.length)
        }
        (binding.rvKeypad.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        // Search category tabs (focus-to-switch; keep focus on tab bar so Left/Right sweep never gets yanked down)
        typeAdapter = ChipAdapter(selectOnFocus = true) { pos, _ ->
            val nextType = searchTypes.getOrNull(pos)?.first ?: return@ChipAdapter
            val changed = activeType != nextType
            typeAdapter.setSelected(pos)
            activeType = nextType
            if (changed) {
                sortIndex = 0
                updateSortButtonUi()
                if (lastKeyword.isNotBlank()) {
                    doSearch(lastKeyword, reset = true, autoFocusResults = false)
                }
            }
        }
        binding.rvSearchTypes.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSearchTypes.adapter = typeAdapter
        typeAdapter.submit(searchTypes.map { it.second })
        typeAdapter.setSelected(0)
        updateSortButtonUi()

        // Live suggestions strip
        suggestionAdapter = ChipAdapter { _, word ->
            binding.etSearch.setText(word)
            binding.etSearch.setSelection(word.length)
            doSearch(word, reset = true, autoFocusResults = true)
        }
        binding.rvSuggestions.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSuggestions.adapter = suggestionAdapter

        // Search history chips
        historyAdapter = ChipAdapter { _, word ->
            binding.etSearch.setText(word)
            binding.etSearch.setSelection(word.length)
            doSearch(word, reset = true, autoFocusResults = true)
        }
        binding.rvSearchHistory.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSearchHistory.adapter = historyAdapter

        // 2-column Hot Search board
        hotWordAdapter = HotWordAdapter { word ->
            binding.etSearch.setText(word)
            binding.etSearch.setSelection(word.length)
            doSearch(word, reset = true, autoFocusResults = true)
        }
        binding.rvHotWords.layoutManager = GridLayoutManager(this, 2)
        binding.rvHotWords.adapter = hotWordAdapter

        // 3-column wide results grid (2 columns in large-font mode), allowing DPAD_LEFT back to keypad
        resultAdapter = VideoCardAdapter(
            onClick = { item -> openItem(item, forceDetail = false) },
            onLongClick = { item -> openItem(item, forceDetail = true) },
            onNearEnd = {
                if (lastKeyword.isNotBlank() && !isSearching && hasMoreResults) {
                    doSearch(lastKeyword, reset = false, autoFocusResults = false)
                }
            },
            onItemFocusedAt = { item, pos ->
                lastFocusedResultPos = pos
                prefetchResultCoversAhead(pos)
                scheduleFocusStreamPrefetch(item)
            }
        )
        val gridLm = TvGridLayoutManager(this, if (authStorage.largeFontModeEnabled) 2 else 3, trapHorizontalEdges = false)
            .apply { initialPrefetchItemCount = 6 }
        binding.rvSearchResults.layoutManager = gridLm
        binding.rvSearchResults.setHasFixedSize(true)
        binding.rvSearchResults.setItemViewCacheSize(12)
        binding.rvSearchResults.recycledViewPool.setMaxRecycledViews(0, 24)
        binding.rvSearchResults.adapter = resultAdapter
        (binding.rvSearchTypes.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvSuggestions.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvSearchHistory.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvHotWords.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvSearchResults.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        // Left action buttons
        binding.btnKeyClear.setOnClickListener {
            binding.etSearch.setText("")
            lastKeyword = ""
            binding.rvSuggestions.visibility = View.GONE
            showDiscoveryPane()
        }
        binding.btnKeyBackspace.setOnClickListener {
            val cur = binding.etSearch.text?.toString().orEmpty()
            if (cur.isNotEmpty()) {
                val next = cur.dropLast(1)
                binding.etSearch.setText(next)
                binding.etSearch.setSelection(next.length)
                if (next.isEmpty()) {
                    lastKeyword = ""
                    binding.rvSuggestions.visibility = View.GONE
                    showDiscoveryPane()
                }
            }
        }
        binding.btnDoSearch.setOnClickListener {
            val kw = binding.etSearch.text.toString().trim()
            val explicitRefresh = kw == lastKeyword && binding.layoutSearchResults.visibility == View.VISIBLE
            doSearch(kw, reset = true, autoFocusResults = true, bypassCache = explicitRefresh)
        }
        binding.layoutQrSearchCard.setOnClickListener { openPhoneQrModal() }
        binding.btnSearchRetry.setOnClickListener {
            if (lastKeyword.isNotBlank()) doSearch(lastKeyword, reset = true, autoFocusResults = true, bypassCache = true)
        }
        binding.btnSearchSort.setOnClickListener {
            val opts = currentSortOptions()
            if (opts.isEmpty()) return@setOnClickListener
            sortIndex = (sortIndex + 1) % opts.size
            updateSortButtonUi()
            if (lastKeyword.isNotBlank()) doSearch(lastKeyword, reset = true, autoFocusResults = false)
        }
        binding.btnClearHistory.setOnClickListener {
            authStorage.clearSearchHistory()
            refreshDiscoveryPane()
            TvToast.show(this, "搜索历史已清空")
            binding.rvHotWords.post {
                if (isFinishing || isDestroyed) return@post
                binding.rvHotWords.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.btnDoSearch.requestFocus()
            }
        }

        binding.etSearch.setOnEditorActionListener { _, actionId, event ->
            val isAction = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEND
            val isEnterKey = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (isAction || isEnterKey) {
                doSearch(binding.etSearch.text.toString().trim(), reset = true, autoFocusResults = true)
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
                    binding.rvSuggestions.visibility = View.GONE
                    if (lastKeyword.isBlank()) showDiscoveryPane()
                    return
                }
                val cachedSuggestions = com.bililitetv.util.SearchResultCache.getSuggestions(term)
                if (cachedSuggestions != null) {
                    if (cachedSuggestions.isNotEmpty()) {
                        binding.rvSuggestions.visibility = View.VISIBLE
                        suggestionAdapter.submit(cachedSuggestions)
                    } else {
                        binding.rvSuggestions.visibility = View.GONE
                    }
                    return
                }
                suggestJob = lifecycleScope.launch {
                    delay(120L)
                    val suggestions = try {
                        biliApi.fetchSearchSuggest(term)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    if (isFinishing || isDestroyed || term != binding.etSearch.text?.toString()?.trim().orEmpty()) return@launch
                    com.bililitetv.util.SearchResultCache.putSuggestions(term, suggestions)
                    if (suggestions.isNotEmpty()) {
                        binding.rvSuggestions.visibility = View.VISIBLE
                        suggestionAdapter.submit(suggestions)
                    } else {
                        binding.rvSuggestions.visibility = View.GONE
                    }
                }
            }
        })

        // Start always-on LAN Phone Search QR server immediately
        startInlineQrServer()

        val initialQuery = intent.getStringExtra(EXTRA_QUERY)?.trim().orEmpty()
        if (initialQuery.isNotBlank()) {
            binding.etSearch.setText(initialQuery)
            binding.etSearch.setSelection(initialQuery.length)
            doSearch(initialQuery, reset = true, autoFocusResults = true)
        } else {
            showDiscoveryPane()
            binding.rvKeypad.post {
                if (!isFinishing && !isDestroyed) {
                    binding.rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                }
            }
        }

       val cachedHot = com.bililitetv.util.SearchResultCache.getHotWords()
if (!cachedHot.isNullOrEmpty()) {
    hotWords = cachedHot
    refreshDiscoveryPane()
} else {
    lifecycleScope.launch {
        hotWords = runCatching { biliApi.fetchHotSearchWords() }.getOrElse { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            emptyList()
        }
        if (hotWords.isNotEmpty()) {
            com.bililitetv.util.SearchResultCache.putHotWords(hotWords)
        }
        if (isFinishing || isDestroyed) return@launch
        refreshDiscoveryPane()
    }
}

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val f = currentFocus
                val inLeft = f != null && isDescendantOf(f, binding.layoutSearchLeft)
                if (!inLeft) {
                    binding.rvKeypad.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        ?: binding.btnDoSearch.requestFocus()
                } else if (binding.layoutSearchResults.visibility == View.VISIBLE) {
                    lastKeyword = ""
                    showDiscoveryPane()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (binding.layoutSearchResults.visibility == View.VISIBLE && lastKeyword.isNotBlank()) {
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                val opts = currentSortOptions()
                if (opts.isNotEmpty()) {
                    sortIndex = (sortIndex + 1) % opts.size
                    updateSortButtonUi()
                    val wasInResults = findDirectRvChild(binding.rvSearchResults, currentFocus) != null
                        doSearch(lastKeyword, reset = true, autoFocusResults = wasInResults)
                    TvToast.show(this, "排序 · ${opts[sortIndex].second}")
                    return true
                }
            }
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
                val curIdx = searchTypes.indexOfFirst { it.first == activeType }.coerceAtLeast(0)
                val delta = if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) +1 else -1
                val nextIdx = nextTypeIndex(curIdx, searchTypes.size, delta)
                val nextType = searchTypes.getOrNull(nextIdx)?.first
                if (nextType != null && nextType != activeType) {
                    typeAdapter.setSelected(nextIdx)
                    binding.rvSearchTypes.smoothScrollToPosition(nextIdx)
                    activeType = nextType
                    sortIndex = 0
                    updateSortButtonUi()
                    val wasInResults = findDirectRvChild(binding.rvSearchResults, currentFocus) != null
                        doSearch(lastKeyword, reset = true, autoFocusResults = wasInResults)
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val f = currentFocus
            // Commit-on-Down & predictable Right-edge routing on rvSearchTypes
            val typeChild = findDirectRvChild(binding.rvSearchTypes, f)
            if (typeChild != null) {
                val pos = binding.rvSearchTypes.getChildAdapterPosition(typeChild)
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (pos != RecyclerView.NO_POSITION) {
                            typeAdapter.commitFocusedOrPending(pos)
                        }
                        if (isSearching) {
                                    pendingFocusResults = true
                                    return true
                                }
                                if (resultAdapter.itemCount > 0) {
                            binding.rvSearchResults.scrollToPosition(0)
                            binding.rvSearchResults.post {
                                if (!isFinishing && !isDestroyed) {
                                    binding.rvSearchResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                                }
                            }
                            return true
                        }
                        if (binding.btnSearchRetry.visibility == View.VISIBLE) {
                            binding.btnSearchRetry.requestFocus()
                            return true
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (pos == typeAdapter.itemCount - 1) {
                            if (binding.btnSearchSort.visibility == View.VISIBLE) {
                                binding.btnSearchSort.requestFocus()
                            }
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (pos == 0) {
                            binding.btnDoSearch.requestFocus()
                            return true
                        }
                    }
                }
            }

            if (f === binding.btnSearchSort) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        val lastPos = (typeAdapter.itemCount - 1).coerceAtLeast(0)
                        binding.rvSearchTypes.scrollToPosition(lastPos)
                        binding.rvSearchTypes.post {
                            if (!isFinishing && !isDestroyed) {
                                binding.rvSearchTypes.findViewHolderForAdapterPosition(lastPos)?.itemView?.requestFocus()
                            }
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (isSearching) {
                                    pendingFocusResults = true
                                    return true
                                }
                                if (resultAdapter.itemCount > 0) {
                            binding.rvSearchResults.scrollToPosition(0)
                            binding.rvSearchResults.post {
                                if (!isFinishing && !isDestroyed) {
                                    binding.rvSearchResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                                }
                            }
                            return true
                        }
                        if (binding.btnSearchRetry.visibility == View.VISIBLE) {
                            binding.btnSearchRetry.requestFocus()
                            return true
                        }
                        return true
                    }
                }
            }

            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                val itemRoot = findDirectRvChild(binding.rvSearchResults, f)
                if (itemRoot != null) {
                    val span = (binding.rvSearchResults.layoutManager as? GridLayoutManager)?.spanCount ?: 3
                    val pos = binding.rvSearchResults.getChildAdapterPosition(itemRoot)
                    if (pos in 0 until span) {
                        val sel = typeAdapter.getSelectedPos().coerceIn(0, (typeAdapter.itemCount - 1).coerceAtLeast(0))
                        binding.rvSearchTypes.findViewHolderForAdapterPosition(sel)?.itemView?.requestFocus()
                            ?: binding.btnDoSearch.requestFocus()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun findDirectRvChild(rv: RecyclerView, focused: View?): View? {
        var cur = focused
        while (cur != null && cur.parent is View) {
            if (cur.parent === rv) return cur
            cur = cur.parent as View
        }
        return null
    }

    private fun isDescendantOf(child: View, ancestor: View): Boolean {
        var cur: View? = child
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent as? View
        }
        return false
    }

    private val prefetchedSearchCovers = LinkedHashSet<String>()
    private var focusStreamPrefetchJob: Job? = null

    private fun scheduleFocusStreamPrefetch(item: VideoItem) {
        focusStreamPrefetchJob?.cancel()
        if (item.roomId > 0L) {
            val targetRoomId = item.roomId
            val liveQn = 10000
            if (com.bililitetv.util.LiveStreamPrefetchCache.containsFresh(targetRoomId, liveQn)) return
            focusStreamPrefetchJob = lifecycleScope.launch {
                delay(260L)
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
            delay(260L)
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

    private fun enqueueSearchCoverPrefetch(rawUrl: String) {
        val url = ImageUrlOptimizer.forCardCover(rawUrl)
        if (url.isBlank() || !prefetchedSearchCovers.add(url)) return
        if (prefetchedSearchCovers.size > 192) {
            val iter = prefetchedSearchCovers.iterator()
            repeat(48) { if (iter.hasNext()) { iter.next(); iter.remove() } }
        }
        Coil.imageLoader(this).enqueue(
            ImageRequest.Builder(this)
                .data(url)
                .size(VideoCardAdapter.COVER_WIDTH, VideoCardAdapter.COVER_HEIGHT)
                .allowRgb565(true)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED)
                .build()
        )
    }

    private fun prefetchResultCovers(list: List<VideoItem>) {
        if (list.isEmpty()) return
        list.take(12).forEach { item -> enqueueSearchCoverPrefetch(item.coverUrl) }
    }

    private fun prefetchResultCoversAhead(focusedPos: Int) {
        if (isFinishing || isDestroyed || focusedPos < 0) return
        val items = resultAdapter.currentItems()
        if (items.isEmpty()) return
        val span = (binding.rvSearchResults.layoutManager as? GridLayoutManager)?.spanCount ?: 3
        val start = focusedPos + 1
        val end = (start + span * 2).coerceAtMost(items.size)
        for (i in start until end) {
            enqueueSearchCoverPrefetch(items[i].coverUrl)
        }
    }

    private fun scheduleNeighborSearchTabPrefetch(keyword: String, currentType: String) {
        tabPrefetchJob?.cancel()
        if (keyword.isBlank()) return
        val targets = neighborSearchTypes(currentType, searchTypes.map { it.first }, maxCount = 2)
            .filter { com.bililitetv.util.SearchResultCache.getResults(keyword, it, "totalrank") == null }
        if (targets.isEmpty()) return
        tabPrefetchJob = lifecycleScope.launch {
            delay(350L)
            if (isFinishing || isDestroyed || keyword != lastKeyword) return@launch
            coroutineScope {
                targets.map { targetType ->
                    async {
                        if (isFinishing || isDestroyed || keyword != lastKeyword) return@async
                        if (com.bililitetv.util.SearchResultCache.getResults(keyword, targetType, "totalrank") != null) return@async
                        runCatching {
                            val list = biliApi.searchByType(keyword, targetType, page = 1, order = "totalrank")
                            if (!isFinishing && !isDestroyed && list.isNotEmpty()) {
                                com.bililitetv.util.SearchResultCache.putResults(
                                    keyword, targetType, "totalrank", list, list.size >= 15
                                )
                            }
                        }.onFailure { err ->
                            if (err is kotlinx.coroutines.CancellationException) throw err
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun showDiscoveryPane() {
        searchJob?.cancel()
        tabPrefetchJob?.cancel()
        searchSeq++
        isSearching = false
        pendingFocusResults = false
        activeSearchRequestKey = ""
        binding.layoutSearchDiscovery.visibility = View.VISIBLE
        binding.layoutSearchResults.visibility = View.GONE
        refreshDiscoveryPane()
    }

    private fun showResultsPane() {
        binding.layoutSearchDiscovery.visibility = View.GONE
        binding.layoutSearchResults.visibility = View.VISIBLE
    }

    private fun refreshDiscoveryPane() {
        val history = authStorage.getSearchHistory()
        if (history.isNotEmpty()) {
            binding.layoutHistoryHeader.visibility = View.VISIBLE
            binding.rvSearchHistory.visibility = View.VISIBLE
            historyAdapter.submit(history)
        } else {
            binding.layoutHistoryHeader.visibility = View.GONE
            binding.rvSearchHistory.visibility = View.GONE
        }
        hotWordAdapter.submit(hotWords)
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

    private fun startInlineQrServer() {
        lanStartJob?.cancel()
        lanSearchServer?.stop()
        lanSearchServer = null
        lanSearchUrl = null
        lanStartJob = lifecycleScope.launch {
            val server = LanSearchServer { query ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        phoneQrDialog?.dismiss()
                        when (val target = com.bililitetv.util.BiliPushLinkParser.parse(query)) {
                            is com.bililitetv.util.BiliPushLinkParser.PushTarget.Video -> {
                                TvToast.show(this@SearchActivity, "收到手机推片，正在打开 ${target.bvid}")
                                val cls = if (authStorage.directPlayOnClick) PlayerActivity::class.java else DetailActivity::class.java
                                startActivity(Intent(this@SearchActivity, cls).apply {
                                    putExtra(if (authStorage.directPlayOnClick) PlayerActivity.EXTRA_BVID else DetailActivity.EXTRA_BVID, target.bvid)
                                })
                            }
                            is com.bililitetv.util.BiliPushLinkParser.PushTarget.LiveRoom -> {
                                TvToast.show(this@SearchActivity, "收到手机推送，正在进入直播间 ${target.roomId}")
                                startActivity(Intent(this@SearchActivity, LivePlayerActivity::class.java).apply {
                                    putExtra(LivePlayerActivity.EXTRA_ROOM_ID, target.roomId)
                                    putExtra(LivePlayerActivity.EXTRA_TITLE, "直播间 ${target.roomId}")
                                })
                            }
                            is com.bililitetv.util.BiliPushLinkParser.PushTarget.Article -> {
                                TvToast.show(this@SearchActivity, "收到手机推送，正在打开专栏 ${target.cvId}")
                                ArticleReaderDialog.show(
                                    this@SearchActivity,
                                    biliApi,
                                    CommentLink(CommentLinkType.ARTICLE, target.cvId, target.cvId)
                                )
                            }
                            is com.bililitetv.util.BiliPushLinkParser.PushTarget.SearchQuery -> {
                                binding.etSearch.setText(target.query)
                                binding.etSearch.setSelection(target.query.length)
                                doSearch(target.query, reset = true, autoFocusResults = true)
                            }
                        }
                    }
                }
            }
            val started = withContext(Dispatchers.IO) {
                try {
                    val url = server.start()
                    val qr = if (url != null) renderQrBitmap(url, 180) else null
                    url to qr
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    runCatching { server.stop() }
                    throw ce
                }
            }
            val (url, qr) = started
            if (isFinishing || isDestroyed) {
                runCatching { server.stop() }
                return@launch
            }
            if (url == null) {
                runCatching { server.stop() }
                binding.tvQrHint.text = "未检测到局域网连接"
                return@launch
            }
            lanSearchServer?.stop()
            lanSearchServer = server
            lanSearchUrl = url
            if (qr != null) {
                binding.ivInlineQr.setImageBitmap(qr)
            }
        }
    }

    private fun openPhoneQrModal() {
        val url = lanSearchUrl
        if (url == null) {
            TvToast.show(this, "局域网服务未启动，请检查 Wi-Fi")
            return
        }
        phoneQrJob?.cancel()
        phoneQrJob = lifecycleScope.launch {
            val qr = withContext(Dispatchers.Default) { renderQrBitmap(url, 320) }
            if (isFinishing || isDestroyed) return@launch
            runCatching { phoneQrDialog?.dismiss() }
            phoneQrDialog = TvDarkModal.showQrPrompt(
                context = this@SearchActivity,
                title = "手机扫码搜片 / 推片直播",
                subtitle = "用手机微信/浏览器扫描左侧二维码（需与电视在同一 Wi-Fi）：\n\n$url\n\n支持直接粘贴 B站分享链接、BV 号或直播间链接秒推电视播放，也可输入关键词搜片！",
                qrBitmap = qr
            ) {}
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
        suggestJob?.cancel()
        searchJob?.cancel()
        tabPrefetchJob?.cancel()
        bangumiOpenJob?.cancel()
        lanStartJob?.cancel()
        phoneQrJob?.cancel()
        runCatching { phoneQrDialog?.dismiss() }
        phoneQrDialog = null
        lanSearchServer?.stop()
        lanSearchServer = null
        super.onDestroy()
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
            TvToast.show(this, "正在加载剧集…")
            bangumiOpenJob?.cancel()
            bangumiOpenJob = lifecycleScope.launch {
                val eps = try {
                    biliApi.fetchBangumiEpisodes(item.seasonId)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    emptyList()
                }
                if (isFinishing || isDestroyed) return@launch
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

    private fun doSearch(keyword: String, reset: Boolean, autoFocusResults: Boolean = true, bypassCache: Boolean = false) {
        if (keyword.isBlank()) return
        if (!reset && (isSearching || !hasMoreResults)) return

        lastKeyword = keyword
        if (reset) {
            authStorage.addSearchHistory(keyword)
            binding.btnSearchRetry.visibility = View.GONE
            binding.rvSuggestions.visibility = View.GONE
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
            showResultsPane()
            searchPage = 1
            hasMoreResults = true
            totalLoaded = 0
            lastFocusedResultPos = 0
            searchJob?.cancel()
        } else {
            searchPage += 1
        }

        val reqType = activeType
        val typeLabel = searchTypes.firstOrNull { it.first == reqType }?.second ?: "视频"
        val orderParam = currentSortOptions().getOrNull(sortIndex)?.first ?: "totalrank"
        val orderLabel = currentSortOptions().getOrNull(sortIndex)?.second
        val suffix = if (orderLabel != null) " · $orderLabel" else ""

        val targetPage = searchPage
        val requestKey = "$keyword|$reqType|$orderParam|$targetPage"
        activeSearchRequestKey = requestKey
        val mySearchSeq = ++searchSeq

        fun applyResetResults(list: List<VideoItem>, hasMore: Boolean) {
            totalLoaded = list.size
            hasMoreResults = hasMore
            binding.tvSearchStatus.text = if (list.isEmpty()) {
                "未找到与“$keyword”相关的${typeLabel}，可换词或切换分类"
            } else {
                "已加载 $totalLoaded 条${typeLabel}结果$suffix" + if (!hasMoreResults) "（已到底）" else ""
            }
            resultAdapter.submitNewList(list)
            binding.rvSearchResults.scrollToPosition(0)
            prefetchResultCovers(list)
            scheduleNeighborSearchTabPrefetch(keyword, reqType)
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
            val forceFromPending = pendingFocusResults
            pendingFocusResults = false
            val focusOnTabBar = currentFocus?.let {
                isDescendantOf(it, binding.rvSearchTypes) || it === binding.btnSearchSort
            } == true
            if (shouldFocusResultsAfterReset(autoFocusResults, forceFromPending, focusOnTabBar)) {
                if (list.isNotEmpty()) {
                    binding.rvSearchResults.post {
                        if (isFinishing || isDestroyed || mySearchSeq != searchSeq) return@post
                        val stillOnTabBar = currentFocus?.let {
                            isDescendantOf(it, binding.rvSearchTypes) || it === binding.btnSearchSort
                        } == true
                        if (forceFromPending || !stillOnTabBar) {
                            binding.rvSearchResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    }
                } else {
                    binding.btnDoSearch.requestFocus()
                }
            }
        }

        if (reset && !bypassCache) {
            val cached = com.bililitetv.util.SearchResultCache.getResults(keyword, reqType, orderParam)
            if (cached != null) {
                isSearching = false
                Log.i("BTV_PERF", "search_ms=0 type=$reqType cached=true count=${cached.items.size}")
                applyResetResults(cached.items, cached.hasMore)
                return
            }
        }

        isSearching = true
        binding.tvSearchStatus.text = if (reset) {
            "正在搜索 $typeLabel “$keyword”…"
        } else {
            "已加载 $totalLoaded 条$typeLabel$suffix · 正在加载第 $searchPage 页…"
        }

        val searchStartedAtMs = SystemClock.elapsedRealtime()
        searchJob = lifecycleScope.launch {
            runCatching { biliApi.searchByType(keyword, reqType, page = targetPage, order = orderParam) }
                .onSuccess { list ->
                    if (isFinishing || isDestroyed || mySearchSeq != searchSeq || requestKey != activeSearchRequestKey) return@onSuccess
                    isSearching = false
                    if (reset) {
                        val elapsedMs = SystemClock.elapsedRealtime() - searchStartedAtMs
                        val hasMore = list.size >= 15
                        Log.i("BTV_PERF", "search_ms=$elapsedMs type=$reqType cached=false count=${list.size}")
                        if (list.isNotEmpty()) {
                            com.bililitetv.util.SearchResultCache.putResults(keyword, reqType, orderParam, list, hasMore)
                        }
                        applyResetResults(list, hasMore)
                    } else {
                        if (list.isEmpty()) {
                            hasMoreResults = false
                            binding.tvSearchStatus.text = "共 $totalLoaded 条${typeLabel}结果$suffix（已到底）"
                        } else {
                            totalLoaded += list.size
                            if (list.size < 10) hasMoreResults = false
                            resultAdapter.appendItems(list)
                            prefetchResultCovers(list)
                            binding.tvSearchStatus.text = "已加载 $totalLoaded 条${typeLabel}结果$suffix" + if (!hasMoreResults) "（已到底）" else ""
                        }
                    }
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    if (isFinishing || isDestroyed || mySearchSeq != searchSeq || requestKey != activeSearchRequestKey) return@onFailure
                    isSearching = false
                    if (reset) {
                        resultAdapter.submitNewList(emptyList())
                        binding.tvSearchStatus.text = "搜索失败: ${err.message}"
                        binding.btnSearchRetry.visibility = View.VISIBLE
                        val forceFromPending = pendingFocusResults
            pendingFocusResults = false
            val focusOnTabBar = currentFocus?.let {
                            isDescendantOf(it, binding.rvSearchTypes) || it === binding.btnSearchSort
                        } == true
                        if (shouldFocusResultsAfterReset(autoFocusResults, forceFromPending, focusOnTabBar)) {
                            binding.btnSearchRetry.requestFocus()
                        }
                    } else {
                        searchPage = (searchPage - 1).coerceAtLeast(1)
                        TvToast.show(this@SearchActivity, "加载更多失败: ${err.message}")
                    }
                }
        }
    }

    override fun onResume() {
        super.onResume()
        val targetSpan = if (authStorage.largeFontModeEnabled) 2 else 3
        val lm = binding.rvSearchResults.layoutManager as? GridLayoutManager
        if (lm != null && lm.spanCount != targetSpan) {
            lm.spanCount = targetSpan
            resultAdapter.notifyDataSetChanged()
        }
        resultAdapter.syncWatchProgress()
        if (binding.layoutSearchResults.visibility == View.VISIBLE && currentFocus == null && resultAdapter.itemCount > 0) {
            val restorePos = lastFocusedResultPos.coerceIn(0, resultAdapter.itemCount - 1)
            binding.rvSearchResults.scrollToPosition(restorePos)
            binding.rvSearchResults.post {
                if (isFinishing || isDestroyed || currentFocus != null) return@post
                binding.rvSearchResults.findViewHolderForAdapterPosition(restorePos)?.itemView?.requestFocus()
                    ?: binding.rvSearchResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
        }
    }

    private class KeypadAdapter(
        private val keys: List<String>,
        private val onKeyClick: (String) -> Unit
    ) : RecyclerView.Adapter<KeypadAdapter.VH>() {

        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv) {
            var boundKey: String = ""
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_search_key, parent, false) as TextView
            return VH(v).also { holder -> holder.tv.setOnClickListener { if (holder.boundKey.isNotEmpty()) onKeyClick(holder.boundKey) } }
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val k = keys[position]
            holder.boundKey = k
            holder.tv.text = k
        }

        override fun getItemCount(): Int = keys.size
    }

    private class HotWordAdapter(
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<HotWordAdapter.VH>() {

        private val items = mutableListOf<String>()
        private val topRankColor = Color.parseColor("#22D3EE")
        private val normalRankColor = Color.parseColor("#8E96A4")

        fun submit(list: List<String>) {
            if (items == list) return
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val tvRank: TextView = view.findViewById(R.id.tvHotRank)
            val tvWord: TextView = view.findViewById(R.id.tvHotWord)
            var boundWord: String = ""
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_hot_word, parent, false)
            return VH(v).also { holder -> holder.itemView.setOnClickListener { if (holder.boundWord.isNotEmpty()) onClick(holder.boundWord) } }
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val word = items[position]
            holder.boundWord = word
            val rank = position + 1
            holder.tvRank.text = rank.toString()
            holder.tvRank.setTextColor(
                if (rank <= 3) topRankColor else normalRankColor
            )
            holder.tvWord.text = word
        }

        override fun getItemCount(): Int = items.size
    }
}
