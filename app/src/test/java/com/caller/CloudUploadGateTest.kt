package com.caller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

/**
 * Audit F-PRIV-1: the cloud topics are public ntfy.sh topics, and the shared account's topic name comes from the
 * phone's own number. A phone with no linked phone on that account used to upload its last 80 calls there anyway
 * (app log 2026-11-17 09:12: "calls uploaded (3612 B); no linked devices known yet"). Nothing may be uploaded or
 * announced on an account that nobody is paired on.
 */
class CloudUploadGateTest {
    @Test
    fun sharedAccountWithNoLinkedPhoneUploadsNothing() {
        assertFalse(cloudAccountHasReader(isPrivateLink = false, hasPairedPeer = false))
    }

    @Test
    fun sharedAccountWithALinkedPhoneStillSyncs() {
        // A phone paired before one-way links (trust-store peer on the shared account) keeps syncing as before.
        assertTrue(cloudAccountHasReader(isPrivateLink = false, hasPairedPeer = true))
    }

    @Test
    fun privateLinkAlwaysHasAReader() {
        // The source of a link does not list its receiver as a peer, but the receiver reads the link's documents.
        assertTrue(cloudAccountHasReader(isPrivateLink = true, hasPairedPeer = false))
        assertTrue(cloudAccountHasReader(isPrivateLink = true, hasPairedPeer = true))
    }
}

class CloudDocSealTest {
    private val link = "link_0123456789abcdef0123456789abcdef"
    private val doc = """{"deviceId":"dev_1","calls":[{"remoteNumber":"9876543210","contactName":"Amma"}]}"""

    @Test
    fun sealedDocumentOpensWithTheSameLink() {
        val (iv, ct) = sealCloudText(link, doc)
        assertEquals(doc, openCloudText(link, iv, ct))
        // The link id's letter case does not matter (ids are lowercased everywhere else too).
        assertEquals(doc, openCloudText(link.uppercase(), iv, ct))
    }

    @Test
    fun sealedTextHidesTheCalls() {
        val (_, ct) = sealCloudText(link, doc)
        assertFalse(ct.contains("9876543210"))
        assertFalse(ct.contains("Amma"))
    }

    @Test
    fun anotherLinkCannotOpenIt() {
        val (iv, ct) = sealCloudText(link, doc)
        assertNull(openCloudText("link_ffffffffffffffffffffffffffffffff", iv, ct))
    }

    @Test
    fun changedDocumentIsRefused() {
        val (iv, ct) = sealCloudText(link, doc)
        val flipped = (if (ct[3] == 'A') 'B' else 'A').let { ct.substring(0, 3) + it + ct.substring(4) }
        assertNull(openCloudText(link, iv, flipped))
    }
}
