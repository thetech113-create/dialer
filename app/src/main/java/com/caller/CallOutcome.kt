package com.caller

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs

// What happened on a call and why (the user's request 2026-12-03: not just "Didn't connect" or "Missed call", but why,
// when and in which situation). Android's call log keeps only the type and the talk time; Telecom tells the app the
// disconnect cause while the call ends, so the app records it here and Recents shows it.

/** One ended call as the app saw it. [connectedAtMs] is 0 when it was never answered. [causeCode] is Telecom's DisconnectCause code. */
internal data class CallOutcomeRecord(
    val number: String,
    val startedAtMs: Long,
    val outgoing: Boolean,
    val connectedAtMs: Long,
    val endedAtMs: Long,
    val causeCode: Int,
    val causeLabel: String = "",
    val causeDescription: String = "",
    val causeReason: String = ""
)

/** [short] for the Recents row, [detail] for the person's call history. */
internal data class CallOutcomeText(val short: String, val detail: String)

// Telecom's android.telecom.DisconnectCause codes (kept as numbers so this file can be tested on the JVM).
private const val CAUSE_ERROR = 1
private const val CAUSE_LOCAL = 2
private const val CAUSE_REMOTE = 3
private const val CAUSE_CANCELED = 4
private const val CAUSE_MISSED = 5
private const val CAUSE_REJECTED = 6
private const val CAUSE_BUSY = 7
private const val CAUSE_RESTRICTED = 8
private const val CAUSE_OTHER = 9
private const val CAUSE_ANSWERED_ELSEWHERE = 11
private const val CAUSE_CALL_PULLED = 12

/** "2 min 5 sec", "12 sec", "1 hr 3 min". */
internal fun outcomeDurationText(seconds: Long): String {
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return when {
        h > 0 -> "$h hr $m min"
        m > 0 -> "$m min $s sec"
        else -> "$s sec"
    }
}

/** The words for a recorded call. Only what Telecom said is claimed; where it cannot tell two cases apart, both are named. */
internal fun describeCallOutcome(r: CallOutcomeRecord): CallOutcomeText {
    val connected = r.connectedAtMs > 0L
    val waitSec = (((if (connected) r.connectedAtMs else r.endedAtMs) - r.startedAtMs) / 1000L).coerceAtLeast(0L)
    val talkSec = if (connected) ((r.endedAtMs - r.connectedAtMs) / 1000L).coerceAtLeast(0L) else 0L
    val phoneSays = listOf(r.causeDescription, r.causeLabel).firstOrNull { it.isNotBlank() }
    // Only the phone's own sentence is shown. Its reason code ("Oplus_LocalQuickDisconnected, LOCAL") is not for people
    // (user 2026-12-03); it stays in the call_outcome log line.
    val fromPhone = listOfNotNull(phoneSays?.let { "Phone says: $it" })
    fun detail(vararg parts: String) = (parts.filter { it.isNotBlank() } + fromPhone).joinToString(" · ")

    if (connected) {
        val talked = "Talked ${outcomeDurationText(talkSec)}"
        val ender = when (r.causeCode) {
            CAUSE_LOCAL -> "You hung up"
            CAUSE_REMOTE -> "They hung up"
            CAUSE_ERROR, CAUSE_OTHER -> "Call dropped"
            CAUSE_CALL_PULLED -> "Moved to another device"
            else -> ""
        }
        // The Recents row says only how long; who ended it is in the person's history (the user 2026-12-03: every row the
        // same size, one line each, so the row line stays short).
        return CallOutcomeText(talked, detail("Answered after ${outcomeDurationText(waitSec)}", talked, ender))
    }

    val waited = "Waited ${outcomeDurationText(waitSec)}"
    val rang = "Rang ${outcomeDurationText(waitSec)}"
    return if (r.outgoing) {
        when (r.causeCode) {
            CAUSE_BUSY -> CallOutcomeText("Busy", detail(waited, "The other phone was busy"))
            CAUSE_REJECTED -> CallOutcomeText("Declined", detail(waited, "The other side declined it"))
            CAUSE_REMOTE, CAUSE_MISSED -> CallOutcomeText("Not answered", detail(waited, "Ended by the other side (declined, or no answer)"))
            CAUSE_LOCAL, CAUSE_CANCELED -> CallOutcomeText("Cancelled by you", detail(waited, "You ended it before it was answered"))
            CAUSE_ERROR -> CallOutcomeText("Couldn't connect", detail(waited, "The call could not be connected"))
            CAUSE_RESTRICTED -> CallOutcomeText("Not allowed (restricted)", detail(waited, "Blocked by call barring or a restriction"))
            else -> CallOutcomeText("Didn't connect", detail(waited))
        }
    } else {
        when (r.causeCode) {
            CAUSE_REJECTED, CAUSE_LOCAL -> CallOutcomeText("Declined by you", detail(rang, "You declined it"))
            CAUSE_ANSWERED_ELSEWHERE -> CallOutcomeText("Answered on another device", detail(rang, "Answered on another device"))
            CAUSE_CALL_PULLED -> CallOutcomeText("Moved to another device", detail(rang, "Moved to another device"))
            CAUSE_ERROR -> CallOutcomeText("Missed (call failed)", detail(rang, "The call failed"))
            CAUSE_BUSY -> CallOutcomeText("Missed (busy)", detail(rang, "You were busy"))
            else -> CallOutcomeText("Missed", detail(rang, "Not answered"))
        }
    }
}

