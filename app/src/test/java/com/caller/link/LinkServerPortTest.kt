package com.caller.link

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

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
