package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsPagesTest {
    @Test
    fun theBackKeyLeadsFromEveryPageToTheMainList() {
        assertNull(SettingsPage.MAIN.parent)
        for (page in SettingsPage.entries.filter { it != SettingsPage.MAIN }) {
            val way = generateSequence(page) { it.parent }.toList()
            assertEquals(page.name, SettingsPage.MAIN, way.last())
            assertTrue("${page.name} is too deep", way.size <= 3)
        }
    }

    @Test
    fun theMainListTellsHowManyPermissionsNeedSomething() {
        fun items(vararg granted: Boolean?) = granted.map { PermissionItem("Title", "Purpose", it, isNeeded = true) }
        assertEquals("All set", permissionSummary(items(true, true)))
        assertEquals("1 needs attention", permissionSummary(items(true, false)))
        assertEquals("2 need attention", permissionSummary(items(false, false, true)))
        assertEquals("what Android does not tell is no alarm", "All set", permissionSummary(items(true, null)))
        val choice = PermissionItem("Digital assistant", "Purpose", false)
        assertEquals("what the user may choose is no alarm", "All set", permissionSummary(items(true) + choice))
    }

    // The user's report 2026-12-01: too much clutter. Nothing may get lost or appear twice when it is moved to pages.
    @Test
    fun everyOptionIsStillThereOnce() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        // The Assistant settings are in SettingsScreen.kt too.
        val code = listOf("SettingsScreen.kt").joinToString("\n") { File(folder, it).readText() }
        val options = listOf(
            // permissions and roles
            "\"Default phone app\"", "\"Default messaging app\"", "\"Spam and call screening\"", "\"Show over other apps\"",
            "\"Usage access\"", "\"No battery limits\"", "\"Xiaomi pop-ups\"", "\"Contacts, calls and messages\"",
            // announcements, devices, spam
            "CallerAnnouncementSettingsCard(", "LinkedPhonesSettings(", "PcLinkSettings(", "\"block_unknown_numbers\"", "BUSINESS_CALLER_ID_PREF, true",
            // assistant and Hey Phone
            "AssistantNamesDialog(onClose = { showNames", "HeyPhoneSetting.set(context",
            // update and logs
            "AppUpdateManager.checkForUpdate(activity, isManual = true)", "updateButton(currentDownloadState, ",
            "UltraForensicLogger.copyLogHistory(", "UltraForensicLogger.shareLogHistory(", "UltraForensicLogger.clearLogs("
        )
        for (option in options) assertEquals(option, 1, code.split(option).size - 1)
    }

    // 2026-12-02: Linked devices became two pages. Every option of the old page is still there, once.
    @Test
    fun everyLinkedDevicesOptionIsStillThereOnce() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "AccountDeviceHistoryManager.kt").readText()
        val options = listOf(
            "showEditAccountDialog = true", "generate6DigitPairingCode(context)", "showEnterCodeDialog = true",
            "AccountDeviceHistoryManager.setFilteringEnabled(context", "AccountDeviceHistoryManager.removePeerDevice(context",
            "showSyncedHistoryDialog = true", "sendPcClipboard(context)", "LinkService.start(context)", "LinkService.stop(context)",
            "linkPrefs.removeWithCopies(pc)", "PcPairDialog(request)", "OwnNumberVerificationDialog("
        )
        for (option in options) assertEquals(option, 1, code.split(option).size - 1)
    }

    @Test
    fun aQuestionOpensThePageThatAsksIt() {
        assertEquals(SettingsPage.PHONES, pageForQuestions(phone = true, pc = false))
        assertEquals("one at a time, the phone first", SettingsPage.PHONES, pageForQuestions(phone = true, pc = true))
        assertEquals(SettingsPage.PC, pageForQuestions(phone = false, pc = true))
        assertNull(pageForQuestions(phone = false, pc = false))
        assertEquals(SettingsPage.DEVICES, SettingsPage.PHONES.parent)
        assertEquals(SettingsPage.DEVICES, SettingsPage.PC.parent)
    }

    // The Linked devices page is not on screen when Settings opens, but these two questions must not wait there unseen.
    @Test
    fun aPairingRequestAndTheOwnNumberQuestionOpenTheirPage() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "SettingsScreen.kt").readText()
        // Each on its own: with one shared yes/no a second question did not open the page again.
        assertTrue(code.contains("LaunchedEffect(phoneQuestion, numberQuestion, pcQuestion)"))
        assertTrue(code.contains("AccountDeviceHistoryManager.pendingPairingRequest?.id"))
        assertTrue(code.contains("val pcQuestion = LinkState.pairRequest"))
        assertTrue(code.contains("shouldPromptForNumber(context, it)"))
    }

    // The user 2026-12-04: tapping "Waiting for your PC" opened a Messages page. The notification sent MainActivity an intent
    // with no action, and MainActivity sends such an intent to Messages. It now names the PC page.
    @Test
    fun thePcNotificationOpensTheWindowsPcPage() {
        assertEquals(SettingsPage.PC, settingsPageForAction(ACTION_OPEN_PC_LINK))
        assertNull("no action: not the PC page", settingsPageForAction(null))
        assertNull(settingsPageForAction(""))
        assertNull(settingsPageForAction("OPEN_RECENTS"))
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val service = File(folder, "LinkService.kt").readText()
        assertTrue("the notification names the PC page", service.contains("Intent(context, MainActivity::class.java).setAction(ACTION_OPEN_PC_LINK)"))
        assertEquals("one tap intent, used by both PC notifications", 2, Regex("setContentIntent[(]openAppIntent[(][)][)]").findAll(service).count())
        val main = File(folder, "MainActivity.kt").readText()
        assertTrue("MainActivity opens it", main.contains("settingsPageRequest = settingsPageForAction(intent.action)"))
    }

    // The user 2026-12-04: the blocked numbers dialog looked poor; it is a page in the Settings look, back returns to Profile.
    @Test
    fun blockedNumbersArePageNotADialog() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val main = File(folder, "MainActivity.kt").readText()
        assertTrue(main.contains("private fun BlockedNumbersPage("))
        assertTrue("opened from Profile", main.contains("BlockedNumbersPage(\n") || main.contains("BlockedNumbersPage(\r\n"))
        assertTrue("no dialog any more", !main.contains("title = { Text(\"Blocked numbers\") }"))
        assertTrue("the back key closes it", main.contains("BackHandler(onBack = onBack)"))
    }
}

