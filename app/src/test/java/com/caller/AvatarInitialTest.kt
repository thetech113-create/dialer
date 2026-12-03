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

    // The user 2026-12-03: the letter and the person icon were too small for their circle. The circles keep their size
    // (Recents 54 dp, Contacts 48 dp, the person screen 80 dp); the letter is 0.6 and the icon 0.65 of the circle.
    @Test
    fun theLetterAndIconFillTheCircle() {
        assertEquals("Recents letter (was 22)", 32.4f, avatarLetterSp(54f), 0.05f)
        assertEquals("Recents icon (was 28)", 35.1f, avatarIconDp(54f), 0.05f)
        assertEquals("Contacts letter (was 20)", 28.8f, avatarLetterSp(48f), 0.05f)
        assertEquals("Contacts icon (was 24)", 31.2f, avatarIconDp(48f), 0.05f)
        assertEquals("the person screen", 48f, avatarLetterSp(80f), 0.05f)
    }

    @Test
    fun aNameKeepsItsFirstLetter() {
        assertEquals('A', avatarInitial("appa"))
        assertEquals('N', avatarInitial("  Nagaraj"))
        assertEquals("a name that starts with a digit is unchanged", '1', avatarInitial("1mg Pharmacy"))
    }
}
