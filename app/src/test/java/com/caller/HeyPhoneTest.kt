package com.caller

import android.media.AudioManager
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HeyPhoneTest {
    @Test
    fun heyPhoneIsFoundHoweverTheRecognizerWritesIt() {
        for (heard in listOf("Hey Phone", "hey, phone!", "hi phone", "Hay phone", "he phone", "hey fone", "heyphone", "hey phone call Appa", "okay hey phone")) {
            assertTrue(heard, isHeyPhone(listOf(heard)))
        }
        assertTrue("a lower guess counts too", isHeyPhone(listOf("they phone", "hey phone")))
    }

    @Test
    fun otherTalkIsNotHeyPhone() {
        for (heard in listOf("", "phone", "the phone is ringing", "they phone", "he phoned me", "hey Vaughn", "here for you", "careful", "hey call my phone", "telephone")) {
            assertFalse(heard, isHeyPhone(listOf(heard)))
        }
        assertFalse(isHeyPhone(emptyList()))
    }

    // Not during calls, and not over music: the recognizer would stop it.
    @Test
    fun itListensOnlyWhenNothingElseUsesSound() {
        assertTrue(mayListenForHeyPhone(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = false))
        assertFalse(mayListenForHeyPhone(locked = true, audioMode = AudioManager.MODE_NORMAL, musicActive = false))
        assertFalse(mayListenForHeyPhone(locked = false, audioMode = AudioManager.MODE_IN_CALL, musicActive = false))
        assertFalse(mayListenForHeyPhone(locked = false, audioMode = AudioManager.MODE_RINGTONE, musicActive = false))
        assertFalse(mayListenForHeyPhone(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = true))
    }

    @Test
    fun afterSilenceItListensAgainSoonAndAfterAProblemLater() {
        assertEquals(300L, heyPhoneRetryMs(null))
        assertEquals(300L, heyPhoneRetryMs(SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals(300L, heyPhoneRetryMs(SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
        assertEquals(5_000L, heyPhoneRetryMs(SpeechRecognizer.ERROR_NETWORK))
        assertEquals(5_000L, heyPhoneRetryMs(SpeechRecognizer.ERROR_RECOGNIZER_BUSY))
        assertNull("no microphone permission", heyPhoneRetryMs(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
    }

    // What people say near the phone does not go into the log, only what was nearly "Hey Phone".
    @Test
    fun onlyNearMissesAreLogged() {
        assertEquals("hey fun", heyPhoneNearMiss(listOf("Hey fun")))
        assertEquals("a phone", heyPhoneNearMiss(listOf("a phone")))
        assertNull(heyPhoneNearMiss(listOf("my password is secret")))
        assertNull(heyPhoneNearMiss(listOf("he said he will come at five")))
        assertNull(heyPhoneNearMiss(emptyList()))
    }

    // The offline engine is gone, with its 27 MB of native code and its microphone service.
    @Test
    fun theOldEngineIsGone() {
        val app = listOf("src/main", "app/src/main").map(::File).first { it.exists() }
        assertFalse(File(app, "assets/wakeword").exists())
        assertFalse(File(app, "AndroidManifest.xml").readText().contains("WakeWord"))
        val build = listOf("build.gradle.kts", "app/build.gradle.kts").map(::File).filter { it.exists() }
        assertFalse(build.any { it.readText().contains("sherpa") })
    }
}
