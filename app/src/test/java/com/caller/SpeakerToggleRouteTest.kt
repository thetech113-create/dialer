package com.caller

import android.telecom.CallAudioState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertNull
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * Audit F-CALL-1: turning the speaker off asked Telecom for ROUTE_EARPIECE. With a wired headset plugged in, Telecom
 * removes the earpiece route (CallAudioRouteStateMachine, CONNECT_WIRED_HEADSET) and logs "Ignoring switch to earpiece
 * command. Not available.", so the call stayed on the loudspeaker. ROUTE_WIRED_OR_EARPIECE lets Telecom pick the
 * headset when one is plugged in and the earpiece otherwise.
 */
class SpeakerToggleRouteTest {
    @Test
    fun speakerOnAsksForTheSpeaker() {
        assertEquals(CallAudioState.ROUTE_SPEAKER, speakerToggleRoute(speakerOn = true))
    }

    @Test
    fun speakerOffAsksForHeadsetOrEarpieceNotEarpieceOnly() {
        assertEquals(CallAudioState.ROUTE_WIRED_OR_EARPIECE, speakerToggleRoute(speakerOn = false))
    }
}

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

    // The user 2026-12-05: the call sound went up by itself. The app set the call volume to maximum at every call start.
    @Test
    fun theAppDoesNotRaiseTheCallVolumeWhenACallStarts() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val service = File(folder, "MyInCallService.kt").readText()
        val added = service.substringAfter("override fun onCallAdded(call: Call)").substringBefore("override fun onCallRemoved(")
        assertEquals("no volume change when a call is added", false, added.contains("setStreamVolume"))
    }
}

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

// The user 2026-12-09: muting worked, but the call notification did not show it, it had no Speaker button, and the
// floating call pill had neither button.
class CallAudioButtonsTest {
    private val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
    private val service = File(folder, "MyInCallService.kt").readText()
    private val bubble = File(folder, "CallBubbleOverlay.kt").readText()

    @Test
    fun theNotificationIsRebuiltWhenMuteOrSpeakerChanges() {
        // The refresh loop skips a rebuild while this key is unchanged; without mute and speaker in it, "Mute" stayed.
        val key = service.substringAfter("private fun buildNotificationStateKey(").substringBefore(".joinToString(")
        assertTrue(key.contains("state.isMuted"))
        assertTrue(key.contains("state.isSpeakerOn"))
    }

    // The user 2026-12-09: the lock screen showed the call only as "Phone & Messages 00:11, 1 notification", then (a
    // copy as public version, 8.10.196) name and timer without buttons; 8.10.197 gave it its own row with the buttons.
    // The user 2026-12-10: the shade and the lock screen should look the same, so both show that row.
    @Test
    fun theShadeAndTheLockScreenShowTheSameRow() {
        val builder = service.substringAfter("private fun buildUnifiedOngoingCallNotification(")
            .substringBefore("private fun buildImmediateCallNotification(")
        // Android shows no row of the app's own on a CallStyle notification.
        assertFalse(builder.contains("NotificationCompat.CallStyle"))
        val row = builder.substringAfter("fun callRow(").substringBefore("val row = callRow(null)")
        assertTrue(row.contains("R.layout.notification_call_lock_row"))
        assertTrue(row.contains("if (syncState?.isMuted == true) R.drawable.ic_mic_off_white else R.drawable.ic_mute_white"))
        assertTrue(row.contains("setOnClickPendingIntent(R.id.call_lock_mute, mutePendingIntent)"))
        assertTrue(row.contains("setOnClickPendingIntent(R.id.call_lock_speaker, speakerPendingIntent)"))
        assertTrue(row.contains("setOnClickPendingIntent(R.id.call_lock_hang_up, buildDisconnectPendingIntent())"))
        val tail = builder.substringAfter("val lockScreenVersion = ")
        assertEquals(2, Regex.escape(".setCustomContentView(row)").toRegex().findAll(tail).count())
        assertTrue(tail.contains(".setPublicVersion(lockScreenVersion)"))
        assertEquals(1, Regex.escape("applyLockedForegroundFlags()").toRegex().findAll(builder).count())
        // Only methods a notification row may call: anything else and the phone cannot draw the notification.
        val calls = Regex("""(?<![.\w])(set\w+)\(""").findAll(row).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("setTextViewText", "setChronometer", "setImageViewResource", "setContentDescription", "setInt", "setOnClickPendingIntent"), calls)
        assertTrue(Regex("""setInt\([^,]+, "(\w+)"""").findAll(row).all { it.groupValues[1] == "setColorFilter" })

        val layout = listOf("src/main/res/layout", "app/src/main/res/layout").map(::File).first { it.exists() }
            .resolve("notification_call_lock_row.xml").readText()
        val views = Regex("""<(\w+)\s""").findAll(layout).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("LinearLayout", "TextView", "Chronometer", "ImageButton"), views)
        // No "..." on the name (the user 2026-12-09): it shrinks to fit instead.
        assertFalse(layout.contains("ellipsize"))
        assertTrue(layout.substringAfter("@+id/call_lock_name").substringBefore("/>").contains("autoSizeTextType=\"uniform\""))
    }

