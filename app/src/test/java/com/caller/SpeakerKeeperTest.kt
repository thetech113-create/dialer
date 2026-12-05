package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The user 2026-12-05: fix the speaker going off by itself. Logs 2026-12-04/05 showed speaker -> earpiece with
// askedByApp=false while the user wanted the speaker, with the phone away from the ear.
class SpeakerKeeperTest {
    private val earpiece = 1
    private val bluetooth = 2
    private val wired = 4
    private val speaker = 8
    private val wiredOrEarpiece = 5

    private fun keeperWithSpeakerOn() = SpeakerKeeper().apply { userChose(speaker) }

    @Test
    fun theSpeakerSwitchedOffByThePhoneComesBackWhenThePhoneIsNotAtTheEar() {
        val keeper = keeperWithSpeakerOn()
        // 2026-12-04 19:42:59: speaker -> earpiece, not asked, proximity far, home screen.
        assertTrue(keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
        assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(near = false, screenOn = true, nowMs = 1_000L))
    }

    @Test
    fun atTheEarTheEarpieceStays() {
        val keeper = keeperWithSpeakerOn()
        // 2026-12-04 19:42:50: the same switch while the sensor said near.
        assertTrue(keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
        assertEquals(SpeakerKeeperDecision.AT_EAR, keeper.decide(near = true, screenOn = true, nowMs = 1_000L))
    }

    @Test
    fun withNoSensorReadingItRestoresOnlyWhileTheScreenIsOn() {
        val keeper = keeperWithSpeakerOn()
        assertEquals(SpeakerKeeperDecision.PROXIMITY_UNKNOWN, keeper.decide(near = null, screenOn = false, nowMs = 1_000L))
        assertEquals(SpeakerKeeperDecision.PROXIMITY_UNKNOWN, keeper.decide(near = null, screenOn = null, nowMs = 1_000L))
        assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(near = null, screenOn = true, nowMs = 1_000L))
    }

    @Test
    fun theUsersOwnChoicesAreNeverUndone() {
        val keeper = keeperWithSpeakerOn()
        assertFalse("the app asked (the user's speaker button)", keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = true))
        keeper.userChose(wiredOrEarpiece)
        assertFalse("the user turned the speaker off", keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
        assertFalse("never wanted", SpeakerKeeper().isUnwantedSwitch(speaker, earpiece, askedByApp = false))
    }

    @Test
    fun aHeadsetTakingTheCallEndsTheSpeakerWish() {
        val keeper = keeperWithSpeakerOn()
        assertFalse(keeper.isUnwantedSwitch(speaker, bluetooth, askedByApp = false))
        assertFalse("after the earbuds, the earpiece is not undone", keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
        val wiredKeeper = keeperWithSpeakerOn()
        assertFalse(wiredKeeper.isUnwantedSwitch(speaker, wired, askedByApp = false))
        assertFalse(wiredKeeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
    }

    @Test
    fun itStopsFightingAPhoneThatKeepsSwitchingItOff() {
        val keeper = keeperWithSpeakerOn()
        repeat(SPEAKER_RESTORE_LIMIT) { i ->
            assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(near = false, screenOn = true, nowMs = 1_000L + i * 2_000L))
        }
        assertEquals(SpeakerKeeperDecision.TOO_OFTEN, keeper.decide(near = false, screenOn = true, nowMs = 8_000L))
        // A minute later the protection is back (a long call can be switched again much later).
        assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(near = false, screenOn = true, nowMs = 1_000L + SPEAKER_RESTORE_WINDOW_MS + 5_000L))
    }

    @Test
    fun turningTheSpeakerOnAgainStartsCountingAfresh() {
        val keeper = keeperWithSpeakerOn()
        repeat(SPEAKER_RESTORE_LIMIT) { keeper.decide(near = false, screenOn = true, nowMs = 1_000L) }
        assertEquals(SpeakerKeeperDecision.TOO_OFTEN, keeper.decide(near = false, screenOn = true, nowMs = 2_000L))
        keeper.userChose(speaker)
        assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(near = false, screenOn = true, nowMs = 3_000L))
    }

    @Test
    fun aNewCallForgetsTheLastCallsChoice() {
        val keeper = keeperWithSpeakerOn()
        keeper.reset()
        assertFalse(keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
    }

    @Test
    fun theProximityRuleMatchesTheCallScreen() {
        assertTrue(proximityIsNear(0f, 5f))
        assertFalse(proximityIsNear(5f, 5f))
        assertFalse("far on a sensor with a long range", proximityIsNear(8f, 10f))
        assertTrue(proximityIsNear(3f, 10f))
    }
}
