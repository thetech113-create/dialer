package com.caller

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

object CallBubbleOverlay {
    private const val TAG = "CallBubbleOverlay"
    private var view: View? = null
    private var pillContainer: LinearLayout? = null
    private var nameView: TextView? = null
    private var timerView: TextView? = null
    private var muteButton: android.widget.ImageView? = null
    private var speakerButton: android.widget.ImageView? = null
    private var windowManagerRef: WindowManager? = null

    private var activeConnectedAtMillis: Long = 0L
    private var activeFallbackStatus: String = "Dialing..."
    private var receiverRegistered = false

    private val isOppo = Build.MANUFACTURER.equals("OPPO", true) || Build.BRAND.equals("OPPO", true)
    // Keep the previous card exclusion policy if registration for Recents gestures failed.
    private val useTouchGuard get() = isOppo && recentsWatcherRegistered
    private val needsSwipeGuard get() = isOppo && !useTouchGuard
    private val touchGuard = RecentsTouchGuard()
    private val recoveryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val recoverAfterTouch = Runnable {
        Log.w(TAG, "recents_touch: checking call after outside touch, fullScreen=$isCallActivityVisible")
        if (touchGuard.finish(isCallActivityVisible, canShowForOngoingCall())) {
            MyInCallService.getInstance()?.showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
        }
    }

    @Volatile private var recentsOpenedAtMs = 0L
    private var homeGestureAfterOverview = false

    @Volatile
    var isCallActivityVisible: Boolean = false

    /**
     * CallActivity instances between onStart and onStop (visible, possibly paused - e.g. the notification shade is down),
     * each with the call session it shows. Per instance and per session rather than one boolean: an old call's screen
     * that is still up, or stops after a new one started, must not count as (or clear) the current call's screen.
     */
    private val startedCallScreens = java.util.concurrent.ConcurrentHashMap<Int, String>()
    fun onCallScreenStarted(instance: Int, sessionId: String) { startedCallScreens[instance] = sessionId }
    fun onCallScreenSessionChanged(instance: Int, sessionId: String) { startedCallScreens.computeIfPresent(instance) { _, _ -> sessionId } }
    fun onCallScreenStopped(instance: Int) { startedCallScreens.remove(instance) }
    fun isCallScreenStartedFor(sessionId: String): Boolean =
        sessionId.isNotBlank() && startedCallScreens.values.any { it == sessionId }

    private var triggerDot: View? = null

    private const val AUTO_COLLAPSE_DELAY_MS = 5000L
    @Volatile private var isExpanded: Boolean = true

    private val autoCollapseRunnable = Runnable {
        collapseBubble()
    }

    private fun scheduleAutoCollapse() {
        handler.removeCallbacks(autoCollapseRunnable)
        handler.postDelayed(autoCollapseRunnable, AUTO_COLLAPSE_DELAY_MS)
    }

    private fun expandBubble() {
        isExpanded = true
        pillContainer?.visibility = View.VISIBLE
        pillContainer?.alpha = 1.0f
        triggerDot?.visibility = View.GONE
        scheduleAutoCollapse()
    }

    private fun collapseBubble() {
        isExpanded = false
        pillContainer?.visibility = View.GONE
        triggerDot?.visibility = View.VISIBLE
        triggerDot?.alpha = 0.25f
    }

    /**
     * Set as soon as the user asks to end a call. Telecom can continue reporting an in-call
     * state while it tears the call down, so that state alone is not safe to use for showing
     * the overlay.
     */
    private val terminationSuppression = MutableStateFlow(false)
    val isTerminationSuppressed = terminationSuppression.asStateFlow()

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    fun isShowing(): Boolean = view != null

    fun suppressForTermination(context: Context) {
        terminationSuppression.value = true
        Log.d(TAG, "hide: call termination was requested")
        hide(context)
    }

    /** Called only when Telecom reports a new call to the in-call service. */
    fun allowForNewOngoingCall() {
        recoveryHandler.removeCallbacks(recoverAfterTouch)
        touchGuard.reset()
        terminationSuppression.value = false
        recentsOpenedAtMs = 0L
        homeGestureAfterOverview = false
    }

