package tw.callrecorder

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 錄音資料夾：
 * - 依日期分組；可依來源篩選、搜尋號碼或人名
 * - 點一下播放，底部播放列有可拖曳的進度條
 * - 選取模式：全選／批次刪除、複製到資料夾、分享、備份到 Google 雲端硬碟
 */
class RecordingsActivity : AppCompatActivity() {

    private lateinit var list: LinearLayout
    private lateinit var summary: TextView
    private lateinit var actions: LinearLayout
    private lateinit var search: EditText

    private var filter: CallSource? = null
    private var all: List<Recording> = emptyList()
    private var shown: List<Recording> = emptyList()
    private var selecting = false
    private val selected = linkedSetOf<Uri>()
    private var pendingCopy: List<Recording> = emptyList()

    // 播放器
    private var player: MediaPlayer? = null
    private var playing: Recording? = null
    private lateinit var playerBar: LinearLayout
    private lateinit var playerTitle: TextView
    private lateinit var playerButton: Button
    private lateinit var seek: SeekBar
    private lateinit var timeText: TextView
    private var userSeeking = false
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            player?.let { p ->
                if (!userSeeking) seek.progress = p.currentPosition
                timeText.text = "${fmt(p.currentPosition)} / ${fmt(p.duration)}"
            }
            ticker.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "錄音資料夾"
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 16, 32, 0) }

        // ── 篩選列 ──
        val filters = listOf<CallSource?>(null) + CallSource.entries
        root.addView(Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, filters.map { it?.label ?: "全部來源" })
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { filter = filters[pos]; applyFilter() }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        })
        search = EditText(this).apply {
            hint = "🔍 搜尋號碼或人名"
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = applyFilter()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        root.addView(search)
        summary = TextView(this).apply { setPadding(0, 8, 0, 4) }
        root.addView(summary)
        actions = LinearLayout(this)
        root.addView(HorizontalScrollView(this).apply { addView(actions) })

        // ── 清單 ──
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))

        // ── 播放列 ──
        playerBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 12, 0, 16)
            visibility = View.GONE
        }
        playerTitle = TextView(this).apply { setTypeface(typeface, Typeface.BOLD) }
        playerButton = Button(this).apply { text = "⏸"; setOnClickListener { pauseResume() } }
        timeText = TextView(this).apply { text = "00:00 / 00:00"; setPadding(8, 0, 0, 0) }
        seek = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) {
                    if (fromUser) timeText.text = "${fmt(v)} / ${fmt(player?.duration ?: 0)}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { userSeeking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) { userSeeking = false; player?.seekTo(sb!!.progress) }
            })
        }
        playerBar.addView(playerTitle)
        playerBar.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(playerButton)
            addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
            addView(timeText)
        })
        root.addView(playerBar)
        setContentView(root)
    }

    override fun onResume() { super.onResume(); reload() }

    private fun reload() {
        all = try { Recordings.list(this) } catch (e: Exception) {
            EventLog.add(this, "讀取錄音清單失敗", e); emptyList()
        }
        selected.retainAll(all.map { it.uri }.toSet())
        applyFilter()
    }

    private fun applyFilter() {
        val q = search.text.toString().trim().replace(" ", "")
        shown = all.filter { r ->
            (filter == null || r.source == filter) &&
                (q.isEmpty() || (r.peer ?: "").replace("_", "").contains(q, ignoreCase = true))
        }
        render()
    }

    // ───────────────────────── 畫面 ─────────────────────────

    private fun render() {
        renderActions()
        list.removeAllViews()
        summary.text = if (selecting) "已選取 ${selected.size} / ${shown.size} 個"
            else "共 ${shown.size} 個錄音｜點一下播放，長按更多功能"
        if (shown.isEmpty()) { list.addView(TextView(this).apply { text = "（沒有錄音）"; setPadding(0, 32, 0, 0) }); return }

        val dayFmt = SimpleDateFormat("yyyy/MM/dd（E）", Locale.TAIWAN)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.TAIWAN)
        shown.groupBy { dayFmt.format(Date(it.dateTaken)) }.forEach { (day, items) ->
            list.addView(TextView(this).apply {
                text = "$day　${items.size} 個"
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 28, 0, 8)
            })
            items.forEach { r -> list.addView(row(r, timeFmt)) }
        }
    }

    private fun renderActions() {
        actions.removeAllViews()
        fun btn(label: String, onClick: () -> Unit) = actions.addView(Button(this).apply {
            text = label; isAllCaps = false; setOnClickListener { onClick() }
        })
        if (!selecting) {
            btn("☑ 選取") { selecting = true; render() }
            btn("☁ 備份未備份的") {
                val todo = shown.filterNot { Backup.isBackedUp(this, it.name) }
                if (todo.isEmpty()) toast("目前清單都已備份過") else backupToDrive(todo)
            }
            btn("📂 檔案管理員") { openInFileManager(this) }
        } else {
            val picked = shown.filter { it.uri in selected }
            btn(if (selected.size == shown.size) "取消全選" else "全選") {
                if (selected.size == shown.size) selected.clear() else selected.addAll(shown.map { it.uri }); render()
            }
            btn("🗑 刪除") { if (picked.isEmpty()) toast("請先選取") else confirmDelete(picked) }
            btn("📋 複製到…") { if (picked.isEmpty()) toast("請先選取") else pickCopyFolder(picked) }
            btn("📤 分享") { if (picked.isEmpty()) toast("請先選取") else Backup.share(this, picked, toDrive = false) }
            btn("☁ 雲端硬碟") { if (picked.isEmpty()) toast("請先選取") else backupToDrive(picked) }
            btn("✕ 完成") { selecting = false; selected.clear(); render() }
        }
    }

    private fun row(r: Recording, timeFmt: SimpleDateFormat): View {
        val isPlaying = playing?.uri == r.uri
        val cloud = if (Backup.isBackedUp(this, r.name)) "　☁" else ""
        val title = listOfNotNull(r.source?.label ?: "其他", r.peer?.replace('_', ' ')).joinToString("・")
        val detail = "${timeFmt.format(Date(r.dateTaken))}　${DateUtils.formatElapsedTime(r.durationMs / 1000)}　${r.size / 1024} KB$cloud"
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 14, 8, 14)
            if (isPlaying) setBackgroundColor(0x223F51B5)
            if (selecting) {
                addView(CheckBox(context).apply {
                    isChecked = r.uri in selected
                    isClickable = false
                })
            } else {
                addView(TextView(context).apply { text = if (isPlaying) "🔊" else "▶"; textSize = 18f; setPadding(0, 0, 24, 0) })
            }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply { text = title; textSize = 16f })
                addView(TextView(context).apply { text = detail; textSize = 12f; alpha = 0.7f })
            })
            setOnClickListener {
                if (selecting) { if (!selected.remove(r.uri)) selected.add(r.uri); render() } else play(r)
            }
            setOnLongClickListener { menu(r); true }
        }
    }

    // ───────────────────────── 播放 ─────────────────────────

    private fun play(r: Recording) {
        stopPlayer()
        try {
            player = MediaPlayer().apply {
                setDataSource(this@RecordingsActivity, r.uri)
                prepare()
                start()
                setOnCompletionListener { playerButton.text = "▶"; seek.progress = seek.max }
            }
            playing = r
            seek.max = player!!.duration
            seek.progress = 0
            playerTitle.text = listOfNotNull(r.source?.label, r.peer?.replace('_', ' ')).joinToString("・") + "　" +
                SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN).format(Date(r.dateTaken))
            playerButton.text = "⏸"
            playerBar.visibility = View.VISIBLE
            ticker.removeCallbacks(tick); ticker.post(tick)
        } catch (e: Exception) {
            EventLog.add(this, "無法播放 ${r.name}", e)
            toast("無法播放此檔案")
        }
        render()
    }

    private fun pauseResume() {
        val p = player ?: return
        if (p.isPlaying) { p.pause(); playerButton.text = "▶" }
        else { if (p.currentPosition >= p.duration - 100) p.seekTo(0); p.start(); playerButton.text = "⏸" }
    }

    private fun stopPlayer() {
        ticker.removeCallbacks(tick)
        player?.release(); player = null; playing = null
    }

    // ───────────────────────── 長按選單 ─────────────────────────

    private fun menu(r: Recording) {
        val who = r.peer?.replace('_', ' ')
        val items = mutableListOf("選取", "分享", "備份到雲端硬碟", "刪除")
        if (who != null) items.add(1, "只看「$who」的錄音")
        AlertDialog.Builder(this)
            .setTitle(listOfNotNull(r.source?.label, who).joinToString("・"))
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "選取" -> { selecting = true; selected.add(r.uri); render() }
                    "分享" -> Backup.share(this, listOf(r), toDrive = false)
                    "備份到雲端硬碟" -> backupToDrive(listOf(r))
                    "刪除" -> confirmDelete(listOf(r))
                    else -> {
                        // 以號碼優先篩選（同一人不同名稱也找得到），沒有號碼就用名稱
                        val key = r.peer!!.split('_').lastOrNull { it.any(Char::isDigit) } ?: r.peer!!
                        search.setText(key)
                        selecting = true
                        applyFilter()
                        selected.clear(); selected.addAll(shown.map { it.uri }); render()
                        toast("已篩選並選取 ${shown.size} 個，可直接批次刪除、複製或分享")
                    }
                }
            }.show()
    }

    // ───────────────────────── 批次操作 ─────────────────────────

    private fun backupToDrive(items: List<Recording>) {
        if (!Backup.isDriveInstalled(this)) {
            AlertDialog.Builder(this).setMessage("找不到 Google 雲端硬碟 App。要改用其他方式分享嗎？")
                .setPositiveButton("分享") { _, _ -> Backup.share(this, items, toDrive = false) }
                .setNegativeButton("取消", null).show()
            return
        }
        Backup.share(this, items, toDrive = true)
        toast("已交給雲端硬碟，請在下一個畫面選擇帳號與資料夾後按「上傳」")
    }

    private fun pickCopyFolder(items: List<Recording>) {
        pendingCopy = items
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_COPY)
    }

    private fun confirmDelete(items: List<Recording>) {
        AlertDialog.Builder(this).setMessage("確定刪除 ${items.size} 個錄音？刪除後無法復原。")
            .setPositiveButton("刪除") { _, _ -> delete(items) }
            .setNegativeButton("取消", null).show()
    }

    private fun delete(items: List<Recording>) {
        if (items.any { it.uri == playing?.uri }) { stopPlayer(); playerBar.visibility = View.GONE }
        val failed = items.filter { r ->
            try { contentResolver.delete(r.uri, null, null); false } catch (_: SecurityException) { true }
        }
        if (failed.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
            // 重新安裝 App 前錄的檔案不屬於本 App，需系統再確認一次（一次確認全部）
            @Suppress("DEPRECATION")
            startIntentSenderForResult(
                MediaStore.createDeleteRequest(contentResolver, failed.map { it.uri }).intentSender,
                REQ_DELETE, null, 0, 0, 0,
            )
        } else if (failed.isNotEmpty()) {
            toast("有 ${failed.size} 個檔案無法刪除")
        }
        selected.removeAll(items.map { it.uri }.toSet())
        reload()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_DELETE -> reload()
            REQ_COPY -> {
                val tree = data?.data
                if (resultCode != Activity.RESULT_OK || tree == null) return
                val items = pendingCopy
                toast("複製 ${items.size} 個檔案中…")
                Thread {
                    val ok = Backup.copyToTree(this, tree, items)
                    runOnUiThread { toast("已複製 $ok / ${items.size} 個到 ${Backup.describe(tree)}") }
                }.start()
            }
        }
    }

    override fun onDestroy() { stopPlayer(); super.onDestroy() }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    private fun fmt(ms: Int) = DateUtils.formatElapsedTime(ms / 1000L)

    companion object {
        private const val REQ_DELETE = 42
        private const val REQ_COPY = 43

        /** 嘗試直接在系統「檔案」App 開啟錄音資料夾；不支援時提示路徑。 */
        fun openInFileManager(activity: Activity) {
            val docId = "primary:" + Recordings.relativePath.trimEnd('/')
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
            val attempts = listOf(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR),
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri),
            )
            for (i in attempts) {
                try { activity.startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); return } catch (_: Exception) { }
            }
            Toast.makeText(activity, "請在檔案管理員開啟：內部儲存空間/${Recordings.relativePath}", Toast.LENGTH_LONG).show()
        }
    }
}
