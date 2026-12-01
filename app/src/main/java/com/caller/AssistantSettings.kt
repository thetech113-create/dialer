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

/** Everything about "Hey Phone". Off until the user turns it on; the rest shows only while it is on. */
@Composable
internal fun HeyPhonePage(isServiceActive: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    var isOn by remember { mutableStateOf(HeyPhoneSetting.isOn(context)) }
    var inOtherApps by remember { mutableStateOf(HeyPhoneSetting.isInOtherApps(context)) }
    var isSteady by remember { mutableStateOf(HeyPhoneSetting.isSteady(context)) }
    var isOnDevice by remember { mutableStateOf(HeyPhoneSetting.isOnDevice(context)) }
    var showTrial by remember { mutableStateOf(false) }
    fun set(on: Boolean) {
        HeyPhoneSetting.set(context, on)
        isOn = on
        HeyPhone.restart()
    }
    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) set(true) }

    SettingsPageFrame(SettingsPage.HEY_PHONE, onBack) {
        SettingsGroup {
            SettingsSwitchRow(
                "Hey Phone",
                "Say \"Hey Phone\" to open the assistant. What is said near the phone while it listens may be sent online. " +
                    "It waits during calls, and during music unless the microphone is kept open",
                isOn
            ) { on ->
                if (on && !HeyPhone.isMicrophoneAllowed(context)) askMicrophone.launch(Manifest.permission.RECORD_AUDIO) else set(on)
            }
            if (isOn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SettingsDivider()
                SettingsSwitchRow(
                    "In other apps",
                    if (inOtherApps && !isServiceActive) {
                        "One more step: as the digital assistant app choose None (or another app), and then this app again"
                    } else {
                        "Also while this app is closed, screen on and unlocked. What is said near the phone then may be sent online. " +
                            "Uses battery and data"
                    },
                    inOtherApps
                ) { on ->
                    HeyPhoneSetting.setInOtherApps(context, on)
                    inOtherApps = on
                    HeyPhone.restart()
                    if (on && !isServiceActive) openAssistantSettings(context)
                }
            }
        }
        if (isOn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            SettingsGroup("More options") {
                SettingsSwitchRow(
                    "Keep microphone open",
                    (HeyPhone.steadyProblem?.takeIf { isSteady }?.let { "Not in use: $it Switch it off and on to try again.\n" } ?: "") +
                        "The microphone stays open and the green dot stays on. Off: it goes on and off, and the phone may beep",
                    isSteady
                ) { on ->
                    HeyPhoneSetting.setSteady(context, on)
                    isSteady = on
                    HeyPhone.onSteadySwitched()
                }
                if (isSteady && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    SettingsDivider()
                    SettingsSwitchRow(
                        "Without internet",
                        "Uses the recognizer on this phone, so nothing is sent online. If it cannot be used, the line above says so, and " +
                            "what is said may be sent online again",
                        isOnDevice
                    ) { on ->
                        HeyPhoneSetting.setOnDevice(context, on)
                        isOnDevice = on
                        HeyPhone.onSteadySwitched()
                    }
                }
                SettingsDivider()
                SettingsNavRow(
                    "Test Hey Phone",
                    "Say it 3 times, about 2 minutes. The recordings are not saved; the recognizer may send them online",
                    { showTrial = true }
                )
            }
            if (showTrial) HeyPhoneTrialDialog(onClose = { showTrial = false })
        }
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
