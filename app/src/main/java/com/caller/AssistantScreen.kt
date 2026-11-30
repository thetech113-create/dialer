package com.caller

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PersonSearch
import androidx.compose.material.icons.rounded.PhoneCallback
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.caller.ui.theme.OneUi
import com.caller.ui.theme.OneUiPalette
import com.caller.ui.theme.oneUiColors
import com.caller.ui.theme.oneUiGroupRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val ASSISTANT_COUNTDOWN_SECONDS = 3

/** What the assistant is showing. */
internal sealed interface AssistantUi {
    /** [done] = the speech is over and the words are being understood. */
    data class Listening(val heard: String = "", val done: Boolean = false) : AssistantUi

    data class Notice(val kind: AssistantNotice, val heard: String = "") : AssistantUi
    data class Choose(val request: AssistantRequest, val match: AssistantMatch.Several) : AssistantUi
    data class WhoIs(val request: AssistantRequest) : AssistantUi

    /** [remembered] = this choice was just kept for the spoken name. */
    data class Countdown(
        val request: AssistantRequest,
        val person: AssistantPerson,
        val remembered: Boolean = false
    ) : AssistantUi
}

/** Why the assistant is not listening. */
internal enum class AssistantNotice(val title: String, val detail: String) {
    NOT_HEARD("I didn't hear you", "Tap the microphone and say it again."),
    NOT_UNDERSTOOD("I can call and message", "Tap the microphone, or pick one of these."),
    OFFLINE("No internet", "Understanding speech needs the internet."),
    NO_MICROPHONE("Microphone is off", "Allow the microphone so I can hear you."),
    NO_SPEECH_SERVICE("No speech service", "This phone has no speech recognition."),
    FAILED("That did not work", "Speech recognition stopped. Tap the microphone to try again."),
    PAUSED("Stopped listening", "Tap the microphone to speak."),
    CANCELLED("Call cancelled", "Tap the microphone to speak."),
    NO_CALLS("No calls to redial", "You have not called anyone yet."),
    NO_MISSED_CALLS("No missed calls", "There is nobody to call back."),
    NO_CALL_PERMISSION("Calling is not allowed", "Allow calls so I can call for you."),
    DIAL_CODE("That is a dial code", "Codes like *121# are not called by voice. Use the keypad.")
}

/** Everything the user can do on the assistant screen. */
internal class AssistantActions(
    val onMic: () -> Unit,
    val onAllowMicrophone: () -> Unit,
    val onAllowCalls: () -> Unit,
    val onAllowContacts: () -> Unit,
    val onSuggestion: (String) -> Unit,
    val onPick: (AssistantPerson) -> Unit,
    val onSomeoneElse: () -> Unit,
    val onCall: () -> Unit,
    val onClose: () -> Unit,
    val onClosed: () -> Unit
)

/** A spoken name as shown on screen: "appa" is shown as "Appa". */
internal fun spokenLabel(spoken: String): String = spoken.replaceFirstChar { it.uppercase() }

/** Commands offered as chips: with the names the user taught, or with examples until there are some. */
internal fun assistantSuggestions(taughtNames: Collection<String>): List<String> {
    val names = taughtNames.take(2).map(::spokenLabel)
    val people = if (names.isEmpty()) listOf("Call Appa", "Message Amma") else names.map { "Call $it" } + "Message ${names.first()}"
    return people + listOf("Redial", "Call back")
}

/** The people whose name or number contains [query]. */
internal fun filterPeople(people: List<AssistantPerson>, query: String): List<AssistantPerson> {
    val text = query.trim()
    if (text.isEmpty()) return people
    val digits = text.filter { it.isDigit() }
    return people.filter { person ->
        person.name.contains(text, ignoreCase = true) ||
            (digits.isNotEmpty() && person.number.filter { it.isDigit() }.contains(digits))
    }
}

private val PanelShape = RoundedCornerShape(34.dp)
internal val PanelPadding = 22.dp

