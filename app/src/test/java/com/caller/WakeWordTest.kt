package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class WakeWordTest {
    private val idle = WakeWordState(screenOn = true, locked = false, audioInUse = false, assistantOpen = false)

    // The user's choice (2026-11-30): only with the screen on and unlocked, and the microphone closed during calls.
    @Test
    fun theMicrophoneIsOpenOnlyWhileThePhoneIsInUse() {
        assertTrue(mayListenForWakeWord(idle))
        assertFalse(mayListenForWakeWord(idle.copy(screenOn = false)))
        assertFalse(mayListenForWakeWord(idle.copy(locked = true)))
        assertFalse(mayListenForWakeWord(idle.copy(audioInUse = true)))
        assertFalse(mayListenForWakeWord(idle.copy(assistantOpen = true)))
    }

    // Battery: with the screen off nothing is polled, the service sleeps until the screen comes on.
    @Test
    fun withTheScreenOffNothingIsPolled() {
        assertEquals(0L, wakeWordRecheckMs(idle.copy(screenOn = false)))
        assertTrue(wakeWordRecheckMs(idle.copy(audioInUse = true)) >= 1_000L)
    }

    @Test
    fun everyPartOfTheKeywordIsKnownToTheModel() {
        val folder = listOf("src/main/assets/wakeword", "app/src/main/assets/wakeword").map(::File).first { it.exists() }
        val known = File(folder, "tokens.txt").readLines().map { it.substringBeforeLast(' ') }.toSet()
        val keyword = File(folder, "keywords.txt").readText().trim().split(' ')
        assertEquals("▁HEY▁PHONE", keyword.joinToString(""))
        assertTrue("not in the model: ${keyword - known}", known.containsAll(keyword))
        for (name in listOf("encoder.onnx", "decoder.onnx", "joiner.onnx")) assertTrue(name, File(folder, name).length() > 100_000)
    }

    // 8.10.134 crashed on the first sound (log 2026-11-30): the published encoder adds a 17th frame where its next step
    // needs 16. This is the repaired file; a fresh download of the published one would bring the crash back.
    @Test
    fun theEncoderIsTheRepairedOne() {
        val file = listOf("src/main/assets/wakeword/encoder.onnx", "app/src/main/assets/wakeword/encoder.onnx").map(::File).first { it.exists() }
        val sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("c2dd87acdfd0411760009354d389275a30520d9580bd981e5814403283b46d21", sha256)
    }

    @Test
    fun theListeningServiceIsPrivateAndDeclaredAsMicrophone() {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file)
        val services = doc.getElementsByTagName("service")
        val ns = "http://schemas.android.com/apk/res/android"
        val service = (0 until services.length).map { services.item(it) as Element }.first { it.getAttributeNS(ns, "name") == ".WakeWordService" }
        assertEquals("false", service.getAttributeNS(ns, "exported"))
        assertEquals("microphone", service.getAttributeNS(ns, "foregroundServiceType"))
    }
}
