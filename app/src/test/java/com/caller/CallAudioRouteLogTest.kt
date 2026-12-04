package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// The user 2026-12-04 (log 19:30:09): the speaker went off by itself while the call was in the background, and the log
// could not say who did it. Each route change now says whether the app asked for it.
class CallAudioRouteLogTest {
    private val earpiece = 1
    private val speaker = 8
    private val wiredOrEarpiece = 5

    @Test
    fun noLineWhenTheRouteDidNotChange() {
        assertNull(audioRouteChangeLine(speaker, speaker, null, null, null, null, true, "com.caller"))
    }

    @Test
    fun theSpeakerGoingOffWithoutAnAppRequestSaysSo() {
        val line = audioRouteChangeLine(speaker, earpiece, "call_screen_speaker_button", speaker, 81_000L, true, false, "com.google.android.youtube")
        assertEquals(
            "audio_route_change from=speaker to=earpiece askedByApp=false " +
                "lastAppRequest=call_screen_speaker_button:speaker:81000ms_ago proximity=near screenOn=false foreground=com.google.android.youtube",
            line
        )
    }

    @Test
    fun theSpeakerButtonTurningItOffIsTheApps() {
        // Off asks for "wired or earpiece"; Telecom then reports the earpiece.
        val line = audioRouteChangeLine(speaker, earpiece, "call_screen_speaker_button", wiredOrEarpiece, 400L, null, true, "com.caller")!!
        assertEquals(true, line.contains("askedByApp=true"))
        assertEquals(true, line.contains("proximity=not_watched"))
    }

    @Test
    fun anOldRequestDoesNotCount() {
        val line = audioRouteChangeLine(speaker, earpiece, "speaker_toggle", wiredOrEarpiece, APP_REQUEST_WINDOW_MS + 1, false, true, "")!!
        assertEquals(true, line.contains("askedByApp=false"))
        assertEquals(true, line.contains("foreground=unknown"))
    }

    @Test
    fun theFirstReportOfACallHasNoPreviousRoute() {
        val line = audioRouteChangeLine(null, earpiece, null, null, null, null, true, "com.caller")!!
        assertEquals(true, line.startsWith("audio_route_change from=unknown to=earpiece askedByApp=false lastAppRequest=none"))
    }
}
