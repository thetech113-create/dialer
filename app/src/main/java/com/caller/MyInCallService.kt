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
    "Typo",
    "UseFullScreenIntent",
    "MissingPermission",
    "HardwareIds",
    "RedundantSuspendModifier"
)

package com.caller

import com.caller.logging.UltraForensicLogger
import android.telecom.InCallService
        import android.telecom.Call
        import android.telecom.CallAudioState
        import android.telecom.DisconnectCause
        import android.content.Intent
        import android.content.Context
        import android.content.BroadcastReceiver
        import android.content.IntentFilter
        import android.util.Log
        import android.Manifest
        import android.content.pm.PackageManager
        import androidx.core.content.ContextCompat
        import android.app.Notification
        import android.app.NotificationChannel
        import android.app.NotificationManager
        import android.app.PendingIntent
        import android.media.AudioAttributes
        import android.media.AudioManager
        import android.media.RingtoneManager
        import android.content.ContentUris
        import android.net.Uri
        import android.provider.MediaStore
        import android.os.Build
        import android.os.Handler
        import android.os.Looper
        import android.os.PowerManager
        import android.os.SystemClock
        import androidx.core.app.NotificationCompat
        import androidx.core.app.Person
        import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
        import android.annotation.SuppressLint
        import android.telecom.VideoProfile
        import android.telecom.TelecomManager
        import android.telephony.TelephonyManager
        import android.telephony.PhoneNumberUtils
        import android.content.pm.ServiceInfo
        import android.provider.ContactsContract
        import android.os.UserManager
        import android.app.ActivityOptions

// Import CallParticipant from CallScreen.kt
import com.caller.CallParticipant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.SharedPreferences
import android.provider.CallLog.Calls
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

        data class UnifiedCallState(
            val isInCall: Boolean,
            val primaryState: String,
            val primaryNumber: String,
            val primaryName: String,
            val primaryPhotoUri: String? = null,
            val primaryCallId: String = "",
            val isHolding: Boolean,
            val secondaryNumber: String?,
            val secondaryName: String?,
            val secondaryCallId: String? = null,
            val secondaryState: String?,
            val secondaryConnectTimeMillis: Long = 0L,
            val isConference: Boolean,
            val isMuted: Boolean = false,
            val isSpeakerOn: Boolean = false,
            val isSpam: Boolean = false,
            val participants: List<CallParticipant> = emptyList(),
            val connectTimeMillis: Long = 0L,
            val isTerminal: Boolean = false,
            val disconnectTimeMillis: Long = 0L,
            val finalDurationMillis: Long = 0L,
            val disconnectCauseCode: Int = DisconnectCause.UNKNOWN,
            val unmergedCallCount: Int = 0,
            val totalTopLevelCalls: Int = 0,
            val canMergeCalls: Boolean = false,
            val currentAudioRoute: Int = CallAudioState.ROUTE_EARPIECE,
            val supportedAudioRouteMask: Int = CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER,
            val bluetoothDeviceName: String? = null,
            val simLabel: String = "",
            val isVideoCall: Boolean = false,
            val isWifiCall: Boolean = false,
            val stateSnapshotTimeMillis: Long = 0L,
            val primaryTalkDurationMillis: Long = 0L,
            val primaryTalkTimerRunning: Boolean = false,
            val secondaryTalkDurationMillis: Long = 0L,
            val secondaryTalkTimerRunning: Boolean = false,
            // The call session this state was saved for (see CallUiSession.kt); empty when it was saved before one was known.
            val sessionId: String = ""
        )

        private data class CallerDisplayResolution(
            val name: String,
            val source: String,
            val photoUri: String? = null
        )

        private data class IncomingCallNotificationDecision(
            val policy: IncomingCallUiDecision,
            val foregroundPackage: String,
            val defaultDialerPackage: String,
            val launcherPackage: String,
            val deviceLocked: Boolean = false,
            val screenInteractive: Boolean = true,
            val fullScreenIntentUsable: Boolean = true
        )

private const val OPEN_UI_AFTER_ANSWER_EXTRA = "OPEN_UI_AFTER_ANSWER_EXTRA"
// How often a live call with an unsaved number asks whether it was saved meanwhile.
private const val SAVED_CONTACT_RECHECK_MS = 5_000L

/**
 * Whether the disconnected call's async cleanup may tear the service down (drop foreground, stop self,
 * clear notifications/UI). It may do so only when there is NO call left anywhere: not in this
 * InCallService's own list, and not in the Telecom framework globally. The framework check is what
 * protects an immediate redial - Call B may already be live in Telecom before it is delivered into this
 * service's list, and the previous call's cleanup must not drop the service out from under it.
 */
/**
 * The in-call wake lock keeps the CPU awake (up to 4 hours) only while a call needs it. It is released once no call is
 * live in this service and Telecom reports none, seen at [idleChecks] watchdog checks in a row - so a dial that never
 * became a call, or a cleanup path that did not run, can no longer hold the phone awake for hours (battery drain).
 */
internal fun shouldReleaseIdleCallWakeLock(ownLiveCallCount: Int, telecomFrameworkInCall: Boolean, idleChecks: Int): Boolean =
    ownLiveCallCount == 0 && !telecomFrameworkInCall && idleChecks >= CALL_WAKE_LOCK_IDLE_CHECKS_TO_RELEASE

internal const val CALL_WAKE_LOCK_IDLE_CHECKS_TO_RELEASE = 2
internal const val CALL_WAKE_LOCK_WATCHDOG_MS = 60_000L

internal fun shouldTearDownAfterDisconnect(ownLiveCallCount: Int, telecomFrameworkInCall: Boolean): Boolean =
    ownLiveCallCount == 0 && !telecomFrameworkInCall

/**
 * Whether to bring the banner back after the call screen went away: only for the same call whose banner was
 * retracted, only while it still rings, and not when the display is off (power key = the user silencing).
 */
internal fun shouldRestoreIncomingBanner(retractedCallId: String?, ringingCallId: String?, screenInteractive: Boolean): Boolean =
    retractedCallId != null && retractedCallId == ringingCallId && screenInteractive

/** Kind of post for the incoming Answer/Decline notification: the high-priority banner, or quiet (full screen). */
internal enum class IncomingSurface { FULL_SCREEN, BANNER }

/**
 * The one answering surface of a ringing call - strict: the banner and the full screen never show together, and a
 * banner is never followed by a full screen that the user did not open.
 *
 * - [BANNER]: another app is in front (with the bubble overlay), call waiting, or the call is on the banner for good
 *   (the user left its call screen, or its full screen could not be opened). High-priority Answer/Decline that pops;
 *   no full screen is opened.
 * - [FULL_SCREEN_OPENING]: home screen / this app / locked / display off, and the call screen is not up yet. The
 *   notification is quiet from the very first post (no banner at all, even if the call screen is slow), and the app
 *   opens the call screen itself.
 * - [FULL_SCREEN_SHOWN]: the call screen is up for this call. Quiet; nothing else.
 */
internal enum class IncomingMode { BANNER, FULL_SCREEN_OPENING, FULL_SCREEN_SHOWN }

internal fun decideIncomingMode(
    anotherAppInFront: Boolean,
    otherLiveCalls: Int,
    callScreenShowingThisCall: Boolean,
    bannerOnlyForThisCall: Boolean,
    silencedByPowerKeyForThisCall: Boolean = false
): IncomingMode = when {
    // Call waiting: the call screen shows the active call; the waiting call's banner is the way to answer.
    otherLiveCalls > 0 -> IncomingMode.BANNER
    // The call screen is up for this call: it is the surface, whatever a (possibly stale or unavailable) foreground
    // reading says, and also when the user opened it from the banner.
    callScreenShowingThisCall -> IncomingMode.FULL_SCREEN_SHOWN
    // Power key while the call screen was opening: quiet and nothing opened (no display turned back on) until the
    // display is next switched on.
    silencedByPowerKeyForThisCall -> IncomingMode.FULL_SCREEN_SHOWN
    anotherAppInFront -> IncomingMode.BANNER
    bannerOnlyForThisCall -> IncomingMode.BANNER
    else -> IncomingMode.FULL_SCREEN_OPENING
}

/**
 * The call screen counts as showing [ringingCallId] when it was confirmed for that call (onResume) and is still started
 * - also while paused (notification shade pulled down) - or the display is off (power key: it is back on wake).
 */
internal fun isCallScreenShowingCall(
    ringingCallId: String?,
    confirmedCallId: String?,
    callScreenStarted: Boolean,
    displayInteractive: Boolean
): Boolean = ringingCallId != null && ringingCallId == confirmedCallId && (callScreenStarted || !displayInteractive)

/**
 * A call is on the banner for good (the user left its call screen, its full screen could not be opened, or the user
 * went to another app while it opened) until the display is next switched on: waking the phone (lock screen) gives the
 * full screen another chance. [screenOnEpoch] counts display-on events.
 */
internal data class BannerOnlyMark(val callId: String, val screenOnEpoch: Int)

internal fun isBannerOnly(mark: BannerOnlyMark?, ringingCallId: String?, screenOnEpoch: Int): Boolean =
    mark != null && ringingCallId != null && mark.callId == ringingCallId && mark.screenOnEpoch == screenOnEpoch

/**
 * Whether the opening full screen may also carry a full-screen intent: only where Android opens it without a banner
 * (locked or display off) and only if the app may use one (Android 14+ canUseFullScreenIntent). On the user's phone it
 * may not (canUseFullScreenIntent=false: such a notification is only a banner), so the notification stays quiet and
 * the app opens the call screen itself.
 */
internal fun fullScreenIntentOpensWithoutBanner(fullScreenIntentUsable: Boolean, deviceLocked: Boolean, screenInteractive: Boolean): Boolean =
    fullScreenIntentUsable && (deviceLocked || !screenInteractive)

internal enum class StrictFullScreenStep {
    /** The call screen is up for the call: it is the single answering surface. */
    CONFIRMED,
    /** Not up yet and still time: open it again. */
    RETRY,
    /** Still not up at the deadline: the banner (in full) is the way to answer from now on. */
    FALL_BACK,
    /** The call no longer rings (answered, declined, ended) or another call rings: nothing to do. */
    STOP
}

/**
 * Checkpoints after the call screen is opened (retry, retry, final) and the deadline at which the banner takes over.
 * The call screen can take a while to start from the background on ColorOS; a late full screen is fine, a banner that
 * is then covered by a full screen is not - so the deadline leaves a long gap after the last start request.
 */
internal val STRICT_FULL_SCREEN_CHECKS_MS = listOf(1_000L, 2_500L, 6_000L)
internal const val STRICT_FULL_SCREEN_DEADLINE_MS = 6_000L

/** While the call screen opens, how often to check whether the user has gone to another app. */
internal const val STRICT_FULL_SCREEN_FOREGROUND_POLL_MS = 400L

/** How far back the opening poll reads usage events: a switch to another app during the call is recent by definition. */
internal const val OPENING_FOREGROUND_LOOKBACK_MS = 30 * 60 * 1000L

internal fun strictFullScreenStep(stillRingingSameCall: Boolean, callScreenUp: Boolean, elapsedMs: Long): StrictFullScreenStep =
    when {
        !stillRingingSameCall -> StrictFullScreenStep.STOP
        callScreenUp -> StrictFullScreenStep.CONFIRMED
        elapsedMs >= STRICT_FULL_SCREEN_DEADLINE_MS -> StrictFullScreenStep.FALL_BACK
        else -> StrictFullScreenStep.RETRY
    }

/** A call screen resumed by one of the app's own automatic full-screen starts (not by the user). */
internal fun isAutomaticFullScreenStart(launchReason: String?): Boolean =
    launchReason?.startsWith("incoming_strict_full_screen") == true

/**
 * A call screen opened automatically for a call that has meanwhile gone to the banner for good (the start request
 * arrived late, or the user went to another app) must step back: it would cover the banner - "banner, then full screen".
 */
internal fun shouldRejectLateCallScreen(
    launchReason: String?,
    bannerOnlyForThisCall: Boolean,
    userOpenedCallScreenForThisCall: Boolean
): Boolean = isAutomaticFullScreenStart(launchReason) && bannerOnlyForThisCall && !userOpenedCallScreenForThisCall

/**
 * Only a clear "another app is in front" reading moves an opening full screen to the banner. An empty or unknown reading
 * (UsageStats unavailable or late) is not evidence that the user went elsewhere.
 */
internal fun isAnotherAppReading(policyReason: String): Boolean = policyReason == "third_party_foreground"

/** Readings in a row needed before the opening full screen gives way to another app (one bad reading is not enough). */
internal const val ANOTHER_APP_READINGS_TO_SWITCH = 2

/**
 * The user pressed the power key after the call screen started opening: no further start (it would turn the display
 * back on against the user silencing the call). The display being off when the call arrived is different: then the
 * starts are what wakes the phone.
 */
internal fun displayWentOffDuringOpening(lastScreenOffAtElapsed: Long, openingStartedAtElapsed: Long): Boolean =
    lastScreenOffAtElapsed > openingStartedAtElapsed

/**
 * Whether a BANNER-surface post must alert again. The incoming notification shares its id with the ongoing-call
 * notification and is posted with setOnlyAlertOnce, and Android pops an update of an already-alerted notification
 * only if that update may alert. So once per call, each time it becomes the banner, the post must re-alert: the
 * first post for the call (including a waiting call replacing the ongoing call's notification) and the first post
 * after the full-screen call screen had made it quiet. [bannerAlertedCallId]: the call whose banner has already
 * alerted since it last became the banner; repeated posts for it do not alert again (no banner every few seconds).
 * Not while the display is off: that would fight the user silencing the call with the power key.
 */
internal fun shouldRealertIncomingBanner(
    ringingCallId: String?,
    surface: IncomingSurface,
    bannerAlertedCallId: String?,
    screenInteractive: Boolean
): Boolean = surface == IncomingSurface.BANNER && ringingCallId != null &&
    ringingCallId != bannerAlertedCallId && screenInteractive

@SuppressLint("MissingPermission", "UseFullScreenIntent")
class MyInCallService : InCallService() {

            private val incomingCallChannelId = NotificationChannelIds.INCOMING_CALL
            // Same incoming Answer/Decline notification while the full-screen call screen is already showing
            // that ringing call: default importance (never a heads-up banner) and silent, so the user gets ONE
            // answering surface instead of the call screen plus a banner on top of it.
            private val incomingQuietChannelId = NotificationChannelIds.INCOMING_CALL_QUIET
            private val ongoingCallChannelId = NotificationChannelIds.ONGOING_CALL
            // The summary of the call + PC notification group, built with the call notification while the PC link runs.
            private var callGroupSummary: android.app.Notification? = null
            private val answeredBannerChannelId = NotificationChannelIds.ANSWERED_CALL_BANNER
            // stableCallId of the ringing call whose call screen has been confirmed visible (CallActivity
            // resumed), i.e. whose heads-up banner has been retracted. Scoped to that one call, so it can never
            // quieten a different call; cleared when the screen leaves or the call is removed.
            @Volatile private var quietIncomingCallId: String? = null
            // stableCallId of the ringing call whose BANNER (high-priority heads-up Answer/Decline) has alerted since it
            // last became the banner. Cleared when the full-screen call screen makes it quiet, so the next banner post
            // alerts again (shouldRealertIncomingBanner).
            @Volatile private var bannerAlertedCallId: String? = null
            // FULL_SCREEN_OPENING (IncomingMode): the call whose call screen the app is opening. The generation token makes
            // sure delayed checks of an earlier opening can never act on a later one.
            // All of this runs on the main thread (Telecom callbacks, CallActivity hooks, and bgHandler, which is on the
            // main looper), so the session is created and checked without races.
            private data class OpeningSession(val callId: String, val generation: Long, val startedAtElapsed: Long)
            @Volatile private var openingSession: OpeningSession? = null
            private var openingGeneration = 0L
            // The ringing call that is on the banner for good (BannerOnlyMark), until the display is next switched on.
            @Volatile private var bannerOnlyMark: BannerOnlyMark? = null
            // Display-on events onto the lock screen (ACTION_SCREEN_ON while locked).
            @Volatile private var screenOnEpoch = 0
            // The banner-only call whose call screen the user opened themselves (banner / bubble tap): kept, never sent back.
            @Volatile private var userOpenedCallScreenCallId: String? = null
            // The ringing call the user silenced with the power key while its call screen was opening: nothing is opened
            // for it (the display stays off) until ACTION_SCREEN_ON.
            @Volatile private var silencedCallId: String? = null
            // Set when the call was answered from the banner in another app: the next ongoing notification pops
            // as a banner once (option A) and the floating call pill is shown (option B).
            @Volatile private var answeredFromBannerPopPending = false
            private var transitionWakeLock: PowerManager.WakeLock? = null
            // Incoming-call ringtone, played via the system ringtone player (android.media.Ringtone).
            private var incomingRingtone: android.media.Ringtone? = null
            private val SYSTEM_RINGTONE_VERIFY_DELAY_MS = 700L
            private var activeIncomingRingtoneKey: String? = null
            private var incomingRingtoneSilencedForCurrentCall = false
            private var screenStateReceiver: BroadcastReceiver? = null
            private var lastScreenOffAtElapsedMs: Long = 0L
            private var lastAppInitiatedDisconnectAtElapsedMs: Long = 0L
            // While a call is on a Bluetooth route, other apps are paused (exclusive focus) and their sounds silenced
            // (see BluetoothCallFocus and BluetoothCallSilence, both in BluetoothCallSilence.kt).
            private val btCallFocus by lazy {
                BluetoothCallFocus(getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)
            }
            private val btCallSilence by lazy {
                BluetoothCallSilence(
                    AndroidSoundLevels(getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager),
                    PrefsSavedSound(getSharedPreferences(CALL_SILENCE_PREFS, Context.MODE_PRIVATE))
                )
            }

            /** Applies the Bluetooth-call guards to the calls that are live now. */
            private fun syncBluetoothCallGuards(calls: List<Call>) {
                val onBluetoothCall = callIsOnBluetoothRoute(
                    callActive = calls.any { it.state == Call.STATE_ACTIVE },
                    routeIsBluetooth = callAudioState?.route == CallAudioState.ROUTE_BLUETOOTH
                )
                btCallFocus.sync(onBluetoothCall)
                btCallSilence.sync(
                    bluetoothSilenceApplies(onBluetoothCall, callRinging = calls.any { it.state == Call.STATE_RINGING })
                )
            }
            private var lastPowerEndRecoveryCallId: String = ""

            fun logCall(msg: String) {
                Log.e(
                    TAG_CALL_FORENSIC,
                    "[t=${android.os.SystemClock.elapsedRealtime()}][thread=${Thread.currentThread().name}] $msg"
                )
            }

            fun hasActiveCall(): Boolean {
                return getLiveCalls().isNotEmpty()
            }

    override fun onBringToForeground(showDialpad: Boolean) {
        val activeCalls = getLiveCalls().filter { it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING }
        if (activeCalls.isEmpty()) {
            Log.w(P2P_FORENSIC_TAG, "onBringToForeground blocked: zero active calls")
            return
        }
        super.onBringToForeground(showDialpad)
        logOemDialerFallbackServiceEvent("onBringToForeground", showDialpad)
        // A ringing call whose call screen the app is already opening is not opened a second time from here.
        ringingCall()?.let { ringing ->
            val ringingId = stableCallId(ringing)
            if (!showDialpad && (openingSession?.callId == ringingId || isBannerOnly(bannerOnlyMark, ringingId, screenOnEpoch))) {
                Log.w(P2P_FORENSIC_TAG, "onBringToForeground skipped callId=$ringingId reason=incoming_surface_owned")
                return
            }
        }
        val currentState = runCatching { getCurrentCallStateFromSync() }.getOrNull()
        Log.w(
            P2P_FORENSIC_TAG,
            "ui_launch_owner source=MyInCallService.onBringToForeground owner=launchCallUI showDialpad=$showDialpad"
        )
        launchCallUI(
            reason = "onBringToForeground",
            showDialpad = showDialpad,
            rawNumber = currentState?.primaryNumber.orEmpty(),
            initialStateHint = currentState?.primaryState.orEmpty(),
            initialNameHint = currentState?.primaryName.orEmpty(),
            isConferenceHint = currentState?.isConference == true
        )
    }

    companion object {
                val videoCallVersion = MutableStateFlow(0)
                private var instance: MyInCallService? = null
                private var callStateListener: ((UnifiedCallState) -> Unit)? = null
                private var callUIListener: ((UnifiedCallState) -> Unit)? = null
                @Volatile private var lastCallUiSnapshot: UnifiedCallState? = null
                @Volatile private var lastTerminalUiSnapshot: UnifiedCallState? = null
                // Set when the first live call of a session is added: every call that overlaps it shares this id.
                @Volatile private var callUiSessionId: String = ""
                private const val TRANSIENT_CALL_GAP_MS: Long = 5000L
                private const val TAG_CALL_FORENSIC = "CallForensic"
                private const val ACTION_DISCONNECT_CALL = "DISCONNECT_CALL"
                // Call notification was removed (swipe/Clear all on some phones): put it straight back.
                private const val ACTION_REPOST_CALL_NOTIFICATION = "REPOST_CALL_NOTIFICATION"
                private const val ACTION_START_INCALL_KEEPALIVE = "com.caller.ACTION_START_INCALL_KEEPALIVE"
                const val VOICEMAIL_FILE_PREFIX = "Voicemail"

                /** Whether the app's main screen was visible when the current call session began. */
                @Volatile var appWasOnScreenAtCallStart = false

                /**
                 * elapsedRealtime of the most recent onCallAdded. A dial that never reaches Telecom (the OEM
                 * refuses placeCall and shows its own "Call not sent") never updates this, so the dialer can tell
                 * its own "Call not sent" apart from a call that really started.
                 */
                @Volatile var lastCallAddedElapsedRealtime: Long = 0L

                @Volatile private var boundByTelecom = false

                /**
                 * Whether Telecom is bound to this app's call service, i.e. the phone's call (if any) is this app's. A call
                 * in the service proves it too: Android may reuse a cached binding without calling onBind again.
                 */
                fun isBoundByTelecom(): Boolean = boundByTelecom || instance?.hasActiveCall() == true

                fun getInstance(): MyInCallService? = instance
                fun peekLastCallUiSnapshot(): UnifiedCallState? = lastCallUiSnapshot
                fun currentCallUiSessionId(): String = callUiSessionId

                fun setCallStateListener(listener: ((UnifiedCallState) -> Unit)?) {
                    callStateListener = listener
                }

                fun clearCallStateListener(listener: ((UnifiedCallState) -> Unit)?) {
                    if (listener == null || callStateListener === listener) {
                        callStateListener = null
                    }
                }
                
                fun setCallUIListener(listener: ((UnifiedCallState) -> Unit)?) {
                    callUIListener = listener
                    // CRITICAL FIX: Instantly push live state to CallScreen to destroy the blank Ghost Screen
                    if (listener != null) {
                        instance?.forceUpdateUI()
                    }
                }

                fun clearCallUIListener(listener: ((UnifiedCallState) -> Unit)?) {
                    if (listener == null || callUIListener === listener) {
                        callUIListener = null
                    }
                }
            }

            private fun cacheLastCallUiSnapshot(state: UnifiedCallState, source: String) {
                lastCallUiSnapshot = state.copy(sessionId = callUiSessionId)
                if (state.isInCall) {
                    lastLiveCallSeenAtMs = System.currentTimeMillis()
                }
                Log.w(
                    P2P_FORENSIC_TAG,
                    "call_ui_snapshot action=cache source=$source state=${state.primaryState} number=${maskP2PNumberForLog(state.primaryNumber)} name=${maskP2PDisplayValueForLog(state.primaryName)} sim=${state.simLabel}"
                )
                if (state.isInCall && state.primaryCallId.isNotBlank()) {
                    logCallerDisplayResolution(
                        event = "ui_publish",
                        callKey = state.primaryCallId,
                        rawNumber = state.primaryNumber,
                        extra = "source=$source state=${state.primaryState}",
                        windowMs = 1000L
                    )
                }
            }

            private fun resolveSimLabel(call: Call?): String {
                val handle = call?.details?.accountHandle ?: return ""
                return DualSimFixes.resolveCompactSimLabel(this, handle)
            }
            private fun clearLastCallUiSnapshot(source: String) {
                lastCallUiSnapshot = null
                Log.w(P2P_FORENSIC_TAG, "call_ui_snapshot action=clear source=$source")
            }

