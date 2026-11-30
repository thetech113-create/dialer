package com.caller

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.CallLog
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.caller.ui.theme.CallerTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ASSISTANT_TAG = "AssistantActivity"
private const val COUNTDOWN_SECONDS = 3
private const val SPEECH_LANGUAGE = "en-IN"
private const val HELP_TEXT = "I can call and message. Say \"call Appa\" or \"message Amma I am coming\"."

/** What the assistant is showing. */
private sealed interface AssistantUi {
    data class Listening(val partial: String) : AssistantUi
    data class Say(val text: String) : AssistantUi
    data class Choose(val request: AssistantRequest, val match: AssistantMatch.Several) : AssistantUi
    data class WhoIs(val request: AssistantRequest) : AssistantUi
    data class Countdown(val request: AssistantRequest, val person: AssistantPerson) : AssistantUi
}

/**
 * The phone's digital assistant, when the user picks this app in Settings > Default apps > Digital assistant app: it
 * listens to one command and calls or opens a message. Any app can open this screen, so nothing is read from the intent:
 * only what the user says or taps here does anything.
 */
class AssistantActivity : ComponentActivity() {
    private var ui by mutableStateOf<AssistantUi>(AssistantUi.Say(""))
    private var contacts by mutableStateOf<List<Contact>>(emptyList())
    private var loadingContacts: Job? = null
    private var recognizer: SpeechRecognizer? = null
    private var askingPermission = false
    private val names by lazy { AssistantNames(this) }

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askingPermission = false
        start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Calls and messages from a locked phone would be open to anyone holding it.
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            finish()
            return
        }
        setContent { CallerTheme { AssistantScreen() } }
        begin()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!askingPermission) begin()
    }

    override fun onPause() {
        // Something else came to the front (an incoming call, the lock screen): never dial from behind it.
        stopListening()
        if (!isFinishing) when (ui) {
            is AssistantUi.Countdown -> ui = AssistantUi.Say("Call cancelled.")
            is AssistantUi.Listening -> ui = AssistantUi.Say("Stopped listening.")
            else -> Unit
        }
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!askingPermission && !isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        stopListening()
        super.onDestroy()
    }

    private fun isGranted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun begin() {
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS).filterNot(::isGranted)
        if (missing.isEmpty()) {
            start()
        } else {
            askingPermission = true
            askPermissions.launch(missing.toTypedArray())
        }
    }

    private fun start() {
        if (!isGranted(Manifest.permission.RECORD_AUDIO)) {
            ui = AssistantUi.Say("Allow the microphone so I can hear you.")
            return
        }
        if (isGranted(Manifest.permission.READ_CONTACTS)) {
            loadingContacts = lifecycleScope.launch {
                contacts = withContext(Dispatchers.IO) {
                    runCatching { loadMessagingContacts(this@AssistantActivity) }.getOrDefault(emptyList())
                }
            }
        }
        listen()
    }

    private fun listen() {
        stopListening()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            ui = AssistantUi.Say("This phone has no speech recognition.")
            return
        }
        ui = AssistantUi.Listening("")
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(listener)
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, SPEECH_LANGUAGE)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            )
        }
    }

    private fun stopListening() {
        recognizer?.destroy()
        recognizer = null
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResults(partialResults: Bundle?) {
            if (ui is AssistantUi.Listening) ui = AssistantUi.Listening(heard(partialResults).firstOrNull().orEmpty())
        }

        override fun onResults(results: Bundle?) {
            stopListening()
            val heard = heard(results)
            lifecycleScope.launch { onHeard(heard) }
        }

        override fun onError(error: Int) {
            stopListening()
            Log.w(ASSISTANT_TAG, "speech_error code=$error")
            ui = AssistantUi.Say(
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I did not hear that."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs the internet."
                    else -> "Speech recognition failed (code $error)."
                }
            )
        }

        private fun heard(bundle: Bundle?): List<String> =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private suspend fun onHeard(heard: List<String>) {
        loadingContacts?.join()
        val people = contacts.map { AssistantPerson(it.name, it.phoneNumber) }
        val request = understandAssistant(heard, names.all(), people)
        Log.w(ASSISTANT_TAG, "command action=${request?.action} match=${request?.match?.javaClass?.simpleName}")
        when (request?.action) {
            null -> ui = AssistantUi.Say(HELP_TEXT)
            AssistantAction.REDIAL -> callFromLog(request, "You have not called anyone yet.") {
                CallLog.Calls.getLastOutgoingCall(this)?.let { AssistantPerson(nameOf(it), it) }
            }
            AssistantAction.CALL_BACK -> callFromLog(request, "You have no missed calls.") { lastMissedCaller() }
            AssistantAction.CALL, AssistantAction.MESSAGE -> when (val match = request.match) {
                is AssistantMatch.One -> proceed(request, match.person)
                is AssistantMatch.Several -> ui = AssistantUi.Choose(request, match)
                AssistantMatch.None -> ui = AssistantUi.WhoIs(request)
            }
        }
    }

    private fun callFromLog(request: AssistantRequest, nobody: String, read: () -> AssistantPerson?) {
        lifecycleScope.launch {
            val person = withContext(Dispatchers.IO) { runCatching(read).getOrNull() }
            if (person == null || !isSafePhoneNumber(person.number)) ui = AssistantUi.Say(nobody) else proceed(request, person)
        }
    }

    private fun lastMissedCaller(): AssistantPerson? = contentResolver.query(
        CallLog.Calls.CONTENT_URI,
        arrayOf(CallLog.Calls.NUMBER),
        "${CallLog.Calls.TYPE} = ?",
        arrayOf(CallLog.Calls.MISSED_TYPE.toString()),
        "${CallLog.Calls.DATE} DESC"
    )?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0)?.let { AssistantPerson(nameOf(it), it) } else null
    }

    private fun nameOf(number: String): String {
        val normalized = buildP2PNumberSnapshot(number).normalized
        return contacts.firstOrNull { buildP2PNumberSnapshot(it.phoneNumber).normalized == normalized }?.name ?: number
    }

    private fun inFront() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun proceed(request: AssistantRequest, person: AssistantPerson) {
        if (!inFront()) return
        if (request.action == AssistantAction.MESSAGE) openMessage(person, request.text) else ui = AssistantUi.Countdown(request, person)
    }

    private fun choose(request: AssistantRequest, person: AssistantPerson, remember: Boolean) {
        if (remember) names.remember(request.who, person)
        proceed(request, person)
    }

    /** Dials the way the speed-dial widget does: same dial guard, same SIM choice, same call screen. */
    private fun call(person: AssistantPerson) {
        // The countdown may still be running when the screen has already been left.
        if (!inFront() || ui !is AssistantUi.Countdown) return
        startActivity(
            Intent(this, WidgetCallActivity::class.java).putExtra(Constants.EXTRA_WIDGET_PHONE_NUMBER, person.number)
        )
        finish()
    }

    /** Opens the conversation with the text filled in; only the user's Send sends it. */
    private fun openMessage(person: AssistantPerson, text: String) {
        startActivity(
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(person.number)}"), this, MessagingActivity::class.java)
                .putExtra(EXTRA_SMS_BODY, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finish()
    }

    @Composable
    private fun AssistantScreen() {
        val shown = ui
        if (shown is AssistantUi.WhoIs) {
            AssistantPersonPicker(
                title = "Who is ${spokenLabel(shown.request.who)}?",
                contacts = contacts,
                hasContactAccess = isGranted(Manifest.permission.READ_CONTACTS),
                onRequestContactsPermission = {
                    askingPermission = true
                    askPermissions.launch(arrayOf(Manifest.permission.READ_CONTACTS))
                },
                onBack = { finish() },
                onPick = { choose(shown.request, it, remember = true) }
            )
            return
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.5f))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { finish() },
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
            ) {
                Column(
                    modifier = Modifier.navigationBarsPadding().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    when (shown) {
                        is AssistantUi.Listening -> Title(shown.partial.ifBlank { "Listening…" })
                        is AssistantUi.Say -> {
                            Title(shown.text)
                            Button(onClick = { begin() }) { Text("Try again") }
                        }
                        is AssistantUi.Choose -> ChooseList(shown)
                        is AssistantUi.Countdown -> Countdown(shown)
                        is AssistantUi.WhoIs -> Unit
                    }
                }
            }
        }
    }

    @Composable
    private fun Title(text: String) =
        Text(text = text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

    @Composable
    private fun ChooseList(shown: AssistantUi.Choose) {
        Title(if (shown.request.action == AssistantAction.MESSAGE) "Message whom?" else "Call whom?")
        LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
            items(shown.match.people) { person ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { choose(shown.request, person, shown.match.remember) }
                        .padding(vertical = 12.dp)
                ) {
                    Text(text = person.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = formatSmsPhoneNumberForDisplay(person.number),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        TextButton(onClick = { ui = AssistantUi.WhoIs(shown.request) }) { Text("Someone else") }
    }

    @Composable
    private fun Countdown(shown: AssistantUi.Countdown) {
        var left by remember(shown) { mutableIntStateOf(COUNTDOWN_SECONDS) }
        LaunchedEffect(shown) {
            while (left > 0) {
                delay(1_000)
                left--
            }
            call(shown.person)
        }
        Title("Calling ${shown.person.name} in $left")
        if (shown.person.name != shown.person.number) {
            Text(
                text = formatSmsPhoneNumberForDisplay(shown.person.number),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { finish() }) { Text("Cancel") }
            if (shown.request.who.isNotBlank()) {
                TextButton(onClick = { ui = AssistantUi.WhoIs(shown.request) }) { Text("Someone else") }
            }
        }
    }
}

/** A spoken name as shown on screen: "appa" is shown as "Appa". */
internal fun spokenLabel(spoken: String): String = spoken.replaceFirstChar { it.uppercase() }

/** The Messages contact picker, full screen, asking who a spoken name is. */
@Composable
internal fun AssistantPersonPicker(
    title: String,
    contacts: List<Contact>,
    hasContactAccess: Boolean,
    onRequestContactsPermission: () -> Unit,
    onBack: () -> Unit,
    onPick: (AssistantPerson) -> Unit
) {
    var search by remember { mutableStateOf("") }
    Surface(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.systemBarsPadding()) {
            ContactPickerPage(
                contacts = contacts,
                hasContactAccess = hasContactAccess,
                isContactsLoading = false,
                searchQuery = search,
                titleColor = MaterialTheme.colorScheme.onSurface,
                bodyColor = MaterialTheme.colorScheme.onSurfaceVariant,
                outlineColor = MaterialTheme.colorScheme.outline,
                avatarColor = MaterialTheme.colorScheme.primaryContainer,
                avatarTint = MaterialTheme.colorScheme.onPrimaryContainer,
                onSearchChange = { search = it },
                onBack = onBack,
                onRequestContactsPermission = onRequestContactsPermission,
                onSelectContact = { onPick(AssistantPerson(it.name, it.phoneNumber)) },
                title = title
            )
        }
    }
}