/** Panels lower than this (landscape) put things side by side; lower than [SmallPanel] (small phones) make them smaller. */
internal val LowPanel = 420.dp
private val SmallPanel = 560.dp

/** The assistant: a panel over whatever is on screen. [level] is how loud the voice is, 0 to 1. */
@Composable
internal fun AssistantScreen(
    ui: AssistantUi,
    closing: Boolean,
    level: () -> Float,
    suggestions: List<String>,
    people: List<AssistantPerson>,
    hasContactAccess: Boolean,
    photo: @Composable (AssistantPerson) -> ImageBitmap?,
    actions: AssistantActions
) {
    AssistantPanel(closing, ui is AssistantUi.Listening, level, actions.onClose, actions.onClosed) { room ->
        StateContent(ui, room, level, suggestions, people, hasContactAccess, photo, actions)
    }
}

/** The panel that slides over whatever is on screen, with [content] in it. */
@Composable
internal fun AssistantPanel(
    closing: Boolean,
    listening: Boolean,
    level: () -> Float,
    onClose: () -> Unit,
    onClosed: () -> Unit,
    content: @Composable ColumnScope.(room: Dp) -> Unit
) {
    val visible = remember { MutableTransitionState(false) }
    visible.targetState = !closing
    LaunchedEffect(closing, visible.isIdle, visible.currentState) {
        if (closing && visible.isIdle && !visible.currentState) onClosed()
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val panelMaxHeight = maxHeight * 0.88f
        AnimatedVisibility(visibleState = visible, enter = fadeIn(tween(260)), exit = fadeOut(tween(180))) {
            Backdrop(listening = listening, level = level, onClick = onClose)
        }
        AnimatedVisibility(
            visibleState = visible,
            enter = slideInVertically(spring(dampingRatio = 0.82f, stiffness = 320f)) { it } + fadeIn(tween(160)),
            exit = slideOutVertically(tween(200)) { it } + fadeOut(tween(180))
        ) {
            Panel(maxHeight = panelMaxHeight, listening = listening, level = level, onClose = onClose) {
                content(panelMaxHeight)
            }
        }
    }
}

/** Darkens the screen towards the panel, with a glow under it that follows the voice. */
@Composable
private fun Backdrop(listening: Boolean, level: () -> Float, onClick: () -> Unit) {
    val glow by animateFloatAsState(if (listening) 1f else 0.45f, tween(400), label = "glow")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.30f), Color.Black.copy(alpha = 0.78f))))
                val strength = glow * (0.55f + 0.45f * level())
                drawRect(
                    Brush.radialGradient(
                        0f to DialerTeal.copy(alpha = 0.60f * strength),
                        0.55f to DialerBlue.copy(alpha = 0.34f * strength),
                        1f to Color.Transparent,
                        center = Offset(size.width / 2f, size.height),
                        radius = maxOf(size.width * 1.5f, size.height * 0.72f)
                    )
                )
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "Close assistant",
                onClick = onClick
            )
    )
}

@Composable
private fun Panel(
    maxHeight: Dp,
    listening: Boolean,
    level: () -> Float,
    onClose: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = oneUiColors()
    val rim by animateFloatAsState(if (listening) 0.45f + 0.5f * level() else 0f, spring(stiffness = 200f), label = "rim")
    val edge = if (palette.isDark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.05f)
    val rimBlue = if (palette.isDark) DialerBlue else OneUi.Blue
    val scope = rememberCoroutineScope()
    val drag = remember { Animatable(0f) }
    val dismissDistance = with(LocalDensity.current) { 96.dp.toPx() }
    Column(
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 10.dp, vertical = 10.dp)
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .offset { IntOffset(0, drag.value.roundToInt()) }
            .shadow(28.dp, PanelShape, ambientColor = DialerInk, spotColor = DialerInk)
            .clip(PanelShape)
            .background(palette.card)
            .background(Brush.verticalGradient(0f to DialerTeal.copy(alpha = 0.10f), 0.45f to Color.Transparent))
            .border(
                width = 1.5.dp,
                brush = Brush.linearGradient(listOf(lerp(edge, rimBlue, rim), lerp(edge, DialerTeal, rim), edge)),
                shape = PanelShape
            )
            // Taps on the panel must not reach the backdrop, which closes the assistant.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {})
    ) {
        Column(
            modifier = Modifier.draggable(
                orientation = Orientation.Vertical,
                state = rememberDraggableState { delta ->
                    scope.launch { drag.snapTo((drag.value + delta).coerceAtLeast(0f)) }
                },
                onDragStopped = { velocity ->
                    if (drag.value > dismissDistance || velocity > 1_800f) onClose()
                    else drag.animateTo(0f, spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow))
                }
            )
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(palette.textTertiary.copy(alpha = 0.6f))
                    .align(Alignment.CenterHorizontally)
            )
            Header(onClose)
        }
        content()
    }
}

