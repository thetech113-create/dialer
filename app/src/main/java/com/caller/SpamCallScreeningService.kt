@file:Suppress(
    "all", 
    "WARNINGS", 
    "unused", 
    "UNUSED_VARIABLE",
    "UnusedImport", 
    "RemoveRedundantQualifierName", 
    "NAME_SHADOWING", 
    "LiftReturnOrAssignment", 
    "RegExpSimplifiable",
    "UNNECESSARY_SAFE_CALL",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "UselessCallOnNotNull",
    "RedundantSafeCall",
    "DEPRECATION",
    "IfThenToIfEmpty",
    "ifEmpty {...}",
    "SpellCheckingInspection",
    "Typo"
)

package com.caller

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.Connection
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.caller.logging.UltraForensicLogger
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/** True for a caller that shows no usable number: private or hidden caller ID, unknown caller ID, or no digits at all. */
internal fun isHiddenCaller(number: String, presentation: Int): Boolean =
    number.none { it.isDigit() } ||
        presentation == TelecomManager.PRESENTATION_RESTRICTED ||
        presentation == TelecomManager.PRESENTATION_UNKNOWN

class SpamCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) {
            allowCall(callDetails)
            return
        }

        val safeContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) createDeviceProtectedStorageContext() else this
        val appSettings = safeContext.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val isSpamProtectionEnabled = appSettings.getBoolean("spam_protection_enabled", true)
        val isBlockUnknownEnabled = appSettings.getBoolean("block_unknown_numbers", false)

        val incomingNumber = callDetails.handle?.schemeSpecificPart ?: ""
        val cleanNum = incomingNumber.filter { it.isDigit() }

        // --- 1. LOCAL BLACKLIST OVERRIDE ---
        val blocklistPrefs = safeContext.getSharedPreferences("local_spam_blocklist", Context.MODE_PRIVATE)
        if (cleanNum.isNotEmpty() && (blocklistPrefs.getBoolean(cleanNum, false) || (cleanNum.length >= 10 && blocklistPrefs.getBoolean(cleanNum.takeLast(10), false)))) {
            blockCall(callDetails, rejectAndLog = true)
            return
        }

        // --- 2. WHITELIST (Contacts Bypass) ---
        if (incomingNumber.isNotEmpty() && isNumberInContacts(incomingNumber)) {
            allowCall(callDetails)
            return
        }

        // --- 3. BLOCK PRIVATE / HIDDEN CALLERS IF SETTING ENABLED ---
        // Only callers that hide their number. An ordinary number that is not saved in contacts still rings.
        if (isBlockUnknownEnabled && isHiddenCaller(incomingNumber, callDetails.handlePresentation)) {
            UltraForensicLogger.debug("SpamForensics", "BLOCKED_UNKNOWN", "Blocked hidden caller: ${maskPhoneNumber(cleanNum)}")
            blockCall(callDetails, rejectAndLog = true)
            return
        }

        // If smart spam protection is disabled by user in Settings, allow call
        if (!isSpamProtectionEnabled) {
            allowCall(callDetails)
            return
        }

        // --- 4. NETWORK-LEVEL CRYPTOGRAPHIC CHECK (STIR/SHAKEN) ---
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (callDetails.callerNumberVerificationStatus == Connection.VERIFICATION_STATUS_FAILED) {
                UltraForensicLogger.deepest("SpamForensics", "NETWORK_KILL", "STIR/SHAKEN Verification Failed: ${maskPhoneNumber(cleanNum)}")
                blockCall(callDetails, rejectAndLog = true)
                return
            }
        }

        // --- 5. FORENSIC ANALYSIS ---
        val forensicSignal = ZeroDaySpamDetector.analyzeForensicThreat(incomingNumber, this)

        // Drop only clear spam; suspected spam rings, flagged as "Potential spam" on the call screen.
        when (spamDecision(forensicSignal.finalThreatScore, forensicSignal.isWangiriFraud, stirFailed = false)) {
            SpamAction.DROP -> {
                UltraForensicLogger.deepest("SpamForensics", "SPAM_KILL", "Threats: ${forensicSignal.threatSignatures} Score: ${forensicSignal.finalThreatScore}")
                blockCall(callDetails, rejectAndLog = true)
            }
            SpamAction.FLAG -> {
                UltraForensicLogger.deepest("SpamForensics", "SPAM_FLAG", "Threats: ${forensicSignal.threatSignatures} Score: ${forensicSignal.finalThreatScore}")
                flagSuspectedSpam(this, cleanNum)
                allowCall(callDetails)
            }
            SpamAction.ALLOW -> allowCall(callDetails)
        }
    }

    private fun allowCall(callDetails: Call.Details) {
        respondToCall(callDetails, CallResponse.Builder().build())
    }

    private fun blockCall(callDetails: Call.Details, rejectAndLog: Boolean) {
        val response = CallResponse.Builder().apply {
            setDisallowCall(true) 
            setRejectCall(true)   
            setSkipNotification(true) 
            setSkipCallLog(!rejectAndLog) // Delete severe fraud entirely
        }.build()
        respondToCall(callDetails, response)
    }

    private fun isNumberInContacts(phoneNumber: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return false
        }
        try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
            contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)?.use { cursor ->
                return cursor.count > 0
            }
        } catch (e: Exception) {}
        return false
    }
}

