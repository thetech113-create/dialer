package com.caller

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.caller.ui.theme.OneUi
import com.caller.ui.theme.oneUiColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.app.role.RoleManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private const val PAGE_MS = 300
private const val PAGE_OUT_MS = 105

/** Settings: a short list, and one page for every section. */
@Composable
internal fun SettingsScreen(
    context: Context,
    activity: Activity,
    onRequestDefaultDialer: () -> Unit,
    onRequestCallScreeningRole: () -> Boolean,
    onRequestDefaultSms: () -> Unit,
    requestedPage: SettingsPage? = null,
    onRequestedPageShown: () -> Unit = {}
) {
    var page by rememberSaveable { mutableStateOf(SettingsPage.MAIN) }
    // A page asked for from outside Settings (the PC link notification).
    LaunchedEffect(requestedPage) {
        requestedPage?.let {
            page = it
            onRequestedPageShown()
        }
    }
    val pageStates = rememberSaveableStateHolder()
    fun readPermissions() = permissionItems(context, activity, onRequestDefaultDialer, onRequestCallScreeningRole, onRequestDefaultSms)
    var permissions by remember { mutableStateOf(readPermissions()) }
    var isAssistant by remember { mutableStateOf(isAssistantRoleHeld(context)) }
    var isHeyPhoneService by remember { mutableStateOf(HeyPhoneService.isActive(context)) }

    fun refresh() {
        permissions = readPermissions()
        isAssistant = isAssistantRoleHeld(context)
        isHeyPhoneService = HeyPhoneService.isActive(context)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val handler = Handler(Looper.getMainLooper())
        // Android reports some of them a moment after the app is in front again.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refresh()
                handler.postDelayed(::refresh, 250L)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            handler.removeCallbacksAndMessages(null)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Pairing with a phone or a PC and the question about a new own number are asked on the Linked devices page. They used
    // to come up as soon as Settings was open, so that page opens by itself for each of them.
    var deviceTick by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val listener = { deviceTick++; Unit }
        AccountDeviceHistoryManager.addStateListener(listener)
        onDispose { AccountDeviceHistoryManager.removeStateListener(listener) }
    }
    val phoneQuestion = remember(deviceTick) { AccountDeviceHistoryManager.pendingPairingRequest?.id }
    val numberQuestion = remember(deviceTick) { ownNumberQuestion(context) }
    val pcQuestion = LinkState.pairRequest
    LaunchedEffect(phoneQuestion, numberQuestion, pcQuestion) {
        pageForQuestions(phone = phoneQuestion != null || numberQuestion != null, pc = pcQuestion != null)?.let { page = it }
    }

    val back: () -> Unit = {
        // A page that is opened again begins at its top.
        pageStates.removeState(page.name)
        page = page.parent ?: SettingsPage.MAIN
    }
    BackHandler(enabled = page.parent != null, onBack = back)

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            // The old page is gone before the new one can be seen, so that never two can be read at once.
            val way = if (targetState.depth >= initialState.depth) 1 else -1
            (slideInHorizontally(tween(PAGE_MS)) { way * it / 12 } + fadeIn(tween(PAGE_MS - PAGE_OUT_MS, PAGE_OUT_MS))) togetherWith
                (slideOutHorizontally(tween(PAGE_MS)) { -way * it / 12 } + fadeOut(tween(PAGE_OUT_MS)))
        },
        label = "settingsPage"
    ) { shown ->
        pageStates.SaveableStateProvider(shown.name) {
            when (shown) {
                SettingsPage.MAIN -> SettingsMainList(settingsSummary(context, permissions, isAssistant, deviceTick), onOpen = { page = it })
                SettingsPage.PERMISSIONS -> PermissionsPage(permissions, back)
                SettingsPage.ANNOUNCEMENT -> SettingsPageFrame(shown, back) { CallerAnnouncementSettingsCard() }
                SettingsPage.ASSISTANT -> AssistantPage(context, isAssistant, isHeyPhoneService, back)
                SettingsPage.SPAM -> SpamPage(context, back)
                SettingsPage.DEVICES -> DevicesPage(context, deviceTick, onOpen = { page = it }, onBack = back)
                SettingsPage.PHONES -> SettingsPageFrame(shown, back) { LinkedPhonesSettings() }
                SettingsPage.PC -> SettingsPageFrame(shown, back) { PcLinkSettings() }
                SettingsPage.UPDATE -> UpdatePage(context, activity, back)
                SettingsPage.HELP -> HelpPage(context, back)
            }
        }
    }
}

