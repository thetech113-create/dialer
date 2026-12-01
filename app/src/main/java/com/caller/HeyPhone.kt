package com.caller

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

private const val HEY_PHONE_TAG = "HeyPhone"

/**
 * Whether the user switched "Hey Phone" on. Off until then. Not the setting of 8.10.134 to 8.10.138: that one promised that
 * the sound stays on the phone, so it is not a yes to this one.
 */
internal object HeyPhoneSetting {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("hey_phone", Context.MODE_PRIVATE)

    fun isOn(context: Context): Boolean = prefs(context).getBoolean("on", false)

    fun set(context: Context, on: Boolean) = prefs(context).edit().putBoolean("on", on).apply()

    /** Also while this app is closed or behind another one. Its own yes: far more of what is said is then listened to. */
    fun isInOtherApps(context: Context): Boolean = prefs(context).getBoolean("in_other_apps", false)

    fun setInOtherApps(context: Context, on: Boolean) = prefs(context).edit().putBoolean("in_other_apps", on).apply()
}

private const val HEY = "(?:hey|hay|hi|hai|he)"
private const val PHONE = "(?:phone|fone|phon|pone)"
private val heyPhone = Regex("""\b$HEY ?$PHONE\b""")
private val heyOrPhone = Regex("""^$HEY\b|\b$PHONE\b""")

/** True when one of the recognizer's guesses has "Hey Phone" in it. */
internal fun isHeyPhone(heard: List<String>): Boolean = heard.any { heyPhone.containsMatchIn(assistantNameKey(it)) }

/** The best guess when it was nearly "Hey Phone", for the log. Nothing else that was said is written down. */
internal fun heyPhoneNearMiss(heard: List<String>): String? =
    heard.firstOrNull()?.let(::assistantNameKey)?.takeIf { it.split(' ').size <= 3 && heyOrPhone.containsMatchIn(it) }

/** What decides whether "Hey Phone" is on duty at all. */
internal data class HeyPhoneState(
    val on: Boolean,
    val inOtherApps: Boolean,
    val appInFront: Boolean,
    /** Android keeps [HeyPhoneService] running. */
    val serviceBound: Boolean,
    val screenOn: Boolean,
    val assistantOpen: Boolean
)

internal fun heyPhoneRuns(state: HeyPhoneState): Boolean =
    state.on && (state.appInFront || state.inOtherApps && state.serviceBound && state.screenOn && !state.assistantOpen)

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
        if (open) stop() else restartSoon()
    }

    /** After a switch or the screen was changed, and whenever the app comes to the front. */
    fun restart() {
        // A long session goes on, also from this app to another one: the microphone stays open.
        if (session?.isLong == true && isOnDuty()) return
        stop()
        val context = front ?: service ?: return
        if (!isOnDuty()) return
        val available = SpeechRecognizer.isRecognitionAvailable(context)
        Log.w(HEY_PHONE_TAG, "on in_app=${front != null} recognizer=$available microphone=${isMicrophoneAllowed(context)}")
        if (available && isMicrophoneAllowed(context)) listen()
    }

    private fun isOnDuty(): Boolean {
        val context = front ?: service ?: return false
        val state = HeyPhoneState(
            on = HeyPhoneSetting.isOn(context),
            inOtherApps = HeyPhoneSetting.isInOtherApps(context),
            appInFront = front != null,
            serviceBound = service != null,
            screenOn = context.getSystemService(PowerManager::class.java).isInteractive,
            assistantOpen = assistantOpen
        )
        return heyPhoneRuns(state)
    }

    /** Not at once: the screen that comes next may need the microphone itself. */
    private fun restartSoon() {
        if (session?.isLong == true && isOnDuty()) return
        stop()
        handler.postDelayed(::restart, 1_000)
    }

    private fun stop() {
        handler.removeCallbacksAndMessages(null)
        session = null
        recognizer?.destroy()
        recognizer = null
    }

    private fun waitReason(context: Context, otherRecording: Boolean): String? {
        val audio = context.getSystemService(AudioManager::class.java)
        val reason = heyPhoneWaitReason(
            locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            audioMode = audio.mode,
            musicActive = audio.isMusicActive,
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
            stop()
            handler.postDelayed(::listen, 300)
        } else if (waitReason(context, otherRecording = recordings(context) > ownRecordings) != null) {
            stop()
            handler.postDelayed(::listen, 1_000)
        } else {
            handler.postDelayed(::watch, 1_000)
        }
    }

    private fun onEnd(error: Int?) {
        session?.let { if (it.isLong) longCheck.over(it.hadWords, error) }
        stop()
        heyPhoneRetryMs(error)?.let { handler.postDelayed(::listen, it) }
    }

    private fun onHeyPhone() {
        Log.w(HEY_PHONE_TAG, "heard in_app=${front != null}")
        stop()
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
    }

    /** The answers for one time of listening; they are ignored once it is over. */
    private class Session(val isLong: Boolean) : RecognitionListener {
        private val isCurrent get() = session === this
        private val begun = SystemClock.elapsedRealtime()
        private var last = emptyList<String>()
        private var isLoud = false
        var loudMoments = 0
            private set
        val hadWords get() = last.isNotEmpty()
        val seconds get() = (SystemClock.elapsedRealtime() - begun) / 1_000

        private fun check(words: Bundle?) {
            if (!isCurrent) return
            val heard = recognizedWords(words).filter { it.isNotBlank() }
            if (heard.isNotEmpty()) last = heard
            if (isHeyPhone(heard)) onHeyPhone()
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
            logLong(null)
            onEnd(null)
        }

        override fun onResults(results: Bundle?) {
            if (!isCurrent) return
            val heard = recognizedWords(results)
            if (isHeyPhone(heard)) {
                onHeyPhone()
                return
            }
            logLong(null)
            Log.w(HEY_PHONE_TAG, "not_it words=${heard.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(heard)}")
            onEnd(null)
        }

        override fun onError(error: Int) {
            if (!isCurrent) return
            logLong(error)
            if (heyPhoneRetryMs(error) != heyPhoneRetryMs(null)) Log.w(HEY_PHONE_TAG, "error code=$error")
            onEnd(error)
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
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
