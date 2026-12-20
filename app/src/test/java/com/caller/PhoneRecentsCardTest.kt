package com.caller

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneRecentsCardTest {
    private val phoneTasks = listOf(
        CallActivity::class.java.name,
        MainActivity::class.java.name,
        "com.caller.PhoneLauncherAlias"
    )

    @Test
    fun openingRecentsLeavesTheBubbleAndOnlyRemovingThePhoneCardTriggersRecovery() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val bubble = File(folder, "CallBubbleOverlay.kt").readText()
        assertFalse(bubble.contains("ACTION_CLOSE_SYSTEM_DIALOGS"))
        val screen = File(folder, "CallScreen.kt").readText()
        val pause = screen.substringAfter("override fun onPause()").substringBefore("super.onPause()")
        assertTrue(pause.contains("showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)"))
        val service = File(folder, "MyInCallService.kt").readText()
        val taskRemoval = service.substringAfter("override fun onTaskRemoved(").substringBefore("override fun onDestroy(")
        assertFalse(taskRemoval.contains("CallBubbleOverlay.hide("))
        val phoneCard = taskRemoval.substringAfter("if (removedTaskHeldCard(removedBase, phoneRecentsFront)) {")
            .substringAfter("if (hiddenFromRecents(removedBase, PhoneScreen.CALL) != null) {").substringBefore("}")
        assertTrue(phoneCard.contains("CallBubbleOverlay.onPhoneCardSwiped(this)"))
        assertTrue(phoneCard.contains("postDelayed(restoreAfterCardSwipe"))
        assertTrue(taskRemoval.contains("showCallBubbleIfNeeded("))
    }

    @Test
    fun restoreAfterSwipeWaitsOnlyWhileTheRemovedTaskIsStillListed() {
        assertTrue(waitForPhoneTaskRemoval(true, 250))
        assertFalse(waitForPhoneTaskRemoval(false, 250))
        assertFalse(waitForPhoneTaskRemoval(true, 1500))
    }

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

    @Test
    fun hiddenTaskRemovedByAndroidIsNotASwipe() {
        // Call ringing over the home screen: Android trims the hidden main task, the call screen holds the card.
        assertEquals(listOf(true, false, false), phoneTasks.map { removedTaskHeldCard(it, PhoneScreen.CALL) })
        assertEquals(listOf(false, true, true), phoneTasks.map { removedTaskHeldCard(it, PhoneScreen.MAIN) })
        assertEquals(listOf(true, true, true), phoneTasks.map { removedTaskHeldCard(it, null) })
        assertTrue(removedTaskHeldCard(MessagingActivity::class.java.name, PhoneScreen.CALL))
    }

    @Test
    fun onlyASwipedCardClosesTheCallScreen() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val service = File(folder, "MyInCallService.kt").readText().replace("\r\n", "\n")
        val removed = service.substringAfter("override fun onTaskRemoved(").substringBefore("acquireSurvivalWakeLockIfNeeded()")
        val guarded = removed.substringAfter("if (removedTaskHeldCard(removedBase, phoneRecentsFront)) {")
        assertTrue(guarded.contains("removePhoneTasks(this)"))
        assertTrue(guarded.contains("CallBubbleOverlay.isCallActivityVisible = false"))
        assertEquals(1, Regex("removePhoneTasks\\(").findAll(removed).count())
        val hostDestroyed = service.substringAfter("fun onCallUiHostDestroyed(").substringBefore("startNotificationRepost(")
        assertFalse(hostDestroyed.contains("isCallActivityVisible = false"))
    }
}
