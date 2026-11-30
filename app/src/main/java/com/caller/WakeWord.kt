package com.caller

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt

internal const val WAKE_SAMPLE_RATE = 16_000

/** What decides whether the microphone may be open for "Hey Phone". */
internal data class WakeWordState(
    val screenOn: Boolean,
    val locked: Boolean,
    /** A call, or another app talking (the audio mode is not the normal one). */
    val audioInUse: Boolean,
    val assistantOpen: Boolean
)

internal fun mayListenForWakeWord(state: WakeWordState): Boolean =
    state.screenOn && !state.locked && !state.audioInUse && !state.assistantOpen

/** How long to wait before looking again while not listening; 0 = until the screen comes on or is unlocked. */
internal fun wakeWordRecheckMs(state: WakeWordState): Long = if (state.screenOn && !state.locked) 1_000L else 0L

/**
 * Whether the user switched "Hey Phone" on. Off until then.
 *
 * The engine is native code: where it does not work it can end the whole app at once, and as it starts again whenever the
 * app is opened, the phone app could not be opened any more. So its start is written down before it, and taken back once
 * it has worked for a moment. A start that is still written down ended the app: "Hey Phone" then switches itself off.
 */
internal object WakeWordSetting {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("wake_word", Context.MODE_PRIVATE)

    fun isOn(context: Context): Boolean = prefs(context).getBoolean("on", false)

    /** It was switched off because the engine does not work on this phone. */
    fun hasFailed(context: Context): Boolean = prefs(context).getBoolean("failed", false)

    fun set(context: Context, on: Boolean) =
        prefs(context).edit().putBoolean("on", on).remove("failed").remove("starting").apply()

    /** commit, not apply: it has to be on disk before the engine runs. */
    @SuppressLint("ApplySharedPref")
    fun engineStarting(context: Context) {
        prefs(context).edit().putBoolean("starting", true).commit()
    }

    fun engineWorks(context: Context) = prefs(context).edit().remove("starting").apply()

    fun engineFailed(context: Context) =
        prefs(context).edit().putBoolean("on", false).putBoolean("failed", true).remove("starting").apply()

    fun lastStartEndedTheApp(context: Context): Boolean = prefs(context).getBoolean("starting", false)

    /** What the engine writes when this user says "Hey Phone", in the model's parts separated by spaces. */
    fun taught(context: Context): Set<String> = prefs(context).getStringSet("taught", emptySet()).orEmpty()

    fun setTaught(context: Context, phrases: Set<String>) = prefs(context).edit().putStringSet("taught", phrases).apply()
}

private const val SPEECH_LEVEL = 0.08f
private const val MOST_BOOST = 40f

/** Three seconds, in pieces of a tenth of a second. */
private const val LEVEL_PIECES = 30
private const val WAV_HEADER = 44

/**
 * Makes quiet sound as loud as the model expects. The microphone mode for recognition has no automatic volume: speech at
 * arm's length can be 30 dB quieter than the speech the model learned from, and it then misses most of it.
 *
 * It follows how loud most of the last seconds were, not their loudest moment: a tap on the screen is a loud click.
 */
internal class SoundBoost {
    private val levels = ArrayDeque<Float>()

    /** How loud the louder part of the last seconds was (1 = full scale), before the boost. */
    var level = 0f
        private set

    var boost = 1f
        private set

    fun apply(samples: ShortArray, count: Int): FloatArray {
        var sum = 0f
        for (i in 0 until count) {
            val sample = samples[i] / 32_768f
            sum += sample * sample
        }
        val now = sqrt(sum / maxOf(count, 1))
        levels.addLast(now)
        if (levels.size > LEVEL_PIECES) levels.removeFirst()
        level = levels.sorted()[minOf(levels.size - 1, (levels.size * 0.85f).toInt())]

        // Down at once when something louder comes, up in small steps, so that it does not jump inside a word.
        var wanted = minOf(SPEECH_LEVEL / maxOf(level, 1e-6f), 3 * SPEECH_LEVEL / maxOf(now, 1e-6f), MOST_BOOST)
        wanted = maxOf(wanted, if (now < SPEECH_LEVEL) 1f else 0.5f)
        boost = if (wanted < boost) wanted else minOf(wanted, boost * 1.25f)
        return FloatArray(count) { samples[it] / 32_768f * boost }
    }
}

/** The model's own marker for the start of a word. */
private const val WORD_START = '\u2581'

/** A phrase short enough to be "Hey Phone" and long enough not to be found in other talk. */
internal fun isWakeWordLike(parts: List<String>): Boolean = parts.size in 3..8 && wakeWordLabel(parts).length in 5..16