    // The user 2026-12-10: during a call the call and the PC notification ("Waiting for your PC") showed as two
    // separate entries; both must stay, as one (the user chose an Android group). They share CALL_GROUP and a summary;
    // a locked phone that hides content shows a group as its summary's copy only, so that copy keeps the call row
    // (Mute, Speaker, Hang up) with the PC line after the timer.
    @Test
    fun theCallAndThePcNotificationAreOneGroupDuringACall() {
        val link = File(folder, "LinkService.kt").readText().replace("\r\n", "\n")
        val builder = service.substringAfter("private fun buildUnifiedOngoingCallNotification(")
            .substringBefore("private fun buildImmediateCallNotification(")
        assertTrue(builder.contains("if (withPc) builder.setGroup(LinkService.CALL_GROUP)"))
        val summary = builder.substringAfter("callGroupSummary = ").substringBefore("val lockScreenVersion = ")
        assertTrue(summary.startsWith("if (!withPc) null else NotificationCompat.Builder(this, notificationChannelId)"))
        assertTrue(summary.contains(".setGroup(LinkService.CALL_GROUP)"))
        assertTrue(summary.contains(".setGroupSummary(true)"))
        // Never a second sound or banner for the summary.
        assertTrue(summary.contains(".setSilent(true)"))
        // Its lock-screen copy is the same call row (with its buttons) plus the PC line; "%" in a PC name is escaped.
        assertTrue(summary.contains(""".setCustomContentView(callRow("%s · " + LinkState.statusText().replace("%", "%%")))"""))
        // Every call notification post tells the PC link to join (summary) or leave (null; the incoming call has none).
        val foreground = service.substringAfter("private fun startCallForeground(").substringBefore("private fun startImmediateCallForeground(")
        assertTrue(foreground.contains("LinkService.followCall(callGroupSummary?.takeIf { notification.group == LinkService.CALL_GROUP })"))
        assertTrue(service.substringAfter("override fun onDestroy() {").substringBefore("android.util.Log.e(").contains("LinkService.followCall(null)"))
        // A PC link change rebuilds the call notification (group, PC line).
        val key = service.substringAfter("private fun buildNotificationStateKey(").substringBefore(".joinToString(")
        assertTrue(key.contains("LinkState.running") && key.contains("LinkState.connectedPc"))
        // The PC side: in the group only while the summary is up; the summary goes when the call ends or the link stops.
        assertTrue(link.substringAfter("private fun statusNotification()").substringBefore("private fun refreshStatusNotification()")
            .contains("if (callGroupSummary != null) builder.setGroup(CALL_GROUP)"))
        val follow = link.substringAfter("private fun followCallGroup(").substringBefore("companion object")
        assertTrue(follow.contains("callGroupSummary?.let { nm.notify(CALL_GROUP_SUMMARY_ID, it) }"))
        assertTrue(follow.contains("if (callGroupSummary == null) nm.cancel(CALL_GROUP_SUMMARY_ID)"))
        assertTrue(link.contains("if (state == CALL_IDLE) followCallGroup(null)"))
        assertTrue(link.substringAfter("override fun onDestroy() {").substringBefore("super.onDestroy()").contains("notifications().cancel(CALL_GROUP_SUMMARY_ID)"))
        // A summary left by a killed app goes with the other leftover call notifications.
        val cleanup = File(folder, "CallNotificationCleanup.kt").readText()
        assertTrue(cleanup.substringAfter("fun clearLeftoverCallNotifications(").contains("it.id == LinkService.CALL_GROUP_SUMMARY_ID"))
    }

    @Test
    fun thePillHasMuteAndSpeakerThatFollowTheCall() {
        val pill = bubble.substringAfter("pill.addView(name)").substringBefore("root.addView(pill)")
        assertTrue(pill.indexOf("pill.addView(mute)") < pill.indexOf("pill.addView(speaker)"))
        assertTrue(pill.indexOf("pill.addView(speaker)") < pill.indexOf("pill.addView(hangUp)"))
        // The same toggles as the call screen.
        assertTrue(bubble.contains("toggleMute(appContext, state.isMuted)"))
        assertTrue(bubble.contains("toggleSpeaker(appContext, state.isSpeakerOn)"))
        // Every audio change of the call reaches the pill, whoever made it (call screen, notification, pill).
        val audioChanged = service.substringAfter("override fun onCallAudioStateChanged(").substringBefore("override fun onSilenceRinger(")
        assertTrue(audioChanged.contains("CallBubbleOverlay.showAudioState(state.isMuted, state.route == CallAudioState.ROUTE_SPEAKER)"))
        val hidden = bubble.substringAfter("fun hide(context: Context)")
        assertTrue(hidden.contains("muteButton = null") && hidden.contains("speakerButton = null"))
    }
}
