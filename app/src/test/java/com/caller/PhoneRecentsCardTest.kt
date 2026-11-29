package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneRecentsCardTest {
    private val phoneTasks = listOf(
        CallActivity::class.java.name,
        MainActivity::class.java.name,
        "com.caller.PhoneLauncherAlias"
    )

    @Test
    fun callScreenInFrontHidesOnlyTheMainCard() {
        assertEquals(listOf(false, true, true), phoneTasks.map { hiddenFromRecents(it, PhoneScreen.CALL) })
    }

    @Test
    fun mainScreenInFrontHidesOnlyTheCallCard() {
        assertEquals(listOf(true, false, false), phoneTasks.map { hiddenFromRecents(it, PhoneScreen.MAIN) })
    }

    @Test
    fun otherTasksAreLeftAlone() {
        assertNull(hiddenFromRecents(MessagingActivity::class.java.name, PhoneScreen.CALL))
        assertNull(hiddenFromRecents(WidgetCallActivity::class.java.name, PhoneScreen.MAIN))
        assertNull(hiddenFromRecents("", PhoneScreen.CALL))
    }
}
