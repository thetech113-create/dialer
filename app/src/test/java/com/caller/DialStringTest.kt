package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit F-DIAL-1: every call (contact, recent row, widget, tel: link) goes through sanitizePhoneNumberForCall. It
 * dropped the pause (,) and wait (;) marks and cut the text to 15 characters, so an extension was dialed as part of
 * the number and a long USSD code was sent cut short.
 */
class DialStringTest {
    @Test
    fun formattingIsStillRemoved() {
        assertEquals("+919876543210", sanitizePhoneNumberForCall("+91 98765-43210"))
        assertEquals("08012345678", sanitizePhoneNumberForCall("(080) 1234 5678"))
    }

    @Test
    fun pauseAndWaitMarksAreKept() {
        // "Call, pause, then dial 123": without the pause the extension became part of the number.
        assertEquals("08012345678,,123", sanitizePhoneNumberForCall("080-12345678,,123"))
        assertEquals("18001234567;4321#", sanitizePhoneNumberForCall("1800 123 4567;4321#"))
    }

    @Test
    fun longUssdCodesAreNotCut() {
        assertEquals("*141*9876543210*100#", sanitizePhoneNumberForCall("*141*9876543210*100#"))
        assertTrue(isSafePhoneNumber("*141*9876543210*100#"))
    }

    @Test
    fun aFullLengthInternationalNumberKeepsItsLastDigit() {
        // E.164 allows 15 digits; with the "+" that is 16 characters.
        assertEquals("+123456789012345", sanitizePhoneNumberForCall("+123456789012345"))
        assertTrue(isSafePhoneNumber("+123456789012345"))
    }

    @Test
    fun shortAndEmptyInputStayInvalid() {
        assertFalse(isSafePhoneNumber(""))
        assertFalse(isSafePhoneNumber("12"))
        assertTrue(isSafePhoneNumber("100"))
    }
}

/**
 * 2026-11-23: *#2864#*#* typed on the keypad was placed as a call, so the call screen opened and showed "Ending".
 * It is not a phone number and not a USSD code (those end with #), so it must not be dialled.
 */
class DialCodeTest {
    @Test
    fun aCodeEndingInStarIsNotDialled() {
        assertEquals(DialCode.NotDialable, dialCodeOf("*#2864#*#*"))
        assertEquals(DialCode.NotDialable, dialCodeOf("#12*"))
    }

    @Test
    fun androidSecretCodesGoToThePhoneNotTheNetwork() {
        assertEquals(DialCode.Secret("4636"), dialCodeOf("*#*#4636#*#*"))
    }

    @Test
    fun numbersAndUssdCodesAreStillCalled() {
        for (s in listOf("9876543210", "+919876543210", "*123#", "*#06#", "#31#9876543210", "*31#9876543210", "18001234567,1*", "*2864#")) {
            assertEquals(s, DialCode.Call, dialCodeOf(s))
        }
    }
}

class PasteChipTest {
    private val copiedAt = 1_000_000L

    @Test
    fun aFreshCopyIsShownForTheRestOfItsLifetime() {
        val remaining = PasteChip().remainingMs(copiedAt, copiedAt + 10_000L)
        assertEquals(PasteChip.LIFETIME_MS - 10_000L, remaining)
    }

    @Test
    fun theChipVanishesOnceItsLifetimeIsOver() {
        assertEquals(0L, PasteChip().remainingMs(copiedAt, copiedAt + PasteChip.LIFETIME_MS))
        assertEquals(0L, PasteChip().remainingMs(copiedAt, copiedAt + PasteChip.LIFETIME_MS + 5_000L))
    }

    @Test
    fun aCopyThatWasPastedIsNotOfferedAgain() {
        val chip = PasteChip()
        chip.markUsed(copiedAt)
        assertEquals(0L, chip.remainingMs(copiedAt, copiedAt + 1_000L))
    }

    @Test
    fun aNewCopyIsOfferedEvenAfterAnEarlierOneWasPasted() {
        val chip = PasteChip()
        chip.markUsed(copiedAt)
        // The same digits copied again have a newer copy time, so they are a new copy.
        assertTrue(chip.remainingMs(copiedAt + 30_000L, copiedAt + 31_000L) > 0L)
    }

