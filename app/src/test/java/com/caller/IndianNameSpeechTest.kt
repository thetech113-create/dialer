package com.caller

import org.junit.Assert.assertEquals
import org.junit.Test

class IndianNameSpeechTest {
    private fun say(name: String) = indianNameForEnglishVoice(name)

    @Test
    fun hamsaSoundsLikeHumsaa() {
        // The user's case: the English voice said "Hyamsa"; "Humsaa" sounded right on the phone.
        assertEquals("Humsaa", say("Hamsa"))
        assertEquals("Humsaa", say("HAMSA"))
    }

    @Test
    fun shortABeforeTwoConsonants() {
        assertEquals("Sundeep", say("Sandeep"))
        assertEquals("Lukshmi", say("Lakshmi"))
        assertEquals("Ummaa", say("Amma"))
        assertEquals("Munjunath", say("Manjunath"))
    }

    @Test
    fun namesThatAlreadySoundRightStay() {
        assertEquals("Saket", say("Saket"))
        assertEquals("Rahul", say("Rahul"))
        assertEquals("Mahesh", say("Mahesh"))
        assertEquals("Aarav", say("Aarav"))
    }

    @Test
    fun longAaBeforeRStays() {
        assertEquals("Karthik", say("Karthik"))
        assertEquals("Parvathi", say("Parvathi"))
    }

    @Test
    fun aspiratedPairsCountAsOneSound() {
        // "kh" and "th" are one sound each, so these "a"s stay open.
        assertEquals("Rakhi", say("Rakhi"))
        assertEquals("Rekhaa", say("Rekha"))
    }

    @Test
    fun clusterAtTheEndOfAWordIsLeftAlone() {
        assertEquals("Anand", say("Anand"))
        assertEquals("Bank", say("Bank"))
    }

    @Test
    fun sBeforeAShSoundIsSh() {
        // The user: "Seshu is not Seshu, it is Sheshu".
        assertEquals("Sheshu", say("Seshu"))
        assertEquals("Shashi", say("Sashi"))
        // A real "s" stays.
        assertEquals("Suresh", say("Suresh"))
        assertEquals("Sushmaa", say("Sushma"))
    }

    @Test
    fun everyWordOfANameIsDone() {
        assertEquals("Humsaa Office", say("Hamsa Office"))
    }

    @Test
    fun wordsWithDigitsOrOtherScriptsAreLeftAlone() {
        assertEquals("Amma2", say("Amma2"))
        assertEquals("ಅಮ್ಮ", say("ಅಮ್ಮ"))
    }
}
