package com.caller

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.caller.ui.theme.CallerTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ASSISTANT_TAG = "AssistantActivity"
private const val SPEECH_LANGUAGE = "en-IN"

/** The recognizer's loudness in dB, from quiet to loud speech. */
private const val QUIET_DB = -2f
private const val LOUD_DB = 10f

/**
 * The phone's digital assistant, when the user picks this app in Settings > Default apps > Digital assistant app: it
 * listens to one command and calls or opens a message. Any app can open this screen, so nothing is read from the intent:
 * only what the user says or taps here does anything.
 */
class AssistantActivity : ComponentActivity() {
    private var ui by mutableStateOf<AssistantUi>(AssistantUi.Notice(AssistantNotice.NO_MICROPHONE))
    private var closing by mutableStateOf(false)
    private var contacts by mutableStateOf<List<Contact>>(emptyList())
    private val voiceLevel = mutableFloatStateOf(0f)
    private var loadingContacts: Job? = null
    private var recognizer: SpeechRecognizer? = null
    private var askingPermission = false
    private val names by lazy { AssistantNames(this) }

    /** The call that waits for the call permission. */
    private var waitingCall: AssistantUi.Countdown? = null

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askingPermission = false
        start()
    }

    private val askCallPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askingPermission = false
        val call = waitingCall
        // The answer arrives just before the screen is in front again, and a countdown starts only in front.
        if (call != null && missingCallPermissions().isEmpty()) {
            lifecycleScope.launch { withResumed { proceed(call.request, call.person, call.remembered) } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Calls and messages from a locked phone would be open to anyone holding it.
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            finish()
            return
        }
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        setContent { CallerTheme { Screen() } }
        // The voice needs a moment to start; it has to be ready when the countdown begins.
        CallerAnnouncementManager.init(this)
        begin()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!askingPermission) {
            closing = false
            begin()
        }
    }

    override fun onPause() {
        // Something else came to the front (an incoming call, the lock screen): never dial from behind it.
        stopListening()
        CallerAnnouncementManager.stopAssistantSpeech()
        if (!isFinishing) when (ui) {
            is AssistantUi.Countdown -> notice(AssistantNotice.CANCELLED)
            is AssistantUi.Listening -> notice(AssistantNotice.PAUSED)
            else -> Unit
        }
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        isOpen = true
        WakeWordService.startIfOn(this)
    }

    override fun onStop() {
        super.onStop()
        isOpen = false
        if (!askingPermission && !isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        stopListening()
        super.onDestroy()
    }

    private fun isGranted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun notice(kind: AssistantNotice, heard: String = "") {
        ui = AssistantUi.Notice(kind, heard)
    }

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
            notice(AssistantNotice.NO_MICROPHONE)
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
            notice(AssistantNotice.NO_SPEECH_SERVICE)
            return
        }
        voiceLevel.floatValue = 0f
        ui = AssistantUi.Listening()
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
            val words = heard(partialResults).firstOrNull().orEmpty()
            (ui as? AssistantUi.Listening)?.let { if (words.isNotBlank()) ui = it.copy(heard = words) }
        }

        override fun onResults(results: Bundle?) {
            stopListening()
            understand(heard(results))
        }

        override fun onError(error: Int) {
            stopListening()
            Log.w(ASSISTANT_TAG, "speech_error code=$error")
            notice(
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> AssistantNotice.NOT_HEARD
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> AssistantNotice.OFFLINE
                    else -> AssistantNotice.FAILED
                }
            )
        }

        private fun heard(bundle: Bundle?): List<String> =
            bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) {
            voiceLevel.floatValue = ((rmsdB - QUIET_DB) / (LOUD_DB - QUIET_DB)).coerceIn(0f, 1f)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            (ui as? AssistantUi.Listening)?.let { ui = it.copy(done = true) }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun understand(heard: List<String>) {
        val words = heard.firstOrNull().orEmpty()
        if (words.isNotBlank()) ui = AssistantUi.Listening(words, done = true)
        lifecycleScope.launch { onHeard(heard) }
    }

    private suspend fun onHeard(heard: List<String>) {
        loadingContacts?.join()
        val people = contacts.map { AssistantPerson(it.name, it.phoneNumber) }
        val request = understandAssistant(heard, names.all(), people)
        Log.w(ASSISTANT_TAG, "command action=${request?.action} match=${request?.match?.javaClass?.simpleName}")
        when (request?.action) {
            null -> notice(AssistantNotice.NOT_UNDERSTOOD, heard.firstOrNull().orEmpty())
            AssistantAction.REDIAL -> callFromLog(request, AssistantNotice.NO_CALLS) {
                CallLog.Calls.getLastOutgoingCall(this)?.let { AssistantPerson(nameOf(it), it) }
            }
            AssistantAction.CALL_BACK -> callFromLog(request, AssistantNotice.NO_MISSED_CALLS) { lastMissedCaller() }
            AssistantAction.CALL, AssistantAction.MESSAGE -> when (val match = request.match) {
                is AssistantMatch.One -> proceed(request, match.person)
                is AssistantMatch.Several -> ui = AssistantUi.Choose(request, match)
                AssistantMatch.None -> ui = AssistantUi.WhoIs(request)
            }
        }
    }

    private fun callFromLog(request: AssistantRequest, nobody: AssistantNotice, read: () -> AssistantPerson?) {
        lifecycleScope.launch {
            val person = withContext(Dispatchers.IO) { runCatching(read).getOrNull() }
            if (person == null || !isSafePhoneNumber(person.number)) notice(nobody) else proceed(request, person)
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

    private fun proceed(request: AssistantRequest, person: AssistantPerson, remembered: Boolean = false) {
        if (!inFront()) return
        val countdown = AssistantUi.Countdown(request, person, remembered)
        when (assistantStep(request.action, person.number, mayCall = missingCallPermissions().isEmpty())) {
            AssistantStep.MESSAGE -> openMessage(person, request.text)
            AssistantStep.REFUSE_DIAL_CODE -> notice(AssistantNotice.DIAL_CODE, person.name)
            AssistantStep.ASK_CALL_PERMISSION -> {
                waitingCall = countdown
                notice(AssistantNotice.NO_CALL_PERMISSION)
                requestCallPermission()
            }
            AssistantStep.COUNT_DOWN -> {
                ui = countdown
                val contactName = person.name.takeIf { it != person.number }
                CallerAnnouncementManager.speakAssistantCall(this, request.action, person.number, contactName)
            }
        }
    }

    /** What [WidgetCallActivity] needs to dial. */
    private fun missingCallPermissions(): List<String> =
        listOf(Manifest.permission.CALL_PHONE).filterNot(::isGranted) + DualSimFixes.missingSubscriptionPermissions(this)

    private fun requestCallPermission() {
        askingPermission = true
        askCallPermission.launch(missingCallPermissions().toTypedArray())
    }

    private fun pick(person: AssistantPerson) {
        val shown = ui
        val (request, remember) = when (shown) {
            is AssistantUi.Choose -> shown.request to shown.match.remember
            is AssistantUi.WhoIs -> shown.request to true
            else -> return
        }
        // A dial code is refused for calls, so it is not kept as the answer to a name either.
        if (remember && (request.action == AssistantAction.MESSAGE || !isDialCode(person.number))) {
            names.remember(request.who, person)
        }
        proceed(request, person, remember)
    }

    private fun someoneElse() {
        when (val shown = ui) {
            is AssistantUi.Choose -> ui = AssistantUi.WhoIs(shown.request)
            is AssistantUi.Countdown -> {
                CallerAnnouncementManager.stopAssistantSpeech()
                ui = AssistantUi.WhoIs(shown.request)
            }
            else -> Unit
        }
    }

    /** Dials the way the speed-dial widget does: same dial guard, same SIM choice, same call screen. */
    private fun call() {
        // The countdown may still be running when the screen is closing or has already been left.
        val shown = ui as? AssistantUi.Countdown ?: return
        if (closing || !inFront()) return
        startActivity(
            Intent(this, WidgetCallActivity::class.java).putExtra(Constants.EXTRA_WIDGET_PHONE_NUMBER, shown.person.number)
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

    private fun onMic() {
        val shown = ui
        if (shown is AssistantUi.Listening && recognizer != null) recognizer?.stopListening() else begin()
    }

    private fun onSuggestion(command: String) {
        stopListening()
        understand(listOf(command))
    }

    /** Android shows its permission question only until it is refused twice; after that only its settings page helps. */
    private fun allowMicrophone() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) begin() else openAppSettings()
    }

    private fun allowCalls() {
        if (missingCallPermissions().any(::shouldShowRequestPermissionRationale)) requestCallPermission() else openAppSettings()
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    private fun allowContacts() {
        askingPermission = true
        askPermissions.launch(arrayOf(Manifest.permission.READ_CONTACTS))
    }

    private val actions = AssistantActions(
        onMic = ::onMic,
        onAllowMicrophone = ::allowMicrophone,
        onAllowCalls = ::allowCalls,
        onAllowContacts = ::allowContacts,
        onSuggestion = ::onSuggestion,
        onPick = ::pick,
        onSomeoneElse = ::someoneElse,
        onCall = ::call,
        onClose = {
            stopListening()
            CallerAnnouncementManager.stopAssistantSpeech()
            closing = true
        },
        onClosed = { finish() }
    )

    @Composable
    private fun Screen() {
        BackHandler(onBack = actions.onClose)
        val photos = remember(contacts) { contacts.associate { it.phoneNumber to it.photoUri } }
        AssistantScreen(
            ui = ui,
            closing = closing,
            level = { voiceLevel.floatValue },
            suggestions = remember { assistantSuggestions(names.all().keys) },
            people = remember(contacts) { contacts.map { AssistantPerson(it.name, it.phoneNumber) } },
            hasContactAccess = isGranted(Manifest.permission.READ_CONTACTS),
            photo = { rememberContactPhoto(photos[it.number]) },
            actions = actions
        )
    }

    companion object {
        /** On screen: "Hey Phone" leaves the microphone to it. */
        @Volatile
        internal var isOpen = false
            private set
    }
}

private const val PHOTO_PIXELS = 320

/** The contact photo behind [uri], scaled down for an avatar; null until it is loaded or when there is none. */
@Composable
internal fun rememberContactPhoto(uri: String?): ImageBitmap? {
    val context = LocalContext.current
    var photo by remember(uri) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uri) {
        if (!uri.isNullOrBlank()) photo = withContext(Dispatchers.IO) { loadContactPhoto(context, Uri.parse(uri)) }
    }
    return photo
}

private fun loadContactPhoto(context: Context, uri: Uri): ImageBitmap? = runCatching {
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, size) }
    val options = BitmapFactory.Options().apply {
        inSampleSize = maxOf(1, minOf(size.outWidth, size.outHeight) / PHOTO_PIXELS)
    }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }?.asImageBitmap()
}.getOrNull()
