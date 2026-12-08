package com.caller

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import android.annotation.SuppressLint
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

internal const val HEY_PHONE_TAG = "HeyPhone"

/**
 * Whether the user switched "Hey Phone" on. Off until then. Not the setting of 8.10.134 to 8.10.138: that one promised that
 * the sound stays on the phone, so it is not a yes to this one.
 */
internal object HeyPhoneSetting {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("hey_phone", Context.MODE_PRIVATE)

    fun isOn(context: Context): Boolean = prefs(context).let {
        isHeyPhoneOn(on = it.getBoolean("on", false), inOtherApps = it.getBoolean("in_other_apps", false), sdk = Build.VERSION.SDK_INT)
    }

    /** One switch for everything: in this app, in other apps, with one microphone that stays open. */
    fun set(context: Context, on: Boolean) = prefs(context).edit().putBoolean("on", on).putBoolean("in_other_apps", on).apply()

    /** The recognizer on the phone has written words, so it works here. */
    fun hearsOnDevice(context: Context): Boolean = prefs(context).getBoolean("on_device_hears", false)

    fun setHearsOnDevice(context: Context) = prefs(context).edit().putBoolean("on_device_hears", true).apply()
}

/**
 * Listening in other apps was a switch of its own until 8.10.147 (from Android 12). Who had said no to it has not said yes to
 * the one switch there is now, and is asked again.
 */
internal fun isHeyPhoneOn(on: Boolean, inOtherApps: Boolean, sdk: Int): Boolean = on && (inOtherApps || sdk < Build.VERSION_CODES.S)

/** How "Hey Phone" listens on this phone. The app chooses: the first one that works. */
internal enum class HeyPhoneWay { ON_DEVICE, ONLINE }

/** The line under the switch. */
internal fun heyPhoneSummary(isOn: Boolean, way: HeyPhoneWay, needsAssistant: Boolean): String = when {
    !isOn -> "Opens the assistant when you say \"Hey Phone\", in any app. " + when (way) {
        HeyPhoneWay.ON_DEVICE -> "Listens on this phone; only if that fails may what is said be sent online"
        HeyPhoneWay.ONLINE -> "What is said near the phone while it listens may be sent online"
    }
    needsAssistant -> "Works in this app. For other apps choose None as the digital assistant app, and then this app again"
    way == HeyPhoneWay.ON_DEVICE -> "Listening on this phone. Nothing is sent online until the assistant opens"
    else -> "Listening. What is said near the phone may be sent online"
}

/**
 * Whether the recognizer on the phone hears at all. On some phones it never writes a word, whatever is said; the online one is
 * used there. Once it has written one, it is never given up for silence.
 */
internal fun isOnDeviceDeaf(hasHeard: Boolean, seconds: Long, loudMoments: Int): Boolean = !hasHeard && seconds >= 90 && loudMoments >= 12

private const val HEY = "(?:hey|hay|hi|hai|he)"
private const val PHONE = "(?:phone|fone|phon|pone)"
private val heyPhone = Regex("""\b$HEY ?$PHONE\b""")
private val heyOrPhone = Regex("""^$HEY\b|\b$PHONE\b""")

/**
 * "Hey Phone" as the recognizer wrote it ("hai phone", "he phone", ...) when one of its guesses has it, else null. Only
 * those two words go to the log.
 */
internal fun heyPhoneSaid(heard: List<String>): String? = heard.firstNotNullOfOrNull { heyPhone.find(assistantNameKey(it))?.value }

/** The best guess when it was nearly "Hey Phone", for the log. Nothing else that was said is written down. */
internal fun heyPhoneNearMiss(heard: List<String>): String? =
    heard.firstOrNull()?.let(::assistantNameKey)?.takeIf { it.split(' ').size <= 3 && heyOrPhone.containsMatchIn(it) }

