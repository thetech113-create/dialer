package com.caller

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.sqrt

internal const val EAR_RATE = 16_000

/** Sound is passed on in pieces of a tenth of a second. */
private const val PIECE_SAMPLES = EAR_RATE / 10
private const val PIECES_KEPT = 25
private const val PIECES_A_MINUTE = 600
private const val SILENT_PIECES = 50
private const val STUCK_PIECES = 300

/** The last pieces of sound, so that nothing said between two sessions of the recognizer is lost. */
internal class SoundRing(private val size: Int) {
    private val pieces = ArrayDeque<ByteArray>()

    fun add(piece: ByteArray) {
        pieces.addLast(piece)
        if (pieces.size > size) pieces.removeFirst()
    }

    fun all(): List<ByteArray> = pieces.toList()
}

/** Sound on its way to the recognizer, which reads it from [source]. */
internal class HeyPhoneSound(before: List<ByteArray>) {
    private val pipe = ParcelFileDescriptor.createPipe()
    private val pieces = LinkedBlockingQueue<ByteArray>(before)

    /** Open until [close]: the recognizer gets its own copy only some time after it was asked to listen. */
    val source: ParcelFileDescriptor get() = pipe[0]

    /** The recognizer has not read for half a minute. */
    val isStuck: Boolean get() = pieces.size > STUCK_PIECES

    init {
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

    @Volatile
    private var over = false

    fun add(piece: ByteArray) {
        if (!over) pieces.add(piece)
    }

    fun close() {
        over = true
        pieces.add(ByteArray(0))
        runCatching { pipe[0].close() }
    }
}

/** The microphone, open all the time without a break. [onLost] says why it gives no sound any more. */
internal class HeyPhoneEar(private val onLost: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val ring = SoundRing(PIECES_KEPT)
    private var listener: HeyPhoneSound? = null

    @Volatile
    private var open = true

    @Volatile
    private var microphone: AudioRecord? = null

    val audioSessionId: Int? get() = microphone?.audioSessionId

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
            val samples = ShortArray(PIECE_SAMPLES)
            var pieces = 0
            var silent = 0
            var loudest = 0f
            while (open) {
                val count = record.read(samples, 0, samples.size)
                if (count <= 0) {
                    lost("read=$count")
                    break
                }
                val level = levelOf(samples, count)
                loudest = maxOf(loudest, level)
                silent = if (level == 0f) silent + 1 else 0
                if (silent >= SILENT_PIECES) {
                    lost("silent")
                    break
                }
                val bytes = soundBytes(samples.copyOf(count))
                synchronized(ring) {
                    ring.add(bytes)
                    listener?.add(bytes)
                }
                if (++pieces % PIECES_A_MINUTE == 0) {
                    Log.w(HEY_PHONE_TAG, "steady_minute loudest=${"%.4f".format(Locale.US, loudest)}")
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

    /** MIC: in the test on the user's phone its recording was understood in 8 of 8 ways, VOICE_RECOGNITION's in 6. */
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
