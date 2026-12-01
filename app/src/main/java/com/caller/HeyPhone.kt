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

    /** This phone's recognizer takes the sound from the app; see [OwnSoundCheck]. */
    fun takesOwnSound(context: Context): Boolean = prefs(context).getBoolean("takes_own_sound", false)

    fun setTakesOwnSound(context: Context) = prefs(context).edit().putBoolean("takes_own_sound", true).apply()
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
 *
 * The microphone is open all the time ([HeyPhoneEar]) and the recognizer gets only what someone says, from the app. Where the
 * recognizer does not take that, it opens the microphone itself, and then opens it again every few seconds.
 */
internal object HeyPhone {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var session: Session? = null
    private var front: ComponentActivity? = null
    private var service: HeyPhoneService? = null
    private var assistantOpen = false
    private var waiting: String? = null
    private var ear: HeyPhoneEar? = null
    private var earLost = false
    private var ownSound: OwnSoundCheck? = null

    /** Said while the recognizer was still busy with what was said before. */
    private var nextSound: HeyPhoneSound? = null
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

    /** After a switch or the screen was changed, and whenever the app comes to the front. */
    fun restart() {
        earLost = false
        // Already listening: the microphone stays open, also from this app to another one.
        if (ear != null && isOnDuty()) return
        stop()
        val context = front ?: service ?: return
        if (!isOnDuty()) return
        val available = SpeechRecognizer.isRecognitionAvailable(context)
        if (ownSound == null) ownSound = OwnSoundCheck(works = HeyPhoneSetting.takesOwnSound(context))
        Log.w(
            HEY_PHONE_TAG,
            "on in_app=${front != null} recognizer=$available microphone=${isMicrophoneAllowed(context)} " +
                "service=${service != null} own_sound=${usesOwnSound()}"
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
        nextSound?.close()
        nextSound = null
        closeSession()
    }

    private fun closeSession() {
        session?.sound?.close()
        session = null
        recognizer?.destroy()
        recognizer = null
    }

    private fun usesOwnSound() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !earLost && ownSound?.failed == false

    /** Whether someone other than [ear] is recording. */
    private fun isOtherRecording(audio: AudioManager): Boolean {
        val own = ear?.audioSessionId
        return audio.activeRecordingConfigurations.any { it.clientAudioSessionId != own }
    }

    /** With the app's own sound it comes back every second, to let go of the microphone when something else needs it. */
    private fun listen() {
        val context = front ?: service ?: return
        val audio = context.getSystemService(AudioManager::class.java)
        val reason = heyPhoneWaitReason(
            locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            audioMode = audio.mode,
            musicActive = audio.isMusicActive,
            // It must not take the microphone from a voice message, a video or voice typing.
            otherRecording = session == null && (front == null || usesOwnSound()) && isOtherRecording(audio)
        )
        if (reason != waiting) Log.w(HEY_PHONE_TAG, "waiting=$reason")
        waiting = reason
        if (reason != null) {
            stop()
            handler.postDelayed(::listen, 1_000)
        } else if (usesOwnSound()) {
            if (ear == null) ear = HeyPhoneEar(onSpeech = ::onSpeech, onLost = ::onEarLost)
            handler.postDelayed(::listen, 1_000)
        } else {
            startSession(context, null)
        }
    }

    private fun startSession(context: Context, sound: HeyPhoneSound?) {
        val listener = Session(sound)
        session = listener
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(listener)
            startListening(if (sound != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ownSoundIntent(sound) else speechIntent())
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun ownSoundIntent(sound: HeyPhoneSound): Intent = speechIntent()
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, sound.source)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, EAR_RATE)
        .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)

    /** Someone began to speak. */
    private fun onSpeech(sound: HeyPhoneSound) {
        val context = front ?: service
        if (context == null || SystemClock.elapsedRealtime() < notBefore) {
            sound.close()
        } else if (session != null) {
            nextSound?.close()
            nextSound = sound
        } else {
            // Not the screen's context: the sentence may end after that screen is gone.
            startSession(context.applicationContext, sound)
            val begun = session
            val audio = context.getSystemService(AudioManager::class.java)
            handler.postDelayed({ if (session === begun) begun?.openedMicrophone = isOtherRecording(audio) }, 800)
            handler.postDelayed({ begun?.over(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) }, 10_000)
        }
    }

    private fun onEarLost(why: String) {
        Log.w(HEY_PHONE_TAG, "ear_lost $why")
        earLost = true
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
        val context = front ?: service
        val openedMicrophone = ended.openedMicrophone || context != null && isOtherRecording(context.getSystemService(AudioManager::class.java))
        closeSession()
        if (heyPhoneRetryMs(error) != heyPhoneRetryMs(null)) notBefore = SystemClock.elapsedRealtime() + 5_000
        val check = ownSound ?: return
        check.sessionOver(words = ended.words, openedMicrophone = openedMicrophone, error = error)
        if (check.works && context != null) HeyPhoneSetting.setTakesOwnSound(context)
        if (check.failed) {
            Log.w(HEY_PHONE_TAG, "own_sound_refused")
            stop()
            handler.postDelayed(::listen, 300)
            return
        }
        nextSound?.let {
            nextSound = null
            onSpeech(it)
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
    private class Session(val sound: HeyPhoneSound?) : RecognitionListener {
        private val isCurrent get() = session === this
        private var last = emptyList<String>()
        var openedMicrophone = false
        val words get() = last.isNotEmpty()

        /** True when it was "Hey Phone". */
        private fun check(bundle: Bundle?): Boolean {
            val heard = recognizedWords(bundle).filter { it.isNotBlank() }
            if (heard.isNotEmpty()) last = heard
            val found = isCurrent && isHeyPhone(heard)
            if (found) {
                if (sound != null && !openedMicrophone) HeyPhoneSetting.setTakesOwnSound(front ?: service ?: return false)
                onHeyPhone()
            }
            return found
        }

        fun over(error: Int?) {
            if (!isCurrent) return
            if (sound != null || error == null || heyPhoneRetryMs(error) != heyPhoneRetryMs(null)) Log.w(
                HEY_PHONE_TAG,
                "not_it words=${last.firstOrNull()?.split(' ')?.size ?: 0} near=${heyPhoneNearMiss(last)} error=$error " +
                    "own_sound=${sound != null} opened_microphone=$openedMicrophone"
            )
            onEnd(error)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            check(partialResults)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            check(segmentResults)
        }

        override fun onEndOfSegmentedSession() = over(null)

        override fun onResults(results: Bundle?) {
            if (!check(results)) over(null)
        }

        override fun onError(error: Int) = over(error)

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