data class ForensicSpamSignal(
    val finalThreatScore: Float,
    val isMachineCadence: Boolean,
    val isWangiriFraud: Boolean,
    val isSpoofedEntropy: Boolean,
    val threatSignatures: List<String>
)

object ZeroDaySpamDetector {

    fun analyzeForensicThreat(phoneNumber: String, context: Context): ForensicSpamSignal {
        val cleanNum = phoneNumber.filter { it.isDigit() }
        val signatures = mutableListOf<String>()
        var baseThreatScore = 0f

        if (cleanNum.isEmpty()) {
            return ForensicSpamSignal(
                finalThreatScore = 0f,
                isMachineCadence = false,
                isWangiriFraud = false,
                isSpoofedEntropy = false,
                threatSignatures = emptyList()
            )
        }

        // 1. SHANNON ENTROPY (Fixed range: 10 distinct digits = 3.32)
        // Only flag extreme anomalies (e.g. 0000000000 where entropy is 0.0)
        val entropy = calculateShannonEntropy(cleanNum)
        val isSpoofed = cleanNum.length >= 7 && (entropy < 0.5 || entropy > 3.8)
        if (isSpoofed) {
            baseThreatScore += 25f
            signatures.add("ANOMALOUS_ENTROPY_SPOOFING")
        }

        // 2. WANGIRI FRAUD (High-risk exotic toll prefixes)
        val isWangiri = detectWangiriSignature(phoneNumber)
        if (isWangiri) {
            baseThreatScore += 80f
            signatures.add("WANGIRI_FRAUD_SIGNATURE")
        }

        // 3. TELECOM FORMAT STRICTNESS (Standard numbers are 10 to 15 digits)
        if (cleanNum.length < 3) {
            baseThreatScore += 30f
            signatures.add("NON_STANDARD_LENGTH")
        }

        // 4. ROBOCALLER CADENCE (Requires at least 4 rapid automated calls)
        val callHistory = extractLocalCallHistory(cleanNum, context)
        val isMachine = detectMachineCadence(callHistory)
        if (isMachine) {
            baseThreatScore += 75f
            signatures.add("ROBOCALLER_MACHINE_CADENCE")
        }

        // 5. VELOCITY (High frequency burst: >= 5 calls within 2 minutes)
        val behaviorThreat = analyzeVelocityAndDrops(callHistory)
        baseThreatScore += behaviorThreat

        if (behaviorThreat > 0f) {
            signatures.add("AGGRESSIVE_VELOCITY_OR_DROPS")
        }

        return ForensicSpamSignal(
            finalThreatScore = baseThreatScore.coerceIn(0f, 100f),
            isMachineCadence = isMachine,
            isWangiriFraud = isWangiri,
            isSpoofedEntropy = isSpoofed,
            threatSignatures = signatures
        )
    }

    private fun calculateShannonEntropy(s: String): Double {
        if (s.isEmpty()) return 0.0
        val freq = s.groupingBy { it }.eachCount()
        return freq.values.sumOf { count ->
            val p = count.toDouble() / s.length
            -p * log2(p)
        }
    }

    private fun detectWangiriSignature(number: String): Boolean {
        val highRiskPrefixes = listOf("+247", "+252", "+269", "+371", "+375", "+381", "+685", "+678", "+223", "+225", "+881", "+882")
        return highRiskPrefixes.any { number.startsWith(it) }
    }

    private fun detectMachineCadence(calls: List<Long>): Boolean {
        if (calls.size < 4) return false

        val sortedCalls = calls.sorted()
        val deltas = mutableListOf<Long>()
        for (i in 1 until sortedCalls.size) {
            deltas.add(sortedCalls[i] - sortedCalls[i - 1])
        }

        val meanDelta = deltas.average()
        val variance = deltas.sumOf { (it - meanDelta).pow(2) } / deltas.size
        val standardDeviation = sqrt(variance)

        // Strict machine cadence: exact interval timing with standard deviation < 1 second (1000ms)
        return standardDeviation < 1000.0 && meanDelta > 0
    }

    private fun analyzeVelocityAndDrops(calls: List<Long>): Float {
        if (calls.size >= 5) {
            val timeSpanMinutes = (calls.maxOrNull()!! - calls.minOrNull()!!) / 60000.0
            if (timeSpanMinutes <= 2.0) return 50f
        }
        return 0f
    }

    private fun extractLocalCallHistory(cleanNum: String, context: Context): List<Long> {
        val callTimestamps = mutableListOf<Long>()
        try {
            val selection = "${CallLog.Calls.NUMBER} LIKE ?"
            val args = arrayOf("%$cleanNum%")
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.DATE),
                selection,
                args,
                "${CallLog.Calls.DATE} DESC LIMIT 5"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    callTimestamps.add(cursor.getLong(0))
                }
            }
        } catch (e: Exception) {}
        return callTimestamps
    }
}
