package com.city16011.deliverytracker

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

data class QuarterPeriod(val year: Int, val quarter: Int, val startDate: LocalDate, val endExclusiveDate: LocalDate) {
    val id: String get() = "${year}_Q${quarter}"
    val label: String get() = "${year} Q${quarter}"
    val startAtMs: Long get() = startDate.atTime(4, 0).atZone(QuarterCalendar.TAIPEI_ZONE).toInstant().toEpochMilli()
    val endAtMs: Long get() = endExclusiveDate.atTime(4, 0).atZone(QuarterCalendar.TAIPEI_ZONE).toInstant().toEpochMilli()
}

object QuarterCalendar {
    val TAIPEI_ZONE: ZoneId = ZoneId.of("Asia/Taipei")
    private val UBER_DAY_START: LocalTime = LocalTime.of(4, 0)
    fun shiftDate(timestampMs: Long): LocalDate {
        val local = Instant.ofEpochMilli(timestampMs).atZone(TAIPEI_ZONE)
        return if (local.toLocalTime().isBefore(UBER_DAY_START)) local.toLocalDate().minusDays(1) else local.toLocalDate()
    }
    fun currentQuarter(nowMs: Long = System.currentTimeMillis()): QuarterPeriod = forDate(shiftDate(nowMs))
    fun forTimestamp(timestampMs: Long): QuarterPeriod = forDate(shiftDate(timestampMs))
    fun forDate(date: LocalDate): QuarterPeriod {
        val quarter = ((date.monthValue - 1) / 3) + 1
        val startMonth = ((quarter - 1) * 3) + 1
        val start = LocalDate.of(date.year, startMonth, 1)
        return QuarterPeriod(date.year, quarter, start, start.plusMonths(3))
    }
    fun oneCalendarMonthAgoDate(nowMs: Long = System.currentTimeMillis()): LocalDate = shiftDate(nowMs).minusMonths(1)
}