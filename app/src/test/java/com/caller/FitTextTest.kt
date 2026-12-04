package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// The user 2026-12-04: "180042512… (21)" in Recents; no "…" is allowed, everything shown in full. A line too long for its
// space gets smaller, just enough to fit.
class FitTextTest {
    // Text about 0.6 of its size wide per letter, like the digits of a phone number.
    private fun widthOf(letters: Int): (Float) -> Float = { size -> letters * size * 0.6f }

    @Test
    fun textThatFitsKeepsItsSize() {
        assertEquals(18f, fittedFontSize(18f, 14.4f, 200f, widthOf(10)), 0.001f)
    }

    @Test
    fun aLongNumberGetsJustSmallEnoughToFit() {
        // "18004251234 (21)": 16 letters at 18 sp is 172.8 wide; the space is 153.
        val size = fittedFontSize(18f, 14.4f, 153f, widthOf(16))
        assertTrue("fits: ${widthOf(16)(size)}", widthOf(16)(size) <= 153f)
        assertTrue("only as small as needed: $size", size > 15.5f)
    }

    @Test
    fun itNeverGoesBelowTheSmallestSize() {
        assertEquals(14.4f, fittedFontSize(18f, 14.4f, 100f, widthOf(40)), 0.001f)
    }

    @Test
    fun anUnevenWidthStillEndsAtASizeThatFits() {
        // Width not exactly in step with size (font hinting): the first guess is too wide, so it steps down.
        val width: (Float) -> Float = { size -> 16 * size * 0.6f + 3f }
        val size = fittedFontSize(18f, 14.4f, 153f, width)
        assertTrue(width(size) <= 153f)
    }
}
