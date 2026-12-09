@file:Suppress(
    "all", 
    "WARNINGS", 
    "unused", 
    "UNUSED_VARIABLE",
    "UnusedImport", 
    "RemoveRedundantQualifierName", 
    "NAME_SHADOWING", 
    "LiftReturnOrAssignment", 
    "RegExpSimplifiable",
    "UNNECESSARY_SAFE_CALL",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "UselessCallOnNotNull",
    "RedundantSafeCall",
    "DEPRECATION",
    "IfThenToIfEmpty",
    "ifEmpty {...}",
    "SpellCheckingInspection",
    "Typo"
)

package com.caller

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

const val CALL_UI_ACTION_WAKE = "WAKE_UI"
const val CALL_UI_EXTRA_STATE_HINT = "CALL_UI_EXTRA_STATE_HINT"
const val CALL_UI_EXTRA_PHONE_NUMBER_HINT = "CALL_UI_EXTRA_PHONE_NUMBER_HINT"
const val CALL_UI_EXTRA_CONTACT_NAME_HINT = "CALL_UI_EXTRA_CONTACT_NAME_HINT"
const val CALL_UI_EXTRA_IS_CONFERENCE_HINT = "CALL_UI_EXTRA_IS_CONFERENCE_HINT"
const val CALL_UI_EXTRA_SIM_LABEL = "CALL_UI_EXTRA_SIM_LABEL"
const val CALL_UI_EXTRA_SESSION_ID = "CALL_UI_EXTRA_SESSION_ID"
const val POWER_END_RECOVERY_ACTION = "POWER_END_RECOVERY"
const val POWER_END_RECOVERY_PHONE_EXTRA = "POWER_END_RECOVERY_PHONE_EXTRA"
// The PC link notification opens the PC page in Settings. Without an action MainActivity sent it to Messages (2026-12-04).
const val ACTION_OPEN_PC_LINK = "com.caller.OPEN_PC_LINK"

data class IncomingCallUiDecision(
    val allowFullScreen: Boolean,
    val reason: String,
    val authorityPackage: String = ""
)

fun resolveIncomingCallUiDecision(
    foregroundPackage: String,
    myPackage: String,
    defaultDialerPackage: String,
    launcherPackage: String,
    assumeDialerOwnership: Boolean = false,
    isDeviceLocked: Boolean = false,
    isScreenInteractive: Boolean = true
): IncomingCallUiDecision {
    val normalizedForeground = foregroundPackage.trim().takeUnless {
        it.isBlank() || it.equals("UNKNOWN", ignoreCase = true)
    }.orEmpty()
    val weAreDefaultDialer = defaultDialerPackage.isNotBlank() && defaultDialerPackage == myPackage

    return when {
        isDeviceLocked -> IncomingCallUiDecision(
            allowFullScreen = true,
            reason = "locked_screen"
        )
        !isScreenInteractive -> IncomingCallUiDecision(
            allowFullScreen = true,
            reason = "screen_off"
        )
        assumeDialerOwnership -> IncomingCallUiDecision(
            allowFullScreen = true,
            reason = if (weAreDefaultDialer) "service_owned_default_dialer" else "service_owned_incall"
        )
        // Being the default dialer does NOT mean full screen: inside another app (WhatsApp etc.) the user
        // gets the Answer/Decline banner; full screen only in the dialer or on the home screen (below).
        normalizedForeground.isEmpty() -> IncomingCallUiDecision(
            allowFullScreen = false,
            reason = "unknown_foreground"
        )
        normalizedForeground == myPackage -> IncomingCallUiDecision(
            allowFullScreen = true,
            reason = "own_dialer",
            authorityPackage = normalizedForeground
        )
        defaultDialerPackage.isNotBlank() && normalizedForeground == defaultDialerPackage -> IncomingCallUiDecision(
            allowFullScreen = true,
            reason = "default_dialer",
            authorityPackage = normalizedForeground
        )
        launcherPackage.isNotBlank() && normalizedForeground == launcherPackage -> IncomingCallUiDecision(
            allowFullScreen = true,
            reason = "default_launcher",
            authorityPackage = normalizedForeground
        )
        else -> IncomingCallUiDecision(
            allowFullScreen = false,
            reason = "third_party_foreground",
            authorityPackage = normalizedForeground
        )
    }
}

