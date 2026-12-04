package tw.callrecorder

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaScannerConnection
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 一筆錄音（存在 MediaStore 公開資料夾）。 */
data class Recording(
    val uri: Uri,
    val name: String,
    val size: Long,
    val durationMs: Long,
    val dateTaken: Long,
) {
    /** 檔名格式：yyyyMMdd_HHmmss_來源_對象.m4a */
    private val parts get() = name.removeSuffix(".m4a").split("_", limit = 4)
    val source: CallSource? get() = parts.getOrNull(2)?.let { p -> CallSource.entries.firstOrNull { it.name == p } }
    val peer: String? get() = parts.getOrNull(3)
}

/**
 * 錄音檔管理。錄音中先寫到 App 內部暫存區，結束後才移到公開資料夾，清單不會出現錄到一半的檔案。
 *
 * 存放位置：
 * - 已允許「管理所有檔案」：內部儲存空間/古文選/（直接寫檔，再請系統媒體庫掃描）
 * - 未允許：Recordings/古文選/（Android 10–11 為 Music/古文選/），透過 MediaStore 寫入
 * 清單同時讀取上述位置與舊版的「通話錄音」資料夾。
 */
object Recordings {
    const val FOLDER = "古文選"
    private const val OLD_FOLDER = "通話錄音"

    private val baseDir get() = if (Build.VERSION.SDK_INT >= 31) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC
    private val rootPath get() = "$FOLDER/"
    private val mediaPath get() = "$baseDir/$FOLDER/"
    private val oldMediaPaths get() = listOf("$baseDir/$OLD_FOLDER/")
    private val allPaths get() = (listOf(rootPath, mediaPath) + oldMediaPaths).distinct()

    /** 「內部儲存空間/古文選」 */
    val rootDir: File get() = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** 是否已允許「管理所有檔案」（Android 11+）。 */
    fun hasAllFilesAccess() = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    /** 新錄音存放的相對路徑。 */
    val relativePath: String get() = if (hasAllFilesAccess()) rootPath else mediaPath

    private val collection: Uri get() = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** 錄音中的暫存目錄（App 內部）。 */
    fun tempDir(ctx: Context): File = File(ctx.filesDir, "recording").apply { mkdirs() }

    /** 舊版存放位置（v0.3.x 以前）。 */
    private fun legacyDir(ctx: Context): File? = ctx.getExternalFilesDir(null)?.let { File(it, "Recordings") }

    /** 把錄好的檔案移到公開資料夾，成功後刪除暫存檔。 */
    fun publish(ctx: Context, file: File): Uri? {
        if (!file.exists() || file.length() == 0L) { file.delete(); return null }
        return if (hasAllFilesAccess()) publishToRoot(ctx, file) else publishToMediaStore(ctx, file)
    }

    private fun publishToRoot(ctx: Context, file: File): Uri? = try {
        rootDir.mkdirs()
        val dest = uniqueFile(rootDir, file.name)
        file.copyTo(dest)
        dest.setLastModified(file.lastModified())
        file.delete()
        scan(ctx, listOf(dest.absolutePath))
    } catch (e: Exception) {
        EventLog.add(ctx, "無法存到 ${rootDir.path}，改存 $mediaPath", e)
        publishToMediaStore(ctx, file)
    }

    private fun publishToMediaStore(ctx: Context, file: File): Uri? {
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, mediaPath)
            put(MediaStore.MediaColumns.DATE_TAKEN, file.lastModified())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(collection, values) ?: return null
        return try {
            cr.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            file.delete()
            uri
        } catch (e: Exception) {
            EventLog.add(ctx, "無法存到公開資料夾，檔案保留在暫存區：${file.name}", e)
            cr.delete(uri, null, null)
            null
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        var i = 1
        while (f.exists()) f = File(dir, name.removeSuffix(".m4a") + "_$i.m4a").also { i++ }
        return f
    }

    /** 請系統媒體庫掃描檔案（新增、搬移或刪除後），回傳最後一個檔案的 Uri。 */
    private fun scan(ctx: Context, paths: List<String>): Uri? {
        if (paths.isEmpty()) return null
        val latch = CountDownLatch(paths.size)
        var last: Uri? = null
        MediaScannerConnection.scanFile(ctx, paths.toTypedArray(), null) { _, uri -> if (uri != null) last = uri; latch.countDown() }
        latch.await(20, TimeUnit.SECONDS)
        return last
    }

    /** 啟動時：搬移舊版檔案，以及上次未完成（例如當機）的暫存檔。 */
    fun migrate(ctx: Context) {
        val leftovers = (legacyDir(ctx)?.listFiles()?.toList().orEmpty() + tempDir(ctx).listFiles()?.toList().orEmpty())
            .filter { it.extension == "m4a" && !RecorderController.isWriting(it) }
        if (leftovers.isEmpty()) return
        Thread {
            val moved = leftovers.count { publish(ctx, it) != null }
            EventLog.add(ctx, "已把 $moved 個錄音檔搬到 $relativePath")
        }.start()
    }

