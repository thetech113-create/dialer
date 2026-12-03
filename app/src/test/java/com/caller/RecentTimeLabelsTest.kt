package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

// Design review 2026-12-03: Recents and the person screen showed only "7:24 pm", so a call from last week looked like
// one from today; the time was also shown twice per row; the history said "OUTGOING".
class RecentTimeLabelsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val locale = Locale.US
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private val now = at("2026-12-03T19:42:00") // a Thursday

    private fun day(call: String) = recentsDayLabel(at(call), now, zone, locale)
    private fun rowTime(call: String) = recentsRowTime(at(call), now, zone, locale)
    private fun history(call: String) = historyTimeLabel(at(call), now, zone, locale)

    @Test
    fun aCallFromTodayShowsItsTimeOnce() {
        assertEquals("6:23 AM", day("2026-12-03T06:23:00"))
        assertNull("the row's own line does not repeat it", rowTime("2026-12-03T06:23:00"))
        assertEquals("6:23 AM", history("2026-12-03T06:23:00"))
    }

    @Test
    fun anOlderCallShowsItsDayAndKeepsItsTimeInTheRowsLine() {
        assertEquals("Yesterday", day("2026-12-02T19:24:00"))
        assertEquals("7:24 PM", rowTime("2026-12-02T19:24:00"))
        assertEquals("Yesterday, 7:24 PM", history("2026-12-02T19:24:00"))
        assertEquals("this week: the weekday", "Mon", day("2026-11-30T14:10:00"))
        assertEquals("Mon, 2:10 PM", history("2026-11-30T14:10:00"))
        assertEquals("a week or more: the date", "26 Nov", day("2026-11-26T10:00:00"))
        assertEquals("another year: with the year", "2 Dec 2025", day("2025-12-02T10:00:00"))
        assertEquals("2 Dec 2025, 10:00 AM", history("2025-12-02T10:00:00"))
    }

    @Test
    fun yesterdayStartsAtMidnightNotTwentyFourHoursAgo() {
        val justAfterMidnight = at("2026-12-03T00:05:00")
        assertEquals("Yesterday", recentsDayLabel(at("2026-12-02T23:58:00"), justAfterMidnight, zone, locale))
    }

    @Test
    fun callTypesReadAsWordsNotCodes() {
        assertEquals("Outgoing", callTypeLabel(CallType.OUTGOING))
        assertEquals("Incoming", callTypeLabel(CallType.INCOMING))
        assertEquals("Missed", callTypeLabel(CallType.MISSED))
    }
}