object Constants {
    const val ACTION_WIDGET_CALL = "com.caller.ACTION_WIDGET_CALL"
    const val ACTION_NOTIFICATION_DISMISSED = "com.caller.NOTIFICATION_DISMISSED"
    const val ACTION_STOP_FOREGROUND_SERVICE = "com.caller.ACTION_STOP_FOREGROUND_SERVICE"
    const val ACTION_RESUME_CALL_AUDIO = "com.caller.ACTION_RESUME_CALL_AUDIO"
    const val ACTION_REPOST_NOTIFICATION = "com.caller.REPOST_NOTIFICATION"
    const val EXTRA_PHONE_NUMBER = "PHONE_NUMBER"
    const val EXTRA_WIDGET_PHONE_NUMBER = "WIDGET_PHONE_NUMBER"
    
    // CRITICAL: Actions for the notification buttons
    const val ACTION_ANSWER_CALL = "com.caller.ACTION_ANSWER_CALL"
    const val ACTION_REJECT_CALL = "com.caller.ACTION_REJECT_CALL"
    const val ACTION_DISCONNECT_CALL = "com.caller.ACTION_DISCONNECT_CALL"
    const val ACTION_MUTE_CALL = "com.caller.ACTION_MUTE_CALL"
    const val ACTION_SPEAKER_CALL = "com.caller.ACTION_SPEAKER_CALL"
    
    const val NOTIFICATION_ID_INCOMING_CALL = 2001
    const val NOTIFICATION_ID_ONGOING_CALL = 2002
    const val NOTIFICATION_ID_MISSED_CALL = 2003
    const val NOTIFICATION_ID_POWER_END_RECOVERY = 2004
    
    // Notification repost constants from alarm service
    const val REPOST_DELAY_MS: Long = 3000L
    const val MAX_NOTIFICATION_FAILURES = 3
}

// The user 2026-12-05: after 8.10.178 gave every notification the app's own icon, the phone still showed the old icon for
// notifications in the existing channels, and asked for every notification channel to be changed. Every channel has a
// new id here; the first time a new channel is made, it takes what the user had set on the old one (on or off, sound,
// vibration, lights, lock screen, badge) and the old one is removed.

internal object NotificationChannelIds {
    const val INCOMING_CALL = "incoming_call_v5"
    const val INCOMING_CALL_QUIET = "incoming_call_quiet_v2"
    const val ONGOING_CALL = "ongoing_call_v7"
    const val ANSWERED_CALL_BANNER = "answered_call_banner_v4"
    const val CALL_SERVICE = "call_service_v2"
    const val PROCESS_WARMUP = "process_warmup_v2"
    const val CRITICAL_CALL = "critical_call_v2"
    const val SMS = "sms_messages_v2"
    const val MMS = "mms_messages_v2"
    const val PC_LINK_STATUS = "pc_link_status_v2"
    const val PC_LINK_PAIR = "pc_link_pair_v2"

    /** Each new channel and the one it replaces. */
    val REPLACES: Map<String, String> = mapOf(
        INCOMING_CALL to "call_channel_v4",
        INCOMING_CALL_QUIET to "incoming_call_quiet_v1",
        ONGOING_CALL to "ongoing_call_v6",
        ANSWERED_CALL_BANNER to "answered_call_banner_v3",
        CALL_SERVICE to "call_service_channel",
        PROCESS_WARMUP to "process_warmup_channel",
        CRITICAL_CALL to "critical_call_channel",
        SMS to "sms_notifications",
        MMS to "mms_notifications",
        PC_LINK_STATUS to "pc_link_status",
        PC_LINK_PAIR to "pc_link_pair",
    )
}

/**
 * Creates [channel]. The first time, it takes the user's settings from the channel it replaces; the old channel is then
 * removed (Android refuses while a running service still shows a notification in it: then it goes at a later start).
 * With [keepLockScreen] false the new channel keeps its own lock-screen setting instead of the old one's.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal fun NotificationManager.createReplacingChannel(channel: NotificationChannel, keepLockScreen: Boolean = true) {
    val oldId = NotificationChannelIds.REPLACES[channel.id]
    if (oldId != null && getNotificationChannel(channel.id) == null) {
        getNotificationChannel(oldId)?.let { old ->
            channel.importance = old.importance
            channel.setSound(old.sound, old.audioAttributes)
            channel.enableVibration(old.shouldVibrate())
            old.vibrationPattern?.let { channel.vibrationPattern = it }
            channel.enableLights(old.shouldShowLights())
            if (keepLockScreen) channel.lockscreenVisibility = old.lockscreenVisibility
            channel.setShowBadge(old.canShowBadge())
        }
    }
    createNotificationChannel(channel)
    if (oldId != null) {
        runCatching { deleteNotificationChannel(oldId) }
            .onFailure { Log.w("NotificationChannels", "old channel $oldId kept for now: ${it.message}") }
    }
}
