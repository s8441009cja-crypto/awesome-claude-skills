package tw.callrecorder

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.DocumentsContract

/**
 * 備份與複製：
 * - copyToTree：複製到使用者用系統檔案選擇器指定的資料夾（本機、SD 卡，或支援資料夾存取的雲端 App）。
 * - sendToDrive：交給 Google 雲端硬碟 App 上傳（使用者在雲端硬碟的畫面選帳號與資料夾）。
 * - 自動備份：每次錄完自動複製到設定好的資料夾。
 * 已備份的檔名記在偏好設定，清單上以 ☁ 標示，「備份未備份的」不會重複上傳。
 */
object Backup {
    const val DRIVE_PACKAGE = "com.google.android.apps.docs"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("backup", Context.MODE_PRIVATE)

    // ── 已備份標記 ──
    fun isBackedUp(ctx: Context, name: String) = prefs(ctx).getStringSet("done", emptySet())!!.contains(name)
    fun markBackedUp(ctx: Context, names: Collection<String>) {
        val set = prefs(ctx).getStringSet("done", emptySet())!!.toMutableSet().apply { addAll(names) }
        prefs(ctx).edit().putStringSet("done", set).apply()
    }

    // ── 自動備份資料夾 ──
    fun autoFolder(ctx: Context): Uri? = prefs(ctx).getString("auto_tree", null)?.let(Uri::parse)
    fun setAutoFolder(ctx: Context, uri: Uri?) {
        uri?.let {
            ctx.contentResolver.takePersistableUriPermission(
                it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        prefs(ctx).edit().putString("auto_tree", uri?.toString()).apply()
    }

    /** 顯示用的資料夾名稱，例如「Download/通話備份」。 */
    fun describe(tree: Uri): String =
        DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifBlank { "根目錄" } +
            "（${tree.authority?.substringAfterLast('.') ?: ""}）"

    /** 背景執行：把錄音複製到資料夾。回傳成功筆數。 */
    fun copyToTree(ctx: Context, tree: Uri, items: List<Recording>): Int {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        var ok = 0
        for (r in items) {
            try {
                val dest = DocumentsContract.createDocument(ctx.contentResolver, parent, "audio/mp4", r.name) ?: continue
                ctx.contentResolver.openOutputStream(dest)!!.use { out ->
                    ctx.contentResolver.openInputStream(r.uri)!!.use { it.copyTo(out) }
                }
                ok++
            } catch (e: Exception) {
                EventLog.add(ctx, "複製 ${r.name} 失敗", e)
            }
        }
        return ok
    }

    /** 錄音存檔後呼叫：若有設定自動備份資料夾就複製一份。 */
    fun autoBackup(ctx: Context, uri: Uri, name: String) {
        val tree = autoFolder(ctx) ?: return
        val r = Recording(uri, name, 0, 0, System.currentTimeMillis())
        if (copyToTree(ctx, tree, listOf(r)) == 1) {
            markBackedUp(ctx, listOf(name))
            EventLog.add(ctx, "已自動備份到 ${describe(tree)}")
        } else {
            EventLog.add(ctx, "自動備份失敗（資料夾可能已被移除，請重新設定）")
        }
    }

    fun isDriveInstalled(ctx: Context) = try {
        ctx.packageManager.getPackageInfo(DRIVE_PACKAGE, 0); true
    } catch (_: PackageManager.NameNotFoundException) { false }

    /** 一次分享多個檔案；toDrive=true 時直接交給 Google 雲端硬碟。 */
    fun share(activity: Activity, items: List<Recording>, toDrive: Boolean) {
        if (items.isEmpty()) return
        val uris = ArrayList(items.map { it.uri })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }.apply {
            type = "audio/mp4"
            clipData = ClipData.newRawUri(null, uris[0]).also { cd -> uris.drop(1).forEach { cd.addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (toDrive) {
            intent.setPackage(DRIVE_PACKAGE)
            activity.startActivity(intent)
            markBackedUp(activity, items.map { it.name })
        } else {
            activity.startActivity(Intent.createChooser(intent, "分享 ${items.size} 個錄音"))
        }
    }
}
