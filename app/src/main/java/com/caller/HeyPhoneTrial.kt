package com.caller

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.sqrt

private const val TRIAL_TAG = "HeyPhoneTrial"
private const val TRIAL_RATE = 16_000
private const val RECORD_SECONDS = 3
private const val PIECE_BYTES = TRIAL_RATE / 10 * 2
private const val LOUD = 16_000

/** One way of handing a recording to the phone's recognizer. Each differs in what may decide whether it understands. */
internal data class SoundWay(
    val name: String,
    val segmented: Boolean,
    val louder: Boolean = false,
    val silenceAfter: Boolean = false,
    val offline: Boolean = false,
    val onDevice: Boolean = false
)

internal val soundWays = listOf(
    SoundWay("long", segmented = true),
    SoundWay("long+silence", segmented = true, silenceAfter = true),
    SoundWay("long+louder+silence", segmented = true, louder = true, silenceAfter = true),
    SoundWay("single", segmented = false),
    SoundWay("single+silence", segmented = false, silenceAfter = true),
    SoundWay("single+louder+silence", segmented = false, louder = true, silenceAfter = true),
    SoundWay("single+louder+silence+offline", segmented = false, louder = true, silenceAfter = true, offline = true),
    SoundWay("single+louder+silence+on_device", segmented = false, louder = true, silenceAfter = true, onDevice = true)
)

internal data class TrialResult(
    val recording: String,
    val way: String,
    val heard: String,
    val error: Int?,
    /** The recognizer opened the microphone instead of taking the recording, so its words prove nothing. */
    val openedMicrophone: Boolean
) {
    val understood: Boolean get() = !openedMicrophone && isHeyPhone(listOf(heard))
}

internal fun trialSummary(results: List<TrialResult>): String {
    val good = results.filter { it.understood }
    val names = good.joinToString(", ") { "${it.recording} ${it.way}" }
    return "${good.size} of ${results.size} understood" + if (good.isEmpty()) "" else ": $names"
}

/** The loudest sample becomes half of full scale; a recording that is louder already stays as it is. */
internal fun louder(samples: ShortArray): ShortArray {
    val loudest = samples.maxOfOrNull { abs(it.toInt()) } ?: 0
    if (loudest == 0 || loudest >= LOUD) return samples
    return ShortArray(samples.size) { (samples[it] * LOUD / loudest).toShort() }
}

/** 16-bit samples, low byte first. */
internal fun soundBytes(samples: ShortArray) = ByteArray(samples.size * 2) { i ->
    (samples[i / 2].toInt() shr (if (i % 2 == 0) 0 else 8)).toByte()
}

/** How loud a recording is, for the log. */
private fun loudness(samples: ShortArray): String {
    val rms = sqrt(samples.sumOf { it.toDouble() * it } / samples.size.coerceAtLeast(1)) / 32_768
    return "rms=${"%.4f".format(java.util.Locale.US, rms)} loudest=${samples.maxOfOrNull { abs(it.toInt()) } ?: 0}"
}

/** What the recognizer wrote in one go, and the error that ended it. */
private class Heard(val words: String, val error: Int?)