    fun isOngoingCallUiActionAllowed(): Boolean {
        if (terminationSuppression.value) {
            Log.d(TAG, "skip: call termination is in progress")
            return false
        }
        if (MyInCallService.getInstance()?.isOngoingCallForBubble() != true) {
            Log.d(TAG, "skip: no ongoing non-terminating call")
            return false
        }
        return true
    }

    private fun canShowForOngoingCall(): Boolean = isOngoingCallUiActionAllowed()

    private fun formatElapsed(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /**
     * ColorOS Athena kills the package when its last Recents card is swiped while it owns a visible
     * overlay window like this pill, and skips the kill only while another task of the package is in
     * Recents. So the pill may exist only while at least two of our tasks are visible in Recents.
     */
    fun hasSpareRecentsTask(context: Context): Boolean = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.appTasks.count { task ->
            val flags = task.taskInfo.baseIntent?.flags ?: Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS == 0
        } >= 2
    }.getOrDefault(false)

    /**
     * True while a swipe in Recents could still hit our last card: no spare card exists but at least one
     * of our tasks does (Android lists the front task even when it is hidden). Once every task of ours is gone there
     * is nothing left for ColorOS Athena to kill on a swipe, so the pill may be attached again right away, as it is
     * on the Redmi/HyperOS.
     * Fails closed: if the task list cannot be read, a last-card swipe is assumed possible.
     */
    fun lastCardSwipePossible(context: Context): Boolean = needsSwipeGuard && runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val tasks = am.appTasks
        val visible = tasks.count {
            it.taskInfo.baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS == 0
        }
        protectSwipeWithBubble(tasks.size, visible, view != null && phoneRecentsFront == PhoneScreen.BUBBLE)
    }.getOrDefault(true)

    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun canShow(context: Context): Boolean = canDrawOverlays(context)

    /**
     * ColorOS sends "recentapps" at the START of every swipe-up gesture, including one that ends at Home,
     * so that signal alone cannot tell Home from Recents. Activity.onUserLeaveHint fires for a Home exit
     * but not for a Recents exit (checked on the OPPO against the launcher's own final state: Normal vs
     * Overview), so it clears the Recents suppression before the pill is created.
     */
    fun onUserLeftToHome() {
        Log.w(TAG, "user_left_to_home: Recents suppression cleared (since=$recentsOpenedAtMs)")
        recentsOpenedAtMs = 0L
        homeGestureAfterOverview = false
    }

    fun onNonCallWindowFocused() {
        val service = MyInCallService.getInstance() ?: return
        if (!restoreBubbleOnFocus(recentsOpenedAtMs, isCallActivityVisible, service.isOngoingCallForBubble())) return
        recentsOpenedAtMs = 0L
        homeGestureAfterOverview = false
        Log.w(TAG, "recents_exit: non-call window focused")
        service.showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
    }

    fun canRestoreOutsideRecents(context: Context, launcher: () -> String): Boolean {
        val opened = recentsOpenedAtMs
        if (opened == 0L || !lastCardSwipePossible(context)) return true
        val home = launcher()
        if (home.isBlank()) return false
        // Only a resume after the gesture can establish that the user selected an app.
        val lookback = (System.currentTimeMillis() - opened).coerceIn(0L, 30_000L)
        val reading = readForeground(context, home, lookback)
        val foreground = reading.pkg
        if (foreground == context.packageName) return false
        if (!bubbleAppSelectedAfterRecents(foreground, home)) {
            if (!homeGestureAfterOverview || foreground != home) return false
            val homeActivity = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .resolveActivity(context.packageManager)
            if (!resumedHomeAfterOverview(reading, home, homeActivity?.className)) return false
            Log.w(TAG, "recents_exit: Home resumed after overview")
        }
        recentsOpenedAtMs = 0L
        homeGestureAfterOverview = false
        return true
    }

    // On ColorOS the second gesture can emit a pair of recentapps broadcasts
    // without a launcher resume. Recheck after the gesture settles.
    private fun scheduleOverviewExitCheck(gestureAt: Long) {
        handler.postDelayed({
            if (recentsOpenedAtMs != gestureAt || !homeGestureAfterOverview ||
                isCallActivityVisible || startedCallScreens.isNotEmpty() || isShowing()) return@postDelayed
            val service = MyInCallService.getInstance() ?: return@postDelayed
            if (!canShowForOngoingCall() || !canDrawOverlays(service) ||
                !service.getSystemService(android.os.PowerManager::class.java).isInteractive ||
                service.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return@postDelayed

            // The gesture alone cannot prove that Overview closed. Only allow the
            // bubble once Android confirms there is no remaining swipeable card.
            setBubbleCardOwner(service, true)
            val safe = runCatching {
                service.getSystemService(android.app.ActivityManager::class.java).appTasks.none {
                    it.taskInfo.baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS == 0
                }
            }.getOrDefault(false)
            if (!safe) {
                setBubbleCardOwner(service, false)
                Log.w(TAG, "recents_exit: card still visible")
                return@postDelayed
            }
            onUserLeftToHome()
            Log.w(TAG, "recents_exit: paired gesture, phone card hidden")
            service.showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
            handler.post {
                if (!isShowing()) setBubbleCardOwner(service, false)
            }
        }, 500L)
    }

    @Volatile private var recentsWatcherRegistered = false

    /**
     * The system broadcasts ACTION_CLOSE_SYSTEM_DIALOGS with reason "recentapps" when Recents opens.
     * Arm the outside-touch guard so the bubble can stay visible until the next possible card swipe.
     */
    private val recentsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ctx = context ?: return
            val reason = intent?.getStringExtra("reason").orEmpty()
            val spare = hasSpareRecentsTask(ctx)
            val lastCardPossible = lastCardSwipePossible(ctx)
            Log.w(TAG, "close_system_dialogs reason=$reason spareRecentsTask=$spare lastCardSwipePossible=$lastCardPossible pillShowing=${view != null}")
            if (reason == "homekey") {
                onUserLeftToHome()
                if (!isCallActivityVisible && !isShowing() && canShowForOngoingCall()) {
                    MyInCallService.getInstance()?.showCallBubbleIfNeeded(launchFullScreenWhenOverlayUnavailable = false)
                }
                return
            }
            if (reason != "recentapps") return
            traceProximity("recents_open_signal guarded=$lastCardPossible")
            val now = System.currentTimeMillis()
            // ColorOS can send several copies for one gesture. Keep the first timestamp
            // so a duplicate cannot discard the launcher's resume event.
            if (recentsOpenedAtMs == 0L || isCallActivityVisible || isShowing() ||
                startedCallScreens.isNotEmpty() || now - recentsOpenedAtMs >= 500L) {
                homeGestureAfterOverview = isOverviewExitGesture(recentsOpenedAtMs, now,
                    isCallActivityVisible || startedCallScreens.isNotEmpty(), isShowing())
                recentsOpenedAtMs = now
            }
            if (lastCardPossible) hide(ctx)
            if (lastCardPossible && isPairedOverviewExit(homeGestureAfterOverview, now - recentsOpenedAtMs)) {
                scheduleOverviewExitCheck(recentsOpenedAtMs)
            }
        }
    }

    /** Keeps watching for the whole process lifetime; it only reacts while a pill exists or is about to. */
    fun watchRecents(context: Context) {
        if (!isOppo || recentsWatcherRegistered) return
        runCatching {
            @Suppress("DEPRECATION")
            val filter = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            ContextCompat.registerReceiver(
                context.applicationContext,
                recentsReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            recentsWatcherRegistered = true
        }.onFailure { Log.e(TAG, "watchRecents failed: ${it.message}") }
    }


    private fun resolveOverlayWindowContext(fallbackContext: Context): Context {
        // On Xiaomi MIUI/HyperOS (Redmi 13C), attaching the overlay via the active foreground
        // InCallService context prevents background window manager throttling.
        return MyInCallService.getInstance() ?: fallbackContext.applicationContext
    }

    private fun syncThemeFromUnifiedSystem(context: Context) {
        val palette = UnifiedUiSystem.palette(context)
        pillContainer?.background = UnifiedUiSystem.createPillBackground(context, palette)
        nameView?.setTextColor(palette.textPrimaryArgb)
        timerView?.setTextColor(palette.timerAccentArgb)
    }

    /** Called on every audio change of the call, so the pill's Mute and Speaker show what the call really has. */
    fun showAudioState(muted: Boolean, speakerOn: Boolean) {
        handler.post { applyAudioState(muted, speakerOn) }
    }

    /** Filled while on, and a crossed-out mic while muted, like the call screen's buttons. */
    private fun applyAudioState(muted: Boolean, speakerOn: Boolean) {
        val mute = muteButton ?: return
        val speaker = speakerButton ?: return
        val palette = UnifiedUiSystem.palette(mute.context)
        mute.setImageResource(if (muted) R.drawable.ic_mic_off_white else R.drawable.ic_mute_white)
        mute.contentDescription = if (muted) "Unmute" else "Mute"
        listOf(mute to muted, speaker to speakerOn).forEach { (button, on) ->
            button.isSelected = on
            button.setColorFilter(if (on) palette.bgTopArgb else palette.textPrimaryArgb)
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (on) palette.textPrimaryArgb else android.graphics.Color.TRANSPARENT)
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val currentTimerView = timerView ?: return
            if (view == null) return
            if (activeConnectedAtMillis > 0L) {
                val currentStartElapsed = SystemClock.elapsedRealtime() -
                    (System.currentTimeMillis() - activeConnectedAtMillis).coerceAtLeast(0L)
                currentTimerView.text = formatElapsed(SystemClock.elapsedRealtime() - currentStartElapsed)
                handler.postDelayed(this, 1000L)
            } else {
                currentTimerView.text = activeFallbackStatus
            }
        }
    }

    private val callStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ctx = context ?: return
            when (intent?.action) {
                "FINISH_CALL_ACTIVITY" -> {
                    hide(ctx)
                }
                "CALL_STATE_UPDATED" -> {
                    if (terminationSuppression.value) {
                        hide(ctx)
                        return
                    }
                    val isInCall = intent.getBooleanExtra("IS_IN_CALL", false)
                    if (!isInCall) {
                        hide(ctx)
                        return
                    }
                    if (isCallActivityVisible) {
                        hide(ctx)
                        return
                    }
                    val primaryState = intent.getStringExtra("PRIMARY_STATE") ?: "IDLE"
                    val primaryName = intent.getStringExtra("PRIMARY_NAME").orEmpty()
                    val primaryNumber = intent.getStringExtra("PRIMARY_NUMBER").orEmpty()
                    val title = primaryName.takeIf { it.isNotBlank() && it != "Unknown" }
                        ?: formatPhoneNumberForDisplay(primaryNumber).ifBlank { "Ongoing call" }
                    val snapshotConnectMs = MyInCallService.peekLastCallUiSnapshot()?.connectTimeMillis ?: 0L

                    if (view != null) {
                        updateVisibleBubble(ctx, title, snapshotConnectMs, primaryState)
                    }
                }
            }
        }
    }

    private fun registerReceiverIfNeeded(context: Context) {
        if (receiverRegistered) return
        runCatching {
            val appCtx = context.applicationContext
            val filter = IntentFilter().apply {
                addAction("CALL_STATE_UPDATED")
                addAction("FINISH_CALL_ACTIVITY")
            }
            ContextCompat.registerReceiver(appCtx, callStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
    }

    private fun unregisterReceiverIfNeeded(context: Context) {
        if (!receiverRegistered) return
        runCatching {
            context.applicationContext.unregisterReceiver(callStateReceiver)
        }
        receiverRegistered = false
    }

    /**
     * Called directly from CallActivity when the user presses Home, Back, or switches apps.
     * Bypasses UsageStatsManager delays so the bubble always appears on Xiaomi Redmi 13C.
     */
    fun showFromCallActivityExit(context: Context) {
        isCallActivityVisible = false
        if (!canShowForOngoingCall()) return
        val snapshot = MyInCallService.peekLastCallUiSnapshot()
        val rawTitle = snapshot?.primaryName?.takeIf { it.isNotBlank() && it != "Unknown" }
            ?: snapshot?.primaryNumber?.let { formatPhoneNumberForDisplay(it) }
            ?: "Ongoing call"
        val connectMs = snapshot?.connectTimeMillis ?: 0L
        val stateText = snapshot?.primaryState ?: "ACTIVE"

        show(
            context = context,
            title = rawTitle,
            connectedAtMillis = connectMs,
            statusText = stateText,
            onOpen = {
                val openIntent = Intent(context.applicationContext, CallActivity::class.java).apply {
                    action = CALL_UI_ACTION_WAKE
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                }
                runCatching { context.applicationContext.startActivity(openIntent) }
            },
            onHangUp = {
                MyInCallService.getInstance()?.disconnectCall()
            }
        )
    }

    private fun resolveStateAndConnectTime(
        connectedAtMillis: Long,
        statusText: String?
    ): Pair<Long, String> {
        val snapshotConnectMs = MyInCallService.peekLastCallUiSnapshot()?.connectTimeMillis ?: 0L
        val isStateActive = statusText?.equals("ACTIVE", ignoreCase = true) == true ||
            statusText?.equals("CONFERENCE", ignoreCase = true) == true

        val effectiveConnectedAt = when {
            connectedAtMillis > 0L -> connectedAtMillis
            snapshotConnectMs > 0L -> snapshotConnectMs
            isStateActive && activeConnectedAtMillis > 0L -> activeConnectedAtMillis
            isStateActive -> System.currentTimeMillis()
            else -> 0L
        }

        val fallback = when {
            statusText?.equals("RINGING", ignoreCase = true) == true -> "Ringing..."
            statusText?.equals("HOLDING", ignoreCase = true) == true -> "On hold"
            isStateActive -> ""
            statusText?.equals("DIALING", ignoreCase = true) == true -> "Dialing..."
            statusText?.equals("CONNECTING", ignoreCase = true) == true -> "Connecting..."
            statusText.orEmpty().isNotBlank() -> statusText.orEmpty()
            else -> "Dialing..."
        }
        return effectiveConnectedAt to fallback
    }

    private fun updateVisibleBubble(
        context: Context,
        title: String,
        connectedAtMillis: Long,
        statusText: String?
    ) {
        handler.post {
            val currentNameView = nameView ?: return@post
            val currentTimerView = timerView ?: return@post
            val (resolvedConnectMs, fallback) = resolveStateAndConnectTime(connectedAtMillis, statusText)

            syncThemeFromUnifiedSystem(context.applicationContext)
            currentNameView.text = title
            activeFallbackStatus = fallback
            activeConnectedAtMillis = resolvedConnectMs

            handler.removeCallbacks(ticker)
            if (resolvedConnectMs > 0L) {
                handler.post(ticker)
            } else {
                currentTimerView.text = activeFallbackStatus
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(
        context: Context,
        title: String,
        connectedAtMillis: Long,
        statusText: String? = null,
        onOpen: () -> Unit,
        onHangUp: () -> Unit
    ) {
        if (isCallActivityVisible || touchGuard.detached) return
        if (!canShowForOngoingCall()) return
        if (!canShow(context)) {
            Log.w(TAG, "skip: overlay permission missing")
            return
        }
        if (recentsOpenedAtMs != 0L && lastCardSwipePossible(context)) {
            Log.w(TAG, "skip: Recents was opened since the call screen and a last-card swipe is still possible")
            return
        }

        handler.post {
            if (isCallActivityVisible || touchGuard.detached) return@post
            if (!canShowForOngoingCall() || (recentsOpenedAtMs != 0L && lastCardSwipePossible(context))) return@post

            val overlayContext = resolveOverlayWindowContext(context)
            val appContext = context.applicationContext
            registerReceiverIfNeeded(appContext)

            if (view != null && nameView != null && timerView != null) {
                Log.d(TAG, "bubble_already_attached: refresh only")
                updateVisibleBubble(appContext, title, connectedAtMillis, statusText)
                return@post
            }

            val wm = overlayContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManagerRef = wm
            val palette = UnifiedUiSystem.palette(appContext)
            fun dp(v: Int) = UnifiedUiSystem.dp(appContext, v)

            val (resolvedConnectMs, fallback) = resolveStateAndConnectTime(connectedAtMillis, statusText)
            activeConnectedAtMillis = resolvedConnectMs
            activeFallbackStatus = fallback

            // Compact, zero-shadow transparent pill so minimal screen space is occupied
            val pill = LinearLayout(appContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(5), dp(4))
                background = UnifiedUiSystem.createPillBackground(appContext, palette)
                elevation = 0f
            }
            pillContainer = pill

            val name = TextView(appContext).apply {
                text = title
                setTextColor(palette.textPrimaryArgb)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(105)
            }

            val startElapsed = if (resolvedConnectMs > 0L) {
                SystemClock.elapsedRealtime() - (System.currentTimeMillis() - resolvedConnectMs).coerceAtLeast(0L)
            } else 0L

            val timer = TextView(appContext).apply {
                setTextColor(palette.timerAccentArgb)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(6), 0, dp(6), 0)
                text = if (resolvedConnectMs > 0L) {
                    formatElapsed(SystemClock.elapsedRealtime() - startElapsed)
                } else {
                    activeFallbackStatus
                }
            }

            nameView = name
            timerView = timer

            val hangUp = android.widget.ImageView(appContext).apply {
                setImageResource(R.drawable.ic_call_end_white)
                contentDescription = "Hang up"
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.hangUpRedArgb)
                }
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                setOnClickListener {
                    hide(appContext)
                    onHangUp()
                }
            }

            fun audioToggle(icon: Int, label: String, onTap: (UnifiedCallState) -> Unit) =
                android.widget.ImageView(appContext).apply {
                    setImageResource(icon)
                    contentDescription = label
                    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(5), dp(5), dp(5), dp(5))
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(4) }
                    setOnClickListener {
                        scheduleAutoCollapse()
                        MyInCallService.getInstance()?.getCurrentCallStateFromSync()?.let(onTap)
                    }
                }
            val mute = audioToggle(R.drawable.ic_mute_white, "Mute") { state ->
                toggleMute(appContext, state.isMuted) { muted -> applyAudioState(muted, state.isSpeakerOn) }
            }
            val speaker = audioToggle(R.drawable.ic_speaker_white, "Speaker") { state ->
                toggleSpeaker(appContext, state.isSpeakerOn) { on -> applyAudioState(state.isMuted, on) }
            }
            muteButton = mute
            speakerButton = speaker
            MyInCallService.getInstance()?.getCurrentCallStateFromSync()?.let { applyAudioState(it.isMuted, it.isSpeakerOn) }

            val root = android.widget.FrameLayout(appContext)

            val dot = android.widget.ImageView(appContext).apply {
                setImageResource(R.drawable.ic_phone_vector)
                contentDescription = "Show call"
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(palette.timerAccentArgb)
                }
                layoutParams = android.widget.FrameLayout.LayoutParams(dp(22), dp(22)).apply {
                    gravity = Gravity.CENTER
                }
                alpha = 0.25f
                visibility = View.GONE
            }
            triggerDot = dot

            pill.addView(name)
            pill.addView(timer)
            pill.addView(mute)
            pill.addView(speaker)
            pill.addView(hangUp)

            root.addView(pill)
            root.addView(dot)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                if (useTouchGuard) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = UnifiedUiSystem.getBubbleDefaultTopYPx(appContext, wm)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var dragged = false

            root.setOnTouchListener { v, event ->
                // Android sends only the initial outside down. It cannot distinguish a tap from a swipe.
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    if (useTouchGuard && view === v && touchGuard.begin(recentsOpenedAtMs != 0L)) {
                        recentsOpenedAtMs = 0L
                        traceProximity("recents_outside_touch")
                        Log.w(TAG, "recents_touch: outside touch, detaching before possible swipe")
                        hide(appContext)
                        recoveryHandler.postDelayed(recoverAfterTouch, 1500L)
                    }
                    return@setOnTouchListener false
                }
                val wasCollapsed = !isExpanded
                expandBubble()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        dragged = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) dragged = true
                        if (dragged) {
                            params.x = startX + dx.toInt()
                            params.y = UnifiedUiSystem.clampBubbleYPx(
                                appContext,
                                wm,
                                startY + dy.toInt(),
                                v.height.coerceAtLeast(dp(36))
                            )
                            runCatching { wm.updateViewLayout(v, params) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragged && !wasCollapsed) {
                            onOpen()
                        }
                        true
                    }
                    else -> false
                }
            }

            try {
                if (needsSwipeGuard) setBubbleCardOwner(appContext, true)
                wm.addView(root, params)
                view = root
                traceProximity("bubble_attached")
                Log.w(TAG, "bubble_attached")
                handler.removeCallbacks(ticker)
                if (resolvedConnectMs > 0L) {
                    handler.post(ticker)
                }
                expandBubble()
            } catch (e: Exception) {
                if (view == null && needsSwipeGuard) setBubbleCardOwner(appContext, false)
                Log.e(TAG, "show failed on WindowManager: ${e.message}", e)
            }
        }
    }

    fun hide(context: Context) {
        handler.removeCallbacksAndMessages(null)
        unregisterReceiverIfNeeded(context)
        val current = view
        if (current == null) {
            if (needsSwipeGuard) setBubbleCardOwner(context, false)
            return
        }
        Log.w(TAG, "bubble_removed")
        val wm = windowManagerRef
            ?: (context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
        view = null
        pillContainer = null
        triggerDot = null
        nameView = null
        timerView = null
        muteButton = null
        speakerButton = null
        windowManagerRef = null
        activeConnectedAtMillis = 0L
        runCatching {
            wm?.removeViewImmediate(current)
            traceProximity("bubble_detached")
        }
        if (needsSwipeGuard) setBubbleCardOwner(context, false)
    }
}


