package com.example.ytdownloader

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

enum class Format { MP4, MP3 }

data class DownloadOptions(
    val url: String,
    val format: Format,
    /** MP4：最大畫質高度（0 = 最佳）；MP3：位元率 kbps */
    val quality: Int,
    val playlist: Boolean,
)

data class UiState(
    val ready: Boolean = false,
    val running: Boolean = false,
    val progress: Float = -1f,
    val etaSeconds: Long = -1,
    val status: String = "",
    val savedFiles: List<String> = emptyList(),
)

object Downloader {
    const val PROCESS_ID = "yt-download"
    private const val SUB_DIR = "YTDownloader"

    private val _state = MutableStateFlow(UiState(status = "正在初始化元件…"))
    val state: StateFlow<UiState> = _state

    @Volatile private var initialized = false

    fun update(block: (UiState) -> UiState) {
        _state.value = block(_state.value)
    }

    @Synchronized
    fun ensureInit(context: Context) {
        if (initialized) return
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            initialized = true
            val ver = YoutubeDL.getInstance().versionName(context) ?: "?"
            update { it.copy(ready = true, status = "就緒（yt-dlp $ver）") }
        } catch (e: Exception) {
            update { it.copy(ready = false, status = "初始化失敗：${e.message}") }
            throw e
        }
    }

    /** 更新內建的 yt-dlp（YouTube 常改版，下載失敗時先更新通常就能解決） */
    fun updateYtDlp(context: Context): String {
        ensureInit(context)
        val status = YoutubeDL.getInstance().updateYoutubeDL(
            context.applicationContext, YoutubeDL.UpdateChannel.STABLE
        )
        val ver = YoutubeDL.getInstance().versionName(context) ?: "?"
        return when (status) {
            YoutubeDL.UpdateStatus.DONE -> "已更新 yt-dlp 至 $ver"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp 已是最新版（$ver）"
            else -> "更新結果：$status"
        }
    }

    fun buildRequest(opts: DownloadOptions, outDir: File): YoutubeDLRequest {
        val req = YoutubeDLRequest(opts.url)
        req.addOption("-o", File(outDir, "%(title).150B [%(id)s].%(ext)s").absolutePath)
        req.addOption(if (opts.playlist) "--yes-playlist" else "--no-playlist")
        req.addOption("--no-mtime")
        req.addOption("--embed-metadata")
        when (opts.format) {
            Format.MP3 -> {
                req.addOption("-f", "bestaudio/best")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", "${opts.quality}K")
            }
            Format.MP4 -> {
                val h = if (opts.quality > 0) "[height<=${opts.quality}]" else ""
                // 優先選 H.264(avc1)+AAC，手機相容性最好；沒有的話再退而求其次
                req.addOption(
                    "-f",
                    "bv*${h}[vcodec^=avc1]+ba[ext=m4a]/bv*${h}[ext=mp4]+ba[ext=m4a]/bv*${h}+ba/b${h}/b"
                )
                req.addOption("--merge-output-format", "mp4")
                req.addOption("--remux-video", "mp4")
            }
        }
        return req
    }

    /** 把下載好的檔案搬到公開的「下載/YTDownloader」資料夾，回傳檔名清單 */
    fun publish(context: Context, files: List<File>, format: Format): List<String> {
        val saved = mutableListOf<String>()
        for (f in files) {
            val mime = when (f.extension.lowercase()) {
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "mp4" -> "video/mp4"
                "webm" -> if (format == Format.MP3) "audio/webm" else "video/webm"
                else -> "application/octet-stream"
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/" + SUB_DIR
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("無法建立檔案：${f.name}")
                resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    SUB_DIR
                )
                dir.mkdirs()
                f.copyTo(File(dir, f.name), overwrite = true)
            }
            f.delete()
            saved += f.name
        }
        return saved
    }

    fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return Regex("""https?://\S+""").find(text)?.value ?: text.trim().takeIf { it.isNotEmpty() }
    }
}
