package com.caller

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.caller.ui.theme.OneUi
import com.caller.ui.theme.oneUiColors

/** How many times the user says "Hey Phone" to teach it. */
internal const val WAKE_SAMPLES_TO_TEACH = 4

internal enum class TeachPhase { GETTING_READY, LISTENING, HEARD, NOT_HEARD, FINISHED, NO_MICROPHONE, FAILED }

/** [done] of [WAKE_SAMPLES_TO_TEACH] are learned; [heard] is what the engine wrote for the last one, or all of them. */
internal data class TeachState(val phase: TeachPhase, val done: Int = 0, val heard: String = "")

/** "Teach Hey Phone", in the assistant's panel. */
@Composable
internal fun WakeWordTeachScreen(
    state: TeachState,
    level: () -> Float,
    onAllowMicrophone: () -> Unit,
    onClose: () -> Unit
) {
    AssistantPanel(closing = false, listening = state.phase == TeachPhase.LISTENING, level = level, onClose = onClose, onClosed = {}) { room ->
        TeachContent(state, room, level, onAllowMicrophone, onClose)
    }
}

@Composable
private fun ColumnScope.TeachContent(
    state: TeachState,
    room: Dp,
    level: () -> Float,
    onAllowMicrophone: () -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(12.dp))
        Title(teachTitle(state.phase))
        Spacer(Modifier.height(6.dp))
        Detail(teachDetail(state))
        when (state.phase) {
            TeachPhase.NO_MICROPHONE -> AllowButton("Allow microphone", Icons.Rounded.Mic, onAllowMicrophone)
            TeachPhase.FINISHED, TeachPhase.FAILED -> PillButton(
                text = "Done",
                icon = null,
                background = OneUi.Blue,
                content = androidx.compose.ui.graphics.Color.White,
                onClick = onClose,
                modifier = Modifier.padding(horizontal = PanelPadding).padding(top = 20.dp, bottom = PanelPadding).fillMaxWidth()
            )
            else -> {
                VoiceOrb(
                    mode = when (state.phase) {
                        TeachPhase.LISTENING -> OrbMode.LISTENING
                        TeachPhase.GETTING_READY -> OrbMode.THINKING
                        else -> OrbMode.IDLE
                    },
                    level = level,
                    label = "Listening",
                    low = room < LowPanel,
                    onClick = {}
                )
                Dots(state.done)
                Spacer(Modifier.height(PanelPadding))
            }
        }
    }
}

@Composable
private fun Dots(done: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
        repeat(WAKE_SAMPLES_TO_TEACH) { i ->
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (i < done) OneUi.CallGreen else oneUiColors().chip))
        }
    }
}

private fun teachTitle(phase: TeachPhase): String = when (phase) {
    TeachPhase.GETTING_READY -> "Getting ready…"
    TeachPhase.LISTENING -> "Say “Hey Phone”"
    TeachPhase.HEARD -> "Got it"
    TeachPhase.NOT_HEARD -> "I did not catch that"
    TeachPhase.FINISHED -> "I know your voice now"
    TeachPhase.NO_MICROPHONE -> "Microphone is off"
    TeachPhase.FAILED -> "That did not work"
}

private fun teachDetail(state: TeachState): String = when (state.phase) {
    TeachPhase.GETTING_READY -> "Hold the phone as you usually do."
    TeachPhase.LISTENING -> "${state.done + 1} of $WAKE_SAMPLES_TO_TEACH. Say it the way you always do."
    TeachPhase.HEARD -> "I hear you say: ${state.heard}"
    TeachPhase.NOT_HEARD -> if (state.heard.isBlank()) "Say it again, a little closer." else "I heard “${state.heard}”. Say it again."
    TeachPhase.FINISHED -> "I will listen for: ${state.heard}"
    TeachPhase.NO_MICROPHONE -> "Allow the microphone so I can hear you."
    TeachPhase.FAILED -> "I could not hear “Hey Phone” well enough. Try again in a quieter place."
}
