package com.caller

import com.caller.ui.theme.oneUiColors
import com.caller.ui.theme.OneUi
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.background
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Plays a voicemail through the loudspeaker as normal media (not the earpiece call stream). */
private class VoicemailPlayer(private val context: Context) {
    private var player: MediaPlayer? = null
    var onFinished: (() -> Unit)? = null

    fun play(uri: Uri): Boolean {
        stop()
        return try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(context, uri)
                setOnCompletionListener { stop(); onFinished?.invoke() }
                setOnErrorListener { _, _, _ -> stop(); onFinished?.invoke(); true }
                prepare()
                start()
            }
            true
        } catch (e: Exception) {
            Log.e("VoicemailPlayer", "play failed: ${e.message}")
            stop()
            false
        }
    }

    fun stop() {
        player?.let {
            try { if (it.isPlaying) it.stop() } catch (_: Exception) {}
            it.release()
        }
        player = null
    }
}

@Composable
fun VoicemailScreen(refreshTrigger: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var voicemails by remember { mutableStateOf<List<VoicemailItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var playingId by remember { mutableStateOf<Long?>(null) }
    val player = remember { VoicemailPlayer(context) }
    player.onFinished = { playingId = null }

    var reloadKey by remember { mutableStateOf(0) }
    var forwardingOn by remember { mutableStateOf(VoicemailForwarding.isEnabled(context)) }
    var keySaved by remember { mutableStateOf(VoicemailKeyStore.isSet(context)) }
    LaunchedEffect(refreshTrigger, reloadKey) {
        val server = runCatching { VoicemailServerClient.list(context) }.getOrDefault(emptyList())
        voicemails = (VoicemailManager.getLocalVoicemails(context) + VoicemailManager.getVoicemails(context) + server)
            .sortedByDescending { it.date }
        loaded = true
    }
    val sendForwardingCode: (String, Boolean?) -> Unit = { code, enabled ->
        try {
            VoicemailForwarding.sendCode(context, code)
            if (enabled != null) {
                VoicemailForwarding.setEnabledFlag(context, enabled)
                forwardingOn = enabled
            }
            Toast.makeText(context, "Sent to carrier. Check the message on screen to confirm.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(context, "Couldn't send code: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    val callVoicemail = {
        if (!VoicemailManager.callCarrierVoicemail(context)) {
            Toast.makeText(context, "Couldn't call voicemail. Check the voicemail number in SIM settings.", Toast.LENGTH_LONG).show()
        }
    }

    // The Settings look (2026-12-02): the large title, then rounded groups. The messages are a plain list in the page.
    val unheard = voicemails.count { !it.isRead }
    val onToggle: (VoicemailItem) -> Unit = { vm ->
        fun markRead() {
            if (!vm.isRead) {
                voicemails = voicemails.map { if (it.id == vm.id) it.copy(isRead = true) else it }
                scope.launch {
                    when {
                        vm.remoteId != null -> VoicemailServerClient.markHeard(context, vm.remoteId)
                        vm.isLocal -> VoicemailManager.markLocalAsRead(context, vm.id)
                        else -> VoicemailManager.markAsRead(context, vm.id)
                    }
                }
            }
        }
        if (playingId == vm.id) {
            player.stop()
            playingId = null
        } else if (vm.remoteId != null) {
            // Twilio voicemail: download through the Jio-safe client, then play the local copy.
            scope.launch {
                val uri = VoicemailServerClient.downloadAudio(context, vm.remoteId)
                if (uri != null && player.play(uri)) {
                    playingId = vm.id
                    markRead()
                } else {
                    Toast.makeText(context, "Couldn't play this voicemail", Toast.LENGTH_SHORT).show()
                }
            }
        } else if (player.play(vm.audioUri)) {
            playingId = vm.id
            markRead()
        } else {
            Toast.makeText(context, "Couldn't play this voicemail", Toast.LENGTH_SHORT).show()
        }
    }
    val onDelete: (VoicemailItem) -> Unit = { vm ->
        vm.remoteId?.let { remoteId ->
            scope.launch {
                if (playingId == vm.id) { player.stop(); playingId = null }
                if (VoicemailServerClient.delete(context, remoteId)) {
                    voicemails = voicemails.filterNot { it.remoteId == remoteId }
                } else {
                    Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    SettingsPageFrame(
        "Voicemail",
        onBack = null,
        subtitle = when {
            !loaded -> null
            voicemails.isEmpty() -> "No voicemails"
            unheard > 0 -> "$unheard new"
            voicemails.size == 1 -> "1 voicemail"
            else -> "${voicemails.size} voicemails"
        }
    ) {
        SettingsGroup {
            SettingsNavRow("Call voicemail", "Listen to your carrier's voicemail", onClick = callVoicemail, icon = Icons.Default.Call, iconColor = OneUi.CallGreen)
        }

        if (VOICEMAIL_SERVER_URL.isNotBlank()) {
            VoicemailForwardingGroups(
                forwardingOn = forwardingOn,
                keySaved = keySaved,
                onSaveKey = { key ->
                    VoicemailKeyStore.save(context, key)
                    keySaved = true
                    reloadKey++
                },
                onTurnOn = { sendForwardingCode(VoicemailForwarding.enableAllCode(), true) },
                onTurnOff = { sendForwardingCode(VoicemailForwarding.DISABLE_CODE, false) },
                onNoAnswer = { sendForwardingCode(VoicemailForwarding.noAnswerCode(), true) },
                onBusy = { sendForwardingCode(VoicemailForwarding.busyCode(), true) },
                onUnreachable = { sendForwardingCode(VoicemailForwarding.unreachableCode(), true) },
                onRefresh = { reloadKey++ }
            )
        }

        if (loaded && voicemails.isEmpty()) {
            Text(
                text = "No voicemails yet",
                color = oneUiColors().textSecondary,
                fontSize = 15.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 24.dp)
            )
        } else if (voicemails.isNotEmpty()) {
            VoicemailList(voicemails = voicemails, playingId = playingId, onToggle = onToggle, onDelete = onDelete)
        }
    }
}

/** Twilio voicemail: carrier forwarding on/off, the key, a refresh, and per-condition codes when "on" fails. */
@Composable
private fun VoicemailForwardingGroups(
    forwardingOn: Boolean,
    keySaved: Boolean,
    onSaveKey: (String) -> Unit,
    onTurnOn: () -> Unit,
    onTurnOff: () -> Unit,
    onNoAnswer: () -> Unit,
    onBusy: () -> Unit,
    onUnreachable: () -> Unit,
    onRefresh: () -> Unit
) {
    SettingsGroup("Voicemail for missed calls") {
        SettingsSwitchRow(
            "Send missed calls to voicemail",
            if (forwardingOn) "On: missed calls go to $TWILIO_VOICEMAIL_NUMBER" else "Off",
            forwardingOn
        ) { on -> if (on) onTurnOn() else onTurnOff() }
        SettingsDivider()
        VoicemailKeyRow(keySaved = keySaved, onSave = onSaveKey)
        SettingsDivider()
        SettingsNavRow("Check for new voicemails", "Asks the voicemail server again", onClick = onRefresh)
    }
    SettingsGroup("If turning on shows a carrier error") {
        SettingsNavRow("When you don't answer", "Sends only this one to voicemail", onClick = onNoAnswer)
        SettingsDivider()
        SettingsNavRow("When you are busy", "Sends only this one to voicemail", onClick = onBusy)
        SettingsDivider()
        SettingsNavRow("When the phone is off", "Sends only this one to voicemail", onClick = onUnreachable)
    }
}

/** The owner's voicemail key (the server's VOICEMAIL_KEY secret): entered once, kept on this phone only. */
@Composable
private fun VoicemailKeyRow(keySaved: Boolean, onSave: (String) -> Unit) {
    var editing by remember(keySaved) { mutableStateOf(!keySaved) }
    var keyText by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    if (!editing) {
        SettingsNavRow("Voicemail key", "Saved on this phone", onClick = { editing = true })
        return
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
        Text(
            text = "Enter your voicemail key to see your messages here (the same key you set on the voicemail server).",
            color = oneUiColors().textSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = keyText,
            onValueChange = {
                keyText = it
                problem = null
            },
            label = { Text("Voicemail key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = problem != null,
            supportingText = problem?.let { message -> { Text(message) } },
            modifier = Modifier.fillMaxWidth()
        )
        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
            Button(
                onClick = {
                    val found = voicemailKeyProblem(keyText)
                    if (found != null) {
                        problem = found
                    } else {
                        onSave(keyText.trim())
                        keyText = ""
                        editing = false
                    }
                },
                shape = RoundedCornerShape(50)
            ) { Text("Save key") }
        }
    }
}

@Composable
private fun VoicemailList(
    voicemails: List<VoicemailItem>,
    playingId: Long?,
    onToggle: (VoicemailItem) -> Unit,
    onDelete: (VoicemailItem) -> Unit
) {
    val palette = oneUiColors()
    val dateFormat = remember { SimpleDateFormat("MMM dd, hh:mm a", Locale.getDefault()) }
    var confirmDelete by remember { mutableStateOf<VoicemailItem?>(null) }
    confirmDelete?.let { vm ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete voicemail?") },
            text = { Text("From ${vm.number}. This can't be undone.") },
            confirmButton = { TextButton(onClick = { confirmDelete = null; onDelete(vm) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } }
        )
    }
    SettingsGroup("Messages") {
        voicemails.forEachIndexed { index, vm ->
            if (index > 0) SettingsDivider()
            val isPlaying = playingId == vm.id
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(start = 20.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!vm.isRead) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(OneUi.Blue))
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = vm.number,
                            color = palette.textPrimary,
                            fontSize = 17.sp,
                            fontWeight = if (vm.isRead) FontWeight.Normal else FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "${dateFormat.format(Date(vm.date))} • ${vm.durationSec / 60}:${"%02d".format(vm.durationSec % 60)}",
                        color = palette.textSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                    if (vm.remoteId != null) {
                        Text(
                            text = vm.transcript ?: "(Transcript not available yet)",
                            color = palette.textSecondary,
                            fontSize = 14.sp,
                            lineHeight = 19.sp,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
                IconButton(onClick = { onToggle(vm) }) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Stop" else "Play",
                        tint = OneUi.Blue
                    )
                }
                if (vm.remoteId != null) {
                    IconButton(onClick = { confirmDelete = vm }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = palette.textSecondary)
                    }
                }
            }
        }
    }
}
