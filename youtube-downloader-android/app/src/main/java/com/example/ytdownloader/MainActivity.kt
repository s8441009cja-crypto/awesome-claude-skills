package com.example.ytdownloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.ytdownloader.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val videoQualities = listOf("最佳畫質" to 0, "1080p" to 1080, "720p" to 720, "480p" to 480, "360p" to 360)
    private val audioQualities = listOf("320 kbps（最高）" to 320, "192 kbps" to 192, "128 kbps" to 128)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        requestNeededPermissions()

        b.formatGroup.setOnCheckedChangeListener { _, _ -> refreshQualityList() }
        refreshQualityList()

        b.btnPaste.setOnClickListener {
            val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            Downloader.extractUrl(text)?.let { b.urlInput.setText(it) }
                ?: toast("剪貼簿裡沒有連結")
        }
        b.btnDownload.setOnClickListener { startDownload() }
        b.btnCancel.setOnClickListener {
            startService(Intent(this, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL))
        }
        b.btnUpdate.setOnClickListener { updateYtDlp() }

        handleShareIntent(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Downloader.state.collect { render(it) }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { Downloader.ensureInit(this@MainActivity) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            Downloader.extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))?.let {
                b.urlInput.setText(it)
            }
        }
    }

    private fun currentFormat() = if (b.radioMp3.isChecked) Format.MP3 else Format.MP4

    private fun refreshQualityList() {
        val list = if (currentFormat() == Format.MP3) audioQualities else videoQualities
        b.qualitySpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, list.map { it.first }
        )
    }

    private fun startDownload() {
        val url = Downloader.extractUrl(b.urlInput.text?.toString())
        if (url == null) {
            b.urlInput.error = "請輸入 YouTube 連結"
            return
        }
        val list = if (currentFormat() == Format.MP3) audioQualities else videoQualities
        val quality = list[b.qualitySpinner.selectedItemPosition.coerceAtLeast(0)].second
        val i = Intent(this, DownloadService::class.java)
            .putExtra(DownloadService.EXTRA_URL, url)
            .putExtra(DownloadService.EXTRA_FORMAT, currentFormat().name)
            .putExtra(DownloadService.EXTRA_QUALITY, quality)
            .putExtra(DownloadService.EXTRA_PLAYLIST, b.playlistCheck.isChecked)
        ContextCompat.startForegroundService(this, i)
    }

    private fun updateYtDlp() {
        b.btnUpdate.isEnabled = false
        toast("正在檢查 yt-dlp 更新…")
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching { Downloader.updateYtDlp(this@MainActivity) }
                    .getOrElse { "更新失敗：${it.message}" }
            }
            b.btnUpdate.isEnabled = true
            Downloader.update { it.copy(status = msg) }
        }
    }

    private fun render(s: UiState) {
        b.statusText.text = buildString {
            append(s.status)
            if (s.running && s.etaSeconds > 0) append("　剩餘約 ${s.etaSeconds} 秒")
            if (s.savedFiles.isNotEmpty()) {
                append("\n\n")
                s.savedFiles.forEach { append("• ").append(it).append('\n') }
            }
        }
        b.progress.visibility = if (s.running) View.VISIBLE else View.INVISIBLE
        b.progress.isIndeterminate = s.progress < 0
        if (s.progress >= 0) b.progress.setProgressCompat(s.progress.toInt(), true)
        b.btnDownload.isEnabled = s.ready && !s.running
        b.btnCancel.isEnabled = s.running
        b.btnUpdate.isEnabled = s.ready && !s.running
        if (s.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
