package com.caller

import android.media.AudioManager
import android.speech.SpeechRecognizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class HeyPhoneTest {
    @Test
    fun heyPhoneIsFoundHoweverTheRecognizerWritesIt() {
        for (heard in listOf("Hey Phone", "hey, phone!", "hi phone", "Hay phone", "he phone", "hey fone", "heyphone", "hey phone call Appa", "okay hey phone")) {
            assertNotNull(heard, heyPhoneSaid(listOf(heard)))
        }
        assertEquals("a lower guess counts too", "hey phone", heyPhoneSaid(listOf("they phone", "Hey, Phone")))
    }

    @Test
    fun otherTalkIsNotHeyPhone() {
        for (heard in listOf("", "phone", "the phone is ringing", "they phone", "he phoned me", "hey Vaughn", "here for you", "careful", "hey call my phone", "telephone")) {
            assertNull(heard, heyPhoneSaid(listOf(heard)))
        }
        assertNull(heyPhoneSaid(emptyList()))
    }

    // Not during calls, and not over music: the recognizer would stop it.
    @Test
    fun itListensOnlyWhenNothingElseUsesSound() {
        assertNull(heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = false, otherRecording = false))
        assertEquals("locked", heyPhoneWaitReason(locked = true, audioMode = AudioManager.MODE_NORMAL, musicActive = false, otherRecording = false))
        assertEquals("call", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_IN_CALL, musicActive = false, otherRecording = false))
        assertEquals("call", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_RINGTONE, musicActive = false, otherRecording = false))
        assertEquals("music", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = true, otherRecording = false))
        assertEquals("recording", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = false, otherRecording = true))
    }

    private val inOtherApps = HeyPhoneState(on = true, appInFront = false, serviceBound = true, screenOn = true, assistantOpen = false)

    @Test
    fun itListensInThisAppAndInOtherApps() {
        assertTrue(heyPhoneRuns(inOtherApps))
        assertTrue(heyPhoneRuns(inOtherApps.copy(appInFront = true, serviceBound = false)))
        assertFalse(heyPhoneRuns(inOtherApps.copy(on = false)))
        assertFalse(heyPhoneRuns(inOtherApps.copy(appInFront = true, on = false)))
        assertFalse("Android does not keep it running", heyPhoneRuns(inOtherApps.copy(serviceBound = false)))
        assertFalse(heyPhoneRuns(inOtherApps.copy(screenOn = false)))
        assertFalse("the assistant has the microphone", heyPhoneRuns(inOtherApps.copy(assistantOpen = true)))
    }

    // Four switches became one (user, 2026-12-01). It also listens in other apps: who had that off is asked again.
    @Test
    fun onlyWhoHadSaidYesToOtherAppsTooStaysOn() {
        assertTrue("the user's phone", isHeyPhoneOn(on = true, inOtherApps = true, sdk = 36))
        assertFalse(isHeyPhoneOn(on = true, inOtherApps = false, sdk = 36))
        assertFalse(isHeyPhoneOn(on = false, inOtherApps = true, sdk = 36))
        assertTrue("there were no other apps before Android 12", isHeyPhoneOn(on = true, inOtherApps = false, sdk = 30))
    }

    @Test
    fun theSwitchSaysWhetherAnythingIsSentOnline() {
        assertTrue(heyPhoneSummary(true, HeyPhoneWay.ON_DEVICE, needsAssistant = false).contains("Nothing is sent online until the assistant opens"))
        assertTrue(heyPhoneSummary(true, HeyPhoneWay.ONLINE, needsAssistant = false).contains("may be sent online"))
        assertTrue(heyPhoneSummary(false, HeyPhoneWay.ON_DEVICE, needsAssistant = false).contains("may what is said be sent online"))
        assertTrue(heyPhoneSummary(false, HeyPhoneWay.ONLINE, needsAssistant = false).contains("may be sent online"))
        assertTrue(heyPhoneSummary(true, HeyPhoneWay.ON_DEVICE, needsAssistant = true).contains("choose None"))
    }

    @Test
    fun theRecognizerOnThePhoneIsGivenUpOnlyWhenItNeverHeardAWord() {
        assertTrue(isOnDeviceDeaf(hasHeard = false, seconds = 90, loudMoments = 12))
        assertFalse("too early", isOnDeviceDeaf(hasHeard = false, seconds = 89, loudMoments = 50))
        assertFalse("nobody spoke", isOnDeviceDeaf(hasHeard = false, seconds = 290, loudMoments = 11))
        assertFalse("it has worked on this phone", isOnDeviceDeaf(hasHeard = true, seconds = 290, loudMoments = 200))
    }

    // Android's recognizer takes 16-bit samples with the low byte first.
    @Test
    fun theSoundIsWrittenLowByteFirst() {
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0xFF.toByte(), 0xFF.toByte()), soundBytes(shortArrayOf(0x1234, -1)))
    }

    // Below Android 12 choosing such an assistant would replace the phone's own speech recognizer, for every app.
    @Test
    fun theAssistantServiceExistsOnlyFromAndroid12() {
        val res = listOf("src/main/res", "app/src/main/res").map(::File).first { it.exists() }
        assertTrue(File(res, "values/bools.xml").readText().contains("<bool name=\"hey_phone_service\">false</bool>"))
        assertTrue(File(res, "values-v31/bools.xml").readText().contains("<bool name=\"hey_phone_service\">true</bool>"))
    }

    @Test
    fun onlyAndroidCanReachTheAssistantService() {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val ns = "http://schemas.android.com/apk/res/android"
        val services = doc.getElementsByTagName("service").let { list -> (0 until list.length).map { list.item(it) as Element } }
        for (name in listOf(".HeyPhoneService", ".HeyPhoneSessionService")) {
            val service = services.first { it.getAttributeNS(ns, "name") == name }
            assertEquals(name, "android.permission.BIND_VOICE_INTERACTION", service.getAttributeNS(ns, "permission"))
            assertEquals(name, "@bool/hey_phone_service", service.getAttributeNS(ns, "enabled"))
        }
        // Android wants its name, but it must never be offered to other apps as a recognizer.
        val recognition = services.first { it.getAttributeNS(ns, "name") == ".HeyPhoneRecognitionService" }
        assertEquals("false", recognition.getAttributeNS(ns, "exported"))
        assertEquals(0, recognition.getElementsByTagName("intent-filter").length)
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

    // The user's report 2026-12-01: the microphone goes on and off. One long session keeps it open; where that does not work
    // it has to go back to the short ones by itself (8.10.141 did not, and Hey Phone was dead).
    @Test
    fun aLongSessionIsGivenUpWhenThePhoneRefusesItOrHearsNothing() {
        val refused = LongSessionCheck()
        refused.over(words = false, error = SpeechRecognizer.ERROR_CLIENT)
        assertFalse("once can be an accident", refused.failed)
        refused.over(words = false, error = SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        assertTrue(refused.failed)
        val afterWords = LongSessionCheck()
        afterWords.over(words = true, error = null)
        repeat(2) { afterWords.over(words = false, error = SpeechRecognizer.ERROR_AUDIO) }
        assertTrue("words from before do not protect it", afterWords.failed)
        val deaf = LongSessionCheck()
        deaf.running(seconds = 59, words = false, loudMoments = 30)
        assertFalse("too early to tell", deaf.failed)
        deaf.running(seconds = 61, words = false, loudMoments = 8)
        assertTrue(deaf.failed)
    }

    @Test
    fun aLongSessionInAQuietRoomGoesOn() {
        val quiet = LongSessionCheck()
        repeat(50) { quiet.over(words = false, error = SpeechRecognizer.ERROR_NO_MATCH) }
        repeat(50) { quiet.over(words = false, error = SpeechRecognizer.ERROR_NETWORK) }
        quiet.running(seconds = 290, words = false, loudMoments = 3)
        quiet.running(seconds = 290, words = true, loudMoments = 100)
        assertFalse(quiet.failed)
    }

    // Codex 2026-12-01: a recognizer that ignores the sound opens the microphone itself and still gives words.
    @Test
    fun theSteadyMicrophoneIsGivenUpWhenTheRecognizerDoesNotTakeTheSound() {
        val refused = SteadyCheck()
        assertFalse(refused.fails(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_CLIENT))
        assertTrue(refused.fails(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_AUDIO))
        val ownMicrophone = SteadyCheck()
        assertFalse(ownMicrophone.fails(words = true, openedMicrophone = true, error = null))
        assertTrue("its words prove nothing", ownMicrophone.fails(words = true, openedMicrophone = true, error = null))
        val afterWords = SteadyCheck()
        assertFalse(afterWords.fails(words = true, openedMicrophone = false, error = null))
        assertFalse(afterWords.fails(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
        assertTrue("words from before do not protect it", afterWords.fails(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_AUDIO))
        val quiet = SteadyCheck()
        repeat(50) { assertFalse("silence", quiet.fails(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_NO_MATCH)) }
        repeat(50) { assertFalse("no internet", quiet.fails(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_NETWORK)) }
    }

    // The user 2026-12-07 (log 19:35): another app's recording that started as a session began was blamed on the recognizer,
    // twice, so the steady microphone was left and the microphone went on and off. It is the recognizer's only if it ended
    // when the recognizer was cancelled.
    @Test
    fun aRecordingIsTheRecognizersOnlyIfItEndedWithIt() {
        assertTrue("gone with the recognizer", recognizerOpenedMicrophone(seenAtStart = setOf(41), stillRecording = emptySet()))
        assertFalse("still going: another app", recognizerOpenedMicrophone(seenAtStart = setOf(41), stillRecording = setOf(41)))
        assertFalse("one of them still going", recognizerOpenedMicrophone(seenAtStart = setOf(41, 57), stillRecording = setOf(57)))
        assertTrue("a different one now is not the one seen", recognizerOpenedMicrophone(seenAtStart = setOf(41), stillRecording = setOf(90)))
    }

    @Test
    fun theSoundFromBetweenTwoSessionsIsKept() {
        val ring = SoundRing(3)
        assertEquals(0, ring.all().size)
        for (i in 1..5) ring.add(byteArrayOf(i.toByte()))
        assertEquals(listOf<Byte>(3, 4, 5), ring.all().map { it.single() })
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
