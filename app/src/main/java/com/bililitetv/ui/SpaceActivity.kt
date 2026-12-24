package com.bililitetv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivitySpaceBinding
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.WbiSigner
import kotlinx.coroutines.launch

class SpaceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MID = "extra_mid"
        const val EXTRA_NAME = "extra_name"
    }

    private lateinit var binding: ActivitySpaceBinding
    private lateinit var biliApi: BiliApi
    private lateinit var adapter: VideoCardAdapter

    private var mid = 0L
    private var page = 1
    private var isLoading = false
    private var hasMore = true
    private var isFollowing = false
    private val sortOptions = listOf("pubdate" to "最新发布", "click" to "最多播放", "stow" to "最多收藏")
    private var sortIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySpaceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mid = intent.getLongExtra(EXTRA_MID, 0L)
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        if (mid <= 0L) {
            finish()
            return
        }

        val authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        binding.tvUpName.text = name.ifBlank { "UP 主空间" }
        binding.tvUpUid.text = "UID: $mid"

        adapter = VideoCardAdapter(
            onClick = { item ->
                if (authStorage.directPlayOnClick) {
                    startActivity(
                        Intent(this, PlayerActivity::class.java).apply {
                            putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                            putExtra(PlayerActivity.EXTRA_AID, item.aid)
                            putExtra(PlayerActivity.EXTRA_TITLE, item.title)
                            putExtra(PlayerActivity.EXTRA_AUTHOR, item.author)
                        }
                    )
                } else {
                    openDetail(item)
                }
            },
            onLongClick = { item -> openDetail(item) },
            onNearEnd = { loadPage(reset = false) }
        )
        binding.rvUpVideos.layoutManager = TvGridLayoutManager(this, 4)
        binding.rvUpVideos.adapter = adapter

        binding.btnSpaceHome.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            finish()
        }
        binding.btnSortSpace.setOnClickListener {
            sortIndex = (sortIndex + 1) % sortOptions.size
            binding.btnSortSpace.text = "排序: ${sortOptions[sortIndex].second}"
            loadPage(reset = true)
        }

        binding.btnFollowUp.setOnClickListener {
            lifecycleScope.launch {
                val target = !isFollowing
                val ok = biliApi.modifyFollow(mid, target)
                if (ok) {
                    isFollowing = target
                    updateFollowButton()
                    TvToast.show(this@SpaceActivity, if (isFollowing) "已关注" else "已取消关注")
                } else {
                    TvToast.show(this@SpaceActivity, "操作失败或未登录")
                }
            }
        }

        lifecycleScope.launch {
            isFollowing = biliApi.checkFollowing(mid)
            updateFollowButton()
        }
        loadPage(reset = true)
    }

    private fun openDetail(item: com.bililitetv.model.VideoItem) {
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
        if (isLoading || (!reset && !hasMore)) return
        isLoading = true
        if (reset) {
            page = 1
            hasMore = true
        } else {
            page += 1
        }

        lifecycleScope.launch {
            runCatching { biliApi.fetchUpSpaceVideos(mid, page, sortOptions[sortIndex].first) }
                .onSuccess { list ->
                    binding.tvSpaceStatus.text = "全部投稿"
                    if (reset) {
                        adapter.submitNewList(list)
                        binding.rvUpVideos.post {
                            binding.rvUpVideos.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                                ?: binding.btnFollowUp.requestFocus()
                        }
                    } else {
                        if (list.isEmpty()) hasMore = false
                        adapter.appendItems(list)
                    }
                }
                .onFailure { err ->
                    if (reset) binding.tvSpaceStatus.text = "加载投稿失败: ${err.message}"
                }
            isLoading = false
        }
    }
}
