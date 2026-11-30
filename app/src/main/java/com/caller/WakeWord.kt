package com.caller

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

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
            keywordsFile = "wakeword/keywords.txt"
        )
    )
    private val stream = spotter.createStream("")

    /** True when "Hey Phone" was said in [samples] (or began just before them). */
    fun hears(samples: ShortArray, count: Int): Boolean {
        stream.acceptWaveform(FloatArray(count) { samples[it] / 32_768f }, WAKE_SAMPLE_RATE)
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
