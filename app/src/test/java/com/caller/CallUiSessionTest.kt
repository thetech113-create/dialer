package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class CallUiSessionTest {
    @Test
    fun staleEndCannotDisconnectTheResumedCallerOrConference() {
        assertFalse(disconnectMatchesDisplayedCall("second", "first", 1))
        assertFalse(disconnectMatchesDisplayedCall("child", "conference", 1))
        assertFalse(disconnectMatchesDisplayedCall("", "second", 2))
        assertTrue(disconnectMatchesDisplayedCall("second", "second", 2))
        assertTrue(disconnectMatchesDisplayedCall("", "first", 1))
    }

    @Test
    fun resumedCallContinuesItsOwnTalkTimeExcludingHold() {
        val first = CallState(primaryCallId = "first", primaryState = "HOLDING", callStartTime = 1000L,
            primaryTalkDurationMillis = 183141L, stateSnapshotTimeMillis = 300000L)
        val second = CallState(primaryCallId = "second", isTerminal = true, finalDurationMillis = 19156L)
        assertEquals(19156L, callDurationForDisplay(second, 301000L, 0L))
        assertEquals(183141L, callDurationForDisplay(first, 301000L, 0L))
        val resumed = first.copy(primaryState = "ACTIVE", primaryTalkTimerRunning = true)
        assertEquals(184141L, callDurationForDisplay(resumed, 301000L, 0L))
    }

    @Test
    fun everyNewSessionHasItsOwnId() {
        val ids = (1..200).map { newCallUiSessionId() }.toSet()
        assertEquals(200, ids.size)
        assertTrue(ids.all { it.isNotBlank() })
    }

    @Test
    fun aScreenIsResetWhenAnotherKnownSessionArrives() {
        assertTrue(callUiSessionChanged(ownSessionId = "a1b2c3d4", incomingSessionId = "e5f6a7b8"))
    }

    @Test
    fun theSameSessionKeepsItsScreen() {
        assertFalse(callUiSessionChanged("a1b2c3d4", "a1b2c3d4"))
    }

    @Test
    fun anUnknownSessionNeverResetsAScreen() {
        // A launch that carries no id, or a screen that has not learned its id yet, behaves as before.
        assertFalse(callUiSessionChanged("a1b2c3d4", ""))
        assertFalse(callUiSessionChanged("", "e5f6a7b8"))
        assertFalse(callUiSessionChanged("", ""))
    }

    @Test
    fun aSnapshotOfAnOlderSessionDoesNotSeedANewCallScreen() {
        assertFalse(stickySnapshotBelongsToSession(snapshotSessionId = "a1b2c3d4", ownSessionId = "e5f6a7b8"))
    }

    @Test
    fun aSnapshotOfTheSameSessionSeedsItsScreen() {
        assertTrue(stickySnapshotBelongsToSession("a1b2c3d4", "a1b2c3d4"))
    }

    @Test
    fun aSnapshotOrScreenWithNoSessionIsStillAllowed() {
        assertTrue(stickySnapshotBelongsToSession("", "e5f6a7b8"))
        assertTrue(stickySnapshotBelongsToSession("a1b2c3d4", ""))
        assertTrue(stickySnapshotBelongsToSession("", ""))
    }

    @Test
    fun twoCallsInARowAreTwoSessionsAndTheSecondDoesNotInheritTheFirst() {
        // First call: screen opened for session 1. It ends. A second call is added: the service mints session 2.
        val first = newCallUiSessionId()
        val second = newCallUiSessionId()
        assertNotEquals(first, second)
        assertTrue("the old screen must reset for the new call", callUiSessionChanged(first, second))
        assertFalse("the first call's snapshot must not seed the second call", stickySnapshotBelongsToSession(first, second))
    }
}

/**
 * 2026-11-23: a dial the network refused (*#2864#*#*) left the call screen on "Ending": the phone still reported a live
 * call when the screen checked once after the end, and nothing checked again. The screen now waits until it clears.
 */
class CallEndWaitTest {
    @Test
    fun keepsCheckingUntilThePhoneReportsNoCall() = runBlocking {
        var checks = 0
        awaitNoLiveCall(isLive = { ++checks < 4 }, pollMs = 1L)
        assertEquals(4, checks)
    }

    @Test
    fun returnsAtOnceWhenNoCall() = runBlocking {
        var checks = 0
        awaitNoLiveCall(isLive = { checks++; false }, pollMs = 1L)
        assertEquals(1, checks)
    }
}
