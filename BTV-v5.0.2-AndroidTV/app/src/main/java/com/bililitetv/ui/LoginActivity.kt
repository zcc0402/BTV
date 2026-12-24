package com.bililitetv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivityLoginBinding
import com.bililitetv.model.QrPollState
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.WbiSigner
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private var pollJob: Job? = null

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
                Toast.makeText(this, "已退出当前账号", Toast.LENGTH_SHORT).show()
                setResult(RESULT_OK)
                finish()
            }
        }

        binding.btnRefreshQr.setOnClickListener { loadQrAndStartPolling() }
        loadQrAndStartPolling()
    }

    private fun loadQrAndStartPolling() {
        pollJob?.cancel()
        binding.tvLoginStatus.text = "正在获取登录二维码…"

        pollJob = lifecycleScope.launch {
            runCatching { biliApi.generateQrCode() }
                .onSuccess { qrData ->
                    binding.ivQrCode.setImageBitmap(renderQrBitmap(qrData.url, 460))
                    binding.tvLoginStatus.text = "请使用手机哔哩哔哩 App 扫码登录"
                    pollLoop(qrData.qrcodeKey)
                }
                .onFailure { err ->
                    binding.tvLoginStatus.text = "获取二维码失败: ${err.message}"
                    binding.btnRefreshQr.requestFocus()
                }
        }
    }

    private suspend fun pollLoop(qrcodeKey: String) {
        while (lifecycleScope.isActive) {
            delay(2000L)
            val result = runCatching { biliApi.pollQrCode(qrcodeKey) }.getOrNull() ?: continue
            binding.tvLoginStatus.text = result.message
            when (result.state) {
                QrPollState.SUCCESS -> {
                    Toast.makeText(this, "登录成功！", Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                    return
                }
                QrPollState.EXPIRED -> {
                    binding.tvLoginStatus.text = "二维码已过期，正在自动刷新…"
                    delay(800L)
                    loadQrAndStartPolling()
                    return
                }
                else -> Unit
            }
        }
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
        return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        super.onDestroy()
    }
}
