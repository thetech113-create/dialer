package com.caller

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeyPhoneTrialTest {
    @Test
    fun aQuietRecordingIsMadeLouderAndALoudOneIsNotMadeQuieter() {
        assertEquals(16_000, louder(shortArrayOf(100, -200, 50)).maxOf { kotlin.math.abs(it.toInt()) }, 200)
        assertArrayEquals(shortArrayOf(30_000, -5), louder(shortArrayOf(30_000, -5)))
        assertArrayEquals("silence", shortArrayOf(0, 0), louder(shortArrayOf(0, 0)))
    }

    private fun assertEquals(expected: Int, actual: Int, within: Int) =
        assertTrue("$actual", actual in expected - within..expected + within)

    // Android's recognizer takes 16-bit samples with the low byte first.
    @Test
    fun theSoundIsWrittenLowByteFirst() {
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0xFF.toByte(), 0xFF.toByte()), soundBytes(shortArrayOf(0x1234, -1)))
    }

    // Each setting is tried on its own, so that the result shows which one matters; the first is the way of 8.10.141.
    @Test
    fun theWaysAreAllDifferentAndStartWithTheOneThatFailed() {
        assertEquals(soundWays.size, soundWays.toSet().size)
        assertEquals(soundWays.size, soundWays.map { it.name }.toSet().size)
        val first = soundWays.first()
        assertTrue(first.segmented)
        assertFalse(first.louder || first.silenceAfter || first.offline || first.onDevice)
        assertTrue(soundWays.any { !it.segmented && !it.louder && !it.silenceAfter && !it.offline && !it.onDevice })
    }

    @Test
    fun theSummaryNamesTheWaysThatUnderstood() {
        val results = listOf(
            TrialResult("phone", "long", "", 7, false),
            TrialResult("phone", "single", "hey phone", null, false),
            TrialResult("mic", "single", "Hey, phone", null, false)
        )
        assertEquals("2 of 3 understood: phone single, mic single", trialSummary(results))
        assertEquals("0 of 1 understood", trialSummary(results.take(1)))
        assertFalse("the recognizer used its own microphone", TrialResult("mic", "single", "hey phone", null, true).understood)
    }
}
