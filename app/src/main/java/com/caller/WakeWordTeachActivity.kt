package com.caller

import android.Manifest
import android.graphics.Color
import android.media.AudioRecord
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.caller.ui.theme.CallerTheme
import kotlin.concurrent.thread

private const val TEACH_TAG = "WakeWordTeach"
private const val MOST_TRIES = 10
private const val LONGEST_TRY_PIECES = 50
private const val SILENCE_AFTER_PIECES = 8

/** Learns how this user says "Hey Phone": it is said a few times, and what the engine writes for it is kept, not the sound. */
class WakeWordTeachActivity : ComponentActivity() {
    private var state by mutableStateOf(TeachState(TeachPhase.GETTING_READY))
    private val level = mutableFloatStateOf(0f)
    private var askingPermission = false

    @Volatile
    private var over = false

    private val askMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        askingPermission = false
        begin()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        setContent {
            CallerTheme {
                BackHandler { finish() }
                WakeWordTeachScreen(
                    state = state,
                    level = { level.floatValue },
                    onAllowMicrophone = ::requestMicrophone,
                    onClose = { finish() }
                )
            }
        }
        if (WakeWordService.isMicrophoneAllowed(this)) begin() else requestMicrophone()
    }

    override fun onStart() {
        super.onStart()
        isOpen = true
    }

    override fun onStop() {
        super.onStop()
        isOpen = false
        if (!askingPermission && !isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        over = true
        super.onDestroy()
    }

    private fun requestMicrophone() {
        askingPermission = true
        askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun begin() {
        if (!WakeWordService.isMicrophoneAllowed(this)) {
            state = TeachState(TeachPhase.NO_MICROPHONE)
            return
        }
        state = TeachState(TeachPhase.GETTING_READY)
        thread(name = "teach-hey-phone") { teach() }
    }

    private fun show(next: TeachState) = runOnUiThread { state = next }

    private fun teach() {
        val writer = try {
            WakeWordWriter(assets)
        } catch (e: Throwable) {
            Log.e(TEACH_TAG, "engine_failed ${e.javaClass.simpleName}: ${e.message}")
            show(TeachState(TeachPhase.FAILED))
            return
        }
        // "Hey Phone" may still hold the microphone for a moment.
        Thread.sleep(1_200)
        val learned = ArrayList<List<String>>()
        var tries = 0
        while (!over && learned.size < WAKE_SAMPLES_TO_TEACH && tries++ < MOST_TRIES) {
            show(TeachState(TeachPhase.LISTENING, learned.size))
            val parts = listenOnce(writer)
            Log.w(TEACH_TAG, "wrote ${parts.joinToString("")}")
            if (isWakeWordLike(parts)) {
                learned += parts
                show(TeachState(TeachPhase.HEARD, learned.size, wakeWordLabel(parts)))
                Thread.sleep(1_300)
            } else {
                show(TeachState(TeachPhase.NOT_HEARD, learned.size, wakeWordLabel(parts)))
                Thread.sleep(1_600)
            }
        }
        writer.release()
        if (over) return
        if (learned.size < WAKE_SAMPLES_TO_TEACH) {
            show(TeachState(TeachPhase.FAILED))
            return
        }
        val phrases = learned.distinct()
        WakeWordSetting.setTaught(this, phrases.map { it.joinToString(" ") }.toSet())
        runOnUiThread {
            // A running service still has the old phrases.
            WakeWordService.restart(this)
            state = TeachState(TeachPhase.FINISHED, learned.size, phrases.joinToString(", ") { wakeWordLabel(it) })
        }
    }

    /** What the engine writes for one phrase; empty when nothing was said. */
    private fun listenOnce(writer: WakeWordWriter): List<String> {
        val microphone: AudioRecord = WakeWordService.openMicrophone() ?: return emptyList()
        try {
            microphone.startRecording()
            writer.restart()
            val piece = ShortArray(WAKE_SAMPLE_RATE / 10)
            var parts = emptyList<String>()
            var unchanged = 0
            repeat(LONGEST_TRY_PIECES) {
                if (over) return emptyList()
                val count = microphone.read(piece, 0, piece.size)
                if (count <= 0) return parts
                val now = writer.write(piece, count)
                level.floatValue = (writer.level / 0.1f).coerceIn(0f, 1f)
                if (now == parts) unchanged++ else unchanged = 0
                parts = now
                if (parts.isNotEmpty() && unchanged >= SILENCE_AFTER_PIECES) return parts
            }
            return parts
        } catch (e: IllegalStateException) {
            return emptyList()
        } finally {
            level.floatValue = 0f
            runCatching { microphone.stop() }
            microphone.release()
        }
    }

    companion object {
        /** On screen: the "Hey Phone" service leaves the microphone to it. */
        @Volatile
        internal var isOpen = false
            private set
    }
}
