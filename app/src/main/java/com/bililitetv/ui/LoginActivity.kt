package com.bililitetv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivityLoginBinding
import com.bililitetv.model.QrPollState
import com.bililitetv.network.BiliApi
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private var pollJob: Job? = null
    private var currentQrBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi

        if (authStorage.isLoggedIn()) {
            binding.btnLogout.visibility = View.VISIBLE
            binding.btnLogout.setOnClickListener {
                authStorage.clearLogin()
                TvToast.show(this, "已退出当前账号")
                setResult(RESULT_OK)
                finish()
            }
        }

        binding.btnRefreshQr.setOnClickListener { loadQrAndStartPolling() }
        binding.btnRefreshQr.requestFocus()
        loadQrAndStartPolling()
    }

    private fun loadQrAndStartPolling() {
        pollJob?.cancel()
        binding.tvLoginStatus.text = "正在获取登录二维码…"

        pollJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (currentCoroutineContext().isActive) {
                    val qrData = try {
                        biliApi.generateQrCode()
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (err: Throwable) {
                        binding.tvLoginStatus.text = "获取二维码失败: ${err.message}"
                        binding.btnRefreshQr.requestFocus()
                        return@repeatOnLifecycle
                    }
                    val bmp = withContext(Dispatchers.Default) { renderQrBitmap(qrData.url, 460) }
                    val prevBmp = currentQrBitmap
                    currentQrBitmap = bmp
                    binding.ivQrCode.setImageBitmap(bmp)
                    if (prevBmp != null && prevBmp !== bmp && !prevBmp.isRecycled) {
                        runCatching { prevBmp.recycle() }
                    }
                    binding.tvLoginStatus.text = "请使用手机哔哩哔哩 App 扫码登录"
                    val expired = pollUntilDoneOrExpired(qrData.qrcodeKey)
                    if (!expired) return@repeatOnLifecycle
                    binding.tvLoginStatus.text = "二维码已过期，正在自动刷新…"
                    delay(800L)
                }
            }
        }
    }

    private suspend fun pollUntilDoneOrExpired(qrcodeKey: String): Boolean {
        while (currentCoroutineContext().isActive) {
            delay(2000L)
            val result = try {
                biliApi.pollQrCode(qrcodeKey)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: continue
            binding.tvLoginStatus.text = result.message
            when (result.state) {
                QrPollState.SUCCESS -> {
                    TvToast.show(this, "登录成功！")
                    setResult(RESULT_OK)
                    finish()
                    return false
                }
                QrPollState.EXPIRED -> return true
                else -> Unit
            }
        }
        return false
    }

    private fun renderQrBitmap(content: String, sizePx: Int): Bitmap {
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val offset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[offset + x] = if (bitMatrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        binding.ivQrCode.setImageDrawable(null)
        currentQrBitmap?.let { bmp ->
            if (!bmp.isRecycled) runCatching { bmp.recycle() }
        }
        currentQrBitmap = null
        super.onDestroy()
    }
}
