package com.caller

/** What the assistant can do. */
internal enum class AssistantAction { CALL, MESSAGE, REDIAL, CALL_BACK }

/** Someone the assistant can call or message. */
internal data class AssistantPerson(val name: String, val number: String)

/** Who a spoken name stands for. */
internal sealed interface AssistantMatch {
    /** Exactly one person; [remembered] = through a name the user taught the assistant. */
    data class One(val person: AssistantPerson, val remembered: Boolean) : AssistantMatch

    /** The user has to choose; [remember] = the choice is kept for this spoken name. */
    data class Several(val people: List<AssistantPerson>, val remember: Boolean) : AssistantMatch

    object None : AssistantMatch
}

/** A spoken command: [who] is the name as spoken, [text] the message (both empty when not used). */
internal data class AssistantRequest(
    val action: AssistantAction,
    val who: String = "",
    val text: String = "",
    val match: AssistantMatch = AssistantMatch.None
)

/** What has to happen next for the person the user asked to call or message. */
internal enum class AssistantStep { MESSAGE, REFUSE_DIAL_CODE, ASK_CALL_PERMISSION, COUNT_DOWN }

internal fun assistantStep(action: AssistantAction, number: String, mayCall: Boolean): AssistantStep = when {
    action == AssistantAction.MESSAGE -> AssistantStep.MESSAGE
    isDialCode(number) -> AssistantStep.REFUSE_DIAL_CODE
    !mayCall -> AssistantStep.ASK_CALL_PERMISSION
    else -> AssistantStep.COUNT_DOWN
}

/** Codes such as *121# can change settings at the operator, so a voice call never dials one, whoever's number it is. */
internal fun isDialCode(number: String): Boolean = sanitizePhoneNumberForCall(number).any { it == '*' || it == '#' }

/** "Calling", "Redialling", "Calling back": shown on the screen and said aloud. */
internal fun callingLabel(action: AssistantAction): String = when (action) {
    AssistantAction.REDIAL -> "Redialling"
    AssistantAction.CALL_BACK -> "Calling back"
    else -> "Calling"
}

internal fun callPhrase(action: AssistantAction, spokenName: String): String = "${callingLabel(action)} $spokenName"

private val politeStart = Regex("""^(?:(?:please|hey|ok|okay|can you|could you)\s+)+""", RegexOption.IGNORE_CASE)
private val politeEnd = Regex("""\s+please$""", RegexOption.IGNORE_CASE)
private val redialCommand =
    Regex("""(?:redial|call again|(?:call|dial)(?: the| my)? last (?:dialled |dialed )?(?:number|call))""", RegexOption.IGNORE_CASE)
private val callBackCommand =
    Regex("""(?:call back|(?:call|return|call back)(?: the| my)? (?:last )?missed (?:call|caller))""", RegexOption.IGNORE_CASE)
private val callCommand =
    Regex("""(?:make a (?:phone )?call to|give a call to|call back|call to|call|dial|ring|phone)\s+(?:my\s+)?(.+)""", RegexOption.IGNORE_CASE)
private val messageCommand =
    Regex("""(?:send (?:an? )?(?:text message|message|text|sms)(?: to)?|(?:message|text|sms)(?: to)?)\s+(?:my\s+)?(.+)""", RegexOption.IGNORE_CASE)
private val messageTextStart = Regex("""^(?:saying|that says)\s+""", RegexOption.IGNORE_CASE)
private val spokenNumber = Regex("""\+?\d{3,15}""")

/** How many of the words after "message" can be the person's name. */
private const val MAX_NAME_WORDS = 4

/** A name the way it is compared: lower case, letters and digits only, single spaces. */
internal fun assistantNameKey(name: String): String =
    name.lowercase().replace(Regex("""[^\p{L}\p{M}\p{N}]+"""), " ").trim()

/**
 * What the user asked for, from the recognizer's guesses in [heard] (best first), or null when none is a command. The
 * best guess decides. When it names nobody known, a lower guess counts as sure only through a remembered name
 * ([names]); a contact found only there is offered, never called by itself.
 */
internal fun understandAssistant(
    heard: List<String>,
    names: Map<String, AssistantPerson>,
    people: List<AssistantPerson>
): AssistantRequest? {
    val requests = heard.mapNotNull { parseCommand(it, names, people) }
    val best = requests.firstOrNull() ?: return null
    val needsName = best.action == AssistantAction.CALL || best.action == AssistantAction.MESSAGE
    if (!needsName || best.match != AssistantMatch.None) return best

    val others = requests.filter { it.action == best.action }
    others.firstOrNull { (it.match as? AssistantMatch.One)?.remembered == true }?.let { return it }
    val offered = others.flatMap { request ->
        when (val match = request.match) {
            is AssistantMatch.One -> listOf(match.person)
            is AssistantMatch.Several -> match.people
            AssistantMatch.None -> emptyList()
        }
    }.distinct()
    return if (offered.isEmpty()) best else best.copy(match = AssistantMatch.Several(offered, remember = true))
}

private fun parseCommand(
    heard: String,
    names: Map<String, AssistantPerson>,
    people: List<AssistantPerson>
): AssistantRequest? {
    val said = heard.trim().trimEnd('.', '?', '!').replace(politeStart, "")
    messageCommand.matchEntire(said)?.let { return messageRequest(it.groupValues[1].trim(), names, people) }

    val call = said.replace(politeEnd, "")
    if (redialCommand.matches(call)) return AssistantRequest(AssistantAction.REDIAL)
    if (callBackCommand.matches(call)) return AssistantRequest(AssistantAction.CALL_BACK)
    val who = callCommand.matchEntire(call)?.groupValues?.get(1)?.trim() ?: return null
    return AssistantRequest(AssistantAction.CALL, who = who, match = findPerson(who, names, people))
}

/** "amma I am coming": the longest start that is a known name is the person, the rest is the text. */
private fun messageRequest(
    said: String,
    names: Map<String, AssistantPerson>,
    people: List<AssistantPerson>
): AssistantRequest {
    val words = said.split(Regex("""\s+"""))
    val known = (minOf(words.size, MAX_NAME_WORDS) downTo 1).firstOrNull { count ->
        findPerson(words.take(count).joinToString(" "), names, people) != AssistantMatch.None
    }
    val nameWords = known ?: 1
    val who = words.take(nameWords).joinToString(" ")
    return AssistantRequest(
        action = AssistantAction.MESSAGE,
        who = who,
        text = words.drop(nameWords).joinToString(" ").replace(messageTextStart, ""),
        match = findPerson(who, names, people)
    )
}

/** A remembered name first, then a spoken number, then a contact's full name, then contacts with every spoken word. */
private fun findPerson(
    who: String,
    names: Map<String, AssistantPerson>,
    people: List<AssistantPerson>
): AssistantMatch {
    val key = assistantNameKey(who)
    names[key]?.let { return AssistantMatch.One(it, remembered = true) }

    val number = who.replace(Regex("""[\s-]"""), "")
    if (spokenNumber.matches(number)) return AssistantMatch.One(AssistantPerson(number, number), remembered = false)
    if (key.isEmpty()) return AssistantMatch.None

    val sameName = people.filter { assistantNameKey(it.name).replace(" ", "") == key.replace(" ", "") }
    val words = key.split(" ")
    val found = sameName.ifEmpty { people.filter { assistantNameKey(it.name).split(" ").containsAll(words) } }
    return when (found.size) {
        0 -> AssistantMatch.None
        1 -> AssistantMatch.One(found.first(), remembered = false)
        else -> AssistantMatch.Several(found, remember = sameName.isEmpty())
    }
}
