package com.example.ytdownloader

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/** 前景服務：讓下載在切到背景或關閉螢幕時仍持續進行 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            YoutubeDL.getInstance().destroyProcessById(Downloader.PROCESS_ID)
            return START_NOT_STICKY
        }
        if (Downloader.state.value.running) return START_NOT_STICKY

        val opts = DownloadOptions(
            url = intent?.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY,
            format = Format.valueOf(intent.getStringExtra(EXTRA_FORMAT) ?: Format.MP4.name),
            quality = intent.getIntExtra(EXTRA_QUALITY, 0),
            playlist = intent.getBooleanExtra(EXTRA_PLAYLIST, false),
        )

        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("準備下載…", -1f),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytdownloader:dl")
            .apply { acquire(3 * 60 * 60 * 1000L) }

        Downloader.update {
            it.copy(running = true, progress = -1f, etaSeconds = -1, status = "準備下載…", savedFiles = emptyList())
        }
        scope.launch { run(opts) }
        return START_NOT_STICKY
    }

    private fun run(opts: DownloadOptions) {
        val workDir = File(cacheDir, "dl_${System.currentTimeMillis()}").apply { mkdirs() }
        var finalMsg: String
        var saved = emptyList<String>()
        try {
            Downloader.update { it.copy(status = "初始化元件…") }
            Downloader.ensureInit(this)
            val request = Downloader.buildRequest(opts, workDir)
            YoutubeDL.getInstance().execute(request, Downloader.PROCESS_ID, false) { progress, eta, line ->
                onProgress(progress, eta, line)
            }
            val files = workDir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                .orEmpty()
            if (files.isEmpty()) throw IllegalStateException("找不到下載完成的檔案")
            Downloader.update { it.copy(status = "儲存到「下載」資料夾…", progress = 100f) }
            saved = Downloader.publish(this, files, opts.format)
            finalMsg = "✅ 完成！已存到 下載/YTDownloader（${saved.size} 個檔案）"
        } catch (e: YoutubeDL.CanceledException) {
            finalMsg = "已取消下載"
        } catch (e: Exception) {
            val detail = e.message?.lineSequence()?.lastOrNull { it.contains("ERROR") } ?: e.message
            finalMsg = "❌ 下載失敗：$detail\n（可先按「更新 yt-dlp」後再試一次）"
        } finally {
            workDir.deleteRecursively()
        }

        Downloader.update {
            it.copy(running = false, progress = -1f, etaSeconds = -1, status = finalMsg, savedFiles = saved)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notifySafely(DONE_NOTIF_ID, buildDoneNotification(finalMsg))
        wakeLock?.takeIf { it.isHeld }?.release()
        stopSelf()
    }

    private fun onProgress(progress: Float, eta: Long, line: String) {
        val text = when {
            line.contains("[ExtractAudio]") -> "轉換成 MP3 中…"
            line.contains("[Merger]") || line.contains("[VideoRemuxer]") -> "合併影音中…"
            progress >= 0 -> "下載中 ${"%.1f".format(progress)}%"
            else -> Downloader.state.value.status
        }
        Downloader.update { it.copy(progress = progress, etaSeconds = eta, status = text) }
        val now = System.currentTimeMillis()
        if (now - lastNotify > 1000) {
            lastNotify = now
            notifySafely(NOTIF_ID, buildNotification(text, progress))
        }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNotification(text: String, progress: Float): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .setProgress(100, progress.coerceAtLeast(0f).toInt(), progress < 0)
            .addAction(0, "取消", cancel)
            .build()
    }

    private fun buildDoneNotification(text: String): Notification =
        NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .build()

    private fun notifySafely(id: Int, n: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(id, n)
        } catch (_: SecurityException) {
            // 使用者未授予通知權限，忽略
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 1
        private const val DONE_NOTIF_ID = 2
        const val ACTION_CANCEL = "cancel"
        const val EXTRA_URL = "url"
        const val EXTRA_FORMAT = "format"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_PLAYLIST = "playlist"
    }
}
