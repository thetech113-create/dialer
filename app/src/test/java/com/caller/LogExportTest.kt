package com.caller

import com.caller.logging.LogExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class LogExportTest {
    @Test
    fun proximityTimelineKeepsSensorAndDisplayOrderInSharedLogs() {
        val sample = proximitySampleDetails(1_000_000_000L, 998_000_000L, 1_070_000_000L, 0f, 5f, 3, true, false)
        assertTrue(sample.contains("sampleAfterRegisterUs=-2000"))
        assertTrue(sample.contains("deliveryLagUs=72000"))
        assertTrue(sample.contains("rawNear=true acceptedNear=false"))
        val events = listOf("register", "sample $sample", "display state=OFF", "dispose")
        val lines = events.map { "12-21 14:30:29.554 10442 10442 I CallProximity: $it" }
        val recent = LogExport.recentKeyLines(lines.joinToString("\n"), 30_000)
        val out = ByteArrayOutputStream()
        LogExport.write(out, "header", emptyList(), emptyList(), recentAppLog = recent)
        assertTrue(out.toString("UTF-8").contains(lines.joinToString("\n")))
    }

    private fun file(name: String, text: String): File =
        File.createTempFile(name, ".txt").apply { deleteOnExit(); writeText(text) }

    private fun export(sessions: List<File>, appLogs: List<File>, maxBytes: Long, header: String = "H\n"): String {
        val out = ByteArrayOutputStream()
        LogExport.write(out, header, sessions, appLogs, maxBytes)
        return out.toString(Charsets.UTF_8.name())
    }

    @Test
    fun everythingIsExportedOldestFirstWhenItFits() {
        val old = file("old", "11111\n22222\n")
        val new = file("new", "aaaaa\nbbbbb\n")
        val appOld = file("appold", "x1\n")
        val appNew = file("appnew", "x2\n")
        val text = export(listOf(old, new), listOf(appOld, appNew), 100_000)
        assertTrue(text.startsWith("H\n"))
        assertTrue(text.indexOf("11111") < text.indexOf("aaaaa"))
        assertTrue(text.indexOf("bbbbb") < text.indexOf("=== APP LOG"))
        assertTrue(text.indexOf("x1") < text.indexOf("x2"))
        assertFalse(text.contains("older part cut"))
    }

    @Test
    fun theNewestSessionIsKeptWholeAndTheOlderOneStartsAtALine() {
        // 12 bytes for the newest session, 12 of the older one's 18, which starts exactly at a line.
        val old = file("old", "11111\n22222\n33333\n")
        val new = file("new", "aaaaa\nbbbbb\n")
        val text = export(listOf(old, new), emptyList(), maxBytes = 24L + 2L + 1024L)
        assertTrue(text.contains("aaaaa\nbbbbb\n"))
        assertTrue(text.contains("22222\n33333\n"))
        assertFalse(text.contains("11111"))
        assertTrue(text.contains("(older part cut)"))
    }

    @Test
    fun aCutThatLandsInTheMiddleOfALineDropsThatLine() {
        val old = file("old", "11111\n22222\n33333\n")
        val text = export(listOf(old), emptyList(), maxBytes = 10L + 2L + 1024L)
        assertTrue(text.contains("33333\n"))
        // Only the log lines: the "--- file name ---" lines hold a random temp-file number, which can contain 222.
        val logLines = text.lines().filterNot { it.startsWith("---") }.joinToString("\n")
        assertFalse(logLines.contains("222"))
        assertFalse(logLines.contains("11111"))
    }

    @Test
    fun theAppLogGetsAtMostHalfOfTheLimit() {
        val sessions = file("session", "s".repeat(50) + "\n")
        val big = file("applog", (1..400).joinToString("") { "line $it\n" })
        // 4 KB: the app log may take 2 KB, 1 KB is kept back for the titles, the session gets the rest.
        val text = export(listOf(sessions), listOf(big), maxBytes = 4_096L)
        val appPart = text.substringAfter("=== APP LOG")
        assertTrue(appPart.length <= 2_048 + 200)
        assertTrue(appPart.contains("line 400\n"))
        assertFalse(appPart.contains("line 1\n"))
        // The session still fits whole next to it.
        assertTrue(text.contains("s".repeat(50)))
    }

    @Test
    fun emptyAndMissingLogsGiveNoneNotAnError() {
        val empty = file("empty", "")
        val text = export(listOf(empty), emptyList(), 100_000)
        assertEquals(2, Regex("\\(none\\)").findAll(text).count())
    }

    private val callLine = "11-13 19:40:01.100 31909 31909 E CallForensic: [t=1] onCallAdded call=7 state=4"
    private val forensicLine = "11-13 19:40:01.200 31909 31909 W P2P_FORENSIC: ui_launch_owner source=onBringToForeground"
    private val callScreenLine = "11-13 19:40:01.300 31909 31909 D VRI[CallActivity]: onFocusEvent true"
    private val errorLine = "11-13 19:40:01.400 31909 31909 E IJankManager: slideSceneEnd unknown scene 1000"
    private val noiseLine = "11-13 19:40:01.500 31909 32157 D HWUI    : RenderProxy::destroy: this=0xb4"
    private val otherLauncher = "11-13 19:40:01.600 31909 31909 D VRI[PhoneLauncherAlias]: onFocusEvent true"

    @Test
    fun theCallLinesAndErrorsAreKeyLinesAndTheFrameworkChatterIsNot() {
        assertTrue(LogExport.isKeyLine(callLine))
        assertTrue(LogExport.isKeyLine(forensicLine))
        assertTrue(LogExport.isKeyLine(callScreenLine))
        assertTrue(LogExport.isKeyLine(errorLine))
        assertFalse(LogExport.isKeyLine(noiseLine))
        assertFalse(LogExport.isKeyLine(otherLauncher))
        assertFalse(LogExport.isKeyLine("--------- beginning of main"))
        assertFalse(LogExport.isKeyLine(""))
    }

    @Test
    fun theRecentKeyLinesAreTheNewestOnesAndStartAtALine() {
        val log = listOf(noiseLine, callLine, noiseLine, forensicLine, callScreenLine, noiseLine).joinToString("\n")
        assertEquals(listOf(callLine, forensicLine, callScreenLine).joinToString("\n"), LogExport.recentKeyLines(log, 10_000))
        // Only the newest line fits.
        assertEquals(callScreenLine, LogExport.recentKeyLines(log, callScreenLine.length + 2))
        assertEquals("", LogExport.recentKeyLines("", 100))
    }

    @Test
    fun theRecentKeyLinesComeFirstSoACutShortTextStillHoldsThem() {
        val old = file("old", "11111\n22222\n")
        val out = ByteArrayOutputStream()
        LogExport.write(out, "H\n", listOf(old), emptyList(), 100_000, recentAppLog = callLine)
        val text = out.toString(Charsets.UTF_8.name())
        assertTrue(text.indexOf("RECENT KEY LINES") < text.indexOf("FORENSIC EVENTS"))
        assertTrue(text.indexOf("onCallAdded") < text.indexOf("11111"))
    }

    @Test
    fun noRecentSectionIsWrittenWhenThereAreNoKeyLines() {
        val text = export(emptyList(), emptyList(), 100_000)
        assertFalse(text.contains("RECENT KEY LINES"))
    }

    @Test
    fun copyLogsCopiesTheHeaderAndTheNewestKeyLines() {
        val text = LogExport.copyText("H\n", "key line 1\nkey line 2") { "screen text" }
        assertTrue(text.startsWith("H\n"))
        assertTrue(text.indexOf(LogExport.RECENT_KEY_LINES_TITLE) < text.indexOf("key line 1"))
        assertTrue(text.contains("key line 2"))
        assertFalse(text.contains("screen text"))
    }

    @Test
    fun copyLogsCopiesTheScreenTextWhenThereAreNoKeyLines() {
        val text = LogExport.copyText("H\n", "") { "screen text" }
        assertTrue(text.startsWith("H\n"))
        assertTrue(text.contains("screen text"))
        assertFalse(text.contains("RECENT KEY LINES"))
    }
}
