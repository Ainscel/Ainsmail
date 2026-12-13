package com.ainscel.ainsmail.ui.mailbox

import java.time.Instant
import java.time.ZoneId

/**
 * 列表上的时间档。只在投影里计算，不进邮件，也不进归约。
 * 相邻两封相等就不再插入分隔；[listKey] 给列表做稳定 key。
 */
sealed interface TimeBucket {
    data object RecentThreeDays : TimeBucket
    data object EarlierThisMonth : TimeBucket
    data class Month(val month: Int) : TimeBucket
    data class Year(val year: Int) : TimeBucket
}

private val MonthLabels = arrayOf(
    "一月", "二月", "三月", "四月", "五月", "六月",
    "七月", "八月", "九月", "十月", "十一月", "十二月",
)

/** 分隔线下面靠左的档位名。 */
fun TimeBucket.label(): String = when (this) {
    TimeBucket.RecentThreeDays -> "近三天"
    TimeBucket.EarlierThisMonth -> "本月更早"
    is TimeBucket.Month -> MonthLabels[month - 1]
    is TimeBucket.Year -> "${year}年"
}

/** LazyColumn 的 key。带前缀，避免和邮件 id 撞上。 */
fun TimeBucket.listKey(): String = when (this) {
    TimeBucket.RecentThreeDays -> "time/recent-3d"
    TimeBucket.EarlierThisMonth -> "time/earlier-month"
    is TimeBucket.Month -> "time/month/$month"
    is TimeBucket.Year -> "time/year/$year"
}

/**
 * 一封信只进第一档。日期按 [zone] 的本地日历。
 * 与今天同年同月且不早于前天（今天、昨天、前天）归「近三天」；
 * 同年同月但早于前天归「本月更早」；
 * 同年其他月（包括昨天、前天恰好落在上个月的情况）按月份；
 * 更早年份按年份。
 */
fun timeBucket(epochMillis: Long, nowMillis: Long, zone: ZoneId): TimeBucket {
    val mailDate = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    if (mailDate.year == today.year && mailDate.monthValue == today.monthValue) {
        return if (!mailDate.isBefore(today.minusDays(2))) {
            TimeBucket.RecentThreeDays
        } else {
            TimeBucket.EarlierThisMonth
        }
    }
    if (mailDate.year == today.year) return TimeBucket.Month(mailDate.monthValue)
    return TimeBucket.Year(mailDate.year)
}
