package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// The user's report 2026-12-02: every unsaved +91 number showed "9" (the country code) in its circle.
class AvatarInitialTest {
    @Test
    fun aBareNumberGetsThePersonIconNotItsFirstDigit() {
        assertNull(avatarInitial("+91 74113 35816"))
        assertNull(avatarInitial("+912071210400"))
        assertNull(avatarInitial("09266106331"))
        assertNull(avatarInitial("199"))
        assertNull(avatarInitial(""))
    }

    // The user 2026-12-03: the letter in the person screen's big circle was too small (the Recents size in a bigger circle).
    @Test
    fun theLetterAndIconGrowWithTheCircle() {
        assertEquals("Recents stays as it is", 22f, avatarLetterSp(54f), 0.01f)
        assertEquals(28f, avatarIconDp(54f), 0.01f)
        assertEquals("the person screen's 80 dp circle", 32.6f, avatarLetterSp(80f), 0.05f)
        assertEquals(41.5f, avatarIconDp(80f), 0.05f)
    }

    @Test
    fun aNameKeepsItsFirstLetter() {
        assertEquals('A', avatarInitial("appa"))
        assertEquals('N', avatarInitial("  Nagaraj"))
        assertEquals("a name that starts with a digit is unchanged", '1', avatarInitial("1mg Pharmacy"))
    }
}