// MainActivity sends an intent with no action and no data to Messages. Two of the app's own intents had no action: the PC
// link notification (the user 2026-12-04: it opened a Messages page) and the widget's fallback when it could not call.
class MainActivityIntentsTest {
    @Test
    fun everyIntentToMainActivityNamesWhatToOpen() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val missing = folder.walk().filter { it.extension == "kt" }.flatMap { file ->
            val lines = file.readLines()
            lines.indices.filter { lines[it].contains("Intent(this, MainActivity::class.java)") }
                // MainActivity replacing its own intent after a blocked post-call launch does not open anything.
                .filterNot { lines[it].contains("setIntent(") }
                .filterNot { i -> lines.subList(i, minOf(i + 3, lines.size)).any { it.contains("action = ") || it.contains(".setAction(") } }
                .map { "${file.name}:${it + 1}" }
        }.toList()
        assertTrue("intents to MainActivity without an action (they would open Messages): $missing", missing.isEmpty())
    }

    @Test
    fun theWidgetFallbackOpensTheKeypadWithTheNumber() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val widget = File(folder, "WidgetCallActivity.kt").readText()
        assertTrue(widget.contains("action = Intent.ACTION_DIAL"))
        assertTrue(widget.contains("data = Uri.fromParts(\"tel\", phoneNumber, null)"))
    }
}
