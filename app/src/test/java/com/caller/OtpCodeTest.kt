package com.caller

import org.junit.Assert.assertEquals
import org.junit.Test

class OtpCodeTest {
    @Test
    fun colonFormat() {
        assertEquals("482913", extractOtpCode("Your OTP: 482913. Do not share it."))
    }

    @Test
    fun otpIsFormat() {
        assertEquals("482913", extractOtpCode("Your OTP is 482913 for login"))
    }

    @Test
    fun codeFirstFormat() {
        assertEquals("482913", extractOtpCode("482913 is your OTP for txn of Rs 2001 at PHONEPE"))
        assertEquals("1234", extractOtpCode("1234 is the verification code for your account"))
    }

    @Test
    fun otpForAmountIsFormat() {
        assertEquals("482913", extractOtpCode("OTP for txn of Rs 2001 is 482913. Valid 10 mins"))
    }

    @Test
    fun codesStartingWith91Or18AreKept() {
        // The old check threw these away as phone numbers.
        assertEquals("918264", extractOtpCode("Your OTP: 918264"))
        assertEquals("182736", extractOtpCode("OTP is 182736"))
    }

    @Test
    fun splitCodeIsJoined() {
        assertEquals("123456", extractOtpCode("Verification code: 123 456"))
    }

    @Test
    fun trailingNumbersAreNotGlued() {
        assertEquals("482913", extractOtpCode("OTP: 482913 10 mins validity"))
    }

    @Test
    fun noCode() {
        assertEquals("", extractOtpCode("Your order has shipped. Call 18001234567 for help."))
        assertEquals("", extractOtpCode("Rs 2001 debited from your account"))
    }

    @Test
    fun numberAfterCallIsNotACode() {
        assertEquals("", extractOtpCode("To get your code call 1800-123-4567"))
    }
}
