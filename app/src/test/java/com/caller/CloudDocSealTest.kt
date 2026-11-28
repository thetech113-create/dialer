package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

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
