package com.caller

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.caller.ui.theme.oneUiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun isAssistantRoleHeld(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true

/** Android has no dialog for asking to be the assistant (the role is not requestable), so its settings page is opened. */
internal fun openAssistantSettings(context: Context) {
    listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).any { page ->
        runCatching { context.startActivity(Intent(page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}

/** The "Hey Phone" switch. Off until the user turns it on. */
@Composable
internal fun HeyPhoneRow(isOn: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    fun set(on: Boolean) {
        HeyPhoneSetting.set(context, on)
        onChange(on)
        HeyPhone.restart()
    }
    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) set(true) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Hey Phone", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
            Text(
                "Say \"Hey Phone\" while this app is open to open the assistant. It uses the phone's speech recognizer: what " +
                    "you say while the app is open may be sent online. The phone may beep. Not during calls or music.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = isOn,
            onCheckedChange = { on ->
                if (on && !HeyPhone.isMicrophoneAllowed(context)) {
                    askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    set(on)
                }
            }
        )
    }
}

/** "Hey Phone" while this app is closed or behind another one. Off until the user turns it on. */
@Composable
internal fun HeyPhoneInOtherAppsRow(isServiceActive: Boolean) {
    val context = LocalContext.current
    var isOn by remember { mutableStateOf(HeyPhoneSetting.isInOtherApps(context)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Hey Phone in other apps", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (isOn && !isServiceActive) {
                    "One more step: as the digital assistant app choose None (or another app), and then this app again."
                } else {
                    "Listens in every app while the screen is on and unlocked, also when this app is closed. What is said near " +
                        "the phone then may be sent online. Uses battery and data."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = isOn,
            onCheckedChange = { on ->
                HeyPhoneSetting.setInOtherApps(context, on)
                isOn = on
                HeyPhone.restart()
                if (on && !isServiceActive) openAssistantSettings(context)
            }
        )
    }
}

/** One microphone that stays open, beside the way that works: the user can go back by switching it off. */
@Composable
internal fun HeyPhoneSteadyRows() {
    val context = LocalContext.current
    var isOn by remember { mutableStateOf(HeyPhoneSetting.isSteady(context)) }
    var isOnDevice by remember { mutableStateOf(HeyPhoneSetting.isOnDevice(context)) }
    SteadyRow(
        title = "Keep microphone open (new)",
        detail = (HeyPhone.steadyProblem?.takeIf { isOn }?.let { "Not in use: $it Switch it off and on to try again.\n" } ?: "") +
            "The microphone stays open instead of going on and off; the green dot stays on. Everything said near the phone may " +
            "be sent online. If Hey Phone does not work with it, switch it off.",
        isOn = isOn,
        onChange = { on ->
            HeyPhoneSetting.setSteady(context, on)
            isOn = on
            HeyPhone.onSteadySwitched()
        }
    )
    if (isOn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) SteadyRow(
        title = "Without internet (new)",
        detail = "Listens with the recognizer on this phone: what is said is not sent online while it is in use. If it cannot " +
            "be used, the switch above says so, and the recognizer that may send it online is used again.",
        isOn = isOnDevice,
        onChange = { on ->
            HeyPhoneSetting.setOnDevice(context, on)
            isOnDevice = on
            HeyPhone.onSteadySwitched()
        }
    )
}

@Composable
private fun SteadyRow(title: String, detail: String, isOn: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = isOn, onCheckedChange = onChange)
    }
}

/** The names the assistant remembers: tap one to choose another person, or delete it. */
@Composable
internal fun AssistantNamesDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val names = remember { AssistantNames(context) }
    var saved by remember { mutableStateOf(names.all()) }
    var changing by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Assistant Names") },
        text = {
            if (saved.isEmpty()) {
                Text("No names yet. Say \"call Appa\" to the assistant and it asks who Appa is.")
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(saved.entries.toList()) { (spoken, person) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { changing = spoken }
                                    .padding(vertical = 8.dp)
                            ) {
                                Text("${spokenLabel(spoken)} is ${person.name}", fontWeight = FontWeight.SemiBold)
                                Text(
                                    formatSmsPhoneNumberForDisplay(person.number),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = {
                                names.forget(spoken)
                                saved = names.all()
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete ${spokenLabel(spoken)}")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } }
    )

    changing?.let { spoken ->
        ChangePersonDialog(
            spoken = spoken,
            onClose = { changing = null },
            onPick = {
                names.remember(spoken, it)
                saved = names.all()
                changing = null
            }
        )
    }
}

@Composable
private fun ChangePersonDialog(spoken: String, onClose: () -> Unit, onPick: (AssistantPerson) -> Unit) {
    val context = LocalContext.current
    var hasAccess by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        )
    }
    val askAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasAccess = it }
    var contacts by remember { mutableStateOf<List<Contact>>(emptyList()) }
    LaunchedEffect(hasAccess) {
        if (hasAccess) contacts = withContext(Dispatchers.IO) { runCatching { loadMessagingContacts(context) }.getOrDefault(emptyList()) }
    }
    val photos = remember(contacts) { contacts.associate { it.phoneNumber to it.photoUri } }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.padding(12.dp), shape = RoundedCornerShape(34.dp), color = oneUiColors().card) {
            AssistantPersonPicker(
                title = "Who is ${spokenLabel(spoken)}?",
                people = remember(contacts) { contacts.map { AssistantPerson(it.name, it.phoneNumber) } },
                hasContactAccess = hasAccess,
                onAllowContacts = { askAccess.launch(Manifest.permission.READ_CONTACTS) },
                photo = { rememberContactPhoto(photos[it.number]) },
                onPick = onPick,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}
