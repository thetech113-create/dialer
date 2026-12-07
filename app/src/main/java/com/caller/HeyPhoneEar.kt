package com.caller

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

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
