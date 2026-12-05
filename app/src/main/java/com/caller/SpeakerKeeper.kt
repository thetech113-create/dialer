package com.caller

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState

// The user 2026-12-05: "The speaker issue which you found, can you please fix that?" On the OPPO the speaker goes off by
// itself during calls (logs 2026-12-04 and 2026-12-05: speaker -> earpiece with askedByApp=false, 1 to 14 s after it was
// turned on, in front and in the background), and the other person's voice then seems gone. When the user turned the
// speaker on and the phone moves the call to the earpiece without the app asking, the app turns the speaker back on:
// never while the phone is at the ear, and not again and again if the phone keeps switching it off.

/** The source name of the app's own restores, so they are not taken for the user's choice. */
internal const val SPEAKER_KEEPER_SOURCE = "speaker_keeper"

/** At most this many restores within [SPEAKER_RESTORE_WINDOW_MS]; then the keeper gives up for this call. */
internal const val SPEAKER_RESTORE_LIMIT = 3
internal const val SPEAKER_RESTORE_WINDOW_MS = 60_000L

/** The proximity sensor's "near", the same rule the call screen uses. */
internal fun proximityIsNear(distance: Float, maxRange: Float): Boolean = distance < maxRange && distance < 5f

internal enum class SpeakerKeeperDecision {
    /** Turn the speaker back on. */
    RESTORE,

    /** The phone is at the ear: the earpiece is right. */
    AT_EAR,

    /** The sensor gave no reading and the screen is off: the phone may be at the ear, so leave it. */
    PROXIMITY_UNKNOWN,

    /** Switched off again and again: stop fighting the phone for this call. */
    TOO_OFTEN
}

/** What the user chose for this call, and how often the speaker was put back. */
internal class SpeakerKeeper {
    private var wanted = false
    private val restores = ArrayDeque<Long>()

    /** The user picked [route] in the app (call screen or notification). */
    @Synchronized
    fun userChose(route: Int) {
        wanted = route == CallAudioState.ROUTE_SPEAKER
        restores.clear()
    }

    /** A new call. */
    @Synchronized
    fun reset() {
        wanted = false
        restores.clear()
    }

    /**
     * Whether Telecom's change from [from] to [to] took away the speaker the user chose, without the app asking. A
     * Bluetooth or wired headset taking the call is the user's own doing, so the speaker is no longer wanted then.
     */
    @Synchronized
    fun isUnwantedSwitch(from: Int?, to: Int, askedByApp: Boolean): Boolean {
        if (to == CallAudioState.ROUTE_BLUETOOTH || to == CallAudioState.ROUTE_WIRED_HEADSET) wanted = false
        return wanted && !askedByApp && from == CallAudioState.ROUTE_SPEAKER && to == CallAudioState.ROUTE_EARPIECE
    }

    /** Whether to put the speaker back now. [near] is the proximity sensor (null: no reading). */
    @Synchronized
    fun decide(near: Boolean?, screenOn: Boolean?, nowMs: Long): SpeakerKeeperDecision {
        if (near == true) return SpeakerKeeperDecision.AT_EAR
        if (near == null && screenOn != true) return SpeakerKeeperDecision.PROXIMITY_UNKNOWN
        while (restores.isNotEmpty() && nowMs - restores.first() > SPEAKER_RESTORE_WINDOW_MS) restores.removeFirst()
        if (restores.size >= SPEAKER_RESTORE_LIMIT) return SpeakerKeeperDecision.TOO_OFTEN
        restores.addLast(nowMs)
        return SpeakerKeeperDecision.RESTORE
    }
}

/** Reads the proximity sensor once (it reports its state when a listener is added); null when it gives nothing in time. */
internal fun readProximityOnce(context: Context, timeoutMs: Long = 600L, done: (Boolean?) -> Unit) {
    val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    val sensor = manager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    if (manager == null || sensor == null) {
        done(null)
        return
    }
    val handler = Handler(Looper.getMainLooper())
    var finished = false
    lateinit var listener: SensorEventListener
    fun finish(near: Boolean?) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        runCatching { manager.unregisterListener(listener) }
        done(near)
    }
    listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_PROXIMITY) return
            finish(proximityIsNear(event.values.firstOrNull() ?: sensor.maximumRange, sensor.maximumRange))
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI, handler)) {
        finish(null)
        return
    }
    handler.postDelayed({ finish(null) }, timeoutMs)
}
