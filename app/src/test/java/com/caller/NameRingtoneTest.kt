package com.caller

import org.junit.Assert.*
import org.junit.Test

class NameRingtoneTest {
    @Test fun onlySavedNamesReplaceRinging() {
        assertEquals("Rahul", ringtoneName(true, " Rahul "))
        assertNull(ringtoneName(false, "Rahul"))
        assertNull(ringtoneName(true, null))
        assertNull(ringtoneName(true, " "))
        assertNull(ringtoneName(true, "+91 9988776655"))
        assertNull(ringtoneName(true, "Unknown"))
    }

    @Test fun melodyRepeatsAfterThreeNames() {
        assertTrue(namePitch(1) > namePitch(0))
        assertTrue(namePitch(2) < namePitch(1))
        assertEquals(namePitch(0), namePitch(3))
        assertTrue(namePause(2) > namePause(0))
    }

    @Test fun voiceBranchReturnsBeforeOtherSoundsAndResetsOnStop() {
        val dir = java.io.File("src/main/java/com/caller")
        val service = dir.resolve("MyInCallService.kt").readText()
        val ring = service.substringAfter("private fun playIncomingRingtoneIfNeeded(")
        val voice = ring.indexOf("CallerAnnouncementManager.startNameRingtone")
        assertTrue(voice > ring.indexOf("ringerMode != AudioManager.RINGER_MODE_NORMAL"))
        val exit = ring.indexOf("return", voice)
        assertTrue(exit in (voice + 1) until ring.indexOf("CallerAnnouncementManager.announceIncomingCaller"))
        assertTrue(exit < ring.indexOf("startSystemRingtone("))
        assertTrue(ring.substringAfter("private fun stopIncomingRingtone(").contains("nameRingtonePlaying = false"))
        val manager = dir.resolve("CallerAnnouncementManager.kt").readText()
        assertTrue(manager.substringAfter("fun announceIncomingCaller(")
            .substringBefore("val resolvedContactName").contains("isNameRingtoneEnabled(appCtx)"))
    }

    @Test fun refreshingIncomingNotificationCannotSilenceTheVoice() {
        val service = java.io.File("src/main/java/com/caller/MyInCallService.kt").readText()
        assertFalse(service.contains("silenceMainActivityRingtone()"))
        val mute = service.substringAfter("override fun onSilenceRinger()").substringBefore("\n            }")
        assertTrue(mute.contains("markSilenced = true"))
        assertTrue(mute.contains("Intent(\"SILENCE_RINGTONE\")"))
    }
}
