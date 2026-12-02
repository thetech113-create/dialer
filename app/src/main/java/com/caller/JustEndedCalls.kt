package com.caller

import kotlin.math.abs

/** A call that just ended, as the app itself saw it: [startedAtMs] is Telecom's creation time, as in Android's call log. */
internal data class EndedCall(
    val number: String,
    val startedAtMs: Long,
    val callType: CallType,
    val durationSec: Long,
    val accountId: String?,
    val accountComponent: String?,
    val endedAtMs: Long
)

/**
 * Calls that just ended, shown in Recents from the app's own data until Android's call log has them (the user's idea,
 * 2026-12-02). Android adds its row a moment after the call, and Recents used to wait for it. Android's row always
 * takes over; the app's own copy is only there while Android does not have the call yet, so nothing is shown twice.
 */
internal object JustEndedCalls {
    // Android normally logs a call within seconds; a call it never logs is not shown for longer than this.
    private const val KEEP_MS = 2 * 60_000L
    private val calls = mutableListOf<EndedCall>()

    fun add(call: EndedCall) = synchronized(calls) {
        calls.removeAll { it.number == call.number && it.startedAtMs == call.startedAtMs }
        calls.add(call)
    }

    /** The ended calls Android's call log does not show yet. The ones it shows ([isLogged]), or older ones, are dropped. */
    fun notLoggedYet(nowMs: Long, isLogged: (EndedCall) -> Boolean): List<EndedCall> = synchronized(calls) {
        calls.removeAll { isLogged(it) || nowMs - it.endedAtMs >= KEEP_MS }
        calls.toList()
    }

    fun clearForTest() = synchronized(calls) { calls.clear() }
}

/** The type Android will log for the call, or null when its direction is not known. Declined counts as missed. */
internal fun endedCallType(direction: String, connected: Boolean): CallType? = when (direction) {
    "OUTGOING" -> CallType.OUTGOING
    "INCOMING" -> if (connected) CallType.INCOMING else CallType.MISSED
    else -> null
}

/** True when a call-log row that started at [loggedStartMs] is the call that started at [startedAtMs]. */
internal fun isSameCallStart(startedAtMs: Long, loggedStartMs: Long): Boolean = abs(loggedStartMs - startedAtMs) <= 10_000L
