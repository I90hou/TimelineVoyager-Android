// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.domain

import com.timelinevoyager.app.data.TrackPoint
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** 地图时间筛选维度：年度 / 月度 / 每日。 */
enum class TimeDimension(val label: String) {
    YEAR("年度"),
    MONTH("月度"),
    DAY("每日")
}

/** 当前时间筛选选择。 */
sealed interface TimeSelection {
    data object All : TimeSelection
    data class Year(val year: Int) : TimeSelection
    data class Month(val year: Int, val month: Int) : TimeSelection
    data class Day(val date: LocalDate) : TimeSelection
}

/** 半开时间窗口 [startMs, endMs)。 */
data class TimeWindow(val startMs: Long, val endMs: Long) {
    fun contains(timeMs: Long): Boolean = timeMs >= startMs && timeMs < endMs
}

/** 数据中出现过的月份与日期选项，用于筛选菜单。 */
data class TimeOptions(
    val months: List<YearMonth> = emptyList(),
    val days: List<LocalDate> = emptyList()
)

fun buildTimeOptions(points: List<TrackPoint>, zone: ZoneId = ZoneId.systemDefault()): TimeOptions {
    val months = HashSet<YearMonth>()
    val days = HashSet<LocalDate>()
    for (p in points) {
        val t = p.time ?: continue
        val date = Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
        days.add(date)
        months.add(YearMonth.from(date))
    }
    return TimeOptions(
        months = months.sortedDescending(),
        days = days.sortedDescending()
    )
}

val TimeSelection.dimension: TimeDimension
    get() = when (this) {
        TimeSelection.All, is TimeSelection.Year -> TimeDimension.YEAR
        is TimeSelection.Month -> TimeDimension.MONTH
        is TimeSelection.Day -> TimeDimension.DAY
    }

fun TimeSelection.matches(timeMs: Long?, zone: ZoneId): Boolean {
    if (this is TimeSelection.All) return true
    if (timeMs == null) return false
    val dateTime = Instant.ofEpochMilli(timeMs).atZone(zone)
    return when (this) {
        TimeSelection.All -> true
        is TimeSelection.Year -> dateTime.year == year
        is TimeSelection.Month -> dateTime.year == year && dateTime.monthValue == month
        is TimeSelection.Day -> dateTime.toLocalDate() == date
    }
}

fun TimeSelection.window(zone: ZoneId): TimeWindow? = when (this) {
    TimeSelection.All, is TimeSelection.Year -> null
    is TimeSelection.Month -> {
        val start = YearMonth.of(year, month).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = YearMonth.of(year, month).plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        TimeWindow(start, end)
    }
    is TimeSelection.Day -> {
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        TimeWindow(start, end)
    }
}

/** 热力缓存与场景键使用的稳定标识；保留 year=ALL 以兼容既有键格式。 */
fun TimeSelection.cacheToken(): String = when (this) {
    TimeSelection.All -> "year=ALL"
    is TimeSelection.Year -> "year=$year"
    is TimeSelection.Month -> "month=${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}"
    is TimeSelection.Day -> "day=$date"
}

fun TimeSelection.displayLabel(today: LocalDate): String = when (this) {
    TimeSelection.All -> "全部年份"
    is TimeSelection.Year -> "${year}年"
    is TimeSelection.Month -> "${year}年${month}月"
    is TimeSelection.Day -> when {
        date == today -> "今日"
        date.year == today.year -> "${date.monthValue}月${date.dayOfMonth}日"
        else -> "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
    }
}
