package com.caller

import android.app.Activity
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display

// Sensor timestamps use elapsed realtime. A negative sample offset means the measurement
// predates the registration request, even if the callback arrived after registration.
internal fun proximitySampleDetails(
    registrationNs: Long, sampleNs: Long, deliveryNs: Long, distance: Float, maxRange: Float,
    accuracy: Int, rawNear: Boolean, acceptedNear: Boolean
): String = "sampleAfterRegisterUs=${(sampleNs - registrationNs) / 1000} " +
    "deliveryLagUs=${(deliveryNs - sampleNs) / 1000} distance=$distance maxRange=$maxRange " +
    "accuracy=$accuracy rawNear=$rawNear acceptedNear=$acceptedNear"

internal fun traceProximity(event: String) {
    Log.i("CallProximity", "elapsedMs=${SystemClock.elapsedRealtime()} $event " +
        "callVisible=${CallBubbleOverlay.isCallActivityVisible} bubble=${CallBubbleOverlay.isShowing()} " +
        "card=$phoneRecentsFront")
}

internal class CallDisplayTrace(activity: Activity) : DisplayManager.DisplayListener {
    private val displays = activity.getSystemService(Activity.DISPLAY_SERVICE) as DisplayManager
    private val power = activity.getSystemService(Activity.POWER_SERVICE) as PowerManager
    private val host = System.identityHashCode(activity)
    private var previous: Int? = null

    fun start() {
        runCatching {
            displays.registerDisplayListener(this, Handler(Looper.getMainLooper()))
            onDisplayChanged(Display.DEFAULT_DISPLAY)
        }.onFailure { traceProximity("display_unavailable host=$host") }
    }

    fun stop() {
        runCatching { displays.unregisterDisplayListener(this) }
    }

    override fun onDisplayChanged(displayId: Int) {
        if (displayId != Display.DEFAULT_DISPLAY) return
        val state = displays.getDisplay(displayId)?.state ?: return
        if (state == previous) return
        val label = when (state) {
            Display.STATE_ON -> "ON"
            Display.STATE_OFF -> "OFF"
            Display.STATE_DOZE -> "DOZE"
            Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
            else -> state.toString()
        }
        traceProximity("display host=$host state=$label previous=$previous interactive=${power.isInteractive}")
        previous = state
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
}
