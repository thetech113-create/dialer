package com.caller

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

// The user 2026-12-05: after 8.10.178 gave every notification the app's own icon, the phone still showed the old icon for
// notifications in the existing channels, and asked for every notification channel to be changed. Every channel has a
// new id here; the first time a new channel is made, it takes what the user had set on the old one (on or off, sound,
// vibration, lights, lock screen, badge) and the old one is removed.

internal object NotificationChannelIds {
    const val INCOMING_CALL = "incoming_call_v5"
    const val INCOMING_CALL_QUIET = "incoming_call_quiet_v2"
    const val ONGOING_CALL = "ongoing_call_v6"
    const val ANSWERED_CALL_BANNER = "answered_call_banner_v3"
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
        ONGOING_CALL to "ongoing_call_channel_v5",
        ANSWERED_CALL_BANNER to "answered_call_banner_v2",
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
 */
@RequiresApi(Build.VERSION_CODES.O)
internal fun NotificationManager.createReplacingChannel(channel: NotificationChannel) {
    val oldId = NotificationChannelIds.REPLACES[channel.id]
    if (oldId != null && getNotificationChannel(channel.id) == null) {
        getNotificationChannel(oldId)?.let { old ->
            channel.importance = old.importance
            channel.setSound(old.sound, old.audioAttributes)
            channel.enableVibration(old.shouldVibrate())
            old.vibrationPattern?.let { channel.vibrationPattern = it }
            channel.enableLights(old.shouldShowLights())
            channel.lockscreenVisibility = old.lockscreenVisibility
            channel.setShowBadge(old.canShowBadge())
        }
    }
    createNotificationChannel(channel)
    if (oldId != null) {
        runCatching { deleteNotificationChannel(oldId) }
            .onFailure { Log.w("NotificationChannels", "old channel $oldId kept for now: ${it.message}") }
    }
}