private val OneUiPalette.isDark: Boolean get() = this === OneUi.Dark

@Composable
private fun Header(onClose: () -> Unit) {
    val palette = oneUiColors()
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = PanelPadding, end = 10.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(28.dp).clip(CircleShape).background(Brush.linearGradient(listOf(DialerBlue, DialerTeal))),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Call, contentDescription = null, tint = DialerInk, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = "Assistant",
            color = palette.textSecondary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Close assistant", onClick = onClose),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = palette.textSecondary, modifier = Modifier.size(22.dp))
        }
    }
}

@OptIn(ExperimentalAnimationApi::class)
@Composable
private fun StateContent(
    ui: AssistantUi,
    room: Dp,
    level: () -> Float,
    suggestions: List<String>,
    people: List<AssistantPerson>,
    hasContactAccess: Boolean,
    photo: @Composable (AssistantPerson) -> ImageBitmap?,
    actions: AssistantActions
) {
    AnimatedContent(
        targetState = ui,
        transitionSpec = {
            (fadeIn(tween(240, delayMillis = 80)) + scaleIn(tween(240, delayMillis = 80), initialScale = 0.96f))
                .togetherWith(fadeOut(tween(110)))
                .using(SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 0.9f, stiffness = 420f) })
        },
        // New words or a new reason are not a new screen.
        contentKey = { it::class },
        label = "assistant"
    ) { shown ->
        when (shown) {
            is AssistantUi.Listening -> ListeningContent(shown, room, level, suggestions, actions)
            is AssistantUi.Notice -> NoticeContent(shown, room, suggestions, actions)
            is AssistantUi.Choose -> ChooseContent(shown, room, photo, actions)
            is AssistantUi.WhoIs -> AssistantPersonPicker(
                title = "Who is ${spokenLabel(shown.request.who)}?",
                people = people,
                hasContactAccess = hasContactAccess,
                onAllowContacts = actions.onAllowContacts,
                photo = photo,
                onPick = actions.onPick,
                low = room < LowPanel,
                modifier = if (hasContactAccess) Modifier.fillMaxHeight() else Modifier
            )
            is AssistantUi.Countdown -> CountdownContent(shown, room, photo, actions)
        }
    }
}

// Listening and notices ---------------------------------------------------------------------------------------------

@Composable
private fun ListeningContent(
    shown: AssistantUi.Listening,
    room: Dp,
    level: () -> Float,
    suggestions: List<String>,
    actions: AssistantActions
) {
    val palette = oneUiColors()
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(Unit) { haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
    val low = room < LowPanel
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(spring(dampingRatio = 0.9f, stiffness = 420f))
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = if (low) 48.dp else 104.dp).padding(horizontal = PanelPadding, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            val long = low || shown.heard.length > 60
            Text(
                text = shown.heard.ifBlank { "Listening…" },
                color = if (shown.heard.isBlank()) palette.textTertiary else palette.textPrimary,
                fontSize = if (long) 20.sp else 26.sp,
                lineHeight = if (long) 27.sp else 33.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 5,
                overflow = TextOverflow.Ellipsis
            )
        }
        VoiceOrb(
            mode = if (shown.done) OrbMode.THINKING else OrbMode.LISTENING,
            level = level,
            label = if (shown.done) "Understanding" else "Stop and use what I said",
            low = low,
            onClick = { if (!shown.done) actions.onMic() }
        )
        Caption(if (shown.done) "Understanding…" else "Tap when you are done")
        if (shown.heard.isBlank()) SuggestionRow(suggestions, actions.onSuggestion) else Spacer(Modifier.height(26.dp))
    }
}

