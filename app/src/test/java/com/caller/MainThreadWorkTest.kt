package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Code check 2026-12-02 (user: "Fix found"): slow work that ran on the main thread.
class MainThreadWorkTest {
    private val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }

    // Opening the app with a downloaded update waiting checked the 16 MB file byte by byte on the main thread.
    @Test
    fun theDownloadedUpdateIsCheckedInTheBackground() {
        val code = File(folder, "AppUpdateManager.kt").readText()
        val pending = code.substringAfter("fun checkAndInstallPending").substringBefore("fun getDownloadedUpdateFile")
        val launched = pending.indexOf("scope.launch")
        assertTrue("the check starts a background job", launched >= 0)
        assertTrue("the file is checked inside it", pending.indexOf("getDownloadedUpdateFile(") > launched)
        val check = code.substringAfter("fun checkForUpdate(").substringBefore("fun onDownloadComplete")
        val firstLaunch = check.indexOf("scope.launch")
        assertTrue("at start the file is checked only inside a background job", firstLaunch >= 0 && check.indexOf("getDownloadedUpdateFile(") > firstLaunch)
    }

    // During a call with an unsaved number, every call event searched the contacts again on the main thread.
    @Test
    fun theSavedContactRecheckRunsInTheBackgroundAndNotOnEveryEvent() {
        val code = File(folder, "MyInCallService.kt").readText()
        val resolve = code.substringAfter("private fun resolveCallIdentity(").substringBefore("logCallerDisplayResolution(\n                        event = \"reuse\"")
        assertTrue(resolve.contains("recheckSavedContactInBackground(callKey, rawNumber)"))
        assertEquals("no contacts search on the main thread for a cached call", false, resolve.contains("getContactName("))
        val recheck = code.substringAfter("private fun recheckSavedContactInBackground(").substringBefore("private fun ")
        assertTrue(recheck.contains("SAVED_CONTACT_RECHECK_MS"))
        assertTrue(recheck.contains("savedContactRecheck.execute"))
        assertTrue("only a live call is updated", recheck.contains("callDisplayResolutionCache[callKey] ?: return@post"))
    }
}
