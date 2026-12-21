package com.caller

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneRecentsCardTest {
    @Test
    fun outsideTouchGuardOnlyRestoresAnOngoingBackgroundCall() {
        val guard = RecentsTouchGuard()
        assertFalse(guard.begin(false))
        assertFalse(guard.detached)
        assertTrue(guard.begin(true))
        assertTrue(guard.detached)
        assertFalse(guard.begin(true))
        assertTrue(guard.finish(fullScreen = false, ongoing = true))
        assertFalse(guard.detached)
        assertFalse(guard.finish(fullScreen = false, ongoing = true))
        assertTrue(guard.begin(true))
        assertFalse(guard.finish(fullScreen = true, ongoing = true))
        assertTrue(guard.begin(true))
        assertFalse(guard.finish(fullScreen = false, ongoing = false))
        assertTrue(guard.begin(true))
        guard.reset()
        assertFalse(guard.finish(fullScreen = false, ongoing = true))
    }

    @Test
    fun touchGuardKeepsOnePhoneCardForEitherForegroundScreen() {
        for (front in listOf(PhoneScreen.MAIN, PhoneScreen.CALL)) {
            assertEquals(1, listOf("com.caller.MainActivity", "com.caller.CallActivity")
                .count { hiddenFromRecents(it, front) == false })
        }
    }

    private val phoneTasks = listOf(
        CallActivity::class.java.name,
        MainActivity::class.java.name,
        "com.caller.PhoneLauncherAlias"
    )

    @Test
    fun colorOsReturnWithoutCardSwipeMatchesRecordedGesturePairsOnlyAfterOverview() {
        // OPPO 19:40:12.115 -> 13.363 -> 13.451, then 19:40:36.531 -> 38.098 -> 38.245.
        for ((opened, next, duplicate) in listOf(Triple(12115L, 13363L, 13451L), Triple(36531L, 38098L, 38245L))) {
            val exit = isOverviewExitGesture(opened, next, callScreenUp = false, bubbleUp = false)
            assertFalse(isPairedOverviewExit(exit, 0L))
            assertTrue(isPairedOverviewExit(exit, duplicate - next))
            assertFalse(isPairedOverviewExit(false, duplicate - next))
        }
        assertFalse(isPairedOverviewExit(true, 501L))
    }

    @Test
    fun leavingOverviewForHomeRequiresANewGestureAndTheHomeActivity() {
        assertFalse(isOverviewExitGesture(0L, 1000L, false, false))
        assertFalse(isOverviewExitGesture(1000L, 1079L, false, false))
        assertFalse(isOverviewExitGesture(1000L, 4200L, true, false))
        assertFalse(isOverviewExitGesture(1000L, 4200L, false, true))
        assertTrue(isOverviewExitGesture(1000L, 4200L, false, false))
        val home = ActivityEvent("launcher", "Home", 1)
        val overview = ActivityEvent("launcher", "Overview", 1)
        fun homeVisible(vararg events: ActivityEvent) =
            resumedHomeAfterOverview(foregroundFromEvents(events.toList(), "launcher"), "launcher", "Home")
        assertFalse(homeVisible())
        assertFalse(homeVisible(overview))
        assertFalse(homeVisible(home, home.copy(type = 2)))
        assertFalse(homeVisible(home, overview))
        assertTrue(homeVisible(overview, home))
    }

    @Test
    fun directOverviewKeepsOneProtectedCardButHomeBubbleReplacesIt() {
        assertEquals(1, phoneTasks.count { hiddenFromRecents(it, PhoneScreen.CALL) == false })
        assertTrue(protectSwipeWithBubble(2, 1, bubbleOwnsCard = false))
        assertTrue(phoneTasks.all { hiddenFromRecents(it, PhoneScreen.BUBBLE) == true })
        assertTrue(phoneTasks.none { removedTaskHeldCard(it, PhoneScreen.BUBBLE) })
        assertNull(hiddenFromRecents(MessagingActivity::class.java.name, PhoneScreen.BUBBLE))
        assertFalse(protectSwipeWithBubble(2, 0, bubbleOwnsCard = true))
        assertTrue(protectSwipeWithBubble(2, 1, bubbleOwnsCard = true))
        assertTrue(protectSwipeWithBubble(1, 0, bubbleOwnsCard = false))
        assertFalse(protectSwipeWithBubble(0, 0, bubbleOwnsCard = false))
    }

    @Test
    fun returningToTheKeypadOrMessagesReleasesOnlyAnOngoingHiddenCall() {
        assertTrue(restoreBubbleOnFocus(100L, callVisible = false, ongoing = true))
        assertFalse(restoreBubbleOnFocus(100L, callVisible = true, ongoing = true))
        assertFalse(restoreBubbleOnFocus(100L, callVisible = false, ongoing = false))
        assertFalse(restoreBubbleOnFocus(0L, callVisible = false, ongoing = true))
    }

    @Test
    fun selectingAnAppAfterRecentsAllowsTheCallBubbleBack() {
        assertTrue(bubbleAppSelectedAfterRecents("com.example.maps", "com.example.home"))
        assertFalse(bubbleAppSelectedAfterRecents("com.example.home", "com.example.home"))
        assertFalse(bubbleAppSelectedAfterRecents("com.android.systemui", "com.example.home"))
        assertFalse(bubbleAppSelectedAfterRecents("", "com.example.home"))
        assertFalse(bubbleAppSelectedAfterRecents("com.example.maps", ""))
    }

    @Test
    fun homeAndBackClearRecentsBeforeTheFirstBubbleAttempt() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val screen = File(folder, "CallScreen.kt").readText()
        val home = screen.substringAfter("override fun onUserLeaveHint()").substringBefore("override fun onStop()")
        val clear = "CallBubbleOverlay.onUserLeftToHome()"
        assertTrue(home.indexOf(clear) in 0 until home.indexOf("CallBubbleOverlay.showFromCallActivityExit"))
        for (back in listOf("dispatcher_back", "back_press")) {
            val beforeBack = screen.substringBefore("backgroundCallUiDuringActiveCall(\"$back\")")
            assertTrue(beforeBack.trimEnd().endsWith(clear))
        }
        val stop = screen.substringAfter("override fun onStop()").substringBefore("override fun onBackPressed()")
        assertFalse(stop.contains(clear))
        val service = File(folder, "MyInCallService.kt").readText()
        val exit = service.substringAfter("fun onActivityLeftDuringCall(").substringBefore("ensureServiceExplicitlyStarted(")
        assertTrue(exit.contains("MainActivity.onUserLeaveHint") && exit.contains(clear))
    }

    @Test
    fun oppoProtectionRunsBeforeTaskRemovalAndAlsoBlocksQueuedWindowAttachment() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val bubble = File(folder, "CallBubbleOverlay.kt").readText()
        val receiver = bubble.substringAfter("private val recentsReceiver").substringBefore("fun watchRecents")
        assertTrue(receiver.contains("if (lastCardPossible) hide(ctx)"))
        val attach = bubble.substringAfter("fun show(").substringAfter("handler.post {").substringBefore("wm.addView")
        assertTrue(attach.contains("recentsOpenedAtMs != 0L && lastCardSwipePossible(context)"))
        val service = File(folder, "MyInCallService.kt").readText()
        assertTrue(service.substringAfter("override fun onTaskRemoved(").contains("postDelayed(restoreAfterCardRemoval"))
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