    @Test
    fun aCopyWithNoKnownTimeIsNotOffered() {
        assertEquals(0L, PasteChip().remainingMs(0L, copiedAt))
    }

    @Test
    fun aCopyTimedInTheFutureNeverShowsLongerThanTheLifetime() {
        assertEquals(PasteChip.LIFETIME_MS, PasteChip().remainingMs(copiedAt + 5_000L, copiedAt))
    }
}

class KeypadCallActionTest {
    @Test
    fun aTypedNumberIsDialed() {
        assertEquals(KeypadCallAction.Dial("9876543210"), keypadCallAction("9876543210", "9123456789"))
    }

    @Test
    fun aTypedNumberIsDialedEvenWithNoRecentCall() {
        assertEquals(KeypadCallAction.Dial("100"), keypadCallAction("100", ""))
    }

    @Test
    fun anEmptyKeypadOnlyShowsTheLastNumberAndNeverDials() {
        // The bug: the first tap on an empty keypad placed the call at once.
        val action = keypadCallAction("", "9123456789")
        assertEquals(KeypadCallAction.ShowLastNumber("9123456789"), action)
        assertFalse(action is KeypadCallAction.Dial)
    }

    @Test
    fun theSecondTapDialsTheNumberThatWasShown() {
        val first = keypadCallAction("", "9123456789") as KeypadCallAction.ShowLastNumber
        // The keypad now holds that number, so the next tap dials it.
        assertEquals(KeypadCallAction.Dial("9123456789"), keypadCallAction(first.number, "9123456789"))
    }

    @Test
    fun anEditedLastNumberIsDialedAsEdited() {
        val first = keypadCallAction("", "9123456789") as KeypadCallAction.ShowLastNumber
        val edited = first.number.dropLast(1) + "0"
        assertEquals(KeypadCallAction.Dial("9123456780"), keypadCallAction(edited, "9123456789"))
    }

    @Test
    fun anEmptyKeypadWithNoRecentCallDoesNothing() {
        assertEquals(KeypadCallAction.Nothing, keypadCallAction("", ""))
        assertEquals(KeypadCallAction.Nothing, keypadCallAction("", "   "))
    }

    @Test
    fun noEmptyKeypadInputEverDials() {
        listOf("", " ", "9123456789", "+919123456789").forEach { last ->
            assertFalse(keypadCallAction("", last) is KeypadCallAction.Dial)
        }
        assertTrue(keypadCallAction("1", "") is KeypadCallAction.Dial)
    }
}

class KeypadClearAfterCallTest {
    @Test
    fun theKeypadIsClearedWhenItsNumberWasDialed() {
        assertTrue(keypadShowsDialedNumber("9876543210", "9876543210"))
    }

    @Test
    fun aFormattedDialedNumberStillMatchesTheKeypad() {
        assertTrue(keypadShowsDialedNumber("+919876543210", "+91 98765-43210"))
    }

    @Test
    fun aRedialedNumberShownOnTheKeypadIsCleared() {
        val shown = (keypadCallAction("", "9123456789") as KeypadCallAction.ShowLastNumber).number
        assertTrue(keypadShowsDialedNumber(shown, "9123456789"))
    }

    @Test
    fun aCallToAnotherNumberLeavesTheKeypadAlone() {
        assertFalse(keypadShowsDialedNumber("98765", "9123456789"))
    }

    @Test
    fun anEmptyKeypadHasNothingToClear() {
        assertFalse(keypadShowsDialedNumber("", "9123456789"))
        assertFalse(keypadShowsDialedNumber("", ""))
        assertFalse(keypadShowsDialedNumber("9876543210", ""))
    }
}

class DeferredKeypadClearTest {
    @Test
    fun aPartlyTypedNumberIsClearedWhenAContactSuggestedForItIsCalled() {
        val clear = DeferredKeypadClear()
        // "99014" typed, then the matching contact (9901407810) tapped on the keypad screen.
        clear.request("99014", "9901407810", keypadOnScreen = true)
        assertEquals("", clear.digitsOnceHidden("99014"))
    }

