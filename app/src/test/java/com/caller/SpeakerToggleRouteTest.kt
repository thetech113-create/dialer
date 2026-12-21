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
    fun coveringTheSensorDoesNotCancelTheUsersSpeakerChoice() {
        val keeper = keeperWithSpeakerOn()
        val previous = CallAudioRouteLog.proximityNear
        try {
            CallAudioRouteLog.proximityNear = true
            assertTrue(keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
            assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(nowMs = 1_000L))
        } finally {
            CallAudioRouteLog.proximityNear = previous
        }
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
            assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(nowMs = 1_000L + i * 2_000L))
        }
        assertEquals(SpeakerKeeperDecision.TOO_OFTEN, keeper.decide(nowMs = 8_000L))
        // A minute later the protection is back (a long call can be switched again much later).
        assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(nowMs = 1_000L + SPEAKER_RESTORE_WINDOW_MS + 5_000L))
    }

    @Test
    fun turningTheSpeakerOnAgainStartsCountingAfresh() {
        val keeper = keeperWithSpeakerOn()
        repeat(SPEAKER_RESTORE_LIMIT) { keeper.decide(nowMs = 1_000L) }
        assertEquals(SpeakerKeeperDecision.TOO_OFTEN, keeper.decide(nowMs = 2_000L))
        keeper.userChose(speaker)
        assertEquals(SpeakerKeeperDecision.RESTORE, keeper.decide(nowMs = 3_000L))
    }

    @Test
    fun aNewCallForgetsTheLastCallsChoice() {
        val keeper = keeperWithSpeakerOn()
        keeper.reset()
        assertFalse(keeper.isUnwantedSwitch(speaker, earpiece, askedByApp = false))
    }

    @Test
    fun speakerModeSkipsSensorRegistrationAndClearsTheTouchGuard() {
        val screen = listOf("src/main", "app/src/main").map { File(it, "java/com/caller/CallScreen.kt") }.first { it.exists() }.readText()
        val controller = screen.substringAfter("DisposableEffect(context, lifecycle, proximityMode) {")
        val beforeSensor = controller.substringBefore("val sensorManager")
        assertTrue(beforeSensor.trimStart().startsWith("if (proximityMode == CallProximityMode.OFF)"))
        assertTrue(beforeSensor.contains("suppressTouchesUntilMs = 0L"))
        assertTrue(beforeSensor.contains("return@DisposableEffect onDispose"))
    }

    private val active = CallState(isInCall = true, primaryState = "ACTIVE")
    private fun mode(call: CallState, ending: Boolean = false) =
        callProximityMode("CPH2827", call, ending, connected = true)

    @Test
    fun oppoDoesNotWaitForAnAppSensorEventToStartEarpieceMonitoring() {
        // 15:02:39 and 15:02:40 both replayed the 15:02:36 reading. No fresh sample followed.
        assertEquals(CallProximityMode.PLATFORM, mode(active))
        assertEquals(CallProximityMode.PLATFORM, mode(active.copy(primaryState = "CONFERENCE")))
        assertEquals(CallProximityMode.SENSOR, callProximityMode("other", active, false, true))
        assertEquals(CallProximityMode.OFF, mode(active.copy(isSpeakerOn = true)))
        for (route in listOf(CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_BLUETOOTH,
            CallAudioState.ROUTE_WIRED_HEADSET, 0)) {
            assertEquals(CallProximityMode.OFF, mode(active.copy(currentAudioRoute = route)))
        }
        assertEquals(CallProximityMode.PLATFORM, mode(active))
    }

    @Test
    fun noScreenLockForRingingDialingVideoHoldOrEnd() {
        assertEquals(CallProximityMode.ANSWER_ONLY, mode(active.copy(primaryState = "RINGING", isRinging = true)))
        assertEquals(CallProximityMode.OFF, mode(active.copy(primaryState = "DIALING", isDialing = true)))
        assertEquals(CallProximityMode.OFF, mode(active.copy(isVideoCall = true)))
        assertEquals(CallProximityMode.OFF, mode(active.copy(primaryState = "HOLDING", isHolding = true)))
        assertEquals(CallProximityMode.OFF, mode(active.copy(isTerminal = true)))
        assertEquals(CallProximityMode.OFF, mode(active.copy(isInCall = false)))
        assertEquals(CallProximityMode.OFF, mode(active, ending = true))
    }

    @Test
    fun nativeProximityFollowsTheCallScreenEvenWithoutSensorCallbacks() {
        val owner = object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
        }
        val lifecycle = owner.lifecycle
        val changes = mutableListOf<Boolean>()
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        val dispose = observeCallProximity(lifecycle) { changes.add(it) }
        assertEquals(listOf(true), changes)
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        dispose()
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        assertEquals(listOf(true, false, true, false), changes)
    }

    @Test
    fun dialingSampleReplayedOnConnectCannotBlankTheScreen() {
        val gate = ProximityStartupGate("CPH2827", openedConnected = false)
        val registered = 10_000_000_000L
        // 14:51:05.608: the only ACTIVE callback arrived 10 ms in, measured 4.153437 s earlier.
        val dialing = registered - 4_153_437_000L
        assertEquals(true, gate.acceptSample(true, 209L, dialing, registered - 4_350_541_000L))
        assertEquals(null, gate.acceptSample(true, 10L, dialing, registered))
        assertEquals(true, gate.acceptSample(true, 14L, registered + 9_000_000L, registered))
        assertEquals(false, gate.acceptSample(false, 100L, registered + 90_000_000L, registered))
    }

    @Test
    fun replayDoesNotConsumeOrClearReopenProtection() {
        val gate = ProximityStartupGate("CPH2827", openedConnected = true)
        assertEquals(null, gate.acceptSample(false, 5L, 99L, 100L))
        assertEquals(false, gate.acceptSample(true, 70L, 101L, 100L))
        assertEquals(null, gate.acceptSample(false, 80L, 99L, 100L))
        assertEquals(false, gate.acceptSample(true, 200L, 102L, 100L))
        assertEquals(false, gate.acceptSample(false, 250L, 103L, 100L))
        assertEquals(true, gate.acceptSample(true, 300L, 104L, 100L))
        assertEquals(true, ProximityStartupGate("other", false).acceptSample(true, 10L, 99L, 100L))
    }

    @Test
    fun reopeningConnectedCallRejectsStartupNearUntilTheSensorClears() {
        val gate = ProximityStartupGate("CPH2827", openedConnected = true)
        assertFalse(gate.acceptNear(true, 70L))
        assertFalse(gate.acceptNear(true, 1800L))
        assertFalse(gate.acceptNear(false, 1900L))
        assertTrue(gate.acceptNear(true, 1950L))
        assertFalse(gate.acceptNear(false, 2000L))
    }

    @Test
    fun normalEarDetectionStillWorksOutsideTheReopenSequence() {
        assertTrue(ProximityStartupGate("CPH2827", false).acceptNear(true, 17L))
        assertTrue(ProximityStartupGate("other", true).acceptNear(true, 70L))
        assertTrue(ProximityStartupGate("CPH2827", true).acceptNear(true, 350L))
        val clearAtStartup = ProximityStartupGate("CPH2827", true)
        assertFalse(clearAtStartup.acceptNear(false, 10L))
        assertTrue(clearAtStartup.acceptNear(true, 80L))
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

    private val connected = UnifiedCallState(
        isInCall = true, primaryState = "ACTIVE", primaryNumber = "100", primaryName = "Caller",
        isHolding = false, secondaryNumber = null, secondaryName = null, secondaryState = null,
        isConference = false, connectTimeMillis = 20_000L
    )

    @Test
    fun dialingNeverCountsWaitingTimeEvenIfAnotherCallIsConnected() {
        for (phase in listOf("DIALING", "CONNECTING", "SELECT_PHONE_ACCOUNT", "RINGING", "IDLE", "DISCONNECTED")) {
            assertNull(notificationTimerStart(phase, "100", false, connected))
        }
        val dialing = connected.copy(rawPrimaryState = "DIALING", secondaryState = "HOLDING",
            secondaryNumber = "200", secondaryConnectTimeMillis = 5_000L)
        assertNull(notificationTimerStart("ACTIVE", "100", false, dialing))
        assertNull(notificationTimerStart("ACTIVE", "200", false, connected))
        assertNull(notificationTimerStart("ACTIVE", "100", false, null))
    }

    @Test
    fun timerStartsAtConnectionAndKeepsTheSameBaseOnRepostAndHold() {
        assertNull(notificationTimerStart("ACTIVE", "100", false, connected.copy(connectTimeMillis = 0L)))
        assertEquals(20_000L, notificationTimerStart("ACTIVE", "100", false, connected))
        assertEquals(20_000L, notificationTimerStart("HOLDING", "100", false, connected.copy(rawPrimaryState = "HOLDING")))
        val conference = connected.copy(isConference = true, primaryNumber = "Conference", connectTimeMillis = 40_000L)
        assertEquals(40_000L, notificationTimerStart("CONFERENCE", "Conference", true, conference))
        assertNull(notificationTimerStart("ACTIVE", "100", false, conference))
        val key = service.substringAfter("private fun buildNotificationStateKey(").substringBefore(".joinToString(")
        assertTrue(key.contains("state.connectTimeMillis") && key.contains("state.rawPrimaryState"))
    }

    @Test
    fun measuredTalkTimeCanBridgeALateTimestampOnlyAfterAnswer() {
        val live = connected.copy(connectTimeMillis = 0L, stateSnapshotTimeMillis = 42_000L,
            primaryTalkDurationMillis = 2_000L, primaryTalkTimerRunning = true)
        assertNull(notificationTimerStart("ACTIVE", "100", false, live.copy(rawPrimaryState = "DIALING")))
        assertNull(notificationTimerStart("ACTIVE", "100", false, live.copy(isTerminal = true)))
        assertEquals(40_000L, notificationTimerStart("ACTIVE", "100", false, live))
        assertEquals(40_000L, notificationTimerStart("ACTIVE", "100", false,
            live.copy(stateSnapshotTimeMillis = 43_000L, primaryTalkDurationMillis = 3_000L)))
    }

    @Test
    fun statusBarAndRowShareOneConnectionTime() {
        val extras = service.substringAfter("private fun NotificationCompat.Builder.applyOngoingCallExtras(")
            .substringBefore("private fun getDefaultLauncherPackage(")
        assertTrue(extras.contains("setUsesChronometer(timerStart != null)"))
        assertTrue(extras.contains("setShowWhen(timerStart != null)"))
        assertTrue(extras.contains("setWhen(timerStart ?: 0L)"))
        assertFalse(extras.contains("creationTimeMillis"))
        assertTrue(service.contains(".applyOngoingCallExtras(timerStart)"))
    }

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
        val row = builder.substringAfter("val row = android.widget.RemoteViews(").substringBefore("val lockScreenVersion = ")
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
        assertEquals(setOf("setTextViewText", "setChronometer", "setViewVisibility", "setImageViewResource", "setContentDescription", "setInt", "setOnClickPendingIntent"), calls)
        assertTrue(Regex("""setInt\([^,]+, "(\w+)"""").findAll(row).all { it.groupValues[1] == "setColorFilter" })

        val layout = listOf("src/main/res/layout", "app/src/main/res/layout").map(::File).first { it.exists() }
            .resolve("notification_call_lock_row.xml").readText()
        val views = Regex("""<(\w+)\s""").findAll(layout).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("LinearLayout", "FrameLayout", "TextView", "Chronometer", "ImageView", "ImageButton"), views)
        // No "..." on the name (the user 2026-12-09): it shrinks to fit instead.
        assertFalse(layout.contains("ellipsize"))
        assertTrue(layout.substringAfter("@+id/call_lock_name").substringBefore("/>").contains("autoSizeTextType=\"uniform\""))
    }

    // The user 2026-12-10: during a call the call and the PC notification ("Waiting for your PC") showed as two
    // cards, also as an Android group; it must be one card with both parts inside ("inside one I require 2
    // separate"). The PC link shares the call notification, which has the PC part under the call.
    @Test
    fun theCallAndThePcAreTwoPartsOfOneNotification() {
        val link = File(folder, "LinkService.kt").readText().replace("\r\n", "\n")
        val builder = service.substringAfter("private fun buildUnifiedOngoingCallNotification(")
            .substringBefore("private fun buildImmediateCallNotification(")
        assertFalse(builder.contains("setGroup"))
        assertTrue(builder.contains("val withPc = LinkState.running && callState != \"DISCONNECTED\""))
        assertTrue(builder.contains("if (withPc) builder.extras.putBoolean(PC_PART_EXTRA, true)"))
        // The PC part: its line under the name (the timer moves beside the name), the PC state, a tap opens the PC page.
        val row = builder.substringAfter("val row = android.widget.RemoteViews(").substringBefore("val lockScreenVersion = ")
        val pc = row.substringAfter("if (withPc) {").substringBefore("}")
        listOf(
            "setViewVisibility(R.id.call_lock_pc, android.view.View.VISIBLE)",
            "setTextViewText(R.id.call_lock_pc_text, LinkState.statusText())",
            "setOnClickPendingIntent(R.id.call_lock_pc, LinkService.pcLinkPageIntent(this@MyInCallService))",
        ).forEach { assertTrue(it, pc.contains(it)) }
        assertTrue(row.contains("val timer = if (withPc) R.id.call_lock_timer_beside else R.id.call_lock_timer"))
        assertTrue(row.contains("intArrayOf(R.id.call_lock_timer, R.id.call_lock_timer_beside)"))
        assertTrue(row.contains("val running = timerStart != null && id == timer"))
        assertTrue(row.contains("setChronometer(id, base, null, running)"))
        assertTrue(row.contains("setViewVisibility(id, if (running) android.view.View.VISIBLE else android.view.View.GONE)"))
        assertTrue(row.contains("setViewVisibility(R.id.call_lock_dialing, if (dialing)"))
        // The same row, PC part included, on the lock screen and in the shade.
        assertEquals(2, Regex.escape(".setCustomContentView(row)").toRegex().findAll(builder).count())
        // Every call notification post: the PC link shares the one with the PC part, or takes its own back.
        val foreground = service.substringAfter("private fun startCallForeground(").substringBefore("private fun startImmediateCallForeground(")
        assertTrue(foreground.contains("LinkService.followCall(notification.takeIf { it.extras.getBoolean(PC_PART_EXTRA) })"))
        assertTrue(service.substringAfter("override fun onDestroy() {").substringBefore("android.util.Log.e(").contains("LinkService.followCall(null)"))
        // A PC link change rebuilds the call notification.
        val key = service.substringAfter("private fun buildNotificationStateKey(").substringBefore(".joinToString(")
        assertTrue(key.contains("LinkState.running") && key.contains("LinkState.connectedPc"))
        // The PC side: the call's id while sharing, its own after the call; no second card of its own while sharing.
        val follow = link.substringAfter("private fun followCallNotification(").substringBefore("private fun pairNotification(")
        assertTrue(follow.contains("val id = if (call != null) Constants.NOTIFICATION_ID_ONGOING_CALL else STATUS_NOTIFICATION_ID"))
        assertTrue(follow.contains("ServiceCompat.startForeground(this, id, call ?: statusNotification(), types)"))
        assertTrue(link.contains("if (server != null && foregroundId == STATUS_NOTIFICATION_ID) notifications().notify(STATUS_NOTIFICATION_ID, statusNotification())"))
        assertTrue(link.contains("if (state == CALL_IDLE) followCallNotification(null)"))
        assertFalse(link.contains("setGroup") || link.contains("CALL_GROUP"))
        // The card keeps its height (Android cuts a collapsed notification over 88 dp): the PC part is gone until used,
        // and its text is no bigger than the timer's.
        val layout = listOf("src/main/res/layout", "app/src/main/res/layout").map(::File).first { it.exists() }
            .resolve("notification_call_lock_row.xml").readText()
        assertTrue(layout.substringAfter("@+id/call_lock_pc\"").substringBefore(">").contains("android:visibility=\"gone\""))
        assertTrue(layout.substringAfter("@+id/call_lock_timer_beside\"").substringBefore("/>").contains("android:visibility=\"gone\""))
        assertTrue(layout.substringAfter("@+id/call_lock_pc_text\"").substringBefore("/>").contains("android:autoSizeMaxTextSize=\"13sp\""))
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