@Composable
private fun NoticeContent(shown: AssistantUi.Notice, room: Dp, suggestions: List<String>, actions: AssistantActions) {
    val palette = oneUiColors()
    val low = room < LowPanel
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(if (low) 0.dp else 16.dp))
        if (shown.heard.isNotBlank()) {
            Text(
                text = "“${shown.heard}”",
                color = palette.textTertiary,
                fontSize = 15.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = PanelPadding)
            )
            Spacer(Modifier.height(8.dp))
        }
        Title(shown.kind.title)
        Spacer(Modifier.height(6.dp))
        Detail(shown.kind.detail)
        Spacer(Modifier.height(8.dp))
        if (shown.kind == AssistantNotice.NO_MICROPHONE) {
            AllowButton("Allow microphone", Icons.Rounded.Mic, actions.onAllowMicrophone)
        } else if (shown.kind == AssistantNotice.NO_CALL_PERMISSION) {
            AllowButton("Allow calls", Icons.Rounded.Call, actions.onAllowCalls)
        } else {
            VoiceOrb(mode = OrbMode.IDLE, level = { 0f }, label = "Tap to speak", low = low, onClick = actions.onMic)
            Caption("Tap to speak")
            SuggestionRow(suggestions, actions.onSuggestion)
        }
    }
}

@Composable
internal fun AllowButton(text: String, icon: ImageVector, onClick: () -> Unit) {
    PillButton(
        text = text,
        icon = icon,
        background = OneUi.Blue,
        content = Color.White,
        onClick = onClick,
        modifier = Modifier.padding(horizontal = PanelPadding).padding(top = 12.dp, bottom = PanelPadding).fillMaxWidth()
    )
}

@Composable
internal fun Title(text: String) {
    Text(
        text = text,
        color = oneUiColors().textPrimary,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .padding(horizontal = PanelPadding)
            .semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            }
    )
}

@Composable
internal fun Detail(text: String) {
    Text(
        text = text,
        color = oneUiColors().textSecondary,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = PanelPadding)
    )
}

