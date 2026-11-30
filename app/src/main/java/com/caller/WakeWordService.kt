package com.caller

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

private const val WAKE_TAG = "WakeWordService"
private const val CHANNEL_LISTENING = "hey_phone_listening"
private const val CHANNEL_HEARD = "hey_phone_heard"
private const val LISTENING_ID = 7401
private const val HEARD_ID = 7402
private const val ACTION_TURN_OFF = "TURN_OFF_HEY_PHONE"

/** Sound is looked at in pieces of a tenth of a second. */
private const val PIECE = WAKE_SAMPLE_RATE / 10
private const val PIECES_BETWEEN_CHECKS = 10
private const val PIECES_BETWEEN_LOG_LINES = 100
private const val OPENING_MS = 2_000L

/**
 * Listens for "Hey Phone" while the user has it switched on, and opens the assistant. The microphone is open only while
 * [mayListenForWakeWord] says so; the rest of the time this service waits. Android lets a service use the microphone only
 * when it was started while the app was on screen, so it is started from there (see [startIfOn]) and not after a restart
 * of the phone or of the process.
 */
class WakeWordService : Service() {
    private val lock = Object()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    private val screenChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = synchronized(lock) { lock.notifyAll() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TURN_OFF) {
            WakeWordSetting.set(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            isRunning = true
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            thread(name = "hey-phone") { listen() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running) unregisterReceiver(screenChanges)
        running = false
        isRunning = false
        synchronized(lock) { lock.notifyAll() }
        super.onDestroy()
    }

    private fun enterForeground(): Boolean {
        createChannels()
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            ServiceCompat.startForeground(this, LISTENING_ID, listeningNotification(), type)
            true
        } catch (e: RuntimeException) {
            // Not started from the screen, or the microphone is not allowed any more.
            Log.w(WAKE_TAG, "start_refused ${e.javaClass.simpleName}")
            false
        }
    }

    private fun listen() {
        // Throwable: a phone whose processor the engine is not built for cannot load it at all.
        WakeWordSetting.engineStarting(this)
        val spotter = try {
            // Silence first: the engine has to work before the microphone is opened.
            val taught = WakeWordSetting.taught(this)
            WakeWordSpotter(assets, taught).also {
                it.hears(ShortArray(WAKE_SAMPLE_RATE), WAKE_SAMPLE_RATE)
                Log.w(WAKE_TAG, "engine_ready selfcheck=${it.selfCheck()} taught=${taught.size}")
            }
        } catch (e: Throwable) {
            Log.e(WAKE_TAG, "engine_failed ${e.javaClass.simpleName}: ${e.message}")
            WakeWordSetting.engineFailed(this)
            main.post { stopSelf() }
            return
        }
        WakeWordSetting.engineWorks(this)
        val piece = ShortArray(PIECE)
        while (waitUntilListening()) {
            if (!isMicrophoneAllowed(this)) {
                main.post { stopSelf() }
                break
            }
            val heard = openMicrophone()?.let { microphone -> useMicrophone(microphone, spotter, piece) }
            if (heard == null) pause(OPENING_MS)
            if (heard == true && running) {
                main.post { openAssistant() }
                // The microphone is the assistant's now; the next check sees that it is open.
                pause(OPENING_MS)
            }
        }
        spotter.release()
    }

    /** Listens until "Hey Phone" (true) or until listening is over (false); null when the microphone gives no sound. */
    private fun useMicrophone(microphone: AudioRecord, spotter: WakeWordSpotter, piece: ShortArray): Boolean? {
        try {
            microphone.startRecording()
            var pieces = 0
            while (running) {
                val count = microphone.read(piece, 0, piece.size)
                if (count <= 0) return null
                if (spotter.hears(piece, count)) return true
                if (++pieces % PIECES_BETWEEN_LOG_LINES == 0) logSound(microphone, spotter)
                if (pieces % PIECES_BETWEEN_CHECKS == 0 && !mayListenForWakeWord(state())) return false
            }
            return false
        } catch (e: IllegalStateException) {
            return null
        } finally {
            runCatching { microphone.stop() }
            microphone.release()
        }
    }

