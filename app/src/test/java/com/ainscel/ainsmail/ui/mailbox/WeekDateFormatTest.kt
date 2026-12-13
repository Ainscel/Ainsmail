package com.ainscel.ainsmail.ui.mailbox

import com.ainscel.ainsmail.model.WeekDateStyle
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class WeekDateFormatTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun dateStyleKeepsClockTodayAndMonthDayOtherwise() {
        val now = at(2026, 11, 18, 9, 5)
        assertEquals("09:05", format(at(2026, 11, 18, 9, 5), now, WeekDateStyle.Date))
        assertEquals("11月16日", format(at(2026, 11, 16, 8, 0), now, WeekDateStyle.Date))
        assertEquals("10月20日", format(at(2026, 10, 20, 8, 0), now, WeekDateStyle.Date))
    }

    @Test
    fun relativeStyleUsesYesterdayAndDayBeforeYesterdayOnly() {
        val now = at(2026, 12, 14, 9, 5)
        assertEquals("08:00", format(at(2026, 12, 14, 8, 0), now, WeekDateStyle.Relative))
        assertEquals("昨天", format(at(2026, 12, 13, 23, 0), now, WeekDateStyle.Relative))
        assertEquals("前天", format(at(2026, 12, 12, 8, 0), now, WeekDateStyle.Relative))
        assertEquals("12月11日", format(at(2026, 12, 11, 8, 0), now, WeekDateStyle.Relative))
        assertEquals("10月20日", format(at(2026, 10, 20, 8, 0), now, WeekDateStyle.Relative))
    }

    @Test
    fun relativeLabelsWorkAcrossMonthAndYearBoundaries() {
        val dec1 = at(2026, 12, 1, 10, 0)
        assertEquals("昨天", format(at(2026, 11, 30, 21, 0), dec1, WeekDateStyle.Relative))
        assertEquals("前天", format(at(2026, 11, 29, 21, 0), dec1, WeekDateStyle.Relative))
        assertEquals("11月28日", format(at(2026, 11, 28, 21, 0), dec1, WeekDateStyle.Relative))

        val jan1 = at(2027, 1, 1, 10, 0)
        assertEquals("昨天", format(at(2026, 12, 31, 21, 0), jan1, WeekDateStyle.Relative))
        assertEquals("前天", format(at(2026, 12, 30, 21, 0), jan1, WeekDateStyle.Relative))
    }

    private fun format(mail: Long, now: Long, style: WeekDateStyle): String =
        formatMailTime(mail, now, zone, style)

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDate.of(year, month, day).atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
}
