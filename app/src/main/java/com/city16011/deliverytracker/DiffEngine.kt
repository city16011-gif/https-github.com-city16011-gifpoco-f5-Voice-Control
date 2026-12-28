package com.city16011.deliverytracker

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

data class PeriodStats(
    val orderCount: Int,
    val grossFare: Double,
    val cashCollected: Double,
    val netIncome: Double, // < 0 紅色, >= 0 藍色
    val totalKm: Double,
    val totalLawDiff: Double
)

object DiffEngine {

    private fun isYear116Order(order: DeliveryOrder): Boolean {
        val serviceStartMs = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val serviceDate = java.time.Instant.ofEpochMilli(serviceStartMs)
            .atZone(java.time.ZoneId.of("Asia/Taipei"))
            .toLocalDate()
        return !serviceDate.isBefore(java.time.LocalDate.of(2027, 1, 1))
    }

    /** 115 年沿用既有差額級距；116 年法定標準改為每筆訂單獨立計算。 */
    private fun perMinuteRate(orderCount: Int): Double = when (orderCount) {
        1 -> 4.08
        2 -> 5.30
        3 -> 6.90
        4 -> 7.75
        5 -> 8.58
        else -> 9.39
    }

    /** 116 年法定最低基本報酬：服務時間按分鐘計，未滿 30 秒不計、30 秒以上進 1 分鐘。 */
    private fun calcYear116LegalMinimum(serviceDurationMs: Long): Double {
        val wholeMinutes = serviceDurationMs / 60_000L
        val remainderMs = serviceDurationMs % 60_000L
        val serviceMinutes = wholeMinutes + if (remainderMs >= 30_000L) 1L else 0L
        val rawAmount = serviceMinutes * 205.0 * 1.25 / 60.0
        val twoDecimals = ceil(rawAmount * 100.0 - 1e-9) / 100.0
        val oneDecimal = ceil(twoDecimals * 10.0 - 1e-9) / 10.0
        return max(47.1, oneDecimal)
    }

    /** 每公里單價 */
    fun calcRatePerKm(order: DeliveryOrder): Double =
        if (order.distanceKm > 0.0) order.fare / order.distanceKm else 0.0

    /** >= 18 為綠色達標，否則紅色 */
    fun isRateGreen(order: DeliveryOrder, config: LawConfig): Boolean =
        calcRatePerKm(order) >= config.kmGreenThreshold

    /** 專法差額使用的單筆服務時間；統計接單總時間直接共用，不另算一套。 */
    fun calcOrderServiceDurationMs(
        order: DeliveryOrder,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val startMs = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val endMs = if (order.isCompleted && order.deliveredAtMs > 0L) {
            order.deliveredAtMs
        } else {
            nowMs
        }
        return (endMs - startMs).coerceAtLeast(0L)
    }

    /** 單筆專法差額：依夾疊筆數選法定分鐘單價，但每筆各自計時、各自扣基本報酬。 */
    fun calcOrderLawDiff(
        order: DeliveryOrder,
        config: LawConfig,
        nowMs: Long = System.currentTimeMillis(),
        groupOrderCount: Int = if (order.isStacked) 2 else 1
    ): Double {
        val serviceDurationMs = calcOrderServiceDurationMs(order, nowMs)
        val orderCount = max(groupOrderCount, if (order.isStacked) 2 else 1).coerceIn(1, 6)
        val isYear116 = isYear116Order(order)
        val legalMinimum = if (isYear116) {
            calcYear116LegalMinimum(serviceDurationMs)
        } else {
            max(45.0, perMinuteRate(orderCount) * (serviceDurationMs / 60_000.0))
        }
        // 每筆訂單若 OCR 有辨識到「基本報酬加成」金額，先從該筆訂單總額扣除。
        val baseFare = if (order.bonusAmount != null) {
            (order.fare - order.bonusAmount).coerceAtLeast(0.0)
        } else {
            order.fare.coerceAtLeast(0.0)
        }
        return max(0.0, legalMinimum - baseFare)
    }

    /** 依現有專法公式，計算基本報酬（扣加成後）達到差額門檻所需的總服務秒數。 */
    fun calcOrderLawDiffThresholdSeconds(
        order: DeliveryOrder,
        groupOrderCount: Int = if (order.isStacked) 2 else 1
    ): Long {
        val orderCount = max(groupOrderCount, if (order.isStacked) 2 else 1).coerceIn(1, 6)
        val isYear116 = isYear116Order(order)
        val rate = perMinuteRate(orderCount)
        val minimumPerOrder = if (isYear116) 47.1 else 45.0
        val baseFare = if (order.bonusAmount != null) {
            (order.fare - order.bonusAmount).coerceAtLeast(0.0)
        } else {
            order.fare.coerceAtLeast(0.0)
        }
        if (isYear116) {
            val target = max(minimumPerOrder, baseFare)
            var minutes = 0L
            while (calcYear116LegalMinimum(minutes * 60_000L) < target && minutes < 100_000L) {
                minutes++
            }
            return minutes * 60L
        }
        return (max(minimumPerOrder, baseFare) / rate * 60.0).toLong().coerceAtLeast(0L)
    }

    /** 總累計專法差額 = settledLawDiffTotal + sum(activeLawDiffMap)，送達不歸零 */
    fun calcTotalLawDiffBadge(store: OrderStore): Int {
        val config = store.getLawConfig()
        val activeOrders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val activeSum = activeOrders.sumOf { order ->
            val groupCount = allOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            calcOrderLawDiff(order, config, groupOrderCount = groupCount)
        }
        return (store.settledLawDiffTotal + activeSum).roundToInt().coerceIn(0, 9999)
    }

    /** 淨額 = 總額 - 手動收取現金（負數紅字、正數藍字） */
    fun calcNetIncome(orders: List<DeliveryOrder>): Double =
        orders.sumOf { it.fare } - orders.sumOf { it.cashCollected }

    /** 統計頁今 / 週 / 月彙總 */
    fun summarize(orders: List<DeliveryOrder>, config: LawConfig): PeriodStats {
        val gross = orders.sumOf { it.fare }
        val cash = orders.sumOf { it.cashCollected }
        return PeriodStats(
            orderCount = orders.size,
            grossFare = gross,
            cashCollected = cash,
            netIncome = gross - cash,
            totalKm = orders.sumOf { it.distanceKm },
            totalLawDiff = orders.sumOf { order ->
                val groupCount = orders.count {
                    if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
                }
                calcOrderLawDiff(order, config, groupOrderCount = groupCount)
            }
        )
    }
}
