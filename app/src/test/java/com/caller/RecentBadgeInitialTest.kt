package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

// The user 2026-12-04: the letters in the Recents circles sat low (H) or looked heavy at the top left (R). Only the rule
// and the ink measurement can run here; the glyph itself is measured on the phone, in the phone's own font.
class RecentBadgeInitialTest {
    @Test
    fun aLetterWhoseInkIsCentredIsPlacedByItsOutline() {
        assertEquals(10f, opticalAnchor(10f, 10f, 2f), 0.001f)
    }

    @Test
    fun theAnchorMovesHalfWayToTheInkButNoFurtherThanTheLimit() {
        assertEquals("half way", 9.25f, opticalAnchor(10f, 8.5f, 2f), 0.001f)
        assertEquals("held at the limit", 8f, opticalAnchor(10f, 4f, 2f), 0.001f)
        assertEquals("the other way too", 12f, opticalAnchor(10f, 20f, 2f), 0.001f)
    }

    @Test
    fun theInkCentreIsWeightedByOpacity() {
        // 4x2 image, row bytes 8 (padded like a bitmap row): one solid pixel at (0,0) and a half one at (3,1).
        val alpha = ByteArray(16)
        alpha[0] = 0xFF.toByte()
        alpha[8 + 3] = 0x80.toByte()
        val (x, y) = inkCentre(alpha, 4, 2, 8)!!
        val w = 255.0 + 128.0
        assertEquals(((255 * 0.5 + 128 * 3.5) / w).toFloat(), x, 0.001f)
        assertEquals(((255 * 0.5 + 128 * 1.5) / w).toFloat(), y, 0.001f)
        assertNull("nothing drawn", inkCentre(ByteArray(16), 4, 2, 8))
    }

    @Test
    fun anLShapedLetterHasItsInkLowAndLeftOfItsOutlineCentre() {
        // A 10x10 "L": the upright at the left, the foot at the bottom.
        val alpha = ByteArray(100)
        for (y in 0 until 10) alpha[y * 10] = 0xFF.toByte()
        for (x in 0 until 10) alpha[9 * 10 + x] = 0xFF.toByte()
        val (x, y) = inkCentre(alpha, 10, 10, 10)!!
        assertTrue("left of 5: $x", x < 5f)
        assertTrue("below 5: $y", y > 5f)
    }

    // Measured from the user's screenshot of 2026-12-03 20:40 (720 px wide, circles about 102 px, letter about 61.7 px):
    // each letter's outline centre and ink centre, in px from the circle's centre (+x right, +y down). A cross-check of the
    // rule, not numbers the app uses: after the move every letter's outline centre ends within 1 px of the circle's centre.
    @Test
    fun theLettersFromTheUsersScreenshotEndWithin1PxOfTheCircleCentre() {
        val limit = 0.035f * 61.7f
        val fixture = mapOf(
            'S' to floatArrayOf(0.0f, 2.5f, 0.5f, 2.8f),
            'H' to floatArrayOf(-1.0f, 2.5f, -0.6f, 2.4f),
            'R' to floatArrayOf(0.5f, 2.5f, -1.0f, 1.1f),
            'U' to floatArrayOf(0.0f, 3.0f, -0.3f, 4.2f)
        )
        for ((letter, m) in fixture) {
            val moveX = -opticalAnchor(m[0], m[2], limit)
            val moveY = -opticalAnchor(m[1], m[3], limit)
            val outlineAfterX = m[0] + moveX
            val outlineAfterY = m[1] + moveY
            assertTrue("$letter outline x after: $outlineAfterX", abs(outlineAfterX) <= 1f)
            assertTrue("$letter outline y after: $outlineAfterY", abs(outlineAfterY) <= 1f)
            assertTrue("$letter moves up (it sat low): $moveY", moveY < -1.5f)
        }
    }
}
