package com.caller

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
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
}

private const val SPEECH_LEVEL = 0.08f
private const val MOST_BOOST = 40f

/** Three seconds, in pieces of a tenth of a second. */
private const val LEVEL_PIECES = 30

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

/** Finds "Hey Phone" in sound, on the phone itself: the model is in the app and nothing is stored or sent. */
internal class WakeWordSpotter(assets: AssetManager) {
    private val spotter = KeywordSpotter(
        assets,
        KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = WAKE_SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "wakeword/encoder.onnx",
                    decoder = "wakeword/decoder.onnx",
                    joiner = "wakeword/joiner.onnx"
                ),
                tokens = "wakeword/tokens.txt",
                numThreads = 1,
                modelType = "zipformer2"
            ),
            keywordsFile = "wakeword/keywords.txt",
            // Measured on computer voices at the loudness of a phone microphone, with a boost: the engine's own limits
            // (0.25 and 2) heard 77 of 112, these heard 87, with 5 and 6 of 240 similar phrases taken for it.
            keywordsThreshold = 0.1f,
            numTrailingBlanks = 1
        )
    )
    private val stream = spotter.createStream("")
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

    fun release() {
        stream.release()
        spotter.release()
    }
}
