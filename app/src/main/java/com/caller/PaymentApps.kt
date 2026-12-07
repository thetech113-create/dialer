package com.caller

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build

/**
 * UPI and banking apps. They refuse a payment while another app draws over the screen, and their notifications carry
 * OTPs and balances, so the call pill hides over them and PC Link does not forward their notifications.
 */
private val PAYMENT_APP_PACKAGES = setOf(
    "com.phonepe.app",
    "com.google.android.apps.nbu.paisa.user", // Google Pay
    "net.one97.paytm",
    "in.org.npci.upiapp", // BHIM
    "com.dreamplug.androidapp", // CRED
    "com.mobikwik_new",
    "com.freecharge.android",
    "in.amazon.mShop.android.shopping", // Amazon Pay
    "com.sbi.lotusintouch", // SBI YONO
    "com.sbi.upi",
    "com.csam.icici.bank.imobile",
    "com.snapwork.hdfc",
    "com.axis.mobile",
    "com.msf.kbank.mobile", // Kotak
    "com.bankofbaroda.mconnect",
    "com.canarabank.mobility",
    "com.unionbankofindia.vyom",
    "com.pnb.pnbone",
)

fun isPaymentApp(packageName: String): Boolean = packageName in PAYMENT_APP_PACKAGES

/**
 * The package of the last activity that came to the front between [fromMillis] and [toMillis], or "" if none did
 * (or Usage access is not granted).
 */
fun lastResumedPackage(context: Context, fromMillis: Long, toMillis: Long): String {
    var current = ""
    try {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return ""
        val events = usm.queryEvents(fromMillis, toMillis)
        val event = UsageEvents.Event()
        @Suppress("DEPRECATION")
        val resumedType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == resumedType) current = event.packageName.orEmpty()
        }
    } catch (_: Exception) {
    }
    return current.takeUnless { it.equals("UNKNOWN", ignoreCase = true) }.orEmpty()
}

// The user 2026-12-07 (log 13:06:13): in YouTube, an incoming call opened the full call screen, then the bubble. The call
// policy used lastResumedPackage ("the last app that came to the front"), which ignores apps that went to the background
// since, so it said "home screen" while YouTube was in use. For the call policy an app is in front only if its activity
// came to the front and has not been paused or stopped since; when that is unclear (nothing in front, or the home screen
// and another app at once) the answer is blank (unknown), which never opens the full screen. Only the order of Android's
// own events decides; no time window.

/** One activity event from Android's usage events: [type] is the UsageEvents.Event type. */
internal data class ActivityEvent(val pkg: String, val cls: String, val type: Int)

/** What is in front: [pkg] is blank when it cannot be told; [why] says how it was decided, for the log. */
internal data class ForegroundReading(val pkg: String, val why: String)

private const val EVENT_RESUMED = 1 // ACTIVITY_RESUMED (MOVE_TO_FOREGROUND before Android 10)
private const val EVENT_PAUSED = 2 // ACTIVITY_PAUSED (MOVE_TO_BACKGROUND before Android 10)
private const val EVENT_STOPPED = 23 // ACTIVITY_STOPPED (Android 10+)

/** The app in front from [events] (oldest first). [launcher] is the home screen app. */
internal fun foregroundFromEvents(events: List<ActivityEvent>, launcher: String): ForegroundReading {
    val resumed = LinkedHashMap<String, String>() // activity -> package, oldest resume first
    for (e in events) {
        if (e.pkg.isBlank() || e.pkg.equals("UNKNOWN", ignoreCase = true)) continue
        val key = e.pkg + "/" + e.cls
        when (e.type) {
            EVENT_RESUMED -> { resumed.remove(key); resumed[key] = e.pkg }
            EVENT_PAUSED, EVENT_STOPPED -> resumed.remove(key)
        }
    }
    val inFront = resumed.values.toList().distinct()
    return when {
        inFront.isEmpty() -> ForegroundReading("", "nothing_resumed")
        inFront.size == 1 -> ForegroundReading(inFront[0], "only_resumed")
        // Several apps look resumed: never the home screen then; the most recent other app.
        else -> ForegroundReading(inFront.filter { it != launcher }.last(), "several_resumed:" + inFront.joinToString("+"))
    }
}

/** The app in front now, from the usage events of the last [lookbackMs]; blank when it cannot be told. */
internal fun readForeground(context: Context, launcher: String, lookbackMs: Long): ForegroundReading = try {
    val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    val now = System.currentTimeMillis()
    val stream = usm.queryEvents(now - lookbackMs, now)
    val event = UsageEvents.Event()
    val events = ArrayList<ActivityEvent>()
    while (stream.hasNextEvent()) {
        stream.getNextEvent(event)
        if (event.eventType == EVENT_RESUMED || event.eventType == EVENT_PAUSED || event.eventType == EVENT_STOPPED) {
            events += ActivityEvent(event.packageName.orEmpty(), event.className.orEmpty(), event.eventType)
        }
    }
    val reading = foregroundFromEvents(events, launcher)
    val tail = events.takeLast(6).joinToString(" ") { e ->
        e.pkg.substringAfterLast('.') + ":" + when (e.type) { EVENT_RESUMED -> "R"; EVENT_PAUSED -> "P"; else -> "S" }
    }
    reading.copy(why = reading.why + " tail=" + tail)
} catch (e: Exception) {
    ForegroundReading("", "usage_stats_unavailable")
}
