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

// The user 2026-12-10: every notification of the app is in ONE channel, so the phone never splits them into separate
// parts of the notification shade (the PC notification sat apart, under "Silent", from the call). It replaces the 11
// channels of 2026-12-05 (and the ones those replaced), which are removed.
internal object NotificationChannelIds {
    const val APP = "phone_and_messages_v1"

    /** Every channel the app had before [APP]; removed when [APP] is made. */
    val OLD: List<String> = listOf(
        "incoming_call_v5", "incoming_call_quiet_v2", "ongoing_call_v7", "answered_call_banner_v4", "call_service_v2",
        "process_warmup_v2", "critical_call_v2", "sms_messages_v2", "mms_messages_v2", "pc_link_status_v2",
        "pc_link_pair_v2",
        "call_channel_v4", "incoming_call_quiet_v1", "ongoing_call_v6", "answered_call_banner_v3", "call_service_channel",
        "process_warmup_channel", "critical_call_channel", "sms_notifications", "mms_notifications", "pc_link_status",
        "pc_link_pair",
    )
}

/**
 * Makes the app's one notification channel ([NotificationChannelIds.APP]) and removes the old ones (Android refuses
 * while a running service still shows a notification in one: that one goes at a later start). High importance, for the
 * incoming call and message banners; no sound or vibration of its own, because a call rings with the app's ringtone.
 * A notification that must not pop up is posted silent (setSilent), and one that had a sound plays it through
 * [playNotificationAlert].
 */
internal fun NotificationManager.createAppChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    createNotificationChannel(
        NotificationChannel(NotificationChannelIds.APP, "Phone & Messages", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Calls, messages and the PC link"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
    )
    val existing = notificationChannels.map { it.id }.toSet()
    NotificationChannelIds.OLD.filter { it in existing }.forEach { old ->
        runCatching { deleteNotificationChannel(old) }
            .onFailure { Log.w("NotificationChannels", "old channel $old kept for now: ${it.message}") }
    }
}

/** Keeps the alert sound playing after the caller returns; alerts come from several threads, so it is locked. */
private var notificationAlertSound: android.media.Ringtone? = null
private val notificationAlertLock = Any()

/**
 * The sound (and vibration) a message, missed call or PC pairing request had from its own channel, which the one
 * channel no longer has: the phone's notification sound, like Android plays it. Nothing in silent mode, with
 * notifications off or under Do Not Disturb, or when the user turned the channel down to silent; only vibration in
 * vibrate mode; no sound into a call. A sound or vibration the user gave the channel is Android's to play, not this.
 */
internal fun playNotificationAlert(context: android.content.Context, vibrate: Boolean) {
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    if (!nm.areNotificationsEnabled() || nm.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return
    val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) nm.getNotificationChannel(NotificationChannelIds.APP) else null
    if (channel != null && channel.importance < NotificationManager.IMPORTANCE_DEFAULT) return
    val androidSounds = channel?.sound != null
    val androidVibrates = channel?.shouldVibrate() == true
    val audio = context.getSystemService(android.media.AudioManager::class.java) ?: return
    if (audio.ringerMode == android.media.AudioManager.RINGER_MODE_SILENT) return
    val inCall = audio.mode == android.media.AudioManager.MODE_IN_CALL || audio.mode == android.media.AudioManager.MODE_IN_COMMUNICATION
    val attributes = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    if (audio.ringerMode == android.media.AudioManager.RINGER_MODE_NORMAL && !inCall && !androidSounds) {
        synchronized(notificationAlertLock) {
            runCatching {
                notificationAlertSound?.stop()
                notificationAlertSound = android.media.RingtoneManager.getRingtone(context, android.provider.Settings.System.DEFAULT_NOTIFICATION_URI)
                    ?.apply { audioAttributes = attributes; play() }
            }.onFailure { Log.w("NotificationChannels", "alert sound failed: ${it.message}") }
        }
    }
    // In vibrate mode Android turns a channel sound into vibration itself.
    if (!androidVibrates && (vibrate || (audio.ringerMode == android.media.AudioManager.RINGER_MODE_VIBRATE && !androidSounds))) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            } else {
                context.getSystemService(android.os.Vibrator::class.java)
            }
            // Android's own notification vibration pattern.
            vibrator?.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 250, 250, 250), -1), attributes)
        }.onFailure { Log.w("NotificationChannels", "alert vibration failed: ${it.message}") }
    }
}

/**
 * Builds the notification with itself as its lock-screen copy. A locked phone that hides notification content shows
 * only that copy (the user 2026-12-10: the other notifications showed only "Phone & Messages, 1 notification").
 */
internal fun androidx.core.app.NotificationCompat.Builder.buildWithLockScreenCopy(): android.app.Notification =
    setPublicVersion(build()).build()
