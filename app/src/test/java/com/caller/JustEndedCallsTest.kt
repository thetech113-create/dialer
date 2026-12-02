package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

// The user's idea 2026-12-02: when a call ends, Recents shows it at once from the app's own data, and Android's call
// log takes over when it has the call. Both are there, so nothing is lost and nothing is shown twice.
class JustEndedCallsTest {
    private val start = 1_000_000_000L
    private fun ended(number: String = "9876543210", endedAt: Long = start + 30_000) =
        EndedCall(number, start, CallType.INCOMING, 30, "sim1", "component", endedAt)

    @Before
    fun clear() = JustEndedCalls.clearForTest()

    @Test
    fun anEndedCallIsShownUntilAndroidHasIt() {
        JustEndedCalls.add(ended())
        assertEquals(1, JustEndedCalls.notLoggedYet(start + 31_000) { false }.size)
        assertEquals("Android's row takes over", 0, JustEndedCalls.notLoggedYet(start + 32_000) { true }.size)
        assertEquals("and the app's own copy is gone for good", 0, JustEndedCalls.notLoggedYet(start + 33_000) { false }.size)
    }

    @Test
    fun anEndedCallAndroidNeverLogsGoesAfterTwoMinutes() {
        JustEndedCalls.add(ended())
        assertEquals(1, JustEndedCalls.notLoggedYet(start + 30_000 + 119_000) { false }.size)
        assertEquals(0, JustEndedCalls.notLoggedYet(start + 30_000 + 120_000) { false }.size)
    }

    @Test
    fun theSameCallIsKeptOnce() {
        JustEndedCalls.add(ended())
        JustEndedCalls.add(ended())
        JustEndedCalls.add(ended(number = "9000000000"))
        assertEquals(2, JustEndedCalls.notLoggedYet(start + 31_000) { false }.size)
    }

    @Test
    fun theTypeIsTheOneAndroidWillLog() {
        assertEquals(CallType.OUTGOING, endedCallType("OUTGOING", connected = false))
        assertEquals(CallType.OUTGOING, endedCallType("OUTGOING", connected = true))
        assertEquals(CallType.INCOMING, endedCallType("INCOMING", connected = true))
        assertEquals("not answered, or declined", CallType.MISSED, endedCallType("INCOMING", connected = false))
        assertNull("not known: nothing is guessed", endedCallType("UNKNOWN", connected = true))
    }

    @Test
    fun androidsRowIsTheSameCallWhenItStartedWithinTenSeconds() {
        assertTrue(isSameCallStart(start, start))
        assertTrue(isSameCallStart(start, start + 10_000))
        assertTrue(isSameCallStart(start, start - 10_000))
        assertEquals("an earlier call with the same person", false, isSameCallStart(start, start - 60_000))
    }

    // The 1.5 s wait after a call only waited for Android; the call now shows without it.
    @Test
    fun recentsIsReloadedAtOnceWhenACallEnds() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText()
        val finish = code.substringAfter("\"FINISH_CALL_ACTIVITY\" -> {").substringBefore("return")
        assertTrue(finish.contains("refreshRecentCalls(withDelay = false)"))
        val openRecents = code.substringAfter("\"OPEN_RECENTS\" -> {").substringBefore("POWER_END_RECOVERY_ACTION ->")
        assertTrue(openRecents.contains("refreshRecentCalls(withDelay = false)"))
        assertTrue(code.contains("JustEndedCalls.notLoggedYet("))
        val service = File(folder, "MyInCallService.kt").readText()
        assertTrue(service.contains("JustEndedCalls.add("))
    }
}
