package com.caller

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
internal fun HeyPhoneRow(isOn: Boolean, hasOverlay: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    fun set(on: Boolean) {
        WakeWordSetting.set(context, on)
        onChange(on)
        if (!on) {
            WakeWordService.stop(context)
            return
        }
        WakeWordService.startIfOn(context)
        // Opening the assistant over another app needs the overlay permission.
        if (!hasOverlay) runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) set(true) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Hey Phone", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (!isOn && WakeWordSetting.hasFailed(context)) {
                    "Switched off: it does not work on this phone."
                } else {
                    "Say \"Hey Phone\" to open the assistant. Listens only while the screen is on and unlocked; the sound " +
                        "stays on this phone. Uses some battery and shows the microphone dot."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = isOn,
            onCheckedChange = { on ->
                if (on && !WakeWordService.isMicrophoneAllowed(context)) {
                    askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    set(on)
                }
            }
        )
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
