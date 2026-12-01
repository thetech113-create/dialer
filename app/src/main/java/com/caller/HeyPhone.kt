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
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

internal const val HEY_PHONE_TAG = "HeyPhone"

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

    /** The microphone stays open instead of going on and off. Its own switch until it has proved itself on the user's phone. */
    fun isSteady(context: Context): Boolean = prefs(context).getBoolean("steady", false)

    fun setSteady(context: Context, on: Boolean) = prefs(context).edit().putBoolean("steady", on).apply()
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

/** The recognizer does not take sound from the app. Twice in a row: once can be an accident. */
internal class SteadyCheck {
    private var refusals = 0

    /** True when it has to go back to the recognizer's own microphone. */
    fun fails(words: Boolean, error: Int?): Boolean {
        refusals = if (!words && error in REFUSALS) refusals + 1 else 0
        return refusals >= 2
    }

    private companion object {
        val REFUSALS = setOf(SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
    }
}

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

    // Only with the steady microphone.
    private var ear: HeyPhoneEar? = null
    private var steadyLost = false
    private var steadyCheck = SteadyCheck()
    private var notBefore = 0L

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

    /** After the switch for the steady microphone was changed. */
    fun onSteadySwitched() {
        stop()
        restart()
    }

    /** After a switch or the screen was changed, and whenever the app comes to the front. */
    fun restart() {
        steadyLost = false
        steadyCheck = SteadyCheck()
        // The open microphone stays open, also from this app to another one.
        if (ear != null && isOnDuty()) return
        stop()
        val context = front ?: service ?: return
        if (!isOnDuty()) return
        val available = SpeechRecognizer.isRecognitionAvailable(context)
        Log.w(
            HEY_PHONE_TAG,
            "on in_app=${front != null} recognizer=$available microphone=${isMicrophoneAllowed(context)} steady=${usesSteady(context)}"
        )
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

    private fun usesSteady(context: Context) =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !steadyLost && HeyPhoneSetting.isSteady(context)

    /** Not at once: the screen that comes next may need the microphone itself. */
    private fun restartSoon() {
        if (ear != null && isOnDuty()) return
        stop()
        handler.postDelayed(::restart, 1_000)
    }

    private fun stop() {
        handler.removeCallbacksAndMessages(null)
        ear?.close()
        ear = null
        closeSession()
    }

    private fun closeSession() {
        session?.sound?.close()
        session = null
        recognizer?.destroy()
        recognizer = null
    }

    private fun listen() {
        val context = front ?: service ?: return
        val audio = context.getSystemService(AudioManager::class.java)
        val steady = usesSteady(context)
        val reason = heyPhoneWaitReason(
            locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            audioMode = audio.mode,
            musicActive = audio.isMusicActive,
            // In other apps it must not take the microphone from a voice message or a video; with the steady one nowhere.
            otherRecording = (front == null || steady) &&
                audio.activeRecordingConfigurations.any { it.clientAudioSessionId != ear?.audioSessionId }
        )
        if (reason != waiting) Log.w(HEY_PHONE_TAG, "waiting=$reason")
        waiting = reason
        if (reason != null) {
            if (ear != null) stop()
            handler.postDelayed(::listen, 1_000)
            return
        }
        if (steady) {
            keepSteady(context)
            return
        }
        startSession(context, null)
    }

    /** Comes back every second: to let go of the microphone when something else needs it, and to start the next session. */
    private fun keepSteady(context: Context) {
        val microphone = ear ?: HeyPhoneEar(::onEarLost).also { ear = it }
        if (session?.sound?.isStuck == true) session?.over(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        // Not the screen's context: the session may outlive that screen.
        if (ear != null && session == null && SystemClock.elapsedRealtime() >= notBefore) {
            // Without room for another pipe it tries again in a second.
            runCatching { microphone.connect() }.getOrNull()?.let { startSession(context.applicationContext, it) }
        }
        if (ear != null) handler.postDelayed(::listen, 1_000)
    }

    private fun startSession(context: Context, sound: HeyPhoneSound?) {
        val listener = Session(sound)
        session = listener
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(listener)
            startListening(
                if (sound != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) steadyIntent(sound) else speechIntent()
            )
        }
    }

    /** One long session on the app's own sound: the way "long" of [HeyPhoneTrial], which understood the user. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun steadyIntent(sound: HeyPhoneSound): Intent = speechIntent()
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, sound.source)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, EAR_RATE)
        .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)

    private fun onEarLost(why: String) {
        Log.w(HEY_PHONE_TAG, "ear_lost $why")
        leaveSteady()
    }

    /** Back to the recognizer's own microphone, until the app is opened or the screen comes on again. */
    private fun leaveSteady() {
        steadyLost = true
        stop()
        handler.postDelayed(::listen, 1_000)
    }

    private fun onEnd(error: Int?) {
        val ended = session
        if (ended?.sound == null) {
            stop()
            heyPhoneRetryMs(error)?.let { handler.postDelayed(::listen, it) }
            return
        }
        // The microphone stays open; the next session starts in keepSteady, with the sound from before.
        closeSession()
        notBefore = SystemClock.elapsedRealtime() + (heyPhoneRetryMs(error) ?: 5_000L)
        if (steadyCheck.fails(words = ended.hadWords, error = error)) {
            Log.w(HEY_PHONE_TAG, "steady_refused")
            leaveSteady()
        }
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
    private class Session(val sound: HeyPhoneSound? = null) : RecognitionListener {
        private val isCurrent get() = session === this
        private val begun = SystemClock.elapsedRealtime()
        private var last = emptyList<String>()
        val hadWords get() = last.isNotEmpty()

        private fun remember(bundle: Bundle?): List<String> =
            recognizedWords(bundle).filter { it.isNotBlank() }.also { if (it.isNotEmpty()) last = it }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isCurrent && isHeyPhone(remember(partialResults))) onHeyPhone()
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            if (isCurrent && isHeyPhone(remember(segmentResults))) onHeyPhone()
        }

        override fun onEndOfSegmentedSession() = over(null)

        /** The end of a session on the app's own sound. */
        fun over(error: Int?) {
            if (!isCurrent) return
            Log.w(
                HEY_PHONE_TAG,
                "steady_end seconds=${(SystemClock.elapsedRealtime() - begun) / 1_000} " +
                    "words=${last.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(last)} error=$error"
            )
            onEnd(error)
        }

        override fun onResults(results: Bundle?) {
            if (!isCurrent) return
            val heard = recognizedWords(results)
            if (isHeyPhone(heard)) {
                onHeyPhone()
                return
            }
            if (sound != null) {
                remember(results)
                over(null)
                return
            }
            Log.w(HEY_PHONE_TAG, "not_it words=${heard.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(heard)}")
            onEnd(null)
        }

        override fun onError(error: Int) {
            if (!isCurrent) return
            if (sound != null) {
                over(error)
                return
            }
            if (heyPhoneRetryMs(error) != heyPhoneRetryMs(null)) Log.w(HEY_PHONE_TAG, "error code=$error")
            onEnd(error)
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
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
