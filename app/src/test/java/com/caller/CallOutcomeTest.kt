package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The user's request 2026-12-03: not just "Didn't connect" or "Missed call", but what happened, why and when, for every
// kind of call. Android's call log keeps none of this; the app records Telecom's disconnect cause when a call ends.
class CallOutcomeTest {
    private val start = 1_000_000_000L
    private fun rec(
        outgoing: Boolean,
        code: Int,
        connectAfterSec: Long? = null,
        endAfterSec: Long = 30,
        label: String = "",
        description: String = "",
        reason: String = ""
    ) = CallOutcomeRecord(
        number = "9876543210",
        startedAtMs = start,
        outgoing = outgoing,
        connectedAtMs = connectAfterSec?.let { start + it * 1000 } ?: 0L,
        endedAtMs = start + endAfterSec * 1000,
        causeCode = code,
        causeLabel = label,
        causeDescription = description,
        causeReason = reason
    )

    // Telecom's DisconnectCause codes.
    private val ERROR = 1; private val LOCAL = 2; private val REMOTE = 3; private val CANCELED = 4; private val MISSED = 5
    private val REJECTED = 6; private val BUSY = 7; private val RESTRICTED = 8; private val OTHER = 9
    private val ANSWERED_ELSEWHERE = 11

    @Test
    fun outgoingCallsThatDidNotConnectSayWhy() {
        assertEquals("Busy", describeCallOutcome(rec(true, BUSY, endAfterSec = 4)).short)
        assertEquals("Declined", describeCallOutcome(rec(true, REJECTED)).short)
        assertEquals("they ended it, or no answer", "Not answered", describeCallOutcome(rec(true, REMOTE, endAfterSec = 45)).short)
        assertEquals("Cancelled by you", describeCallOutcome(rec(true, LOCAL, endAfterSec = 8)).short)
        assertEquals("Cancelled by you", describeCallOutcome(rec(true, CANCELED, endAfterSec = 3)).short)
        assertEquals("Couldn't connect", describeCallOutcome(rec(true, ERROR)).short)
        assertEquals("Not allowed (restricted)", describeCallOutcome(rec(true, RESTRICTED)).short)
        assertEquals("Didn't connect", describeCallOutcome(rec(true, OTHER)).short)
    }

    @Test
    fun incomingCallsThatWereNotAnsweredSayWhy() {
        assertEquals("Declined by you", describeCallOutcome(rec(false, REJECTED, endAfterSec = 6)).short)
        assertEquals("Declined by you", describeCallOutcome(rec(false, LOCAL, endAfterSec = 6)).short)
        assertEquals("Missed", describeCallOutcome(rec(false, MISSED, endAfterSec = 23)).short)
        assertEquals("Missed", describeCallOutcome(rec(false, REMOTE, endAfterSec = 23)).short)
        assertEquals("Answered on another device", describeCallOutcome(rec(false, ANSWERED_ELSEWHERE)).short)
    }

    // The user 2026-12-03: every Recents row the same size, so its line says only how long; the person's history keeps who
    // ended it.
    @Test
    fun answeredCallsSayHowLongInRecentsAndWhoEndedThemInTheHistory() {
        val hungUp = describeCallOutcome(rec(true, LOCAL, connectAfterSec = 10, endAfterSec = 135))
        assertEquals("Talked 2 min 5 sec", hungUp.short)
        assertTrue(hungUp.detail, hungUp.detail.endsWith("You hung up"))
        val theyHungUp = describeCallOutcome(rec(false, REMOTE, connectAfterSec = 5, endAfterSec = 17))
        assertEquals("Talked 12 sec", theyHungUp.short)
        assertTrue(theyHungUp.detail, theyHungUp.detail.endsWith("They hung up"))
        val dropped = describeCallOutcome(rec(true, ERROR, connectAfterSec = 5, endAfterSec = 45))
        assertEquals("Talked 40 sec", dropped.short)
        assertTrue(dropped.detail, dropped.detail.endsWith("Call dropped"))
    }

    @Test
    fun theDetailSaysHowLongItRangAndWhatThePhoneSaid() {
        val missed = describeCallOutcome(rec(false, MISSED, endAfterSec = 23))
        assertEquals("only what is certain: the caller or the network ended it", "Rang 23 sec · Not answered", missed.detail)
        val talked = describeCallOutcome(rec(false, REMOTE, connectAfterSec = 6, endAfterSec = 18))
        assertEquals("Answered after 6 sec · Talked 12 sec · They hung up", talked.detail)
        val failed = describeCallOutcome(rec(true, ERROR, endAfterSec = 2, description = "Number not reachable", reason = "IMS_SIP_NOT_FOUND"))
        assertEquals("Couldn't connect", failed.short)
        assertTrue(failed.detail, failed.detail.contains("Phone says: Number not reachable"))
        // The user 2026-12-03: "Reason: Oplus_LocalQuickDisconnected, LOCAL" is not for people; it stays in the log only.
        assertEquals(false, failed.detail.contains("IMS_SIP_NOT_FOUND"))
        val oppo = describeCallOutcome(rec(false, LOCAL, connectAfterSec = 6, endAfterSec = 238, reason = "Oplus_LocalQuickDisconnected, LOCAL"))
        assertEquals("Answered after 6 sec · Talked 3 min 52 sec · You hung up", oppo.detail)
        val cancelled = describeCallOutcome(rec(true, LOCAL, endAfterSec = 8))
        assertEquals("Waited 8 sec · You ended it before it was answered", cancelled.detail)
    }

    @Test
    fun aRecordIsFoundForTheSameNumberAndStartOnly() {
        val r = rec(false, MISSED)
        val records = listOf(r)
        val key: (String) -> String = { it.filter(Char::isDigit).takeLast(10) }
        assertEquals(r, findCallOutcome(records, "+91 98765 43210", start + 3_000, key))
        assertNull("another call with the same person", findCallOutcome(records, "+91 98765 43210", start - 60_000, key))
        assertNull("another person", findCallOutcome(records, "9000000000", start, key))
    }
}
