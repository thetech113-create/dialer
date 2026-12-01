package com.caller

import android.media.AudioManager
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertNull(heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = false, otherRecording = false))
        assertEquals("locked", heyPhoneWaitReason(locked = true, audioMode = AudioManager.MODE_NORMAL, musicActive = false, otherRecording = false))
        assertEquals("call", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_IN_CALL, musicActive = false, otherRecording = false))
        assertEquals("call", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_RINGTONE, musicActive = false, otherRecording = false))
        assertEquals("music", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = true, otherRecording = false))
        assertEquals("recording", heyPhoneWaitReason(locked = false, audioMode = AudioManager.MODE_NORMAL, musicActive = false, otherRecording = true))
    }

    private val inOtherApps = HeyPhoneState(
        on = true, inOtherApps = true, appInFront = false, serviceBound = true, screenOn = true, assistantOpen = false
    )

    @Test
    fun inOtherAppsItListensOnlyWithItsOwnSwitchOn() {
        assertTrue(heyPhoneRuns(inOtherApps))
        assertFalse(heyPhoneRuns(inOtherApps.copy(on = false)))
        assertFalse("its own switch is off", heyPhoneRuns(inOtherApps.copy(inOtherApps = false)))
        assertFalse("Android does not keep it running", heyPhoneRuns(inOtherApps.copy(serviceBound = false)))
        assertFalse(heyPhoneRuns(inOtherApps.copy(screenOn = false)))
        assertFalse("the assistant has the microphone", heyPhoneRuns(inOtherApps.copy(assistantOpen = true)))
    }

    // As confirmed working by the user in 8.10.139: it needs only the first switch.
    @Test
    fun withTheAppInFrontNothingChanged() {
        val inApp = inOtherApps.copy(inOtherApps = false, appInFront = true, serviceBound = false)
        assertTrue(heyPhoneRuns(inApp))
        assertFalse(heyPhoneRuns(inApp.copy(on = false)))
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

    /** How often speech began, and how many tenths of a second of it would go to the recognizer. */
    private fun heardBy(gate: SpeechGate, levels: List<Float>): Pair<Int, Int> {
        var begun = 0
        var sent = 0
        var before = false
        for (level in levels) {
            val now = gate.next(level, sharp = level * 0.3f)
            if (now && !before) begun++
            if (now) sent++
            before = now
        }
        return begun to sent
    }

    private fun quiet(tenths: Int, level: Float = 0.0005f) = List(tenths) { level }
    private val heyPhone = listOf(0.01f, 0.03f, 0.04f, 0.02f, 0.03f, 0.04f, 0.02f)

    // The user's report 2026-12-01: the microphone went on and off all the time. In silence nothing may start.
    @Test
    fun silenceAndSteadyNoiseStartNothing() {
        assertEquals(0 to 0, heardBy(SpeechGate(), quiet(600)))
        assertEquals("a fan", 0 to 0, heardBy(SpeechGate(), List(600) { if (it % 2 == 0) 0.010f else 0.012f }))
        assertEquals("a muted microphone", 0 to 0, heardBy(SpeechGate(), quiet(600, level = 0f)))
        assertEquals("one tap on the screen", 0 to 0, heardBy(SpeechGate(), quiet(50) + 0.3f + quiet(50)))
    }

    @Test
    fun aSentenceIsNoticedInAQuietRoomAndOverAFan() {
        val room = heardBy(SpeechGate(), quiet(50) + heyPhone + quiet(50))
        assertEquals(1, room.first)
        assertTrue("sent ${room.second}", room.second in 6..20)
        val fan = heardBy(SpeechGate(), quiet(50, level = 0.008f) + heyPhone + quiet(50, level = 0.008f))
        assertEquals(1, fan.first)
        // As quiet as the user's own speech in the log of 2026-11-30 20:20 (0.005 and more).
        assertEquals(1, heardBy(SpeechGate(), quiet(50) + List(7) { 0.005f } + quiet(50)).first)
        assertEquals("two sentences", 2, heardBy(SpeechGate(), quiet(50) + heyPhone + quiet(30) + heyPhone + quiet(30)).first)
    }

    // A television or a long talk must not be sent on and on.
    @Test
    fun longTalkIsCutOffUntilThereIsAPause() {
        val long = heardBy(SpeechGate(), quiet(50) + List(300) { if (it % 7 == 0) 0.02f else 0.05f })
        assertEquals(1, long.first)
        assertTrue("sent ${long.second}", long.second <= 50)
    }

    @Test
    fun itGoesBackToTheOldWayOnlyWhenTheRecognizerDoesNotTakeTheSound() {
        val refused = OwnSoundCheck(works = false)
        repeat(2) { refused.sessionOver(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }
        assertTrue(refused.failed)
        val ignored = OwnSoundCheck(works = false)
        repeat(2) { ignored.sessionOver(words = true, openedMicrophone = true, error = null) }
        assertTrue("it opened the microphone itself", ignored.failed)
        val deaf = OwnSoundCheck(works = false)
        repeat(6) { deaf.sessionOver(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_NO_MATCH) }
        assertTrue(deaf.failed)
        val offline = OwnSoundCheck(works = false)
        repeat(20) { offline.sessionOver(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_NETWORK) }
        assertFalse("no internet says nothing about it", offline.failed)
        val good = OwnSoundCheck(works = false)
        good.sessionOver(words = true, openedMicrophone = false, error = null)
        repeat(20) { good.sessionOver(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_NO_MATCH) }
        assertFalse("noises are not words", good.failed)
        assertTrue(good.works)
        repeat(4) { good.sessionOver(words = false, openedMicrophone = false, error = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }
        assertTrue("refused from now on", good.failed)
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
