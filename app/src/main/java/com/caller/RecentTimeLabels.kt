package com.caller

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

// When a call happened, as Recents and the person screen show it (design review 2026-12-03: only "7:24 pm" was shown,
// so a call from last week looked like one from today).

/** How many calendar days before [nowMs] the call was: 0 today, 1 yesterday. */
private fun daysAgo(timestamp: Long, nowMs: Long, zone: ZoneId): Long =
    ChronoUnit.DAYS.between(Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate(), Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate())

private fun format(timestamp: Long, pattern: String, zone: ZoneId, locale: Locale): String =
    DateTimeFormatter.ofPattern(pattern, locale).format(Instant.ofEpochMilli(timestamp).atZone(zone))

/** The right side of a Recents row: the time today, else "Yesterday", the weekday this week, or the date. */
internal fun recentsDayLabel(
    timestamp: Long,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
): String {
    val days = daysAgo(timestamp, nowMs, zone)
    val sameYear = Instant.ofEpochMilli(timestamp).atZone(zone).year == Instant.ofEpochMilli(nowMs).atZone(zone).year
    return when {
        days <= 0 -> format(timestamp, "h:mm a", zone, locale)
        days == 1L -> "Yesterday"
        days < 7 -> format(timestamp, "EEE", zone, locale)
        sameYear -> format(timestamp, "d MMM", zone, locale)
        else -> format(timestamp, "d MMM yyyy", zone, locale)
    }
}

/** An older call's time, shown under its day on the right of the row; null today, when the right side already shows the time. */
internal fun recentsRowTime(
    timestamp: Long,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
): String? = if (daysAgo(timestamp, nowMs, zone) <= 0) null else format(timestamp, "h:mm a", zone, locale)

/** One call in a person's history: the time today, else the day and the time ("Yesterday, 7:24 pm"). */
internal fun historyTimeLabel(
    timestamp: Long,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault()
): String {
    val time = format(timestamp, "h:mm a", zone, locale)
    return if (daysAgo(timestamp, nowMs, zone) <= 0) time else "${recentsDayLabel(timestamp, nowMs, zone, locale)}, $time"
}

/** The kind of call in words ("Outgoing"), not the code name ("OUTGOING"). */
internal fun callTypeLabel(type: CallType): String = when (type) {
    CallType.OUTGOING -> "Outgoing"
    CallType.INCOMING -> "Incoming"
    CallType.MISSED -> "Missed"
}
