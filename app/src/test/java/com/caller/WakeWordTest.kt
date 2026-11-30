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
        val keywords = File(folder, "keywords.txt").readLines().map { it.split(' ') }
        assertTrue("not in the model: ${keywords.flatten() - known}", known.containsAll(keywords.flatten()))
        // "phone" is often said "pone" here; the model then writes pon, bone or poem (2 of 21 were heard without these).
        assertEquals(
            listOf("PHONE", "PONE", "PON", "BONE", "POEM").map { "\u2581HEY\u2581$it" },
            keywords.map { it.joinToString("") }
        )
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

    private fun tone(loudest: Int, count: Int = WAKE_SAMPLE_RATE / 10) =
        ShortArray(count) { if (it % 2 == 0) loudest.toShort() else (-loudest).toShort() }

    @Test
    fun quietSoundIsBoostedAndLoudSoundIsNot() {
        val quiet = SoundBoost()
        repeat(30) { quiet.apply(tone(300), 1_600) }
        assertEquals(0.08f, quiet.apply(tone(300), 1_600).max(), 0.01f)
        val loud = SoundBoost()
        repeat(30) { loud.apply(tone(20_000), 1_600) }
        assertTrue(loud.apply(tone(20_000), 1_600).max() <= 20_000 / 32_768f)
        assertEquals(0f, SoundBoost().apply(tone(0), 1_600).max(), 0f)
    }

    // 8.10.136 followed the loudest moment, so one tap on the screen switched the boost off for many seconds (57 -> 29 of
    // 60 clips heard).
    @Test
    fun aTapDoesNotSwitchTheBoostOff() {
        val boost = SoundBoost()
        repeat(30) { boost.apply(tone(300), 1_600) }
        val before = boost.apply(tone(300), 1_600).max()
        boost.apply(ShortArray(1_600) { if (it < 80) 14_000 else 300 }, 1_600)
        repeat(8) { boost.apply(tone(300), 1_600) }
        val after = boost.apply(tone(300), 1_600).max()
        assertTrue("$before -> $after", after > before * 0.7f)
    }

    @Test
    fun theBoostIsLimited() {
        val boost = SoundBoost()
        repeat(60) { boost.apply(tone(3), 1_600) }
        assertTrue(boost.boost <= 40f)
    }

    // A voice that was heard 1 of 14 times was heard 13 of 14 once its own way of saying it was learned (2026-11-30).
    @Test
    fun onlyPhrasesThatCanBeHeyPhoneAreLearned() {
        val start = "\u2581"
        assertTrue(isWakeWordLike(listOf("${start}HA", "IR", "${start}FOR", "M")))
        assertTrue(isWakeWordLike(listOf("${start}HE", "Y", "${start}PO", "N")))
        assertFalse(isWakeWordLike(emptyList()))
        assertFalse("found in other talk", isWakeWordLike(listOf("${start}A")))
        assertFalse(isWakeWordLike(listOf("${start}HERE", "${start}FOR")))
        assertFalse("a sentence", isWakeWordLike(List(12) { "${start}THE" }))
        assertEquals("HEY PON", wakeWordLabel(listOf("${start}HE", "Y", "${start}PO", "N")))
    }

    // The engine gives no stream for a part it does not know, and using that ends the app.
    @Test
    fun aTaughtPhraseWithAnUnknownPartIsLeftOut() {
        val known = setOf("\u2581HE", "Y", "\u2581PO", "N")
        assertEquals("\u2581HE Y \u2581PO N", taughtKeywords(listOf("\u2581HE Y \u2581PO N", "\u2581HE Q", ""), known))
        assertEquals("", taughtKeywords(emptyList(), known))
    }

    @Test
    fun theSelfCheckPhraseIsKnownToTheModel() {
        val folder = listOf("src/main/assets/wakeword", "app/src/main/assets/wakeword").map(::File).first { it.exists() }
        val known = File(folder, "tokens.txt").readLines().map { it.substringBeforeLast(' ') }.toSet()
        assertTrue(known.containsAll(listOf("\u2581", "L", "IGHT", "\u2581UP")))
        assertTrue(File(folder, "check.wav").readBytes().copyOfRange(0, 4).decodeToString() == "RIFF")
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
