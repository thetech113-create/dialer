package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertNotEquals
import java.net.ServerSocket
import com.caller.link.Identity
import com.caller.link.LinkServer
import com.caller.link.PairStore
import com.caller.link.linkPortCandidates

class PcLinkStatusTest {
    @Test
    fun theConnectedPcIsShownAsConnected() {
        assertTrue(pcRowIsConnected("pc-1", "pc-1"))
        assertEquals("Connected", pcRowStatusText(true))
    }

    @Test
    fun aPairedPcThatIsNotConnectedIsNotShownAsPaired() {
        // The bug: every row said "Paired PC" whether or not the PC was reachable (for example out of range).
        assertFalse(pcRowIsConnected("pc-1", null))
        assertEquals("Not connected", pcRowStatusText(false))
    }

    @Test
    fun anotherPcBeingConnectedDoesNotMakeThisOneConnected() {
        assertFalse(pcRowIsConnected("pc-1", "pc-2"))
    }

    @Test
    fun aBlankIdIsNeverConnected() {
        assertFalse(pcRowIsConnected("", ""))
        assertFalse(pcRowIsConnected("  ", "  "))
    }
}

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

// The user's report 2026-12-02: "Could not open port 38571: EADDRINUSE", so the PC link switch could not be turned on.
// Something else held the port (most likely another copy of the app). The Windows app takes the port from the phone's
// discovery answer and finds the phone by its id, so the link may use another free port.
class LinkServerPortTest {
    private val store = object : PairStore {
        override fun key(pcId: String): ByteArray? = null
        override fun save(pcId: String, pcName: String, key: ByteArray) {}
        override fun remove(pcId: String) {}
    }
    private val listener = object : LinkServer.Listener {
        override fun onPairRequest(pcName: String, sas: String) = false
        override fun onConnected(pcId: String, pcName: String) {}
        override fun onDisconnected() {}
        override fun onMessage(msg: JSONObject) {}
    }

    @Test
    fun whenThePortIsTakenTheLinkStartsOnAnotherOne() {
        ServerSocket(0).use { taken ->
            val server = LinkServer(Identity("phone", "Phone"), store, listener, tcpPort = taken.localPort, udpPort = -1)
            try {
                server.start()
                assertTrue(server.boundPort > 0)
                assertNotEquals("the taken port is not used", taken.localPort, server.boundPort)
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun aFreePortIsUsedAsBefore() {
        val free = ServerSocket(0).use { it.localPort }
        val server = LinkServer(Identity("phone", "Phone"), store, listener, tcpPort = free, udpPort = -1)
        try {
            server.start()
            assertEquals(free, server.boundPort)
        } finally {
            server.stop()
        }
    }

    @Test
    fun theNextPortsAreTriedBeforeAnyFreeOne() {
        assertEquals(listOf(38571, 38572, 38573, 38574, 38575, 38576, 38577, 38578, 38579, 0), linkPortCandidates(38571))
    }
}
