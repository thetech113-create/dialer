package com.caller

import android.os.SystemClock
import android.telecom.CallAudioState
import android.util.Log

// The user 2026-12-04: the speaker turned itself off in the middle of a call while the app was in the background. The log
// showed the moment (19:30:09) and that nothing in the app asked for it, but the app never logged audio route changes, so it
// could not say who did (ColorOS, Android or another app). Every route change is now one line: from and to, whether the
// app asked for it and from which button, whether the phone was at the ear, and which app was in front.

/** Telecom's route as a word. */
internal fun audioRouteName(route: Int?): String = when (route) {
    null -> "unknown"
    CallAudioState.ROUTE_EARPIECE -> "earpiece"
    CallAudioState.ROUTE_BLUETOOTH -> "bluetooth"
    CallAudioState.ROUTE_WIRED_HEADSET -> "wired_headset"
    CallAudioState.ROUTE_SPEAKER -> "speaker"
    CallAudioState.ROUTE_WIRED_OR_EARPIECE -> "wired_or_earpiece"
    else -> "route_$route"
}

/** Whether the app's request for [requested] can explain Telecom now being on [actual]. */
internal fun routeMatchesRequest(requested: Int, actual: Int): Boolean =
    requested == actual ||
        (requested == CallAudioState.ROUTE_WIRED_OR_EARPIECE &&
            (actual == CallAudioState.ROUTE_EARPIECE || actual == CallAudioState.ROUTE_WIRED_HEADSET))

/** Whether the app asked for the route Telecom is now on: a matching request within [APP_REQUEST_WINDOW_MS]. */
internal fun changeAskedByApp(requestRoute: Int?, requestAgeMs: Long?, to: Int): Boolean =
    requestRoute != null && requestAgeMs != null && requestAgeMs <= APP_REQUEST_WINDOW_MS && routeMatchesRequest(requestRoute, to)

/** A route change Telecom reported. */
internal data class AudioRouteChange(val from: Int?, val to: Int, val askedByApp: Boolean)

/** The log line for a route change; null when the route did not change. */
internal fun audioRouteChangeLine(
    from: Int?,
    to: Int,
    requestSource: String?,
    requestRoute: Int?,
    requestAgeMs: Long?,
    proximityNear: Boolean?,
    screenOn: Boolean?,
    foreground: String
): String? {
    if (from == to) return null
    val askedByApp = requestSource != null && changeAskedByApp(requestRoute, requestAgeMs, to)
    val lastRequest = if (requestSource == null || requestRoute == null || requestAgeMs == null) "none"
    else "$requestSource:${audioRouteName(requestRoute)}:${requestAgeMs}ms_ago"
    val ear = when (proximityNear) {
        null -> "not_watched"
        true -> "near"
        false -> "far"
    }
    return "audio_route_change from=${audioRouteName(from)} to=${audioRouteName(to)} askedByApp=$askedByApp " +
        "lastAppRequest=$lastRequest proximity=$ear screenOn=${screenOn ?: "unknown"} foreground=${foreground.ifBlank { "unknown" }}"
}

/** A change within this long after the app asked for that route is the app's own. */
internal const val APP_REQUEST_WINDOW_MS = 3_000L

internal object CallAudioRouteLog {
    /** The call screen's proximity sensor: true near (at the ear), false far, null when no call screen is listening. */
    @Volatile var proximityNear: Boolean? = null

    @Volatile private var lastRoute: Int? = null
    @Volatile private var requestSource: String? = null
    @Volatile private var requestRoute: Int? = null
    @Volatile private var requestAtMs: Long = 0L

    /** The app asks Telecom for [route]; [source] says which button or feature. */
    fun requested(route: Int, source: String) {
        requestSource = source
        requestRoute = route
        requestAtMs = SystemClock.elapsedRealtime()
        Log.w(P2P_FORENSIC_TAG, "audio_route_request source=$source route=${audioRouteName(route)}")
    }

    /** Telecom reports the call's route; logs and returns the change when it differs from the last one. */
    fun reported(route: Int, screenOn: Boolean?, foreground: () -> String): AudioRouteChange? {
        val previous = lastRoute
        lastRoute = route
        if (previous == route) return null
        val age = if (requestSource != null) SystemClock.elapsedRealtime() - requestAtMs else null
        audioRouteChangeLine(previous, route, requestSource, requestRoute, age, proximityNear, screenOn, runCatching(foreground).getOrDefault(""))
            ?.let { Log.w(P2P_FORENSIC_TAG, it) }
        return AudioRouteChange(previous, route, requestSource != null && changeAskedByApp(requestRoute, age, route))
    }

    /** A new call starts from no known route. */
    fun reset() {
        lastRoute = null
        requestSource = null
        requestRoute = null
    }
}