/** The parts as words: "HEY PON". */
internal fun wakeWordLabel(parts: List<String>): String = parts.joinToString("").replace(WORD_START, ' ').trim()

/** The taught phrases the way the engine takes them. One it does not know every part of would end the app, so it is left out. */
internal fun taughtKeywords(taught: Collection<String>, known: Set<String>): String =
    taught.filter { phrase -> phrase.isNotBlank() && phrase.split(' ').all { it in known } }.sorted().joinToString("/")

private fun modelParts(assets: AssetManager): Set<String> =
    assets.open("wakeword/tokens.txt").bufferedReader().useLines { lines -> lines.map { it.substringBeforeLast(' ') }.toSet() }

private val features = FeatureConfig(sampleRate = WAKE_SAMPLE_RATE, featureDim = 80)

private fun model() = OnlineModelConfig(
    transducer = OnlineTransducerModelConfig(
        encoder = "wakeword/encoder.onnx",
        decoder = "wakeword/decoder.onnx",
        joiner = "wakeword/joiner.onnx"
    ),
    tokens = "wakeword/tokens.txt",
    numThreads = 1,
    modelType = "zipformer2"
)

/** Writes down what it hears, in the model's parts. Only for teaching "Hey Phone". */
internal class WakeWordWriter(assets: AssetManager) {
    private val known = modelParts(assets)
    private val recognizer = OnlineRecognizer(assets, OnlineRecognizerConfig(featConfig = features, modelConfig = model(), enableEndpoint = false))
    private var stream = recognizer.createStream("")
    private var boost = SoundBoost()

    /** How loud the sound is after the boost. */
    val level: Float get() = boost.level * boost.boost

    fun restart() {
        stream.release()
        stream = recognizer.createStream("")
        boost = SoundBoost()
    }

    fun write(samples: ShortArray, count: Int): List<String> {
        stream.acceptWaveform(boost.apply(samples, count), WAKE_SAMPLE_RATE)
        while (recognizer.isReady(stream)) recognizer.decode(stream)
        // The engine gives the word marker as a space.
        return recognizer.getResult(stream).tokens.map { it.replace(' ', WORD_START) }.filter { it in known }
    }

    fun release() {
        stream.release()
        recognizer.release()
    }
}

/** Finds "Hey Phone" in sound, on the phone itself: the model is in the app and nothing is stored or sent. */
internal class WakeWordSpotter(private val assets: AssetManager, taught: Collection<String> = emptySet()) {
    private val spotter = KeywordSpotter(
        assets,
        KeywordSpotterConfig(
            featConfig = features,
            modelConfig = model(),
            keywordsFile = "wakeword/keywords.txt",
            // Measured on computer voices at the loudness of a phone microphone, with a boost: the engine's own limits
            // (0.25 and 2) heard 77 of 112, these heard 87, with 5 and 6 of 240 similar phrases taken for it.
            keywordsThreshold = 0.1f,
            numTrailingBlanks = 1
        )
    )
    // The taught phrases, and always the ones in keywords.txt.
    private val stream = spotter.createStream(taughtKeywords(taught, modelParts(assets)))
    private val boost = SoundBoost()

    /** How loud the sound is, and how much it is boosted, for the log. */
    val sound: String get() = "level=${"%.4f".format(Locale.US, boost.level)} boost=${"%.1f".format(Locale.US, boost.boost)}"

    /** True when "Hey Phone" was said in [samples] (or began just before them). */
    fun hears(samples: ShortArray, count: Int): Boolean {
        stream.acceptWaveform(boost.apply(samples, count), WAKE_SAMPLE_RATE)
        var heard = false
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            if (spotter.getResult(stream).keyword.isNotBlank()) {
                heard = true
                spotter.reset(stream)
            }
        }
        return heard
    }

    /** Whether the engine works on this phone: it must find "light up" in the model's own sample recording. */
    fun selfCheck(): Boolean {
        val check = spotter.createStream("$WORD_START L IGHT ${WORD_START}UP")
        val bytes = assets.open("wakeword/check.wav").use { it.readBytes() }
        val sound = ByteBuffer.wrap(bytes, WAV_HEADER, bytes.size - WAV_HEADER).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        check.acceptWaveform(FloatArray(sound.remaining()) { sound.get(it) / 32_768f }, WAKE_SAMPLE_RATE)
        var found = false
        while (spotter.isReady(check)) {
            spotter.decode(check)
            if (spotter.getResult(check).keyword.isNotBlank()) found = true
        }
        check.release()
        return found
    }

    fun release() {
        stream.release()
        spotter.release()
    }
}