/** What decides whether "Hey Phone" is on duty at all. */
internal data class HeyPhoneState(
    val on: Boolean,
    val appInFront: Boolean,
    /** Android keeps [HeyPhoneService] running. */
    val serviceBound: Boolean,
    val screenOn: Boolean,
    val assistantOpen: Boolean
)

internal fun heyPhoneRuns(state: HeyPhoneState): Boolean =
    state.on && (state.appInFront || state.serviceBound && state.screenOn && !state.assistantOpen)

/** Why it has to wait now, or null. Not during calls, and not over music, which the recognizer would stop. */
internal fun heyPhoneWaitReason(locked: Boolean, audioMode: Int, musicActive: Boolean, otherRecording: Boolean): String? = when {
    locked -> "locked"
    audioMode != AudioManager.MODE_NORMAL -> "call"
    musicActive -> "music"
    otherRecording -> "recording"
    else -> null
}

/** How long to wait before listening again after [error] (null = it wrote something); null = when the app is opened again. */
internal fun heyPhoneRetryMs(error: Int?): Long? = when (error) {
    null, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 300L
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> null
    else -> 5_000L
}

/**
 * Whether one long session of the recognizer, which keeps its microphone open for minutes, works on this phone. If not, the
 * short ones are used, which work but end after a few seconds of silence: the microphone then goes on and off.
 */
internal class LongSessionCheck {
    private var refusals = 0

    var failed = false
        private set

    fun over(words: Boolean, error: Int?) {
        refusals = if (!words && error in REFUSALS) refusals + 1 else 0
        // Once can be an accident.
        if (refusals >= 2) failed = true
    }

    /** Someone spoke loudly again and again for a minute, and not one word came. */
    fun running(seconds: Long, words: Boolean, loudMoments: Int) {
        if (!words && seconds >= 60 && loudMoments >= 8) failed = true
    }

    private companion object {
        val REFUSALS = setOf(
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
        )
    }
}

/** The recognizer's loudness in dB: above is someone speaking close by, below is quiet again. */
private const val LOUD_DB = 8f
private const val QUIET_DB = 4f
private const val LONG_SESSION_MS = 300_000

/**
 * Opens the assistant when the user says "Hey Phone": while the app is in front, and in other apps when the user switched
 * that on and Android keeps [HeyPhoneService] running. It listens with the phone's own speech recognizer, as the assistant
 * does: the offline engine it had before wrote "here for" for this user's "Hey Phone".
 */
internal object HeyPhone {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var session: Session? = null
    private var front: ComponentActivity? = null
    private var service: HeyPhoneService? = null
    private var assistantOpen = false
    private var waiting: String? = null
    private val longCheck = LongSessionCheck()

    /** How many recordings Android counts while only the recognizer's own is running. */
    private var ownRecordings = 0

    // Only with the steady microphone.
    private var ear: HeyPhoneEar? = null
    private var steadyCheck = SteadyCheck()
    private var notBefore = 0L

    /** Other recordings seen as a session began (and whether it was on the phone's recognizer), until it is known whose. */
    private var suspectedOwn: Pair<Set<Int>, Boolean>? = null

    /** When the phone itself last played sound (a video, music), and the session a "Hey Phone" was last ignored in. */
    private var phoneSoundAt = 0L
    private var ignoredIn: Session? = null

    /** Why the steady microphone is not used; null = it is. */
    private var steadyProblem by mutableStateOf<String?>(null)

    /** Why the recognizer on the phone is not used; null = it is, where there is one. */
    private var onDeviceProblem by mutableStateOf<String?>(null)

    fun way(context: Context): HeyPhoneWay = if (usesSteady() && usesOnDevice(context)) HeyPhoneWay.ON_DEVICE else HeyPhoneWay.ONLINE

    private fun usesOnDevice(context: Context) =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && onDeviceProblem == null && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** For [activity]'s lifecycle: it listens while that screen is in front. */
    fun observer(activity: ComponentActivity) = object : DefaultLifecycleObserver {
        override fun onCreate(owner: LifecycleOwner) = removeOldHeyPhone(activity)

        override fun onResume(owner: LifecycleOwner) {
            front = activity
            restart()
        }

        override fun onPause(owner: LifecycleOwner) {
            if (front === activity) front = null
            restartSoon()
        }
    }

