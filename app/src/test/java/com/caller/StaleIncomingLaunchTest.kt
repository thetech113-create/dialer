package com.caller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleIncomingLaunchTest {
    @Test
    fun ringingScreenWithNoCallOnThePhoneIsRefused() {
        // 2026-11-28 18:28:50: a leftover launch opened "SAKET, ringing" while the phone had no call.
        assertTrue(isStaleIncomingLaunch(stateHint = "RINGING", phoneHasLiveCall = false))
    }

    @Test
    fun realRingingCallStillOpens() {
        assertFalse(isStaleIncomingLaunch(stateHint = "RINGING", phoneHasLiveCall = true))
    }

    @Test
    fun dialingLaunchIsLeftAlone() {
        // The widget opens the screen right after placeCall, before the phone may report the call.
        assertFalse(isStaleIncomingLaunch(stateHint = "DIALING", phoneHasLiveCall = false))
        assertFalse(isStaleIncomingLaunch(stateHint = null, phoneHasLiveCall = false))
    }
}

class StaleCallScreenLaunchTest {
    @Test
    fun requestFromAnEarlierCallSessionIsRefused() {
        // The 18:28:50 case after a restart: the old notification carries the 15:54 call's session.
        assertTrue(isStaleCallScreenLaunch("RINGING", phoneHasLiveCall = false, launchSessionId = "s_old", currentSessionId = ""))
        // Even while another (real) call is live, a request stamped for an older session does not open.
        assertTrue(isStaleCallScreenLaunch("ACTIVE", phoneHasLiveCall = true, launchSessionId = "s_old", currentSessionId = "s_new"))
    }

    @Test
    fun requestOfTheCurrentSessionWithNoCallIsRefused() {
        assertTrue(isStaleCallScreenLaunch("ACTIVE", phoneHasLiveCall = false, launchSessionId = "s1", currentSessionId = "s1"))
    }

    @Test
    fun currentCallStillOpens() {
        assertFalse(isStaleCallScreenLaunch("RINGING", phoneHasLiveCall = true, launchSessionId = "s1", currentSessionId = "s1"))
        assertFalse(isStaleCallScreenLaunch("ACTIVE", phoneHasLiveCall = true, launchSessionId = "s1", currentSessionId = "s1"))
    }

    @Test
    fun widgetLaunchWithoutSessionIsLeftAlone() {
        // Right after the widget places a call, before the phone reports it.
        assertFalse(isStaleCallScreenLaunch("DIALING", phoneHasLiveCall = false, launchSessionId = null, currentSessionId = ""))
    }
}

class AnotherDialersCallTest {
    @Test
    fun launchWhileTheSystemDialerHoldsTheCallIsRefused() {
        // 2026-11-29 18:26:32: updated during a call, the system dialer had it; POST_CALL (no hint) opened "Dialling".
        assertTrue(isLaunchForAnotherDialersCall(stateHint = null, phoneHasLiveCall = true, boundByTelecom = false))
        assertTrue(isLaunchForAnotherDialersCall("ACTIVE", phoneHasLiveCall = true, boundByTelecom = false))
        assertTrue(isLaunchForAnotherDialersCall("RINGING", phoneHasLiveCall = true, boundByTelecom = false))
    }

    @Test
    fun thisAppsOwnCallStillOpens() {
        for (hint in listOf(null, "RINGING", "DIALING", "ACTIVE", "HOLDING")) {
            assertFalse(isLaunchForAnotherDialersCall(hint, phoneHasLiveCall = true, boundByTelecom = true))
        }
    }

    @Test
    fun widgetDialBeforeTelecomBindsStillOpens() {
        assertFalse(isLaunchForAnotherDialersCall("DIALING", phoneHasLiveCall = true, boundByTelecom = false))
    }

    @Test
    fun noCallIsNobodysCall() {
        assertFalse(isCallHeldByAnotherDialer(phoneHasLiveCall = false, boundByTelecom = false))
    }
}

class PostCallPopUpTest {
    private val postCall = "android.telecom.action.POST_CALL"

    @Test
    fun callEndedFromTheBubbleOpensNoScreen() {
        // 2026-11-28 21:20:51 and 22:01:37: hanging up on the bubble opened the full call screen for a moment.
        assertTrue(isUnwantedPostCallPopUp(postCall, screenWasHidden = true))
    }

    @Test
    fun callEndedOnTheCallScreenIsLeftAlone() {
        assertFalse(isUnwantedPostCallPopUp(postCall, screenWasHidden = false))
    }

    @Test
    fun otherLaunchesAreLeftAlone() {
        assertFalse(isUnwantedPostCallPopUp(CALL_UI_ACTION_WAKE, screenWasHidden = true))
        assertFalse(isUnwantedPostCallPopUp(null, screenWasHidden = true))
    }
}
