package com.caller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentAppsTest {
    @Test
    fun upiAppsAreKnown() {
        assertTrue(isPaymentApp("com.phonepe.app"))
        assertTrue(isPaymentApp("com.google.android.apps.nbu.paisa.user"))
        assertTrue(isPaymentApp("net.one97.paytm"))
    }

    @Test
    fun otherAppsAreNot() {
        assertFalse(isPaymentApp("com.whatsapp"))
        assertFalse(isPaymentApp("com.caller"))
        assertFalse(isPaymentApp(""))
    }
}
