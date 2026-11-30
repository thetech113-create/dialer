package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantCommandsTest {
    private val nagaraj = AssistantPerson("Nagaraj", "9000000001")
    private val hamsa = AssistantPerson("Hamsa", "9000000002")
    private val annaStore = AssistantPerson("Anna Store", "9000000003")
    private val ravi1 = AssistantPerson("Ravi", "9000000004")
    private val ravi2 = AssistantPerson("Ravi", "9000000005")
    private val people = listOf(nagaraj, hamsa, annaStore, ravi1, ravi2)
    private val names = mapOf("appa" to nagaraj, "amma" to hamsa)

    private fun understand(vararg heard: String, names: Map<String, AssistantPerson> = this.names) =
        understandAssistant(heard.toList(), names, people)

    @Test
    fun rememberedNamesAreCalledHoweverTheyAreSaid() {
        for (said in listOf("call appa", "Call Appa.", "call my Appa", "please call appa", "dial appa", "make a call to appa", "call appa please")) {
            assertEquals(said, AssistantMatch.One(nagaraj, remembered = true), understand(said)?.match)
        }
        assertEquals(AssistantMatch.One(hamsa, remembered = true), understand("call Amma")?.match)
    }

    @Test
    fun aContactIsCalledByItsOwnName() {
        assertEquals(AssistantMatch.One(hamsa, remembered = false), understand("call Hamsa")?.match)
        assertEquals(AssistantMatch.One(annaStore, remembered = false), understand("call anna store")?.match)
        assertEquals(AssistantMatch.One(nagaraj, remembered = false), understand("call naga raj")?.match)
    }

    @Test
    fun aRememberedNameWinsOverAContactWithTheSameWord() {
        val match = understand("call anna", names = mapOf("anna" to nagaraj))?.match
        assertEquals(AssistantMatch.One(nagaraj, remembered = true), match)
    }

    @Test
    fun onlyWholeWordsMatch() {
        // "ann" must not call "Anna Store", nor "raj" call "Nagaraj".
        assertEquals(AssistantMatch.None, understand("call ann")?.match)
        assertEquals(AssistantMatch.None, understand("call raj")?.match)
    }

    @Test
    fun anUnknownNameIsKeptSoItCanBeAskedFor() {
        val request = understand("call thatha")!!
        assertEquals("thatha", request.who)
        assertEquals(AssistantMatch.None, request.match)
    }

    @Test
    fun sameNamesAreOfferedAndNeverPickedSilently() {
        assertEquals(AssistantMatch.Several(listOf(ravi1, ravi2), remember = false), understand("call Ravi")?.match)
    }

    @Test
    fun aLowerGuessIsSureOnlyThroughARememberedName() {
        assertEquals(AssistantMatch.One(nagaraj, remembered = true), understand("call upper", "call appa")?.match)
        // A contact heard only in a lower guess is offered, not called.
        val request = understand("call humsa", "call hamsa")!!
        assertEquals("humsa", request.who)
        assertEquals(AssistantMatch.Several(listOf(hamsa), remember = true), request.match)
    }

    @Test
    fun numbersAreDialled() {
        assertEquals(AssistantPerson("9876543210", "9876543210"), (understand("call 98765 43210")?.match as AssistantMatch.One).person)
        assertEquals(AssistantPerson("+919876543210", "+919876543210"), (understand("dial +91 98765-43210")?.match as AssistantMatch.One).person)
    }

    @Test
    fun dialCodesAreNotDialledByVoice() {
        assertEquals(AssistantMatch.None, understand("call *#06#")?.match)
        assertEquals(AssistantMatch.None, understand("dial **21*9876543210#")?.match)
    }

    @Test
    fun redialAndCallBackNeedNoName() {
        assertEquals(AssistantAction.REDIAL, understand("redial")?.action)
        assertEquals(AssistantAction.REDIAL, understand("call the last number")?.action)
        assertEquals(AssistantAction.CALL_BACK, understand("call back")?.action)
        assertEquals(AssistantAction.CALL_BACK, understand("call the last missed call")?.action)
        assertEquals(AssistantMatch.One(nagaraj, remembered = true), understand("call back appa")?.match)
    }

    @Test
    fun aMessageIsSplitIntoThePersonAndTheText() {
        for (said in listOf("message Amma I am coming", "send a message to Amma saying I am coming", "text amma I am coming", "send sms to amma I am coming")) {
            val request = understand(said)!!
            assertEquals(said, AssistantAction.MESSAGE, request.action)
            assertEquals(said, AssistantMatch.One(hamsa, remembered = true), request.match)
            assertEquals(said, "I am coming", request.text)
        }
    }

    @Test
    fun theMessageTextKeepsItsWords() {
        assertEquals("I think that Ravi is late please", understand("message amma I think that Ravi is late please")?.text)
        assertEquals("open now", understand("message anna store open now")?.text)
        assertEquals("", understand("message amma")?.text)
    }

    @Test
    fun aMessageToAnUnknownNameAsksForTheFirstWord() {
        val request = understand("message thatha I am coming")!!
        assertEquals("thatha", request.who)
        assertEquals("I am coming", request.text)
        assertEquals(AssistantMatch.None, request.match)
    }

    @Test
    fun anythingElseIsNotACommand() {
        assertNull(understand("what is the weather"))
        assertNull(understand("appa"))
        assertNull(understand("call"))
        assertNull(understand(""))
        assertNull(understandAssistant(emptyList(), names, people))
    }

    @Test
    fun namesInOtherScriptsHaveTheirOwnKey() {
        assertEquals("ಅಪ್ಪ", assistantNameKey("  ಅಪ್ಪ. "))
        assertTrue(assistantNameKey("ಅಪ್ಪ") != assistantNameKey("ಅಮ್ಮ"))
    }

    @Test
    fun everySuggestedCommandIsUnderstood() {
        for (taught in listOf(emptyList(), listOf("appa"), listOf("amma", "appa", "thatha"))) {
            for (suggestion in assistantSuggestions(taught)) {
                assertTrue(suggestion, understandAssistant(listOf(suggestion), names, people) != null)
            }
        }
        assertEquals(listOf("Call Amma", "Call Appa", "Message Amma", "Redial", "Call back"), assistantSuggestions(listOf("amma", "appa", "thatha")))
    }

    @Test
    fun peopleAreFoundByNameOrNumber() {
        assertEquals(listOf(hamsa), filterPeople(people, " HAM "))
        assertEquals(listOf(ravi2), filterPeople(people, "90000 00005"))
        assertEquals(people, filterPeople(people, ""))
        assertEquals(emptyList<AssistantPerson>(), filterPeople(people, "zzz"))
    }

    // Codex review 2026-11-30: a spoken "*121#" was refused, but a contact or a taught name holding it was dialled.
    @Test
    fun aDialCodeIsNeverCalledHoweverItWasReached() {
        val balance = AssistantPerson("Balance", "*121#")
        val forwarding = AssistantPerson("Forwarding", "**21*9876543210#")
        val contact = understandAssistant(listOf("call balance"), names, people + balance)!!.match as AssistantMatch.One
        val taught = understandAssistant(listOf("call my money"), mapOf("money" to forwarding), people)!!.match as AssistantMatch.One
        for (person in listOf(contact.person, taught.person)) {
            assertEquals(person.number, AssistantStep.REFUSE_DIAL_CODE, assistantStep(AssistantAction.CALL, person.number, mayCall = true))
        }
        for (action in listOf(AssistantAction.CALL, AssistantAction.REDIAL, AssistantAction.CALL_BACK)) {
            for (code in listOf("*121#", "#31#9876543210", "*98", "* 1 2 1 #", "##002#")) {
                assertEquals("$action $code", AssistantStep.REFUSE_DIAL_CODE, assistantStep(action, code, mayCall = true))
            }
        }
    }

    @Test
    fun aDialCodeIsRefusedBeforePermissionIsAskedFor() {
        assertEquals(AssistantStep.REFUSE_DIAL_CODE, assistantStep(AssistantAction.CALL, "*121#", mayCall = false))
    }

    // Codex review 2026-11-30: without the call permission the countdown ran and then opened the main screen.
    @Test
    fun thereIsNoCountdownWithoutTheCallPermission() {
        for (action in listOf(AssistantAction.CALL, AssistantAction.REDIAL, AssistantAction.CALL_BACK)) {
            assertEquals(AssistantStep.ASK_CALL_PERMISSION, assistantStep(action, nagaraj.number, mayCall = false))
            assertEquals(AssistantStep.COUNT_DOWN, assistantStep(action, nagaraj.number, mayCall = true))
        }
    }

    @Test
    fun ordinaryNumbersAreCalled() {
        for (number in listOf("9876543210", "+91 98765-43210", "112", "1800 123 4567", "080-22221111,,123")) {
            assertEquals(number, AssistantStep.COUNT_DOWN, assistantStep(AssistantAction.CALL, number, mayCall = true))
        }
    }

    @Test
    fun aMessageNeedsNoCallPermission() {
        assertEquals(AssistantStep.MESSAGE, assistantStep(AssistantAction.MESSAGE, hamsa.number, mayCall = false))
    }

    @Test
    fun theAssistantSaysWhoItCalls() {
        assertEquals("Calling Nagaraj", callPhrase(AssistantAction.CALL, "Nagaraj"))
        assertEquals("Redialling Humsaa", callPhrase(AssistantAction.REDIAL, "Humsaa"))
        assertEquals("Calling back Nagaraj", callPhrase(AssistantAction.CALL_BACK, "Nagaraj"))
    }
}