internal fun bubbleAppSelectedAfterRecents(foreground: String, launcher: String): Boolean =
    foreground.isNotBlank() && launcher.isNotBlank() && foreground != launcher && foreground != "com.android.systemui"

internal fun restoreBubbleOnFocus(recentsOpenedAt: Long, callVisible: Boolean, ongoing: Boolean): Boolean =
    recentsOpenedAt != 0L && !callVisible && ongoing

// Direct entry keeps the last-card guard. From Home, the attached bubble already replaced the phone card.
internal fun protectSwipeWithBubble(taskCount: Int, visibleCards: Int, bubbleOwnsCard: Boolean): Boolean =
    taskCount > 0 && visibleCards < 2 && !(bubbleOwnsCard && visibleCards == 0)

internal fun isOverviewExitGesture(openedAt: Long, now: Long, callScreenUp: Boolean, bubbleUp: Boolean): Boolean =
    openedAt > 0L && now - openedAt >= 500L && !callScreenUp && !bubbleUp

internal fun resumedHomeAfterOverview(reading: ForegroundReading, launcher: String, homeClass: String?): Boolean =
    !homeClass.isNullOrBlank() && reading.pkg == launcher && reading.resumedClass == homeClass

internal fun isPairedOverviewExit(secondGesture: Boolean, gapMs: Long): Boolean =
    secondGesture && gapMs in 1L..250L

internal class RecentsTouchGuard {
    @Volatile var detached = false
        private set

    fun begin(overviewSignalled: Boolean): Boolean {
        if (!overviewSignalled || detached) return false
        detached = true
        return true
    }

    fun finish(fullScreen: Boolean, ongoing: Boolean): Boolean {
        val restore = detached && !fullScreen && ongoing
        reset()
        return restore
    }

    fun reset() { detached = false }
}