/** Linked devices: your other phones and the Windows PC, each on its own page. */
@Composable
private fun DevicesPage(context: Context, deviceTick: Int, onOpen: (SettingsPage) -> Unit, onBack: () -> Unit) {
    val phones = remember(deviceTick) { AccountDeviceHistoryManager.getPeerDevices(context).size }
    SettingsPageFrame(SettingsPage.DEVICES, onBack) {
        SettingsGroup {
            SettingsNavRow(
                SettingsPage.PHONES.title,
                when (phones) {
                    0 -> "Link another phone to share call history"
                    1 -> "1 phone linked"
                    else -> "$phones phones linked"
                },
                { onOpen(SettingsPage.PHONES) },
                Icons.Rounded.PhoneAndroid,
                OneUi.Blue
            )
            SettingsDivider(afterIcon = true)
            SettingsNavRow(
                SettingsPage.PC.title,
                when {
                    LinkState.connectedPc != null -> "Connected to ${LinkState.connectedPc}"
                    LinkState.running -> "On, waiting for the PC"
                    else -> "Off"
                },
                { onOpen(SettingsPage.PC) },
                Icons.Rounded.Computer,
                Color(0xFF0B8A97)
            )
        }
    }
}

/** The new own number the user has not been asked about yet, or null. */
private fun ownNumberQuestion(context: Context): String? {
    val number = ownNumberState(context) as? OwnNumberState.NeedsVerification ?: return null
    return number.suggested.takeIf { shouldPromptForNumber(context, it) }
}

/** Whether a downloaded update waits. The file is checked byte by byte, so not on the screen's own thread. */
@Composable
private fun hasDownloadedUpdate(context: Context, state: AppUpdateManager.DownloadState): Boolean {
    val found by produceState(false, state::class) {
        value = withContext(Dispatchers.IO) { runCatching { AppUpdateManager.getDownloadedUpdateFile(context) }.getOrNull() } != null
    }
    return found
}

private fun settingsPrefs(context: Context) =
    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) context.createDeviceProtectedStorageContext() else context)
        .getSharedPreferences("app_settings", Context.MODE_PRIVATE)

@Composable
private fun settingsSummary(context: Context, permissions: List<PermissionItem>, isAssistant: Boolean, deviceTick: Int): SettingsSummary {
    val update by AppUpdateManager.downloadState.collectAsState()
    val downloaded = hasDownloadedUpdate(context, update)
    val devices = remember(deviceTick) { AccountDeviceHistoryManager.getPeerDevices(context).size }
    val state = update
    return SettingsSummary(
        permissions = permissionSummary(permissions),
        needsPermission = missingPermissions(permissions) > 0,
        announcement = if (CallerAnnouncementManager.isNameRingtoneEnabled(context)) "Voice-only name ringtone" else if (CallerAnnouncementManager.isEnabled(context)) "Says who is calling" else "Off",
        assistant = when {
            HeyPhoneSetting.isOn(context) -> "Hey Phone is on"
            !isAssistant -> "Not the phone's assistant"
            else -> "Hey Phone is off"
        },
        spam = if (settingsPrefs(context).getBoolean("spam_protection_enabled", true)) "Spam protection is on" else "Spam protection is off",
        devices = when {
            LinkState.connectedPc != null -> "Connected to ${LinkState.connectedPc}"
            devices == 1 -> "1 device linked"
            devices > 1 -> "$devices devices linked"
            else -> "Other phones and your PC"
        },
        update = when {
            state is AppUpdateManager.DownloadState.Downloading && state.progressPercent >= 0 -> "Downloading ${state.progressPercent}%"
            state is AppUpdateManager.DownloadState.Downloading -> "Downloading"
            downloaded -> "Ready to install"
            else -> "Version ${BuildConfig.VERSION_NAME}"
        }
    )
}

/** What the app asks for when it starts, and what Messages asks for. Not the microphone: only the assistant needs it. */
private fun areAppPermissionsGranted(context: Context): Boolean = listOfNotNull(
    Manifest.permission.READ_CONTACTS,
    Manifest.permission.READ_CALL_LOG,
    Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.CALL_PHONE,
    Manifest.permission.READ_SMS,
    Manifest.permission.SEND_SMS,
    Manifest.permission.RECEIVE_SMS,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null
).all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

