package com.caller

// A code of 4-8 digits, also written in two halves ("123 456", "123-456").
private const val CODE = """(\d{3,4}[\s-]?\d{3,4}|\d{4,8})\b"""

private val OTP_PATTERNS = listOf(
    // "OTP: 123456", "OTP is 123456", "Verification code - 1234", "code 482913"
    Regex("""(?i)\b(?:otp|code|passcode)\b(?:\s+is)?\s*[:\-]?\s*$CODE"""),
    // "OTP for txn of Rs 2001 is 482913"
    Regex("""(?i)\b(?:otp|code|passcode)\b.{0,40}?\bis\s*[:\-]?\s*$CODE"""),
    // "482913 is your OTP", "1234 is the verification code"
    Regex("""(?i)\b(\d{4,8})\s+is\s+(?:your|the)\s+(?:\w+\s+){0,3}?(?:otp|code|passcode)\b"""),
)

/** The one-time code in an SMS or notification text, or "" when it has none. */
fun extractOtpCode(text: String): String {
    for (pattern in OTP_PATTERNS) {
        for (match in pattern.findAll(text)) {
            val code = match.groupValues[1].filter(Char::isDigit)
            // A number after the word "call" is a phone number, not a code.
            if (code.length in 4..8 && !text.contains("call.*$code".toRegex(RegexOption.IGNORE_CASE))) return code
        }
    }
    return ""
}
