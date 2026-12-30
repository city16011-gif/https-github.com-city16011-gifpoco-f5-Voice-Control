package com.city16011.deliverytracker

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 將已結束季度的完成訂單、專用圖片及季度報表上傳至使用者指定的 Google Drive 資料夾。
 * 只有雲端 ZIP 經 SHA-256 驗證成功後，呼叫端才可移除手機內該季度資料。
 */
object CloudArchiveManager {
    private const val PREFS = "cloud_archive_settings"
    private const val KEY_TREE_URI = "google_drive_tree_uri"
    private const val KEY_QUARTER_SUMMARIES = "quarter_archive_summaries"

    fun getSavedFolderUri(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun saveFolderUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TREE_URI, uri.toString())
            .apply()
    }

    fun tryBeginArchive(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val previousStart = prefs.getLong("archive_started_at_ms", 0L)
        if (previousStart > 0L && now - previousStart < 6L * 60L * 60L * 1000L) return false
        return prefs.edit().putLong("archive_started_at_ms", now).commit()
    }

    fun finishArchive(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("archive_started_at_ms")
            .apply()
    }

    /** 統一上傳成功後的刪除閘門；失敗結果絕不執行刪除回呼。 */
    fun <T> runAfterVerifiedUpload(result: Result<T>, onSuccess: (T) -> Unit): Result<T> {
        result.onSuccess(onSuccess)
        return result
    }

    /** 上傳單一純文字 ping 檔案；不讀取訂單、不刪除本機或雲端檔案、不執行還原。 */
    fun uploadConnectionPing(context: Context, folderTreeUri: Uri): Result<String> = runCatching {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN).format(Date())
        val fileName = "ping_test_$stamp.txt"
        val treeDocumentId = DocumentsContract.getTreeDocumentId(folderTreeUri)
        val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(folderTreeUri, treeDocumentId)
        val createdUri = DocumentsContract.createDocument(
            context.contentResolver,
            parentDocumentUri,
            "text/plain",
            fileName
        ) ?: throw IllegalStateException("Google Drive 無法建立 ping 測試檔")
        val payload = "外送助手 Google Drive connection test\n$stamp\n".toByteArray(Charsets.UTF_8)
        context.contentResolver.openOutputStream(createdUri, "w")?.use { it.write(payload) }
            ?: throw IllegalStateException("無法寫入 Google Drive 測試檔")
        val uploaded = context.contentResolver.openInputStream(createdUri)?.use { it.readBytes() }
            ?: throw IllegalStateException("無法讀取 Google Drive 測試檔")
        check(payload.contentEquals(uploaded)) { "Google Drive 測試檔內容驗證不一致" }
        fileName
    }

    fun uploadQuarterOrders(
        context: Context,
        folderTreeUri: Uri,
        quarter: QuarterPeriod,
        orders: List<DeliveryOrder>,
        testMode: Boolean = false,
        forceSha256MismatchForTest: Boolean = false
    ): Result<String> = runCatching {
        require(!forceSha256MismatchForTest || testMode) {
            "只有測試資料可以模擬 SHA-256 失敗"
        }
        if (testMode) {
            require(orders.all { order ->
                order.orderId.startsWith("TEST_UPLOAD_") &&
                    order.screenshotPath.startsWith(context.cacheDir.absolutePath)
            }) { "測試上傳只能使用快取目錄中的 TEST 假資料" }
        }
        val currentQuarter = QuarterCalendar.currentQuarter()
        require(quarter.startDate.isBefore(currentQuarter.startDate)) {
            "進行中的季度不可上傳或刪除"
        }
        require(orders.isNotEmpty()) { "這個季度沒有需要歸檔的完成訂單" }
        require(orders.all { order ->
            val timestamp = order.deliveredAtMs.takeIf { it > 0L } ?: order.createdAtMs
            order.isCompleted && !order.isCancelled &&
                QuarterCalendar.forTimestamp(timestamp).id == quarter.id
        }) {
            "待歸檔資料包含非本季度或非完成訂單，已停止上傳"
        }

        val summary = buildQuarterSummary(quarter, orders)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val allSummaries = if (testMode) JSONObject() else
            JSONObject(prefs.getString(KEY_QUARTER_SUMMARIES, "{}") ?: "{}")
        if (!testMode) allSummaries.put(quarter.id, summary)
        val yearSummaries = JSONArray()
        val keys = allSummaries.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.startsWith(quarter.year.toString() + "_Q")) {
                yearSummaries.put(JSONObject(allSummaries.getJSONObject(key).toString()))
            }
        }
        val annualHtml = if (quarter.quarter == 4) {
            buildAnnualReportHtml(quarter.year, yearSummaries)
        } else {
            null
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN).format(Date())
        val zipName = if (testMode) {
            "外送助手_測試資料_${quarter.year}_Q${quarter.quarter}_$stamp.zip"
        } else {
            "外送助手_${quarter.year}_Q${quarter.quarter}_季度資料_$stamp.zip"
        }
        val zipFile = File(context.cacheDir, "quarter_archive_$stamp.zip")
        var remoteUri: Uri? = null
        var annualRemoteUri: Uri? = null
        try {
            createQuarterArchiveZip(zipFile, quarter, orders, summary, annualHtml, yearSummaries)

            val treeDocumentId = DocumentsContract.getTreeDocumentId(folderTreeUri)
            val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(folderTreeUri, treeDocumentId)
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocumentUri,
                "application/zip",
                zipName
            ) ?: throw IllegalStateException("Google Drive 無法建立季度檔案")
            remoteUri = createdUri

            val localDigest = sha256(zipFile.inputStream())
            context.contentResolver.openOutputStream(createdUri, "w")?.use { output ->
                zipFile.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IllegalStateException("無法寫入 Google Drive 檔案")

            val remoteDigest = context.contentResolver.openInputStream(createdUri)?.use { sha256(it) }
                ?: throw IllegalStateException("無法重新讀取雲端檔案，手機資料保留")
            val digestToCompare = if (forceSha256MismatchForTest) {
                remoteDigest.copyOf().apply {
                    this[0] = (this[0].toInt() xor 1).toByte()
                }
            } else {
                remoteDigest
            }
            if (!localDigest.contentEquals(digestToCompare)) {
                throw IllegalStateException("雲端檔案驗證不一致，手機資料保留不刪除")
            }

            if (annualHtml != null) {
                val annualName = "外送助手_年度報表_${quarter.year}.html"
                val createdAnnualUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocumentUri,
                    "text/html",
                    annualName
                ) ?: throw IllegalStateException("Google Drive 無法建立年度報表")
                annualRemoteUri = createdAnnualUri
                val annualBytes = annualHtml.toByteArray(Charsets.UTF_8)
                context.contentResolver.openOutputStream(createdAnnualUri, "w")?.use { it.write(annualBytes) }
                    ?: throw IllegalStateException("無法寫入年度報表")
                val annualDigest = sha256(annualBytes.inputStream())
                val annualRemoteDigest = context.contentResolver.openInputStream(createdAnnualUri)?.use { sha256(it) }
                    ?: throw IllegalStateException("無法重新讀取年度報表")
                if (!annualDigest.contentEquals(annualRemoteDigest)) {
                    throw IllegalStateException("年度報表驗證不一致，手機資料保留不刪除")
                }
            }

            if (!testMode) {
                check(prefs.edit().putString(KEY_QUARTER_SUMMARIES, allSummaries.toString()).commit()) {
                    "季度資料已上傳，但手機季度統計索引未能保存；請勿刪除本地資料"
                }
            }
            zipName
        } catch (error: Exception) {
            annualRemoteUri?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }
            remoteUri?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }
            throw error
        } finally {
            zipFile.delete()
        }
    }

    private fun buildQuarterSummary(quarter: QuarterPeriod, orders: List<DeliveryOrder>): JSONObject {
        val gross = orders.sumOf { it.fare }
        val cash = orders.sumOf { it.cashCollected }
        val km = orders.sumOf { it.distanceKm }
        val durationMs = orders.sumOf { DiffEngine.calcOrderServiceDurationMs(it) }
        val bonus = orders.sumOf { it.bonusAmount?.takeIf { amount -> amount > 0.0 } ?: 0.0 }
        val lawDiff = orders.sumOf { order ->
            val groupCount = orders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, LawConfig(), groupOrderCount = groupCount)
        }
        val hours = durationMs / 3600000.0
        return JSONObject().apply {
            put("quarterId", quarter.id)
            put("year", quarter.year)
            put("quarter", quarter.quarter)
            put("startDate", quarter.startDate.toString())
            put("endDate", quarter.endExclusiveDate.minusDays(1).toString())
            put("orderCount", orders.size)
            put("grossFare", gross)
            put("cashCollected", cash)
            put("netIncome", gross - cash)
            put("totalLawDiff", lawDiff)
            put("totalLegalIncome", gross + lawDiff)
            put("totalKm", km)
            put("totalWorkDurationMs", durationMs)
            put("averageHourly", if (hours > 0.0) gross / hours else 0.0)
            put("averageFare", if (orders.isNotEmpty()) gross / orders.size else 0.0)
            put("averagePerKm", if (km > 0.0) gross / km else 0.0)
            put("totalBonus", bonus)
        }
    }

    private fun buildAnnualReportHtml(year: Int, quarters: JSONArray): String {
        val annualStats = buildAnnualStats(quarters)
        val rows = StringBuilder()
        for (i in 0 until quarters.length()) {
            val q = quarters.getJSONObject(i)
            rows.append("<tr><td>").append(escapeHtml(q.optString("quarterId")))
                .append("</td><td>").append(q.optInt("orderCount"))
                .append("</td><td>").append(money(q.optDouble("grossFare")))
                .append("</td><td>").append(money(q.optDouble("cashCollected")))
                .append("</td><td>").append(money(q.optDouble("netIncome")))
                .append("</td><td>").append(String.format(Locale.TAIWAN, "%.1f", q.optDouble("totalKm")))
                .append("</td></tr>")
        }
        val complete = quarters.length() == 4
        val notice = if (complete) "年度四季資料完整" else "目前已歸檔 ${quarters.length()}/4 季；缺少季度的數字尚未納入"
        return reportPage(
            "$year 年度報表",
            notice,
            annualStats,
            rows.toString(),
            "<th>季度</th><th>完成單量</th><th>完成收入</th><th>收取現金</th><th>總收入</th><th>公里</th>"
        )
    }

    private fun buildQuarterReportHtml(quarter: QuarterPeriod, summary: JSONObject, orders: List<DeliveryOrder>): String {
        val rows = StringBuilder()
        orders.forEach { order ->
            val date = QuarterCalendar.shiftDate(
                order.deliveredAtMs.takeIf { it > 0L } ?: order.createdAtMs
            ).toString()
            rows.append("<tr><td>").append(escapeHtml(date))
                .append("</td><td>").append(escapeHtml(order.displayOrderId.ifBlank { order.orderId }))
                .append("</td><td>").append(escapeHtml(order.storeName))
                .append("</td><td>").append(money(order.fare))
                .append("</td><td>").append(String.format(Locale.TAIWAN, "%.2f", order.distanceKm))
                .append("</td><td>").append(money(order.cashCollected))
                .append("</td></tr>")
        }
        return reportPage(
            "${quarter.year} 年第 ${quarter.quarter} 季報表",
            "${quarter.startDate} 至 ${quarter.endExclusiveDate.minusDays(1)}（Uber 04:00 切日）",
            summary,
            rows.toString(),
            "<th>日期</th><th>訂單編號</th><th>店家</th><th>報酬</th><th>公里</th><th>現金</th>"
        )
    }

    private fun reportPage(
        title: String,
        subtitle: String,
        stats: JSONObject,
        rows: String,
        tableHeaders: String
    ): String {
        val hours = stats.optLong("totalWorkDurationMs", 0L) / 3600000.0
        val completeness = if (subtitle.contains("已歸檔")) "<p class='notice'>$subtitle</p>" else ""
        return """<!doctype html><html lang="zh-Hant"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>$title</title><style>
body{margin:0;background:#0b1019;color:#f8fafc;font-family:Arial,'Noto Sans TC',sans-serif;padding:22px}
main{max-width:1000px;margin:auto}.sub{color:#aab6c8}.notice{color:#fbbf24}
h1{color:#fbbf24}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px}
.card{background:#172233;border:1px solid #805b20;border-radius:12px;padding:14px}
.k{color:#9eafc4;font-size:13px}.v{font-size:22px;font-weight:bold;margin-top:8px;color:#fff}
section{margin-top:24px}table{border-collapse:collapse;width:100%;background:#121c2b}
th,td{padding:9px;border-bottom:1px solid #29384b;text-align:left;font-size:13px}th{color:#fbbf24}
.wrap{overflow-x:auto}.foot{color:#8493a8;font-size:12px;margin-top:24px}
</style><body><main><h1>$title</h1><p class="sub">$subtitle</p>$completeness
<div class="grid">
<div class="card"><div class="k">完成單量</div><div class="v">${stats.optInt("orderCount")} 單</div></div>
<div class="card"><div class="k">完成收入</div><div class="v">${money(stats.optDouble("grossFare"))}</div></div>
<div class="card"><div class="k">專法差額</div><div class="v">${money(stats.optDouble("totalLawDiff"))}</div></div>
<div class="card"><div class="k">收入總額</div><div class="v">${money(stats.optDouble("totalLegalIncome"))}</div></div>
<div class="card"><div class="k">收取現金</div><div class="v">${money(stats.optDouble("cashCollected"))}</div></div>
<div class="card"><div class="k">總收入</div><div class="v">${money(stats.optDouble("netIncome"))}</div></div>
<div class="card"><div class="k">完成里程</div><div class="v">${String.format(Locale.TAIWAN, "%.2f", stats.optDouble("totalKm"))} km</div></div>
<div class="card"><div class="k">接單總時間</div><div class="v">${String.format(Locale.TAIWAN, "%.1f", hours)} 小時</div></div>
<div class="card"><div class="k">實際均時薪</div><div class="v">${money(stats.optDouble("averageHourly"))} /時</div></div>
<div class="card"><div class="k">平均收入</div><div class="v">${money(stats.optDouble("averageFare"))} /單</div></div>
<div class="card"><div class="k">平均每公里</div><div class="v">${money(stats.optDouble("averagePerKm"))} /km</div></div>
<div class="card"><div class="k">總加成</div><div class="v">${money(stats.optDouble("totalBonus"))}</div></div>
</div><section><h2>訂單明細</h2><div class="wrap"><table><thead><tr>$tableHeaders</tr></thead><tbody>$rows</tbody></table></div></section>
<p class="foot">外送助手｜資料依台灣時間及 Uber 凌晨 04:00 歸屬。季度資料包含逐筆訂單與可取得的完成訂單圖片。</p></main></body></html>"""
    }

    private fun createQuarterArchiveZip(
        zipFile: File,
        quarter: QuarterPeriod,
        orders: List<DeliveryOrder>,
        summary: JSONObject,
        annualHtml: String?,
        annualSummaries: JSONArray
    ) {
        val images = ArrayList<Pair<File, String>>()
        val ordersJson = JSONArray()
        val ordersCsv = StringBuilder().append(
            "uber_date,order_id,display_order_id,group_id,store_name,is_stacked,fare,distance_km,cash_collected,has_cash_payment,ocr_minutes,bonus_amount,law_diff_amount,created_at_ms,picked_up_at_ms,delivered_at_ms,timer_started_at_ms,screenshot_path\n"
        )
        orders.forEachIndexed { index, order ->
            var relativeImagePath = ""
            if (order.screenshotPath.isNotBlank()) {
                val imageFile = File(order.screenshotPath)
                require(imageFile.isFile) {
                    "訂單 ${order.displayOrderId.ifBlank { order.orderId }} 的專用圖片不存在；為避免遺漏資料，停止搬移"
                }
                val safeId = order.orderId.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val extension = imageFile.extension.takeIf { it.isNotBlank() } ?: "img"
                val imageName = "images/${index}_${safeId}.$extension"
                images.add(imageFile to imageName)
                relativeImagePath = imageName
            }
            val uberDate = QuarterCalendar.shiftDate(
                order.deliveredAtMs.takeIf { it > 0L } ?: order.createdAtMs
            ).toString()
            ordersCsv.append(listOf(
                uberDate,
                order.orderId,
                order.displayOrderId,
                order.groupId,
                order.storeName,
                order.isStacked.toString(),
                order.fare.toString(),
                order.distanceKm.toString(),
                order.cashCollected.toString(),
                order.hasCashPayment.toString(),
                order.ocrMinutes?.toString() ?: "",
                order.bonusAmount?.toString() ?: "",
                order.lawDiffAmount?.toString() ?: "",
                order.createdAtMs.toString(),
                order.pickedUpAtMs.toString(),
                order.deliveredAtMs.toString(),
                order.timerStartedAtMs.toString(),
                relativeImagePath
            ).joinToString(",") { csvField(it) }).append('\n')

            ordersJson.put(JSONObject().apply {
                put("orderId", order.orderId)
                put("groupId", order.groupId)
                put("isStacked", order.isStacked)
                put("storeName", order.storeName)
                put("fare", order.fare)
                put("distanceKm", order.distanceKm)
                order.ocrMinutes?.let { put("ocrMinutes", it) }
                order.bonusAmount?.let { put("bonusAmount", it) }
                order.lawDiffAmount?.let { put("lawDiffAmount", it) }
                put("cashCollected", order.cashCollected)
                put("hasCashPayment", order.hasCashPayment)
                put("displayOrderId", order.displayOrderId)
                put("timerStartedAtMs", order.timerStartedAtMs)
                put("screenshotRelPath", relativeImagePath)
                put("createdAtMs", order.createdAtMs)
                put("pickedUpAtMs", order.pickedUpAtMs)
                put("deliveredAtMs", order.deliveredAtMs)
                put("isCompleted", order.isCompleted)
                put("isCancelled", order.isCancelled)
            })
        }

        val payload = JSONObject().apply {
            put("archiveVersion", 2)
            put("quarterId", quarter.id)
            put("quarterYear", quarter.year)
            put("quarterNumber", quarter.quarter)
            put("startDate", quarter.startDate.toString())
            put("endDate", quarter.endExclusiveDate.minusDays(1).toString())
            put("startAtMs", quarter.startAtMs)
            put("endAtMs", quarter.endAtMs)
            put("timezone", "Asia/Taipei")
            put("dayBoundary", "04:00")
            put("exportedAtMs", System.currentTimeMillis())
            put("quarterStats", summary)
            put("orders", ordersJson)
            if (annualHtml != null) {
                put("annualQuarterCount", annualSummaries.length())
                put("annualStats", buildAnnualStats(annualSummaries))
            }
        }

        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("quarter_data.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("orders.csv"))
            zip.write(ordersCsv.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("quarter_stats.json"))
            zip.write(summary.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("quarterly_report.html"))
            zip.write(buildQuarterReportHtml(quarter, summary, orders).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (annualHtml != null) {
                zip.putNextEntry(ZipEntry("annual_report.html"))
                zip.write(annualHtml.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("annual_report.json"))
                zip.write(buildAnnualStats(annualSummaries).toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            images.forEach { (source, entryName) ->
                zip.putNextEntry(ZipEntry(entryName))
                source.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun buildAnnualStats(quarters: JSONArray): JSONObject {
        val fields = listOf(
            "orderCount", "grossFare", "cashCollected", "netIncome", "totalLawDiff",
            "totalLegalIncome", "totalKm", "totalWorkDurationMs", "totalBonus"
        )
        return JSONObject().apply {
            put("quarterCount", quarters.length())
            fields.forEach { field ->
                var total = 0.0
                for (i in 0 until quarters.length()) total += quarters.getJSONObject(i).optDouble(field, 0.0)
                put(field, total)
            }
            val hours = optDouble("totalWorkDurationMs") / 3600000.0
            put("averageHourly", if (hours > 0.0) optDouble("grossFare") / hours else 0.0)
            put("averageFare", if (optInt("orderCount") > 0) optDouble("grossFare") / optInt("orderCount") else 0.0)
            put("averagePerKm", if (optDouble("totalKm") > 0.0) optDouble("grossFare") / optDouble("totalKm") else 0.0)
        }
    }

    private fun csvField(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return if (escaped.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"$escaped\"" else escaped
    }

    private fun money(value: Double): String = String.format(Locale.TAIWAN, "$%,.0f", value)

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")

    private fun sha256(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        input.buffered().use { stream ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }
}
