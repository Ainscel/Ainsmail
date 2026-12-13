package com.ainscel.ainsmail.ui.mailbox

import com.ainscel.ainsmail.model.Mail
import com.ainscel.ainsmail.model.MailType
import com.ainscel.ainsmail.model.RemoteFolder
import com.ainscel.ainsmail.model.TagCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class TimeBucketTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun recentThreeDaysCoversTodayYesterdayAndTwoDaysAgoWithinSameMonth() {
        val today = at(2026, 12, 14, 15, 0)
        assertEquals(TimeBucket.RecentThreeDays, timeBucket(at(2026, 12, 14, 0, 1), today, zone))
        assertEquals(TimeBucket.RecentThreeDays, timeBucket(at(2026, 12, 13, 23, 59), today, zone))
        assertEquals(TimeBucket.RecentThreeDays, timeBucket(at(2026, 12, 12, 0, 0), today, zone))
        assertEquals(TimeBucket.EarlierThisMonth, timeBucket(at(2026, 12, 11, 23, 59), today, zone))
        assertEquals("近三天", TimeBucket.RecentThreeDays.label())
        assertEquals("本月更早", TimeBucket.EarlierThisMonth.label())
    }

    @Test
    fun yesterdayAndTwoDaysAgoInPreviousMonthBelongToPreviousMonth() {
        // 2026-12-01 是月初：昨天 11-30、前天 11-29 归「十一月」。
        val dec1 = at(2026, 12, 1, 10, 0)
        assertEquals(TimeBucket.RecentThreeDays, timeBucket(at(2026, 12, 1, 0, 5), dec1, zone))
        assertEquals(TimeBucket.Month(11), timeBucket(at(2026, 11, 30, 23, 0), dec1, zone))
        assertEquals(TimeBucket.Month(11), timeBucket(at(2026, 11, 29, 23, 0), dec1, zone))

        // 2026-12-02：今天、昨天在本月归「近三天」，前天 11-30 归「十一月」。
        val dec2 = at(2026, 12, 2, 10, 0)
        assertEquals(TimeBucket.RecentThreeDays, timeBucket(at(2026, 12, 1, 9, 0), dec2, zone))
        assertEquals(TimeBucket.Month(11), timeBucket(at(2026, 11, 30, 9, 0), dec2, zone))
    }

    @Test
    fun previousYearYesterdayBelongsToPreviousYear() {
        val jan1 = at(2027, 1, 1, 8, 0)
        assertEquals(TimeBucket.RecentThreeDays, timeBucket(at(2027, 1, 1, 0, 5), jan1, zone))
        assertEquals(TimeBucket.Year(2026), timeBucket(at(2026, 12, 31, 23, 0), jan1, zone))
    }

    @Test
    fun olderMonthsAndYearsUseTheirOwnNames() {
        val today = at(2026, 11, 18, 12, 0)
        assertEquals(TimeBucket.Month(10), timeBucket(at(2026, 10, 31, 12, 0), today, zone))
        assertEquals("十月", TimeBucket.Month(10).label())
        assertEquals(TimeBucket.Month(1), timeBucket(at(2026, 1, 2, 12, 0), today, zone))
        assertEquals("一月", TimeBucket.Month(1).label())
        assertEquals(TimeBucket.Year(2025), timeBucket(at(2025, 12, 31, 12, 0), today, zone))
        assertEquals("2025年", TimeBucket.Year(2025).label())
        assertEquals(TimeBucket.Year(2024), timeBucket(at(2024, 6, 1, 12, 0), today, zone))
        assertEquals("2024年", TimeBucket.Year(2024).label())
    }

    @Test
    fun dividersSitAboveTheFirstMailOfEachBucket() {
        val now = at(2026, 11, 18, 9, 0)
        val session = session(
            mail("year-2024", at(2024, 3, 1, 8, 0)),
            mail("oct-late", at(2026, 10, 20, 8, 0)),
            mail("oct-early", at(2026, 10, 2, 8, 0)),
            mail("recent", at(2026, 11, 16, 8, 0)),
            mail("year-2025", at(2025, 5, 1, 8, 0)),
            mail("earlier-month", at(2026, 11, 15, 8, 0)),
            mail("january", at(2026, 1, 3, 8, 0)),
        )

        val labels = project(session, now, zone = zone).list.entries.map { entry ->
            when (entry) {
                is MailListEntry.TimeDivider -> entry.bucket.label()
                is MailListEntry.Row -> entry.row.id
            }
        }
        assertEquals(
            listOf(
                "近三天", "recent",
                "本月更早", "earlier-month",
                "十月", "oct-late", "oct-early",
                "一月", "january",
                "2025年", "year-2025",
                "2024年", "year-2024",
            ),
            labels,
        )
    }

    @Test
    fun hiddenMailDoesNotLeaveAnEmptyDivider() {
        val now = at(2026, 11, 18, 9, 0)
        val session = session(
            mail("kept", at(2026, 10, 2, 8, 0), type = MailType.Important),
            mail("hidden", at(2026, 11, 1, 8, 0), type = MailType.Notice),
        ).copy(typeFilter = MailType.Important)

        val entries = project(session, now, zone = zone).list.entries
        assertEquals(listOf("十月"), entries.filterIsInstance<MailListEntry.TimeDivider>().map { it.bucket.label() })
        assertEquals(listOf("kept"), entries.filterIsInstance<MailListEntry.Row>().map { it.row.id })
    }

    @Test
    fun emptyListHasNoDivider() {
        val entries = project(session(), at(2026, 11, 18, 9, 0), zone = zone).list.entries
        assertTrue(entries.isEmpty())
    }

    @Test
    fun sameMinuteReusesDividersUntilThreeDaysPass() {
        val mail = mail("only", at(2026, 11, 16, 8, 0))
        val session = session(mail)
        val firstNow = at(2026, 11, 18, 10, 0)
        val first = project(session, firstNow, zone = zone)
        assertEquals(listOf("近三天"), first.list.entries.filterIsInstance<MailListEntry.TimeDivider>().map { it.bucket.label() })

        val reused = project(
            session,
            firstNow + 30_000L,
            reuse = ListReuse(first.list.entries, first.chrome.sectionMailIds, first.list.tagGroups),
            zone = zone,
        )
        assertSame(first.list.entries, reused.list.entries)

        val fourthDay = project(session, at(2026, 11, 19, 10, 0), zone = zone)
        assertEquals(
            listOf("本月更早"),
            fourthDay.list.entries.filterIsInstance<MailListEntry.TimeDivider>().map { it.bucket.label() },
        )
    }

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDate.of(year, month, day).atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun session(vararg mails: Mail): MailboxSession = MailboxSession(
        accounts = emptyList(),
        mails = mails.toList(),
        catalog = TagCatalog(emptyList()),
    )

    private fun mail(
        id: String,
        timeMillis: Long,
        type: MailType? = MailType.Important,
    ): Mail = Mail(
        id = id,
        accountId = "a1",
        remoteFolder = RemoteFolder.Inbox,
        archived = false,
        fromName = "发件人",
        subject = id,
        preview = "",
        body = "",
        timeMillis = timeMillis,
        unread = true,
        type = type,
        tagNames = emptyList(),
    )
}
