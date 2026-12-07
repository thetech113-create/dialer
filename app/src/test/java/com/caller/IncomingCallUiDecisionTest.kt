package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Full screen for an incoming call only in the dialer, on the home screen, when locked or with the screen off. */
class IncomingCallUiDecisionTest {
    private fun decide(
        foreground: String,
        locked: Boolean = false,
        interactive: Boolean = true
    ) = resolveIncomingCallUiDecision(
        foregroundPackage = foreground,
        myPackage = "com.caller",
        defaultDialerPackage = "com.caller",
        launcherPackage = "com.miui.home",
        isDeviceLocked = locked,
        isScreenInteractive = interactive
    )

    @Test
    fun anotherAppInFrontKeepsTheBannerOnly() {
        val decision = decide("com.whatsapp")
        assertFalse(decision.allowFullScreen)
        assertEquals("third_party_foreground", decision.reason)
    }

    @Test
    fun unknownForegroundKeepsTheBannerOnly() {
        assertFalse(decide("").allowFullScreen)
    }

    @Test
    fun dialerAndHomeScreenGetTheFullScreen() {
        assertTrue(decide("com.caller").allowFullScreen)
        assertTrue(decide("com.miui.home").allowFullScreen)
    }

    @Test
    fun lockedOrScreenOffGetsTheFullScreenEvenWithAnotherAppLastInFront() {
        assertTrue(decide("com.whatsapp", locked = true).allowFullScreen)
        assertTrue(decide("com.whatsapp", interactive = false).allowFullScreen)
    }

    // The user 2026-12-07 (log 13:06:13): in YouTube, the full call screen opened because the last app to come to the
    // front was the home screen. Now an app is in front only if it has not been paused or stopped since.
    private val launcher = "com.miui.home" // the home screen decide() uses
    private val youtube = "com.google.android.youtube"
    private fun resumed(pkg: String, cls: String = "Main") = ActivityEvent(pkg, cls, 1)
    private fun paused(pkg: String, cls: String = "Main") = ActivityEvent(pkg, cls, 2)
    private fun stopped(pkg: String, cls: String = "Main") = ActivityEvent(pkg, cls, 23)

    @Test
    fun aHomeScreenThatWentToTheBackgroundIsNotTheHomeScreen() {
        val reading = foregroundFromEvents(listOf(resumed(youtube), paused(youtube), resumed(launcher), paused(launcher)), launcher)
        assertEquals("unknown, so no full screen", "", reading.pkg)
        assertEquals("unknown_foreground", decide(reading.pkg).reason)
        assertFalse(decide(reading.pkg).allowFullScreen)
    }

    @Test
    fun anAppStillResumedWinsOverTheHomeScreen() {
        val reading = foregroundFromEvents(listOf(resumed(launcher), resumed(youtube)), launcher)
        assertEquals(youtube, reading.pkg)
        assertFalse(decide(reading.pkg).allowFullScreen)
    }

    @Test
    fun theHomeScreenOnlyCountsWhenItIsTheOnlyOneInFront() {
        val home = foregroundFromEvents(listOf(resumed(youtube), paused(youtube), stopped(youtube), resumed(launcher)), launcher)
        assertEquals(launcher, home.pkg)
        assertTrue(decide(home.pkg).allowFullScreen)
        // The order of Android's own events decides, not when they happened.
        val reopened = foregroundFromEvents(listOf(resumed(launcher), paused(launcher), resumed(youtube)), launcher)
        assertEquals(youtube, reopened.pkg)
    }

    @Test
    fun noEventsMeansUnknown() {
        assertEquals("", foregroundFromEvents(emptyList(), launcher).pkg)
    }
}