    /** Every ten seconds: without this a log cannot tell a muted or quiet microphone from words that were not recognised. */
    private fun logSound(microphone: AudioRecord, spotter: WakeWordSpotter) {
        val muted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) microphone.activeRecordingConfiguration?.isClientSilenced else null
        Log.w(WAKE_TAG, "listening ${spotter.sound} muted=$muted")
    }

    /** Returns when the microphone may be open; false when the service is over. */
    private fun waitUntilListening(): Boolean = synchronized(lock) {
        // The state is read while holding the lock, so a change of the screen between reading and waiting is not missed.
        while (running) {
            val state = state()
            if (mayListenForWakeWord(state)) return true
            lock.wait(wakeWordRecheckMs(state))
        }
        false
    }

    private fun pause(ms: Long) = synchronized(lock) { if (running) lock.wait(ms) }

    private fun state() = WakeWordState(
        screenOn = getSystemService(PowerManager::class.java).isInteractive,
        locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked,
        audioInUse = getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL,
        assistantOpen = AssistantActivity.isOpen || WakeWordTeachActivity.isOpen
    )

    private fun openAssistant() {
        Log.w(WAKE_TAG, "heard")
        runCatching { startActivity(assistantIntent()) }
        // Android may refuse to open a screen over another app without an error: then a notification opens it.
        main.postDelayed({ if (running && !AssistantActivity.isOpen) showHeard() }, OPENING_MS)
    }

    private fun assistantIntent() = Intent(this, AssistantActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun showHeard() {
        val open = PendingIntent.getActivity(this, 1, assistantIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, CHANNEL_HEARD)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("I heard \"Hey Phone\"")
            .setContentText("Tap to speak")
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setTimeoutAfter(10_000)
            .build()
        getSystemService(NotificationManager::class.java).notify(HEARD_ID, notification)
    }

    private fun listeningNotification() = NotificationCompat.Builder(this, CHANNEL_LISTENING)
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle("Say \"Hey Phone\"")
        .setContentText("Listening only while the screen is on and unlocked")
        .setOngoing(true)
        .addAction(
            0, "Turn off",
            PendingIntent.getService(
                this, 2, Intent(this, WakeWordService::class.java).setAction(ACTION_TURN_OFF), PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_LISTENING, "Hey Phone is listening", NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_HEARD, "Hey Phone was heard", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    companion object {
        @Volatile
        var isRunning = false
            private set

        internal fun isMicrophoneAllowed(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** The caller has checked [isMicrophoneAllowed]. */
        @SuppressLint("MissingPermission")
        internal fun openMicrophone(): AudioRecord? {
            val smallest = AudioRecord.getMinBufferSize(WAKE_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val microphone = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    WAKE_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(smallest, PIECE * 8)
                )
            }.getOrNull() ?: return null
            if (microphone.state == AudioRecord.STATE_INITIALIZED) return microphone
            microphone.release()
            return null
        }

        /** Called while the app is on screen: the only time Android lets this service have the microphone. */
        fun startIfOn(context: Context) {
            if (isRunning || !WakeWordSetting.isOn(context) || !isMicrophoneAllowed(context)) return
            if (WakeWordSetting.lastStartEndedTheApp(context)) {
                Log.e(WAKE_TAG, "engine_ended_the_app switched_off")
                WakeWordSetting.engineFailed(context)
                return
            }
            // Not startForegroundService: when Android refuses the microphone, that would crash the app instead.
            runCatching { context.startService(Intent(context, WakeWordService::class.java)) }
                .onFailure { Log.w(WAKE_TAG, "start_failed ${it.javaClass.simpleName}") }
        }

        /** So that it listens for what was just taught. Called while the app is on screen, like [startIfOn]. */
        internal fun restart(context: Context) {
            if (isRunning) {
                stop(context)
                Handler(Looper.getMainLooper()).postDelayed({ startIfOn(context) }, 1_500)
            } else {
                startIfOn(context)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordService::class.java))
        }
    }
}