    fun onService(bound: HeyPhoneService?) {
        Log.w(HEY_PHONE_TAG, "service bound=${bound != null}")
        service = bound
        restart()
    }

    /** The assistant's screen has the microphone while it is open. */
    fun onAssistant(open: Boolean) {
        assistantOpen = open
        if (open) stop("assistant") else restartSoon()
    }

    /** After the switch was changed: everything is tried again. */
    fun onSwitched() {
        steadyProblem = null
        onDeviceProblem = null
        steadyCheck = SteadyCheck()
        suspectedOwn = null
        notBefore = 0L
        stop("switch")
        restart()
    }

    /** After a switch or the screen was changed, and whenever the app comes to the front. */
    fun restart() {
        // The microphone stays open, also from this app to another one.
        if ((ear != null || session?.isLong == true) && isOnDuty()) return
        stop("restart")
        val context = front ?: service ?: return
        if (!isOnDuty()) return
        val available = SpeechRecognizer.isRecognitionAvailable(context)
        Log.w(
            HEY_PHONE_TAG,
            "on in_app=${front != null} recognizer=$available microphone=${isMicrophoneAllowed(context)} " +
                "steady=${usesSteady()} way=${way(context)}"
        )
        if (available && isMicrophoneAllowed(context)) listen()
    }

    private fun isOnDuty(): Boolean {
        val context = front ?: service ?: return false
        val state = HeyPhoneState(
            on = HeyPhoneSetting.isOn(context),
            appInFront = front != null,
            serviceBound = service != null,
            screenOn = context.getSystemService(PowerManager::class.java).isInteractive,
            assistantOpen = assistantOpen
        )
        return heyPhoneRuns(state)
    }

    /** Not at once: the screen that comes next may need the microphone itself. */
    private fun restartSoon() {
        if ((ear != null || session?.isLong == true) && isOnDuty()) return
        stop("left")
        handler.postDelayed(::restart, 1_000)
    }

    private fun stop(why: String) {
        handler.removeCallbacksAndMessages(null)
        ear?.let {
            Log.w(HEY_PHONE_TAG, "ear_close why=$why")
            it.close()
        }
        ear = null
        endSession()
        recognizer?.destroy()
        recognizer = null
    }

    private fun endSession() {
        session?.sound?.close()
        session = null
    }

    private fun usesSteady() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && steadyProblem == null

    private fun waitReason(context: Context, otherRecording: Boolean, overMusic: Boolean = false): String? {
        val audio = context.getSystemService(AudioManager::class.java)
        val reason = heyPhoneWaitReason(
            locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            audioMode = audio.mode,
            musicActive = !overMusic && audio.isMusicActive,
            otherRecording = otherRecording
        )
        if (reason != waiting) Log.w(HEY_PHONE_TAG, "waiting=$reason")
        waiting = reason
        return reason
    }

    private fun recordings(context: Context) =
        context.getSystemService(AudioManager::class.java).activeRecordingConfigurations.size

