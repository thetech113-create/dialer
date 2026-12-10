package com.caller

import android.app.NotificationManager
import android.content.Context
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log

/** Whether the phone has a call right now: this app's call service, Telecom, or the radio says so. */
fun phoneHasLiveCall(context: Context): Boolean {
    if (MyInCallService.getInstance()?.hasActiveCall() == true) return true
    val telecomInCall = try {
        (context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).isInCall
    } catch (_: Exception) {
        false
    }
    val telephonyState = try {
        (context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).callState
    } catch (_: Exception) {
        TelephonyManager.CALL_STATE_IDLE
    }
    return telecomInCall ||
        telephonyState == TelephonyManager.CALL_STATE_RINGING ||
        telephonyState == TelephonyManager.CALL_STATE_OFFHOOK
}

/**
 * Android's rule: once the system dialer has taken a call over (this app was stopped during it, for example by an
 * update), no other dialer gets that call. Telecom shows who has it: it is bound to this app's call service only while
 * the call is this app's. On 2026-11-29 the system dialer's call was shown here as a "Dialling" screen.
 */
internal fun isCallHeldByAnotherDialer(phoneHasLiveCall: Boolean, boundByTelecom: Boolean): Boolean =
    phoneHasLiveCall && !boundByTelecom

/** Whether the phone has a call that is this app's to show and control. */
fun appHasLiveCall(context: Context): Boolean =
    MyInCallService.isBoundByTelecom() && phoneHasLiveCall(context)

/**
 * Removes this app's incoming and ongoing call notifications when it has no call. Such a notification is left
 * behind when the app is killed during a call; tapping it later opened a call screen for that old call (2026-11-28,
 * "SAKET" at 18:28:50).
 */
fun clearLeftoverCallNotifications(context: Context, reason: String) {
    if (appHasLiveCall(context)) return
    val nm = context.getSystemService(NotificationManager::class.java) ?: return
    val leftover = runCatching {
        nm.activeNotifications.filter {
            it.id == Constants.NOTIFICATION_ID_INCOMING_CALL || it.id == Constants.NOTIFICATION_ID_ONGOING_CALL ||
                // The call + PC group's summary, which a killed app also leaves behind.
                it.id == LinkService.CALL_GROUP_SUMMARY_ID
        }
    }.getOrDefault(emptyList())
    if (leftover.isEmpty()) return
    leftover.forEach { runCatching { nm.cancel(it.tag, it.id) } }
    Log.w(P2P_FORENSIC_TAG, "leftover_call_notification action=removed count=${leftover.size} reason=$reason")
}