    /**
     * 已允許「管理所有檔案」時：把 Recordings/古文選、Recordings/通話錄音 的錄音
     * 直接搬到「內部儲存空間/古文選」（不需逐一確認）。回傳搬移數量。
     */
    fun moveAllToRoot(ctx: Context): Int {
        if (!hasAllFilesAccess()) return 0
        val ext = Environment.getExternalStorageDirectory()
        val changed = mutableListOf<String>()
        var moved = 0
        rootDir.mkdirs()
        for (path in listOf(mediaPath) + oldMediaPaths) {
            val dir = File(ext, path)
            dir.listFiles { f -> f.extension == "m4a" }?.forEach { f ->
                val dest = uniqueFile(rootDir, f.name)
                val ok = f.renameTo(dest) || runCatching { f.copyTo(dest); dest.setLastModified(f.lastModified()); f.delete() }.getOrDefault(false)
                if (ok) { moved++; changed += f.absolutePath; changed += dest.absolutePath }
            }
            if (dir.listFiles()?.isEmpty() == true) dir.delete()
        }
        scan(ctx, changed)
        return moved
    }

    fun list(ctx: Context): List<Recording> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED,
        )
        val out = mutableListOf<Recording>()
        val paths = allPaths
        ctx.contentResolver.query(
            collection, projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN (${paths.joinToString(",") { "?" }})",
            paths.toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)
                // 以檔名開頭的錄音時間為準（搬移後系統的新增時間會變）
                val taken = timeFromName(name) ?: c.getLong(4).takeIf { it > 0 } ?: (c.getLong(5) * 1000)
                out += Recording(ContentUris.withAppendedId(collection, c.getLong(0)), name, c.getLong(2), c.getLong(3), taken)
            }
        }
        return out.sortedByDescending { it.name } // 檔名以時間開頭，排序最準
    }

    private val nameTimeFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN)
    private fun timeFromName(name: String): Long? =
        runCatching { synchronized(nameTimeFmt) { nameTimeFmt.parse(name.take(15))?.time } }.getOrNull()

    /** 舊資料夾（通話錄音）裡的錄音；未允許「管理所有檔案」時用 MediaStore 搬到 Recordings/古文選。 */
    fun listInOldFolders(ctx: Context): List<Uri> {
        val out = mutableListOf<Uri>()
        val paths = oldMediaPaths
        ctx.contentResolver.query(
            collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} IN (${paths.joinToString(",") { "?" }})", paths.toTypedArray(), null,
        )?.use { c -> while (c.moveToNext()) out += ContentUris.withAppendedId(collection, c.getLong(0)) }
        return out
    }

    /** 把一個錄音搬到 Recordings/古文選；不屬於本 App 的舊檔會丟 SecurityException（需使用者同意）。 */
    fun moveToCurrentFolder(ctx: Context, uri: Uri) {
        ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.RELATIVE_PATH, mediaPath) }, null, null)
    }

    /** 若使用者在檔案管理員手動建立／改名了資料夾，重新掃描讓系統媒體庫認得裡面的檔案。 */
    fun rescanFolder(ctx: Context) {
        val ext = Environment.getExternalStorageDirectory()
        val files = listOf(rootDir, File(ext, mediaPath))
            .flatMap { d -> d.listFiles { f -> f.extension == "m4a" }?.toList().orEmpty() }
            .map { it.absolutePath }
        if (files.isNotEmpty()) MediaScannerConnection.scanFile(ctx, files.toTypedArray(), null, null)
    }

    fun count(ctx: Context) = try { list(ctx).size } catch (_: Exception) { 0 }
}

/** 錄音設定分「電話」與「VoIP」兩組，與 Cube ACR 的錄製設定對應。 */
enum class Group(val label: String) { PHONE("電話"), VOIP("VoIP") }

val CallSource.group get() = if (this == CallSource.PHONE) Group.PHONE else Group.VOIP

object Settings {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    // 各來源是否自動錄音
    fun isEnabled(ctx: Context, s: CallSource) = prefs(ctx).getBoolean(s.name, true)
    fun setEnabled(ctx: Context, s: CallSource, on: Boolean) = prefs(ctx).edit().putBoolean(s.name, on).apply()

    // 錄音音源（預設 Voice recognition）
    fun audioSource(ctx: Context, g: Group) =
        prefs(ctx).getInt("src_${g.name}", MediaRecorder.AudioSource.VOICE_RECOGNITION)
    fun setAudioSource(ctx: Context, g: Group, v: Int) = prefs(ctx).edit().putInt("src_${g.name}", v).apply()

    // 清晰度提高（軟體增益 0–24 dB，預設 12 dB ≈ 4 倍）
    const val MAX_GAIN_DB = 24
    fun gainDb(ctx: Context, g: Group) = prefs(ctx).getInt("gain_${g.name}", 12)
    fun setGainDb(ctx: Context, g: Group, v: Int) = prefs(ctx).edit().putInt("gain_${g.name}", v).apply()

    // 強制通信模式（僅電話）
    fun forceCommMode(ctx: Context) = prefs(ctx).getBoolean("force_comm", true)
    fun setForceCommMode(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("force_comm", on).apply()

    // 電話自動錄製延遲（毫秒，預設 4 秒）
    const val MAX_DELAY_S = 10
    fun phoneDelayMs(ctx: Context) = prefs(ctx).getLong("phone_delay", 4_000L)
    fun setPhoneDelayMs(ctx: Context, v: Long) = prefs(ctx).edit().putLong("phone_delay", v).apply()
}
