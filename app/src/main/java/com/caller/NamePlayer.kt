package com.caller

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.speech.tts.TextToSpeech
import java.io.File
import kotlin.concurrent.thread

/** One rendition at a time. All ownership changes run on the main thread. */
internal class NamePlayer(private val handler: Handler) {
    private var file: File? = null
    private var player: MediaPlayer? = null
    private var fallback: (() -> Unit)? = null
    private val timeout = Runnable { fallback?.invoke() }

    fun stop() {
        handler.removeCallbacks(timeout)
        fallback = null
        player?.release()
        player = null
        file?.delete()
        file = null
    }

    fun start(context: Context, engine: TextToSpeech, text: String, onFailure: () -> Unit) {
        stop()
        fallback = {
            stop()
            onFailure()
        }
        runCatching {
            val out = File.createTempFile("name_ring_", ".wav", context.cacheDir)
            file = out
            handler.postDelayed(timeout, 3500)
            check(engine.synthesizeToFile(text, Bundle(), out, out.name) == TextToSpeech.SUCCESS)
        }.onFailure { fallback?.invoke() }
    }

    fun finishSynthesis(id: String, success: Boolean, note: Int, melodySeed: Long, attrs: AudioAttributes, done: () -> Unit) {
        val out = file?.takeIf { it.name == id } ?: return
        if (!success) {
            fallback?.invoke()
            return
        }
        thread(name = "NameRingtone") {
            val result = runCatching {
                require(out.length() in 45L..4000000L)
                val mix = renderNameWave(out.readBytes(), note, melodySeed)
                // Never recreate a file deleted by stop().
                java.nio.file.Files.write(out.toPath(), mix, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE)
            }
            handler.post {
                if (file !== out) return@post
                runCatching {
                    result.getOrThrow()
                    val mp = MediaPlayer()
                    player = mp
                    mp.setAudioAttributes(attrs)
                    out.inputStream().use { mp.setDataSource(it.fd) }
                    out.delete()
                    mp.setOnErrorListener { current, _, _ ->
                        if (player === current) fallback?.invoke()
                        true
                    }
                    mp.setOnPreparedListener { current ->
                        if (player === current) {
                            handler.removeCallbacks(timeout)
                            runCatching { current.start() }.onFailure { fallback?.invoke() }
                        }
                    }
                    mp.setOnCompletionListener { current ->
                        if (player === current) {
                            stop()
                            done()
                        }
                    }
                    mp.prepareAsync()
                }.onFailure { fallback?.invoke() }
            }
        }
    }
}