@Composable
private fun Caption(text: String) {
    Text(text = text, color = oneUiColors().textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
}

@Composable
private fun SuggestionRow(suggestions: List<String>, onSuggestion: (String) -> Unit) {
    val palette = oneUiColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 18.dp, bottom = PanelPadding)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = PanelPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        suggestions.forEach { suggestion ->
            Row(
                modifier = Modifier
                    .height(48.dp)
                    .clip(CircleShape)
                    .background(palette.chip)
                    .clickable(role = Role.Button) { onSuggestion(suggestion) }
                    .padding(start = 14.dp, end = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(suggestionIcon(suggestion), contentDescription = null, tint = OneUi.Blue, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = suggestion,
                    color = palette.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }
}

private fun suggestionIcon(suggestion: String): ImageVector = when {
    suggestion.startsWith("Message") -> Icons.Rounded.Sms
    suggestion == "Redial" -> Icons.Rounded.Replay
    suggestion == "Call back" -> Icons.Rounded.PhoneCallback
    else -> Icons.Rounded.Call
}

internal enum class OrbMode { LISTENING, THINKING, IDLE }

/** The microphone: waves and halos follow the voice while listening, an arc turns while understanding. */
@Composable
internal fun VoiceOrb(mode: OrbMode, level: () -> Float, label: String, low: Boolean, onClick: () -> Unit) {
    val seconds = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(mode) {
        if (mode == OrbMode.IDLE) return@LaunchedEffect
        // Counted from here: the frame clock itself is too large a number for smooth Float steps.
        val start = withInfiniteAnimationFrameMillis { it }
        while (true) withInfiniteAnimationFrameMillis { seconds.floatValue = (it - start) / 1_000f }
    }
    val voice by animateFloatAsState(
        targetValue = if (mode == OrbMode.LISTENING) level() else 0f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 240f),
        label = "voice"
    )
    val waves by animateFloatAsState(if (mode == OrbMode.LISTENING) 1f else 0f, tween(320), label = "waves")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.92f else 1f, spring(dampingRatio = 0.6f), label = "press")
    val halo = oneUiColors().let { if (it.isDark) DialerBlue else OneUi.Blue }

    val coreSize = if (low) 60.dp else 76.dp
    Box(modifier = Modifier.fillMaxWidth().height(if (low) 100.dp else 142.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.matchParentSize()) {
            if (waves > 0.01f) drawVoiceWaves(seconds.floatValue, voice, waves)
            val core = coreSize.toPx() / 2f
            // The outer halo of the loudest voice just reaches the top and bottom edge.
            val outside = size.height / 2f - core
            drawCircle(halo.copy(alpha = 0.10f), radius = core + outside * (0.38f + 0.60f * voice))
            drawCircle(halo.copy(alpha = 0.16f), radius = core + outside * (0.18f + 0.30f * voice))
            if (mode == OrbMode.THINKING) {
                val radius = core + 9.dp.toPx()
                drawArc(
                    brush = Brush.linearGradient(listOf(DialerBlue, DialerTeal)),
                    startAngle = seconds.floatValue * 300f % 360f,
                    sweepAngle = 100f,
                    useCenter = false,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2, radius * 2),
                    style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
        Box(
            modifier = Modifier
                .scale(press)
                .size(coreSize)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(DialerBlue, DialerTeal)))
                .drawBehind {
                    drawRect(
                        Brush.radialGradient(
                            listOf(Color.White.copy(alpha = 0.50f), Color.Transparent),
                            center = Offset(size.width * 0.34f, size.height * 0.24f),
                            radius = size.width * 0.75f
                        )
                    )
                }
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Mic, contentDescription = null, tint = DialerInk, modifier = Modifier.size(coreSize * 0.45f))
        }
    }
}

