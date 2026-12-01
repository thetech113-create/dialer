package com.caller

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.activity.ComponentActivity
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
        stop()
        val context = front ?: service ?: return
        val state = HeyPhoneState(
            on = HeyPhoneSetting.isOn(context),
            inOtherApps = HeyPhoneSetting.isInOtherApps(context),
            appInFront = front != null,
            serviceBound = service != null,
            screenOn = context.getSystemService(PowerManager::class.java).isInteractive,
            assistantOpen = assistantOpen
        )
        if (!heyPhoneRuns(state)) return
        val available = SpeechRecognizer.isRecognitionAvailable(context)
        Log.w(HEY_PHONE_TAG, "on in_app=${state.appInFront} recognizer=$available microphone=${isMicrophoneAllowed(context)}")
        if (available && isMicrophoneAllowed(context)) listen()
    }

    /** Not at once: the screen that comes next may need the microphone itself. */
    private fun restartSoon() {
        stop()
        handler.postDelayed(::restart, 1_000)
    }

    private fun stop() {
        handler.removeCallbacksAndMessages(null)
        session = null
        recognizer?.destroy()
        recognizer = null
    }

    private fun listen() {
        val context = front ?: service ?: return
        val audio = context.getSystemService(AudioManager::class.java)
        val reason = heyPhoneWaitReason(
            locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            audioMode = audio.mode,
            musicActive = audio.isMusicActive,
            // In other apps it must not take the microphone from a voice message or a video.
            otherRecording = front == null && audio.activeRecordingConfigurations.isNotEmpty()
        )
        if (reason != waiting) Log.w(HEY_PHONE_TAG, "waiting=$reason")
        waiting = reason
        if (reason != null) {
            handler.postDelayed(::listen, 1_000)
            return
        }
        val listener = Session()
        session = listener
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(listener)
            startListening(speechIntent())
        }
    }

    private fun onEnd(error: Int?) {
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
    private class Session : RecognitionListener {
        private val isCurrent get() = session === this

        override fun onPartialResults(partialResults: Bundle?) {
            if (isCurrent && isHeyPhone(recognizedWords(partialResults))) onHeyPhone()
        }

        override fun onResults(results: Bundle?) {
            if (!isCurrent) return
            val heard = recognizedWords(results)
            if (isHeyPhone(heard)) {
                onHeyPhone()
                return
            }
            Log.w(HEY_PHONE_TAG, "not_it words=${heard.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(heard)}")
            onEnd(null)
        }

        override fun onError(error: Int) {
            if (!isCurrent) return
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
