package com.caller

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build

/**
 * UPI and banking apps. They refuse a payment while another app draws over the screen, and their notifications carry
 * OTPs and balances, so the call pill hides over them and PC Link does not forward their notifications.
 */
private val PAYMENT_APP_PACKAGES = setOf(
    "com.phonepe.app",
    "com.google.android.apps.nbu.paisa.user", // Google Pay
    "net.one97.paytm",
    "in.org.npci.upiapp", // BHIM
    "com.dreamplug.androidapp", // CRED
    "com.mobikwik_new",
    "com.freecharge.android",
    "in.amazon.mShop.android.shopping", // Amazon Pay
    "com.sbi.lotusintouch", // SBI YONO
    "com.sbi.upi",
    "com.csam.icici.bank.imobile",
    "com.snapwork.hdfc",
    "com.axis.mobile",
    "com.msf.kbank.mobile", // Kotak
    "com.bankofbaroda.mconnect",
    "com.canarabank.mobility",
    "com.unionbankofindia.vyom",
    "com.pnb.pnbone",
)

fun isPaymentApp(packageName: String): Boolean = packageName in PAYMENT_APP_PACKAGES

/**
 * The package of the last activity that came to the front between [fromMillis] and [toMillis], or "" if none did
 * (or Usage access is not granted).
 */
fun lastResumedPackage(context: Context, fromMillis: Long, toMillis: Long): String {
    var current = ""
    try {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return ""
        val events = usm.queryEvents(fromMillis, toMillis)
        val event = UsageEvents.Event()
        @Suppress("DEPRECATION")
        val resumedType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == resumedType) current = event.packageName.orEmpty()
        }
    } catch (_: Exception) {
    }
    return current.takeUnless { it.equals("UNKNOWN", ignoreCase = true) }.orEmpty()
}
