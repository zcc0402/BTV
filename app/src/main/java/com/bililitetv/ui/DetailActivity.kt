package com.bililitetv.ui

import android.content.Intent
import android.graphics.Outline
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivityDetailBinding
import com.bililitetv.model.CommentItem
import com.bililitetv.model.VideoDetail
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.WbiSigner
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BVID = "extra_bvid"
        const val EXTRA_CID = "extra_cid"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_AUTHOR = "extra_author"
        const val EXTRA_COVER = "extra_cover"
        const val EXTRA_PROGRESS_SEC = "extra_progress_sec"
    }

    private lateinit var binding: ActivityDetailBinding
    private lateinit var biliApi: BiliApi
    private lateinit var pageAdapter: ChipAdapter
    private lateinit var relatedAdapter: VideoCardAdapter
    private lateinit var commentAdapter: CommentAdapter

    private var detail: VideoDetail? = null
    private var selectedPartIndex = 0
    private var initialProgressSec = 0
    private var commentCursor = 0
    private var commentsEnd = false
    private var isLoadingComments = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        val bvid = intent.getStringExtra(EXTRA_BVID).orEmpty()
        initialProgressSec = intent.getIntExtra(EXTRA_PROGRESS_SEC, 0)
        if (bvid.isBlank()) {
            finish()
            return
        }

        val radiusPx = 16f * resources.displayMetrics.density
        binding.ivDetailCover.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        binding.ivDetailCover.clipToOutline = true

        binding.tvDetailTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        binding.btnUpSpace.text = "UP: ${intent.getStringExtra(EXTRA_AUTHOR).orEmpty()}"
        binding.ivDetailCover.load(intent.getStringExtra(EXTRA_COVER).orEmpty())

        setupLists()
        setupActions()
        loadDetailData(bvid)
    }

    private fun setupLists() {
        pageAdapter = ChipAdapter { idx, _ ->
            selectedPartIndex = idx
            pageAdapter.setSelected(idx)
            launchPlayer(idx, startSec = 0)
        }
        binding.rvPages.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvPages.adapter = pageAdapter

        relatedAdapter = VideoCardAdapter(onClick = { item -> openRelated(item) })
        binding.rvRelated.layoutManager = GridLayoutManager(this, 4)
        binding.rvRelated.adapter = relatedAdapter

        commentAdapter = CommentAdapter(onCommentClick = { comment -> showCommentModal(comment) })
        binding.rvComments.layoutManager = LinearLayoutManager(this)
        binding.rvComments.adapter = commentAdapter
    }

    private fun setupActions() {
        binding.btnPlayNow.setOnClickListener {
            launchPlayer(selectedPartIndex, startSec = initialProgressSec)
        }
        binding.btnPlayNow.requestFocus()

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
            val aid = detail?.aid ?: return@setOnClickListener
            lifecycleScope.launch {
                val ok = biliApi.likeVideo(aid)
                Toast.makeText(this@DetailActivity, if (ok) "点赞成功" else "请先登录", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnCoin.setOnClickListener {
            val aid = detail?.aid ?: return@setOnClickListener
            lifecycleScope.launch {
                val ok = biliApi.coinVideo(aid, 1)
                Toast.makeText(this@DetailActivity, if (ok) "投币成功" else "投币失败或未登录", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnFav.setOnClickListener { showFavFolderPicker() }
        binding.btnTriple.setOnClickListener {
            val aid = detail?.aid ?: return@setOnClickListener
            lifecycleScope.launch {
                val ok = biliApi.tripleVideo(aid)
                Toast.makeText(this@DetailActivity, if (ok) "一键三连成功！" else "三连失败或未登录", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnToView.setOnClickListener {
            val aid = detail?.aid ?: return@setOnClickListener
            lifecycleScope.launch {
                val ok = biliApi.addToView(aid)
                Toast.makeText(this@DetailActivity, if (ok) "已加入稍后再看" else "操作失败或未登录", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnOpenComments.setOnClickListener {
            if (commentAdapter.itemCount == 0) {
                val msg = if (isLoadingComments) "正在加载评论，请稍候…" else "暂无评论或评论区已关闭"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.layoutDetailMain.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            binding.layoutDetailCommentsDrawer.visibility = View.VISIBLE
            binding.rvComments.post {
                binding.rvComments.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.rvComments.requestFocus()
            }
        }
        binding.btnLoadMoreComments.setOnClickListener {
            val aid = detail?.aid ?: return@setOnClickListener
            loadCommentsPage(aid, reset = false)
        }
    }

    private fun loadDetailData(bvid: String) {
        lifecycleScope.launch {
            runCatching { biliApi.fetchVideoDetail(bvid) }
                .onSuccess { d ->
                    detail = d
                    binding.tvDetailTitle.text = d.title
                    binding.btnUpSpace.text = "UP: ${d.author} ›"
                    binding.tvDetailMeta.text =
                        "播放 ${d.viewCount}  ·  弹幕 ${d.danmakuCount}  ·  赞 ${d.likeCount}"
                    binding.tvDetailDesc.text = d.desc.ifBlank { "暂无简介" }
                    binding.ivDetailCover.load(d.coverUrl)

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

                    launch { relatedAdapter.submitNewList(biliApi.fetchRelatedVideos(d.bvid)) }
                    loadCommentsPage(d.aid, reset = true)
                }
                .onFailure { err ->
                    Toast.makeText(this@DetailActivity, "详情加载失败: ${err.message}", Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun loadCommentsPage(aid: Long, reset: Boolean) {
        if (reset) {
            commentCursor = 0
            commentsEnd = false
        }
        if (commentsEnd || isLoadingComments) return
        isLoadingComments = true
        lifecycleScope.launch {
            runCatching { biliApi.fetchCommentsPage(aid, commentCursor) }
                .onSuccess { res ->
                    commentCursor = res.nextCursor
                    commentsEnd = res.isEnd
                    if (reset) commentAdapter.submit(res.items) else commentAdapter.append(res.items)
                    binding.btnLoadMoreComments.visibility = if (!commentsEnd && res.items.isNotEmpty()) View.VISIBLE else View.GONE
                }
            isLoadingComments = false
        }
    }

    private fun showCommentModal(comment: CommentItem) {
        val aid = detail?.aid ?: return
        if (comment.images.isNotEmpty()) {
            if (comment.replyCount <= 0) {
                ImagePreviewDialog.show(this, comment.images)
                return
            }
            TvDarkModal.showChoiceList(
                context = this,
                title = "评论操作",
                items = listOf("🖼 查看评论图片 (${comment.images.size}张)", "💬 查看楼中楼回复 (${comment.replyCount}条)")
            ) { which ->
                if (which == 0) ImagePreviewDialog.show(this, comment.images)
                else openDetailCommentModal(aid, comment)
            }
            return
        }
        openDetailCommentModal(aid, comment)
    }

    private fun openDetailCommentModal(aid: Long, comment: CommentItem) {
        lifecycleScope.launch {
            val subReplies = if (comment.replyCount > 0) biliApi.fetchSubReplies(aid, comment.rpid) else emptyList()
            val msg = buildString {
                appendLine("${comment.author}：")
                appendLine(comment.content)
                if (subReplies.isNotEmpty()) {
                    appendLine()
                    appendLine("—— 楼中楼回复 ——")
                    subReplies.forEach {
                        appendLine()
                        appendLine("${it.author} (赞 ${it.likes})：")
                        appendLine(it.content)
                    }
                } else {
                    appendLine()
                    append("（暂无更多楼中楼回复）")
                }
            }
            TvDarkModal.showMessage(
                context = this@DetailActivity,
                title = "评论与楼中楼",
                message = msg,
                positiveLabel = "点赞此评论"
            ) {
                lifecycleScope.launch {
                    val ok = biliApi.likeComment(aid, comment.rpid)
                    Toast.makeText(this@DetailActivity, if (ok) "评论点赞成功" else "请先登录", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showFavFolderPicker() {
        val aid = detail?.aid ?: return
        lifecycleScope.launch {
            runCatching { biliApi.fetchFavFolders() }
                .onSuccess { folders ->
                    if (folders.isEmpty()) {
                        Toast.makeText(this@DetailActivity, "未找到收藏夹", Toast.LENGTH_SHORT).show()
                        return@onSuccess
                    }
                    TvDarkModal.showChoiceList(
                        context = this@DetailActivity,
                        title = "选择收藏夹",
                        items = folders.map { "${it.title}  (${it.mediaCount})" }
                    ) { which ->
                        val folder = folders[which]
                        lifecycleScope.launch {
                            val ok = biliApi.addVideoToFavFolder(aid, folder.id)
                            Toast.makeText(
                                this@DetailActivity,
                                if (ok) "已收藏到「${folder.title}」" else "收藏失败",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                .onFailure {
                    Toast.makeText(this@DetailActivity, it.message ?: "请先登录", Toast.LENGTH_SHORT).show()
                }
        }
    }

    private fun launchPlayer(partIndex: Int, startSec: Int) {
        val d = detail
        val useSeason = d != null && d.pages.size <= 1 && d.seasonEpisodes.size > 1
        val bvids = if (useSeason) d!!.seasonEpisodes.map { it.bvid }.toTypedArray() else emptyArray()
        val aids = if (useSeason) d!!.seasonEpisodes.map { it.aid }.toLongArray() else longArrayOf()
        val cids = when {
            useSeason -> d!!.seasonEpisodes.map { it.cid }.toLongArray()
            d != null && d.pages.isNotEmpty() -> d.pages.map { it.cid }.toLongArray()
            else -> longArrayOf(intent.getLongExtra(EXTRA_CID, 0L))
        }
        val partTitles = when {
            useSeason -> d!!.seasonEpisodes.map { it.title }.toTypedArray()
            d != null && d.pages.isNotEmpty() -> d.pages.map { "P${it.page} ${it.partTitle}" }.toTypedArray()
            else -> arrayOf("")
        }
        val resolvedIndex = if (useSeason) {
            partIndex.coerceIn(0, d!!.seasonEpisodes.lastIndex)
        } else {
            partIndex
        }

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
            }
        )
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && binding.layoutDetailCommentsDrawer.visibility == View.VISIBLE) {
            binding.layoutDetailCommentsDrawer.visibility = View.GONE
            binding.layoutDetailMain.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            binding.btnOpenComments.requestFocus()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
