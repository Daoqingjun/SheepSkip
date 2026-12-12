package com.sheepskip.app.data

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class SkipPeriodKeys(val day: String, val week: String, val month: String)
internal data class SkipPeriodCounts(val today: Int, val week: Int, val month: Int, val weekPartial: Boolean) {
    fun notificationText(): String = "今日 $today 次 · 本周${if (weekPartial) "至少" else ""} $week 次 · 本月 $month 次"
}

internal fun skipPeriodKeys(now: Long, zone: TimeZone = TimeZone.getDefault()): SkipPeriodKeys {
    val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = zone }
    val monthFormat = SimpleDateFormat("yyyy-MM", Locale.ROOT).apply { timeZone = zone }
    val calendar = Calendar.getInstance(zone).apply { timeInMillis = now }
    val day = dayFormat.format(Date(now))
    val daysFromMonday = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7
    calendar.add(Calendar.DAY_OF_MONTH, -daysFromMonday)
    return SkipPeriodKeys(day, dayFormat.format(calendar.time), monthFormat.format(Date(now)))
}