    @Test
    fun aCallFromAnotherScreenLeavesAPartlyTypedNumberAlone() {
        val clear = DeferredKeypadClear()
        clear.request("99014", "9901407810", keypadOnScreen = false)
        assertEquals("99014", clear.digitsOnceHidden("99014"))
    }

    @Test
    fun aNumberEditedAfterTheSuggestionWasCalledIsNotCleared() {
        val clear = DeferredKeypadClear()
        clear.request("99014", "9901407810", keypadOnScreen = true)
        assertEquals("990145", clear.digitsOnceHidden("990145"))
    }

    @Test
    fun anEmptyKeypadHasNothingToClearEvenOnScreen() {
        val clear = DeferredKeypadClear()
        clear.request("", "9901407810", keypadOnScreen = true)
        assertEquals("", clear.digitsOnceHidden(""))
        assertEquals("1", clear.digitsOnceHidden("1"))
    }

    @Test
    fun theKeypadIsClearedOnlyOnceItIsHidden() {
        val clear = DeferredKeypadClear()
        clear.request("9876543210", "9876543210", keypadOnScreen = false)
        // Nothing is returned until the keypad is hidden, so the keypad cannot be seen empty before the call screen opens.
        assertEquals("", clear.digitsOnceHidden("9876543210"))
    }

    @Test
    fun aCallThatDidNotStartKeepsTheNumber() {
        val clear = DeferredKeypadClear()
        clear.request("9876543210", "9876543210", keypadOnScreen = false)
        clear.cancel()
        assertEquals("9876543210", clear.digitsOnceHidden("9876543210"))
    }

    @Test
    fun hidingTheKeypadWithNoCallPlacedChangesNothing() {
        assertEquals("98765", DeferredKeypadClear().digitsOnceHidden("98765"))
    }

    @Test
    fun aCallToAnotherNumberLeavesTheKeypadAlone() {
        val clear = DeferredKeypadClear()
        clear.request("98765", "9123456789", keypadOnScreen = false)
        assertEquals("98765", clear.digitsOnceHidden("98765"))
    }

    @Test
    fun aNumberTypedAfterTheCallIsNotCleared() {
        val clear = DeferredKeypadClear()
        clear.request("9876543210", "9876543210", keypadOnScreen = false)
        assertEquals("1234", clear.digitsOnceHidden("1234"))
    }

    @Test
    fun theClearHappensOnlyOnce() {
        val clear = DeferredKeypadClear()
        clear.request("9876543210", "9876543210", keypadOnScreen = false)
        assertEquals("", clear.digitsOnceHidden("9876543210"))
        // The next time the keypad is hidden (a later visit), a number typed meanwhile stays.
        assertEquals("9876543210", clear.digitsOnceHidden("9876543210"))
    }
}

class CallScreenShownTest {
    @Test
    fun everyListenerIsToldWhenTheCallScreenIsShown() {
        var first = 0
        var second = 0
        val a: () -> Unit = { first++ }
        val b: () -> Unit = { second++ }
        CallScreenShown.add(a)
        CallScreenShown.add(b)
        CallScreenShown.notifyShown()
        CallScreenShown.remove(a)
        CallScreenShown.remove(b)
        assertEquals(1, first)
        assertEquals(1, second)
    }

    @Test
    fun aRemovedListenerIsNotToldAgain() {
        var calls = 0
        val listener: () -> Unit = { calls++ }
        CallScreenShown.add(listener)
        CallScreenShown.remove(listener)
        CallScreenShown.notifyShown()
        assertEquals(0, calls)
    }

    @Test
    fun theSameListenerAddedTwiceIsToldOnce() {
        var calls = 0
        val listener: () -> Unit = { calls++ }
        CallScreenShown.add(listener)
        CallScreenShown.add(listener)
        CallScreenShown.notifyShown()
        CallScreenShown.remove(listener)
        assertEquals(1, calls)
    }
}
