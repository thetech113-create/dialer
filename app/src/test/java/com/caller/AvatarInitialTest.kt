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

    @Test
    fun aNameKeepsItsFirstLetter() {
        assertEquals('A', avatarInitial("appa"))
        assertEquals('N', avatarInitial("  Nagaraj"))
        assertEquals("a name that starts with a digit is unchanged", '1', avatarInitial("1mg Pharmacy"))
    }
}
