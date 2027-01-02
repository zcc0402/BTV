package com.bililitetv.ui

import com.bililitetv.R

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil.Coil
import coil.load
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.bililitetv.BiliApp
import com.bililitetv.databinding.ActivityDetailBinding
import com.bililitetv.model.CommentItem
import com.bililitetv.model.VideoDetail
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.ImageUrlOptimizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BVID = "extra_bvid"
        const val EXTRA_CID = "extra_cid"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_AUTHOR = "extra_author"
        const val EXTRA_COVER = "extra_cover"
        const val EXTRA_PROGRESS_SEC = "extra_progress_sec"

        internal fun computeLookaheadCoverRange(focusedPos: Int, totalSize: Int, spanCount: Int): IntRange {
            if (focusedPos < 0 || totalSize <= 0 || spanCount <= 0) return IntRange.EMPTY
            val start = focusedPos + 1
            if (start >= totalSize) return IntRange.EMPTY
            val endInclusive = (start + spanCount * 2 - 1).coerceAtMost(totalSize - 1)
            return start..endInclusive
        }

        internal fun resolveResumeProgressSec(
            intentProgressSec: Int,
            stored: com.bililitetv.util.WatchProgressStore.WatchProgress?
        ): Int {
            if (stored != null) {
                return if (stored.isFinished || stored.progressSec <= 3) 0 else stored.progressSec
            }
            return if (intentProgressSec > 3) intentProgressSec else 0
        }

        internal fun shouldStartDetailStreamPrefetch(
            requestKey: String,
            inFlightKey: String,
            isInFlightActive: Boolean,
            isCachedFresh: Boolean
        ): Boolean {
            if (requestKey.isBlank() || isCachedFresh) return false
            if (isInFlightActive && requestKey == inFlightKey) return false
            return true
        }

        internal fun formatCompactStat(count: Long): String {
            val safe = count.coerceAtLeast(0L)
            return when {
                safe >= 100_000_000L -> {
                    val tenths = (safe + 5_000_000L) / 10_000_000L
                    "${tenths / 10}.${tenths % 10}亿"
                }
                safe >= 10_000L -> {
                    val tenths = (safe + 500L) / 1_000L
                    "${tenths / 10}.${tenths % 10}万"
                }
                else -> safe.toString()
            }
        }

        internal fun formatPlayActionHint(resumeSec: Int, isFinished: Boolean): String {
            if (resumeSec > 3) {
                val h = resumeSec / 3600
                val m = (resumeSec % 3600) / 60
                val s = resumeSec % 60
                val ts = if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
                else String.format(java.util.Locale.US, "%02d:%02d", m, s)
                return "继续播放 $ts"
            }
            return if (isFinished) "已看完 · 重新播放" else "立即播放"
        }
    }

    private lateinit var binding: ActivityDetailBinding
    private lateinit var biliApi: BiliApi
    private lateinit var tagAdapter: ChipAdapter
    private lateinit var pageAdapter: ChipAdapter
    private var videoTags: List<String> = emptyList()
    private lateinit var relatedAdapter: VideoCardAdapter
    private lateinit var commentAdapter: CommentAdapter

    private var detail: VideoDetail? = null
    private var hasLaunchedPlayer = false
    private var selectedPartIndex = 0
    private var initialProgressSec = 0
    private var currentVideoFinished = false
    private var commentCursor = 0
    private var commentSortMode = 3 // 3=热度, 2=时间
    private var interactState = com.bililitetv.model.VideoInteractState()
    private var commentsEnd = false
    private var isLoadingComments = false
    private var commentLoadJob: kotlinx.coroutines.Job? = null
    private var commentLoadSeq: Long = 0L
    private var activeBottomTab = 0
    private var bottomTabFocusJob: kotlinx.coroutines.Job? = null
    private val relatedSeenBvids = LinkedHashSet<String>()
    private var lastRelatedSeedBvid = ""
    private var isLoadingRelated = false
    private var relatedHasMore = true
    private val prefetchedRelatedCovers = LinkedHashSet<String>()
    private var relatedFocusPrefetchJob: kotlinx.coroutines.Job? = null
    private val inFlightInteractActions = HashSet<String>()
    private var commentsPopupDialog: android.app.Dialog? = null
    private var boundDetailCoverUrl: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        biliApi = BiliApp.biliApi

        val bvid = intent.getStringExtra(EXTRA_BVID).orEmpty()
        if (bvid.isBlank()) {
            finish()
            return
        }
        syncCurrentVideoProgress(bvid)

        binding.tvDetailTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        binding.btnUpSpace.text = intent.getStringExtra(EXTRA_AUTHOR).orEmpty()
        val initCover = ImageUrlOptimizer.forCardCover(intent.getStringExtra(EXTRA_COVER).orEmpty())
        boundDetailCoverUrl = initCover
        if (initCover.isNotBlank()) {
            binding.ivDetailCover.load(initCover) {
                size(VideoCardAdapter.COVER_WIDTH, VideoCardAdapter.COVER_HEIGHT)
                allowRgb565(true)
                crossfade(false)
            }
        }

        setupLists()
        setupActions()
        setupBackNavigation()
        loadDetailData(bvid)
    }

    private fun setupLists() {
        tagAdapter = ChipAdapter { idx, _ ->
            val tag = videoTags.getOrNull(idx).orEmpty().trim()
            if (tag.isNotBlank()) {
                startActivity(
                    Intent(this, SearchActivity::class.java).apply {
                        putExtra(SearchActivity.EXTRA_QUERY, tag)
                    }
                )
            }
        }
        binding.rvDetailTags.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvDetailTags.adapter = tagAdapter
        (binding.rvDetailTags.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        pageAdapter = ChipAdapter(
            onItemFocused = { idx -> schedulePartFocusStreamPrefetch(idx) }
        ) { idx, _ ->
            selectedPartIndex = idx
            pageAdapter.setSelected(idx)
            launchPlayer(idx, startSec = 0)
        }
        binding.rvPages.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvPages.adapter = pageAdapter
        (binding.rvPages.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        relatedAdapter = VideoCardAdapter(
            onClick = { item -> openRelated(item) },
            onLongClick = { item -> playRelatedDirectly(item) },
            onNearEnd = { loadMoreRelatedVideos() },
            onItemFocusedAt = { item, pos ->
                prefetchRelatedCoversAhead(pos)
                scheduleRelatedFocusStreamPrefetch(item)
            }
        )
        binding.rvRelated.layoutManager = TvGridLayoutManager(this, 4, trapHorizontalEdges = true)
            .apply { initialPrefetchItemCount = 8 }
        binding.rvRelated.setHasFixedSize(true)
        binding.rvRelated.setItemViewCacheSize(12)
        binding.rvRelated.recycledViewPool.setMaxRecycledViews(0, 24)
        binding.rvRelated.adapter = relatedAdapter
        (binding.rvRelated.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        commentAdapter = CommentAdapter(
            onCommentClick = { comment -> showCommentModal(comment) },
            onAvatarClick = { comment ->
                CommentThreadDialog.showCommenterActionDock(
                    activity = this,
                    biliApi = biliApi,
                    aid = detail?.aid ?: 0L,
                    comment = comment,
                    onOpenReplies = { showCommentModal(comment) }
                )
            },
            onImageClick = { comment ->
                if (comment.images.isNotEmpty()) ImagePreviewDialog.show(this, comment.images)
            },
            onNearEnd = {
                detail?.aid?.let { aid -> loadCommentsPage(aid, reset = false) }
            }
        )
        binding.rvComments.layoutManager = LinearLayoutManager(this)
        binding.rvComments.adapter = commentAdapter
        (binding.rvComments.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
    }

    private fun enqueueRelatedCoverPrefetch(rawUrl: String) {
        val url = ImageUrlOptimizer.forCardCover(rawUrl)
        if (url.isBlank() || !prefetchedRelatedCovers.add(url)) return
        if (prefetchedRelatedCovers.size > 192) {
            val iter = prefetchedRelatedCovers.iterator()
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

    private fun prefetchRelatedCovers(list: List<VideoItem>) {
        if (list.isEmpty()) return
        list.take(8).forEach { item -> enqueueRelatedCoverPrefetch(item.coverUrl) }
    }

    private fun prefetchRelatedCoversAhead(focusedPos: Int) {
        if (isFinishing || isDestroyed) return
        val items = relatedAdapter.currentItems()
        val span = (binding.rvRelated.layoutManager as? GridLayoutManager)?.spanCount ?: 4
        val range = computeLookaheadCoverRange(focusedPos, items.size, span)
        for (i in range) {
            enqueueRelatedCoverPrefetch(items[i].coverUrl)
        }
    }

    private fun scheduleRelatedFocusStreamPrefetch(item: VideoItem) {
        relatedFocusPrefetchJob?.cancel()
        if (!item.bvid.startsWith("BV", ignoreCase = true)) return
        val qn = BiliApp.authStorage.preferredQn
        if (item.cid > 0L && com.bililitetv.util.StreamPrefetchCache.containsFresh(item.bvid, item.cid, qn)) return
        if (item.cid <= 0L && com.bililitetv.util.StreamPrefetchCache.containsFreshForBvid(item.bvid, qn)) return
        relatedFocusPrefetchJob = lifecycleScope.launch {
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

    private fun setupActions() {
        binding.btnPlayNow.setOnClickListener {
            launchPlayer(selectedPartIndex, startSec = initialProgressSec)
        }
        binding.btnPlayNow.post {
            if (!isFinishing && !isDestroyed && currentFocus == null) {
                binding.btnPlayNow.requestFocus()
            }
        }
        val actionHintPairs: List<Pair<View, () -> String>> = listOf(
            binding.btnPlayNow to { formatPlayActionHint(initialProgressSec, currentVideoFinished) },
            binding.btnLike to { if (interactState.liked) "已点赞（点击取消）" else "点赞" },
            binding.btnCoin to { if (interactState.coins > 0) "已投币 (${interactState.coins}/2)" else "投币" },
            binding.btnFav to { if (interactState.favoured) "已收藏（点击管理/取消）" else "收藏" },
            binding.btnTriple to { if (interactState.liked && interactState.coins > 0 && interactState.favoured) "已完成三连" else "一键三连" },
            binding.btnToView to { if (interactState.inToView) "已在稍后再看（点击移出）" else "加入稍后再看" },
            binding.btnOpenComments to { "查看评论区" },
            binding.btnDetailHome to { "返回首页" }
        )
        actionHintPairs.forEach { (view, labelProvider) ->
            if (view is ImageButton) {
                applyActionButtonTint(view, view.hasFocus())
            }
            view.setOnFocusChangeListener { v, hasFocus ->
                val s = if (hasFocus) 1.08f else 1.0f
                v.animate().cancel()
                v.animate().scaleX(s).scaleY(s).setDuration(110L).start()
                if (v is ImageButton) {
                    applyActionButtonTint(v, hasFocus)
                }
                if (hasFocus) {
                    binding.tvDetailActionHint.text = labelProvider()
                    binding.tvDetailActionHint.visibility = View.VISIBLE
                } else {
                    binding.tvDetailActionHint.post {
                        if (isFinishing || isDestroyed) return@post
                        val anyFocused = actionHintPairs.any { it.first.hasFocus() }
                        if (!anyFocused) binding.tvDetailActionHint.visibility = View.INVISIBLE
                    }
                }
            }
        }

        binding.tvDetailDesc.setOnClickListener {
            showFullDescriptionModal()
        }
        binding.btnUpSpace.setOnClickListener {
            val d = detail ?: return@setOnClickListener
            if (d.upMid <= 0L) return@setOnClickListener
            startActivity(
                Intent(this, SpaceActivity::class.java).apply {
                    putExtra(SpaceActivity.EXTRA_MID, d.upMid)
                    putExtra(SpaceActivity.EXTRA_NAME, d.author)
                }
            )
        }

        binding.btnLike.setOnClickListener {
            if (!ensureLoggedInForAction("点赞")) return@setOnClickListener
            val aid = detail?.aid ?: return@setOnClickListener
            if (!inFlightInteractActions.add("like")) return@setOnClickListener
            lifecycleScope.launch {
                try {
                    val nextLike = !interactState.liked
                    val ok = try {
                        biliApi.likeVideo(aid, like = nextLike)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        interactState = interactState.copy(liked = nextLike)
                        updateInteractButtonsUi()
                    }
                    TvToast.show(
                        this@DetailActivity,
                        when {
                            !ok -> "操作失败，请稍后重试"
                            nextLike -> "点赞成功"
                            else -> "已取消点赞"
                        }
                    )
                } finally {
                    inFlightInteractActions.remove("like")
                }
            }
        }
        binding.btnCoin.setOnClickListener {
            if (!ensureLoggedInForAction("投币")) return@setOnClickListener
            val aid = detail?.aid ?: return@setOnClickListener
            if (!inFlightInteractActions.add("coin")) return@setOnClickListener
            lifecycleScope.launch {
                try {
                    val ok = try {
                        biliApi.coinVideo(aid, 1)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        interactState = interactState.copy(coins = (interactState.coins + 1).coerceAtMost(2))
                        updateInteractButtonsUi()
                    }
                    TvToast.show(this@DetailActivity, if (ok) "投币成功" else "投币失败或已投满")
                } finally {
                    inFlightInteractActions.remove("coin")
                }
            }
        }
        binding.btnFav.setOnClickListener {
            if (!ensureLoggedInForAction("收藏")) return@setOnClickListener
            showFavFolderPicker()
        }
        binding.btnTriple.setOnClickListener {
            if (!ensureLoggedInForAction("一键三连")) return@setOnClickListener
            val aid = detail?.aid ?: return@setOnClickListener
            if (!inFlightInteractActions.add("triple")) return@setOnClickListener
            lifecycleScope.launch {
                try {
                    val ok = try {
                        biliApi.tripleVideo(aid)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        interactState = interactState.copy(liked = true, coins = 2, favoured = true)
                        updateInteractButtonsUi()
                    }
                    TvToast.show(this@DetailActivity, if (ok) "一键三连成功！" else "三连失败，请稍后重试")
                } finally {
                    inFlightInteractActions.remove("triple")
                }
            }
        }
        binding.btnDetailCommentSort.setOnClickListener {
            val aid = detail?.aid ?: return@setOnClickListener
            commentSortMode = if (commentSortMode == 3) 2 else 3
            binding.btnDetailCommentSort.text = if (commentSortMode == 3) "排序 · 按热度" else "排序 · 按时间"
            loadCommentsPage(aid, reset = true)
        }
        binding.btnToView.setOnClickListener {
            if (!ensureLoggedInForAction("操作稍后再看")) return@setOnClickListener
            val aid = detail?.aid ?: return@setOnClickListener
            if (!inFlightInteractActions.add("toview")) return@setOnClickListener
            lifecycleScope.launch {
                try {
                    val nextInToView = !interactState.inToView
                    val ok = try {
                        if (nextInToView) biliApi.addToView(aid) else biliApi.removeFromToView(aid)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        false
                    }
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        interactState = interactState.copy(inToView = nextInToView)
                        updateInteractButtonsUi()
                    }
                    TvToast.show(
                        this@DetailActivity,
                        when {
                            !ok -> "操作失败，请稍后重试"
                            nextInToView -> "已加入稍后再看"
                            else -> "已移出稍后再看"
                        }
                    )
                } finally {
                    inFlightInteractActions.remove("toview")
                }
            }
        }
        binding.btnDetailHome.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            finish()
        }
        binding.btnOpenComments.setOnClickListener {
            showCommentsPopupModal()
        }
        binding.btnTabRelated.setOnClickListener {
            bottomTabFocusJob?.cancel()
            selectBottomTab(0, focusContent = false)
        }
        binding.btnTabComments.setOnClickListener {
            bottomTabFocusJob?.cancel()
            selectBottomTab(1, focusContent = false)
        }
        val attachTabFocus: (View, Int) -> Unit = { tabView, idx ->
            tabView.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && activeBottomTab != idx) {
                    bottomTabFocusJob?.cancel()
                    bottomTabFocusJob = lifecycleScope.launch {
                        kotlinx.coroutines.delay(110L)
                        if (tabView.hasFocus() && activeBottomTab != idx) {
                            selectBottomTab(idx, focusContent = false)
                        }
                    }
                }
            }
        }
        attachTabFocus(binding.btnTabRelated, 0)
        attachTabFocus(binding.btnTabComments, 1)
        selectBottomTab(0, focusContent = false)
    }

    private var detailStreamPrefetchJob: kotlinx.coroutines.Job? = null
    private var inFlightDetailStreamKey: String = ""
    private var partFocusPrefetchJob: kotlinx.coroutines.Job? = null

    private fun schedulePartFocusStreamPrefetch(idx: Int) {
        partFocusPrefetchJob?.cancel()
        val d = detail ?: return
        val (targetBvid, initialCid) = when {
            d.pages.size > 1 -> {
                val p = d.pages.getOrNull(idx) ?: return
                d.bvid to p.cid
            }
            d.seasonEpisodes.size > 1 -> {
                val ep = d.seasonEpisodes.getOrNull(idx) ?: return
                ep.bvid to ep.cid
            }
            else -> return
        }
        if (!targetBvid.startsWith("BV", ignoreCase = true)) return
        val qn = BiliApp.authStorage.preferredQn
        if (initialCid > 0L && com.bililitetv.util.StreamPrefetchCache.containsFresh(targetBvid, initialCid, qn)) return
        if (initialCid <= 0L && com.bililitetv.util.StreamPrefetchCache.containsFreshForBvid(targetBvid, qn)) return
        partFocusPrefetchJob = lifecycleScope.launch {
            delay(200L)
            if (isFinishing || isDestroyed) return@launch
            runCatching {
                val resolvedCid = if (initialCid > 0L) initialCid else biliApi.fetchVideoDetail(targetBvid).cid
                if (resolvedCid <= 0L || isFinishing || isDestroyed) return@runCatching
                if (com.bililitetv.util.StreamPrefetchCache.containsFresh(targetBvid, resolvedCid, qn)) return@runCatching
                val info = biliApi.fetchPlayStream(targetBvid, resolvedCid, qn)
                if (!isFinishing && !isDestroyed) {
                    com.bililitetv.util.StreamPrefetchCache.put(targetBvid, resolvedCid, qn, info)
                    BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
            }
        }
    }

    private fun prefetchDetailStream(targetBvid: String, targetCid: Long) {
        if (!targetBvid.startsWith("BV", ignoreCase = true) || targetCid <= 0L) return
        val qn = BiliApp.authStorage.preferredQn
        val key = "$targetBvid:$targetCid:$qn"
        if (!shouldStartDetailStreamPrefetch(key, inFlightDetailStreamKey, detailStreamPrefetchJob?.isActive == true, com.bililitetv.util.StreamPrefetchCache.containsFresh(targetBvid, targetCid, qn))) return
        detailStreamPrefetchJob?.cancel()
        inFlightDetailStreamKey = key
        detailStreamPrefetchJob = lifecycleScope.launch {
            try {
                runCatching {
                    val info = biliApi.fetchPlayStream(targetBvid, targetCid, qn)
                    if (!isFinishing && !isDestroyed) {
                        com.bililitetv.util.StreamPrefetchCache.put(targetBvid, targetCid, qn, info)
                        BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
                    }
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                }
            } finally {
                if (inFlightDetailStreamKey == key) inFlightDetailStreamKey = ""
            }
        }
    }

    private fun loadDetailData(bvid: String) {
        val detailStartedAtMs = SystemClock.elapsedRealtime()
        val initialCid = intent.getLongExtra(EXTRA_CID, 0L)
        if (initialCid > 0L) {
            prefetchDetailStream(bvid, initialCid)
        }
        // Launch bvid-only requests (related videos + tags) in parallel with fetchVideoDetail to cut 1 full RTT
        lifecycleScope.launch {
            relatedSeenBvids.clear()
            relatedSeenBvids.add(bvid)
            relatedHasMore = true
            val firstBatch = runCatching {
                biliApi.fetchRelatedVideos(bvid)
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
            }.getOrDefault(emptyList()).filter { relatedSeenBvids.add(it.bvid) }
            if (isFinishing || isDestroyed) return@launch
            Log.i("BTV_PERF", "detail_related_ms=${SystemClock.elapsedRealtime() - detailStartedAtMs} count=${firstBatch.size} bvid=$bvid")
            lastRelatedSeedBvid = firstBatch.lastOrNull()?.bvid.orEmpty()
            relatedAdapter.submitNewList(firstBatch)
            prefetchRelatedCovers(firstBatch)
        }
        lifecycleScope.launch {
            val tags = runCatching { biliApi.fetchVideoTags(bvid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(emptyList())
            if (isFinishing || isDestroyed) return@launch
            videoTags = tags
            if (tags.isNotEmpty()) {
                tagAdapter.submit(tags.map { "#$it" }, -1)
                binding.rvDetailTags.visibility = View.VISIBLE
            } else {
                binding.rvDetailTags.visibility = View.GONE
            }
        }
        lifecycleScope.launch {
            runCatching { biliApi.fetchVideoDetail(bvid) }
                .onSuccess { d ->
                    if (isFinishing || isDestroyed) return@onSuccess
                    Log.i("BTV_PERF", "detail_ready_ms=${SystemClock.elapsedRealtime() - detailStartedAtMs} bvid=${d.bvid}")
                    detail = d
                    prefetchDetailStream(d.bvid, d.cid)
                    binding.tvDetailTitle.text = d.title
                    binding.btnUpSpace.text = d.author
                    val dateStr = if (d.pubDateSec > 0L) {
                        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date(d.pubDateSec * 1000L)) + "  ·  "
                    } else ""
                    binding.tvDetailMeta.text =
                        "${dateStr}播放 ${formatCompactStat(d.viewCount)}  ·  弹幕 ${formatCompactStat(d.danmakuCount)}  ·  赞 ${formatCompactStat(d.likeCount)}"
                    binding.tvDetailDesc.text = if (d.desc.isBlank()) "暂无简介（按确定查看详情）" else "${d.desc.replace("\n", " ")}  ·  展开全文"
                    val nextCover = ImageUrlOptimizer.forCardCover(d.coverUrl)
                    if (nextCover.isNotBlank() && nextCover != boundDetailCoverUrl) {
                        boundDetailCoverUrl = nextCover
                        binding.ivDetailCover.load(nextCover) {
                            size(VideoCardAdapter.COVER_WIDTH, VideoCardAdapter.COVER_HEIGHT)
                            allowRgb565(true)
                            crossfade(false)
                        }
                    }

                    if (d.pages.size > 1) {
                        binding.tvPagesHeader.text = "分 P 选集 (${d.pages.size})"
                        binding.tvPagesHeader.visibility = View.VISIBLE
                        binding.rvPages.visibility = View.VISIBLE
                        pageAdapter.submit(d.pages.map { "P${it.page} ${it.partTitle}" }, selectedPartIndex)
                    } else if (d.seasonEpisodes.size > 1) {
                        selectedPartIndex = d.seasonEpisodes.indexOfFirst { it.bvid == d.bvid }.coerceAtLeast(0)
                        binding.tvPagesHeader.text = d.seasonTitle.ifBlank { "合集选集" } + " (${d.seasonEpisodes.size})"
                        binding.tvPagesHeader.visibility = View.VISIBLE
                        binding.rvPages.visibility = View.VISIBLE
                        pageAdapter.submit(d.seasonEpisodes.map { it.title }, selectedPartIndex)
                    }

                    launch {
                        val fetched = runCatching { biliApi.fetchVideoInteractState(d.aid, d.upMid) }
                            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                            .getOrDefault(com.bililitetv.model.VideoInteractState())
                        if (isFinishing || isDestroyed) return@launch
                        interactState = fetched.copy(inToView = interactState.inToView)
                        updateInteractButtonsUi()
                    }
                    loadCommentsPage(d.aid, reset = true)
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    binding.tvDetailDesc.text = "详情加载失败：${err.message ?: "网络波动"}"
                    if (!isFinishing && !isDestroyed) {
                        TvDarkModal.showMessage(
                            context = this@DetailActivity,
                            title = "详情加载失败",
                            message = err.message ?: "网络连接波动，是否重新加载？",
                            positiveLabel = "重新加载"
                        ) {
                            loadDetailData(bvid)
                        }
                    }
                }
        }
    }

    private fun ensureLoggedInForAction(actionName: String): Boolean {
        if (BiliApp.authStorage.isLoggedIn()) return true
        TvDarkModal.showMessage(
            context = this,
            title = "需要登录",
            message = "扫码登录后即可$actionName，是否前往登录？",
            positiveLabel = "立即扫码登录"
        ) {
            startActivity(Intent(this, LoginActivity::class.java))
        }
        return false
    }

    private fun applyActionButtonTint(btn: ImageButton, hasFocus: Boolean) {
        val tintColor = when {
            hasFocus && btn.isSelected -> 0xFFE03E6F.toInt() // Deep pink on white focused pill
            hasFocus -> 0xFF111114.toInt()                   // High-contrast charcoal on white focused pill
            btn.isSelected -> 0xFF22D3EE.toInt()             // Bilibili pink when selected
            else -> 0xFFE5E5EA.toInt()                       // Light silver on dark translucent pill
        }
        ImageViewCompat.setImageTintList(btn, ColorStateList.valueOf(tintColor))
    }

    private fun refreshAllActionButtonTints() {
        listOf(
            binding.btnPlayNow, binding.btnLike, binding.btnCoin, binding.btnFav,
            binding.btnTriple, binding.btnToView, binding.btnOpenComments, binding.btnDetailHome
        ).forEach { btn ->
            applyActionButtonTint(btn, btn.hasFocus())
        }
    }

    private fun updateInteractButtonsUi() {
        binding.btnLike.isSelected = interactState.liked
        binding.btnCoin.isSelected = interactState.coins > 0
        binding.btnFav.isSelected = interactState.favoured
        binding.btnToView.isSelected = interactState.inToView
        binding.btnTriple.isSelected = interactState.liked && interactState.coins > 0 && interactState.favoured
        refreshAllActionButtonTints()
        when (currentFocus) {
            binding.btnLike -> binding.tvDetailActionHint.text = if (interactState.liked) "已点赞（点击取消）" else "点赞"
            binding.btnCoin -> binding.tvDetailActionHint.text = if (interactState.coins > 0) "已投币 (${interactState.coins}/2)" else "投币"
            binding.btnFav -> binding.tvDetailActionHint.text = if (interactState.favoured) "已收藏（点击管理/取消）" else "收藏"
            binding.btnTriple -> binding.tvDetailActionHint.text = if (interactState.liked && interactState.coins > 0 && interactState.favoured) "已完成三连" else "一键三连"
            binding.btnToView -> binding.tvDetailActionHint.text = if (interactState.inToView) "已在稍后再看（点击移出）" else "加入稍后再看"
        }
    }

    private fun selectBottomTab(tabIndex: Int, focusContent: Boolean = false) {
        activeBottomTab = tabIndex
        binding.btnTabRelated.isSelected = tabIndex == 0
        binding.btnTabComments.isSelected = tabIndex == 1
        binding.btnDetailCommentSort.visibility = if (tabIndex == 1) View.VISIBLE else View.GONE
        if (tabIndex == 0) {
            binding.rvRelated.visibility = View.VISIBLE
            binding.rvComments.visibility = View.GONE
            binding.tvDetailCommentsEmpty.visibility = View.GONE
            if (focusContent) {
                binding.rvRelated.post {
                    if (isFinishing || isDestroyed || activeBottomTab != 0) return@post
                    binding.rvRelated.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        ?: binding.btnTabRelated.requestFocus()
                }
            }
        } else {
            binding.rvRelated.visibility = View.GONE
            updateCommentsPaneVisibility()
            if (focusContent) {
                binding.rvComments.post {
                    if (isFinishing || isDestroyed || activeBottomTab != 1) return@post
                    if (commentAdapter.itemCount > 0) {
                        binding.rvComments.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.btnTabComments.requestFocus()
                    } else {
                        binding.btnTabComments.requestFocus()
                    }
                }
            }
        }
    }

    private fun focusActiveBottomTab(): Boolean {
        val targetTab = if (activeBottomTab == 0) binding.btnTabRelated else binding.btnTabComments
        targetTab.requestFocus()
        return true
    }

    private fun updateCommentsPaneVisibility() {
        val count = commentAdapter.itemCount
        binding.btnTabComments.text = when {
            count > 0 -> "热门评论 ($count${if (!commentsEnd) "+" else ""})"
            isLoadingComments -> "热门评论…"
            else -> "热门评论"
        }
        if (activeBottomTab != 1) return
        if (count > 0) {
            binding.rvComments.visibility = View.VISIBLE
            binding.tvDetailCommentsEmpty.visibility = View.GONE
        } else {
            binding.rvComments.visibility = View.GONE
            binding.tvDetailCommentsEmpty.text = if (isLoadingComments) "正在加载评论…" else "暂无评论或评论区已关闭"
            binding.tvDetailCommentsEmpty.visibility = View.VISIBLE
        }
    }

    private fun loadCommentsPage(aid: Long, reset: Boolean) {
        if (reset) {
            commentLoadJob?.cancel()
            isLoadingComments = false
            commentCursor = 0
            commentsEnd = false
        } else if (commentsEnd || isLoadingComments) {
            return
        }
        isLoadingComments = true
        updateCommentsPaneVisibility()
        val reqCursor = commentCursor
        val reqSort = commentSortMode
        val mySeq = ++commentLoadSeq
        commentLoadJob = lifecycleScope.launch {
            runCatching { biliApi.fetchCommentsPage(aid, reqCursor, sortMode = reqSort) }
                .onSuccess { res ->
                    if (mySeq != commentLoadSeq) return@onSuccess
                    commentCursor = res.nextCursor
                    commentsEnd = res.isEnd
                    if (reset) commentAdapter.submit(res.items) else commentAdapter.append(res.items)
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                }
            if (mySeq == commentLoadSeq) {
                isLoadingComments = false
                updateCommentsPaneVisibility()
            }
        }
    }

    private fun loadMoreRelatedVideos() {
        if (isLoadingRelated || !relatedHasMore || lastRelatedSeedBvid.isBlank()) return
        isLoadingRelated = true
        val seed = lastRelatedSeedBvid
        lifecycleScope.launch {
            try {
                runCatching { biliApi.fetchRelatedVideos(seed) }
                    .onSuccess { fetched ->
                        if (isFinishing || isDestroyed) return@onSuccess
                        val more = fetched.filter { relatedSeenBvids.add(it.bvid) }
                        if (more.isEmpty()) {
                            relatedHasMore = false
                        } else {
                            lastRelatedSeedBvid = more.last().bvid
                            relatedAdapter.appendItems(more)
                            prefetchRelatedCovers(more)
                        }
                    }
                    .onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                    }
            } finally {
                isLoadingRelated = false
            }
        }
    }

    private fun showCommentModal(comment: CommentItem) {
        val aid = detail?.aid ?: return
        if (comment.images.isNotEmpty() && comment.replyCount <= 0) {
            ImagePreviewDialog.show(this, comment.images)
            return
        }
        CommentThreadDialog.show(this, biliApi, aid, comment)
    }

    private fun showCommentsPopupModal() {
        if (isFinishing || isDestroyed) return
        val aid = detail?.aid ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        runCatching { commentsPopupDialog?.dismiss() }
        val dialog = android.app.Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        commentsPopupDialog = dialog

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(18), dp(14), dp(18), dp(12))
        }

        val header = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleTv = android.widget.TextView(this).apply {
            text = if (commentAdapter.itemCount > 0) "热门评论 (${commentAdapter.itemCount}${if (!commentsEnd) "+" else ""})" else "热门评论"
            textSize = 15f
            setTextColor(0xFF22D3EE.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val sortBtn = android.widget.Button(this).apply {
            text = if (commentSortMode == 3) "排序 · 按热度" else "排序 · 按时间"
            isAllCaps = false
            textSize = 12f
            setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@DetailActivity, R.color.pill_text_color))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(12), 0, dp(12), 0)
            isFocusable = true
        }
        val closeBtn = android.widget.Button(this).apply {
            text = "关闭"
            isAllCaps = false
            textSize = 12f
            setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@DetailActivity, R.color.pill_text_color))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(12), 0, dp(12), 0)
            isFocusable = true
        }
        header.addView(titleTv, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(sortBtn, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginEnd = dp(8) })
        header.addView(closeBtn, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)))
        root.addView(header)

        val rv = androidx.recyclerview.widget.RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DetailActivity)
            clipChildren = true
            clipToPadding = false
            setPadding(0, dp(2), 0, dp(12))
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        val emptyTv = android.widget.TextView(this).apply {
            text = "正在加载评论…"
            textSize = 13.5f
            gravity = android.view.Gravity.CENTER
            setTextColor(0xFFA0AEC0.toInt())
        }
        val bodyFrame = android.widget.FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            addView(rv, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
            addView(emptyTv, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        }
        root.addView(bodyFrame, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        var modalCursor = 0
        var modalEnd = false
        var modalLoading = false
        var modalSeq = 0L
        var modalJob: kotlinx.coroutines.Job? = null
        lateinit var modalAdapter: CommentAdapter

        fun updateModalEmpty() {
            val cnt = modalAdapter.itemCount
            titleTv.text = when {
                cnt > 0 -> "热门评论 ($cnt${if (!modalEnd) "+" else ""})"
                modalLoading -> "热门评论…"
                else -> "热门评论"
            }
            if (cnt > 0) {
                rv.visibility = View.VISIBLE
                emptyTv.visibility = View.GONE
            } else {
                rv.visibility = View.GONE
                emptyTv.text = if (modalLoading) "正在加载评论…" else "暂无评论或评论区已关闭"
                emptyTv.visibility = View.VISIBLE
            }
        }

        fun loadModalPage(reset: Boolean) {
            if (reset) {
                modalJob?.cancel()
                modalLoading = false
                modalCursor = 0
                modalEnd = false
            } else if (modalEnd || modalLoading) {
                return
            }
            modalLoading = true
            updateModalEmpty()
            val reqCursor = modalCursor
            val reqSort = commentSortMode
            val mySeq = ++modalSeq
            modalJob = lifecycleScope.launch {
                try {
                    runCatching { biliApi.fetchCommentsPage(aid, reqCursor, sortMode = reqSort) }
                        .onSuccess { res ->
                            if (mySeq != modalSeq || isFinishing || isDestroyed || !dialog.isShowing) return@onSuccess
                            modalCursor = res.nextCursor
                            modalEnd = res.isEnd
                            if (reset) modalAdapter.submit(res.items) else modalAdapter.append(res.items)
                            if (reset) {
                                commentCursor = res.nextCursor
                                commentsEnd = res.isEnd
                                commentAdapter.submit(res.items)
                                updateCommentsPaneVisibility()
                            }
                        }
                        .onFailure { err ->
                            if (err is kotlinx.coroutines.CancellationException) throw err
                        }
                } finally {
                    if (mySeq == modalSeq) {
                        modalLoading = false
                    }
                }
                if (mySeq != modalSeq || isFinishing || isDestroyed || !dialog.isShowing) return@launch
                updateModalEmpty()
                if (reset && modalAdapter.itemCount > 0) {
                    rv.post {
                        if (isFinishing || isDestroyed || !dialog.isShowing) return@post
                        (rv.findViewHolderForAdapterPosition(0)?.itemView ?: closeBtn).requestFocus()
                    }
                }
            }
        }

        modalAdapter = CommentAdapter(
            onCommentClick = { comment -> showCommentModal(comment) },
            onAvatarClick = { comment ->
                CommentThreadDialog.showCommenterActionDock(
                    activity = this,
                    biliApi = biliApi,
                    aid = aid,
                    comment = comment,
                    onOpenReplies = { showCommentModal(comment) }
                )
            },
            onImageClick = { comment ->
                if (comment.images.isNotEmpty()) ImagePreviewDialog.show(this, comment.images)
            },
            onNearEnd = { loadModalPage(reset = false) }
        )
        rv.adapter = modalAdapter

        sortBtn.setOnClickListener {
            commentSortMode = if (commentSortMode == 3) 2 else 3
            val label = if (commentSortMode == 3) "排序 · 按热度" else "排序 · 按时间"
            sortBtn.text = label
            binding.btnDetailCommentSort.text = label
            loadModalPage(reset = true)
        }
        closeBtn.setOnClickListener { dialog.dismiss() }

        dialog.setOnDismissListener {
            modalJob?.cancel()
            if (commentsPopupDialog === dialog) commentsPopupDialog = null
            TvToast.clearOverlayWindow(dialog.window)
            binding.btnOpenComments.post {
                if (!isFinishing && !isDestroyed) binding.btnOpenComments.requestFocus()
            }
        }

        dialog.setContentView(root)
        dialog.window?.let { win ->
            val dm = resources.displayMetrics
            val params = win.attributes
            params.width = (dm.widthPixels * 0.54f).toInt().coerceAtMost(dp(560))
            params.height = (dm.heightPixels * 0.88f).toInt()
            params.gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            params.x = dp(18)
            win.attributes = params
        }
        val shown = runCatching { dialog.show(); true }.getOrDefault(false)
        if (!shown) {
            if (commentsPopupDialog === dialog) commentsPopupDialog = null
            return
        }
        TvToast.setOverlayWindow(dialog.window)

        val cached = commentAdapter.currentItems()
        if (cached.isNotEmpty()) {
            modalCursor = commentCursor
            modalEnd = commentsEnd
            modalAdapter.submit(cached)
            updateModalEmpty()
            rv.post {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@post
                (rv.findViewHolderForAdapterPosition(0)?.itemView ?: closeBtn).requestFocus()
            }
        } else {
            loadModalPage(reset = true)
        }
    }

    private fun showFavFolderPicker() {
        val aid = detail?.aid ?: return
        if (!inFlightInteractActions.add("fav_picker")) return
        lifecycleScope.launch {
            try {
            runCatching { biliApi.fetchFavFolders(rid = aid) }
                .onSuccess { folders ->
                    if (isFinishing || isDestroyed) return@onSuccess
                    if (folders.isEmpty()) {
                        TvToast.show(this@DetailActivity, "未找到收藏夹")
                        return@onSuccess
                    }
                    TvDarkModal.showRightSheet(
                        context = this@DetailActivity,
                        title = "管理收藏夹",
                        subtitle = "按确定键收藏或取消收藏",
                        items = folders.map {
                            if (it.containsVideo) "✓ ${it.title}  (${it.mediaCount})  · 已收藏"
                            else "   ${it.title}  (${it.mediaCount})"
                        }
                    ) { which ->
                        val folder = folders[which]
                        val removing = folder.containsVideo
                        if (!inFlightInteractActions.add("fav")) return@showRightSheet
                        lifecycleScope.launch {
                            try {
                                val ok = try {
                                    if (removing) {
                                        biliApi.removeVideoFromFavFolder(aid, folder.id)
                                    } else {
                                        biliApi.addVideoToFavFolder(aid, folder.id)
                                    }
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    false
                                }
                                if (isFinishing || isDestroyed) return@launch
                                if (ok) {
                                    val stillFav = if (removing) {
                                        folders.any { it.id != folder.id && it.containsVideo }
                                    } else {
                                        true
                                    }
                                    interactState = interactState.copy(favoured = stillFav)
                                    updateInteractButtonsUi()
                                }
                                TvToast.show(
                                    this@DetailActivity,
                                    when {
                                        !ok -> "操作失败，请稍后重试"
                                        removing -> "已从「${folder.title}」取消收藏"
                                        else -> "已收藏到「${folder.title}」"
                                    }
                                )
                            } finally {
                                inFlightInteractActions.remove("fav")
                            }
                        }
                    }
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    if (!isFinishing && !isDestroyed) {
                        TvToast.show(this@DetailActivity, err.message ?: "请先登录")
                    }
                }
            } finally {
                inFlightInteractActions.remove("fav_picker")
            }
        }
    }

    private fun launchPlayer(partIndex: Int, startSec: Int) {
        val d = detail
        val seasonEps = if (d != null && d.pages.size <= 1 && d.seasonEpisodes.size > 1) d.seasonEpisodes else emptyList()
        val useSeason = seasonEps.isNotEmpty()
        val bvids = if (useSeason) seasonEps.map { it.bvid }.toTypedArray() else emptyArray()
        val aids = if (useSeason) seasonEps.map { it.aid }.toLongArray() else longArrayOf()
        val cids = when {
            useSeason -> seasonEps.map { it.cid }.toLongArray()
            d != null && d.pages.isNotEmpty() -> d.pages.map { it.cid }.toLongArray()
            else -> longArrayOf(intent.getLongExtra(EXTRA_CID, 0L))
        }
        val partTitles = when {
            useSeason -> seasonEps.map { it.title }.toTypedArray()
            d != null && d.pages.isNotEmpty() -> d.pages.map { "P${it.page} ${it.partTitle}" }.toTypedArray()
            else -> arrayOf("")
        }
        val resolvedIndex = if (useSeason) {
            partIndex.coerceIn(0, seasonEps.lastIndex)
        } else {
            partIndex
        }

        hasLaunchedPlayer = true
        startActivity(
            Intent(this, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_BVID, d?.bvid ?: intent.getStringExtra(EXTRA_BVID))
                putExtra(PlayerActivity.EXTRA_AID, d?.aid ?: 0L)
                putExtra(PlayerActivity.EXTRA_TITLE, d?.title ?: intent.getStringExtra(EXTRA_TITLE))
                putExtra(PlayerActivity.EXTRA_AUTHOR, d?.author ?: intent.getStringExtra(EXTRA_AUTHOR))
                if (bvids.isNotEmpty()) putExtra(PlayerActivity.EXTRA_BVIDS, bvids)
                if (aids.isNotEmpty()) putExtra(PlayerActivity.EXTRA_AIDS, aids)
                putExtra(PlayerActivity.EXTRA_CIDS, cids)
                putExtra(PlayerActivity.EXTRA_PART_TITLES, partTitles)
                putExtra(PlayerActivity.EXTRA_PART_INDEX, resolvedIndex)
                putExtra(PlayerActivity.EXTRA_START_SEC, startSec)
                putExtra(PlayerActivity.EXTRA_COVER, d?.coverUrl ?: intent.getStringExtra(EXTRA_COVER))
                putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, d?.pubDateSec ?: 0L)
            }
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                launchPlayer(selectedPartIndex, startSec = initialProgressSec)
                return true
            }
            val focused = currentFocus
            val actionBtns = listOf(
                binding.btnPlayNow, binding.btnLike, binding.btnCoin, binding.btnFav,
                binding.btnTriple, binding.btnToView, binding.btnOpenComments, binding.btnDetailHome
            )
            val inActionBar = focused != null && actionBtns.any { it === focused }

            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (focused === binding.btnUpSpace) {
                    binding.tvDetailDesc.requestFocus()
                    return true
                }
                if (focused === binding.tvDetailDesc) {
                    binding.btnPlayNow.requestFocus()
                    return true
                }
                if (inActionBar) {
                    if (binding.rvDetailTags.visibility == View.VISIBLE && tagAdapter.itemCount > 0) {
                        binding.rvDetailTags.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.rvDetailTags.requestFocus()
                        return true
                    }
                    if (binding.rvPages.visibility == View.VISIBLE && pageAdapter.itemCount > 0) {
                        binding.rvPages.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.rvPages.requestFocus()
                        return true
                    }
                    return focusActiveBottomTab()
                }
                if (findRvItem(binding.rvDetailTags, focused) != null) {
                    if (binding.rvPages.visibility == View.VISIBLE && pageAdapter.itemCount > 0) {
                        binding.rvPages.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.rvPages.requestFocus()
                        return true
                    }
                    return focusActiveBottomTab()
                }
                if (findRvItem(binding.rvPages, focused) != null) {
                    return focusActiveBottomTab()
                }
                // Commit-on-Down for Related / Comments tabs (never drop switch during 110ms focus debounce)
                if (focused === binding.btnTabRelated) {
                    bottomTabFocusJob?.cancel()
                    selectBottomTab(0, focusContent = true)
                    return true
                }
                if (focused === binding.btnTabComments || focused === binding.btnDetailCommentSort) {
                    bottomTabFocusJob?.cancel()
                    selectBottomTab(1, focusContent = true)
                    return true
                }
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (focused === binding.tvDetailDesc) {
                    binding.btnUpSpace.requestFocus()
                    return true
                }
                if (inActionBar) {
                    binding.tvDetailDesc.requestFocus()
                    return true
                }
                if (findRvItem(binding.rvDetailTags, focused) != null) {
                    binding.btnPlayNow.requestFocus()
                    return true
                }
                val relChild = findRvItem(binding.rvRelated, focused)
                if (relChild != null) {
                    val span = (binding.rvRelated.layoutManager as? GridLayoutManager)?.spanCount ?: 4
                    val pos = binding.rvRelated.getChildAdapterPosition(relChild)
                    if (pos in 0 until span) {
                        binding.btnTabRelated.requestFocus()
                        return true
                    }
                }
                val commentChild = findRvItem(binding.rvComments, focused)
                if (commentChild != null) {
                    val pos = binding.rvComments.getChildAdapterPosition(commentChild)
                    if (pos == 0) {
                        binding.btnTabComments.requestFocus()
                        return true
                    }
                }
                if (focused === binding.btnTabRelated || focused === binding.btnTabComments || focused === binding.btnDetailCommentSort) {
                    if (binding.rvPages.visibility == View.VISIBLE && pageAdapter.itemCount > 0) {
                        binding.rvPages.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.btnPlayNow.requestFocus()
                    } else if (binding.rvDetailTags.visibility == View.VISIBLE && tagAdapter.itemCount > 0) {
                        binding.rvDetailTags.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.btnPlayNow.requestFocus()
                    } else {
                        binding.btnPlayNow.requestFocus()
                    }
                    return true
                }
                if (findRvItem(binding.rvPages, focused) != null) {
                    if (binding.rvDetailTags.visibility == View.VISIBLE && tagAdapter.itemCount > 0) {
                        binding.rvDetailTags.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.btnPlayNow.requestFocus()
                    } else {
                        binding.btnPlayNow.requestFocus()
                    }
                    return true
                }
            }
            if (inActionBar && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && focused === binding.btnPlayNow) {
                return true
            }
            if (inActionBar && event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && focused === binding.btnDetailHome) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun findRvItem(rv: androidx.recyclerview.widget.RecyclerView, v: View?): View? {
        var cur = v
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

    private fun showFullDescriptionModal() {
        val d = detail
        val title = d?.title ?: binding.tvDetailTitle.text?.toString().orEmpty()
        val dateStr = if ((d?.pubDateSec ?: 0L) > 0L) {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(d!!.pubDateSec * 1000L))
        } else "未知"
        val tagsLine = if (videoTags.isNotEmpty()) "\n\n标签：${videoTags.joinToString("  ") { "#$it" }}" else ""
        val body = buildString {
            append(title)
            append("\n\n")
            if (d != null) {
                append("UP 主：${d.author}   ·   BV号：${d.bvid}\n")
                append("发布时间：$dateStr\n")
                append("播放 ${d.viewCount}   ·   弹幕 ${d.danmakuCount}   ·   点赞 ${d.likeCount}\n\n")
            }
            append(d?.desc?.ifBlank { "UP 主很懒，还没有填写简介。" } ?: "暂无简介")
            append(tagsLine)
        }
        TvDarkModal.showMessage(
            context = this,
            title = "视频完整简介",
            message = body
        )
    }

    override fun onDestroy() {
        bottomTabFocusJob?.cancel()
        commentLoadJob?.cancel()
        runCatching { commentsPopupDialog?.dismiss() }
        commentsPopupDialog = null
        super.onDestroy()
    }

    private fun syncCurrentVideoProgress(bvid: String = detail?.bvid ?: intent.getStringExtra(EXTRA_BVID).orEmpty()) {
        val stored = com.bililitetv.util.WatchProgressStore.get(bvid)
        val intentSec = intent.getIntExtra(EXTRA_PROGRESS_SEC, 0)
        initialProgressSec = resolveResumeProgressSec(intentSec, stored)
        currentVideoFinished = stored?.isFinished == true
        if (binding.btnPlayNow.hasFocus()) {
            binding.tvDetailActionHint.text = formatPlayActionHint(initialProgressSec, currentVideoFinished)
            binding.tvDetailActionHint.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        syncCurrentVideoProgress()
        relatedAdapter.syncWatchProgress()
        if (currentFocus == null) binding.btnPlayNow.requestFocus()
        val cur = detail
        if (hasLaunchedPlayer && cur != null && cur.aid > 0L) {
            hasLaunchedPlayer = false
            lifecycleScope.launch {
                val st = runCatching { biliApi.fetchVideoInteractState(cur.aid, cur.upMid) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                if (isFinishing || isDestroyed) return@launch
                if (st != null) {
                    interactState = st.copy(inToView = interactState.inToView)
                    updateInteractButtonsUi()
                }
            }
        }
    }

    private fun openRelated(item: VideoItem) {
        startActivity(
            Intent(this, DetailActivity::class.java).apply {
                putExtra(EXTRA_BVID, item.bvid)
                putExtra(EXTRA_CID, item.cid)
                putExtra(EXTRA_TITLE, item.title)
                putExtra(EXTRA_AUTHOR, item.author)
                putExtra(EXTRA_COVER, item.coverUrl)
            }
        )
    }

    private fun playRelatedDirectly(item: VideoItem) {
        startActivity(
            Intent(this, PlayerActivity::class.java).apply {
                putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                putExtra(PlayerActivity.EXTRA_AID, item.aid)
                putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                if (item.cid > 0L) putExtra(PlayerActivity.EXTRA_CIDS, longArrayOf(item.cid))
                putExtra(PlayerActivity.EXTRA_COVER, item.coverUrl)
                putExtra(PlayerActivity.EXTRA_PUB_DATE_SEC, item.pubDateSec)
            }
        )
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val f = currentFocus
                if (activeBottomTab == 0 && f != null && isDescendantOf(f, binding.rvRelated)) {
                    binding.rvRelated.scrollToPosition(0)
                    binding.btnPlayNow.requestFocus()
                } else if (activeBottomTab == 1 && f != null && isDescendantOf(f, binding.rvComments)) {
                    binding.rvComments.scrollToPosition(0)
                    binding.btnTabComments.requestFocus()
                } else {
                    finish()
                }
            }
        })
    }
}
