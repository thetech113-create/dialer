package com.caller

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.sqrt

internal const val EAR_RATE = 16_000

/** Sound is looked at in pieces of a tenth of a second. */
private const val PIECE_SAMPLES = EAR_RATE / 10
private const val PIECES_KEPT = 12
private const val PIECES_A_MINUTE = 600
private const val SILENT_PIECES = 50

/**
 * Notices on the phone when someone starts and stops speaking, from how loud each tenth of a second is, and from how loud its
 * sharp part is: a fan hums low, speech does not. Measured on computer voices: all 56 noticed in a quiet room and next to a
 * fan (the loudness alone: 24 of 56 next to a loud fan).
 */
internal class SpeechGate {
    private val levels = ArrayDeque<Float>()
    private val sharpLevels = ArrayDeque<Float>()
    private var loud = 0
    private var quiet = QUIET_TO_BEGIN
    private var length = 0
    private var ready = true
    private var speaking = false

    /** How loud the room itself is. */
    var floor = 0f
        private set

    /** True while someone speaks; [level] and [sharp] are the next tenth of a second (1 = full scale). */
    fun next(level: Float, sharp: Float): Boolean {
        floor = floorOf(levels, level)
        val isLoud = level > maxOf(1.5f * floor, QUIETEST_SPEECH) || sharp > maxOf(1.3f * floorOf(sharpLevels, sharp), QUIETEST_SHARP)
        loud = if (isLoud) loud + 1 else 0
        quiet = if (isLoud) 0 else quiet + 1
        if (speaking) {
            length++
            if (quiet >= QUIET_TO_END || length >= LONGEST) {
                speaking = false
                ready = false
            }
        } else {
            if (quiet >= QUIET_TO_BEGIN) ready = true
            if (ready && loud >= LOUD_TO_BEGIN) {
                speaking = true
                length = 1
            }
        }
        return speaking
    }

    private fun floorOf(last: ArrayDeque<Float>, level: Float): Float {
        last.addLast(level)
        if (last.size > FLOOR_PIECES) last.removeFirst()
        return last.sorted()[last.size / 5]
    }

    private companion object {
        const val FLOOR_PIECES = 50
        const val QUIETEST_SPEECH = 0.0015f
        const val QUIETEST_SHARP = 0.0006f
        const val LOUD_TO_BEGIN = 2
        const val QUIET_TO_BEGIN = 3
        const val QUIET_TO_END = 8
        const val LONGEST = 50
    }
}

/**
 * Whether the phone's recognizer really takes the sound the app hands it. Android has no way to ask: a recognizer that does
 * not know how opens the microphone itself, or hears nothing.
 */
internal class OwnSoundCheck(works: Boolean) {
    var works = works
        private set
    var failed = false
        private set
    private var refused = 0
    private var withoutWords = 0

    fun sessionOver(words: Boolean, openedMicrophone: Boolean, error: Int?) {
        when {
            words && !openedMicrophone -> {
                works = true
                refused = 0
            }
            // Once it has worked, a single odd answer says nothing.
            openedMicrophone || error in REFUSALS -> if (++refused >= (if (works) 4 else 2)) failed = true
            !works && (error == null || error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) ->
                if (++withoutWords >= 6) failed = true
        }
    }

    private companion object {
        val REFUSALS = setOf(SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
    }
}

/** One sentence on its way to the recognizer, which reads it from [source]. */
internal class HeyPhoneSound(before: List<ByteArray>) {
    private val pipe = ParcelFileDescriptor.createPipe()
    private val pieces = LinkedBlockingQueue<ByteArray>(before)

    /** Open until [close]: the recognizer gets its own copy only some time after it was asked to listen. */
    val source: ParcelFileDescriptor get() = pipe[0]

    init {
        // Writing waits when the recognizer is not reading yet, and the microphone must not.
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

    fun add(piece: ByteArray) {
        pieces.add(piece)
    }

    /** Nothing more comes; the recognizer then gives its result. */
    fun finish() {
        pieces.add(ByteArray(0))
    }

    fun close() {
        finish()
        runCatching { pipe[0].close() }
    }
}

/** The microphone, open all the time without a break. [onSpeech] gets each sentence, [onLost] why it gives no sound. */
internal class HeyPhoneEar(private val onSpeech: (HeyPhoneSound) -> Unit, private val onLost: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var open = true

    @Volatile
    private var microphone: AudioRecord? = null

    val audioSessionId: Int? get() = microphone?.audioSessionId

    init {
        thread(name = "hey-phone-ear") { listen() }
    }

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
        var sound: HeyPhoneSound? = null
        try {
            record.startRecording()
            val gate = SpeechGate()
            val before = ArrayDeque<ByteArray>()
            val samples = ShortArray(PIECE_SAMPLES)
            var pieces = 0
            var silent = 0
            var loudest = 0f
            var sentences = 0
            while (open) {
                val count = record.read(samples, 0, samples.size)
                if (count <= 0) {
                    lost("read=$count")
                    break
                }
                val level = levelOf(count) { samples[it] / 32_768f }
                val sharp = levelOf(count) { (samples[it] - 0.95f * (if (it > 0) samples[it - 1] else samples[0])) / 32_768f }
                loudest = maxOf(loudest, level)
                silent = if (level == 0f) silent + 1 else 0
                if (silent >= SILENT_PIECES) {
                    lost("silent")
                    break
                }
                val bytes = bytesOf(samples, count)
                before.addLast(bytes)
                if (before.size > PIECES_KEPT) before.removeFirst()

                val speaking = gate.next(level, sharp)
                val current = sound
                if (speaking && current == null) {
                    sentences++
                    val begun = HeyPhoneSound(before.toList())
                    sound = begun
                    main.post { if (open) onSpeech(begun) else begun.close() }
                } else if (current != null) {
                    current.add(bytes)
                    if (!speaking) {
                        current.finish()
                        sound = null
                    }
                }
                if (++pieces % PIECES_A_MINUTE == 0) {
                    val muted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) record.activeRecordingConfiguration?.isClientSilenced else null
                    Log.w(
                        HEY_PHONE_TAG,
                        "minute room=${"%.4f".format(Locale.US, gate.floor)} loudest=${"%.4f".format(Locale.US, loudest)} sentences=$sentences muted=$muted"
                    )
                    loudest = 0f
                    sentences = 0
                }
            }
        } catch (e: Exception) {
            // The phone took the microphone away, or has no room for another sentence.
            lost(e.javaClass.simpleName)
        } finally {
            sound?.close()
            microphone = null
            runCatching { record.stop() }
            record.release()
        }
    }

    private inline fun levelOf(count: Int, sample: (Int) -> Float): Float {
        var sum = 0f
        for (i in 0 until count) sample(i).let { sum += it * it }
        return sqrt(sum / count)
    }

    private fun bytesOf(samples: ShortArray, count: Int) = ByteArray(count * 2) { i ->
        (samples[i / 2].toInt() shr (if (i % 2 == 0) 0 else 8)).toByte()
    }

    /** The caller has checked the microphone permission. */
    @SuppressLint("MissingPermission")
    private fun openMicrophone(): AudioRecord? {
        val smallest = AudioRecord.getMinBufferSize(EAR_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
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