    private fun listen() {
        val context = front ?: service ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && usesSteady()) {
            keepSteady(context)
            return
        }
        // In other apps it must not take the microphone from a voice message or a video.
        if (waitReason(context, otherRecording = front == null && recordings(context) > 0) != null) {
            handler.postDelayed(::listen, 1_000)
            return
        }
        val long = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !longCheck.failed
        val listener = Session(long)
        session = listener
        // Not the screen's context for a long one: it may outlive that screen.
        recognizer = SpeechRecognizer.createSpeechRecognizer(if (long) context.applicationContext else context).apply {
            setRecognitionListener(listener)
            startListening(if (long) longIntent() else speechIntent())
        }
        if (long) {
            ownRecordings = Int.MAX_VALUE
            handler.postDelayed({ if (session === listener) ownRecordings = maxOf(1, recordings(context)) }, 2_500)
            // Not before the recognizer's own start tone is over: that counts as music.
            handler.postDelayed(::watch, 3_000)
        }
    }

    /** The way Google's own demo app keeps the recognizer's microphone open through silence. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun longIntent(): Intent = speechIntent()
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, LONG_SESSION_MS)
        .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS)

    /** Every second of a long session: lets go of the microphone when something else needs it. */
    private fun watch() {
        val context = front ?: service ?: return
        val current = session ?: return
        longCheck.running(current.seconds, current.hadWords, current.loudMoments)
        if (longCheck.failed) {
            Log.w(HEY_PHONE_TAG, "long_deaf seconds=${current.seconds} loud=${current.loudMoments}")
            stop("deaf")
            handler.postDelayed(::listen, 300)
        } else if (waitReason(context, otherRecording = recordings(context) > ownRecordings) != null) {
            stop("waiting")
            handler.postDelayed(::listen, 1_000)
        } else {
            handler.postDelayed(::watch, 1_000)
        }
    }

    /**
     * The steady microphone, the way Google Chrome does it: the app's own microphone, opened before the recognizer is asked,
     * and one long session that gets its sound through a pipe. Unlike Chrome the microphone also stays open between sessions.
     * It comes back every second, to let go of the microphone when something else needs it.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun keepSteady(context: Context) {
        val own = ear?.audioSessionId
        val otherIds = context.getSystemService(AudioManager::class.java).activeRecordingConfigurations
            .map { it.clientAudioSessionId }.filter { it != own }.toSet()
        val others = otherIds.isNotEmpty()
        // Told now, one check after the recognizer was cancelled: the recording was its own microphone only if it ended
        // with it. Another app's recording that started just then (the user 2026-12-07, log 19:35) is not held against it.
        suspectedOwn?.let { (seenAtStart, onDevice) ->
            suspectedOwn = null
            val proven = recognizerOpenedMicrophone(seenAtStart, otherIds)
            Log.w(HEY_PHONE_TAG, "steady_own_microphone proven=$proven")
            if (proven && steadyCheck.fails(words = false, openedMicrophone = true, error = null)) {
                if (onDevice) leaveOnDevice("own microphone") else leaveSteady("own microphone")
                if (steadyProblem != null) return
            }
        }
        val current = session
        if (others && current != null && current.seconds < 3) {
            // The recognizer opened the microphone instead of taking the sound, or another app started just then.
            current.openedMicrophone = true
            current.suspectedOwnMicrophone = true
            suspectedOwn = otherIds to current.onDevice
            recognizer?.cancel()
            current.over(null)
            if (steadyProblem != null) return
        }
        // Music goes on: given the sound, the recognizer does not ask for it to stop. Remembered for onHeyPhone.
        phonePlaysSound(context)
        val reason = waitReason(context, otherRecording = others && session == null, overMusic = true)
        if (reason != null || others) {
            stop("waiting=${reason ?: "recording"}")
            handler.postDelayed(::listen, 1_000)
            return
        }
        if (session?.isStuck == true) {
            recognizer?.cancel()
            session?.over(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        }
        if (steadyProblem != null) return
        // Over all sessions since the microphone was opened: on some phones each of them is over after a few seconds.
        val listening = ear
        if (listening != null && session?.onDevice == true &&
            isOnDeviceDeaf(HeyPhoneSetting.hearsOnDevice(context), listening.seconds, listening.loudMoments)
        ) {
            recognizer?.cancel()
            endSession()
            leaveOnDevice("deaf")
        }
        if (ear == null) ear = HeyPhoneEar(onOpen = ::onEarOpen, onLost = ::onEarLost)
        startSteadySession(context)
        if (steadyProblem == null) handler.postDelayed(::listen, 1_000)
    }

    private fun onEarOpen() {
        Log.w(HEY_PHONE_TAG, "ear_open")
    }

    private fun onEarLost(why: String) {
        leaveSteady("no sound: $why")
    }

    /** To the online recognizer, on the same open microphone. Shown in Settings. */
    private fun leaveOnDevice(problem: String) {
        Log.w(HEY_PHONE_TAG, "on_device_left $problem")
        onDeviceProblem = problem
        steadyCheck = SteadyCheck()
        recognizer?.destroy()
        recognizer = null
    }

    /** Back to the recognizer's own microphone, until the switch is turned off and on. */
    private fun leaveSteady(problem: String) {
        Log.w(HEY_PHONE_TAG, "steady_left $problem")
        steadyProblem = problem
        stop("steady_left")
        handler.postDelayed(::listen, 1_000)
    }

    /** The next session, when the microphone is open and no session is running. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun startSteadySession(context: Context) {
        val microphone = ear ?: return
        if (session != null || microphone.audioSessionId == null || SystemClock.elapsedRealtime() < notBefore) return
        // Not the screen's context: the session may outlive that screen.
        val app = context.applicationContext
        val onDevice = usesOnDevice(app)
        // Without room for another pipe it tries again in a second.
        val sound = runCatching { microphone.connect() }.getOrNull() ?: return
        val listener = Session(isLong = false, sound = sound, onDevice = onDevice, loudBefore = microphone.loudMoments)
        session = listener
        val listening = recognizer ?: (
            if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(app) else SpeechRecognizer.createSpeechRecognizer(app)
            ).also { recognizer = it }
        listening.setRecognitionListener(listener)
        listening.startListening(
            longIntent()
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, sound.source)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, EAR_RATE)
        )
        // Some recognizers may say "ready" only once they get sound.
        handler.postDelayed({ if (session === listener) sound.begin() }, 2_000)
    }

    private fun onSteadyEnd(ended: Session, error: Int?) {
        // The microphone stays open; keepSteady starts the next session, with the sound from before.
        endSession()
        notBefore = SystemClock.elapsedRealtime() + (heyPhoneRetryMs(error) ?: 5_000L)
        // After a problem with a new recognizer; after silence with the same one.
        if (heyPhoneRetryMs(error) != heyPhoneRetryMs(null)) {
            recognizer?.destroy()
            recognizer = null
        }
        val context = front ?: service
        if (ended.onDevice && ended.hadWords && context != null) HeyPhoneSetting.setHearsOnDevice(context)
        // A session cancelled on a suspicion is counted in keepSteady, once it is known whose recording it was.
        if (!ended.suspectedOwnMicrophone && steadyCheck.fails(ended.hadWords, ended.openedMicrophone, error)) {
            val problem = if (ended.openedMicrophone) "own microphone" else "error $error"
            if (ended.onDevice) leaveOnDevice(problem) else leaveSteady(problem)
        }
    }

    private fun onEnd(error: Int?) {
        session?.let { if (it.isLong) longCheck.over(it.hadWords, error) }
        stop("end")
        heyPhoneRetryMs(error)?.let { handler.postDelayed(::listen, it) }
    }

    /**
     * Whether the phone itself plays sound now or did in the last 3 s. The steady microphone hears it too: during YouTube
     * Shorts a voice in a video opened the assistant, nobody had spoken (the user 2026-12-08 17:14).
     */
    private fun phonePlaysSound(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (context.getSystemService(AudioManager::class.java).isMusicActive) phoneSoundAt = now
        return phoneSoundAt != 0L && now - phoneSoundAt < 3_000
    }

    /** Opens the assistant, unless the phone plays sound; false = not opened. */
    private fun onHeyPhone(said: String): Boolean {
        val context = front ?: service
        if (context != null && phonePlaysSound(context)) {
            if (ignoredIn !== session) Log.w(HEY_PHONE_TAG, "not_it said=$said phone_sound=true")
            ignoredIn = session
            return false
        }
        Log.w(HEY_PHONE_TAG, "heard said=$said in_app=${front != null} steady=${ear != null}")
        stop("heard")
        val activity = front
        if (activity != null) {
            activity.startActivity(Intent(activity, AssistantActivity::class.java))
        } else {
            service?.showSession(Bundle(), 0)
        }
        // Cancelled when the assistant opens.
        handler.postDelayed({
            Log.w(HEY_PHONE_TAG, "assistant_did_not_open")
            restart()
        }, 3_000)
        return true
    }

    /** The answers for one time of listening; they are ignored once it is over. */
    private class Session(
        val isLong: Boolean,
        val sound: HeyPhoneSound? = null,
        val onDevice: Boolean = false,
        private val loudBefore: Int = 0
    ) : RecognitionListener {
        private val isCurrent get() = session === this
        private val begun = SystemClock.elapsedRealtime()
        private var last = emptyList<String>()
        private var isLoud = false
        var loudMoments = 0
            private set
        val hadWords get() = last.isNotEmpty()

        /** How often someone spoke up since it began, as the app's own microphone heard it. */
        val loudHeard get() = (ear?.loudMoments ?: loudBefore) - loudBefore
        var openedMicrophone = false

        /** Cancelled because a recording appeared as it began; whose recording it was is told by the next check. */
        var suspectedOwnMicrophone = false
        private var isReady = false

        /** The recognizer does not read the sound, or never became ready. */
        val isStuck get() = sound != null && (sound.isStuck || !isReady && seconds >= 10)
        val seconds get() = (SystemClock.elapsedRealtime() - begun) / 1_000

        private fun check(words: Bundle?) {
            if (!isCurrent) return
            val heard = recognizedWords(words).filter { it.isNotBlank() }
            if (heard.isNotEmpty()) last = heard
            if (heard.isNotEmpty() && onDevice) (front ?: service)?.let(HeyPhoneSetting::setHearsOnDevice)
            heyPhoneSaid(heard)?.let { onHeyPhone(it) }
        }

        private fun logLong(error: Int?) {
            if (isLong) Log.w(
                HEY_PHONE_TAG,
                "long_end seconds=$seconds words=${last.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(last)} " +
                    "loud=$loudMoments error=$error"
            )
        }

        override fun onPartialResults(partialResults: Bundle?) = check(partialResults)

        override fun onSegmentResults(segmentResults: Bundle) = check(segmentResults)

        override fun onEndOfSegmentedSession() {
            if (!isCurrent) return
            if (sound != null) {
                over(null)
                return
            }
            logLong(null)
            onEnd(null)
        }

        /** The end of a session on the app's own sound. */
        fun over(error: Int?) {
            if (!isCurrent) return
            Log.w(
                HEY_PHONE_TAG,
                "steady_end seconds=$seconds ready=$isReady words=${last.firstOrNull()?.split(' ')?.size ?: 0} " +
                    "near=${heyPhoneNearMiss(last)} loud=$loudHeard error=$error opened_microphone=$openedMicrophone on_device=$onDevice"
            )
            onSteadyEnd(this, error)
        }

        override fun onResults(results: Bundle?) {
            if (!isCurrent) return
            val heard = recognizedWords(results)
            val said = heyPhoneSaid(heard)
            if (said != null && onHeyPhone(said)) return
            if (sound != null) {
                check(results)
                over(null)
                return
            }
            logLong(null)
            Log.w(HEY_PHONE_TAG, "not_it words=${heard.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(heard)}")
            onEnd(null)
        }

        override fun onError(error: Int) {
            if (!isCurrent) return
            if (sound != null) {
                over(error)
                return
            }
            logLong(error)
            if (heyPhoneRetryMs(error) != heyPhoneRetryMs(null)) Log.w(HEY_PHONE_TAG, "error code=$error")
            onEnd(error)
        }

        override fun onReadyForSpeech(params: Bundle?) {
            isReady = true
            sound?.onReady()
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) {
            if (!isLoud && rmsdB >= LOUD_DB) loudMoments++
            isLoud = if (isLoud) rmsdB > QUIET_DB else rmsdB >= LOUD_DB
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /** What 8.10.134 to 8.10.138 left on the phone. */
    private fun removeOldHeyPhone(context: Context) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.deleteNotificationChannel("hey_phone_listening")
        notifications.deleteNotificationChannel("hey_phone_heard")
        context.deleteSharedPreferences("wake_word")
    }

    fun isMicrophoneAllowed(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

internal const val EAR_RATE = 16_000

/** Sound is passed on in pieces of a tenth of a second. */
private const val PIECE_SAMPLES = EAR_RATE / 10
private const val PIECES_KEPT = 25
private const val PIECES_A_MINUTE = 600
private const val STUCK_PIECES = 300
private const val LOUD_LEVEL = 0.05f
private const val QUIET_LEVEL = 0.025f

/** 16-bit samples, low byte first. */
internal fun soundBytes(samples: ShortArray) = ByteArray(samples.size * 2) { i ->
    (samples[i / 2].toInt() shr (if (i % 2 == 0) 0 else 8)).toByte()
}

/** The last pieces of sound, so that nothing said between two sessions of the recognizer is lost. */
internal class SoundRing(private val size: Int) {
    private val pieces = ArrayDeque<ByteArray>()

    fun add(piece: ByteArray) {
        pieces.addLast(piece)
        if (pieces.size > size) pieces.removeFirst()
    }

    fun all(): List<ByteArray> = pieces.toList()
}

/**
 * A recording that appeared as a session began was the recognizer's own microphone only if it ended when the recognizer was
 * cancelled; one that is still going belongs to another app (the user 2026-12-07: another app's recording made the app leave
 * the steady microphone, and the microphone went on and off from then on).
 */
internal fun recognizerOpenedMicrophone(seenAtStart: Set<Int>, stillRecording: Set<Int>): Boolean =
    seenAtStart.none { it in stillRecording }

/**
 * Whether this phone's recognizer takes sound from the app. Android has no way to ask: one that does not refuses, or opens
 * the microphone itself.
 */
internal class SteadyCheck {
    private var refusals = 0

    /** True when it has to go back to the recognizer's own microphone. Twice in a row: once can be an accident. */
    fun fails(words: Boolean, openedMicrophone: Boolean, error: Int?): Boolean {
        refusals = if (openedMicrophone || !words && error in REFUSALS) refusals + 1 else 0
        return refusals >= 2
    }

    private companion object {
        val REFUSALS = setOf(
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
        )
    }
}

/** Sound on its way to the recognizer, which reads it from [source]. */
internal class HeyPhoneSound(before: List<ByteArray>) {
    private val pipe = ParcelFileDescriptor.createPipe()
    private val pieces = LinkedBlockingQueue<ByteArray>(before)
    private val begun = AtomicBoolean(false)

    @Volatile
    private var over = false

    /** Open until [onReady]: the recognizer gets its own copy only some time after it was asked to listen. */
    val source: ParcelFileDescriptor get() = pipe[0]

    /** The recognizer has not read for half a minute. */
    val isStuck: Boolean get() = pieces.size > STUCK_PIECES

    fun add(piece: ByteArray) {
        if (!over) pieces.add(piece)
    }

    /** From now on the recognizer gets the sound, first what was kept for it. */
    fun begin() {
        if (!begun.compareAndSet(false, true)) return
        // Writing waits when the recognizer is not reading, and the microphone must not.
        thread(name = "hey-phone-sound", isDaemon = true) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    while (true) {
                        val piece = pieces.take()
                        if (piece.isEmpty()) break
                        out.write(piece)
                    }
                }
            }
        }
    }

    /** The recognizer has its own copy now; with ours closed, writing ends when it stops reading (as in Chrome). */
    fun onReady() {
        runCatching { pipe[0].close() }
        begin()
    }

    fun close() {
        over = true
        pieces.add(ByteArray(0))
        runCatching { pipe[0].close() }
        // A sound that never began has nobody else to close it.
        if (begun.compareAndSet(false, true)) runCatching { pipe[1].close() }
    }
}