            private fun clearTerminalUiSnapshot(source: String) {
                if (lastTerminalUiSnapshot != null) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_ui_terminal action=clear source=$source callId=${lastTerminalUiSnapshot?.primaryCallId.orEmpty()}"
                    )
                }
                lastTerminalUiSnapshot = null
            }

            private lateinit var bgHandler: Handler
            private var notificationReposterActive: AtomicBoolean = AtomicBoolean(false)
            @Volatile private var lastNotificationStateKey: String? = null
            private var pendingDisconnect = false
            private var pendingDisconnectCleanup: Runnable? = null
            private var transientEmptyRecoveryRunnable: Runnable? = null
            private var lastLiveCallSeenAtMs: Long = 0L
            @Volatile private var bubbleSuppressedForTermination = false
            @Volatile private var isServiceExplicitlyStarted = false
            @Volatile private var isSelfKeepAliveBound = false

            private val selfKeepAliveConnection = object : android.content.ServiceConnection {
                override fun onServiceConnected(name: android.content.ComponentName?, service: android.os.IBinder?) {
                    Log.w(P2P_FORENSIC_TAG, "incall_self_keepalive_bound connected=true")
                }

                override fun onServiceDisconnected(name: android.content.ComponentName?) {
                    isSelfKeepAliveBound = false
                    Log.w(P2P_FORENSIC_TAG, "incall_self_keepalive_bound connected=false")
                }
            }

            private fun ensureSelfKeepAliveBound() {
                if (isSelfKeepAliveBound) return
                runCatching {
                    val bindIntent = Intent(applicationContext, MyInCallService::class.java).apply {
                        action = ACTION_START_INCALL_KEEPALIVE
                    }
                    isSelfKeepAliveBound = applicationContext.bindService(
                        bindIntent,
                        selfKeepAliveConnection,
                        Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_ABOVE_CLIENT
                    )
                    Log.w(P2P_FORENSIC_TAG, "incall_self_keepalive_bind requested result=$isSelfKeepAliveBound")
                }.onFailure { e ->
                    Log.e(P2P_FORENSIC_TAG, "incall_self_keepalive_bind failed: ${e.message}", e)
                }
            }

            private fun releaseSelfKeepAliveBinding() {
                if (!isSelfKeepAliveBound) return
                isSelfKeepAliveBound = false
                runCatching {
                    applicationContext.unbindService(selfKeepAliveConnection)
                    Log.w(P2P_FORENSIC_TAG, "incall_self_keepalive_unbind success")
                }.onFailure { e ->
                    Log.w(P2P_FORENSIC_TAG, "incall_self_keepalive_unbind ignored: ${e.message}")
                }
            }

            /** A Telecom call counts only while Telecom is bound to this service: otherwise the system dialer holds it. */
            private fun isTelecomFrameworkInCall(): Boolean {
                if (!isBoundByTelecom()) return false
                return runCatching {
                    (getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)?.isInCall == true
                }.getOrDefault(false)
            }

            private fun hasLiveOrStickyCallSession(): Boolean {
                if (getLiveCalls().isNotEmpty()) return true
                if (lastCallUiSnapshot?.isInCall == true && !bubbleSuppressedForTermination) return true
                return !bubbleSuppressedForTermination && isTelecomFrameworkInCall()
            }

            /**
             * Keeps WidgetCallActivity's transient task hidden from Recents. Once no call is left the phone app's one
             * Recents card is the main screen's again (see showPhoneRecentsCard).
             */
            private fun syncCallTasksInRecents() {
                runCatching {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return
                    am.appTasks.forEach { task ->
                        val baseClass = runCatching {
                            task.taskInfo.baseIntent.component?.className.orEmpty()
                        }.getOrDefault("")
                        if (baseClass == WidgetCallActivity::class.java.name) task.setExcludeFromRecents(true)
                    }
                    if (getLiveCalls().isEmpty()) showPhoneRecentsCard(this, PhoneScreen.MAIN)
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "app_tasks_sync_recents callTasksOnly=true taskCount=${am.appTasks.size}"
                    )
                }
            }

            private fun acquireSurvivalWakeLockIfNeeded() {
                runCatching {
                    if (transitionWakeLock == null) {
                        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                        transitionWakeLock = powerManager.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "CallerApp::InCallSurvivalLock"
                        ).apply {
                            setReferenceCounted(false)
                        }
                    }
                    if (transitionWakeLock?.isHeld == false) {
                        transitionWakeLock?.acquire(4 * 60 * 60 * 1000L)
                    }
                    startCallWakeLockWatchdog()
                    InCallServiceEnhancements.warmUpProcess(this)
                }
            }

            private var callWakeLockIdleChecks = 0
            private val callWakeLockWatchdog = object : Runnable {
                override fun run() {
                    val lock = transitionWakeLock
                    if (lock?.isHeld != true) return
                    val live = getLiveCalls().size
                    val framework = isTelecomFrameworkInCall()
                    callWakeLockIdleChecks = if (live == 0 && !framework) callWakeLockIdleChecks + 1 else 0
                    if (shouldReleaseIdleCallWakeLock(live, framework, callWakeLockIdleChecks)) {
                        runCatching { lock.release() }
                        Log.w(P2P_FORENSIC_TAG, "call_wake_lock action=release reason=no_call_for_${callWakeLockIdleChecks}_checks")
                        return
                    }
                    bgHandler.postDelayed(this, CALL_WAKE_LOCK_WATCHDOG_MS)
                }
            }

            /** While the in-call wake lock is held, check every minute that a call still needs it (battery). */
            private fun startCallWakeLockWatchdog() {
                if (!::bgHandler.isInitialized) return
                callWakeLockIdleChecks = 0
                bgHandler.removeCallbacks(callWakeLockWatchdog)
                bgHandler.postDelayed(callWakeLockWatchdog, CALL_WAKE_LOCK_WATCHDOG_MS)
            }

            /**
             * Explicitly promotes MyInCallService to a started + bound ForegroundService
             * (ServiceRecord.startRequested = true, hasForegroundServices = true) independent of
             * CallActivity or MainActivity lifecycle.
             */
            private fun ensureServiceExplicitlyStarted(call: Call? = null) {
                acquireSurvivalWakeLockIfNeeded()
                ensureSelfKeepAliveBound()
                val targetCall = call ?: getLiveCalls().firstOrNull()
                if (targetCall != null) {
                    val isConf = targetCall.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true
                    val rawNum = if (isConf) "Conference" else targetCall.details?.handle?.schemeSpecificPart.orEmpty()
                    val stateHint = stateToUiStateHint(targetCall.state)
                    val (_, nameHint) = resolveCallIdentity(targetCall, "ensureServiceExplicitlyStarted")
                    if (stateHint != "RINGING") {
                        startImmediateCallForeground(
                            phoneNumber = rawNum,
                            contactName = nameHint.ifBlank {
                                if (isConf) "Conference Call" else rawNum.ifBlank { "Ongoing Call" }
                            },
                            isConf = isConf,
                            callState = stateHint
                        )
                    }
                } else if (lastCallUiSnapshot?.isInCall == true) {
                    val snap = lastCallUiSnapshot!!
                    if (snap.primaryState != "RINGING") {
                        startImmediateCallForeground(
                            phoneNumber = snap.primaryNumber,
                            contactName = snap.primaryName.ifBlank { snap.primaryNumber.ifBlank { "Ongoing Call" } },
                            isConf = snap.isConference,
                            callState = snap.primaryState.ifBlank { "ACTIVE" }
                        )
                    }
                }
                if (!isServiceExplicitlyStarted) {
                    runCatching {
                        val keepAliveIntent = Intent(applicationContext, MyInCallService::class.java).apply {
                            action = ACTION_START_INCALL_KEEPALIVE
                        }
                        ContextCompat.startForegroundService(applicationContext, keepAliveIntent)
                        isServiceExplicitlyStarted = true
                        Log.w(P2P_FORENSIC_TAG, "incall_service_explicit_start startRequested=true")
                    }.onFailure { e ->
                        Log.e(P2P_FORENSIC_TAG, "incall_service_explicit_start failed: ${e.message}", e)
                    }
                }
                syncCallTasksInRecents()
            }

            /**
             * Invoked when the user leaves CallActivity or MainActivity via Back, Home, or Recents gesture
             * while a call is active. Keeps the service independent and surfaces the floating call bubble.
             */
            fun onActivityLeftDuringCall(source: String, callScreenSessionId: String = "") {
                if (!hasLiveOrStickyCallSession()) return
                Log.w(P2P_FORENSIC_TAG, "incall_activity_left source=$source liveCalls=${getLiveCalls().size}")
                CallBubbleOverlay.isCallActivityVisible = false
                // The user left the call screen that was showing (or opening for) the ringing call: from now on that call
                // is on the banner (set before the re-post below, so it cannot re-open the full screen after the banner).
                // Not for the power key / lock (userNavigatedAway), and not when another call-screen instance is still up
                // (an old instance stopping after a new one started).
                // Only the call screen of THIS call's session (an old call's screen being backgrounded is not the user).
                val ownSession = callScreenSessionId.isBlank() || callScreenSessionId == callUiSessionId
                val userLeftCallScreen = ownSession && (
                    source == "CallActivity.onUserLeaveHint" ||
                        (source.startsWith("CallActivity") && !isCallScreenStartedForCurrentCall())
                    )
                if (userLeftCallScreen && userNavigatedAway()) {
                    ringingCall()?.let { ringing ->
                        val ringingId = stableCallId(ringing)
                        if (ringingId == quietIncomingCallId || ringingId == openingSession?.callId) {
                            markBannerOnly(ringingId, "user_left_call_screen:$source")
                        }
                    }
                }
                // CallActivity clears the suppression itself before its direct pill attempt.
                if (source == "MainActivity.onUserLeaveHint" || source == "MainActivity.onBackPressed") {
                    CallBubbleOverlay.onUserLeftToHome()
                }
                ensureServiceExplicitlyStarted(getLiveCalls().firstOrNull())
                startNotificationRepost(forceRefresh = true)
                showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
            }

            /**
             * Invoked when CallActivity or MainActivity is destroyed (e.g. swiped from Recents)
             * while a call is still active. Immediately re-asserts foreground service priority,
             * WakeLock, notification, and overlay so Telecom never hands over to the system dialer.
             */
            fun onCallUiHostDestroyed(source: String) {
                if (!hasLiveOrStickyCallSession()) return
                Log.w(
                    P2P_FORENSIC_TAG,
                    "incall_host_activity_destroyed source=$source liveCalls=${getLiveCalls().size} terminationSuppressed=$bubbleSuppressedForTermination"
                )
                // Not cleared here: the call screen clears it itself (onPause/onDestroy), and the main screen going says
                // nothing about a call screen that is still showing (no pill over it).
                acquireSurvivalWakeLockIfNeeded()
                syncCallTasksInRecents()
                isServiceExplicitlyStarted = false
                ensureServiceExplicitlyStarted(getLiveCalls().firstOrNull())

                val currentState = runCatching { getCurrentCallStateFromSync() }.getOrNull()
                    ?.takeIf { it.isInCall }
                    ?: lastCallUiSnapshot?.takeIf { it.isInCall }
                if (currentState != null) {
                    if (currentState.primaryState == "RINGING") {
                        showIncomingCallNotification(currentState.primaryNumber, currentState.primaryName)
                    } else {
                        showOngoingCallNotification(
                            currentState.primaryNumber,
                            currentState.primaryName,
                            currentState.isConference,
                            currentState.primaryState.ifBlank { "ACTIVE" }
                        )
                    }
                }
                startNotificationRepost(forceRefresh = true)
                showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
            }

            // --- CALL STATE MACHINE TRACKERS ---
            private val callDirectionTracker = java.util.concurrent.ConcurrentHashMap<String, String>()
            private val callAnswerTracker = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            private val callMachineCallbackTracker = java.util.concurrent.ConcurrentHashMap<String, Call.Callback>()
            private data class CallTimerState(
                val callId: String,
                var accumulatedActiveMillis: Long = 0L,
                var lastActiveStartElapsedRealtime: Long? = null,  // PATCHED: Changed from 0L to nullable
                var currentCallState: Int = Call.STATE_NEW,
                var isConference: Boolean = false,
                var parentConferenceId: String? = null,
                var disconnected: Boolean = false
            )
            private val callTimerStates = java.util.concurrent.ConcurrentHashMap<String, CallTimerState>()
            private val callTimerKeyAliases = java.util.concurrent.ConcurrentHashMap<String, String>()
            private val callDisplayResolutionCache = java.util.concurrent.ConcurrentHashMap<String, CallerDisplayResolution>()
            // Whether a call's unsaved number has been saved meanwhile is asked on this thread, not on the main thread,
            // and at most every SAVED_CONTACT_RECHECK_MS per call (code check 2026-12-02: it ran on every call event).
            private val savedContactRecheck = java.util.concurrent.Executors.newSingleThreadExecutor()
            private val savedContactRecheckAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
            private val missedNotificationTracker = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            // Calls that already showed our "Call not sent" message, so it is shown at most once per call.
            private val callNotSentTracker = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            private val p2pCallSendTracker = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            private var lastUiLaunchAt = 0L
            private var lastUiLaunchKey = ""

            private fun getSafeCalls(): List<Call> {
                return try {
                    calls ?: emptyList()
                } catch (e: Exception) {
                    Log.w("MyInCallService", "Telecom not attached yet: ${e.message}")
                    emptyList()
                }
            }

            private fun isDirectBootPhase(): Boolean {
                return try {
                    val userManager = getSystemService(Context.USER_SERVICE) as UserManager
                    userManager.isUserUnlocked.not()
                } catch (_: Exception) {
                    false
                }
            }

            private fun isPowerSaveModeEnabledForDiagnostics(): Boolean {
                return try {
                    val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                    powerManager.isPowerSaveMode
                } catch (_: Exception) {
                    false
                }
            }

            private fun isIgnoringBatteryOptimizationsForDiagnostics(): Boolean {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
                return try {
                    val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                    powerManager.isIgnoringBatteryOptimizations(packageName)
                } catch (_: Exception) {
                    false
                }
            }

            private fun logOemDialerFallbackServiceEvent(event: String, showDialpad: Boolean? = null) {
                val liveCalls = getLiveCalls()
                val stickySnapshot = lastCallUiSnapshot
                val powerSaveMode = isPowerSaveModeEnabledForDiagnostics()
                val batteryExempt = isIgnoringBatteryOptimizationsForDiagnostics()
                val defaultDialerPackage = try {
                    resolveDefaultDialerPackage(this@MyInCallService)
                } catch (_: Exception) {
                    ""
                }
                val isDefaultDialer = defaultDialerPackage == packageName
                val evidence = mutableListOf<String>()
                if (powerSaveMode) evidence += "power_save_active"
                if (liveCalls.isNotEmpty()) evidence += "framework_live_calls=${liveCalls.size}"
                if (stickySnapshot?.isInCall == true) evidence += "sticky_call_snapshot"
                if (!isDefaultDialer) evidence += "default_dialer_role_not_ours"
                if (!batteryExempt) evidence += "battery_exemption_missing"

                val oemFallbackSuspected =
                    powerSaveMode &&
                        (liveCalls.isNotEmpty() || stickySnapshot?.isInCall == true)

                val message =
                    "service_oem_fallback_probe event=$event showDialpad=${showDialpad ?: false} powerSaveMode=$powerSaveMode " +
                        "batteryExempt=$batteryExempt liveCalls=${liveCalls.size} " +
                        "stickyInCall=${stickySnapshot?.isInCall == true} stickyState=${stickySnapshot?.primaryState.orEmpty()} " +
                        "stickyCallId=${stickySnapshot?.primaryCallId.orEmpty()} isDefaultDialer=$isDefaultDialer " +
                        "defaultDialerPackage=${if (defaultDialerPackage.isBlank()) "unknown" else defaultDialerPackage} " +
                        "evidence=${if (evidence.isEmpty()) "none" else evidence.joinToString("+")} " +
                        "confidence=${if (event == "onDestroy" && oemFallbackSuspected) "high" else if (oemFallbackSuspected) "medium" else "low"} " +
                        "oem_fallback_path_reached=${if (oemFallbackSuspected) "yes" else "no"}"

                if (event == "onDestroy" && oemFallbackSuspected) {
                    Log.wtf(P2P_FORENSIC_TAG, message)
                    UltraForensicLogger.ultra("MyInCallService", "OEM_DIALER_FALLBACK_SERVICE_DESTROY", message)
                } else {
                    Log.w(P2P_FORENSIC_TAG, message)
                    UltraForensicLogger.forensic("MyInCallService", "OEM_DIALER_FALLBACK_SERVICE_EVENT", message)
                }
            }

            private fun getLiveCalls(): List<Call> {
                return getSafeCalls().filter {
                    it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
                }
            }

            /**
             * The overlay must not rely on a sticky UI snapshot while a user-initiated
             * disconnect is still being processed by Telecom.
             */
            fun isOngoingCallForBubble(): Boolean =
                !bubbleSuppressedForTermination && getLiveCalls().isNotEmpty()

            private fun getLiveTopLevelCalls(allCalls: List<Call> = getSafeCalls()): List<Call> {
                return allCalls.filter {
                    it.parent == null &&
                        it.state != Call.STATE_DISCONNECTED &&
                        it.state != Call.STATE_DISCONNECTING
                }
            }

            private fun stableCallId(call: Call?): String = call?.hashCode()?.toString().orEmpty()

            // Top-level conference detection for TIMER OWNERSHIP purposes only.
            // Critical: child calls (call.parent != null) must NEVER be treated as "conference keys".
            private fun isTopLevelConferenceForTimer(call: Call?): Boolean {
                if (call == null) return false
                if (call.parent != null) return false
                return (call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true) ||
                    (call.children?.isNotEmpty() == true)
            }

            private fun resolveCallTimerStateKey(call: Call?): String {
                if (call == null) return ""
                val objectCallId = stableCallId(call)
                if (objectCallId.isBlank()) return ""

                val isConferenceTopLevel = isTopLevelConferenceForTimer(call)

                // PINPOINT FIX: Use unique per-call-leg keys to prevent timer state collision
                // Child calls: child:<stableCallId> (unique per call object)
                // Conference calls: conference:<stableCallId> (unique per conference object)
                val expectedKey = when {
                    isConferenceTopLevel -> "conference:$objectCallId"
                    else -> "child:$objectCallId"
                }

                val existingKey = callTimerKeyAliases[objectCallId]
                if (existingKey == null) {
                    callTimerKeyAliases[objectCallId] = expectedKey
                    UltraForensicLogger.info(
                        "CallTimerStrict",
                        "KEY_ALIAS_SET",
                        "telecomId=$objectCallId stableCallKey=$expectedKey isConferenceTopLevel=$isConferenceTopLevel " +
                            "timestamp=${SystemClock.elapsedRealtime()} reason=initial_assignment"
                    )
                    return expectedKey
                }

                // Pinpoint fix: allow one-way rotation ONLY when the call becomes a TOP-LEVEL conference.
                // This is the exact merge-time failure mode: conference call must never keep a child key.
                if (isConferenceTopLevel && !existingKey.startsWith("conference:")) {
                    callTimerKeyAliases[objectCallId] = expectedKey
                    UltraForensicLogger.info(
                        "CallTimerStrict",
                        "KEY_ALIAS_ROTATE_TO_CONFERENCE",
                        "telecomId=$objectCallId oldStableCallKey=$existingKey newStableCallKey=$expectedKey " +
                            "timestamp=${SystemClock.elapsedRealtime()} reason=conference_promotion"
                    )
                    return expectedKey
                }

                // Keep existing mapping to prevent timer resets due to transient details updates
                return existingKey
            }

            private fun hasLiveTimerStateAlias(timerKey: String, excludingCallId: String): Boolean {
                if (timerKey.isBlank()) return false
                return getSafeCalls().any { candidate ->
                    val candidateCallId = stableCallId(candidate)
                    candidateCallId != excludingCallId &&
                        candidate.state != Call.STATE_DISCONNECTED &&
                        candidate.state != Call.STATE_DISCONNECTING &&
                        resolveCallTimerStateKey(candidate) == timerKey
                }
            }

            private fun updateCallTimerStateStrict(call: Call?, newState: Int) {
                if (call == null) return
                val objectCallId = stableCallId(call)
                if (objectCallId.isBlank()) return
                val timerKey = resolveCallTimerStateKey(call)
                if (timerKey.isBlank()) return

                val isConf = isTopLevelConferenceForTimer(call)
                val parentId = call.parent?.let { stableCallId(it) }

                val timerState = callTimerStates.getOrPut(timerKey) {
                    CallTimerState(
                        callId = timerKey,
                        isConference = isConf,
                        parentConferenceId = parentId,
                        currentCallState = Call.STATE_NEW
                    )
                }

                val mergeJustHappened = timerState.parentConferenceId != parentId
                
                // Capture previous parent ID before updating state
                val prevParentId = timerState.parentConferenceId
                
                timerState.isConference = isConf
                timerState.parentConferenceId = parentId

                val previousState = timerState.currentCallState
                if (previousState == newState && !mergeJustHappened) return

                val nowElapsed = SystemClock.elapsedRealtime()
                
                // <<< PATCH START: ELIMINATE THE OVERCOUNT BUG >>>
                // Child calls continue counting even when merged into conference
                // All ACTIVE calls accumulate time regardless of conference status
                val wasActive = previousState == Call.STATE_ACTIVE
                val isNowActive = newState == Call.STATE_ACTIVE
                // <<< PATCH END >>>
                val holdJustHappened = wasActive && newState == Call.STATE_HOLDING
                val resumeJustHappened = previousState == Call.STATE_HOLDING && isNowActive

                val prevAccumulated = timerState.accumulatedActiveMillis
                val prevLastStart = timerState.lastActiveStartElapsedRealtime

                if (wasActive && !isNowActive) {
                    if (timerState.lastActiveStartElapsedRealtime != null) {  // PATCHED: Check for null instead of > 0L
                        timerState.accumulatedActiveMillis += (nowElapsed - timerState.lastActiveStartElapsedRealtime!!).coerceAtLeast(0L)
                    }
                    timerState.lastActiveStartElapsedRealtime = null  // PATCHED: Set to null instead of 0L
                } else if (!wasActive && isNowActive) {
                    timerState.lastActiveStartElapsedRealtime = nowElapsed
                }

                timerState.currentCallState = newState
                if (newState == Call.STATE_DISCONNECTED || newState == Call.STATE_DISCONNECTING) {
                    timerState.disconnected = true
                    if (newState == Call.STATE_DISCONNECTED) {
                        runCatching { AccountDeviceHistoryManager.syncAccountNow(this@MyInCallService, showToast = false) }
                    }
                }

                // <<< PATCH START: MANDATORY FORENSIC LOGGING >>>
                val displayedElapsed = resolveCallTalkDurationStrictMillis(call, nowElapsed)
                UltraForensicLogger.info(
                    "CallTimerStrict",
                    "STATE_TRANSITION",
                    "stableCallKey=$timerKey " +
                    "telecomId=$objectCallId " +
                    "prevState=$previousState " +
                    "newState=$newState " +
                    "accumulatedActiveMillisBefore=$prevAccumulated " +
                    "accumulatedActiveMillisAfter=${timerState.accumulatedActiveMillis} " +
                    "activeStartElapsedRealtimeBefore=$prevLastStart " +
                    "activeStartElapsedRealtimeAfter=${timerState.lastActiveStartElapsedRealtime} " +
                    "isConference=$isConf " +
                    "parentConferenceKey=${parentId ?: "null"} " +
                    "mergeEvent=$mergeJustHappened " +
                    "displayedElapsed=$displayedElapsed " +
                    "timestamp=$nowElapsed " +
                    "reason=updateCallTimerStateStrict"
                )
                // <<< PATCH END >>>

                UltraForensicLogger.info(
                    "CallTimerStrict",
                    "STATE_TRANSITION",
                    "callObjectId=$objectCallId timerKey=$timerKey parentId=${parentId.orEmpty()} isConf=$isConf prevState=$previousState newState=$newState prevAccum=$prevAccumulated newAccum=${timerState.accumulatedActiveMillis} prevStart=$prevLastStart newStart=${timerState.lastActiveStartElapsedRealtime} merge=$mergeJustHappened hold=$holdJustHappened resume=$resumeJustHappened timestamp=$nowElapsed"
                )
            }

            private fun resolveCallTalkDurationStrictMillis(call: Call?, nowElapsed: Long = SystemClock.elapsedRealtime()): Long {
                if (call == null) return 0L
                val timerKey = resolveCallTimerStateKey(call)
                if (timerKey.isBlank()) return 0L
                val timerState = callTimerStates[timerKey] ?: return 0L

                var displayed = timerState.accumulatedActiveMillis
                // <<< PATCH START: FIX DISPLAY LOGIC - CHILD TIMERS CONTINUE IN CONFERENCE >>>
                // Show running timer for all ACTIVE calls (including conference children)
                if (timerState.currentCallState == Call.STATE_ACTIVE && 
                    timerState.lastActiveStartElapsedRealtime != null) {
                    displayed += (nowElapsed - timerState.lastActiveStartElapsedRealtime!!).coerceAtLeast(0L)
                }
                // <<< PATCH END >>>
                return displayed
            }

            private fun isCallTalkTimerRunningStrict(call: Call?): Boolean {
                if (call == null) return false
                val timerKey = resolveCallTimerStateKey(call)
                if (timerKey.isBlank()) return false
                val timerState = callTimerStates[timerKey] ?: return false
                // <<< PATCH START: FIX RUNNING CHECK - CHILD TIMERS CONTINUE IN CONFERENCE >>>
                // Report running for all ACTIVE calls (including conference children)
                return timerState.currentCallState == Call.STATE_ACTIVE && 
                       timerState.lastActiveStartElapsedRealtime != null
                // <<< PATCH END >>>
            }

            private fun isConferenceCall(call: Call?): Boolean {
                return call?.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true
            }

            private fun canUseCapability(call: Call?, capability: Int): Boolean {
                return try {
                    call?.details?.can(capability) == true
                } catch (_: Exception) {
                    false
                }
            }

            private fun isMergeReadyTopLevelCall(call: Call?): Boolean {
                val state = call?.state ?: return false
                return when (state) {
                    Call.STATE_ACTIVE, Call.STATE_HOLDING -> true
                    else -> false
                }
            }

            private fun findConferenceableMergePair(liveTopLevelCalls: List<Call>): Pair<Call, Call>? {
                for (host in liveTopLevelCalls) {
                    val peer = try {
                        host.conferenceableCalls.firstOrNull { candidate ->
                            candidate != host && liveTopLevelCalls.any { it == candidate }
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (peer != null) {
                        return host to peer
                    }
                }
                return null
            }

            private fun canMergeCalls(liveTopLevelCalls: List<Call>): Boolean {
                if (liveTopLevelCalls.size < 2) return false

                val mergeReadyCalls = liveTopLevelCalls.filter(::isMergeReadyTopLevelCall)
                if (mergeReadyCalls.size < 2) return false

                if (mergeReadyCalls.any { canUseCapability(it, Call.Details.CAPABILITY_MERGE_CONFERENCE) }) {
                    return true
                }

                if (findConferenceableMergePair(mergeReadyCalls) != null) {
                    return true
                }

                val standaloneCount = mergeReadyCalls.count { !isConferenceCall(it) }
                val hasConference = mergeReadyCalls.any(::isConferenceCall)
                return standaloneCount >= 2 || (hasConference && standaloneCount >= 1)
            }

            private fun buildCallResolutionKey(call: Call?, rawNumber: String): String {
                val callId = stableCallId(call)
                if (callId.isNotBlank()) {
                    return callId
                }
                val snapshot = buildP2PNumberSnapshot(rawNumber)
                return snapshot.normalized.ifBlank {
                    snapshot.last10.ifBlank {
                        snapshot.digits.ifBlank {
                            rawNumber.ifBlank { "unknown_call" }
                        }
                    }
                }
            }

            private fun isUsableResolvedName(name: String, rawNumber: String): Boolean {
                return name.isNotBlank() && name != "Unknown" && name != rawNumber
            }

            private fun logCallerDisplayResolution(
                event: String,
                callKey: String,
                rawNumber: String,
                extra: String,
                windowMs: Long = 5000L
            ) {
                val snapshot = buildP2PNumberSnapshot(rawNumber)
                logP2PThrottled(
                    level = Log.WARN,
                    dedupeKey = "caller_display:$event:$callKey:$extra",
                    message = "caller_display_$event callId=$callKey hasNumber=${snapshot.lookupKeys.isNotEmpty()} $extra",
                    windowMs = windowMs
                )
            }

            /**
             * Whether the unsaved number of a live call was saved meanwhile (the old inline check on every call event).
             * Asked on [savedContactRecheck]; when a name is found, the cache is upgraded on the main thread and the
             * call screen is refreshed, as long as the call is still there.
             */
            private fun recheckSavedContactInBackground(callKey: String, rawNumber: String) {
                val now = SystemClock.elapsedRealtime()
                val last = savedContactRecheckAt[callKey]
                if (last != null && now - last < SAVED_CONTACT_RECHECK_MS) return
                savedContactRecheckAt[callKey] = now
                savedContactRecheck.execute {
                    val fetchedName = runCatching { getContactName(rawNumber) }.getOrNull() ?: return@execute
                    if (!isUsableResolvedName(fetchedName, rawNumber)) return@execute
                    val fetchedPhotoUri = runCatching { getContactPhotoUri(rawNumber) }.getOrNull()
                    Handler(Looper.getMainLooper()).post {
                        val cached = callDisplayResolutionCache[callKey] ?: return@post
                        if (cached.source == "saved_contact") return@post
                        callDisplayResolutionCache[callKey] = CallerDisplayResolution(fetchedName, "saved_contact", fetchedPhotoUri)
                        logCallerDisplayResolution(
                            event = "upgrade_saved_contact",
                            callKey = callKey,
                            rawNumber = rawNumber,
                            extra = "source=background_recheck winner=saved_contact name=${maskP2PDisplayValueForLog(fetchedName)}"
                        )
                        forceUpdateUI()
                    }
                }
            }

            private fun clearCallDisplayResolution(call: Call?, rawNumber: String, reason: String) {
                val callKey = buildCallResolutionKey(call, rawNumber)
                savedContactRecheckAt.remove(callKey)
                if (callDisplayResolutionCache.remove(callKey) != null) {
                    logCallerDisplayResolution(
                        event = "clear",
                        callKey = callKey,
                        rawNumber = rawNumber,
                        extra = "reason=$reason",
                        windowMs = 1000L
                    )
                }
            }

            private fun getEffectiveCallState(call: Call?): Int {
                if (call == null) return Call.STATE_NEW
                val rawState = call.state
                if (rawState == Call.STATE_DISCONNECTED || rawState == Call.STATE_DISCONNECTING) {
                    return rawState
                }

                val parent = call.parent ?: return rawState
                val parentState = getEffectiveCallState(parent)
                val parentIsConference = parent.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true

                return when {
                    parentState == Call.STATE_HOLDING -> Call.STATE_HOLDING
                    parentState == Call.STATE_DISCONNECTED || parentState == Call.STATE_DISCONNECTING -> Call.STATE_DISCONNECTED
                    parentIsConference && parentState == Call.STATE_ACTIVE &&
                        rawState != Call.STATE_RINGING &&
                        rawState != Call.STATE_DIALING &&
                        rawState != Call.STATE_CONNECTING &&
                        rawState != Call.STATE_SELECT_PHONE_ACCOUNT -> Call.STATE_ACTIVE
                    else -> rawState
                }
            }

            private fun uiStateLabelForCall(call: Call?): String {
                val effectiveState = getEffectiveCallState(call)
                return when (effectiveState) {
                    Call.STATE_ACTIVE -> "ACTIVE"
                    Call.STATE_HOLDING -> "HOLDING"
                    Call.STATE_RINGING -> "RINGING"
                    Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> "DIALING"
                    Call.STATE_DISCONNECTING -> "DISCONNECTING"
                    Call.STATE_DISCONNECTED -> "DISCONNECTED"
                    else -> if (call != null) "TRANSITIONING" else "IDLE"
                }
            }

            private fun normalizeUiStateLabel(rawState: String, connectTimeMillis: Long): String {
                if (connectTimeMillis <= 0L) return rawState
                return when (rawState) {
                    "DIALING", "CONNECTING", "TRANSITIONING", "IDLE" -> "ACTIVE"
                    else -> rawState
                }
            }

            private fun resolvePrimaryCall(
                active: Call?,
                holding: Call?,
                ringing: Call?,
                dialing: Call?,
                conference: Call?,
                fallback: Call? = null
            ): Call? {
                // Foreground ownership must stay with the transitioning call first.
                return ringing ?: dialing ?: active ?: holding ?: conference ?: fallback
            }

            private fun resolveSecondaryCall(
                primaryCall: Call?,
                active: Call?,
                holding: Call?,
                ringing: Call?,
                dialing: Call?,
                conference: Call?,
                fallbackCalls: List<Call> = emptyList()
            ): Call? {
                return listOfNotNull(holding, active, ringing, dialing, conference)
                    .distinct()
                    .firstOrNull { it != primaryCall }
                    ?: fallbackCalls.firstOrNull { it != primaryCall }
            }

            private fun logCallOwnershipSnapshot(
                source: String,
                liveTopLevelCalls: List<Call>,
                primaryCall: Call?,
                secondaryCall: Call?
            ) {
                val holdOwnerId = liveTopLevelCalls.firstOrNull { it.state == Call.STATE_HOLDING }?.let(::stableCallId).orEmpty()
                val timerOwnerId = primaryCall?.takeIf { resolveConnectTime(it) > 0L }?.let(::stableCallId).orEmpty()
                liveTopLevelCalls.forEachIndexed { index, call ->
                    val callId = stableCallId(call)
                    val parentId = stableCallId(call.parent)
                    val childIds = call.children?.joinToString(",") { stableCallId(it) }.orEmpty()
                    val uiSlot = when (call) {
                        primaryCall -> "PRIMARY"
                        secondaryCall -> "SECONDARY"
                        else -> "BACKGROUND"
                    }
                    val displayedLabel = when (call.state) {
                        Call.STATE_RINGING -> "RINGING"
                        Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> "DIALING"
                        Call.STATE_ACTIVE -> "ACTIVE"
                        Call.STATE_HOLDING -> "HOLDING"
                        else -> uiStateLabelForCall(call)
                    }
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_identity_matrix source=$source ts=${System.currentTimeMillis()} eventSource=sync callId=$callId state=${call.state} uiState=$displayedLabel parentId=$parentId childIds=$childIds uiSlot=$uiSlot displayedLabel=$displayedLabel holdOwner=$holdOwnerId timerOwner=$timerOwnerId rawNumber=${maskP2PNumberForLog(call.details?.handle?.schemeSpecificPart.orEmpty())} hash=${System.identityHashCode(call)} index=$index"
                    )
                }
            }

            private fun resolvePrimaryTopLevelCall(liveTopLevelCalls: List<Call>): Call? {
                var active: Call? = null
                var holding: Call? = null
                var ringing: Call? = null
                var dialing: Call? = null
                var conference: Call? = null

                for (c in liveTopLevelCalls) {
                    if (c.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true) {
                        conference = c
                    } else {
                        when (c.state) {
                            Call.STATE_ACTIVE -> active = c
                            Call.STATE_HOLDING -> holding = c
                            Call.STATE_RINGING -> ringing = c
                            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> dialing = c
                        }
                    }
                }

                return resolvePrimaryCall(
                    active = active,
                    holding = holding,
                    ringing = ringing,
                    dialing = dialing,
                    conference = conference,
                    fallback = liveTopLevelCalls.firstOrNull()
                )
            }

            private fun resolveDisconnectTarget(allCalls: List<Call>): Call? {
                val liveTopLevelCalls = getLiveTopLevelCalls(allCalls)
                return resolvePrimaryTopLevelCall(liveTopLevelCalls)
                    ?: liveTopLevelCalls.firstOrNull()
                    ?: allCalls.firstOrNull {
                        it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
                    }
            }

            private fun resolveConnectTime(primaryCall: Call?): Long {
                return primaryCall?.details?.connectTimeMillis ?: 0L
            }

            private fun isBluetoothCommunicationDevice(device: android.media.AudioDeviceInfo): Boolean {
                return when (device.type) {
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_HEARING_AID -> true
                    else -> false
                }
            }

            private fun resolveBluetoothDeviceName(
                currentAudioRoute: Int,
                supportedAudioRouteMask: Int,
                fallbackName: String? = null
            ): String? {
                val bluetoothSupported = supportedAudioRouteMask and CallAudioState.ROUTE_BLUETOOTH != 0
                if (!bluetoothSupported && currentAudioRoute != CallAudioState.ROUTE_BLUETOOTH) {
                    return fallbackName?.takeIf { it.isNotBlank() }
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    return fallbackName?.takeIf { it.isNotBlank() }
                }
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    ?: return fallbackName?.takeIf { it.isNotBlank() }
                val currentDeviceName = runCatching {
                    audioManager.communicationDevice
                        ?.takeIf(::isBluetoothCommunicationDevice)
                        ?.productName
                        ?.toString()
                        ?.trim()
                }.getOrNull()
                if (!currentDeviceName.isNullOrBlank()) {
                    return currentDeviceName
                }
                val availableDeviceName = runCatching {
                    audioManager.availableCommunicationDevices
                        .firstOrNull(::isBluetoothCommunicationDevice)
                        ?.productName
                        ?.toString()
                        ?.trim()
                }.getOrNull()
                if (!availableDeviceName.isNullOrBlank()) {
                    return availableDeviceName
                }
                return fallbackName?.takeIf { it.isNotBlank() }
            }

            private fun resolveCallPhotoUri(
                call: Call?,
                rawNumberHint: String = "",
                source: String = "resolveCallPhotoUri"
            ): String? {
                if (call == null) return null
                if (call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true) return null
                val rawNumber = rawNumberHint.ifBlank { call.details?.handle?.schemeSpecificPart.orEmpty() }
                if (rawNumber.isBlank()) return null
                val callKey = buildCallResolutionKey(call, rawNumber)
                callDisplayResolutionCache[callKey]?.photoUri?.let { cachedUri ->
                    if (cachedUri.isNotBlank()) return cachedUri
                }
                val resolvedPhotoUri = getContactPhotoUri(rawNumber)
                if (!resolvedPhotoUri.isNullOrBlank()) {
                    val existing = callDisplayResolutionCache[callKey]
                    if (existing != null && existing.photoUri != resolvedPhotoUri) {
                        callDisplayResolutionCache[callKey] = existing.copy(photoUri = resolvedPhotoUri)
                    }
                    logCallerDisplayResolution(
                        event = "photo",
                        callKey = callKey,
                        rawNumber = rawNumber,
                        extra = "source=$source result=hit",
                        windowMs = 1500L
                    )
                }
                return resolvedPhotoUri
            }

            private fun resolveCallIdentity(call: Call?, source: String = "resolveCallIdentity"): Pair<String, String> {
                if (call == null) return "" to "Unknown"
                if (call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true) {
                    return "Conference" to "Conference Call"
                }

                val rawNumber = call.details?.handle?.schemeSpecificPart.orEmpty()
                val callKey = buildCallResolutionKey(call, rawNumber)
                callDisplayResolutionCache[callKey]?.let { cached ->
                    if (cached.source != "saved_contact" && rawNumber.isNotEmpty()) recheckSavedContactInBackground(callKey, rawNumber)
                    logCallerDisplayResolution(
                        event = "reuse",
                        callKey = callKey,
                        rawNumber = rawNumber,
                        extra = "source=$source winner=${cached.source} multiplePublishPrevented=true",
                        windowMs = 1500L
                    )
                    return rawNumber to cached.name
                }

                logCallerDisplayResolution(
                    event = "start",
                    callKey = callKey,
                    rawNumber = rawNumber,
                    extra = "source=$source"
                )

                val fetchedName = if (rawNumber.isNotEmpty()) getContactName(rawNumber) else "Unknown"
                val fetchedPhotoUri = if (rawNumber.isNotEmpty()) getContactPhotoUri(rawNumber) else null
                val savedHit = isUsableResolvedName(fetchedName, rawNumber)
                logCallerDisplayResolution(
                    event = "saved_lookup",
                    callKey = callKey,
                    rawNumber = rawNumber,
                    extra = "source=$source result=${if (savedHit) "hit" else "empty"}"
                )

                val telecomName = call.details?.callerDisplayName.orEmpty().trim()
                val cnamHit = isUsableResolvedName(telecomName, rawNumber)
                logCallerDisplayResolution(
                    event = "cnam_lookup",
                    callKey = callKey,
                    rawNumber = rawNumber,
                    extra = "source=$source result=${if (cnamHit) "hit" else "empty"}"
                )

                val resolution = when {
                    savedHit -> CallerDisplayResolution(fetchedName, "saved_contact", fetchedPhotoUri)
                    cnamHit -> CallerDisplayResolution(telecomName, "telecom_cnam", fetchedPhotoUri)
                    rawNumber.isNotBlank() -> CallerDisplayResolution(rawNumber, "raw_number", fetchedPhotoUri)
                    else -> CallerDisplayResolution("Unknown", "unknown_caller", null)
                }
                callDisplayResolutionCache[callKey] = resolution
                logCallerDisplayResolution(
                    event = "final",
                    callKey = callKey,
                    rawNumber = rawNumber,
                    extra = "source=$source winner=${resolution.source}"
                )
                return rawNumber to resolution.name
            }

            private fun buildUnifiedCallState(allCalls: List<Call>, source: String): UnifiedCallState {
                var active: Call? = null
                var holding: Call? = null
                var ringing: Call? = null
                var dialing: Call? = null
                var conference: Call? = null

                val liveTopLevelCalls = getLiveTopLevelCalls(allCalls)

                for (c in liveTopLevelCalls) {
                    if (c.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true) {
                        conference = c
                    } else {
                        when (c.state) {
                            Call.STATE_ACTIVE -> active = c
                            Call.STATE_HOLDING -> holding = c
                            Call.STATE_RINGING -> ringing = c
                            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> dialing = c
                            else -> {}
                        }
                    }
                }

                val fallbackPrimaryCall = liveTopLevelCalls.firstOrNull()
                val primaryCall = resolvePrimaryCall(
                    active = active,
                    holding = holding,
                    ringing = ringing,
                    dialing = dialing,
                    conference = conference,
                    fallback = fallbackPrimaryCall
                )
                val secondaryCall = resolveSecondaryCall(
                    primaryCall = primaryCall,
                    active = active,
                    holding = holding,
                    ringing = ringing,
                    dialing = dialing,
                    conference = conference,
                    fallbackCalls = liveTopLevelCalls
                )
                val snapshotTimeMillis = System.currentTimeMillis()
                val snapshotElapsed = SystemClock.elapsedRealtime()
                val connectTimeMillis = resolveConnectTime(primaryCall)
                val secondaryConnectTimeMillis = resolveConnectTime(secondaryCall)
                val primaryTalkDurationMillis = resolveCallTalkDurationStrictMillis(primaryCall, snapshotElapsed)
                val secondaryTalkDurationMillis = resolveCallTalkDurationStrictMillis(secondaryCall, snapshotElapsed)
                val rawPrimaryState = uiStateLabelForCall(primaryCall)
                val primaryState = normalizeUiStateLabel(rawPrimaryState, connectTimeMillis)
                val secondaryState = uiStateLabelForCall(secondaryCall).takeIf { secondaryCall != null }
                val (primaryNumber, primaryName) = resolveCallIdentity(primaryCall, "$source:primary")
                val (secondaryNumber, secondaryName) = resolveCallIdentity(secondaryCall, "$source:secondary")
                val primaryPhotoUri = resolveCallPhotoUri(primaryCall, primaryNumber, "$source:primary")
                val primarySimLabel = resolveSimLabel(primaryCall)
                val participants = mutableListOf<CallParticipant>()
                if (primaryCall?.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true) {
                    primaryCall.children?.forEach { child ->
                        val (participantNumber, participantName) = resolveCallIdentity(child, "$source:participant")
                        participants.add(
                            CallParticipant(
                                id = stableCallId(child),
                                name = participantName,
                                number = participantNumber,
                                connectTimeMillis = child.details?.connectTimeMillis ?: 0L,
                                state = uiStateLabelForCall(child),
                                talkDurationMillis = resolveCallTalkDurationStrictMillis(child, snapshotElapsed),
                                talkTimerRunning = isCallTalkTimerRunningStrict(child)
                            )
                        )
                    }
                }

                val usedFallbackPrimary =
                    primaryCall != null &&
                        primaryCall != active &&
                        primaryCall != holding &&
                        primaryCall != ringing &&
                        primaryCall != dialing &&
                        primaryCall != conference
                if (usedFallbackPrimary) {
                    val fallbackRawState = primaryCall?.state ?: Call.STATE_NEW
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_state_primary_fallback source=$source callId=${stableCallId(primaryCall)} rawState=$fallbackRawState uiState=$primaryState liveTopLevel=${liveTopLevelCalls.size}"
                    )
                }
                if (primaryState != rawPrimaryState) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_state_promoted source=$source callId=${stableCallId(primaryCall)} rawState=$rawPrimaryState promotedState=$primaryState connectTime=$connectTimeMillis"
                    )
                }

                val currentAudioRoute = callAudioState?.route ?: CallAudioState.ROUTE_EARPIECE
                val supportedAudioRouteMask = callAudioState?.supportedRouteMask
                    ?: (CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER)
                val bluetoothDeviceName = resolveBluetoothDeviceName(currentAudioRoute, supportedAudioRouteMask)
                val currentState = UnifiedCallState(
                    isInCall = primaryCall != null,
                    primaryState = primaryState,
                    primaryNumber = primaryNumber,
                    primaryName = primaryName,
                    primaryPhotoUri = primaryPhotoUri,
                    primaryCallId = stableCallId(primaryCall),
                    isHolding = primaryCall?.state == Call.STATE_HOLDING,
                    secondaryNumber = secondaryNumber.takeIf { it.isNotBlank() },
                    secondaryName = secondaryName.takeIf { it.isNotBlank() },
                    secondaryCallId = stableCallId(secondaryCall).ifBlank { null },
                    secondaryState = secondaryState,
                    secondaryConnectTimeMillis = secondaryConnectTimeMillis,
                    isConference = primaryCall?.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true,
                    isMuted = callAudioState?.isMuted == true,
                    isSpeakerOn = callAudioState?.route == CallAudioState.ROUTE_SPEAKER,
                    isSpam = checkIsSpam(primaryNumber),
                    participants = participants,
                    connectTimeMillis = connectTimeMillis,
                    unmergedCallCount = liveTopLevelCalls.count {
                        !isConferenceCall(it)
                    },
                    totalTopLevelCalls = liveTopLevelCalls.size,
                    canMergeCalls = canMergeCalls(liveTopLevelCalls),
                    currentAudioRoute = currentAudioRoute,
                    supportedAudioRouteMask = supportedAudioRouteMask,
                    bluetoothDeviceName = bluetoothDeviceName,
                    simLabel = primarySimLabel,
                    isVideoCall = primaryCall?.details?.videoState?.let { VideoProfile.isVideo(it) } == true,
                    isWifiCall = primaryCall?.details?.hasProperty(Call.Details.PROPERTY_WIFI) == true,
                    stateSnapshotTimeMillis = snapshotTimeMillis,
                    primaryTalkDurationMillis = primaryTalkDurationMillis,
                    primaryTalkTimerRunning = isCallTalkTimerRunningStrict(primaryCall),
                    secondaryTalkDurationMillis = secondaryTalkDurationMillis,
                    secondaryTalkTimerRunning = isCallTalkTimerRunningStrict(secondaryCall)
                )

                Log.w(
                    P2P_FORENSIC_TAG,
                    "call_sync_selection source=$source primaryId=${currentState.primaryCallId} primaryState=${currentState.primaryState} secondaryId=${currentState.secondaryCallId.orEmpty()} secondaryState=${currentState.secondaryState.orEmpty()} totalTopLevel=${currentState.totalTopLevelCalls} connectTime=${currentState.connectTimeMillis}"
                )
                logCallOwnershipSnapshot(
                    source = source,
                    liveTopLevelCalls = liveTopLevelCalls,
                    primaryCall = primaryCall,
                    secondaryCall = secondaryCall
                )

                if (!currentState.isInCall && liveTopLevelCalls.isNotEmpty()) {
                    Log.e(
                        P2P_FORENSIC_TAG,
                        "call_state_invariant_failure source=$source reason=no_primary_with_live_calls liveTopLevel=${liveTopLevelCalls.size}"
                    )
                }

                return currentState
            }

            private fun buildTerminalUiSnapshot(call: Call, source: String): UnifiedCallState {
                val callId = stableCallId(call)
                val previousSnapshot = lastCallUiSnapshot
                val wasPrimary = previousSnapshot?.primaryCallId == callId
                var (resolvedNumber, resolvedName) = resolveCallIdentity(call, source)
                var resolvedPhotoUri = resolveCallPhotoUri(call, resolvedNumber, "$source:photo")
                if (resolvedNumber.isBlank()) {
                    resolvedNumber = previousSnapshot?.primaryNumber.orEmpty()
                }
                if (resolvedName.isBlank() || resolvedName == "Unknown") {
                    resolvedName = previousSnapshot?.primaryName ?: resolvedNumber.ifBlank { "Unknown" }
                }
                if (resolvedPhotoUri.isNullOrBlank()) {
                    resolvedPhotoUri = previousSnapshot?.takeIf { wasPrimary }?.primaryPhotoUri
                }
                val connectTime = (call.details?.connectTimeMillis ?: 0L)
                    .takeIf { it > 0L }
                    ?: previousSnapshot?.takeIf { wasPrimary }?.connectTimeMillis
                    ?: 0L
                val disconnectTime = System.currentTimeMillis()
                val talkDurationSnapshot = resolveCallTalkDurationStrictMillis(call, SystemClock.elapsedRealtime())
                val frozenDuration = when {
                    talkDurationSnapshot > 0L -> talkDurationSnapshot
                    previousSnapshot?.takeIf { wasPrimary }?.finalDurationMillis ?: 0L > 0L -> previousSnapshot?.finalDurationMillis ?: 0L
                    connectTime > 0L -> (disconnectTime - connectTime).coerceAtLeast(0L)
                    else -> 0L
                }
                val currentAudioRoute = callAudioState?.route ?: CallAudioState.ROUTE_EARPIECE
                val supportedAudioRouteMask = callAudioState?.supportedRouteMask
                    ?: (CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER)
                val bluetoothDeviceName = resolveBluetoothDeviceName(
                    currentAudioRoute = currentAudioRoute,
                    supportedAudioRouteMask = supportedAudioRouteMask,
                    fallbackName = previousSnapshot?.takeIf { wasPrimary }?.bluetoothDeviceName
                )
                val primarySimLabel = previousSnapshot?.takeIf { wasPrimary }?.simLabel.orEmpty().ifBlank {
                    resolveSimLabel(call)
                }
                val snapshot = UnifiedCallState(
                    isInCall = false,
                    primaryState = "DISCONNECTED",
                    primaryNumber = resolvedNumber,
                    primaryName = resolvedName,
                    primaryPhotoUri = resolvedPhotoUri,
                    primaryCallId = callId,
                    isHolding = false,
                    secondaryNumber = null,
                    secondaryName = null,
                    secondaryCallId = null,
                    secondaryState = null,
                    isConference = call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true,
                    isMuted = callAudioState?.isMuted == true,
                    isSpeakerOn = callAudioState?.route == CallAudioState.ROUTE_SPEAKER,
                    isSpam = checkIsSpam(resolvedNumber),
                    participants = emptyList(),
                    connectTimeMillis = connectTime,
                    isTerminal = true,
                    disconnectTimeMillis = disconnectTime,
                    finalDurationMillis = frozenDuration,
                    disconnectCauseCode = call.details?.disconnectCause?.code ?: DisconnectCause.UNKNOWN,
                    unmergedCallCount = 0,
                    totalTopLevelCalls = 0,
                    currentAudioRoute = currentAudioRoute,
                    supportedAudioRouteMask = supportedAudioRouteMask,
                    bluetoothDeviceName = bluetoothDeviceName,
                    simLabel = primarySimLabel,
                    stateSnapshotTimeMillis = disconnectTime,
                    primaryTalkDurationMillis = frozenDuration,
                    primaryTalkTimerRunning = false,
                    secondaryTalkDurationMillis = 0L,
                    secondaryTalkTimerRunning = false,
                )
                Log.w(
                    P2P_FORENSIC_TAG,
                    "call_ui_terminal action=capture source=$source callId=${snapshot.primaryCallId} disconnectCause=${snapshot.disconnectCauseCode} connectTime=${snapshot.connectTimeMillis} disconnectTime=${snapshot.disconnectTimeMillis} frozenDuration=${snapshot.finalDurationMillis}"
                )
                return snapshot
            }

            private fun captureTerminalUiSnapshot(call: Call, source: String) {
                lastTerminalUiSnapshot = buildTerminalUiSnapshot(call, source)
            }

            private fun cancelPendingDisconnectCleanup(source: String) {
                pendingDisconnectCleanup?.let {
                    bgHandler.removeCallbacks(it)
                    pendingDisconnectCleanup = null
                    pendingDisconnect = false
                    Log.w(P2P_FORENSIC_TAG, "call_cleanup action=cancel source=$source")
                }
            }

            private fun cancelTransientCallGapRecovery(source: String) {
                transientEmptyRecoveryRunnable?.let {
                    bgHandler.removeCallbacks(it)
                    transientEmptyRecoveryRunnable = null
                    Log.w(P2P_FORENSIC_TAG, "call_sync_transient_empty_recovery action=cancel source=$source")
                }
            }

            private fun scheduleTransientCallGapRecovery(source: String) {
                if (transientEmptyRecoveryRunnable != null) {
                    Log.w(P2P_FORENSIC_TAG, "call_sync_transient_empty_recovery action=dedupe source=$source")
                    return
                }
                val runnable = Runnable {
                    transientEmptyRecoveryRunnable = null
                    Log.w(P2P_FORENSIC_TAG, "call_sync_transient_empty_recovery action=execute source=$source")
                    syncCalls()
                }
                transientEmptyRecoveryRunnable = runnable
                bgHandler.postDelayed(runnable, 300L)
                Log.w(P2P_FORENSIC_TAG, "call_sync_transient_empty_recovery action=schedule source=$source delayMs=300")
            }

            private fun scheduleDisconnectCleanup(source: String) {
                if (pendingDisconnectCleanup != null) {
                    Log.w(P2P_FORENSIC_TAG, "call_cleanup action=dedupe source=$source")
                    return
                }
                pendingDisconnect = true
                val cleanupRunnable = Runnable {
                    pendingDisconnect = false
                    pendingDisconnectCleanup = null
                    val liveCalls = getLiveCalls()
                    val frameworkInCall = isTelecomFrameworkInCall()
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_cleanup action=execute source=$source liveCalls=${liveCalls.size} frameworkInCall=$frameworkInCall terminalCallId=${lastTerminalUiSnapshot?.primaryCallId.orEmpty()}"
                    )
                    if (liveCalls.isNotEmpty()) {
                        syncCalls()
                        return@Runnable
                    }
                    if (!shouldTearDownAfterDisconnect(liveCalls.size, frameworkInCall)) {
                        // Telecom still reports a call this service has not adopted yet - typically an
                        // immediate redial (Call B) that the framework has not delivered into this.calls.
                        // The previous call's cleanup must NOT tear the service down under the new call:
                        // keep it alive and reconcile so Call B is adopted and shown.
                        Log.w(P2P_FORENSIC_TAG, "call_cleanup action=skip_teardown reason=framework_in_call source=$source")
                        reconcileFrameworkCall("disconnect_cleanup_framework_in_call")
                        return@Runnable
                    }
                    notificationReposterActive.set(false)
                    bgHandler.removeCallbacks(notificationReposter)
                    DirectBootCallManager.removeCallStateFromDirectBootStorage(this)
                    PendingCallStateStore.clear(this)
                    clearAllNotifications()
                    val intent = Intent("FINISH_CALL_ACTIVITY").apply { setPackage(packageName) }
                    sendBroadcast(intent)
                    clearLastCallUiSnapshot("disconnect_cleanup")
                    clearTerminalUiSnapshot("disconnect_cleanup")
                    callDisplayResolutionCache.clear()
                    
                    // Release WakeLock to allow normal power management
                    if (transitionWakeLock?.isHeld == true) {
                        transitionWakeLock?.release()
                        android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: PARTIAL_WAKE_LOCK released.")
                    }

                    isServiceExplicitlyStarted = false
                    syncCallTasksInRecents()

                    // Drop the ended call's foreground notification, but KEEP the service bound and alive
                    // (self keep-alive retained, NO stopSelf). On this OEM, tearing the InCallService down
                    // here - while Telecom still has it BOUND - leaves the reused instance unable to receive
                    // the next call: an immediate redial's MSG_ADD_CALL arrives but onCallAdded never fires
                    // and this.calls stays empty, so the app can never show the real contact's call screen
                    // (only the system's generic "outgoing call"). The full teardown is deferred to onUnbind,
                    // when Telecom actually releases the service; the next call then gets a fresh bind that
                    // this OEM delivers correctly. This is the immediate-redial root fix.
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: notification cleared; service kept alive for an immediate redial.")
                }
                pendingDisconnectCleanup = cleanupRunnable
                bgHandler.postDelayed(cleanupRunnable, 350L)
                Log.w(P2P_FORENSIC_TAG, "call_cleanup action=schedule source=$source delayMs=350")
            }

            private val notificationReposter: Runnable = object : Runnable {
                override fun run() {
                    if (!notificationReposterActive.get()) return

                    // THE GHOST KILLER: Check the physical reality of the Telecom framework
                    if (getLiveCalls().isEmpty()) {
                        UltraForensicLogger.ultra("MyInCallService", "GHOST_KILLER", "Reposter detected zero framework calls.")
                        notificationReposterActive.set(false)
                        lastNotificationStateKey = null
                        syncCalls()
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "call_cleanup_deferred source=notificationReposter deferring teardown to scheduleDisconnectCleanup"
                        )
                        scheduleDisconnectCleanup("notificationReposter")
                        return
                    }

                    try {
                        val currentState = getCurrentCallStateFromSync()
                        if (currentState.isInCall && currentState.primaryNumber.isNotEmpty()) {
                            val notificationStateKey = buildNotificationStateKey(currentState)
                            val notificationManager = getSystemService(NotificationManager::class.java)
                            val isVisible = notificationManager?.activeNotifications
                                ?.any { it.id == Constants.NOTIFICATION_ID_ONGOING_CALL } == true

                            if (notificationStateKey == lastNotificationStateKey && isVisible) {
                                UltraForensicLogger.debug(
                                    "Skipped notification refresh for unchanged state=${currentState.primaryState} number=${maskPhoneNumber(currentState.primaryNumber)}"
                                )
                            } else {
                                var notificationPublished = true
                                when (currentState.primaryState) {
                                    "RINGING" -> showIncomingCallNotification(currentState.primaryNumber, currentState.primaryName)
                                    "ACTIVE", "DIALING", "HOLDING", "CONFERENCE" -> showOngoingCallNotification(currentState.primaryNumber, currentState.primaryName, currentState.isConference, currentState.primaryState)
                                    else -> {
                                        notificationPublished = false
                                        UltraForensicLogger.debug("Skipping notification refresh for unsupported state=${currentState.primaryState}")
                                    }
                                }
                                if (notificationPublished) {
                                    lastNotificationStateKey = notificationStateKey
                                    if (!isVisible) {
                                        UltraForensicLogger.ultra(
                                            "MyInCallService",
                                            "REPOSTER",
                                            "Notification was hidden. Reposter forced a resurrection."
                                        )
                                    }
                                    UltraForensicLogger.debug(
                                        "Notification refreshed for ${maskPhoneNumber(currentState.primaryNumber)} state=${currentState.primaryState}"
                                    )
                                }
                            }
                        } else {
                            notificationReposterActive.set(false)
                            lastNotificationStateKey = null
                        }
                    } catch (e: Exception) {
                        UltraForensicLogger.deepest("Notification repost failed: ${e.message}")
                        notificationReposterActive.set(false)
                    }

                    if (notificationReposterActive.get()) {
                        bgHandler.postDelayed(this, 2000L)
                    }
                }
            }

            override fun onCreate() {
                super.onCreate()
                instance = this
                logCall("InCallService.onCreate initialized")
                bgHandler = Handler(Looper.getMainLooper())

                val safeContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    createDeviceProtectedStorageContext() ?: this
                } else {
                    this
                }
                val directBootPhase = isDirectBootPhase()
                Log.w(
                    P2P_FORENSIC_TAG,
                    "service_onCreate directBootPhase=$directBootPhase safeContextClass=${safeContext::class.java.simpleName}"
                )

                try {
                    UltraForensicLogger.init(safeContext)
                } catch (e: Exception) {
                    Log.e("MyInCallService", "Logger failed to init in DPS: ${e.message}", e)
                }

                try {
                    createNotificationChannels()
                    registerScreenStateReceiver()

                    // Defer foreground notification until we have real call details.
                    // This avoids briefly showing a generic placeholder before the
                    // actual outgoing contact notification is available.
                } catch (e: Exception) {
                    Log.e("MyInCallService", "Foreground notification bootstrap failed in DPS: ${e.message}", e)
                }
            }

            private fun createNotificationChannels() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val notificationManager = getSystemService(NotificationManager::class.java)

                    // Delete old unused channels
                    notificationManager?.deleteNotificationChannel("incoming_calls_quiet")
                    notificationManager?.deleteNotificationChannel("incoming_calls")
                    notificationManager?.deleteNotificationChannel("missed_calls")
                    notificationManager?.deleteNotificationChannel("call_channel")
                    notificationManager?.deleteNotificationChannel("call_channel_v2")
                    notificationManager?.deleteNotificationChannel("call_channel_v3")
                    notificationManager?.deleteNotificationChannel("call_service")
                    notificationManager?.deleteNotificationChannel("call_resume_channel")
                    notificationManager?.deleteNotificationChannel("ongoing_call_channel")
                    notificationManager?.deleteNotificationChannel("ongoing_call_channel_v2")
                    notificationManager?.deleteNotificationChannel("answered_call_banner")
                    notificationManager?.deleteNotificationChannel("ongoing_call_channel_v5")
                    notificationManager?.deleteNotificationChannel("answered_call_banner_v2")

                    // Incoming calls need a fresh high-importance channel so Android can
                    // choose heads-up vs full-screen presentation natively.
                    val callChannel = NotificationChannel(
                        incomingCallChannelId,
                        "Incoming Calls",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Incoming call status"
                        // NO CUSTOM SOUND OR VIBRATION overrides here.
                        // We do not want to force sound/vibration at the channel level.
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        setShowBadge(false) // Prevents notification dot on app icon
                        enableVibration(false) // Prevents unwanted vibration
                        enableLights(false) // Prevents unwanted notification light
                        setBypassDnd(true) // Bypass Do Not Disturb
                        
                        // CRITICAL FIX: Removed invalid setOngoing and setDeleteChannel calls.
                        // 'Ongoing' is already correctly set in showOngoingCallNotification on Builder itself!
                    }
                    notificationManager?.createReplacingChannel(callChannel)

                    val ongoingChannel = NotificationChannel(
                        ongoingCallChannelId,
                        "Ongoing Calls",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Ongoing call status"
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        setShowBadge(false)
                        enableVibration(false)
                        enableLights(false)
                        setSound(null, null)
                    }
                    // The user 2026-12-09: the lock screen hid the call down to "Phone & Messages 00:11, 1 notification"
                    // though the phone was set to show content. A channel's stored "hide content" wins over the
                    // phone setting, and each new call channel took over the old one's; the call channels start
                    // public instead (this one and the answered-call banner below).
                    notificationManager?.createReplacingChannel(ongoingChannel, keepLockScreen = false)

                    // Incoming call while its full-screen call screen is visible: below HIGH, so Android never
                    // shows it as a heads-up banner; silent (the ringtone is played by this service, not the
                    // channel). Answer/Decline stays available in the notification shade.
                    val quietIncomingChannel = NotificationChannel(
                        incomingQuietChannelId,
                        "Incoming Calls (call screen open)",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Incoming call while the call screen is showing"
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        setShowBadge(false)
                        enableVibration(false)
                        enableLights(false)
                        setSound(null, null)
                    }
                    notificationManager?.createReplacingChannel(quietIncomingChannel)

                    // Used once right after answering from the banner in another app: the same banner turns
                    // into the call (name, timer, Hang up) for a few seconds. Silent, no vibration.
                    val answeredBannerChannel = NotificationChannel(
                        answeredBannerChannelId,
                        "Answered call banner",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Shows the call timer as a banner right after answering"
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                        setShowBadge(false)
                        enableVibration(false)
                        enableLights(false)
                        setSound(null, null)
                    }
                    notificationManager?.createReplacingChannel(answeredBannerChannel, keepLockScreen = false)
                }
            }

            /** startForeground for the ongoing-call notification (phone-call type). */
            private fun startCallForeground(notification: android.app.Notification) {
                // The PC notification joins the call's group (its summary) or leaves it (the incoming call has none).
                LinkService.followCall(callGroupSummary?.takeIf { notification.group == LinkService.CALL_GROUP })
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    startForeground(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                    return
                }
                try {
                    startForeground(Constants.NOTIFICATION_ID_ONGOING_CALL, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
                } catch (e: Exception) {
                    Log.w("MyInCallService", "Typed startForeground failed, falling back to untyped startForeground: ${e.message}")
                    startForeground(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                }
            }

            private fun startImmediateCallForeground(phoneNumber: String, contactName: String, isConf: Boolean, callState: String = "ACTIVE") {
                val notification = buildImmediateCallNotification(phoneNumber, contactName, isConf, callState)
                try {
                    startCallForeground(notification)
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to start immediate foreground service: ${e.message}")
                    getSystemService(NotificationManager::class.java).notify(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                }
            }

            private fun registerScreenStateReceiver() {
                if (screenStateReceiver != null) return
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        when (intent?.action) {
                            Intent.ACTION_SCREEN_OFF -> {
                                lastScreenOffAtElapsedMs = SystemClock.elapsedRealtime()
                                Log.w(
                                    P2P_FORENSIC_TAG,
                                    "power_end_probe action=screen_off activeCalls=${getLiveCalls().size} lastScreenOffAtElapsedMs=$lastScreenOffAtElapsedMs"
                                )
                            }
                            Intent.ACTION_SCREEN_ON -> {
                                Log.w(
                                    P2P_FORENSIC_TAG,
                                    "power_end_probe action=screen_on activeCalls=${getLiveCalls().size} sinceScreenOffMs=${if (lastScreenOffAtElapsedMs > 0L) SystemClock.elapsedRealtime() - lastScreenOffAtElapsedMs else -1L}"
                                )
                                // Waking the phone onto the lock screen ends a banner-only mark: there the full screen
                                // is the surface again. Without a lock screen the phone returns to where it was, and a
                                // call already on the banner stays on it.
                                val keyguardLocked = runCatching {
                                    (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true
                                }.getOrDefault(false)
                                if (keyguardLocked) screenOnEpoch++
                                silencedCallId = null
                                if (ringingCall() != null) startNotificationRepost(forceRefresh = true)
                            }
                        }
                    }
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                }
                registerReceiver(receiver, filter)
                screenStateReceiver = receiver
            }

            private fun unregisterScreenStateReceiver() {
                val receiver = screenStateReceiver ?: return
                try {
                    unregisterReceiver(receiver)
                } catch (_: Exception) {
                } finally {
                    screenStateReceiver = null
                }
            }

            private fun maybeShowPowerEndRecoveryNotification(
                call: Call,
                callId: String,
                direction: String,
                wasAnswered: Boolean
            ) {
                val phoneNumber = call.details?.handle?.schemeSpecificPart.orEmpty()
                val nowElapsed = SystemClock.elapsedRealtime()
                val sinceScreenOffMs = if (lastScreenOffAtElapsedMs > 0L) nowElapsed - lastScreenOffAtElapsedMs else Long.MAX_VALUE
                val sinceAppDisconnectMs =
                    if (lastAppInitiatedDisconnectAtElapsedMs > 0L) {
                        nowElapsed - lastAppInitiatedDisconnectAtElapsedMs
                    } else {
                        Long.MAX_VALUE
                    }
                val eligibleCall = phoneNumber.isNotBlank() && (wasAnswered || direction == "OUTGOING")
                val screenOffRecently = sinceScreenOffMs in 0L..1800L
                val appInitiatedDisconnectRecently = sinceAppDisconnectMs in 0L..2500L
                val alreadyPrompted = lastPowerEndRecoveryCallId == callId

                Log.w(
                    P2P_FORENSIC_TAG,
                    "power_end_recovery_decision source=MyInCallService.onStateChanged callId=$callId direction=$direction wasAnswered=$wasAnswered eligibleCall=$eligibleCall screenOffRecently=$screenOffRecently sinceScreenOffMs=${if (sinceScreenOffMs == Long.MAX_VALUE) -1L else sinceScreenOffMs} appInitiatedDisconnectRecently=$appInitiatedDisconnectRecently sinceAppDisconnectMs=${if (sinceAppDisconnectMs == Long.MAX_VALUE) -1L else sinceAppDisconnectMs} alreadyPrompted=$alreadyPrompted"
                )

                if (!eligibleCall || !screenOffRecently || appInitiatedDisconnectRecently || alreadyPrompted) {
                    return
                }

                lastPowerEndRecoveryCallId = callId
                val (_, resolvedName) = resolveCallIdentity(call, "power_end_recovery")
                val displayName = resolvedName.ifBlank { phoneNumber }
                val recoveryIntent = Intent(this, MainActivity::class.java).apply {
                    action = POWER_END_RECOVERY_ACTION
                    putExtra(POWER_END_RECOVERY_PHONE_EXTRA, phoneNumber)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                val recoveryPendingIntent = PendingIntent.getActivity(
                    this,
                    4104,
                    recoveryIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notification = NotificationCompat.Builder(this, ongoingCallChannelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle("Call ended unexpectedly")
                    .setContentText("Tap to call $displayName again")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(recoveryPendingIntent)
                    .addAction(android.R.drawable.ic_menu_call, "Redial", recoveryPendingIntent)
                    .build()
                getSystemService(NotificationManager::class.java)
                    ?.notify(Constants.NOTIFICATION_ID_POWER_END_RECOVERY, notification)
                Log.w(
                    P2P_FORENSIC_TAG,
                    "power_end_recovery_notification action=show callId=$callId number=${maskP2PNumberForLog(phoneNumber)} display=${maskP2PDisplayValueForLog(displayName)}"
                )
            }

            private fun silenceMainActivityRingtone() {
                sendBroadcast(
                    Intent("SILENCE_RINGTONE").apply {
                        setPackage(packageName)
                    }
                )
            }

            private fun getSafeRingtoneContext(): Context {
                val userManager = getSystemService(Context.USER_SERVICE) as? android.os.UserManager
                val isUnlocked = userManager?.isUserUnlocked == true
                return if (!isUnlocked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    createDeviceProtectedStorageContext() ?: this
                } else {
                    this
                }
            }

            private fun getCustomRingtoneUriForNumber(safeContext: Context, phoneNumber: String): Uri? {
                if (phoneNumber.isBlank()) return null
                return try {
                    val lookupUri = Uri.withAppendedPath(
                        ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                        Uri.encode(phoneNumber)
                    )
                    safeContext.contentResolver.query(
                        lookupUri,
                        arrayOf(ContactsContract.PhoneLookup.CUSTOM_RINGTONE),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val customRingtoneStr = cursor.getString(0)
                            if (!customRingtoneStr.isNullOrBlank()) {
                                Uri.parse(customRingtoneStr)
                            } else null
                        } else null
                    }
                } catch (e: Exception) {
                    Log.e("CMF_RINGTONE_DEBUG", "Failed to query custom contact ringtone: ${e.message}")
                    null
                }
            }

            private fun playIncomingRingtoneIfNeeded(
                callKey: String,
                phoneNumber: String = "",
                contactName: String = "",
                surface: String = ""
            ) {
                Log.e("CMF_RINGTONE_DEBUG", "=== RINGTONE PLAYBACK START ===")
                Log.e("CMF_RINGTONE_DEBUG", "Device: ${Build.MANUFACTURER} ${Build.BRAND} ${Build.MODEL}")
                Log.e("CMF_RINGTONE_DEBUG", "OS: ${Build.VERSION.RELEASE} SDK: ${Build.VERSION.SDK_INT}")
                Log.e("CMF_RINGTONE_DEBUG", "callKey=$callKey phoneNumber=${maskP2PNumberForLog(phoneNumber)} surface=$surface")

                if (activeIncomingRingtoneKey != callKey) {
                    stopIncomingRingtone("incoming_key_changed", resetCurrentCall = false)
                    activeIncomingRingtoneKey = callKey
                    incomingRingtoneSilencedForCurrentCall = false
                }

                if (incomingRingtoneSilencedForCurrentCall) {
                    Log.e("CMF_RINGTONE_DEBUG", "BLOCKED: user_silenced")
                    return
                }
                if (incomingRingtone != null) {
                    Log.e("CMF_RINGTONE_DEBUG", "BLOCKED: already_playing")
                    return
                }

                val notificationManager = getSystemService(NotificationManager::class.java)
                val interruptionFilter =
                    notificationManager?.currentInterruptionFilter
                        ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
                val notificationPolicyAccessGranted =
                    notificationManager?.isNotificationPolicyAccessGranted == true
                val callsAllowedInPriorityMode =
                    if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                        notificationPolicyAccessGranted &&
                        interruptionFilter == NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    ) {
                        val priorityCategories = notificationManager.notificationPolicy?.priorityCategories ?: 0
                        (priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_CALLS) != 0
                    } else {
                        null
                    }
                val shouldBlockForInterruptionFilter = when (interruptionFilter) {
                    NotificationManager.INTERRUPTION_FILTER_NONE,
                    NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY ->
                        notificationPolicyAccessGranted && callsAllowedInPriorityMode == false
                    else -> false
                }
                Log.e("CMF_RINGTONE_DEBUG", "Interruption filter: $interruptionFilter (block=$shouldBlockForInterruptionFilter)")

                if (shouldBlockForInterruptionFilter) {
                    Log.e("CMF_RINGTONE_DEBUG", "BLOCKED: interruption_filter mode")
                    return
                }

                // A Bluetooth call's silence also holds the ringer at vibrate; it steps aside for a ringing call, so
                // apply that before reading the ringer mode, or a call arriving during a Bluetooth call never rings.
                syncBluetoothCallGuards(getSafeCalls())
                val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val ringerMode = audioManager?.ringerMode
                Log.e("CMF_RINGTONE_DEBUG", "Ringer mode: $ringerMode (NORMAL=${AudioManager.RINGER_MODE_NORMAL})")

                if (ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                    Log.e("CMF_RINGTONE_DEBUG", "BLOCKED: ringer_mode not NORMAL ($ringerMode)")
                    return
                }

                val safeContext = getSafeRingtoneContext()
                val customRingtoneUri = getCustomRingtoneUriForNumber(safeContext, phoneNumber)
                val defaultRingtoneUri = runCatching {
                    RingtoneManager.getActualDefaultRingtoneUri(safeContext, RingtoneManager.TYPE_RINGTONE)
                }.getOrNull()

                // Ringtone usage → plays on the ring stream, so it follows the phone's ring volume.
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val candidates = LinkedHashSet<Uri>()
                if (customRingtoneUri != null) {
                    candidates.add(customRingtoneUri)
                    Log.e("CMF_RINGTONE_DEBUG", "Primary candidate: custom contact ringtone $customRingtoneUri")
                }
                if (defaultRingtoneUri != null) {
                    candidates.add(defaultRingtoneUri)
                    Log.e("CMF_RINGTONE_DEBUG", "Primary candidate: actual default system ringtone $defaultRingtoneUri")
                }

                // Append fallback URIs for Direct Boot / DPS mode
                candidates.add(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                candidates.add(android.provider.Settings.System.DEFAULT_RINGTONE_URI)
                findInternalRingtoneUri(safeContext)?.let(candidates::add)

                // Like Google's Phone app (CallAnnouncer.onCallRingingStarted), the name is spoken because a real call
                // starts ringing, whether it shows full screen or as a banner; it stops with the ringing
                // (stopIncomingRingtone: answer, reject, silence, hang-up, missed).
                CallerAnnouncementManager.announceIncomingCaller(this, phoneNumber, contactName)
                if (!startSystemRingtone(safeContext, candidates.toList(), attributes)) {
                    Log.e("CMF_RINGTONE_DEBUG", "EXCEPTION: no playable ringtone URI among $candidates")
                }
            }

            private fun startSystemRingtone(safeContext: Context, uris: List<Uri>, attributes: AudioAttributes): Boolean {
                val uri = uris.firstOrNull() ?: return false
                val backupUris = uris.drop(1)
                val ringtone = try {
                    RingtoneManager.getRingtone(safeContext, uri)
                } catch (e: Exception) {
                    Log.e("CMF_RINGTONE_DEBUG", "System ringtone unavailable: $uri (${e.message})")
                    null
                } ?: return startSystemRingtone(safeContext, backupUris, attributes)
                return try {
                    ringtone.audioAttributes = attributes
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ringtone.isLooping = true
                    }
                    ringtone.play()
                    incomingRingtone = ringtone
                    Log.e("CMF_RINGTONE_DEBUG", "System Ringtone.play() requested uri=$uri — verifying")
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (incomingRingtone !== ringtone) return@postDelayed
                        if (ringtone.isPlaying) {
                            Log.e("CMF_RINGTONE_DEBUG", "System Ringtone verified playing uri=$uri")
                            return@postDelayed
                        }
                        Log.e("CMF_RINGTONE_DEBUG", "System Ringtone not playing uri=$uri — trying next")
                        try { ringtone.stop() } catch (_: Exception) {}
                        incomingRingtone = null
                        if (!startSystemRingtone(safeContext, backupUris, attributes)) {
                            Log.e("CMF_RINGTONE_DEBUG", "EXCEPTION: backup ringtone also failed")
                        }
                    }, SYSTEM_RINGTONE_VERIFY_DELAY_MS)
                    true
                } catch (e: Exception) {
                    Log.e("CMF_RINGTONE_DEBUG", "System Ringtone failed: $uri (${e.message})")
                    try { ringtone.stop() } catch (_: Exception) {}
                    startSystemRingtone(safeContext, backupUris, attributes)
                }
            }

            private fun findInternalRingtoneUri(safeContext: Context): Uri? {
                return try {
                    safeContext.contentResolver.query(
                        MediaStore.Audio.Media.INTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Audio.Media._ID),
                        "${MediaStore.Audio.Media.IS_RINGTONE} = 1",
                        null,
                        MediaStore.Audio.Media.TITLE
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            ContentUris.withAppendedId(MediaStore.Audio.Media.INTERNAL_CONTENT_URI, cursor.getLong(0))
                        } else {
                            null
                        }
                    }
                } catch (e: Exception) {
                    Log.e("CMF_RINGTONE_DEBUG", "Internal ringtone lookup failed: ${e.message}")
                    null
                }
            }

            private fun stopIncomingRingtone(
                reason: String,
                resetCurrentCall: Boolean = false,
                markSilenced: Boolean = false
            ) {
                CallerAnnouncementManager.stop()
                if (markSilenced && activeIncomingRingtoneKey != null) {
                    incomingRingtoneSilencedForCurrentCall = true
                }
                try {
                    incomingRingtone?.stop()
                } catch (_: Exception) {
                } finally {
                    incomingRingtone = null
                }
                if (resetCurrentCall) {
                    activeIncomingRingtoneKey = null
                    incomingRingtoneSilencedForCurrentCall = false
                }
                Log.w(
                    P2P_FORENSIC_TAG,
                    "incoming_ringtone action=stop reason=$reason resetCurrentCall=$resetCurrentCall silenced=$incomingRingtoneSilencedForCurrentCall"
                )
            }

            override fun onBind(intent: Intent?): android.os.IBinder? {
                if (intent?.action == SERVICE_INTERFACE) boundByTelecom = true
                return super.onBind(intent)
            }

            override fun onUnbind(intent: Intent?): Boolean {
                // onUnbind runs for every binding of this service: Telecom's and its own keep-alive binding. The action tells
                // them apart, and the live-call count shows whether a call was still running.
                val isSelfKeepAlive = intent?.action == ACTION_START_INCALL_KEEPALIVE
                Log.w(
                    P2P_FORENSIC_TAG,
                    "incall_service_onUnbind action=${intent?.action ?: "none"} selfKeepAlive=$isSelfKeepAlive liveCalls=${getLiveCalls().size} — allowing clean framework teardown"
                )
                // Telecom (not our own keep-alive) has released this InCallService. The post-call cleanup now
                // keeps the service alive for an immediate redial, so the real teardown happens here, once
                // Telecom is actually done - when there is no live call and nothing in the framework. A later
                // call then starts from a fresh bind, which this OEM delivers correctly.
                if (!isSelfKeepAlive) {
                    boundByTelecom = false
                    bgHandler.post {
                        if (getLiveCalls().isEmpty() && !isTelecomFrameworkInCall()) {
                            Log.w(P2P_FORENSIC_TAG, "incall_service_final_teardown source=telecom_unbind")
                            if (phoneHasLiveCall(this)) {
                                // The system dialer has taken the call over: everything this app shows for it goes.
                                Log.w(P2P_FORENSIC_TAG, "incall_service_taken_over action=remove_call_ui")
                                stopIncomingRingtone("taken_over", resetCurrentCall = true)
                                clearLeftoverCallNotifications(this, "taken_over")
                                CallBubbleOverlay.hide(this)
                                sendBroadcast(Intent("FINISH_CALL_ACTIVITY").apply { setPackage(packageName) })
                            }
                            releaseSelfKeepAliveBinding()
                            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                            stopSelf()
                        } else {
                            Log.w(P2P_FORENSIC_TAG, "incall_service_final_teardown skipped: a call is still live")
                        }
                    }
                }
                return super.onUnbind(intent)
            }

            override fun onTaskRemoved(rootIntent: Intent?) {
                super.onTaskRemoved(rootIntent)
                // The swiped card may have been the spare task that made the pill safe: drop the pill
                // before a second swipe can find it. With no card of ours left the pill stays (or returns).
                if (CallBubbleOverlay.lastCardSwipePossible(this)) CallBubbleOverlay.hide(this)
                val liveCalls = getLiveCalls()
                val hasActiveSession = hasLiveOrStickyCallSession()
                Log.w(
                    P2P_FORENSIC_TAG,
                    "call_task_removed liveCalls=${liveCalls.size} hasActiveSession=$hasActiveSession terminationSuppressed=$bubbleSuppressedForTermination rootIntent=${rootIntent?.component} front=$phoneRecentsFront"
                )
                if (!hasActiveSession) return
                val removedBase = rootIntent?.component?.className.orEmpty()
                // A hidden task (no card) was removed by Android, not swiped: the call screen holding the card stays.
                if (removedTaskHeldCard(removedBase, phoneRecentsFront)) {
                    // The phone app's one card stands for both its screens: swiped away, the hidden one goes with it.
                    if (hiddenFromRecents(removedBase, PhoneScreen.CALL) != null) {
                        removePhoneTasks(this)
                    }

                    // Task was swiped from Recents: immediately clear activity-visible gate so the overlay
                    // pill can attach right away and anchor VISIBLE_APP_ADJ priority.
                    CallBubbleOverlay.isCallActivityVisible = false
                }
                acquireSurvivalWakeLockIfNeeded()
                syncCallTasksInRecents()
                isServiceExplicitlyStarted = false
                ensureServiceExplicitlyStarted(liveCalls.firstOrNull())

                val currentState = runCatching { getCurrentCallStateFromSync() }.getOrNull()
                    ?.takeIf { it.isInCall }
                    ?: lastCallUiSnapshot?.takeIf { it.isInCall }
                if (currentState != null && currentState.isInCall) {
                    if (currentState.primaryState == "RINGING") {
                        showIncomingCallNotification(currentState.primaryNumber, currentState.primaryName)
                    } else {
                        showOngoingCallNotification(
                            currentState.primaryNumber,
                            currentState.primaryName,
                            currentState.isConference,
                            currentState.primaryState.ifBlank { "ACTIVE" }
                        )
                    }
                }

                // Keep our floating call pill attached (a visible TYPE_APPLICATION_OVERLAY window
                // forces VISIBLE_APP_ADJ priority on MIUI/HyperOS and ColorOS).
                startNotificationRepost(forceRefresh = true)
                syncCalls()
                showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
            }

            override fun onDestroy() {
                logCall("InCallService.onDestroy called. Service is dying.")
                LinkService.followCall(null)
                android.util.Log.e("OEM_FALLBACK_TRACE", "=====================================================================")
        android.util.Log.e("OEM_FALLBACK_TRACE", "ULTRA SUPREME FORENSIC INFLOP PROFESSION LOGGING")
                android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: onDestroy TRIGGERED!")
                android.util.Log.e("OEM_FALLBACK_TRACE", if (getLiveCalls().isNotEmpty() || isTelecomFrameworkInCall()) "Service destroyed while a call is still live (the cause is not established here; see service_oem_fallback_probe)." else "Service destroyed after the last call ended: normal Telecom teardown.")
                android.util.Log.e("OEM_FALLBACK_TRACE", "onDestroy state: liveCalls=${getLiveCalls().size} telecomInCall=${isTelecomFrameworkInCall()} powerSave=${isPowerSaveModeEnabledForDiagnostics()}")
                android.util.Log.e("OEM_FALLBACK_TRACE", "=====================================================================")
                
                // COMPREHENSIVE CLEANUP AND OEM FALLBACK DETECTION
                logOemDialerFallbackServiceEvent("onDestroy")
                btCallFocus.release()
                btCallSilence.restore()

                // Only a call this service still holds counts: when Telecom has moved the call to another call screen
                // (liveCalls=0, telecomInCall=true) a restart cannot get it back and only looped (F-CALL-3).
                val destroyedDuringLiveCall = shouldRestartInCallServiceOnDestroy(
                    terminationRequested = bubbleSuppressedForTermination,
                    ownLiveCalls = getLiveCalls().size
                )
                if (destroyedDuringLiveCall) {
                    val sticky = lastCallUiSnapshot
                    if (sticky?.isInCall == true && sticky.primaryNumber.isNotBlank()) {
                        CallStateManager.markPending(
                            this,
                            sticky.primaryNumber,
                            sticky.primaryState.ifBlank { "ACTIVE" },
                            sticky.primaryName
                        )
                    }
                    runCatching {
                        val restartIntent = Intent(applicationContext, MyInCallService::class.java).apply {
                            action = ACTION_START_INCALL_KEEPALIVE
                        }
                        ContextCompat.startForegroundService(applicationContext, restartIntent)
                    }
                } else {
                    // ROOT CAUSE CLEANUP: Release all wake locks and resources only when call is truly over
                    InCallServiceEnhancements.releaseProcessWakeLock()
                    transitionWakeLock?.let {
                        if (it.isHeld) {
                            it.release()
                            android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: Transition wake lock released")
                        }
                    }
                    transitionWakeLock = null
                    clearLastCallUiSnapshot("onDestroy")
                    clearTerminalUiSnapshot("onDestroy")
                }
                
                // Stop ringtone and cleanup audio resources
                try {
                    incomingRingtone?.stop()
                } catch (_: Exception) {}
                incomingRingtone = null

                callDirectionTracker.clear()
                callAnswerTracker.clear()
                callMachineCallbackTracker.clear()
                callTimerStates.clear()
                callTimerKeyAliases.clear()
                callDisplayResolutionCache.clear()
                missedNotificationTracker.clear()
                p2pCallSendTracker.clear()
                
                // Cancel all pending operations
                bgHandler.removeCallbacksAndMessages(null)
                notificationReposterActive.set(false)
                lastNotificationStateKey = null
                
                isServiceExplicitlyStarted = false
                releaseSelfKeepAliveBinding()
                if (!destroyedDuringLiveCall) {
                    syncCallTasksInRecents()
                }
                super.onDestroy()
                if (instance === this) {
                    instance = null
                }
                unregisterScreenStateReceiver()
                bgHandler.removeCallbacks(notificationReposter)
                transientEmptyRecoveryRunnable?.let { bgHandler.removeCallbacks(it) }
                transientEmptyRecoveryRunnable = null
                callDisplayResolutionCache.clear()
            }

            private val speakerKeeper = SpeakerKeeper()

            /** The phone moved the speaker the user chose to the earpiece: put it back unless the phone is at the ear. */
            private fun keepSpeaker(screenOn: Boolean?) {
                readProximityOnce(this) { near ->
                    val decision = speakerKeeper.decide(near, screenOn, android.os.SystemClock.elapsedRealtime())
                    val stillOnEarpiece = callAudioState?.route == CallAudioState.ROUTE_EARPIECE
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "speaker_keeper decision=$decision proximity=${near ?: "unknown"} screenOn=${screenOn ?: "unknown"} stillOnEarpiece=$stillOnEarpiece liveCalls=${getLiveCalls().size}"
                    )
                    if (decision == SpeakerKeeperDecision.RESTORE && stillOnEarpiece && getLiveCalls().isNotEmpty()) {
                        setCallAudioRoute(CallAudioState.ROUTE_SPEAKER, SPEAKER_KEEPER_SOURCE)
                    }
                }
            }

            fun setCallAudioRoute(route: Int, source: String) {
                // Logged, so a route change the app did not ask for can be told apart (CallAudioRouteLog, below).
                CallAudioRouteLog.requested(route, source)
                // The user's own choice, which the speaker keeper protects (SpeakerKeeper, below).
                if (source != SPEAKER_KEEPER_SOURCE) speakerKeeper.userChose(route)
                // This calls the native InCallService.setAudioRoute() method safely
                super.setAudioRoute(route)
            }

            fun boostCallClarity(): String {
                try {
                    val audioState = callAudioState
                    val supportedRouteMask = audioState?.supportedRouteMask
                        ?: (CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER)
                    val currentRoute = audioState?.route ?: CallAudioState.ROUTE_EARPIECE
                    val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager

                    val actions = mutableListOf<String>()

                    if (audioState?.isMuted == true) {
                        runCatching { setMuted(false) }
                            .onSuccess { actions += "mic unmuted" }
                    }

                    val targetRoute = when {
                        currentRoute == CallAudioState.ROUTE_BLUETOOTH -> currentRoute
                        supportedRouteMask and CallAudioState.ROUTE_WIRED_HEADSET != 0 -> CallAudioState.ROUTE_WIRED_HEADSET
                        supportedRouteMask and CallAudioState.ROUTE_EARPIECE != 0 -> CallAudioState.ROUTE_EARPIECE
                        else -> currentRoute
                    }
                    if (targetRoute != currentRoute) {
                        super.setAudioRoute(targetRoute)
                        actions += when (targetRoute) {
                            CallAudioState.ROUTE_WIRED_HEADSET -> "headset route"
                            CallAudioState.ROUTE_EARPIECE -> "earpiece route"
                            else -> "audio route"
                        }
                    }

                    audioManager?.let { manager ->
                        val maxVoice = manager.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                        val currentVoice = manager.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)
                        val targetVoice = when {
                            maxVoice <= 1 -> maxVoice
                            maxVoice >= 6 -> maxVoice - 1
                            else -> maxVoice
                        }
                        if (targetVoice > currentVoice) {
                            manager.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, targetVoice, 0)
                            actions += "voice volume boosted"
                        }
                    }

                    syncCalls()
                    val message = if (actions.isEmpty()) {
                        "Audio already optimized"
                    } else {
                        "Clarity boosted: ${actions.joinToString(", ")}"
                    }
                    UltraForensicLogger.info("CallAudio", "CLARITY_BOOST", message)
                    return message
                } catch (e: Exception) {
                    UltraForensicLogger.debug("CallAudio", "CLARITY_BOOST_FAILED", e.message ?: "unknown")
                    return "Unable to boost call audio"
                }
            }

            override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
                when (intent?.action) {
                    ACTION_START_INCALL_KEEPALIVE, "START_FOREGROUND_SERVICE", null -> {
                        isServiceExplicitlyStarted = true
                        val liveCalls = getLiveCalls()
                        val stickySnapshot = lastCallUiSnapshot?.takeIf { it.isInCall && !bubbleSuppressedForTermination }
                        if (liveCalls.isNotEmpty() || stickySnapshot != null || (!bubbleSuppressedForTermination && isTelecomFrameworkInCall())) {
                            acquireSurvivalWakeLockIfNeeded()
                            ensureSelfKeepAliveBound()
                            syncCallTasksInRecents()
                            val currentState = getCurrentCallStateFromSync().takeIf { it.isInCall } ?: stickySnapshot
                            if (currentState != null) {
                                if (currentState.primaryState == "RINGING") {
                                    showIncomingCallNotification(currentState.primaryNumber, currentState.primaryName)
                                } else {
                                    showOngoingCallNotification(
                                        currentState.primaryNumber,
                                        currentState.primaryName,
                                        currentState.isConference,
                                        currentState.primaryState.ifBlank { "ACTIVE" }
                                    )
                                }
                            } else {
                                startImmediateCallForeground("", "Ongoing Call", false, "ACTIVE")
                            }
                            startNotificationRepost(forceRefresh = true)
                            return START_STICKY
                        } else {
                            runCatching {
                                startCallForeground(
                                    buildImmediateCallNotification("", "Call ended", false, "DISCONNECTED")
                                )
                                stopForeground(STOP_FOREGROUND_REMOVE)
                            }
                            isServiceExplicitlyStarted = false
                            releaseSelfKeepAliveBinding()
                            syncCallTasksInRecents()
                            stopSelfResult(startId)
                            return START_NOT_STICKY
                        }
                    }
                    Constants.ACTION_ANSWER_CALL -> {
                        val shouldOpenUiAfterAnswer = intent?.getBooleanExtra(OPEN_UI_AFTER_ANSWER_EXTRA, false) == true
                        val rawNumberHint = intent?.getStringExtra(CALL_UI_EXTRA_PHONE_NUMBER_HINT).orEmpty()
                        val initialNameHint = intent?.getStringExtra(CALL_UI_EXTRA_CONTACT_NAME_HINT).orEmpty()
                        val isConferenceHint = intent?.getBooleanExtra(CALL_UI_EXTRA_IS_CONFERENCE_HINT, false) == true
                        stopIncomingRingtone("answerCall", resetCurrentCall = true)
                        if (!shouldOpenUiAfterAnswer) {
                            answeredFromBannerPopPending = true
                            val title = initialNameHint.takeIf { it.isNotBlank() && it != "Unknown" } ?: rawNumberHint
                            CallBubbleOverlay.show(
                                context = this,
                                title = title,
                                connectedAtMillis = 0L,
                                onOpen = {
                                    launchCallUI(
                                        reason = "call_bubble_tap",
                                        rawNumber = rawNumberHint,
                                        initialStateHint = "ACTIVE",
                                        initialNameHint = initialNameHint,
                                        isConferenceHint = isConferenceHint
                                    )
                                },
                                onHangUp = { disconnectCall() }
                            )
                        }
                        answerCall()
                        if (shouldOpenUiAfterAnswer) {
                            Log.w(
                                P2P_FORENSIC_TAG,
                                "incoming_notification_answer action=launch_ui raw=${maskP2PNumberForLog(rawNumberHint)}"
                            )
                            launchCallUI(
                                reason = "notification_answer",
                                rawNumber = rawNumberHint,
                                initialStateHint = "ACTIVE",
                                initialNameHint = initialNameHint,
                                isConferenceHint = isConferenceHint
                            )
                        }
                    }
                    Constants.ACTION_REJECT_CALL -> {
                        stopIncomingRingtone("rejectCall", resetCurrentCall = true)
                        rejectCall()
                    }
                    Constants.ACTION_MUTE_CALL -> {
                        val currentMute = getCurrentCallStateFromSync().isMuted
                        setMuted(!currentMute)
                        startNotificationRepost(forceRefresh = true)
                    }
                    Constants.ACTION_SPEAKER_CALL -> {
                        val currentSpeaker = getCurrentCallStateFromSync().isSpeakerOn
                        val nextRoute = speakerToggleRoute(speakerOn = !currentSpeaker)
                        setCallAudioRoute(nextRoute, "notification_speaker_service")
                        startNotificationRepost(forceRefresh = true)
                    }
                    ACTION_DISCONNECT_CALL -> disconnectCall()
                    ACTION_REPOST_CALL_NOTIFICATION -> if (getLiveCalls().isNotEmpty()) startNotificationRepost(forceRefresh = true)
                    "RESTORE_CALL_STATE" -> {
                        val contactName = intent?.getStringExtra("CONTACT_NAME") ?: "Unknown"
                        val phoneNumber = intent?.getStringExtra("PHONE_NUMBER") ?: ""
                        if (phoneNumber.isNotEmpty()) {
                            showOngoingCallNotification(phoneNumber, contactName, false, "ACTIVE")
                        }
                        return START_STICKY
                    }
                    Constants.ACTION_REPOST_NOTIFICATION -> {
                        val phoneNumber = intent?.getStringExtra("PHONE_NUMBER") ?: ""
                        if (phoneNumber.isNotEmpty()) {
                            UltraForensicLogger.debug("Handling repost notification request for phone number: ${maskPhoneNumber(phoneNumber)}")
                            startNotificationRepost(forceRefresh = true)
                            syncCalls()
                        }
                        return START_STICKY
                    }
                    Constants.ACTION_STOP_FOREGROUND_SERVICE -> {
                        com.caller.logging.UltraForensicLogger.forensic(
                            "MyInCallService",
                            "NOTIFICATION_DISMISS_IGNORED",
                            "Notification action received, but live call must not be ended from notification dismissal"
                        )
                        val currentState = runCatching { getCurrentCallStateFromSync() }.getOrNull()
                        if (currentState?.isInCall == true && currentState.primaryNumber.isNotEmpty()) {
                            showOngoingCallNotification(
                                currentState.primaryNumber,
                                currentState.primaryName,
                                currentState.isConference,
                                currentState.primaryState
                            )
                            return START_STICKY
                        }
                        stopNotificationRepost()
                        clearAllNotifications()
                        stopForeground(true)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    else -> return START_STICKY
                }
                return START_STICKY
            }

            fun forceUpdateUI() {
                Log.w("P2P_FORENSIC", "=== forceUpdateUI CALLED ===")
                Log.w("P2P_FORENSIC", "MyInCallService instance: ${this@MyInCallService}")
                syncCalls()
                Log.w("P2P_FORENSIC", "=== forceUpdateUI COMPLETED ===")
            }

            /**
             * A P2P name was just saved. resolveCallIdentity() keeps each call's result until the call ends, so
             * a call resolved before the name arrived would keep showing the bare number. Drop those results
             * (contact-name results stay) so the next sync reads the new name.
             */
            fun refreshCallerIdentityAfterP2P() {
                val dropped = callDisplayResolutionCache.entries.removeIf { it.value.source != "saved_contact" }
                Log.w(P2P_FORENSIC_TAG, "caller_display_p2p_refresh droppedStaleResults=$dropped")
                forceUpdateUI()
            }

            fun getPrimaryVideoCall(): VideoCall? {
                val liveCalls = getLiveCalls()
                val primaryCall = liveCalls.firstOrNull() ?: return null
                return primaryCall.videoCall
            }

            fun toggleVideoCall(enableVideo: Boolean) {
                val liveCalls = getLiveCalls()
                val primaryCall = liveCalls.firstOrNull() ?: return
                val videoCall = primaryCall.videoCall
                if (videoCall != null) {
                    val targetState = if (enableVideo) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
                    videoCall.sendSessionModifyRequest(VideoProfile(targetState))
                    Log.w(P2P_FORENSIC_TAG, "video_call_toggle enable=$enableVideo targetState=$targetState")
                } else {
                    Log.w(P2P_FORENSIC_TAG, "video_call_toggle failed reason=no_video_call_object")
                }
            }

            /**
             * Shows the compact in-call surface after the full call UI has been dismissed, or while an
             * incoming call is presented over another app.  The latter must never promote itself to a
             * full-screen activity when Xiaomi/Redmi denies an overlay: HyperOS may otherwise surface
             * the activity above the app the user is using.
             */
            fun showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable: Boolean = true) {
                if (!isOngoingCallForBubble()) {
                    Log.d(P2P_FORENSIC_TAG, "call_bubble_skip reason=no_ongoing_call_or_termination")
                    return
                }
                val liveCalls = getLiveCalls()
                val snapshot = lastCallUiSnapshot ?: getCurrentCallStateFromSync()
                val hasCall = snapshot.isInCall || liveCalls.isNotEmpty() || hasActiveCall()
                if (!hasCall) return
                val primaryCall = liveCalls.firstOrNull()
                val number = snapshot.primaryNumber.ifBlank {
                    primaryCall?.details?.handle?.schemeSpecificPart.orEmpty()
                }
                if (number.isBlank() && primaryCall == null) return
                val (_, resolvedName) = resolveCallIdentity(primaryCall, "bubble_show")
                val title = resolvedName.takeIf { it.isNotBlank() && it != "Unknown" && it != number }
                    ?: snapshot.primaryName.takeIf { it.isNotBlank() && it != "Unknown" && it != number }
                    ?: number.ifBlank { "Ongoing call" }
                if (CallBubbleOverlay.canShow(this)) {
                    CallBubbleOverlay.show(
                        context = this,
                        title = title,
                        connectedAtMillis = snapshot.connectTimeMillis,
                        statusText = snapshot.primaryState.ifBlank { "ACTIVE" },
                        onOpen = {
                            launchCallUI(
                                reason = "call_bubble_tap",
                                rawNumber = number,
                                initialStateHint = snapshot.primaryState.ifBlank { "ACTIVE" },
                                initialNameHint = title,
                                isConferenceHint = snapshot.isConference
                            )
                        },
                        onHangUp = { disconnectCall() }
                    )
                } else {
                    // Also drops a stale pill: it must not outlive the spare Recents task (canShow).
                    CallBubbleOverlay.hide(this)
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_bubble_skip reason=overlay_permission_missing fallbackFullScreen=$launchFullScreenWhenOverlayUnavailable"
                    )
                    if (launchFullScreenWhenOverlayUnavailable) {
                        launchCallUI(
                            reason = "call_bubble_fallback",
                            rawNumber = number,
                            initialStateHint = snapshot.primaryState.ifBlank { "ACTIVE" },
                            initialNameHint = title,
                            isConferenceHint = snapshot.isConference
                        )
                    }
                }
            }

            fun getActivePrimaryNumberForP2P(): String {
                return try {
                    getCurrentCallStateFromSync().primaryNumber
                } catch (_: Exception) {
                    ""
                }
            }

            private fun maybeTriggerP2PExchange(call: Call, callId: String, trigger: String) {
                val direction = callDirectionTracker[callId] ?: "UNKNOWN"
                val remoteNumber = call.details?.handle?.schemeSpecificPart.orEmpty()
                val numberSnapshot = buildP2PNumberSnapshot(remoteNumber)
                logP2PNumberTrace("MyInCallService.$trigger.$direction", numberSnapshot)

                val messageType = when (direction) {
                    "OUTGOING" -> P2PMessageType.CALLER
                    "INCOMING" -> P2PMessageType.REPLY
                    else -> null
                }

                if (messageType == null) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "exchange_skip trigger=$trigger callId=$callId reason=unknown_direction direction=$direction"
                    )
                    return
                }

                if (numberSnapshot.lookupKeys.isEmpty()) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "exchange_skip trigger=$trigger callId=$callId direction=$direction reason=blank_number raw=${maskP2PNumberForLog(remoteNumber)}"
                    )
                    return
                }

                val trackerKey = "$callId:${messageType.name}"
                if (!p2pCallSendTracker.add(trackerKey)) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "exchange_dedupe_blocked trigger=$trigger callId=$callId direction=$direction trackerKey=$trackerKey"
                    )
                    return
                }

                // Names travel only by the caller-ID SMS: the name server is off, because it gives a login for any
                // number to anyone who asks, so a stranger could set the name shown for someone else's number (audit SRV-1).
                // The SMS goes only to a phone known to have this app (user rule 2026-11-22): confirmed by an earlier
                // exchange, or reported now by the server as a verified app user. Nobody else gets a text.
                val capability = lookupP2PPeerCapability(this, remoteNumber, "exchange_gate:$trigger").capability
                if (capability == P2PPeerCapability.HAS_APP_CONFIRMED) {
                    sendP2PSmsBackup(callId, trigger, direction, messageType, numberSnapshot, remoteNumber)
                } else if (capability != P2PPeerCapability.NO_APP) {
                    requestP2PServerPresence(this, remoteNumber) { present ->
                        if (present) {
                            sendP2PSmsBackup(callId, trigger, direction, messageType, numberSnapshot, remoteNumber, peerKnownToHaveApp = true)
                        } else {
                            Log.w(P2P_FORENSIC_TAG, "exchange_sms_skip trigger=$trigger callId=$callId direction=$direction reason=peer_app_not_known")
                        }
                    }
                }
                // Not saved and no P2P name: other contact lists, then Google Maps (Google Phone's order).
                lookUpUnsavedCaller(this, remoteNumber, call.details?.callerDisplayName.orEmpty().trim())
            }

            private fun sendP2PSmsBackup(
                callId: String,
                trigger: String,
                direction: String,
                messageType: P2PMessageType,
                numberSnapshot: P2PNumberSnapshot,
                remoteNumber: String,
                peerKnownToHaveApp: Boolean = false
            ) {
                val reverseTargetKey = if (messageType == P2PMessageType.REPLY) {
                    "replyTarget:${numberSnapshot.normalized.ifBlank { numberSnapshot.last10 }}"
                } else {
                    null
                }

                if (reverseTargetKey != null) {
                    val suppressed = P2PSendDedupeRegistry.shouldSuppress(reverseTargetKey, 30_000L)
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "reverse_exchange_decision trigger=$trigger callId=$callId targetRaw=${maskP2PNumberForLog(numberSnapshot.raw)} targetNormalized=${maskP2PNumberForLog(numberSnapshot.normalized)} targetLast10=${maskP2PNumberForLog(numberSnapshot.last10)} dedupeKey=${maskP2PDedupeKeyForLog(reverseTargetKey)} suppressed=$suppressed"
                    )
                    if (suppressed) {
                        return
                    }
                }

                val sendResult = sendP2PProfileMessage(
                    context = this,
                    destinationNumberRaw = remoteNumber,
                    messageType = messageType,
                    trigger = "MyInCallService.$trigger.$direction",
                    peerKnownToHaveApp = peerKnownToHaveApp
                )
                Log.w(
                    P2P_FORENSIC_TAG,
                    "exchange_send_result trigger=$trigger callId=$callId direction=$direction type=${messageType.name} requested=${sendResult.requested} blockedReason=${sendResult.blockedReason} retryable=${sendResult.retryable} payload=${sendResult.payload?.let(::maskP2PPayloadForLog)}"
                )
            }

            private fun clearP2PExchangeState(callId: String, phoneNumber: String) {
                p2pCallSendTracker.remove("$callId:${P2PMessageType.CALLER.name}")
                p2pCallSendTracker.remove("$callId:${P2PMessageType.REPLY.name}")

                val numberSnapshot = buildP2PNumberSnapshot(phoneNumber)
                val reverseTargetKey = "replyTarget:${numberSnapshot.normalized.ifBlank { numberSnapshot.last10 }}"
                P2PSendDedupeRegistry.clear(reverseTargetKey)
                Log.w(
                    P2P_FORENSIC_TAG,
                    "exchange_clear callId=$callId phoneRaw=${maskP2PNumberForLog(phoneNumber)} normalized=${maskP2PNumberForLog(numberSnapshot.normalized)} last10=${maskP2PNumberForLog(numberSnapshot.last10)} reverseKey=${maskP2PDedupeKeyForLog(reverseTargetKey)}"
                )
            }

            private fun checkIsSpam(phoneNumber: String): Boolean {
                val cleanNum = phoneNumber.filter { it.isDigit() }
                if (cleanNum == "198") return false
                if (cleanNum == "1915") return false
                if (cleanNum.contains("1800114000")) return false
                if (cleanNum.contains("18001036286")) return false
                if (cleanNum.contains("18001234")) return false
                if (cleanNum.contains("18002100")) return false
                if (cleanNum.contains("1800112211")) return false
                if (cleanNum.contains("18004253800")) return false
                if (cleanNum.contains("1800111109")) return false
                if (cleanNum.contains("9449112211")) return false
                if (cleanNum.contains("18001600")) return false
                if (cleanNum.contains("18002600")) return false
                if (cleanNum.contains("18001080")) return false
                if (cleanNum.contains("18002095577")) return false
                if (cleanNum.contains("18001035577")) return false
                if (cleanNum.contains("18604195555")) return false
                if (cleanNum.contains("18605005555")) return false
                if (cleanNum.contains("18005700")) return false
                if (cleanNum.contains("18001027788")) return false
                if (cleanNum.contains("1800222244")) return false
                if (cleanNum.contains("18002082244")) return false
                if (cleanNum.contains("18004251515")) return false
                if (cleanNum.contains("18004253555")) return false
                if (cleanNum.contains("18004252407")) return false
                if (cleanNum.contains("18004250000")) return false
                if (cleanNum.contains("18602677777")) return false
                if (cleanNum.contains("18002660447")) return false
                if (cleanNum.contains("18002660616")) return false
                if (cleanNum.contains("18001023333")) return false
                if (cleanNum.contains("18002673456")) return false
                if (cleanNum.contains("18001212208")) return false
                if (cleanNum.contains("1800221911")) return false

                try {
                    val safeContext = createDeviceProtectedStorageContext()
                    val blocklistPrefs = safeContext.getSharedPreferences("local_spam_blocklist", Context.MODE_PRIVATE)
                    return blocklistPrefs.getBoolean(cleanNum, false) ||
                            (cleanNum.length >= 10 && blocklistPrefs.getBoolean(cleanNum.takeLast(10), false)) ||
                            isFlaggedSuspectedSpam(this, cleanNum)
                } catch (_: Exception) {
                    return false
                }
            }

            private fun startNotificationRepost() {
                notificationReposterActive.set(true)
                bgHandler.removeCallbacks(notificationReposter)
                bgHandler.post(notificationReposter)
                UltraForensicLogger.debug("Scheduled notification refresh")
            }

            private fun startNotificationRepost(forceRefresh: Boolean) {
                if (forceRefresh) {
                    lastNotificationStateKey = null
                }
                startNotificationRepost()
            }

            private fun stopNotificationRepost() {
                notificationReposterActive.set(false)
                lastNotificationStateKey = null
                bgHandler.removeCallbacks(notificationReposter)
                UltraForensicLogger.debug("Stopped notification reposting")
            }

            private fun buildNotificationStateKey(state: UnifiedCallState): String {
                return listOf(
                    state.primaryCallId,
                    state.primaryState,
                    state.primaryNumber,
                    state.primaryName,
                    state.isConference.toString(),
                    // Mute and speaker too: otherwise the buttons kept saying "Mute" after the call was muted.
                    state.isMuted.toString(),
                    state.isSpeakerOn.toString(),
                    // The PC link: the call notification's group and the lock-screen PC line follow it.
                    LinkState.running.toString(),
                    LinkState.connectedPc.orEmpty()
                ).joinToString("|")
            }

            fun getCurrentCallStateFromSync(): UnifiedCallState {
                return buildUnifiedCallState(getSafeCalls(), "getCurrentCallStateFromSync")
            }

            private fun syncCalls() {
                val allCalls = getSafeCalls()
                syncBluetoothCallGuards(allCalls)
                val currentState = buildUnifiedCallState(allCalls, "syncCalls")
                val now = System.currentTimeMillis()
                val liveCallCount = allCalls.count {
                    it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING
                }
                val stickyLiveSnapshot = lastCallUiSnapshot?.takeIf { it.isInCall }
                val stickyAgeMs = if (lastLiveCallSeenAtMs > 0L) now - lastLiveCallSeenAtMs else Long.MAX_VALUE
                val transientEmptyGap =
                    !currentState.isInCall &&
                        lastTerminalUiSnapshot == null &&
                        !pendingDisconnect &&
                        stickyLiveSnapshot != null &&
                        stickyAgeMs <= TRANSIENT_CALL_GAP_MS

                Log.w(
                    P2P_FORENSIC_TAG,
                    "call_sync_snapshot ts=$now thread=${Thread.currentThread().name} safeCalls=${allCalls.size} liveCalls=$liveCallCount currentInCall=${currentState.isInCall} stickyInCall=${stickyLiveSnapshot != null} pendingDisconnect=$pendingDisconnect stickyAgeMs=${if (stickyAgeMs == Long.MAX_VALUE) -1 else stickyAgeMs}"
                )

                if (currentState.isInCall) {
                    cancelTransientCallGapRecovery("syncCalls_live_state")
                    cancelPendingDisconnectCleanup("syncCalls_live_state")
                    clearTerminalUiSnapshot("syncCalls_live_state")
                    cacheLastCallUiSnapshot(currentState, "syncCalls")
                } else {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_ui_empty_emission source=syncCalls terminalSnapshot=${lastTerminalUiSnapshot?.primaryCallId.orEmpty()}"
                    )
                }

                if (transientEmptyGap) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_sync_transient_empty_hold ts=$now thread=${Thread.currentThread().name} primaryId=${stickyLiveSnapshot?.primaryCallId.orEmpty()} primaryState=${stickyLiveSnapshot?.primaryState.orEmpty()} stickyAgeMs=$stickyAgeMs oem_fallback_path_reached=no"
                    )
                    scheduleTransientCallGapRecovery("syncCalls_transient_gap")
                    stickyLiveSnapshot?.let {
                        callStateListener?.invoke(it)
                        callUIListener?.invoke(it)
                    }
                    return
                } else if (!currentState.isInCall) {
                    cancelTransientCallGapRecovery("syncCalls_empty_release")
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_sync_transient_empty_release ts=$now thread=${Thread.currentThread().name} reason=timeout_or_real_disconnect pendingDisconnect=$pendingDisconnect terminalSnapshot=${lastTerminalUiSnapshot?.primaryCallId.orEmpty()}"
                    )
                }

                if (currentState.isInCall && currentState.primaryNumber.isNotEmpty()) {
                    startNotificationRepost()
                } else {
                    stopNotificationRepost()
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_cleanup_deferred source=syncCalls deferring teardown to scheduleDisconnectCleanup"
                    )
                    scheduleDisconnectCleanup("syncCalls")
                }

                callStateListener?.invoke(currentState)
                callUIListener?.invoke(lastTerminalUiSnapshot ?: currentState)
                if (CallBubbleOverlay.isShowing()) {
                    showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
                }
            }

            /** Identities (stableCallId) of the calls live in this service now - used to tell whether a dial added a call. */
            fun liveCallIds(): Set<String> = getLiveCalls().map { stableCallId(it) }.toSet()

            /**
             * What a call means for the outgoing-dial guard. An outgoing call still being set up (NEW / CONNECTING /
             * DIALING / SELECT_PHONE_ACCOUNT) is what Telecom refuses a second outgoing call for (the OEM then shows its
             * own "Call not sent"); ACTIVE / HOLDING calls do not block, so hold-then-place stays possible.
             */
            private fun dialGuardPhase(call: Call): LiveCallPhase = when (call.state) {
                Call.STATE_ACTIVE, Call.STATE_HOLDING -> LiveCallPhase.ESTABLISHED
                Call.STATE_RINGING -> LiveCallPhase.RINGING_INCOMING
                Call.STATE_NEW, Call.STATE_CONNECTING, Call.STATE_DIALING, Call.STATE_SELECT_PHONE_ACCOUNT ->
                    if (callDirectionTracker[stableCallId(call)] == "INCOMING") LiveCallPhase.RINGING_INCOMING
                    else LiveCallPhase.OUTGOING_SETTING_UP
                else -> LiveCallPhase.OTHER
            }

            /** The calls live in this service now (ended / disconnecting ones excluded), for the outgoing-dial guard. */
            internal fun dialGuardCallPhases(): Map<String, LiveCallPhase> =
                getLiveCalls().associate { stableCallId(it) to dialGuardPhase(it) }

            /**
             * The user is placing a NEW outgoing call. Scope the previous call's cleanup to that call so
             * it cannot affect this one: cancel its pending disconnect cleanup / transient-gap recovery
             * (which would otherwise drop foreground, stopSelf and clear notifications/UI ~350 ms after
             * the previous call ended), clear the termination-suppress flag, and re-assert the service as
             * explicitly started so the new call is delivered into a live, prioritized InCallService
             * instead of one mid-teardown. This is the lifecycle fix for immediate redial; reconciliation
             * remains only as the recovery net.
             */
            fun prepareForNewOutgoingCall(source: String) {
                cancelPendingDisconnectCleanup("new_outgoing_call:$source")
                cancelTransientCallGapRecovery("new_outgoing_call:$source")
                bubbleSuppressedForTermination = false
                // Keep the process/service warm and high-priority for the imminent call WITHOUT posting a
                // foreground notification (there is no call yet, and the ended call's notification must not
                // reappear): a BIND_IMPORTANT self-binding and the survival wake lock. The real foreground
                // notification follows from onCallAdded (or the post-dial reconcile) once Call B is live.
                acquireSurvivalWakeLockIfNeeded()
                ensureSelfKeepAliveBound()
                Log.w(P2P_FORENSIC_TAG, "call_cleanup action=guard_new_outgoing_call source=$source")
            }

            /**
             * Reconcile the app's call surfaces against the framework's own call list (this.calls).
             *
             * Root cause of the rapid-retry failure: every call surface (full-screen UI, bubble,
             * ongoing notification, in-app state) is driven only by the onCallAdded callback. During a
             * fast back-to-back redial the framework delivers MSG_ADD_CALL to our InCallService (the call
             * is in this.calls) but our onCallAdded body does not complete, so the call is never adopted
             * and stays invisible — and the dialer can wrongly report "Call not sent" for a call that is
             * actually connected. getSafeCalls()/this.calls is the authoritative source, so reading it
             * directly and re-driving the surfaces recovers the call without depending on the callback.
             *
             * Safe to call repeatedly: syncCalls, launchCallUI and the notification are idempotent, and
             * when this.calls holds no live call (e.g. a genuine OEM hand-off) it is a no-op. Returns true
             * when a live call was present.
             */
            fun reconcileFrameworkCall(source: String): Boolean {
                val live = getLiveTopLevelCalls().firstOrNull() ?: return false
                Log.w(
                    P2P_FORENSIC_TAG,
                    "call_recovery action=reconcile source=$source callId=${stableCallId(live)} state=${live.state} safeCalls=${getSafeCalls().size}"
                )
                // Rebuild app state from the framework list (updates in-app state + ongoing notification).
                syncCalls()
                val state = getCurrentCallStateFromSync()
                if (state.isInCall) {
                    if (state.primaryState == "RINGING") {
                        // A ringing call keeps its own Answer/Decline notification and incoming call screen.
                        // showOngoingCallNotification would replace Answer/Decline with an ongoing notification and
                        // stop the incoming ringtone, so use the incoming path (ringtone is deduped per call).
                        showIncomingCallNotification(state.primaryNumber, state.primaryName)
                    } else {
                        showOngoingCallNotification(
                            state.primaryNumber,
                            state.primaryName,
                            state.isConference,
                            state.primaryState.ifBlank { "ACTIVE" }
                        )
                        // A call onCallAdded handled has had its screen opened: opening it again would pull the user back
                        // to it (after every dial, even in the middle of the gesture that leaves it).
                        if (!callDirectionTracker.containsKey(stableCallId(live))) launchCallUI(
                            reason = "reconcile:$source",
                            showDialpad = false,
                            rawNumber = state.primaryNumber,
                            initialStateHint = state.primaryState,
                            initialNameHint = state.primaryName,
                            isConferenceHint = state.isConference
                        )
                    }
                    showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
                }
                return state.isInCall
            }

            @SuppressLint("FullScreenIntentPolicy")
            @Suppress("UseFullScreenIntent")
            override fun onCallAdded(call: Call) {
                boundByTelecom = true
                // The first call of a session starts from no known audio route, and no speaker choice.
                if (getLiveCalls().none { it !== call }) {
                    CallAudioRouteLog.reset()
                    speakerKeeper.reset()
                }
                // A real call reached Telecom: record it so a dialed call that never starts can be told apart.
                lastCallAddedElapsedRealtime = SystemClock.elapsedRealtime()
                // A newly added Telecom call begins a new session and may use the bubble again.
                bubbleSuppressedForTermination = false
                CallBubbleOverlay.allowForNewOngoingCall()
                CallBubbleOverlay.watchRecents(this)
                // First call of a session: remember whether the app was on screen, so the call screen can
                // return to the app (not the home screen) when the call ends.
                if (getLiveCalls().count { it !== call } == 0) {
                    appWasOnScreenAtCallStart = MainActivity.isIncomingUiGateMainVisible()
                    // A new call session: its call screen starts from nothing instead of resuming an older call's.
                    callUiSessionId = newCallUiSessionId()
                    Log.w(P2P_FORENSIC_TAG, "call_ui_session action=new id=$callUiSessionId callId=${stableCallId(call)} state=${call.state}")
                }
                Log.e("CMF_RINGTONE_DEBUG", "=== onCallAdded CALLED ===")
                Log.e("CMF_RINGTONE_DEBUG", "Call state: ${call.state} (RINGING=${Call.STATE_RINGING})")
                Log.e("CMF_RINGTONE_DEBUG", "Call direction: ${call.details?.callDirection}")

                // 1. ABSOLUTELY CRITICAL: Always call super first so OS state machine doesn't corrupt!
                super.onCallAdded(call)
                updateCallTimerStateStrict(call, getEffectiveCallState(call))
                val details = call.details
                val seedRawNumber = details?.handle?.schemeSpecificPart.orEmpty()


                // -----------------------------
                // MISSING VARIABLES PATCHED HERE
                val callId = stableCallId(call)
                val immediateState = stateToUiStateHint(call.state)
                val (_, immediateName) = resolveCallIdentity(call, "onCallAdded_initial")
                // -----------------------------

                // Promote MyInCallService to a started ForegroundService (startRequested = true)
                // and hide app tasks from Recents immediately.
                ensureServiceExplicitlyStarted(call)

                logCall("onCallAdded call=${System.identityHashCode(call)} state=${call.state} handle=${details?.handle}")
                android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: onCallAdded - System recognized our ownership.")
                
                // COMPREHENSIVE OEM FALLBACK PREVENTION
                // ROOT CAUSE #2: Process warming to prevent cold start timeout
                InCallServiceEnhancements.warmUpProcess(this)
                
                // ROOT CAUSE #10: Battery optimization whitelist verification
                val batteryOptimized = InCallServiceEnhancements.ensureBatteryOptimizationWhitelist(this)
                android.util.Log.e("OEM_FALLBACK_TRACE", "Battery optimization status: whitelisted=$batteryOptimized")
                
                // ROOT CAUSE #5: Enhanced default dialer role verification with race condition prevention
                val isDefaultDialer = InCallServiceEnhancements.verifyDefaultDialerRole(this)
                android.util.Log.e("OEM_FALLBACK_TRACE", "Default dialer role verified: isDefault=$isDefaultDialer")
                
                // Additional race condition detection
                val roleConflict = RoleManagerEnhancements.detectRoleConflicts(this)
                if (roleConflict.hasConflict) {
                    android.util.Log.e("OEM_FALLBACK_TRACE", "ROLE CONFLICT DETECTED: ${roleConflict.conflictResolution}")
                    val recovered = RoleManagerEnhancements.recheckDialerRole(this)
                    android.util.Log.e("OEM_FALLBACK_TRACE", "Dialer role recheck result: $recovered")
                }
                
                // Refresh role cache to prevent stale data
                RoleManagerEnhancements.refreshRoleCache(this)
                
                // STRICTNESS GATE: Acquire WakeLock immediately to survive Ultra Battery Saver freeze
                if (transitionWakeLock == null) {
                    val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                    transitionWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CallerApp::InCallSurvivalLock")
                    transitionWakeLock?.setReferenceCounted(false)
                }
                if (transitionWakeLock?.isHeld == false) {
                    transitionWakeLock?.acquire(4 * 60 * 60 * 1000L) // 4-hour timeout for long calls
                    android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: PARTIAL_WAKE_LOCK acquired. Process freeze blocked.")
                }
                startCallWakeLockWatchdog()

                // AUDIO FOCUS: Request for call to get maximum volume treatment
                try {
                    val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    audioManager?.let { manager ->
                        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            val audioAttributes = AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                            val focusRequest = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                                .setAudioAttributes(audioAttributes)
                                .setAcceptsDelayedFocusGain(false)
                                .build()
                            manager.requestAudioFocus(focusRequest)
                        } else {
                            manager.requestAudioFocus(
                                null,
                                android.media.AudioManager.STREAM_VOICE_CALL,
                                android.media.AudioManager.AUDIOFOCUS_GAIN
                            )
                        }
                        // The call volume is the user's own: the app set it to maximum at every call, so the sound went up
                        // by itself (the user 2026-12-05). It is no longer changed.
                        Log.w("CallAudio", "call_audio_focus granted=${result == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED}")
                    }
                } catch (e: Exception) {
                    Log.e("CallAudio", "Error requesting audio focus: ${e.message}")
                }

                val isConference = call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true
                val immediatePhotoUri = if (isConference) null else resolveCallPhotoUri(call, seedRawNumber, "onCallAdded_initial")
                val immediateSimLabel = resolveSimLabel(call)
                cacheLastCallUiSnapshot(
                    UnifiedCallState(
                        isInCall = true,
                        primaryState = immediateState,
                        primaryNumber = if (isConference) "Conference" else seedRawNumber,
                        primaryName = immediateName,
                        primaryPhotoUri = immediatePhotoUri,
                        primaryCallId = callId,
                        isHolding = false,
                        secondaryNumber = null,
                        secondaryName = null,
                        secondaryState = null,
                        isConference = isConference,
                        simLabel = immediateSimLabel
                    ),
                    "onCallAdded"
                )

                // 1. DETERMINISTIC DIRECTION LOCKING
                // A call is ONLY incoming if it starts its life in the RINGING state.
                if (call.state == Call.STATE_RINGING) {
                    callDirectionTracker[callId] = "INCOMING"
                    UltraForensicLogger.forensicTransition(
                        "CallStateMachine", callId, "NONE", "RINGING", "Registered INCOMING call"
                    )
                } else {
                    // DIALING, CONNECTING, SELECT_PHONE_ACCOUNT are all OUTGOING
                    callDirectionTracker[callId] = "OUTGOING"
                    UltraForensicLogger.forensicTransition(
                        "CallStateMachine", callId, "NONE", "OUTGOING", "Registered OUTGOING call. Missed Call logic locked out."
                    )
                }
                // Outgoing-dial guard: Telecom added a call; if a dial attempt is waiting for its call, this is it.
                DialAttempts.guard.onTelecomCallAdded(callId, dialGuardPhase(call))

                if (callDirectionTracker[callId] == "OUTGOING" && (isConference || seedRawNumber.isNotBlank() || immediateName.isNotBlank())) {
                    startImmediateCallForeground(
                        phoneNumber = seedRawNumber,
                        contactName = immediateName.ifBlank { if (isConference) "Conference Call" else seedRawNumber },
                        isConf = isConference,
                        callState = immediateState
                    )
                }

                // 2. DEFAULT ANSWER STATE
                callAnswerTracker[callId] = false
                maybeTriggerP2PExchange(call, callId, "onCallAdded")

                // 3. ATTACH THE STATE MACHINE OBSERVER
                val machineCallback = object : Call.Callback() {
                    override fun onVideoCallChanged(call: Call, videoCall: VideoCall?) {
                        super.onVideoCallChanged(call, videoCall)
                        videoCallVersion.value++
                        Log.w(P2P_FORENSIC_TAG, "onVideoCallChanged callId=$callId videoCall=${videoCall != null}")
                        syncCalls()
                    }

                    override fun onStateChanged(call: Call, state: Int) {
                        // Outgoing-dial guard: only the attempt that owns this call is moved (established / ended).
                        DialAttempts.guard.onCallUpdate(
                            callId,
                            if (state == Call.STATE_DISCONNECTED || state == Call.STATE_DISCONNECTING) null else dialGuardPhase(call)
                        )
                        val effectiveState = getEffectiveCallState(call)
                        updateCallTimerStateStrict(call, effectiveState)
                        call.children?.forEach { child ->
                            updateCallTimerStateStrict(child, getEffectiveCallState(child))
                        }
                        val direction = callDirectionTracker[callId] ?: "UNKNOWN"
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "call_state_change callId=$callId direction=$direction state=$state number=${maskP2PNumberForLog(call.details?.handle?.schemeSpecificPart.orEmpty())}"
                        )

                        if (state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING) {
                            maybeTriggerP2PExchange(call, callId, "onStateChanged_$state")
                        }
                        if (
                            direction == "OUTGOING" &&
                            (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING || state == Call.STATE_ACTIVE)
                        ) {
                            Log.w(
                                P2P_FORENSIC_TAG,
                                "ui_launch_skip reason=outgoing_state_update_respects_user_background callId=$callId state=$state number=${maskP2PNumberForLog(call.details?.handle?.schemeSpecificPart.orEmpty())}"
                            )
                        }
                         
                        // Track if the call was ever answered
                        if (state == Call.STATE_ACTIVE) {
                            callAnswerTracker[callId] = true
                            UltraForensicLogger.forensicTransition(
                                "CallStateMachine", callId, "UNKNOWN", "ACTIVE", "Call answered. Missed Call logic bypassed."
                            )
                        }

                        // Evaluate on death
                        if (state == Call.STATE_DISCONNECTING || state == Call.STATE_DISCONNECTED) {
                            captureTerminalUiSnapshot(call, "onStateChanged_$state")
                        }
                        if (state == Call.STATE_DISCONNECTED) {
                            val direction = callDirectionTracker[callId] ?: "UNKNOWN"
                            val wasAnswered = callAnswerTracker[callId] ?: false
                            val number = call.details?.handle?.schemeSpecificPart ?: "Unknown"
                            val disconnectCause = call.details?.disconnectCause?.code

                            if (direction == "INCOMING" && !wasAnswered) {
                                // CRITICAL FIX: Only trigger if framework explicitly marks it as MISSED (automatic timeout).
                                // If you manually rejected it, cause will be REJECTED, and this skips notification.
                                if (disconnectCause == DisconnectCause.MISSED) {
                                    if (missedNotificationTracker.add(callId)) {
                                        UltraForensicLogger.ultra(
                                            "CallStateMachine", "MISSED_CALL_VERIFIED", "Call $callId ($number) automatically timed out. Generating Missed Call UI."
                                        )
                                        showCustomMissedCallNotification(number)
                                    } else {
                                        UltraForensicLogger.debug(
                                            "CallStateMachine", "MISSED_DUPLICATE_BLOCKED", "Missed UI already emitted for call $callId"
                                        )
                                    }
                                } else {
                                    UltraForensicLogger.forensic(
                                        "CallStateMachine", "CALL_REJECTED", "User manually rejected call. Suppressing missed notification."
                                    )
                                }
                            } else if (direction == "OUTGOING") {
                                UltraForensicLogger.forensic(
                                    "CallStateMachine", "GHOST_BLOCKED", "Call $callId was OUTGOING. Suppressing false missed call notification."
                                )
                                // Our own "Call not sent" for an outgoing call that failed before it ever connected.
                                // Only for clear failures (not LOCAL/CANCELED, which usually mean the user ended the
                                // dial), and once per call.
                                val connectedMillis = call.details?.connectTimeMillis ?: 0L
                                val failureCause = disconnectCause
                                val isClearFailure = failureCause == DisconnectCause.ERROR ||
                                    failureCause == DisconnectCause.BUSY ||
                                    failureCause == DisconnectCause.REJECTED ||
                                    failureCause == DisconnectCause.RESTRICTED ||
                                    failureCause == DisconnectCause.OTHER
                                if (!wasAnswered && connectedMillis == 0L && isClearFailure && callNotSentTracker.add(callId)) {
                                    val reason = call.details?.disconnectCause?.label?.toString()?.takeIf { it.isNotBlank() }
                                        ?: when (failureCause) {
                                            DisconnectCause.BUSY -> "the line was busy"
                                            DisconnectCause.REJECTED -> "the call was rejected"
                                            else -> "the call could not be completed"
                                        }
                                    Log.w(P2P_FORENSIC_TAG, "call_not_sent reason=disconnect_before_connect cause=$failureCause callId=$callId")
                                    Handler(Looper.getMainLooper()).post {
                                        android.widget.Toast.makeText(
                                            this@MyInCallService,
                                            "Call not sent — $reason",
                                            android.widget.Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }


                            maybeShowPowerEndRecoveryNotification(
                                call = call,
                                callId = callId,
                                direction = direction,
                                wasAnswered = wasAnswered
                            )
                        }
                        
                        // Keep your standard UI sync running
                        syncCalls()
                    }

                    override fun onDetailsChanged(call: Call, details: Call.Details) {
                        updateCallTimerStateStrict(call, getEffectiveCallState(call))
                        call.children?.forEach { child ->
                            updateCallTimerStateStrict(child, getEffectiveCallState(child))
                        }
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "call_details_change callId=$callId state=${call.state} effectiveState=${getEffectiveCallState(call)} parentId=${stableCallId(call.parent)} childIds=${call.children?.joinToString(",") { stableCallId(it) }.orEmpty()}"
                        )
                        syncCalls()
                    }

                    override fun onParentChanged(call: Call, parent: Call?) {
                        updateCallTimerStateStrict(call, getEffectiveCallState(call))
                        parent?.children?.forEach { child ->
                            updateCallTimerStateStrict(child, getEffectiveCallState(child))
                        }
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "call_parent_change callId=$callId effectiveState=${getEffectiveCallState(call)} parentId=${stableCallId(parent)} childIds=${call.children?.joinToString(",") { stableCallId(it) }.orEmpty()}"
                        )
                        syncCalls()
                    }

                    override fun onChildrenChanged(call: Call, children: MutableList<Call>) {
                        updateCallTimerStateStrict(call, getEffectiveCallState(call))
                        children.forEach { child ->
                            updateCallTimerStateStrict(child, getEffectiveCallState(child))
                        }
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "call_children_change callId=$callId state=${call.state} effectiveState=${getEffectiveCallState(call)} parentId=${stableCallId(call.parent)} childIds=${children.joinToString(",") { stableCallId(it) }}"
                        )
                        syncCalls()
                    }

                    override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) {
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "call_conferenceable_change callId=$callId state=${call.state} conferenceableIds=${conferenceableCalls.joinToString(",") { stableCallId(it) }}"
                        )
                        syncCalls()
                    }
                }
                 
                call.registerCallback(machineCallback)
                callMachineCallbackTracker[callId] = machineCallback
                val direction = callDirectionTracker[callId].orEmpty()
                val rawNumber = call.details?.handle?.schemeSpecificPart.orEmpty()
                val initialStateHint = stateToUiStateHint(call.state)
                val (_, initialNameHint) = resolveCallIdentity(call, "onCallAdded_launch")
                val isConferenceHint = call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true
                if (direction == "INCOMING") {
                    val directBootPhase = isDirectBootPhase()
                    val shouldShowIncomingNotification =
                        call.state == Call.STATE_RINGING ||
                            call.state == Call.STATE_NEW ||
                            initialStateHint == "RINGING" ||
                            initialStateHint == "NEW"
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "incoming_launch_fastpath callId=$callId raw=${maskP2PNumberForLog(rawNumber)} stateHint=$initialStateHint nameHint=${maskP2PDisplayValueForLog(initialNameHint)} directBootPhase=$directBootPhase shouldShowIncomingNotification=$shouldShowIncomingNotification"
                    )
                    if (shouldShowIncomingNotification) {
                        val notificationReason = if (directBootPhase) "direct_boot" else "normal"
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "incoming_fullscreen_notification callId=$callId raw=${maskP2PNumberForLog(rawNumber)} action=showIncomingCallNotification reason=$notificationReason"
                        )
                        showIncomingCallNotification(rawNumber, initialNameHint.ifBlank { rawNumber })
                    }
                    syncCalls()
                } else {
                    syncCalls()
                    launchCallUI(
                        reason = "onCallAdded:$direction",
                        showDialpad = direction == "OUTGOING",
                        rawNumber = rawNumber,
                        initialStateHint = initialStateHint,
                        initialNameHint = initialNameHint,
                        isConferenceHint = isConferenceHint
                    )
                }
            }

            override fun onCallRemoved(call: Call) {
                logCall("onCallRemoved call=${System.identityHashCode(call)} state=${call.state}")
                // The retracted-banner state belongs to this call only; drop it with the call.
                if (stableCallId(call) == quietIncomingCallId) quietIncomingCallId = null
                if (stableCallId(call) == bannerAlertedCallId) bannerAlertedCallId = null
                if (stableCallId(call) == openingSession?.callId) openingSession = null
                if (stableCallId(call) == bannerOnlyMark?.callId) bannerOnlyMark = null
                if (stableCallId(call) == userOpenedCallScreenCallId) userOpenedCallScreenCallId = null
                if (stableCallId(call) == silencedCallId) silencedCallId = null
                // Outgoing-dial guard: a call that is gone has ended for the attempt that owns it.
                DialAttempts.guard.onCallUpdate(stableCallId(call), null)
                android.util.Log.e("OEM_FALLBACK_TRACE", "=====================================================================")
        android.util.Log.e("OEM_FALLBACK_TRACE", "ULTRA SUPREME FORENSIC INFLOP PROFESSION LOGGING")
                android.util.Log.e("OEM_FALLBACK_TRACE", "MyInCallService: onCallRemoved TRIGGERED!")
                android.util.Log.e("OEM_FALLBACK_TRACE", "Call State at Removal: ${call.state}")
                android.util.Log.e("OEM_FALLBACK_TRACE", if (call.state == Call.STATE_DISCONNECTED) "Call ended normally (state DISCONNECTED)." else "Call removed while its state was ${call.state}, not DISCONNECTED (the cause is not established here).")
                android.util.Log.e("OEM_FALLBACK_TRACE", "=====================================================================")
                super.onCallRemoved(call)

                // Floating call pill goes away with the last call.
                if (getLiveCalls().none { it !== call }) {
                    answeredFromBannerPopPending = false
                    CallBubbleOverlay.hide(this)
                }

                // AUDIO FOCUS: Abandon focus when call ends
                try {
                    val audioManager = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    audioManager?.let { manager ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            // For Android O+, we need to have the AudioFocusRequest
                            manager.abandonAudioFocus(null)
                        } else {
                            manager.abandonAudioFocus(null)
                        }
                        Log.w("CallAudio", "Audio focus abandoned - call ended")
                    }
                } catch (e: Exception) {
                    Log.e("CallAudio", "Error abandoning audio focus: ${e.message}")
                }

                // The removed call may have been the one on the Bluetooth route: undo the guards if so.
                syncBluetoothCallGuards(getSafeCalls().filter { it !== call })

                
                val callId = call.hashCode().toString()
                
                // STRICTNESS GATE: Verify if the call actually ended
                val isReallyDisconnected = call.state == Call.STATE_DISCONNECTED || call.state == Call.STATE_DISCONNECTING

                // 1. Unregister callbacks to prevent late-arriving state changes
                callMachineCallbackTracker.remove(callId)?.let { cb ->
                    try { call.unregisterCallback(cb) } catch (_: Exception) {}
                }
                try { call.unregisterCallback(callCallback) } catch (_: Exception) {}

                val phoneNumber = call.details?.handle?.schemeSpecificPart ?: ""
                clearCallDisplayResolution(call, phoneNumber, "onCallRemoved")
                val direction = callDirectionTracker[callId] ?: "UNKNOWN"
                val wasAnswered = callAnswerTracker[callId] ?: false
                
                // Missed-call fallback in case OEM skips DISCONNECTED callback delivery
                if (direction == "INCOMING" && !wasAnswered && missedNotificationTracker.add(callId)) {
                    UltraForensicLogger.ultra("CallStateMachine", "MISSED_CALL_FALLBACK", "onCallRemoved emitted missed UI for call $callId")
                    showCustomMissedCallNotification(phoneNumber)
                }

                // EXACT FIX: Guard terminal snapshot against transient unbinds
                if (isReallyDisconnected) {
                    runCatching { AccountDeviceHistoryManager.syncAccountNow(this, showToast = false) }
                    // Data only: refresh the persisted Recents cache once Android has logged the call. No UI/navigation.
                    runCatching {
                        val knownStartMs = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) call.details?.creationTimeMillis else null)
                            ?.takeIf { it > 0L }
                            ?: call.details?.connectTimeMillis?.takeIf { it > 0L }
                        val callStartedAtMs = knownStartMs ?: (System.currentTimeMillis() - 60_000L)
                        // Recents shows the call at once from this, until Android's call log has its own row (2026-12-02).
                        val connectedAtMs = call.details?.connectTimeMillis?.takeIf { it > 0L }
                        val endedType = endedCallType(direction, connected = connectedAtMs != null)
                        if (knownStartMs != null && endedType != null && phoneNumber.isNotBlank()) {
                            val nowMs = System.currentTimeMillis()
                            JustEndedCalls.add(
                                EndedCall(
                                    number = phoneNumber,
                                    startedAtMs = knownStartMs,
                                    callType = endedType,
                                    durationSec = connectedAtMs?.let { ((nowMs - it) / 1000L).coerceAtLeast(0L) } ?: 0L,
                                    accountId = call.details?.accountHandle?.id,
                                    accountComponent = call.details?.accountHandle?.componentName?.flattenToString(),
                                    endedAtMs = nowMs
                                )
                            )
                            // What happened and why (user request 2026-12-03): Telecom's disconnect cause, kept for Recents.
                            val cause = call.details?.disconnectCause
                            val outcome = CallOutcomeRecord(
                                number = phoneNumber,
                                startedAtMs = knownStartMs,
                                outgoing = direction == "OUTGOING",
                                connectedAtMs = connectedAtMs ?: 0L,
                                endedAtMs = nowMs,
                                causeCode = cause?.code ?: 0,
                                causeLabel = cause?.label?.toString().orEmpty(),
                                causeDescription = cause?.description?.toString().orEmpty(),
                                causeReason = cause?.reason.orEmpty()
                            )
                            CallOutcomeStore.record(this, outcome)
                            Log.w(
                                P2P_FORENSIC_TAG,
                                "call_outcome direction=$direction code=${outcome.causeCode} reason=${outcome.causeReason} " +
                                    "label=${outcome.causeLabel} description=${outcome.causeDescription} " +
                                    "connected=${connectedAtMs != null} shown=\"${describeCallOutcome(outcome).short}\""
                            )
                        }
                        RecentsBackgroundSync.schedule(this, callStartedAtMs, "onCallRemoved")
                    }
                    if (lastTerminalUiSnapshot?.primaryCallId != callId) {
                        captureTerminalUiSnapshot(call, "onCallRemoved_fallback")
                    }
                } else {
                    UltraForensicLogger.ultra(
                        "MyInCallService", 
                        "OEM_FALLBACK_PREVENTION", 
                        "Call removed but its state is ${call.state}, not DISCONNECTED. The cause is not established here; the removal is treated as not final."
                    )
                }
                val timerKey = callTimerKeyAliases.remove(callId).orEmpty().ifBlank { resolveCallTimerStateKey(call) }
                
                // <<< PATCH START: ELIMINATE THE WIPEOUT BUG >>>
                // DELIBERATELY RETAIN state in callTimerStates. 
                // Do NOT call callTimerStates.remove(timerKey).
                // Transient unbinds during IMS merge will no longer wipe the durable tracker.
                // The map will safely GC when the service is destroyed.
                // <<< PATCH END >>>
                // Cleanup trackers
                callDirectionTracker.remove(callId)
                callAnswerTracker.remove(callId)
                clearP2PExchangeState(callId, phoneNumber)
                  
                // Keep UI state deterministic before deciding service teardown
                syncCalls()
                val liveCalls = getLiveCalls()

                // EXACT FIX: Guard teardown against transient unbinds
                if (liveCalls.isEmpty()) {
                    if (isReallyDisconnected) {
                        UltraForensicLogger.forensic("MyInCallService", "ABSOLUTE_EVICTION_PENDING", "No active calls remain. Scheduling guarded teardown.")
                        scheduleDisconnectCleanup("onCallRemoved")
                    } else {
                        UltraForensicLogger.ultra(
                            "MyInCallService", 
                            "OEM_FALLBACK_PREVENTION", 
                            "No live call remains but the removed call was not DISCONNECTED (state ${call.state}); teardown is skipped for this removal."
                        )
                    }
                } else {
                    cancelPendingDisconnectCleanup("onCallRemoved_live_calls_remaining")
                }
                missedNotificationTracker.remove(callId)
                callNotSentTracker.remove(callId)
            }

            @Deprecated("Deprecated in Java")
            override fun onCallAudioStateChanged(audioState: CallAudioState?) {
                super.onCallAudioStateChanged(audioState)
                audioState?.let { state ->
                    val screenOn = runCatching { (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive }.getOrNull()
                    val change = CallAudioRouteLog.reported(state.route, screenOn) { getForegroundPackageName(10 * 60 * 1000L) }
                    if (change != null && speakerKeeper.isUnwantedSwitch(change.from, change.to, change.askedByApp)) {
                        keepSpeaker(screenOn)
                    }
                    CallBubbleOverlay.showAudioState(state.isMuted, state.route == CallAudioState.ROUTE_SPEAKER)
                }
                syncCalls()
            }

            override fun onSilenceRinger() {
                super.onSilenceRinger()
                UltraForensicLogger.debug("System requested ringer silence (Power/Volume button pressed)")
                stopIncomingRingtone("onSilenceRinger", resetCurrentCall = false, markSilenced = true)

                val intent = Intent("SILENCE_RINGTONE")
                intent.setPackage(packageName)
                sendBroadcast(intent)
            }

            private val callCallback = object : Call.Callback() {
                override fun onStateChanged(call: Call, state: Int) {
                    updateCallTimerStateStrict(call, getEffectiveCallState(call))
                    call.children?.forEach { child ->
                        updateCallTimerStateStrict(child, getEffectiveCallState(child))
                    }
                    syncCalls()
                }
            }

            fun answerCall() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                        UltraForensicLogger.deepest("ANSWER_PHONE_CALLS permission not granted")
                        return
                    }

                    val ringingCall = getSafeCalls().firstOrNull { it.state == Call.STATE_RINGING }
                    if (ringingCall != null) {
                        val videoState = ringingCall.details?.videoState ?: VideoProfile.STATE_AUDIO_ONLY
                        val answerVideoState = if (VideoProfile.isVideo(videoState)) {
                            VideoProfile.STATE_BIDIRECTIONAL
                        } else {
                            VideoProfile.STATE_AUDIO_ONLY
                        }
                        ringingCall.answer(answerVideoState)
                    }
                    bgHandler.postDelayed({ syncCalls() }, 300)
                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when answering call: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to answer call: ${e.message}")
                }
            }

            fun rejectCall() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                        UltraForensicLogger.deepest("ANSWER_PHONE_CALLS permission not granted")
                        return
                    }

                    getSafeCalls().firstOrNull { it.state == Call.STATE_RINGING }?.reject(false, null)
                    syncCalls()
                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when rejecting call: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to reject call: ${e.message}")
                }
            }

            fun disconnectCall() {
                try {
                    // Set this before asking Telecom to disconnect. Its in-call signals can linger long
                    // enough for CallActivity.onStop to otherwise recreate the overlay.
                    bubbleSuppressedForTermination = true
                    CallBubbleOverlay.suppressForTermination(this)
                    stopIncomingRingtone("disconnectCall", resetCurrentCall = true)
                    lastAppInitiatedDisconnectAtElapsedMs = SystemClock.elapsedRealtime()
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                        UltraForensicLogger.deepest("ANSWER_PHONE_CALLS permission not granted")
                        return
                    }

                    val safeCalls = getSafeCalls()
                    val targetCall = resolveDisconnectTarget(safeCalls)

                    if (targetCall == null) {
                        pendingDisconnect = true
                        bgHandler.postDelayed({
                            pendingDisconnect = false
                        }, 3000)
                        return
                    }

                    Log.w(
                        P2P_FORENSIC_TAG,
                        "call_disconnect_target callId=${stableCallId(targetCall)} state=${uiStateLabelForCall(targetCall)} totalLive=${getLiveTopLevelCalls(safeCalls).size} isConference=${targetCall.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true}"
                    )

                    if (targetCall.state == Call.STATE_RINGING) {
                        targetCall.reject(false, null)
                    } else {
                        targetCall.disconnect()
                    }

                    bgHandler.postDelayed({ syncCalls() }, 150)

                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when disconnecting call: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Error disconnecting: ${e.message}")
                }
            }

            fun holdCall() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                        UltraForensicLogger.deepest("ANSWER_PHONE_CALLS permission not granted")
                        return
                    }

                    val safeCalls = getSafeCalls()

                    // Separate multi-hold support - hold each active call individually
                    val activeCalls = safeCalls.filter {
                        it.state == Call.STATE_ACTIVE &&
                        it.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) != true
                    }

                    // Hold each active call separately for true multi-hold
                    activeCalls.forEach { call ->
                        try {
                            call.hold()
                            UltraForensicLogger.debug("Holding call: ${maskPhoneNumber(call.details?.handle?.schemeSpecificPart.orEmpty())}")
                        } catch (e: Exception) {
                            UltraForensicLogger.deepest("Failed to hold call: ${e.message}")
                        }
                    }
                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when holding call: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to hold call: ${e.message}")
                }
            }

            fun unholdCall() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                        UltraForensicLogger.deepest("ANSWER_PHONE_CALLS permission not granted")
                        return
                    }

                    // Separate multi-unhold support - unhold each held call individually
                    val heldCalls = getSafeCalls().filter { it.state == Call.STATE_HOLDING }

                    heldCalls.forEach { call ->
                        try {
                            call.unhold()
                            UltraForensicLogger.debug("Unholding call: ${maskPhoneNumber(call.details?.handle?.schemeSpecificPart.orEmpty())}")
                        } catch (e: Exception) {
                            UltraForensicLogger.deepest("Failed to unhold call: ${e.message}")
                        }
                    }
                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when unholding call: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to unhold call: ${e.message}")
                }
            }

            fun swapCalls() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                        UltraForensicLogger.deepest("ANSWER_PHONE_CALLS permission not granted")
                        return
                    }

                    val safeCalls = getSafeCalls()
                    val active = safeCalls.firstOrNull { it.state == Call.STATE_ACTIVE }
                    val held = safeCalls.firstOrNull { it.state == Call.STATE_HOLDING }

                    if (active != null && held != null) {
                        held.unhold()
                        bgHandler.postDelayed({
                            active.hold()
                        }, 150)
                    }
                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when swapping calls: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to swap calls: ${e.message}")
                }
            }

            fun mergeCalls() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return

                    val liveTopLevelCalls = getLiveTopLevelCalls(getSafeCalls())
                    if (!canMergeCalls(liveTopLevelCalls)) {
                        UltraForensicLogger.debug("Merge skipped because calls are not merge-ready yet")
                        syncCalls()
                        return
                    }

                    val mergeReadyCalls = liveTopLevelCalls.filter(::isMergeReadyTopLevelCall)
                    val mergeCapableCall = mergeReadyCalls.firstOrNull {
                        canUseCapability(it, Call.Details.CAPABILITY_MERGE_CONFERENCE)
                    }

                    if (mergeCapableCall != null) {
                        mergeCapableCall.mergeConference()
                        UltraForensicLogger.debug("Merged calls using framework mergeConference()")
                    } else {
                        val conferenceablePair = findConferenceableMergePair(mergeReadyCalls)
                        if (conferenceablePair != null) {
                            val (hostCall, peerCall) = conferenceablePair
                            hostCall.conference(peerCall)
                            UltraForensicLogger.debug("Merged calls using conferenceable pair")
                        } else {
                            val conference = mergeReadyCalls.firstOrNull(::isConferenceCall)
                            val standaloneCalls = mergeReadyCalls.filter { !isConferenceCall(it) }

                            if (conference != null && standaloneCalls.isNotEmpty()) {
                                conference.conference(standaloneCalls.first())
                                UltraForensicLogger.debug("Absorbed standalone call into existing conference")
                            } else if (standaloneCalls.size >= 2) {
                                val hostCall = standaloneCalls.first()
                                for (call in standaloneCalls.drop(1)) {
                                    hostCall.conference(call)
                                }
                                UltraForensicLogger.debug("Merged standalone calls using fallback conference()")
                            }
                        }
                    }

                    bgHandler.postDelayed({ syncCalls() }, 200)
                } catch (e: SecurityException) {
                    UltraForensicLogger.deepest("SecurityException when merging calls: ${e.message}")
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to merge calls: ${e.message}")
                }
            }

            fun splitConference() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return

                    val safeCalls = getSafeCalls()
                    val conferenceCall = safeCalls.firstOrNull { it.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true }

                    val childToSplit = conferenceCall?.children?.lastOrNull()
                    try {
                        childToSplit?.splitFromConference()
                    } catch (e: SecurityException) {
                        UltraForensicLogger.deepest("SecurityException when splitting conference: ${e.message}")
                    } catch (e: Exception) {
                        UltraForensicLogger.deepest("Failed to split conference: ${e.message}")
                    }

                    UltraForensicLogger.debug("Split command sent to child call")
                } catch (e: SecurityException) {
                    Log.e("MyInCallService", "SecurityException when splitting conference: ${e.message}")
                } catch (e: Exception) {
                    Log.e("MyInCallService", "Failed to split conference: ${e.message}")
                }
            }

            fun dropLastConferenceParticipant() {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return

                    val safeCalls = getSafeCalls()
                    val conferenceCall = safeCalls.firstOrNull { it.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true }

                    val childToDrop = conferenceCall?.children?.lastOrNull()
                    try {
                        childToDrop?.disconnect()
                    } catch (e: SecurityException) {
                        UltraForensicLogger.deepest("SecurityException when dropping participant: ${e.message}")
                    } catch (e: Exception) {
                        UltraForensicLogger.deepest("Failed to drop participant: ${e.message}")
                    }

                    UltraForensicLogger.debug("Dropped last participant from conference")
                } catch (e: SecurityException) {
                    Log.e("MyInCallService", "SecurityException when dropping participant: ${e.message}")
                } catch (e: Exception) {
                    Log.e("MyInCallService", "Failed to drop participant: ${e.message}")
                }
            }

            fun disconnectSpecificParticipant(callId: String) {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return

                    val safeCalls = getSafeCalls()
                    val conferenceCall = safeCalls.firstOrNull { it.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true }

                    val participant = conferenceCall?.children?.firstOrNull { stableCallId(it) == callId }
                    try {
                        participant?.disconnect()
                    } catch (e: SecurityException) {
                        UltraForensicLogger.deepest("SecurityException when disconnecting specific participant: ${e.message}")
                    } catch (e: Exception) {
                        UltraForensicLogger.deepest("Failed to disconnect specific participant: ${e.message}")
                    }

                    UltraForensicLogger.debug("Disconnected specific participant: $callId")
                } catch (e: SecurityException) {
                    Log.e("MyInCallService", "SecurityException when disconnecting specific participant: ${e.message}")
                } catch (e: Exception) {
                    Log.e("MyInCallService", "Failed to disconnect specific participant: ${e.message}")
                }
            }

            fun playDtmfTone(digit: Char) {
                try {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return

                    val active = getSafeCalls().firstOrNull { it.state == Call.STATE_ACTIVE }
                    try {
                        active?.playDtmfTone(digit)
                    } catch (e: SecurityException) {
                        Log.e("MyInCallService", "SecurityException playing DTMF: ${e.message}")
                    } catch (e: Exception) {
                        Log.e("MyInCallService", "Failed to play DTMF: ${e.message}")
                    }
                    bgHandler.postDelayed({
                        try { active?.stopDtmfTone() } catch (ex: SecurityException) {
                            Log.e("MyInCallService", "SecurityException stopping DTMF: ${ex.message}")
                        } catch (_: Exception) {}
                    }, 200)
                } catch (e: SecurityException) {
                    Log.e("MyInCallService", "SecurityException playing DTMF: ${e.message}")
                } catch (_: Exception) {}
            }

            private fun buildCallStylePerson(displayName: String): Person {
                return Person.Builder()
                    .setName(displayName)
                    .setImportant(true)
                    .build()
            }

            private fun buildDisconnectPendingIntent(): PendingIntent {
                val hangupIntent = Intent(this, NotificationRepostReceiver::class.java).apply {
                    action = Constants.ACTION_DISCONNECT_CALL
                }
                return PendingIntent.getBroadcast(
                    this,
                    101,
                    hangupIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            /**
             * Shared extras for the ongoing call-style notification (both builders use this):
             * - call timer (also shown in the status-bar call chip), always on as in the CallStyle guide;
             * - if the notification is removed anyway, the service puts it straight back.
             */
            private fun NotificationCompat.Builder.applyOngoingCallExtras(
                phoneNumber: String,
                callState: String
            ): NotificationCompat.Builder {
                val repostIntent = PendingIntent.getService(
                    this@MyInCallService,
                    102,
                    Intent(this@MyInCallService, MyInCallService::class.java).setAction(ACTION_REPOST_CALL_NOTIFICATION),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                setDeleteIntent(repostIntent)
                setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

                // As in the CallStyle guide (SIRN): the timer is always on. It counts from the moment the
                // call connected, or from when the call started while it is still dialing/on hold.
                val liveCalls = getLiveCalls()
                val call = liveCalls.firstOrNull { it.details?.handle?.schemeSpecificPart == phoneNumber }
                    ?: liveCalls.firstOrNull { it.state == Call.STATE_ACTIVE }
                    ?: liveCalls.firstOrNull()
                val connectedAt = call?.details?.connectTimeMillis?.takeIf { it > 0L }
                val startedAt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    call?.details?.creationTimeMillis?.takeIf { it > 0L }
                } else null
                setUsesChronometer(true)
                setShowWhen(true)
                setWhen(connectedAt ?: startedAt ?: System.currentTimeMillis())
                return this
            }

            private fun getDefaultLauncherPackage(): String {
                return try {
                    val intent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                    }
                    val resolveInfo = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    resolveInfo?.activityInfo?.packageName.orEmpty()
                } catch (_: Exception) {
                    ""
                }
            }

            // An app counts as in front only while it has not been paused or stopped since it came to the front
            // (readForeground in PaymentApps.kt; the user 2026-12-07, log 13:06:13).
            private fun getForegroundPackageName(lookbackMs: Long = 6 * 60 * 60 * 1000L): String =
                readForeground(this, getDefaultLauncherPackage(), lookbackMs).pkg

            private fun resolveIncomingCallNotificationDecision(
                foregroundLookbackMs: Long = 6 * 60 * 60 * 1000L
            ): IncomingCallNotificationDecision {
                val launcherPackage = getDefaultLauncherPackage()
                val foregroundReading = readForeground(this, launcherPackage, foregroundLookbackMs)
                val foregroundPackage = foregroundReading.pkg
                val defaultDialerPackage = try {
                    resolveDefaultDialerPackage(this@MyInCallService)
                } catch (_: Exception) {
                    ""
                }
                val isDeviceLocked = try {
                    val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                    keyguardManager?.isKeyguardLocked == true
                } catch (_: Exception) {
                    false
                }
                val isScreenInteractive = try {
                    val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    powerManager?.isInteractive != false
                } catch (_: Exception) {
                    true
                }
                val policy = resolveIncomingCallUiDecision(
                    foregroundPackage = foregroundPackage,
                    myPackage = packageName,
                    defaultDialerPackage = defaultDialerPackage,
                    launcherPackage = launcherPackage,
                    // Full screen only in the dialer / on the home screen / locked / screen off. "true" skips the
                    // foreground check, so a call would open the full screen over WhatsApp and every other app.
                    assumeDialerOwnership = false,
                    isDeviceLocked = isDeviceLocked,
                    isScreenInteractive = isScreenInteractive
                )
                Log.w(
                    P2P_FORENSIC_TAG,
                    "incoming_fullscreen_policy source=MyInCallService.showIncomingCallNotification foreground=$foregroundPackage launcher=$launcherPackage defaultDialer=$defaultDialerPackage deviceLocked=$isDeviceLocked screenInteractive=$isScreenInteractive allow=${policy.allowFullScreen} reason=${policy.reason} evidence=${foregroundReading.why}"
                )
                return IncomingCallNotificationDecision(
                    policy = policy,
                    foregroundPackage = foregroundPackage,
                    defaultDialerPackage = defaultDialerPackage,
                    launcherPackage = launcherPackage,
                    deviceLocked = isDeviceLocked,
                    screenInteractive = isScreenInteractive,
                    fullScreenIntentUsable = canUseFullScreenIntentNow()
                )
            }

            /**
             * Observes only. Records what was really posted for an incoming call (the number of Answer/Decline actions, the
             * permissions that decide whether the full screen can show) and, two seconds after the full screen was
             * requested, whether the call screen is in fact visible and which app is in front. A start request that Android
             * refuses does not throw, so this is the only proof that the screen reached the user.
             */
            private fun logIncomingUiEvidence(notification: android.app.Notification, fullScreenRequested: Boolean, policyReason: String) {
                val notificationManager = getSystemService(NotificationManager::class.java)
                val canUseFullScreen = if (Build.VERSION.SDK_INT >= 34) notificationManager?.canUseFullScreenIntent() else null
                Log.w(
                    P2P_FORENSIC_TAG,
                    "incoming_notification_built actions=${notification.actions?.size ?: 0} fullScreenRequested=$fullScreenRequested " +
                        "canUseFullScreenIntent=${canUseFullScreen ?: "n/a"} notificationsEnabled=${notificationManager?.areNotificationsEnabled()} " +
                        "usageAccess=${isUsageAccessGranted(this)} overlayPermission=${android.provider.Settings.canDrawOverlays(this)} policyReason=$policyReason"
                )
                if (!fullScreenRequested) return
                val checkAfterMs = 2000L
                Handler(Looper.getMainLooper()).postDelayed({
                    if (getLiveCalls().none { it.state == Call.STATE_RINGING }) return@postDelayed
                    val visible = CallBubbleOverlay.isCallActivityVisible
                    val foreground = if (visible) packageName else getForegroundPackageName().ifBlank { "unknown" }
                    val defaultDialer = runCatching { resolveDefaultDialerPackage(this) }.getOrDefault("")
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "incoming_ui_visibility_check afterMs=$checkAfterMs callActivityVisible=$visible foreground=$foreground defaultDialer=$defaultDialer policyReason=$policyReason"
                    )
                }, checkAfterMs)
            }

            private fun showIncomingCallNotification(phoneNumber: String, contactName: String) {
                Log.e("CMF_RINGTONE_DEBUG", "=== showIncomingCallNotification CALLED ===")
                Log.e("CMF_RINGTONE_DEBUG", "Phone: ${maskP2PNumberForLog(phoneNumber)}, Name: ${maskP2PDisplayValueForLog(contactName)}")

                // The full-screen call page is opened only below, when the policy allows it (dialer, home
                // screen, locked or screen off). In any other app the user gets the Answer/Decline banner.

                val incomingNotificationCallKey = lastCallUiSnapshot
                    ?.takeIf { it.isInCall && it.primaryNumber == phoneNumber }
                    ?.primaryCallId
                    .orEmpty()
                    .ifBlank { buildCallResolutionKey(null, phoneNumber) }
                logCallerDisplayResolution(
                    event = "notification_publish",
                    callKey = incomingNotificationCallKey,
                    rawNumber = phoneNumber,
                    extra = "surface=incoming state=RINGING",
                    windowMs = 1000L
                )

                val ringtoneDecision = resolveIncomingCallNotificationDecision()
                silenceMainActivityRingtone()
                playIncomingRingtoneIfNeeded(
                    callKey = incomingNotificationCallKey,
                    phoneNumber = phoneNumber,
                    contactName = contactName,
                    surface = if (ringtoneDecision.policy.allowFullScreen) "fullscreen_allowed" else "notification_only"
                )
                // Decided again after the ringtone started, at the point where the surface is chosen: starting the ringtone
                // takes time and the app in front may have changed (the user 2026-12-07: 0.44 s from the decision to the
                // full screen). This fresh decision is the one acted on.
                val incomingDecision = resolveIncomingCallNotificationDecision()
                val allowFullScreen = incomingDecision.policy.allowFullScreen

                // One answering surface, strictly (IncomingMode): BANNER (another app / call waiting / banner for good) pops in
                // full; FULL_SCREEN_OPENING and FULL_SCREEN_SHOWN are quiet from the very first post - no banner at all,
                // even while a slow call screen is still opening.
                val ringing = ringingCall()
                val ringingId = ringing?.let { stableCallId(it) }
                val mode = incomingModeFor(ringingId, incomingDecision)
                // Another app came to the front (or call waiting) while the call screen was opening: stop opening it;
                // after another app, the call is on the banner for good (no full screen over what the user went to).
                if (mode == IncomingMode.BANNER && ringingId != null && openingSession?.callId == ringingId) {
                    openingSession = null
                }
                // A banner the user can see (display on) stays this call's surface: no full screen is opened after it if
                // the user then goes to the home screen, or the other call of call waiting ends. Waking a locked phone
                // gives the full screen another chance (screenOnEpoch).
                if (mode == IncomingMode.BANNER && ringingId != null && isDisplayInteractive() &&
                    !isBannerOnly(bannerOnlyMark, ringingId, screenOnEpoch)
                ) {
                    markBannerOnly(ringingId, "banner_shown:${incomingDecision.policy.reason}")
                }
                val fullScreenIntent = mode == IncomingMode.FULL_SCREEN_OPENING && fullScreenIntentOpensWithoutBanner(
                    fullScreenIntentUsable = incomingDecision.fullScreenIntentUsable,
                    deviceLocked = incomingDecision.deviceLocked,
                    screenInteractive = incomingDecision.screenInteractive
                )
                val surface = if (mode == IncomingMode.BANNER) IncomingSurface.BANNER else IncomingSurface.FULL_SCREEN
                val realert = shouldRealertIncomingBanner(ringingId, surface, bannerAlertedCallId, isDisplayInteractive())
                val notification = buildIncomingCallNotification(
                    phoneNumber = phoneNumber,
                    contactName = contactName,
                    // Quiet unless it is the banner, or a full-screen intent that Android opens without a banner.
                    quiet = mode != IncomingMode.BANNER && !fullScreenIntent,
                    attachFullScreen = fullScreenIntent,
                    realert = realert
                )

                when (mode) {
                    IncomingMode.BANNER -> {
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "incoming_fullscreen_execution source=MyInCallService.showIncomingCallNotification action=withhold reason=${incomingDecision.policy.reason} mode=$mode notificationSurface=notification_with_answer_decline ringtoneOwner=MyInCallService"
                        )
                        // When another app is in front, keep it in front. In particular, Redmi 13C
                        // (MIUI/HyperOS) can turn a normal incoming-call surface into a full-screen
                        // activity. Give the user the compact overlay instead, while retaining the
                        // CallStyle notification as the permission-denied fallback.
                        if (!allowFullScreen) showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
                    }
                    IncomingMode.FULL_SCREEN_SHOWN -> Log.w(
                        P2P_FORENSIC_TAG,
                        "incoming_fullscreen_execution source=MyInCallService.showIncomingCallNotification action=shown reason=${incomingDecision.policy.reason} mode=$mode notificationSurface=quiet"
                    )
                    IncomingMode.FULL_SCREEN_OPENING -> {
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "incoming_fullscreen_execution source=MyInCallService.showIncomingCallNotification action=open reason=${incomingDecision.policy.reason} mode=$mode fullScreenIntent=$fullScreenIntent fullScreenIntentUsable=${incomingDecision.fullScreenIntentUsable} notificationSurface=${if (fullScreenIntent) "fullscreen_intent_attached" else "quiet"}"
                        )
                        when {
                            ringingId == null -> launchCallUI(
                                reason = "incoming_allowed:${incomingDecision.policy.reason}",
                                showDialpad = false,
                                rawNumber = phoneNumber,
                                initialStateHint = "RINGING",
                                initialNameHint = contactName,
                                isConferenceHint = false
                            )
                            openingSession?.callId != ringingId -> startOpeningCallScreen(ringingId, phoneNumber, contactName)
                        }
                    }
                }

                logIncomingUiEvidence(notification, mode != IncomingMode.BANNER, incomingDecision.policy.reason)

                try {
                    startCallForeground(notification)
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to start foreground for incoming call: ${e.message}")
                    // A CallStyle notification that is neither a foreground service nor has a full-screen intent is
                    // rejected by Android; never let that take the in-call service down.
                    runCatching {
                        getSystemService(NotificationManager::class.java).notify(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                    }.onFailure { Log.e(P2P_FORENSIC_TAG, "incoming_notification_post_failed error=${it.message}") }
                }
                noteIncomingPosted(ringingId, surface, realert)
                Log.w(
                    P2P_FORENSIC_TAG,
                    "incoming_banner action=post mode=$mode realert=$realert callId=$ringingId"
                )
                // The banner is the way to answer: make sure it really landed.
                if (mode == IncomingMode.BANNER) verifyIncomingBannerSoon(ringingId, "banner")
            }

            private fun isDisplayInteractive(): Boolean = runCatching {
                (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
            }.getOrDefault(true)

            /** The answering surface of the ringing call [ringingId] right now (IncomingMode), from live state. */
            private fun incomingModeFor(
                ringingId: String?,
                decision: IncomingCallNotificationDecision = resolveIncomingCallNotificationDecision()
            ): IncomingMode = decideIncomingMode(
                // While the call screen opens, only the opening poll (two clear readings in a row) decides that another
                // app is in front: one empty or stale reading on a re-post must not take the full screen away.
                anotherAppInFront = !decision.policy.allowFullScreen && !(ringingId != null && openingSession?.callId == ringingId),
                otherLiveCalls = getLiveCalls().count { stableCallId(it) != ringingId },
                callScreenShowingThisCall = isCallScreenShowingCall(
                    ringingCallId = ringingId,
                    confirmedCallId = quietIncomingCallId,
                    callScreenStarted = isCallScreenStartedForCurrentCall(),
                    displayInteractive = isDisplayInteractive()
                ),
                bannerOnlyForThisCall = isBannerOnly(bannerOnlyMark, ringingId, screenOnEpoch),
                silencedByPowerKeyForThisCall = ringingId != null && silencedCallId == ringingId
            )

            /** Power key during the opening: stop it quietly; nothing is opened for the call until the display is next on. */
            private fun silenceOpening(callId: String, reason: String) {
                if (openingSession?.callId == callId) openingSession = null
                silencedCallId = callId
                Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=stop callId=$callId reason=$reason")
            }

            /** A call screen instance is started (possibly paused) for the current call session - not an old call's screen. */
            private fun isCallScreenStartedForCurrentCall(): Boolean =
                CallBubbleOverlay.isCallScreenStartedFor(callUiSessionId)

            private fun markBannerOnly(callId: String, reason: String) {
                if (openingSession?.callId == callId) openingSession = null
                if (userOpenedCallScreenCallId == callId) userOpenedCallScreenCallId = null
                bannerOnlyMark = BannerOnlyMark(callId, screenOnEpoch)
                Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=banner_only callId=$callId reason=$reason")
            }

            /**
             * [callId] goes to the banner for good: posted in full (it pops), with the bubble overlay when another app is
             * in front; no full screen is opened for it any more.
             */
            private fun switchRingingCallToBanner(callId: String, reason: String, anotherAppInFront: Boolean) {
                markBannerOnly(callId, reason)
                val ringing = ringingCall()?.takeIf { stableCallId(it) == callId } ?: return
                postIncomingBanner(ringing, reason)
                if (anotherAppInFront) showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
                verifyIncomingBannerSoon(callId, reason)
            }

            /**
             * FULL_SCREEN_OPENING for [callId]: its notification is already quiet. Opens the call screen, then:
             * - every STRICT_FULL_SCREEN_FOREGROUND_POLL_MS: another app came to the front -> the banner (+ bubble), never
             *   the full screen over that app;
             * - at STRICT_FULL_SCREEN_CHECKS_MS: up -> done; not yet -> open it again; still not up at the deadline -> the
             *   banner in full, and no full screen for this call any more (a late one is sent back, see
             *   shouldRejectLateCallScreen), so the banner is never followed by a full screen.
             * Every delayed step carries this session's generation: an earlier session's steps never act on a later one.
             */
            private fun startOpeningCallScreen(callId: String, phoneNumber: String, contactName: String) {
                val generation = ++openingGeneration
                openingSession = OpeningSession(callId, generation, SystemClock.elapsedRealtime())
                Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=open attempt=1 callId=$callId generation=$generation")
                launchCallUI(
                    reason = "incoming_strict_full_screen",
                    showDialpad = false,
                    rawNumber = phoneNumber,
                    initialStateHint = "RINGING",
                    initialNameHint = contactName,
                    isConferenceHint = false
                )
                STRICT_FULL_SCREEN_CHECKS_MS.forEachIndexed { index, atMs ->
                    bgHandler.postDelayed({ onOpeningCheckpoint(generation, callId, atMs, index, phoneNumber, contactName) }, atMs)
                }
                scheduleOpeningForegroundPoll(generation, callId, STRICT_FULL_SCREEN_FOREGROUND_POLL_MS, anotherAppReadings = 0)
            }

            private fun isOpeningSession(generation: Long, callId: String): Boolean {
                val session = openingSession ?: return false
                return session.generation == generation && session.callId == callId
            }

            private fun ringingCallIs(callId: String): Boolean = ringingCall()?.let { stableCallId(it) == callId } == true

            private fun onOpeningCheckpoint(generation: Long, callId: String, atMs: Long, index: Int, phoneNumber: String, contactName: String) {
                if (!isOpeningSession(generation, callId)) return
                val session = openingSession ?: return
                // Up = a call screen of THIS call's session is started (an old call's screen does not count).
                when (strictFullScreenStep(ringingCallIs(callId), isCallScreenStartedForCurrentCall(), atMs)) {
                    StrictFullScreenStep.STOP -> openingSession = null
                    StrictFullScreenStep.CONFIRMED -> {
                        // Up (its onResume confirmation may have raced): it is the single answering surface.
                        openingSession = null
                        quietIncomingCallId = callId
                        Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=confirmed callId=$callId afterMs=$atMs generation=$generation")
                    }
                    StrictFullScreenStep.RETRY -> {
                        if (displayWentOffDuringOpening(lastScreenOffAtElapsedMs, session.startedAtElapsed)) {
                            silenceOpening(callId, "display_turned_off_after_${atMs}ms")
                            return
                        }
                        // Another app in front is decided by the opening poll (two clear readings), not by one reading here.
                        Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=open attempt=${index + 2} callId=$callId afterMs=$atMs generation=$generation reason=call_screen_not_up_yet")
                        launchCallUI(
                            reason = "incoming_strict_full_screen_retry",
                            showDialpad = false,
                            rawNumber = phoneNumber,
                            initialStateHint = "RINGING",
                            initialNameHint = contactName,
                            isConferenceHint = false
                        )
                    }
                    StrictFullScreenStep.FALL_BACK -> {
                        if (!isDisplayInteractive() || displayWentOffDuringOpening(lastScreenOffAtElapsedMs, session.startedAtElapsed)) {
                            // Display off: no banner nobody sees, and no banner-only mark - waking the phone decides again.
                            silenceOpening(callId, "display_off_at_deadline")
                            return
                        }
                        val decision = runCatching { resolveIncomingCallNotificationDecision() }.getOrNull()
                        Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=fallback_to_banner callId=$callId afterMs=$atMs generation=$generation reason=call_screen_not_up")
                        switchRingingCallToBanner(
                            callId,
                            "call_screen_not_up_after_${atMs}ms",
                            anotherAppInFront = decision != null && isAnotherAppReading(decision.policy.reason)
                        )
                    }
                }
            }

            /**
             * While the call screen opens: once another app is clearly in front (ANOTHER_APP_READINGS_TO_SWITCH readings in a
             * row), the call goes to the banner (+ bubble) - never a full screen over that app. Looks back only a short
             * while in the usage events, so polling stays cheap.
             */
            private fun scheduleOpeningForegroundPoll(generation: Long, callId: String, delayMs: Long, anotherAppReadings: Int) {
                bgHandler.postDelayed({
                    if (!isOpeningSession(generation, callId)) return@postDelayed
                    if (!ringingCallIs(callId)) {
                        openingSession = null
                        return@postDelayed
                    }
                    if (isCallScreenStartedForCurrentCall()) return@postDelayed
                    val decision = runCatching {
                        resolveIncomingCallNotificationDecision(foregroundLookbackMs = OPENING_FOREGROUND_LOOKBACK_MS)
                    }.getOrNull()
                    val readings = if (decision != null && isAnotherAppReading(decision.policy.reason)) anotherAppReadings + 1 else 0
                    if (readings >= ANOTHER_APP_READINGS_TO_SWITCH) {
                        switchRingingCallToBanner(callId, "foreground_${decision?.policy?.reason}", anotherAppInFront = true)
                        return@postDelayed
                    }
                    scheduleOpeningForegroundPoll(generation, callId, STRICT_FULL_SCREEN_FOREGROUND_POLL_MS, readings)
                }, delayMs)
            }

            /** Records what the last incoming post did, for shouldRealertIncomingBanner. */
            private fun noteIncomingPosted(ringingId: String?, surface: IncomingSurface, realert: Boolean) {
                when {
                    surface == IncomingSurface.FULL_SCREEN -> bannerAlertedCallId = null
                    realert -> bannerAlertedCallId = ringingId
                }
            }

            /**
             * The BANNER surface must end up as the high-priority Answer/Decline notification. Android can drop a burst of
             * rapid updates of one notification (several parts of the app re-post it when the call screen is left), so
             * the quiet version, or the ongoing call's notification during call waiting, could stay. Shortly after a
             * banner post, if the same call still rings off the call screen and the posted notification is not the
             * high-priority incoming one, post it again so that it pops.
             */
            private fun verifyIncomingBannerSoon(ringingId: String?, source: String) {
                if (ringingId == null) return
                bgHandler.postDelayed({
                    val ringing = ringingCall() ?: return@postDelayed
                    if (stableCallId(ringing) != ringingId) return@postDelayed
                    if (incomingModeFor(ringingId) != IncomingMode.BANNER) return@postDelayed
                    val active = runCatching {
                        getSystemService(NotificationManager::class.java)?.activeNotifications
                            ?.firstOrNull { it.id == Constants.NOTIFICATION_ID_ONGOING_CALL }
                    }.getOrNull()
                    if (active?.notification?.channelId == incomingCallChannelId) return@postDelayed
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "incoming_banner action=repost source=$source callId=$ringingId reason=banner_not_posted activeChannel=${active?.notification?.channelId}"
                    )
                    bannerAlertedCallId = null
                    postIncomingBanner(ringing, "verify:$source")
                }, 700L)
            }

            /** Posts the BANNER-surface Answer/Decline for [ringing] (high priority, re-alerting once per transition). */
            private fun postIncomingBanner(ringing: Call, source: String) {
                val ringingId = stableCallId(ringing)
                val state = runCatching { getCurrentCallStateFromSync() }.getOrNull()?.takeIf { it.primaryState == "RINGING" }
                val number = state?.primaryNumber ?: ringing.details?.handle?.schemeSpecificPart.orEmpty()
                // During call waiting the primary is the active call: name the waiting (ringing) call itself.
                val name = state?.primaryName
                    ?: runCatching { resolveCallIdentity(ringing, "incoming_banner").second }.getOrNull()?.ifBlank { null }
                    ?: number
                val realert = shouldRealertIncomingBanner(ringingId, IncomingSurface.BANNER, bannerAlertedCallId, isDisplayInteractive())
                val notification = buildIncomingCallNotification(
                    phoneNumber = number,
                    contactName = name,
                    quiet = false,
                    attachFullScreen = false,
                    realert = realert
                )
                runCatching {
                    getSystemService(NotificationManager::class.java)?.notify(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                }
                noteIncomingPosted(ringingId, IncomingSurface.BANNER, realert)
                Log.w(P2P_FORENSIC_TAG, "incoming_banner action=post surface=BANNER source=$source realert=$realert callId=$ringingId")
            }

            /**
             * The incoming-call CallStyle notification (Answer / Decline).
             *
             * [quiet]: the full-screen call screen is already showing this ringing call. Post it on the
             * non-heads-up channel and without a full-screen intent, so Android retracts the banner and the call
             * screen is the single answering surface. Answer/Decline stay in the shade and it is still the
             * foreground-service notification.
             *
             * [realert]: the call screen has just gone away while the call still rings. Let this one update alert
             * again so the banner comes back (setOnlyAlertOnce would otherwise keep it hidden).
             */
            private fun buildIncomingCallNotification(
                phoneNumber: String,
                contactName: String,
                quiet: Boolean,
                attachFullScreen: Boolean,
                realert: Boolean
            ): android.app.Notification {
                // ROOT CAUSE #3, #4, #15 FIX: Enhanced FullScreenIntent with OEM bypass
                val fullScreenIntent = Intent(this, CallActivity::class.java).apply {
                    action = CALL_UI_ACTION_WAKE
                    attachCallUiHint(phoneNumber, "RINGING", contactName, false)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                        Intent.FLAG_FROM_BACKGROUND
                    )
                }
                val fullScreenPendingIntent = PendingIntent.getActivity(this, 0, fullScreenIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                // The full-screen intent is an automatic start (Android opens it): tagged so that a late one for a call that
                // has gone to the banner is sent back. Its own request code keeps it apart from the user's tap (content).
                val automaticFullScreenIntent = Intent(fullScreenIntent).apply {
                    putExtra("WAKE_REASON", "incoming_strict_full_screen_fsi")
                }
                val automaticFullScreenPendingIntent = PendingIntent.getActivity(
                    this, 1, automaticFullScreenIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                // 2. Button Intents
                val answerIntent = Intent(this, NotificationRepostReceiver::class.java).apply {
                    action = Constants.ACTION_ANSWER_CALL
                    putExtra(OPEN_UI_AFTER_ANSWER_EXTRA, false)
                    attachCallUiHint(phoneNumber, "ACTIVE", contactName, false)
                }
                val answerPendingIntent = PendingIntent.getBroadcast(this, 10, answerIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val rejectIntent = Intent(this, NotificationRepostReceiver::class.java).apply { action = Constants.ACTION_REJECT_CALL }
                val rejectPendingIntent = PendingIntent.getBroadcast(this, 11, rejectIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val displayText = if (contactName == "Unknown") phoneNumber else contactName
                val person = buildCallStylePerson(displayText)
                val style = NotificationCompat.CallStyle.forIncomingCall(
                    person,
                    rejectPendingIntent,
                    answerPendingIntent
                )

                val builder = NotificationCompat.Builder(this, if (quiet) incomingQuietChannelId else incomingCallChannelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle("Incoming Call")
                    .setContentText(displayText)
                    .setPriority(if (quiet) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(fullScreenPendingIntent)
                    .setStyle(style)
                    .setOngoing(true)
                    .setAutoCancel(false)
                    // CRITICAL FIX: Stops repeated floating every 3 seconds. Lifted only for the single update that
                    // brings the banner back after the call screen went away.
                    .setOnlyAlertOnce(!realert)

                if (attachFullScreen && !quiet) {
                    builder.setFullScreenIntent(automaticFullScreenPendingIntent, true)
                }
                return builder.build().applyLockedForegroundFlags()
            }

            /** The incoming call that is ringing: STATE_RINGING, or an incoming call Telecom still reports as NEW. */
            private fun ringingCall(): Call? {
                val live = getLiveCalls()
                return live.firstOrNull { it.state == Call.STATE_RINGING }
                    ?: live.firstOrNull { it.state == Call.STATE_NEW && isIncomingDirection(it) }
            }

            private fun isIncomingDirection(call: Call): Boolean =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    call.details?.callDirection == Call.Details.DIRECTION_INCOMING

            /** NotificationManager.canUseFullScreenIntent (Android 14+); a full-screen intent is always usable before. */
            private fun canUseFullScreenIntentNow(): Boolean =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    runCatching { getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() }.getOrNull() ?: true
                } else {
                    true
                }

            /** The display is on and not locked: the user moved on themselves (not the power key). */
            private fun userNavigatedAway(): Boolean {
                val locked = runCatching {
                    (getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true
                }.getOrDefault(false)
                return isDisplayInteractive() && !locked
            }

            /**
             * CallActivity has resumed, i.e. it is actually on screen. If it shows a ringing call, it is that call's single
             * answering surface: the notification is posted quietly (any banner retracted). Returns false when this screen
             * must step back instead: it was opened by one of the app's own automatic starts for a call that has meanwhile
             * gone to the banner for good (a late start request, or the user went to another app) - it would cover the
             * banner, i.e. "banner, then full screen". A screen the user opened (banner, bubble, Recents) is always kept.
             */
            fun onCallScreenShown(source: String, launchReason: String? = null): Boolean {
                val ringing = ringingCall() ?: return true
                val callId = stableCallId(ringing)
                val bannerOnly = isBannerOnly(bannerOnlyMark, callId, screenOnEpoch)
                if (shouldRejectLateCallScreen(launchReason, bannerOnly, userOpenedCallScreenCallId == callId)) {
                    Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=late_call_screen_sent_back callId=$callId source=$source launchReason=$launchReason")
                    return false
                }
                // Opened by the user from the banner / bubble: theirs - a late automatic start must never push it back.
                if (bannerOnly && !isAutomaticFullScreenStart(launchReason)) userOpenedCallScreenCallId = callId
                val state = runCatching { getCurrentCallStateFromSync() }.getOrNull() ?: return true
                // The call screen shows the primary call. During call waiting that can be the active call; the
                // waiting call then keeps its banner.
                if (!state.isInCall || state.primaryState != "RINGING") return true
                quietIncomingCallId = callId
                if (openingSession?.callId == callId) {
                    openingSession = null
                    Log.w(P2P_FORENSIC_TAG, "incoming_fullscreen_strict action=confirmed callId=$callId source=$source")
                }
                val notification = buildIncomingCallNotification(
                    phoneNumber = state.primaryNumber,
                    contactName = state.primaryName,
                    quiet = true,
                    attachFullScreen = false,
                    realert = false
                )
                runCatching {
                    getSystemService(NotificationManager::class.java)?.notify(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                }
                // Quiet now: when this call becomes the banner again (bubble overlay / another app), it must pop again.
                noteIncomingPosted(callId, IncomingSurface.FULL_SCREEN, realert = false)
                Log.w(P2P_FORENSIC_TAG, "incoming_banner action=retract source=$source callId=$callId reason=call_screen_visible")
                return true
            }

            /**
             * CallActivity stopped.
             * - Another call-screen instance is still started (an old one stopping after a new one started): nothing.
             * - Display off (power key): stays quiet - re-alerting would fight the user silencing the call; the call
             *   screen is back over the lock screen when the display comes on.
             * - The user moved on (Home, another app, Back; unlocked): the call goes to the banner for good, posted in
             *   full, so the user keeps an answering surface and no full screen re-opens over what they went to.
             * - Screen on but locked: the full screen is opened again quietly (lock screen keeps the full screen).
             */
            fun onCallScreenHidden(source: String, callScreenSessionId: String = "") {
                // An old call's screen stopping, or another instance of this call's screen is still up: not the user leaving.
                if (callScreenSessionId.isNotBlank() && callScreenSessionId != callUiSessionId) return
                if (isCallScreenStartedForCurrentCall()) return
                val retractedId = quietIncomingCallId ?: return
                val ringing = ringingCall()
                if (ringing == null || stableCallId(ringing) != retractedId) {
                    quietIncomingCallId = null
                    return
                }
                if (!shouldRestoreIncomingBanner(retractedId, stableCallId(ringing), isDisplayInteractive())) {
                    Log.w(P2P_FORENSIC_TAG, "incoming_banner action=keep_quiet source=$source callId=$retractedId reason=screen_off")
                    return
                }
                quietIncomingCallId = null
                if (!userNavigatedAway()) {
                    Log.w(P2P_FORENSIC_TAG, "incoming_banner action=reopen_full_screen source=$source callId=$retractedId reason=locked")
                    startNotificationRepost(forceRefresh = true)
                    return
                }
                markBannerOnly(retractedId, "user_left_call_screen:$source")
                postIncomingBanner(ringing, "restore:$source")
                verifyIncomingBannerSoon(retractedId, "restore:$source")
                Log.w(P2P_FORENSIC_TAG, "incoming_banner action=restore source=$source callId=$retractedId")
            }

            private fun buildUnifiedOngoingCallNotification(
                phoneNumber: String,
                contactName: String,
                isConf: Boolean,
                callState: String = "ACTIVE",
                popAsBanner: Boolean = false
            ): android.app.Notification {
                val intent = Intent(this, CallActivity::class.java).apply {
                    action = CALL_UI_ACTION_WAKE
                    putExtra("WAKE_REASON", "ongoing_notification_$callState")
                    attachCallUiHint(phoneNumber, callState, contactName, isConf)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val pendingIntent = PendingIntent.getActivity(this, 2002, intent, flags)

                val title = when {
                    isConf -> "Conference Call"
                    callState == "HOLDING" -> "On Hold"
                    contactName == "Unknown" -> "Ongoing Call"
                    else -> contactName
                }
                val text = when {
                    isConf -> "Tap to return to conference"
                    callState == "HOLDING" -> if (contactName == "Unknown") "On hold: $phoneNumber" else "On hold: $contactName"
                    contactName == "Unknown" -> "Tap to return: $phoneNumber"
                    else -> phoneNumber
                }

                val displayName = when {
                    isConf -> "Conference Call"
                    contactName == "Unknown" -> phoneNumber
                    else -> contactName
                }
                val channelId = if (popAsBanner) answeredBannerChannelId else ongoingCallChannelId
                val builder = NotificationCompat.Builder(this, channelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(pendingIntent)
                    .setOngoing(true)
                    .setSilent(!popAsBanner)
                    .setOnlyAlertOnce(!popAsBanner)
                    .setAutoCancel(false)
                    .applyOngoingCallExtras(phoneNumber, callState)

                // While an outgoing call is still dialing, a background startActivity (guaranteeUiDisplay) is
                // blocked on some OEMs (e.g. ColorOS), so the call connects with no call screen. A full-screen
                // intent on the dialing notification lets the system bring the call screen up the same way an
                // incoming call does. Only while DIALING and only when the screen is not already showing, so it
                // never yanks the user back during an active call.
                if (callState == "DIALING" && !CallBubbleOverlay.isCallActivityVisible) {
                    builder.setFullScreenIntent(pendingIntent, true)
                }

                val muteIntent = Intent(this, NotificationRepostReceiver::class.java).apply {
                    action = Constants.ACTION_MUTE_CALL
                }
                val mutePendingIntent = PendingIntent.getBroadcast(this, 103, muteIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val speakerIntent = Intent(this, NotificationRepostReceiver::class.java).apply {
                    action = Constants.ACTION_SPEAKER_CALL
                }
                val speakerPendingIntent = PendingIntent.getBroadcast(this, 104, speakerIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val syncState = runCatching { getCurrentCallStateFromSync() }.getOrNull()
                val muteLabel = if (syncState?.isMuted == true) "Unmute" else "Mute"
                val speakerLabel = if (syncState?.isSpeakerOn == true) "Earpiece" else "Speaker"

                // The user 2026-12-10 ("both same type"): the notification shade and the lock screen show the same row
                // (res/layout/notification_call_lock_row.xml): name, timer, Mute, Speaker and Hang up. Android shows no
                // row of the app's own on a CallStyle notification, so this one has no CallStyle. The lock screen shows
                // the public version while the phone hides notification content there (8.10.30 had removed it, which
                // took the buttons off the lock screen), so it carries the same row.
                // While the PC link runs, this and the PC notification are one group (LinkService.followCallGroup).
                val withPc = LinkState.running
                if (withPc) builder.setGroup(LinkService.CALL_GROUP)
                val notification = builder.build()
                fun callRow(timerFormat: String?) = android.widget.RemoteViews(packageName, R.layout.notification_call_lock_row).apply {
                    setTextViewText(R.id.call_lock_name, displayName)
                    setChronometer(R.id.call_lock_timer, SystemClock.elapsedRealtime() - (System.currentTimeMillis() - notification.`when`), timerFormat, true)
                    setImageViewResource(R.id.call_lock_mute, if (syncState?.isMuted == true) R.drawable.ic_mic_off_white else R.drawable.ic_mute_white)
                    setContentDescription(R.id.call_lock_mute, muteLabel)
                    setContentDescription(R.id.call_lock_speaker, speakerLabel)
                    // Muted or on speaker: that button's icon turns the call-timer green.
                    val timerGreen = android.graphics.Color.parseColor("#7CE38B")
                    if (syncState?.isMuted == true) setInt(R.id.call_lock_mute, "setColorFilter", timerGreen)
                    if (syncState?.isSpeakerOn == true) setInt(R.id.call_lock_speaker, "setColorFilter", timerGreen)
                    setOnClickPendingIntent(R.id.call_lock_mute, mutePendingIntent)
                    setOnClickPendingIntent(R.id.call_lock_speaker, speakerPendingIntent)
                    setOnClickPendingIntent(R.id.call_lock_hang_up, buildDisconnectPendingIntent())
                }
                val row = callRow(null)
                // The group's summary. A locked phone that hides content shows the group as the summary's copy only,
                // so that copy is the call row with the PC line after the timer: "00:10 · Waiting for your PC".
                callGroupSummary = if (!withPc) null else NotificationCompat.Builder(this, ongoingCallChannelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle(title)
                    .setContentText(LinkState.statusText())
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(pendingIntent)
                    .setOngoing(true)
                    .setSilent(true)
                    .setGroup(LinkService.CALL_GROUP)
                    .setGroupSummary(true)
                    .setPublicVersion(
                        NotificationCompat.Builder(this, ongoingCallChannelId)
                            .setSmallIcon(R.drawable.ic_stat_call)
                            .setCategory(NotificationCompat.CATEGORY_CALL)
                            .setContentIntent(pendingIntent)
                            .setCustomContentView(callRow("%s · " + LinkState.statusText().replace("%", "%%")))
                            .build()
                    )
                    .build()
                val lockScreenVersion = NotificationCompat.Builder(this, channelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setContentIntent(pendingIntent)
                    .setCustomContentView(row)
                    .build()
                return android.app.Notification.Builder.recoverBuilder(this, notification)
                    .setCustomContentView(row)
                    .setPublicVersion(lockScreenVersion)
                    .build()
                    .applyLockedForegroundFlags()
            }

            private fun buildImmediateCallNotification(phoneNumber: String, contactName: String, isConf: Boolean, callState: String = "ACTIVE"): android.app.Notification {
                return buildUnifiedOngoingCallNotification(phoneNumber, contactName, isConf, callState, popAsBanner = false)
            }

            private fun showOngoingCallNotification(phoneNumber: String, contactName: String, isConf: Boolean, callState: String = "ACTIVE") {
                stopIncomingRingtone("showOngoingCallNotification", resetCurrentCall = true)
                val popAsBanner = answeredFromBannerPopPending && callState == "ACTIVE"
                if (popAsBanner) answeredFromBannerPopPending = false

                val notification = buildUnifiedOngoingCallNotification(phoneNumber, contactName, isConf, callState, popAsBanner = popAsBanner)

                try {
                    startCallForeground(notification)
                } catch (e: Exception) {
                    UltraForensicLogger.deepest("Failed to start foreground service: ${e.message}")
                    getSystemService(NotificationManager::class.java).notify(Constants.NOTIFICATION_ID_ONGOING_CALL, notification)
                }
            }

            private fun showMissedCallNotification(phoneNumber: String, contactName: String) {
                stopIncomingRingtone("showMissedCallNotification", resetCurrentCall = true)
                // CRITICAL FIX: Target MainActivity instead of CallActivity
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = "OPEN_RECENTS"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pendingIntent = PendingIntent.getActivity(this, 3, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val title = "Missed Call"
                val text = if (contactName == "Unknown") phoneNumber else contactName

                val notification = NotificationCompat.Builder(this, incomingCallChannelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true)
                    .build()

                try {
                    getSystemService(NotificationManager::class.java).notify(Constants.NOTIFICATION_ID_MISSED_CALL, notification)
                } catch (e: Exception) {
                    Log.e("MyInCallService", "Failed to show missed call notification: ${e.message}")
                }
            }

            private fun clearAllNotifications() {
                lastNotificationStateKey = null
                stopIncomingRingtone("clearAllNotifications", resetCurrentCall = true)
                try {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.cancel(Constants.NOTIFICATION_ID_INCOMING_CALL)
                    nm.cancel(Constants.NOTIFICATION_ID_ONGOING_CALL)
                    nm.cancel(Constants.NOTIFICATION_ID_MISSED_CALL)
                } catch (_: Exception) {}
            }

            private fun Notification.applyLockedForegroundFlags(): Notification {
                flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
                return this
            }

            private fun Intent.attachCallUiHint(rawNumber: String, stateHint: String, contactNameHint: String, isConferenceHint: Boolean): Intent {
                putExtra(CALL_UI_EXTRA_PHONE_NUMBER_HINT, rawNumber)
                putExtra(CALL_UI_EXTRA_STATE_HINT, stateHint)
                putExtra(CALL_UI_EXTRA_CONTACT_NAME_HINT, contactNameHint)
                putExtra(CALL_UI_EXTRA_SIM_LABEL, lastCallUiSnapshot?.simLabel.orEmpty())
                putExtra(CALL_UI_EXTRA_SESSION_ID, callUiSessionId)
                putExtra(CALL_UI_EXTRA_IS_CONFERENCE_HINT, isConferenceHint)
                val isVideo = lastCallUiSnapshot?.isVideoCall == true ||
                    (getLiveCalls().firstOrNull()?.details?.videoState?.let { VideoProfile.isVideo(it) } == true)
                putExtra("EXTRA_IS_VIDEO_CALL", isVideo)
                return this
            }

            private fun stateToUiStateHint(state: Int): String {
                return when (state) {
                    Call.STATE_RINGING -> "RINGING"
                    Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> "DIALING"
                    Call.STATE_ACTIVE -> "ACTIVE"
                    Call.STATE_HOLDING -> "HOLDING"
                    else -> "IDLE"
                }
            }

            private fun launchCallUI(
                reason: String,
                showDialpad: Boolean = false,
                rawNumber: String = "",
                initialStateHint: String = "",
                initialNameHint: String = "",
                isConferenceHint: Boolean = false
            ) {
                val activeCalls = getLiveCalls().filter { it.state != Call.STATE_DISCONNECTED && it.state != Call.STATE_DISCONNECTING }
                if (activeCalls.isEmpty()) {
                    Log.w(P2P_FORENSIC_TAG, "ui_launch_request blocked reason=$reason (zero active connected calls)")
                    return
                }
                val numberSnapshot = buildP2PNumberSnapshot(rawNumber)
                val now = System.currentTimeMillis()
                val launchKey = "${numberSnapshot.normalized.ifBlank { rawNumber }}|$showDialpad"
                val isExplicitAction = reason.contains("tap") || reason.contains("answer") || reason.contains("wake") || reason.contains("user") || reason.contains("incoming") || reason.contains("bubble")
                val suppressed = !isExplicitAction && launchKey.isNotBlank() && launchKey == lastUiLaunchKey && (now - lastUiLaunchAt) < 1500L
                val directBootPhase = isDirectBootPhase()
                Log.w(
                    P2P_FORENSIC_TAG,
                    "ui_launch_request reason=$reason raw=${maskP2PNumberForLog(rawNumber)} normalized=${maskP2PNumberForLog(numberSnapshot.normalized)} last10=${maskP2PNumberForLog(numberSnapshot.last10)} stateHint=$initialStateHint nameHint=${maskP2PDisplayValueForLog(initialNameHint)} showDialpad=$showDialpad isConference=$isConferenceHint directBootPhase=$directBootPhase suppressed=$suppressed"
                )
                if (suppressed) {
                    return
                }
                lastUiLaunchAt = now
                lastUiLaunchKey = launchKey

                // ROOT CAUSE #3, #7, #15: Enhanced UI launch with OEM bypass
                val intent = Intent(this, CallActivity::class.java).apply {
                    action = CALL_UI_ACTION_WAKE
                    putExtra("WAKE_REASON", reason)
                    attachCallUiHint(rawNumber, initialStateHint, initialNameHint, isConferenceHint)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION
                    )
                }

                // ROOT CAUSE #15: Use comprehensive UI guarantee
                InCallServiceEnhancements.guaranteeUiDisplay(this, intent)
                
                Log.w(P2P_FORENSIC_TAG, "ui_launch_activity reason=$reason result=comprehensive_guarantee_applied")
            }

            private fun getContactName(phoneNumber: String): String {
                val numberSnapshot = buildP2PNumberSnapshot(phoneNumber)
                val lookupSources = mutableListOf<String>()
                Log.w(
                    P2P_FORENSIC_TAG,
                    "lookup_started flow=MyInCallService raw=${maskP2PNumberForLog(phoneNumber)} normalized=${maskP2PNumberForLog(numberSnapshot.normalized)} last10=${maskP2PNumberForLog(numberSnapshot.last10)}"
                )
                val cleanNum = phoneNumber.filter { it.isDigit() }
                if (cleanNum == "198") {
                    try {
                        val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                        val rawName = telephonyManager.networkOperatorName ?: ""
                        val cleanName = when {
                            rawName.contains("jio", ignoreCase = true) -> "Jio"
                            rawName.contains("airtel", ignoreCase = true) -> "Airtel"
                            rawName.contains("vi", ignoreCase = true) || rawName.contains("vodafone", ignoreCase = true) || rawName.contains("idea", ignoreCase = true) -> "Vi"
                            rawName.contains("bsnl", ignoreCase = true) -> "BSNL"
                            else -> rawName.replace(Regex("(?i)4g|5g|lte|ind|\\s+"), "").trim()
                        }
                        return if (cleanName.isNotEmpty()) "$cleanName Customer Care" else "Customer Care"
                    } catch (_: Exception) {
                        return "Customer Care"
                    }
                }
                if (cleanNum == "1915") {
                    return "National Consumer Helpline"
                }
                if (cleanNum.contains("1800114000")) {
                    return "National Consumer Helpline"
                }
                if (cleanNum.contains("18001036286")) {
                    return "Xiaomi Customer Care"
                }
                if (cleanNum.contains("18001234")) {
                    return "SBI Customer Care"
                }
                if (cleanNum.contains("18002100")) {
                    return "SBI Customer Care"
                }
                if (cleanNum.contains("1800112211")) {
                    return "SBI Customer Care"
                }
                if (cleanNum.contains("18004253800")) {
                    return "SBI Customer Care"
                }
                if (cleanNum.contains("1800111109")) {
                    return "SBI Customer Care"
                }
                if (cleanNum.contains("9449112211")) {
                    return "SBI Customer Care"
                }
                if (cleanNum.contains("18001600")) {
                    return "HDFC Customer Care"
                }
                if (cleanNum.contains("18002600")) {
                    return "HDFC Customer Care"
                }
                if (cleanNum.contains("18001080")) {
                    return "ICICI Customer Care"
                }
                if (cleanNum.contains("18002095577")) {
                    return "Axis Customer Care"
                }
                if (cleanNum.contains("18001035577")) {
                    return "Axis Customer Care"
                }
                if (cleanNum.contains("18604195555")) {
                    return "Axis Customer Care"
                }
                if (cleanNum.contains("18605005555")) {
                    return "Axis Customer Care"
                }
                if (cleanNum.contains("18005700")) {
                    return "Bank of Baroda Customer Care"
                }
                if (cleanNum.contains("18001027788")) {
                    return "Bank of Baroda Customer Care"
                }
                if (cleanNum.contains("1800222244")) {
                    return "Union Bank Customer Care"
                }
                if (cleanNum.contains("18002082244")) {
                    return "Union Bank Customer Care"
                }
                if (cleanNum.contains("18004251515")) {
                    return "Union Bank Customer Care"
                }
                if (cleanNum.contains("18004253555")) {
                    return "Union Bank Customer Care"
                }
                if (cleanNum.contains("18004252407")) {
                    return "Union Bank Customer Care"
                }
                if (cleanNum.contains("18004250000")) {
                    return "Indian Bank Customer Care"
                }
                if (cleanNum.contains("18602677777")) {
                    return "IndusInd Customer Care"
                }
                if (cleanNum.contains("18002660447")) {
                    return "IndusInd Customer Care"
                }
                if (cleanNum.contains("18002660616")) {
                    return "IndusInd Customer Care"
                }
                if (cleanNum.contains("18001023333")) {
                    return "IndusInd Customer Care"
                }
                if (cleanNum.contains("18002673456")) {
                    return "HSBC Customer Care"
                }
                if (cleanNum.contains("18001212208")) {
                    return "HSBC Customer Care"
                }
                if (cleanNum.contains("1800221911")) {
                    return "Central Bank Customer Care"
                }

                var isUnlocked = true
                try {
                    val userManager = getSystemService(Context.USER_SERVICE) as UserManager
                    isUnlocked = userManager.isUserUnlocked
                } catch (_: Exception) {}

                val hasReadContacts = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                if (isUnlocked && hasReadContacts) {
                    var foundName: String? = null
                    lookupSources.add("contacts_provider")
                    try {
                        val uri = Uri.withAppendedPath(
                            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                            Uri.encode(phoneNumber)
                        )
                        contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) foundName = cursor.getString(0)
                        }
                    } catch (_: Exception) {}
                    if (!foundName.isNullOrBlank()) {
                        Log.w(
                            P2P_FORENSIC_TAG,
                            "lookup_final flow=MyInCallService raw=${maskP2PNumberForLog(phoneNumber)} normalized=${maskP2PNumberForLog(numberSnapshot.normalized)} sources=$lookupSources finalSource=contacts_provider finalName=${maskP2PDisplayValueForLog(foundName.orEmpty())}"
                        )
                        return foundName!!
                    }
                } else if (!hasReadContacts) {
                    Log.w(
                        P2P_FORENSIC_TAG,
                        "lookup_contacts_skip flow=MyInCallService raw=${maskP2PNumberForLog(phoneNumber)} reason=missing_READ_CONTACTS"
                    )
                }

                lookupSources.add("p2p_cache")
                Log.w("P2P_FORENSIC", "Checking unverified remote caller ID for ${maskPhoneNumber(phoneNumber)}")
                val p2pName = DirectBootCallManager.getDpsContactName(this, phoneNumber)
                // A work/email directory or Google Maps name found during this call (lookUpUnsavedCaller).
                val unsavedName = UnsavedCallerNames.nameFor(phoneNumber)
                val finalName = if (p2pName != "Unknown" && p2pName.isNotEmpty()) {
                    p2pName
                } else {
                    unsavedName ?: "Unknown"
                }
                val finalSource = when {
                    p2pName != "Unknown" && p2pName.isNotEmpty() -> "p2p_cache"
                    unsavedName != null -> "unsaved_lookup"
                    else -> "unknown"
                }
                Log.w(
                    P2P_FORENSIC_TAG,
                    "lookup_final flow=MyInCallService raw=${maskP2PNumberForLog(phoneNumber)} normalized=${maskP2PNumberForLog(numberSnapshot.normalized)} sources=$lookupSources finalSource=$finalSource finalName=${maskP2PDisplayValueForLog(finalName)}"
                )
                return finalName
            }

            private fun getContactPhotoUri(phoneNumber: String): String? {
                var isUnlocked = true
                try {
                    val userManager = getSystemService(Context.USER_SERVICE) as UserManager
                    isUnlocked = userManager.isUserUnlocked
                } catch (_: Exception) {}
                val hasReadContacts = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
                if (!isUnlocked || !hasReadContacts) return null
                return try {
                    val uri = Uri.withAppendedPath(
                        ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                        Uri.encode(phoneNumber)
                    )
                    contentResolver.query(
                        uri,
                        arrayOf(
                            ContactsContract.PhoneLookup.PHOTO_URI,
                            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
                        ),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val fullPhotoUri = cursor.getString(0)
                            val thumbnailPhotoUri = cursor.getString(1)
                            fullPhotoUri?.takeIf { it.isNotBlank() }
                                ?: thumbnailPhotoUri?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    }
                } catch (_: Exception) {
                    null
                }
            }

            private fun showCustomMissedCallNotification(phoneNumber: String) {
                stopIncomingRingtone("showCustomMissedCallNotification", resetCurrentCall = true)
                val nm = getSystemService(NotificationManager::class.java)
                
                // CRITICAL FIX: Target MainActivity instead of CallActivity
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = "OPEN_RECENTS"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pendingIntent = PendingIntent.getActivity(this, phoneNumber.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                val contactName = getContactName(phoneNumber) // Uses your existing getContactName function
                val displayText = if (contactName == "Unknown" || contactName == phoneNumber) phoneNumber else "$contactName ($phoneNumber)"

                val builder = NotificationCompat.Builder(this, incomingCallChannelId)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle("Missed Call")
                    .setContentText(displayText)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true)

                nm.notify("missed_call_${phoneNumber.hashCode()}", phoneNumber.hashCode(), builder.build())
            }

            }

/**
 * Whether onDestroy restarts the call service. Only a service that still holds a call of its own restarts: when Telecom
 * has given the call to another call screen it no longer binds this one, and a restart only looped (audit F-CALL-3).
 */
internal fun shouldRestartInCallServiceOnDestroy(terminationRequested: Boolean, ownLiveCalls: Int): Boolean =
    !terminationRequested && ownLiveCalls > 0

/** A call that just ended, as the app itself saw it: [startedAtMs] is Telecom's creation time, as in Android's call log. */
internal data class EndedCall(
    val number: String,
    val startedAtMs: Long,
    val callType: CallType,
    val durationSec: Long,
    val accountId: String?,
    val accountComponent: String?,
    val endedAtMs: Long
)

/**
 * Calls that just ended, shown in Recents from the app's own data until Android's call log has them (the user's idea,
 * 2026-12-02). Android adds its row a moment after the call, and Recents used to wait for it. Android's row always
 * takes over; the app's own copy is only there while Android does not have the call yet, so nothing is shown twice.
 */
internal object JustEndedCalls {
    // Android normally logs a call within seconds; a call it never logs is not shown for longer than this.
    private const val KEEP_MS = 2 * 60_000L
    private val calls = mutableListOf<EndedCall>()

    fun add(call: EndedCall) = synchronized(calls) {
        calls.removeAll { it.number == call.number && it.startedAtMs == call.startedAtMs }
        calls.add(call)
    }

    /** The ended calls Android's call log does not show yet. The ones it shows ([isLogged]), or older ones, are dropped. */
    fun notLoggedYet(nowMs: Long, isLogged: (EndedCall) -> Boolean): List<EndedCall> = synchronized(calls) {
        calls.removeAll { isLogged(it) || nowMs - it.endedAtMs >= KEEP_MS }
        calls.toList()
    }

    fun clearForTest() = synchronized(calls) { calls.clear() }
}

/** The type Android will log for the call, or null when its direction is not known. Declined counts as missed. */
internal fun endedCallType(direction: String, connected: Boolean): CallType? = when (direction) {
    "OUTGOING" -> CallType.OUTGOING
    "INCOMING" -> if (connected) CallType.INCOMING else CallType.MISSED
    else -> null
}

/** True when a call-log row that started at [loggedStartMs] is the call that started at [startedAtMs]. */
internal fun isSameCallStart(startedAtMs: Long, loggedStartMs: Long): Boolean = abs(loggedStartMs - startedAtMs) <= 10_000L

// What happened on a call and why (the user's request 2026-12-03: not just "Didn't connect" or "Missed call", but why,
// when and in which situation). Android's call log keeps only the type and the talk time; Telecom tells the app the
// disconnect cause while the call ends, so the app records it here and Recents shows it.

/** One ended call as the app saw it. [connectedAtMs] is 0 when it was never answered. [causeCode] is Telecom's DisconnectCause code. */
internal data class CallOutcomeRecord(
    val number: String,
    val startedAtMs: Long,
    val outgoing: Boolean,
    val connectedAtMs: Long,
    val endedAtMs: Long,
    val causeCode: Int,
    val causeLabel: String = "",
    val causeDescription: String = "",
    val causeReason: String = ""
)

/** [short] for the Recents row, [detail] for the person's call history. */
internal data class CallOutcomeText(val short: String, val detail: String)

// Telecom's android.telecom.DisconnectCause codes (kept as numbers so this file can be tested on the JVM).
private const val CAUSE_ERROR = 1
private const val CAUSE_LOCAL = 2
private const val CAUSE_REMOTE = 3
private const val CAUSE_CANCELED = 4
private const val CAUSE_MISSED = 5
private const val CAUSE_REJECTED = 6
private const val CAUSE_BUSY = 7
private const val CAUSE_RESTRICTED = 8
private const val CAUSE_OTHER = 9
private const val CAUSE_ANSWERED_ELSEWHERE = 11
private const val CAUSE_CALL_PULLED = 12

/** "2 min 5 sec", "12 sec", "1 hr 3 min". */
internal fun outcomeDurationText(seconds: Long): String {
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return when {
        h > 0 -> "$h hr $m min"
        m > 0 -> "$m min $s sec"
        else -> "$s sec"
    }
}

/** The words for a recorded call. Only what Telecom said is claimed; where it cannot tell two cases apart, both are named. */
internal fun describeCallOutcome(r: CallOutcomeRecord): CallOutcomeText {
    val connected = r.connectedAtMs > 0L
    val waitSec = (((if (connected) r.connectedAtMs else r.endedAtMs) - r.startedAtMs) / 1000L).coerceAtLeast(0L)
    val talkSec = if (connected) ((r.endedAtMs - r.connectedAtMs) / 1000L).coerceAtLeast(0L) else 0L
    val phoneSays = listOf(r.causeDescription, r.causeLabel).firstOrNull { it.isNotBlank() }
    // Only the phone's own sentence is shown. Its reason code ("Oplus_LocalQuickDisconnected, LOCAL") is not for people
    // (user 2026-12-03); it stays in the call_outcome log line.
    val fromPhone = listOfNotNull(phoneSays?.let { "Phone says: $it" })
    fun detail(vararg parts: String) = (parts.filter { it.isNotBlank() } + fromPhone).joinToString(" · ")

    if (connected) {
        val talked = "Talked ${outcomeDurationText(talkSec)}"
        val ender = when (r.causeCode) {
            CAUSE_LOCAL -> "You hung up"
            CAUSE_REMOTE -> "They hung up"
            CAUSE_ERROR, CAUSE_OTHER -> "Call dropped"
            CAUSE_CALL_PULLED -> "Moved to another device"
            else -> ""
        }
        // The Recents row says only how long; who ended it is in the person's history (the user 2026-12-03: every row the
        // same size, one line each, so the row line stays short).
        return CallOutcomeText(talked, detail("Answered after ${outcomeDurationText(waitSec)}", talked, ender))
    }

    val waited = "Waited ${outcomeDurationText(waitSec)}"
    val rang = "Rang ${outcomeDurationText(waitSec)}"
    return if (r.outgoing) {
        when (r.causeCode) {
            CAUSE_BUSY -> CallOutcomeText("Busy", detail(waited, "The other phone was busy"))
            CAUSE_REJECTED -> CallOutcomeText("Declined", detail(waited, "The other side declined it"))
            CAUSE_REMOTE, CAUSE_MISSED -> CallOutcomeText("Not answered", detail(waited, "Ended by the other side (declined, or no answer)"))
            CAUSE_LOCAL, CAUSE_CANCELED -> CallOutcomeText("Cancelled by you", detail(waited, "You ended it before it was answered"))
            CAUSE_ERROR -> CallOutcomeText("Couldn't connect", detail(waited, "The call could not be connected"))
            CAUSE_RESTRICTED -> CallOutcomeText("Not allowed (restricted)", detail(waited, "Blocked by call barring or a restriction"))
            else -> CallOutcomeText("Didn't connect", detail(waited))
        }
    } else {
        when (r.causeCode) {
            CAUSE_REJECTED, CAUSE_LOCAL -> CallOutcomeText("Declined by you", detail(rang, "You declined it"))
            CAUSE_ANSWERED_ELSEWHERE -> CallOutcomeText("Answered on another device", detail(rang, "Answered on another device"))
            CAUSE_CALL_PULLED -> CallOutcomeText("Moved to another device", detail(rang, "Moved to another device"))
            CAUSE_ERROR -> CallOutcomeText("Missed (call failed)", detail(rang, "The call failed"))
            CAUSE_BUSY -> CallOutcomeText("Missed (busy)", detail(rang, "You were busy"))
            else -> CallOutcomeText("Missed", detail(rang, "Not answered"))
        }
    }
}

/** The record of a call-log row: the same number ([key] decides "same"), started within 10 seconds of it. */
internal fun findCallOutcome(
    records: List<CallOutcomeRecord>,
    number: String,
    startedAtMs: Long,
    key: (String) -> String
): CallOutcomeRecord? {
    if (records.isEmpty() || number.isBlank()) return null
    val wanted = key(number)
    return records.lastOrNull { abs(it.startedAtMs - startedAtMs) <= 10_000L && key(it.number) == wanted }
}

/** The last [MAX] recorded calls, kept on this phone (device-protected storage, so they are there before the first unlock). */
internal object CallOutcomeStore {
    private const val PREFS = "call_outcomes"
    private const val KEY = "records"
    private const val MAX = 500
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var cache: List<CallOutcomeRecord>? = null

    private fun prefs(context: Context) =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) context.createDeviceProtectedStorageContext() else context)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<CallOutcomeRecord> = cache ?: synchronized(this) {
        cache ?: load(context).also { cache = it }
    }

    /** Known at once to the next Recents reload; written to storage on its own thread. */
    fun record(context: Context, record: CallOutcomeRecord) {
        val app = context.applicationContext
        val updated = synchronized(this) {
            (all(app).filterNot { it.number == record.number && it.startedAtMs == record.startedAtMs } + record)
                .takeLast(MAX)
                .also { cache = it }
        }
        writer.execute { runCatching { prefs(app).edit().putString(KEY, toJson(updated)).apply() } }
    }

    private fun load(context: Context): List<CallOutcomeRecord> = runCatching {
        val array = JSONArray(prefs(context).getString(KEY, null) ?: return emptyList())
        (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { o ->
                CallOutcomeRecord(
                    number = o.optString("n"),
                    startedAtMs = o.optLong("s"),
                    outgoing = o.optBoolean("o"),
                    connectedAtMs = o.optLong("c"),
                    endedAtMs = o.optLong("e"),
                    causeCode = o.optInt("k"),
                    causeLabel = o.optString("l"),
                    causeDescription = o.optString("d"),
                    causeReason = o.optString("r")
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun toJson(records: List<CallOutcomeRecord>): String = JSONArray().apply {
        records.forEach { r ->
            put(
                JSONObject()
                    .put("n", r.number).put("s", r.startedAtMs).put("o", r.outgoing).put("c", r.connectedAtMs)
                    .put("e", r.endedAtMs).put("k", r.causeCode).put("l", r.causeLabel).put("d", r.causeDescription)
                    .put("r", r.causeReason)
            )
        }
    }.toString()
}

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

/**
 * Keeps the persisted Recents cache current after a call ends, without MainActivity.
 *
 * Data only: it reads Android's call log (never writes it), rebuilds the grouped list with the same
 * code MainActivity uses (buildRecentCallsSnapshot) and saves it to the same cache. It never touches
 * UI state or navigation, so the user's selected tab is unaffected.
 *
 * Android adds the call-log row after the call is disconnected, so the row is waited for (bounded
 * retries) instead of assumed to exist when onCallRemoved runs.
 */
internal object RecentsBackgroundSync {
    private const val TAG = P2P_FORENSIC_TAG
    private const val PREFS_NAME = "recent_calls"
    private const val KEY_LAST_SYNCED_ROW = "bg_sync_last_call_log_row"
    private const val CALL_START_SLACK_MS = 5_000L
    private val CHECK_DELAYS_MS = longArrayOf(600L, 1_400L, 3_000L, 6_000L, 10_000L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // One sync at a time, so close-together calls cannot write the cache concurrently.
    private val mutex = Mutex()
    // Calls already queued, so a repeated onCallRemoved for the same call does not queue a second job.
    private val queuedCalls = ConcurrentHashMap.newKeySet<Long>()

    fun schedule(context: Context, callStartedAtMs: Long, source: String) {
        val app = context.applicationContext
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "recents_bg_sync action=skip reason=missing_READ_CALL_LOG source=$source")
            return
        }
        if (!queuedCalls.add(callStartedAtMs)) {
            Log.w(TAG, "recents_bg_sync action=skip reason=already_queued source=$source")
            return
        }
        scope.launch {
            try {
                mutex.withLock { syncWhenCallLogRowAvailable(app, callStartedAtMs, source) }
            } catch (e: Exception) {
                Log.e(TAG, "recents_bg_sync action=failure source=$source error=${e.message}", e)
            } finally {
                queuedCalls.remove(callStartedAtMs)
            }
        }
    }

    private suspend fun syncWhenCallLogRowAvailable(app: Context, callStartedAtMs: Long, source: String) {
        val prefs = recentsPrefs(app)
        for (waitMs in CHECK_DELAYS_MS) {
            delay(waitMs)
            val newest = queryNewestRow(app) ?: continue
            if (newest.dateMs < callStartedAtMs - CALL_START_SLACK_MS) continue // this call's row is not inserted yet
            if (prefs.getString(KEY_LAST_SYNCED_ROW, null) == newest.token) {
                Log.w(TAG, "recents_bg_sync action=skip reason=row_already_synced source=$source")
                return
            }
            val snapshot = buildRecentCallsSnapshot(app, loadContactsFromRecentsPrefs(prefs))
            if (snapshot.queryFailed || snapshot.calls.isEmpty()) continue // never replace the cache with an empty read
            withContext(NonCancellable) {
                saveGroupedRecentCallsCache(prefs, snapshot.grouped)
                prefs.edit().putString(KEY_LAST_SYNCED_ROW, newest.token).apply()
            }
            Log.w(TAG, "recents_bg_sync action=saved source=$source grouped=${snapshot.grouped.size}")
            return
        }
        Log.w(TAG, "recents_bg_sync action=gave_up reason=call_log_row_not_found source=$source")
    }

    private class NewestRow(val token: String, val dateMs: Long)

    private fun queryNewestRow(app: Context): NewestRow? = try {
        app.contentResolver.query(
            Calls.CONTENT_URI,
            arrayOf(Calls._ID, Calls.DATE),
            null,
            null,
            Calls.DATE + " DESC"
        )?.use { c ->
            if (c.moveToFirst()) NewestRow("${c.getLong(0)}:${c.getLong(1)}", c.getLong(1)) else null
        }
    } catch (e: Exception) {
        Log.w(TAG, "recents_bg_sync action=query_failed error=${e.message}")
        null
    }

    private fun recentsPrefs(app: Context): SharedPreferences {
        val storage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            app.createDeviceProtectedStorageContext()
        } else {
            app
        }
        return storage.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