/**
 * Finds out which way of handing sound to the phone's recognizer it understands: "Hey Phone" is said once to the recognizer
 * itself and recorded twice, and the recordings are played to it in every way. Nothing is saved; the sound is only in memory.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class HeyPhoneTrial(private val context: Context, private val show: (String) -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)

    suspend fun run(): String {
        val sources = listOf(
            "phone" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
            "mic" to MediaRecorder.AudioSource.MIC
        )
        prepare(1)
        show(SAY_IT)
        val direct = listen(speechIntent(), onDevice = false)
        Log.w(TRIAL_TAG, "direct heard=\"${direct.words}\" error=${direct.error}")

        val recordings = sources.mapIndexed { i, (name, source) ->
            prepare(i + 2)
            show(SAY_IT)
            val samples = record(source)
            Log.w(TRIAL_TAG, "recording=$name seconds=${samples.size / TRIAL_RATE.toFloat()} ${loudness(samples)}")
            name to samples
        }

        val results = ArrayList<TrialResult>()
        val all = recordings.size * soundWays.size
        for ((name, samples) in recordings) for (way in soundWays) {
            show("Testing ${results.size + 1} of $all. You do not need to speak.")
            val result = play(name, samples, way)
            Log.w(
                TRIAL_TAG,
                "recording=$name way=${way.name} heard=\"${result.heard}\" error=${result.error} " +
                    "opened_microphone=${result.openedMicrophone} understood=${result.understood}"
            )
            results += result
        }
        val summary = trialSummary(results)
        Log.w(TRIAL_TAG, "summary direct=${isHeyPhone(listOf(direct.words))} $summary")
        return "You spoke to the recognizer: “${direct.words.ifBlank { "nothing heard" }}”\n\nRecordings: $summary"
    }

    private suspend fun prepare(number: Int) {
        show("$number of 3: get ready to say “Hey Phone”…")
        delay(1_500)
    }

    @SuppressLint("MissingPermission")
    private suspend fun record(source: Int): ShortArray = withContext(Dispatchers.IO) {
        val samples = ShortArray(TRIAL_RATE * RECORD_SECONDS)
        val smallest = AudioRecord.getMinBufferSize(TRIAL_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(
            source, TRIAL_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(smallest, PIECE_BYTES * 8)
        )
        var done = 0
        try {
            record.startRecording()
            while (done < samples.size) {
                val count = record.read(samples, done, minOf(TRIAL_RATE / 10, samples.size - done))
                if (count <= 0) break
                done += count
            }
        } finally {
            runCatching { record.stop() }
            record.release()
        }
        samples.copyOf(done)
    }

    private suspend fun play(name: String, samples: ShortArray, way: SoundWay): TrialResult = coroutineScope {
        if (way.onDevice && !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            return@coroutineScope TrialResult(name, way.name, "", SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, false)
        }
        val sound = soundBytes(if (way.louder) louder(samples) else samples) +
            ByteArray(if (way.silenceAfter) TRIAL_RATE * 2 * 3 / 2 else 0)
        val pipe = ParcelFileDescriptor.createPipe()
        // In real time, as from a microphone. A thread of its own: a recognizer that does not read must not hold up the test.
        val over = AtomicBoolean(false)
        thread(name = "hey-phone-trial", isDaemon = true) {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    var at = 0
                    while (at < sound.size && !over.get()) {
                        val count = minOf(PIECE_BYTES, sound.size - at)
                        out.write(sound, at, count)
                        at += count
                        Thread.sleep(100)
                    }
                }
            }
        }
        var openedMicrophone = false
        val watching = launch {
            delay(1_000)
            openedMicrophone = audio.activeRecordingConfigurations.isNotEmpty()
        }
        val intent = speechIntent()
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, TRIAL_RATE)
        if (way.segmented) intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        if (way.offline) intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        try {
            val heard = listen(intent, way.onDevice)
            TrialResult(name, way.name, heard.words, heard.error, openedMicrophone)
        } finally {
            watching.cancel()
            over.set(true)
            runCatching { pipe[0].close() }
        }
    }

    private suspend fun listen(intent: Intent, onDevice: Boolean): Heard {
        var words = ""
        var recognizer: SpeechRecognizer? = null
        try {
            val error = withTimeoutOrNull(12_000) {
                suspendCancellableCoroutine<Int?> { over ->
                    fun take(bundle: Bundle?) {
                        recognizedWords(bundle).firstOrNull { it.isNotBlank() }?.let { words = it }
                    }

                    fun end(error: Int?) {
                        if (over.isActive) over.resume(error)
                    }
                    recognizer = (
                        if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                        else SpeechRecognizer.createSpeechRecognizer(context)
                        ).apply {
                        setRecognitionListener(object : RecognitionListener {
                            override fun onPartialResults(partialResults: Bundle?) = take(partialResults)
                            override fun onSegmentResults(segmentResults: Bundle) = take(segmentResults)
                            override fun onEndOfSegmentedSession() = end(null)
                            override fun onResults(results: Bundle?) {
                                take(results)
                                end(null)
                            }

                            override fun onError(error: Int) = end(error)
                            override fun onReadyForSpeech(params: Bundle?) = Unit
                            override fun onBeginningOfSpeech() = Unit
                            override fun onRmsChanged(rmsdB: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEndOfSpeech() = Unit
                            override fun onEvent(eventType: Int, params: Bundle?) = Unit
                        })
                        startListening(intent)
                    }
                }
                    // A finished run without an error is told apart from one that never ended.
                    ?: FINISHED
            }
            return Heard(words, if (error == FINISHED) null else error ?: NEVER_ENDED)
        } finally {
            recognizer?.destroy()
            // The recognizer needs a moment before it can listen again.
            delay(400)
        }
    }

    private companion object {
        const val SAY_IT = "Say “Hey Phone” now"
        const val FINISHED = -1
        const val NEVER_ENDED = -2
    }
}

/** "Test Hey Phone": says what to do, then shows which ways understood. "Hey Phone" itself is off while it is open. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
internal fun HeyPhoneTrialDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var text by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        text = runCatching { HeyPhoneTrial(context.applicationContext) { text = it }.run() }
            .getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.e(TRIAL_TAG, "failed ${it.javaClass.simpleName}: ${it.message}")
                "The test could not run: ${it.javaClass.simpleName}"
            }
        done = true
    }
    DisposableEffect(owner) {
        HeyPhone.onAssistant(open = true)
        // "Hey Phone" starts again whenever the app comes to the front, so the test ends when it is left.
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) onClose() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            HeyPhone.onAssistant(open = false)
        }
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Test Hey Phone") },
        text = {
            val view = LocalView.current
            DisposableEffect(view) {
                view.keepScreenOn = true
                onDispose { view.keepScreenOn = false }
            }
            Column(modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(text)
                if (done) Text("\nNow use Copy Logs and send the log.")
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(if (done) "Done" else "Cancel") } }
    )
}