/**
 * The microphone, open all the time without a break, as in Google Chrome's speech recognition. [onOpen] when it is open,
 * [onLost] with why it gives no sound any more.
 */
internal class HeyPhoneEar(private val onOpen: () -> Unit, private val onLost: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val ring = SoundRing(PIECES_KEPT)
    private var listener: HeyPhoneSound? = null

    @Volatile
    private var open = true

    @Volatile
    private var microphone: AudioRecord? = null

    /** Null until it is open. */
    val audioSessionId: Int? get() = microphone?.audioSessionId

    private val begun = SystemClock.elapsedRealtime()
    val seconds: Long get() = (SystemClock.elapsedRealtime() - begun) / 1_000

    /** How often it became loud, as when someone speaks close by. */
    @Volatile
    var loudMoments = 0
        private set

    init {
        thread(name = "hey-phone-ear") { listen() }
    }

    /** Everything from a moment ago on, for one session of the recognizer. Only the last one connected gets it. */
    fun connect(): HeyPhoneSound = synchronized(ring) { HeyPhoneSound(ring.all()).also { listener = it } }

    fun close() {
        open = false
        // Ends the read that is waiting, so that the microphone is free at once.
        runCatching { microphone?.stop() }
    }

    private fun lost(why: String) {
        if (open) main.post { if (open) onLost(why) }
    }

    private fun listen() {
        val record = openMicrophone()
        if (record == null) {
            lost("not_opened")
            return
        }
        microphone = record
        try {
            record.startRecording()
            main.post { if (open) onOpen() }
            val samples = ShortArray(PIECE_SAMPLES)
            var pieces = 0
            var silent = 0
            var isLoud = false
            var loudest = 0f
            while (open) {
                val count = record.read(samples, 0, samples.size)
                if (count <= 0) {
                    lost("read=$count")
                    break
                }
                val level = levelOf(samples, count)
                loudest = maxOf(loudest, level)
                if (!isLoud && level >= LOUD_LEVEL) loudMoments++
                isLoud = if (isLoud) level > QUIET_LEVEL else level >= LOUD_LEVEL
                silent = if (level == 0f) silent + 1 else 0
                if (silent >= PIECES_A_MINUTE) {
                    lost("silent")
                    break
                }
                val bytes = soundBytes(samples.copyOf(count))
                synchronized(ring) {
                    ring.add(bytes)
                    listener?.add(bytes)
                }
                if (++pieces % PIECES_A_MINUTE == 0) {
                    val muted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) record.activeRecordingConfiguration?.isClientSilenced else null
                    Log.w(HEY_PHONE_TAG, "ear_minute loudest=${"%.4f".format(Locale.US, loudest)} muted=$muted")
                    loudest = 0f
                }
            }
        } catch (e: Exception) {
            lost(e.javaClass.simpleName)
        } finally {
            microphone = null
            runCatching { record.stop() }
            record.release()
        }
    }

    private fun levelOf(samples: ShortArray, count: Int): Float {
        var sum = 0f
        for (i in 0 until count) {
            val sample = samples[i] / 32_768f
            sum += sample * sample
        }
        return sqrt(sum / count)
    }

    /** MIC: on the user's phone every recording that was not understood was made with VOICE_RECOGNITION. */
    @SuppressLint("MissingPermission")
    private fun openMicrophone(): AudioRecord? {
        val smallest = AudioRecord.getMinBufferSize(EAR_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                EAR_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(smallest, PIECE_SAMPLES * 2 * 8)
            )
        }.getOrNull() ?: return null
        if (record.state == AudioRecord.STATE_INITIALIZED) return record
        record.release()
        return null
    }
}