/** The record of a call-log row: the same number ([key] decides "same"), started within 10 seconds of it. */
internal fun findCallOutcome(
    records: List<CallOutcomeRecord>,
    number: String,
    startedAtMs: Long,
    key: (String) -> String
): CallOutcomeRecord? {
    if (records.isEmpty() || number.isBlank()) return null
    val wanted = key(number)
    return records.lastOrNull { abs(it.startedAtMs - startedAtMs) <= 10_000L && key(it.number) == wanted }
}

/** The last [MAX] recorded calls, kept on this phone (device-protected storage, so they are there before the first unlock). */
internal object CallOutcomeStore {
    private const val PREFS = "call_outcomes"
    private const val KEY = "records"
    private const val MAX = 500
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var cache: List<CallOutcomeRecord>? = null

    private fun prefs(context: Context) =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) context.createDeviceProtectedStorageContext() else context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<CallOutcomeRecord> = cache ?: synchronized(this) {
        cache ?: load(context).also { cache = it }
    }

    /** Known at once to the next Recents reload; written to storage on its own thread. */
    fun record(context: Context, record: CallOutcomeRecord) {
        val app = context.applicationContext
        val updated = synchronized(this) {
            (all(app).filterNot { it.number == record.number && it.startedAtMs == record.startedAtMs } + record)
                .takeLast(MAX)
                .also { cache = it }
        }
        writer.execute { runCatching { prefs(app).edit().putString(KEY, toJson(updated)).apply() } }
    }

    private fun load(context: Context): List<CallOutcomeRecord> = runCatching {
        val array = JSONArray(prefs(context).getString(KEY, null) ?: return emptyList())
        (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { o ->
                CallOutcomeRecord(
                    number = o.optString("n"),
                    startedAtMs = o.optLong("s"),
                    outgoing = o.optBoolean("o"),
                    connectedAtMs = o.optLong("c"),
                    endedAtMs = o.optLong("e"),
                    causeCode = o.optInt("k"),
                    causeLabel = o.optString("l"),
                    causeDescription = o.optString("d"),
                    causeReason = o.optString("r")
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun toJson(records: List<CallOutcomeRecord>): String = JSONArray().apply {
        records.forEach { r ->
            put(
                JSONObject()
                    .put("n", r.number).put("s", r.startedAtMs).put("o", r.outgoing).put("c", r.connectedAtMs)
                    .put("e", r.endedAtMs).put("k", r.causeCode).put("l", r.causeLabel).put("d", r.causeDescription)
                    .put("r", r.causeReason)
            )
        }
    }.toString()
}
