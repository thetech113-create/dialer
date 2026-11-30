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
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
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

/** Not during calls, and not over music, which the recognizer would stop. */
internal fun mayListenForHeyPhone(locked: Boolean, audioMode: Int, musicActive: Boolean): Boolean =
    !locked && audioMode == AudioManager.MODE_NORMAL && !musicActive

/** How long to wait before listening again after [error] (null = it wrote something); null = when the app is opened again. */
internal fun heyPhoneRetryMs(error: Int?): Long? = when (error) {
    null, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 300L
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> null
    else -> 5_000L
}

/**
 * Opens the assistant when the user says "Hey Phone" while [activity] is in front. It listens with the phone's own speech
 * recognizer, as the assistant does: the offline engine it had before wrote "here for" for this user's "Hey Phone".
 */
internal class HeyPhone(private val activity: ComponentActivity) : DefaultLifecycleObserver {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var session: Session? = null

    override fun onCreate(owner: LifecycleOwner) = removeOldHeyPhone()

    override fun onResume(owner: LifecycleOwner) = restart()

    override fun onPause(owner: LifecycleOwner) = stop()

    /** After the switch was changed, and whenever the app comes to the front. */
    fun restart() {
        stop()
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !HeyPhoneSetting.isOn(activity)) return
        Log.w(HEY_PHONE_TAG, "on recognizer=${SpeechRecognizer.isRecognitionAvailable(activity)} microphone=${isMicrophoneAllowed(activity)}")
        if (SpeechRecognizer.isRecognitionAvailable(activity) && isMicrophoneAllowed(activity)) listen()
    }

    private fun stop() {
        handler.removeCallbacksAndMessages(null)
        session = null
        recognizer?.destroy()
        recognizer = null
    }

    private fun listen() {
        val audio = activity.getSystemService(AudioManager::class.java)
        val locked = activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!mayListenForHeyPhone(locked, audio.mode, audio.isMusicActive)) {
            handler.postDelayed(::listen, 1_000)
            return
        }
        val listener = Session()
        session = listener
        recognizer = SpeechRecognizer.createSpeechRecognizer(activity).apply {
            setRecognitionListener(listener)
            startListening(speechIntent())
        }
    }

    private fun onEnd(error: Int?) {
        stop()
        heyPhoneRetryMs(error)?.let { handler.postDelayed(::listen, it) }
    }

    private fun onHeyPhone() {
        Log.w(HEY_PHONE_TAG, "heard")
        stop()
        activity.startActivity(Intent(activity, AssistantActivity::class.java))
    }

    /** The answers for one time of listening; they are ignored once it is over. */
    private inner class Session : RecognitionListener {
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
    private fun removeOldHeyPhone() {
        val notifications = activity.getSystemService(NotificationManager::class.java)
        notifications.deleteNotificationChannel("hey_phone_listening")
        notifications.deleteNotificationChannel("hey_phone_heard")
        activity.deleteSharedPreferences("wake_word")
    }

    companion object {
        fun isMicrophoneAllowed(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}
