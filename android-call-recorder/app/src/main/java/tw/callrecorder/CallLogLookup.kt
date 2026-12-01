package tw.callrecorder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog

/**
 * Android 12+ 監聽電話狀態時系統不再提供對方號碼，
 * 所以在通話結束後查「通話紀錄」，取得號碼與聯絡人名稱（來電、去電都適用）。
 */
object CallLogLookup {

    data class Peer(val number: String, val name: String?) {
        /** 檔名用：「名稱_號碼」或「號碼」 */
        fun label() = listOfNotNull(name?.takeIf { it.isNotBlank() }, number).joinToString("_")
    }

    /**
     * @param sinceMs 通話開始的大約時間；只採用此時間之後（含 2 分鐘緩衝）的紀錄。
     * 通話紀錄在掛斷後才寫入，所以最多重試幾次。
     */
    fun lastCall(ctx: Context, sinceMs: Long): Peer? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            EventLog.add(ctx, "缺少「通話紀錄」權限，無法取得電話號碼")
            return null
        }
        repeat(5) { attempt ->
            Thread.sleep(if (attempt == 0) 1_500 else 1_000)
            query(ctx, sinceMs - 120_000)?.let { return it }
        }
        EventLog.add(ctx, "通話紀錄中找不到這通電話，檔名不含號碼")
        return null
    }

    private fun query(ctx: Context, sinceMs: Long): Peer? = try {
        ctx.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME),
            "${CallLog.Calls.DATE} >= ?", arrayOf(sinceMs.toString()),
            "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            if (c.moveToFirst()) {
                val number = c.getString(0).orEmpty()
                Peer(number.ifBlank { "未顯示號碼" }, c.getString(1))
            } else null
        }
    } catch (e: Exception) {
        EventLog.add(ctx, "讀取通話紀錄失敗", e); null
    }
}