/** Three waves across the panel, flat at both edges; [voice] makes them taller, [visible] fades them. */
private fun DrawScope.drawVoiceWaves(seconds: Float, voice: Float, visible: Float) {
    val middle = size.height / 2f
    val steps = 72
    for (layer in 0..2) {
        val height = size.height * (0.035f + 0.27f * voice) * (1f - layer * 0.24f)
        val path = Path()
        for (step in 0..steps) {
            val along = step / steps.toFloat()
            val edge = sin(along * PI).toFloat()
            val phase = along * (2.2f + layer * 0.7f) * 2f * PI.toFloat() - seconds * (3.4f - layer * 0.8f) + layer * 1.7f
            val y = middle + sin(phase) * height * edge * edge
            if (step == 0) path.moveTo(0f, y) else path.lineTo(along * size.width, y)
        }
        drawPath(
            path = path,
            brush = Brush.horizontalGradient(
                0f to Color.Transparent,
                0.25f to OneUi.Blue.copy(alpha = (0.85f - layer * 0.25f) * visible),
                0.75f to DialerTeal.copy(alpha = (0.85f - layer * 0.25f) * visible),
                1f to Color.Transparent
            ),
            style = Stroke(width = (2.6f - layer * 0.5f).dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

// Calling -----------------------------------------------------------------------------------------------------------

@Composable
private fun CountdownContent(
    shown: AssistantUi.Countdown,
    room: Dp,
    photo: @Composable (AssistantPerson) -> ImageBitmap?,
    actions: AssistantActions
) {
    val haptics = LocalHapticFeedback.current
    val call by rememberUpdatedState(actions.onCall)
    var left by remember(shown) { mutableIntStateOf(ASSISTANT_COUNTDOWN_SECONDS) }
    // Real time, never an animation: with animations turned off in the phone's settings an animation ends at once, and
    // the call would be placed with no time to cancel it.
    LaunchedEffect(shown) {
        while (left > 0) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            delay(1_000)
            left--
        }
        call()
    }
    val ring = remember(shown) { Animatable(1f) }
    LaunchedEffect(shown) { ring.animateTo(0f, tween(ASSISTANT_COUNTDOWN_SECONDS * 1_000, easing = LinearEasing)) }

    val low = room < LowPanel
    val someoneElse = shown.request.who.isNotBlank()
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        // Only this part scrolls: Cancel is always on screen.
        val person = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
        if (low) {
            Row(
                modifier = person.fillMaxWidth().padding(horizontal = PanelPadding),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CountdownAvatar(shown.person, 92.dp, left, { ring.value }, photo)
                Spacer(Modifier.width(20.dp))
                Column(modifier = Modifier.weight(1f)) { CountdownText(shown, centered = false) }
            }
        } else {
            Column(modifier = person.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(8.dp))
                CountdownAvatar(shown.person, if (room < SmallPanel) 108.dp else 136.dp, left, { ring.value }, photo)
                Spacer(Modifier.height(14.dp))
                CountdownText(shown, centered = true)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = PanelPadding, end = PanelPadding, top = if (low) 12.dp else 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val palette = oneUiColors()
            PillButton("Cancel", null, palette.chip, palette.textPrimary, actions.onClose, Modifier.weight(1f))
            if (low && someoneElse) {
                PillButton("Someone else", null, OneUi.Blue.copy(alpha = 0.14f), OneUi.Blue, actions.onSomeoneElse, Modifier.weight(1f))
            }
            PillButton("Call now", Icons.Rounded.Call, OneUi.CallGreen, Color.White, actions.onCall, Modifier.weight(1f))
        }
        if (someoneElse && !low) {
            Box(
                modifier = Modifier
                    .padding(vertical = 8.dp)
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = actions.onSomeoneElse)
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(text = "Someone else", color = OneUi.Blue, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Spacer(Modifier.height(if (low) 14.dp else PanelPadding))
        }
    }
}

/** The person in a ring that runs out, with the seconds left. */
@Composable
private fun CountdownAvatar(
    person: AssistantPerson,
    size: Dp,
    secondsLeft: Int,
    ring: () -> Float,
    photo: @Composable (AssistantPerson) -> ImageBitmap?
) {
    val palette = oneUiColors()
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(size)) {
        Canvas(modifier = Modifier.fillMaxSize().padding(4.dp)) {
            val line = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            drawArc(palette.chip, 0f, 360f, useCenter = false, style = line)
            drawArc(OneUi.CallGreen, -90f, 360f * ring(), useCenter = false, style = line)
        }
        PersonAvatar(person, size * 0.79f, photo)
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(size * 0.29f)
                .clip(CircleShape)
                .background(palette.card)
                .padding(3.dp)
                .clip(CircleShape)
                .background(OneUi.CallGreen)
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = secondsLeft.coerceAtLeast(1).toString(),
                color = Color.White,
                fontSize = (size.value * 0.13f).sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun CountdownText(shown: AssistantUi.Countdown, centered: Boolean) {
    val palette = oneUiColors()
    val person = shown.person
    val known = person.name != person.number
    val number = formatSmsPhoneNumberForDisplay(person.number)
    val name = if (known) person.name else number
    val side = if (centered) PanelPadding else 0.dp
    Text(text = callingLabel(shown.request.action), color = palette.textSecondary, fontSize = 15.sp)
    Text(
        text = name,
        color = palette.textPrimary,
        fontSize = if (centered) 28.sp else 24.sp,
        lineHeight = if (centered) 34.sp else 29.sp,
        fontWeight = FontWeight.Bold,
        textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .padding(horizontal = side)
            .semantics {
                heading()
                liveRegion = LiveRegionMode.Assertive
                contentDescription = "Calling $name in $ASSISTANT_COUNTDOWN_SECONDS seconds"
            }
    )
    if (known) Text(text = number, color = palette.textSecondary, fontSize = 15.sp, modifier = Modifier.padding(top = 2.dp))
    if (shown.remembered) {
        Row(
            modifier = Modifier
                .padding(top = 10.dp, start = side, end = side)
                .clip(CircleShape)
                .background(OneUi.CallGreen.copy(alpha = 0.14f))
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = OneUi.CallGreen, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = "I'll remember ${spokenLabel(shown.request.who)} is ${person.name}",
                color = palette.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun PillButton(
    text: String,
    icon: ImageVector?,
    background: Color,
    content: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(56.dp)
            .clip(CircleShape)
            .background(background)
            .clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text = text, color = content, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

// Choosing a person -------------------------------------------------------------------------------------------------

@Composable
private fun ChooseContent(
    shown: AssistantUi.Choose,
    room: Dp,
    photo: @Composable (AssistantPerson) -> ImageBitmap?,
    actions: AssistantActions
) {
    val people = shown.match.people
    val message = shown.request.action == AssistantAction.MESSAGE
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(if (room < LowPanel) 0.dp else 10.dp))
        Title("Which ${spokenLabel(shown.request.who)}?")
        Spacer(Modifier.height(4.dp))
        Detail(if (message) "Choose who to message" else "Choose who to call")
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            // The list runs to the panel's edge, so it is never cut above it.
            contentPadding = PaddingValues(horizontal = PanelPadding, vertical = 18.dp)
        ) {
            itemsIndexed(people) { index, person ->
                PersonRow(
                    person = person,
                    isFirst = index == 0,
                    isLast = false,
                    photo = photo,
                    trailing = {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background((if (message) OneUi.Blue else OneUi.CallGreen).copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (message) Icons.Rounded.Sms else Icons.Rounded.Call,
                                contentDescription = null,
                                tint = if (message) OneUi.Blue else OneUi.CallGreen,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    },
                    onClick = { actions.onPick(person) }
                )
            }
            item { SomeoneElseRow(actions.onSomeoneElse) }
        }
    }
}

@Composable
private fun SomeoneElseRow(onClick: () -> Unit) {
    val palette = oneUiColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .oneUiGroupRow(isFirst = false, isLast = true, color = palette.rowColor)
            .clip(RoundedCornerShape(bottomStart = OneUi.CardRadius, bottomEnd = OneUi.CardRadius))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(44.dp).clip(CircleShape).background(OneUi.Blue.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.PersonSearch, contentDescription = null, tint = OneUi.Blue, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Text(text = "Someone else", color = OneUi.Blue, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Rows stand on the panel, which is already the card colour. */
private val OneUiPalette.rowColor: Color get() = if (isDark) chip.copy(alpha = 0.62f) else background

/** A searchable list of people, asking who a spoken name is. Also used by Settings > Assistant Names. */
@Composable
internal fun AssistantPersonPicker(
    title: String,
    people: List<AssistantPerson>,
    hasContactAccess: Boolean,
    onAllowContacts: () -> Unit,
    photo: @Composable (AssistantPerson) -> ImageBitmap?,
    onPick: (AssistantPerson) -> Unit,
    modifier: Modifier = Modifier,
    low: Boolean = false
) {
    var query by remember { mutableStateOf("") }
    val found = remember(people, query) { filterPeople(people, query) }
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(if (low) 0.dp else 10.dp))
        Title(title)
        if (!low) {
            Spacer(Modifier.height(4.dp))
            Detail(if (hasContactAccess) "Choose once. I'll remember it for next time." else "Allow contacts to choose a person.")
        }
        Spacer(Modifier.height(if (low) 8.dp else 16.dp))
        if (!hasContactAccess) {
            PillButton(
                text = "Allow contacts",
                icon = null,
                background = OneUi.Blue,
                content = Color.White,
                onClick = onAllowContacts,
                modifier = Modifier.padding(PanelPadding).fillMaxWidth()
            )
            return@Column
        }
        SearchField(query, onChange = { query = it })
        if (found.isEmpty()) {
            Spacer(Modifier.height(36.dp))
            Title(if (query.isBlank()) "No contacts" else "No contact found")
            Spacer(Modifier.height(6.dp))
            Detail(if (query.isBlank()) "Your contacts list is empty." else "Try another name or number.")
            Spacer(Modifier.height(36.dp))
        } else {
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(start = PanelPadding, end = PanelPadding, top = 6.dp, bottom = PanelPadding)
            ) {
                itemsIndexed(found, key = { _, person -> person.number }) { index, person ->
                    PersonRow(
                        person = person,
                        isFirst = index == 0,
                        isLast = index == found.lastIndex,
                        photo = photo,
                        trailing = {},
                        onClick = { onPick(person) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    val palette = oneUiColors()
    BasicTextField(
        value = query,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = palette.textPrimary, fontSize = 16.sp),
        cursorBrush = SolidColor(OneUi.Blue),
        modifier = Modifier.fillMaxWidth().padding(horizontal = PanelPadding).semantics { contentDescription = "Search contacts" },
        decorationBox = { field ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(CircleShape)
                    .background(palette.rowColor)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (query.isEmpty()) Text(text = "Search name or number", color = palette.textTertiary, fontSize = 16.sp)
                    field()
                }
                if (query.isNotEmpty()) {
                    Box(
                        modifier = Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { onChange("") },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear search", tint = palette.textSecondary, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    )
}

@Composable
private fun PersonRow(
    person: AssistantPerson,
    isFirst: Boolean,
    isLast: Boolean,
    photo: @Composable (AssistantPerson) -> ImageBitmap?,
    trailing: @Composable RowScope.() -> Unit,
    onClick: () -> Unit
) {
    val palette = oneUiColors()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .oneUiGroupRow(isFirst, isLast, palette.rowColor)
            .clip(
                RoundedCornerShape(
                    topStart = if (isFirst) OneUi.CardRadius else 0.dp,
                    topEnd = if (isFirst) OneUi.CardRadius else 0.dp,
                    bottomStart = if (isLast) OneUi.CardRadius else 0.dp,
                    bottomEnd = if (isLast) OneUi.CardRadius else 0.dp
                )
            )
            .clickable(role = Role.Button, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PersonAvatar(person, 44.dp, photo)
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = person.name,
                    color = palette.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(text = formatSmsPhoneNumberForDisplay(person.number), color = palette.textSecondary, fontSize = 14.sp, maxLines = 1)
            }
            trailing()
        }
        if (!isLast) {
            Box(Modifier.padding(start = 74.dp, end = 16.dp).fillMaxWidth().height(1.dp).background(palette.textTertiary.copy(alpha = 0.18f)))
        }
    }
}

@Composable
private fun PersonAvatar(person: AssistantPerson, size: Dp, photo: @Composable (AssistantPerson) -> ImageBitmap?) {
    val picture = photo(person)
    if (picture != null) {
        Image(
            bitmap = picture,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(CircleShape)
        )
        return
    }
    val color = Color(SpeedDialWidgetProvider.getAvatarColor(person.name))
    val letter = person.name.firstOrNull { it.isLetter() }?.uppercaseChar()
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Brush.verticalGradient(listOf(lerp(color, Color.White, 0.22f), color))),
        contentAlignment = Alignment.Center
    ) {
        if (letter != null) {
            Text(text = letter.toString(), color = Color.White, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.SemiBold)
        } else {
            Icon(Icons.Rounded.Dialpad, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.42f))
        }
    }
}
