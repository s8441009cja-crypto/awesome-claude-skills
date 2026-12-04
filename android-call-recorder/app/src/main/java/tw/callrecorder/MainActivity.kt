package tw.callrecorder

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as SysSettings
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat

/** 簡易主畫面：權限設定精靈＋來源開關＋錄音清單（播放／分享／刪除）。 */
class MainActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 40, 40, 40) }
        setContentView(ScrollView(this).apply { addView(root) })
        requestRuntimePermissions()
        Recordings.migrate(this)
    }

    override fun onResume() {
        super.onResume()
        CallAccessibilityService.instance?.ensureListening()
        if (isAccessibilityOn()) AccessibilityHealer.checkSoon(this, 1_500)
        if (isNotificationListenerOn()) NotificationListenerHealer.checkSoon(this, 1_500)
        migrateFolder()
        render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        CallAccessibilityService.instance?.ensureListening()
        render()
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
        )
        if (Build.VERSION.SDK_INT >= 33) {
            perms += Manifest.permission.POST_NOTIFICATIONS
            perms += Manifest.permission.READ_MEDIA_AUDIO
        } else {
            perms += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        requestPermissions(perms.toTypedArray(), 1)
    }

    private fun render() {
        root.removeAllViews()
        header("1. 必要設定")
        step("無障礙服務（通話中同時收音／偵測電話）", isAccessibilityOn()) {
            startActivity(Intent(SysSettings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        step("通知存取（偵測 LINE / Messenger / Telegram 通話）", isNotificationListenerOn()) {
            startActivity(Intent(SysSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        step("略過電池最佳化（避免背景被殺）", isIgnoringBattery()) {
            startActivity(Intent(SysSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            step("管理所有檔案（錄音存到 內部儲存空間/${Recordings.FOLDER}）", Recordings.hasAllFilesAccess()) {
                try {
                    startActivity(Intent(SysSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    startActivity(Intent(SysSettings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        }
        text("提示：不開擴音時，若對方聲音太小，請調高「清晰度提高」或換音源。")

        header("2. 自動錄音來源")
        CallSource.entries.forEach { s ->
            root.addView(Switch(this).apply {
                text = s.label
                isChecked = Settings.isEnabled(this@MainActivity, s)
                setOnCheckedChangeListener { _, on -> Settings.setEnabled(this@MainActivity, s, on) }
            })
        }

        header("3. 錄製設定")
        Group.entries.forEach { g ->
            subheader("${g.label}錄音")
            val keys = CallAudioRecorder.OPTIONS.keys.toList()
            text("${g.label}錄音音源")
            root.addView(Spinner(this).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, CallAudioRecorder.OPTIONS.values.toList())
                setSelection(keys.indexOf(Settings.audioSource(context, g)).coerceAtLeast(0))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) =
                        Settings.setAudioSource(context, g, keys[pos])
                    override fun onNothingSelected(p: AdapterView<*>?) = Unit
                }
            })
            slider("${g.label}清晰度提高（軟體增益）", Settings.MAX_GAIN_DB, Settings.gainDb(this, g), { "+$it dB" }) {
                Settings.setGainDb(this, g, it)
            }
            if (g == Group.PHONE) {
                root.addView(Switch(this).apply {
                    text = "強制通信模式（若對方聲音變小請關閉）"
                    isChecked = Settings.forceCommMode(context)
                    setOnCheckedChangeListener { _, on -> Settings.setForceCommMode(context, on) }
                })
                slider("電話自動錄製延遲", Settings.MAX_DELAY_S, (Settings.phoneDelayMs(this) / 1000).toInt(), { "$it 秒" }) {
                    Settings.setPhoneDelayMs(this, it * 1000L)
                }
            }
        }

        header("4. 錄音檔")
        root.addView(Button(this).apply {
            text = if (RecorderController.isRecording) "停止錄音" else "測試錄音 5 秒（確認麥克風可用）"
            setOnClickListener {
                if (RecorderController.isRecording) RecorderController.stop(context)
                else {
                    RecorderController.start(context, CallSource.PHONE, "測試", delayOverrideMs = 0)
                    root.postDelayed({ RecorderController.stop(context); render() }, 5_000)
                }
                render()
            }
        })
        text("錄音檔：共 ${Recordings.count(this)} 個（內部儲存空間/${Recordings.relativePath}）")
        root.addView(LinearLayout(this).apply {
            addView(Button(context).apply {
                text = "開啟錄音資料夾"
                setOnClickListener { startActivity(Intent(context, RecordingsActivity::class.java)) }
            })
            addView(Button(context).apply {
                text = "在檔案管理員中開啟"
                setOnClickListener { RecordingsActivity.openInFileManager(this@MainActivity) }
            })
        })

        header("5. 備份")
        val folder = Backup.autoFolder(this)
        text(if (folder != null) "自動備份資料夾：${Backup.describe(folder)}\n每次錄完會自動複製一份到這裡。"
             else "自動備份：未設定。指定資料夾後，每次錄完會自動複製一份。")
        root.addView(LinearLayout(this).apply {
            addView(Button(context).apply {
                text = if (folder == null) "設定自動備份資料夾" else "更換資料夾"
                setOnClickListener {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_AUTO_BACKUP)
                }
            })
            if (folder != null) addView(Button(context).apply {
                text = "停用"
                setOnClickListener { Backup.setAutoFolder(context, null); render() }
            })
        })
        text("備份到 Google 雲端硬碟：到「開啟錄音資料夾」按「☁ 備份未備份的」，或選取後按「☁ 雲端硬碟」。")

        header("6. 診斷記錄")
        text("版本：${packageManager.getPackageInfo(packageName, 0).versionName}")
        text(if (isAccessibilityOn()) "無障礙服務：${if (CallAccessibilityService.instance != null) "執行中" else "已開啟但未執行（請關閉再重新開啟）"}" else "無障礙服務：未開啟")
        text(if (isNotificationListenerOn()) "通知存取：${if (VoipCallListenerService.connected) "已連線" else "已開啟但未連線（正在自動重新連線）"}" else "通知存取：未開啟")
        text(if (AccessibilityHealer.canSelfHeal(this)) "自動修復：✅ 已啟用（服務停止時會自動重新開啟）"
             else "自動修復：未啟用。手機接電腦後執行一次：\n${AccessibilityHealer.ADB_GRANT_CMD}")
        root.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "重新整理"; setOnClickListener { render() } })
            addView(Button(context).apply { text = "複製"; setOnClickListener {
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("log", EventLog.read(context)))
            } })
            addView(Button(context).apply { text = "清除"; setOnClickListener { EventLog.clear(context); render() } })
        })
        root.addView(TextView(this).apply {
            text = EventLog.read(context).lines().takeLast(60).reversed().joinToString("\n").ifBlank { "（尚無記錄）" }
            textSize = 11f
            setTextIsSelectable(true)
        })
    }

    private var pendingMove: List<android.net.Uri> = emptyList()

    @Volatile private var migrating = false
    private var askedMove = false

    /** 把舊資料夾的錄音搬到「古文選」。 */
    private fun migrateFolder() {
        if (migrating) return
        migrating = true
        Thread {
            try { workMigrate() } finally { migrating = false }
        }.start()
    }

    private fun workMigrate() {
            try { Recordings.rescanFolder(this) } catch (_: Exception) { }
            if (Recordings.hasAllFilesAccess()) {
                val n = try { Recordings.moveAllToRoot(this) } catch (e: Exception) { EventLog.add(this, "搬移錄音失敗", e); 0 }
                if (n > 0) {
                    EventLog.add(this, "已把 $n 個錄音搬到 內部儲存空間/${Recordings.FOLDER}")
                    runOnUiThread { render() }
                }
                return
            }
            val old = try { Recordings.listInOldFolders(this) } catch (_: Exception) { emptyList() }
            if (old.isEmpty()) return
            val failed = old.filter { uri ->
                try { Recordings.moveToCurrentFolder(this, uri); false } catch (_: SecurityException) { true }
                    catch (e: Exception) { EventLog.add(this, "搬移錄音失敗", e); false }
            }
            if (old.size > failed.size) EventLog.add(this, "已把 ${old.size - failed.size} 個錄音搬到 ${Recordings.relativePath}")
            if (failed.isNotEmpty() && Build.VERSION.SDK_INT >= 30 && !askedMove) runOnUiThread {
                askedMove = true
                // 舊版 App 錄的檔案需使用者同意一次才能搬
                pendingMove = failed
                @Suppress("DEPRECATION")
                startIntentSenderForResult(
                    android.provider.MediaStore.createWriteRequest(contentResolver, failed).intentSender,
                    REQ_MOVE, null, 0, 0, 0,
                )
            }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MOVE) {
            val items = pendingMove
            pendingMove = emptyList()
            if (resultCode == RESULT_OK) Thread {
                val ok = items.count { uri ->
                    try { Recordings.moveToCurrentFolder(this, uri); true } catch (e: Exception) { EventLog.add(this, "搬移錄音失敗", e); false }
                }
                EventLog.add(this, "已把 $ok 個舊錄音搬到 ${Recordings.relativePath}")
                runOnUiThread { render() }
            }.start()
            return
        }
        if (requestCode == REQ_AUTO_BACKUP && resultCode == RESULT_OK) {
            data?.data?.let {
                try {
                    Backup.setAutoFolder(this, it)
                    EventLog.add(this, "自動備份資料夾設為 ${Backup.describe(it)}")
                } catch (e: Exception) {
                    EventLog.add(this, "無法使用這個資料夾", e)
                    android.widget.Toast.makeText(this, "無法使用這個資料夾，請換一個", android.widget.Toast.LENGTH_LONG).show()
                }
            }
            render()
        }
    }

    private fun isAccessibilityOn(): Boolean {
        val enabled = SysSettings.Secure.getString(contentResolver, SysSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains(ComponentName(this, CallAccessibilityService::class.java).flattenToString())
    }

    private fun isNotificationListenerOn() =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun isIgnoringBattery() =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun header(t: String) = root.addView(TextView(this).apply { text = t; textSize = 20f; setPadding(0, 32, 0, 8) })
    private fun subheader(t: String) = root.addView(TextView(this).apply { text = t; textSize = 17f; setPadding(0, 24, 0, 4) })
    private fun slider(label: String, max: Int, value: Int, fmt: (Int) -> String, onChange: (Int) -> Unit) {
        val tv = TextView(this).apply { text = "$label：${fmt(value)}" }
        root.addView(tv)
        root.addView(SeekBar(this).apply {
            this.max = max
            progress = value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, v: Int, fromUser: Boolean) { tv.text = "$label：${fmt(v)}"; onChange(v) }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        })
    }
    private fun text(t: String) = root.addView(TextView(this).apply { text = t })
    private fun step(label: String, done: Boolean, onClick: () -> Unit) =
        root.addView(Button(this).apply {
            text = (if (done) "✅ " else "⚠️ ") + label
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { onClick() }
        })


    companion object {
        private const val REQ_AUTO_BACKUP = 51
        private const val REQ_MOVE = 52
    }
}
