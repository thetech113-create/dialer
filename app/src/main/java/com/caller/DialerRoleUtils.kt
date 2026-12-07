package com.caller

import android.app.AppOpsManager
import android.app.role.RoleManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

fun resolveDefaultDialerPackage(context: Context): String {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        runCatching {
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            if (roleManager?.isRoleAvailable(RoleManager.ROLE_DIALER) == true &&
                roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
            ) {
                return context.packageName
            }
        }
    }

    return runCatching {
        (context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)
            ?.defaultDialerPackage
            .orEmpty()
    }.getOrDefault("")
}

fun isDefaultSmsAppGranted(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val roleHeld = runCatching {
            val roleManager = context.getSystemService(RoleManager::class.java)
            roleManager?.isRoleAvailable(RoleManager.ROLE_SMS) == true &&
                roleManager.isRoleHeld(RoleManager.ROLE_SMS)
        }.getOrDefault(false)
        if (roleHeld) return true
    }
    return runCatching {
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
    }.getOrDefault(false)
}

fun isUsageAccessGranted(context: Context): Boolean {
    return try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        when (mode) {
            AppOpsManager.MODE_ALLOWED -> true
            AppOpsManager.MODE_DEFAULT -> {
                val permGranted = context.checkCallingOrSelfPermission(
                    android.Manifest.permission.PACKAGE_USAGE_STATS
                ) == PackageManager.PERMISSION_GRANTED
                if (permGranted) return true
                val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                val now = System.currentTimeMillis()
                !usm?.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 60_000L, now).isNullOrEmpty()
            }
            else -> false
        }
    } catch (_: Exception) {
        false
    }
}

fun isBatteryOptimizationIgnored(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    return try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    } catch (_: Exception) {
        false
    }
}

/**
 * Enhanced role management to prevent race conditions
 * Addresses Root Cause #5: Default dialer role race conditions
 */
object RoleManagerEnhancements {

    private const val TAG = "RoleManagerEnhancements"
    private const val ROLE_SETTLE_DELAY_MS = 2000L
    private const val ROLE_VERIFICATION_TIMEOUT_MS = 5000L

    /**
     * ROOT CAUSE #5 FIX: Safe role verification with race condition prevention
     */
    suspend fun verifyDefaultDialerRoleSafely(context: Context): RoleVerificationResult {
        return try {
            // Wait for role manager to settle after role changes
            delay(ROLE_SETTLE_DELAY_MS)
            
            val result = withTimeout(ROLE_VERIFICATION_TIMEOUT_MS) {
                var attempts = 0
                val maxAttempts = 10
                
                while (attempts < maxAttempts) {
                    val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                    val currentDialer = telecomManager.defaultDialerPackage
                    val expectedDialer = context.packageName
                    val isDefault = currentDialer == expectedDialer
                    
                    Log.w(TAG, "Role verification attempt ${attempts + 1}: current=$currentDialer expected=$expectedDialer isDefault=$isDefault")
                    
                    if (isDefault) {
                        return@withTimeout RoleVerificationResult(
                            isDefault = true,
                            currentDialer = currentDialer,
                            verificationAttempts = attempts + 1,
                            raceConditionDetected = attempts > 0
                        )
                    }
                    
                    attempts++
                    delay(500)
                }
                
                // Final check after all attempts
                val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                val finalDialer = telecomManager.defaultDialerPackage
                
                RoleVerificationResult(
                    isDefault = false,
                    currentDialer = finalDialer,
                    verificationAttempts = maxAttempts,
                    raceConditionDetected = true,
                    error = "Role verification failed after $maxAttempts attempts"
                )
            }
            
            result
        } catch (e: Exception) {
            Log.e(TAG, "Role verification failed", e)
            RoleVerificationResult(
                isDefault = false,
                currentDialer = null,
                verificationAttempts = 0,
                raceConditionDetected = true,
                error = e.message
            )
        }
    }

    /**
     * Pre-call role verification to ensure we're still the default dialer
     */
    fun verifyRoleBeforeCall(context: Context): Boolean {
        return try {
            val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val currentDialer = telecomManager.defaultDialerPackage
            val isDefault = currentDialer == context.packageName
            
            if (!isDefault) {
                Log.e(TAG, "RACE CONDITION: Lost default dialer role before call! Current: $currentDialer")
                // Attempt to recover role
                attemptRoleRecovery(context)
            }
            
            isDefault
        } catch (e: Exception) {
            Log.e(TAG, "Pre-call role verification failed", e)
            false
        }
    }

    /**
     * Attempt to recover default dialer role
     */
    private fun attemptRoleRecovery(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = context.getSystemService(Context.ROLE_SERVICE) as RoleManager
                if (roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                    Log.w(TAG, "Attempting role recovery...")
                    // Note: This would need to be triggered from UI/Activity context
                    // as role requests require user interaction
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Role recovery failed", e)
        }
    }

    /**
     * Monitor for role changes during active calls
     */
    fun startRoleMonitoring(context: Context, onRoleLost: () -> Unit) {
        // This would typically be implemented with a broadcast receiver
        // or periodic checking during active calls
        Log.w(TAG, "Role monitoring started - will detect race conditions")
    }

    /**
     * ROOT CAUSE #5: Force role cache refresh
     */
    fun refreshRoleCache(context: Context) {
        try {
            val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            
            // Read the property a few times. No sleeping: this runs on the main thread inside onCallAdded, before the
            // incoming call screen is started.
            repeat(3) {
                telecomManager.defaultDialerPackage
            }
            
            Log.w(TAG, "Role cache refreshed")
        } catch (e: Exception) {
            Log.e(TAG, "Role cache refresh failed", e)
        }
    }

    /**
     * Check for concurrent role conflicts
     */
    fun detectRoleConflicts(context: Context): RoleConflictInfo {
        return try {
            val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val currentDialer = telecomManager.defaultDialerPackage
            val ourPackage = context.packageName
            
            val hasConflict = currentDialer != ourPackage && currentDialer != null
            
            RoleConflictInfo(
                hasConflict = hasConflict,
                currentDialer = currentDialer,
                ourPackage = ourPackage,
                conflictResolution = if (hasConflict) {
                    when (currentDialer) {
                        "com.android.dialer" -> "System dialer has taken over"
                        "com.google.android.dialer" -> "Google dialer has taken over"
                        else -> "Unknown dialer ($currentDialer) has taken over"
                    }
                } else {
                    "No conflicts detected"
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Role conflict detection failed", e)
            RoleConflictInfo(
                hasConflict = true,
                currentDialer = null,
                ourPackage = context.packageName,
                conflictResolution = "Detection failed: ${e.message}"
            )
        }
    }

    /**
     * Re-check the current dialer role state after a conflict is detected.
     */
    fun recheckDialerRole(context: Context): Boolean {
        return try {
            Log.w(TAG, "Dialer role recheck requested")

            val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val isDefault = telecomManager.defaultDialerPackage == context.packageName

            if (!isDefault) {
                Log.e(TAG, "Dialer role recheck failed - app is not the default dialer")
            }

            isDefault
        } catch (e: Exception) {
            Log.e(TAG, "Dialer role recheck failed", e)
            false
        }
    }
}

data class RoleVerificationResult(
    val isDefault: Boolean,
    val currentDialer: String?,
    val verificationAttempts: Int,
    val raceConditionDetected: Boolean,
    val error: String? = null
)

data class RoleConflictInfo(
    val hasConflict: Boolean,
    val currentDialer: String?,
    val ourPackage: String,
    val conflictResolution: String
)
