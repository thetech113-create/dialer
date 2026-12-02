package com.caller

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The user's report 2026-12-02 ("Toggle not working", log of 8.10.155): the PC link wrote nothing to the log, and when
// it could not start it kept the reason in LinkState.error, which no screen showed; the switch only flipped back.
class PcLinkVisibilityTest {
    private val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }

    @Test
    fun theWindowsPcPageShowsWhyTheLinkDidNotStart() {
        val page = File(folder, "AccountDeviceHistoryManager.kt").readText()
            .substringAfter("fun PcLinkSettings()").substringBefore("private fun getPcLocalAddresses")
        assertTrue(page.contains("LinkState.error"))
        assertTrue("a new tap starts without the old reason", page.contains("LinkState.error = null"))
        assertTrue(page.contains("\"pc_link switch_tapped"))
    }

    @Test
    fun everyStepOfTheLinkIsInTheLog() {
        val service = File(folder, "LinkService.kt").readText()
        for (step in listOf("start_command", "foreground_refused", "server_started", "port_failed", "stopped")) {
            assertTrue(step, service.contains("\"pc_link $step"))
        }
    }
}