/** Every role and permission, on one page. */
private fun permissionItems(
    context: Context,
    activity: Activity,
    onRequestDefaultDialer: () -> Unit,
    onRequestCallScreeningRole: () -> Boolean,
    onRequestDefaultSms: () -> Unit
): List<PermissionItem> {
    fun open(action: String, forThisApp: Boolean) {
        val intent = if (forThisApp) Intent(action, Uri.parse("package:${context.packageName}")) else Intent(action)
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
    val telecom = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
    val isXiaomi = listOf("Xiaomi", "Redmi", "POCO").any { Build.MANUFACTURER.equals(it, ignoreCase = true) }
    return listOfNotNull(
        PermissionItem(
            "Default phone app", "Makes and answers your calls", telecom?.defaultDialerPackage == context.packageName, "Default",
            isNeeded = true, opensWhenGranted = true, onAsk = onRequestDefaultDialer
        ),
        PermissionItem(
            "Default messaging app", "Sends and receives your messages", isDefaultSmsAppGranted(context), "Default",
            isNeeded = true, opensWhenGranted = true, onAsk = onRequestDefaultSms
        ),
        PermissionItem(
            "Contacts, calls and messages", "Names, call history, texts and notifications", areAppPermissionsGranted(context),
            isNeeded = true
        ) { open(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, forThisApp = true) },
        PermissionItem(
            "Spam and call screening", "Names callers and blocks spam calls",
            activity is MainActivity && activity.isCallScreeningRoleHeld(), "Active", isNeeded = true
        ) { onRequestCallScreeningRole() },
        // Before Android 10 there is no such role to ask about.
        PermissionItem(
            "Digital assistant", "Say \"call Appa\". Choose this app as the digital assistant app",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isAssistantRoleHeld(context) else null, "Active"
        ) { openAssistantSettings(context) },
        PermissionItem("Show over other apps", "Shows the call bubble during a call", Settings.canDrawOverlays(context), isNeeded = true) {
            open(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, forThisApp = true)
        },
        PermissionItem("Usage access", "Shows calls on the full screen when you are on the home screen", isUsageAccessGranted(context)) {
            open(Settings.ACTION_USAGE_ACCESS_SETTINGS, forThisApp = false)
        },
        PermissionItem("No battery limits", "Calls and messages are never late", isBatteryOptimizationIgnored(context), "Active") {
            open(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, forThisApp = true)
        },
        PermissionItem("Xiaomi pop-ups", "Lock screen and background pop-ups on Xiaomi phones must be on", null) {
            (activity as? MainActivity)?.openXiaomiOtherPermissionsSettings()
        }.takeIf { isXiaomi }
    )
}

@Composable
private fun AssistantPage(context: Context, isAssistant: Boolean, isServiceActive: Boolean, onBack: () -> Unit) {
    var showNames by remember { mutableStateOf(false) }
    SettingsPageFrame(SettingsPage.ASSISTANT, onBack) {
        if (!isAssistant) SettingsGroup {
            PermissionRow(
                PermissionItem("Digital assistant", "Choose this app as the digital assistant app", false) { openAssistantSettings(context) }
            )
        }
        SettingsGroup {
            HeyPhoneSwitch(isServiceActive)
            SettingsDivider()
            SettingsNavRow("Names", "Who Appa, Amma and other spoken names are", { showNames = true })
        }
    }
    if (showNames) AssistantNamesDialog(onClose = { showNames = false })
}

@Composable
private fun SpamPage(context: Context, onBack: () -> Unit) {
    val prefs = remember(context) { settingsPrefs(context) }

    @Composable
    fun row(title: String, summary: String, key: String, default: Boolean) {
        var isOn by remember { mutableStateOf(prefs.getBoolean(key, default)) }
        SettingsSwitchRow(title, summary, isOn) { on ->
            isOn = on
            prefs.edit().putBoolean(key, on).apply()
        }
    }
    SettingsPageFrame(SettingsPage.SPAM, onBack) {
        SettingsGroup {
            row(
                "Smart spam protection", "Marks suspected spam calls and messages. Only clear spam calls are blocked",
                "spam_protection_enabled", true
            )
            SettingsDivider()
            row(
                "Block hidden numbers", "Drops calls that hide their number",
                "block_unknown_numbers", false
            )
        }
        SettingsGroup {
            row(
                "Business names",
                "Shows the Google Maps name of a business that calls you from a number you have not saved. The number is sent to " +
                    "the app's server and Google",
                BUSINESS_CALLER_ID_PREF, true
            )
        }
    }
}

@Composable
private fun UpdatePage(context: Context, activity: Activity, onBack: () -> Unit) {
    SettingsPageFrame(SettingsPage.UPDATE, onBack) {
        SettingsGroup {
            Column(modifier = Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Version ${BuildConfig.VERSION_NAME}", color = oneUiColors().textPrimary, fontSize = 17.sp)
                Text("Build ${BuildConfig.VERSION_CODE}, from GitHub", color = oneUiColors().textSecondary, fontSize = 13.sp)

                val currentDownloadState by AppUpdateManager.downloadState.collectAsState()
                if (currentDownloadState is AppUpdateManager.DownloadState.Downloading) {
                    val state = currentDownloadState as AppUpdateManager.DownloadState.Downloading
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Downloading Update...",
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = if (state.progressPercent >= 0) "${state.progressPercent}%" else "...",
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }

                        if (state.progressPercent >= 0) {
                            LinearProgressIndicator(
                                progress = state.progressPercent / 100f,
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        }

                        val downloadedMb = String.format("%.1f", state.downloadedBytes / (1024f * 1024f))
                        val totalMb = if (state.totalBytes > 0) String.format("%.1f MB", state.totalBytes / (1024f * 1024f)) else "MB"
                        Text(
                            text = "$downloadedMb MB / $totalMb",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                when (val shown = currentDownloadState) {
                    AppUpdateManager.DownloadState.Checking -> Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            text = "Checking for updates...",
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    AppUpdateManager.DownloadState.UpToDate -> Text(
                        text = "You are using the latest version.",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    is AppUpdateManager.DownloadState.Error -> Text(
                        text = shown.message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                    else -> Unit
                }

                // One button. A check with a downloaded file installs that file if it still is the newest release.
                val button = updateButton(currentDownloadState, hasDownloadedUpdate(context, currentDownloadState))
                val install = button == UpdateButton.INSTALL
                Button(
                    onClick = { AppUpdateManager.checkForUpdate(activity, isManual = true) },
                    enabled = button != UpdateButton.CHECKING && button != UpdateButton.DOWNLOADING,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = if (install) ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32)) else ButtonDefaults.buttonColors()
                ) {
                    Icon(
                        if (install) Icons.Default.Download else Icons.Default.Refresh,
                        contentDescription = null, modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(button.label)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HelpPage(context: Context, onBack: () -> Unit) {
    fun lastLines() = com.caller.logging.UltraForensicLogger.dumpLogHistory().takeLast(4000)
    var log by remember { mutableStateOf(lastLines()) }
    SettingsPageFrame(SettingsPage.HELP, onBack) {
        SettingsGroup {
            FlowRow(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                TextButton(onClick = { com.caller.logging.UltraForensicLogger.copyLogHistory(context) }) { Text("Copy Logs") }
                TextButton(onClick = { com.caller.logging.UltraForensicLogger.shareLogHistory(context) }) { Text("Share Logs") }
                TextButton(onClick = { log = lastLines() }) { Text("Refresh") }
                TextButton(onClick = {
                    com.caller.logging.UltraForensicLogger.clearLogs()
                    log = "Logs cleared successfully."
                }) { Text("Clear Logs", color = MaterialTheme.colorScheme.error) }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                    .height(360.dp)
                    .background(Color(0xFF0A0D14), shape = RoundedCornerShape(14.dp))
                    .padding(12.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = log.ifBlank { "No forensic log events recorded yet." },
                    color = Color(0xFF10B981),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

internal fun isAssistantRoleHeld(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true

/** Android has no dialog for asking to be the assistant (the role is not requestable), so its settings page is opened. */
internal fun openAssistantSettings(context: Context) {
    listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).any { page ->
        runCatching { context.startActivity(Intent(page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}

/** "Hey Phone": one switch. Off until the user turns it on; how it listens is the app's business, the line below it says so. */
@Composable
internal fun HeyPhoneSwitch(isServiceActive: Boolean) {
    val context = LocalContext.current
    var isOn by remember { mutableStateOf(HeyPhoneSetting.isOn(context)) }
    val needsAssistant = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !isServiceActive
    fun set(on: Boolean) {
        HeyPhoneSetting.set(context, on)
        isOn = on
        HeyPhone.onSwitched()
        if (on && needsAssistant) openAssistantSettings(context)
    }
    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) set(true) }
    SettingsSwitchRow("Hey Phone", heyPhoneSummary(isOn, HeyPhone.way(context), needsAssistant), isOn) { on ->
        if (on && !HeyPhone.isMicrophoneAllowed(context)) askMicrophone.launch(Manifest.permission.RECORD_AUDIO) else set(on)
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
