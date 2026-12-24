package com.bililitetv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import com.bililitetv.util.LanSearchServer
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivitySearchBinding
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SearchActivity : AppCompatActivity() {

    private val searchTypes = listOf("video" to "视频", "media_ft" to "影视", "media_bangumi" to "番剧", "bili_user" to "UP 主", "live_room" to "直播")

    private lateinit var binding: ActivitySearchBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private lateinit var typeAdapter: ChipAdapter
    private lateinit var chipAdapter: ChipAdapter
    private lateinit var resultAdapter: VideoCardAdapter

    private var activeType = "video"
    private var lastKeyword = ""
    private var hotWords: List<String> = emptyList()
    private var suggestJob: Job? = null
    private var lanSearchServer: LanSearchServer? = null
    private var phoneQrDialog: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        typeAdapter = ChipAdapter { pos, _ ->
            typeAdapter.setSelected(pos)
            activeType = searchTypes[pos].first
            if (lastKeyword.isNotBlank()) doSearch(lastKeyword)
        }
        binding.rvSearchTypes.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSearchTypes.adapter = typeAdapter
        typeAdapter.submit(searchTypes.map { it.second })
        typeAdapter.setSelected(0)

        chipAdapter = ChipAdapter { _, word ->
            val clean = word.removePrefix("🕒 ").removePrefix("🔍 ")
            binding.etSearch.setText(clean)
            doSearch(clean)
        }
        binding.rvHotWords.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvHotWords.adapter = chipAdapter

        resultAdapter = VideoCardAdapter(
            onClick = { item -> openItem(item, forceDetail = false) },
            onLongClick = { item -> openItem(item, forceDetail = true) }
        )
        binding.rvSearchResults.layoutManager = TvGridLayoutManager(this, 4)
        binding.rvSearchResults.adapter = resultAdapter
        (binding.rvSearchTypes.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvHotWords.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        (binding.rvSearchResults.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.btnDoSearch.setOnClickListener { doSearch(binding.etSearch.text.toString().trim()) }
        binding.btnPhoneInput.setOnClickListener { openPhoneQrSearch() }
        binding.btnSearchRetry.setOnClickListener { if (lastKeyword.isNotBlank()) doSearch(lastKeyword) }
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
                doSearch(binding.etSearch.text.toString().trim())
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
                        chipAdapter.submit(suggestions.map { "🔍 $it" })
                    }
                }
            }
        })

        lifecycleScope.launch {
            hotWords = biliApi.fetchHotSearchWords()
            refreshDiscoveryChips()
        }
    }

    private fun openPhoneQrSearch() {
        lanSearchServer?.stop()
        val server = LanSearchServer { query ->
            if (!isFinishing && !isDestroyed) {
                phoneQrDialog?.dismiss()
                binding.etSearch.setText(query)
                doSearch(query)
            }
        }
        val url = server.start()
        if (url == null) {
            TvToast.show(this, "局域网服务启动失败")
            return
        }
        lanSearchServer = server
        val qr = renderQrBitmap(url, 320)
        phoneQrDialog = TvDarkModal.showQrPrompt(
            context = this,
            title = "📱 手机扫码快捷搜片",
            subtitle = "用手机微信/浏览器扫描左侧二维码（需与电视在同一 Wi-Fi）：

$url

手机上打字点击发送，电视立即开始搜索！",
            qrBitmap = qr
        ) {
            lanSearchServer?.stop()
            lanSearchServer = null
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
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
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
        val merged = history.map { "🕒 $it" } + hotWords.filterNot { hw -> history.any { it.equals(hw, true) } }
        binding.rvHotWords.visibility = if (merged.isEmpty()) View.GONE else View.VISIBLE
        chipAdapter.submit(merged)
    }

    private fun openItem(item: VideoItem, forceDetail: Boolean) {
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

    private fun doSearch(keyword: String) {
        if (keyword.isBlank()) return
        lastKeyword = keyword
        authStorage.addSearchHistory(keyword)
        binding.btnSearchRetry.visibility = View.GONE

        if (Regex("^BV[0-9A-Za-z]{10}$", RegexOption.IGNORE_CASE).matches(keyword)) {
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_BVID, keyword)
                }
            )
            return
        }
        val typeLabel = searchTypes.firstOrNull { it.first == activeType }?.second ?: "视频"
        binding.tvSearchStatus.text = "正在搜索 $typeLabel “$keyword”…"
        lifecycleScope.launch {
            runCatching { biliApi.searchByType(keyword, activeType) }
                .onSuccess { list ->
                    binding.tvSearchStatus.text = "找到 ${list.size} 条$typeLabel结果"
                    resultAdapter.submitNewList(list)
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
                    if (list.isNotEmpty()) {
                        binding.rvSearchResults.post {
                            binding.rvSearchResults.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    }
                }
                .onFailure { err ->
                    binding.tvSearchStatus.text = "搜索失败: ${err.message}"
                    binding.btnSearchRetry.visibility = View.VISIBLE
                    binding.btnSearchRetry.requestFocus()
                }
        }
    }
}
