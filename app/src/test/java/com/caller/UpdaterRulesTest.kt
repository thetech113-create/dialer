package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import org.junit.Assert.assertTrue

class UpdaterRulesTest {
    private val sha = "a".repeat(64)

    // The user's report 2026-12-02: right after a release the check said "latest version". Timed at 8.10.150 and
    // 8.10.151: GitHub's API showed the release after 15-20 s, its git tag list after about 2 s.
    @Test
    fun theNewestTagIsReadFromGitsTagList() {
        val refs = "003fabc refs/heads/main\n0041abc refs/tags/v8.10.9\n0042abc refs/tags/v8.10.10\n" +
            "0045abc refs/tags/v8.10.10^{}\n0040abc refs/tags/test-build\n003cabc refs/tags/v117\n003cabc refs/tags/v8.8\n0000"
        // The repository really has v117 and v8.8 (old tags, no release): only tags shaped like the latest release count.
        assertEquals("8.10.10 is newer than 8.10.9; peeled and other tags are skipped", "v8.10.10", newestVersionTag(refs, "v8.10.9"))
        assertNull(newestVersionTag("", "v8.10.9"))
        assertNull(newestVersionTag("0040abc refs/tags/test-build\n", "v8.10.9"))
        assertNull("no latest release to compare with", newestVersionTag(refs, "not-a-version"))
    }

    @Test
    fun theApiIsAskedAgainOnlyWhileTheTagListIsAhead() {
        assertEquals(true, isAhead("v8.10.152", "v8.10.151"))
        assertEquals(false, isAhead("v8.10.151", "v8.10.151"))
        assertEquals(false, isAhead("v8.10.150", "v8.10.151"))
        assertEquals("no tag list: nothing to wait for", false, isAhead(null, "v8.10.151"))
        assertEquals(false, isAhead("v8.10.152", "not-a-version"))
    }

    // Timed at 8.10.152: the release list showed the new release a few seconds after "latest" did.
    @Test
    fun theListIsAskedAgainWhileItDoesNotShowTheNewestYet() {
        val newest = listOf(8L, 10L, 152L)
        assertEquals(true, listIsBehind(newest, listOf(listOf(8L, 10L, 151L))))
        assertEquals(true, listIsBehind(newest, emptyList()))
        assertEquals(false, listIsBehind(newest, listOf(listOf(8L, 10L, 151L), listOf(8L, 10L, 152L))))
    }

    @Test
    fun versionsAreComparedAsNumbersNotText() {
        // 8.10.9 is older than 8.10.44, and 8.9.9 older than 8.10.9.
        assertEquals(true, compareVersionParts(listOf(8, 10, 44), listOf(8, 10, 9)) > 0)
        assertEquals(true, compareVersionParts(listOf(8, 10, 9), listOf(8, 9, 9)) > 0)
        assertEquals(true, compareVersionParts(listOf(8, 10, 46), listOf(8, 10, 47)) < 0)
        assertEquals(0, compareVersionParts(listOf(8, 10, 47), listOf(8, 10, 47)))
    }

    @Test
    fun missingPartsCountAsZero() {
        assertEquals(0, compareVersionParts(listOf(5, 0), listOf(5, 0, 0)))
        assertEquals(true, compareVersionParts(listOf(5, 1), listOf(5, 0, 9)) > 0)
    }

    @Test
    fun aConsistentNewerReleaseMayBeInstalled() {
        assertNull(releaseProblem("8.10.46", "8.10.46", 184, sha, 183))
        // Old releases wrote "5.0" for the tag v5.0.0: the same version.
        assertNull(releaseProblem("5.0.0", "5.0", 100, sha, 99))
    }

    @Test
    fun aReleaseWhoseManifestNamesAnotherVersionIsRejected() {
        assertEquals(
            "update.json says version \"8.10.47\" but the release is 8.10.46",
            releaseProblem("8.10.46", "8.10.47", 184, sha, 183)
        )
        assertEquals(
            "update.json says version \"\" but the release is 8.10.46",
            releaseProblem("8.10.46", "", 184, sha, 183)
        )
    }

    @Test
    fun aReleaseWithoutARealChecksumIsRejected() {
        assertEquals("the release has no valid checksum", releaseProblem("8.10.46", "8.10.46", 184, null, 183))
        assertEquals("the release has no valid checksum", releaseProblem("8.10.46", "8.10.46", 184, "abc", 183))
        assertEquals("the release has no valid checksum", releaseProblem("8.10.46", "8.10.46", 184, "g".repeat(64), 183))
    }

    @Test
    fun aReleaseThatIsNotNewerIsRejected() {
        assertEquals("it is not newer than the installed version", releaseProblem("8.10.46", "8.10.46", 183, sha, 183))
        assertEquals("it is not newer than the installed version", releaseProblem("8.10.46", "8.10.46", 100, sha, 183))
    }

    @Test
    fun aDownloadedFileIsInstalledOnlyWhenItIsTheNewestRelease() {
        assertEquals(PendingFileAction.INSTALL, pendingFileAction(pendingVersionCode = 192, newestVersionCode = 192, checkFailed = false))
        assertEquals(PendingFileAction.INSTALL, pendingFileAction(pendingVersionCode = 193, newestVersionCode = 192, checkFailed = false))
    }

    @Test
    fun anOlderDownloadedFileIsDeletedWhenANewerReleaseExists() {
        assertEquals(PendingFileAction.DISCARD, pendingFileAction(pendingVersionCode = 190, newestVersionCode = 192, checkFailed = false))
    }

    @Test
    fun aDownloadedFileIsDeletedWhenNothingIsNewerThanTheInstalledVersionAnyMore() {
        assertEquals(PendingFileAction.DISCARD, pendingFileAction(pendingVersionCode = 190, newestVersionCode = null, checkFailed = false))
    }

    @Test
    fun aDownloadedFileIsKeptWhenTheCheckCouldNotRun() {
        assertEquals(PendingFileAction.INSTALL, pendingFileAction(pendingVersionCode = 190, newestVersionCode = null, checkFailed = true))
    }

    @Test
    fun theNextVersionIsExactlyOneStepUp() {
        assertEquals(true, isNextVersion(listOf(8, 10, 54), listOf(8, 10, 55)))
        assertEquals(true, isNextVersion(listOf(8, 10, 55), listOf(8, 11, 0)))
        assertEquals(true, isNextVersion(listOf(8, 10, 55), listOf(9, 0, 0)))
        assertEquals(true, isNextVersion(listOf(5, 0), listOf(5, 0, 1)))
    }

    @Test
    fun aSkippedOrOlderVersionIsNotTheNextOne() {
        assertEquals(false, isNextVersion(listOf(8, 10, 54), listOf(8, 10, 56)))
        assertEquals(false, isNextVersion(listOf(8, 10, 55), listOf(8, 11, 1)))
        assertEquals(false, isNextVersion(listOf(8, 10, 55), listOf(9, 1, 0)))
        assertEquals(false, isNextVersion(listOf(8, 10, 55), listOf(8, 10, 55)))
        assertEquals(false, isNextVersion(listOf(8, 10, 55), listOf(8, 10, 54)))
    }

    private fun v(patch: Long) = listOf(8L, 10L, patch)

    @Test
    fun theNewestReleaseIsAllowedWhenEveryReleaseBeforeItIsThereInOrder() {
        // On 8.10.54 with 8.10.59 as the newest: 55, 56, 57, 58 are all there.
        assertNull(releaseOrderProblem(v(54), v(59), listOf(v(59), v(58), v(57), v(56), v(55), v(54), v(53))))
        // The list may come in any order and may repeat a release.
        assertNull(releaseOrderProblem(v(54), v(59), listOf(v(56), v(59), v(55), v(58), v(57), v(57))))
        // One step up: nothing lies in between.
        assertNull(releaseOrderProblem(v(54), v(55), listOf(v(55))))
        // A new series starts at 0.
        assertNull(releaseOrderProblem(v(55), listOf(8, 11, 1), listOf(listOf(8, 11, 1), listOf(8, 11, 0), v(56))))
    }

    @Test
    fun theNewestReleaseIsRefusedWhenAReleaseBeforeItIsMissing() {
        assertEquals(
            "a release is missing between 8.10.56 and 8.10.58",
            releaseOrderProblem(v(54), v(59), listOf(v(59), v(58), v(56), v(55), v(54)))
        )
        assertEquals(
            "a release is missing between 8.10.54 and 8.10.56",
            releaseOrderProblem(v(54), v(59), listOf(v(59), v(58), v(57), v(56)))
        )
        assertEquals(
            "a release is missing between 8.10.58 and 8.10.60",
            releaseOrderProblem(v(57), v(60), listOf(v(60), v(58)))
        )
    }

    @Test
    fun theNewestReleaseIsRefusedWhenTheListDisagreesWithIt() {
        assertEquals(
            "release 8.10.60 is above the one marked as the latest",
            releaseOrderProblem(v(54), v(59), listOf(v(60), v(59), v(58), v(57), v(56), v(55)))
        )
        assertEquals(
            "it is not in the list of releases",
            releaseOrderProblem(v(54), v(59), listOf(v(58), v(57), v(56), v(55)))
        )
        assertEquals("it is not in the list of releases", releaseOrderProblem(v(54), v(59), emptyList()))
    }

    @Test
    fun oneRequestNormallyReachesFromTheNewestDownToTheInstalledRelease() {
        assertEquals(10, releasePageSize(v(54), v(59)))
        assertEquals(41, releasePageSize(v(19), v(59)))
        assertEquals(100, releasePageSize(v(1), v(400)))
        assertEquals(31, releasePageSize(v(55), listOf(8, 11, 3)))
    }

    /** A different file checksum for every number. */
    private fun file(number: Int) = number.toString(16).padStart(64, '0')

    private fun release(
        patch: Int,
        code: Long,
        name: String = "8.10.$patch",
        sha256: String? = file(patch),
        attached: String? = sha256
    ) = AppUpdateManager.Release("8.10.$patch", name, code, "https://example.invalid/Caller-8.10.$patch.apk", sha256, attached)

    @Test
    fun theNewestReleaseIsAllowedWhenEveryReleaseBeforeItIsAVersionOfItsOwn() {
        // A phone on 8.10.54 (version code 192) with 8.10.59 as the newest.
        assertNull(
            releaseChainProblem(192, listOf(release(55, 193), release(56, 194), release(57, 195), release(58, 196), release(59, 197)))
        )
        // One step up: only the newest release itself.
        assertNull(releaseChainProblem(192, listOf(release(55, 193))))
        // A version code may jump, it only has to go up.
        assertNull(releaseChainProblem(192, listOf(release(55, 193), release(56, 200))))
        // An upload GitHub kept no checksum of is judged by its update.json alone.
        assertNull(releaseChainProblem(192, listOf(release(55, 193, attached = null), release(56, 194))))
        // GitHub writes its checksum in small letters; update.json may use capitals.
        assertNull(releaseChainProblem(192, listOf(release(55, 193, sha256 = "AB".repeat(32), attached = "ab".repeat(32)))))
    }

    @Test
    fun aReleaseThatIsAnotherReleaseWithOnlyTheNumberChangedIsRefused() {
        // The file of 8.10.59 attached again as 8.10.55.
        assertEquals(
            "release 8.10.59 has the same file as release 8.10.55",
            releaseChainProblem(
                192,
                listOf(release(55, 193, sha256 = file(59)), release(56, 194), release(57, 195), release(58, 196), release(59, 197))
            )
        )
        // The update.json of 8.10.59 attached to 8.10.55.
        assertEquals(
            "release 8.10.55: update.json says version \"8.10.59\" but the release is 8.10.55",
            releaseChainProblem(192, listOf(release(55, 197, name = "8.10.59", sha256 = file(59)), release(56, 194)))
        )
        // An update.json written for 8.10.55, but the attached file is the one of 8.10.59.
        assertEquals(
            "release 8.10.55: the attached file is not the one its checksum names",
            releaseChainProblem(192, listOf(release(55, 193, attached = file(59)), release(56, 194)))
        )
    }

    @Test
    fun theVersionCodeHasToGoUpWithEveryRelease() {
        // 8.10.55 built from 8.10.59 keeps the version code of 8.10.59.
        assertEquals(
            "release 8.10.56 has version code 194, which is not above 197 of the version before it",
            releaseChainProblem(192, listOf(release(55, 197), release(56, 194), release(57, 195)))
        )
        assertEquals(
            "release 8.10.56 has version code 193, which is not above 193 of the version before it",
            releaseChainProblem(192, listOf(release(55, 193), release(56, 193)))
        )
        // The first release of the row is compared with the installed app.
        assertEquals(
            "release 8.10.55 has version code 192, which is not above 192 of the version before it",
            releaseChainProblem(192, listOf(release(55, 192), release(56, 194)))
        )
        // An update.json without a version code.
        assertEquals(
            "release 8.10.55 has version code -1, which is not above 192 of the version before it",
            releaseChainProblem(192, listOf(release(55, -1), release(56, 194)))
        )
    }

    @Test
    fun aReleaseInBetweenWithoutARealChecksumIsRefused() {
        assertEquals(
            "release 8.10.56: the release has no valid checksum",
            releaseChainProblem(192, listOf(release(55, 193), release(56, 194, sha256 = null), release(57, 195)))
        )
        assertEquals(
            "release 8.10.56: the release has no valid checksum",
            releaseChainProblem(192, listOf(release(55, 193), release(56, 194, sha256 = "abc"), release(57, 195)))
        )
    }

    @Test
    fun aSecondTapRightAfterTheFirstIsADuplicate() {
        assertEquals(true, isDuplicateTap(nowMs = 10_000, lastMs = 10_000, windowMs = 1500))
        assertEquals(true, isDuplicateTap(nowMs = 11_499, lastMs = 10_000, windowMs = 1500))
    }

    @Test
    fun aTapAfterTheWindowIsANewTap() {
        assertEquals(false, isDuplicateTap(nowMs = 11_500, lastMs = 10_000, windowMs = 1500))
        assertEquals(false, isDuplicateTap(nowMs = 60_000, lastMs = 10_000, windowMs = 1500))
    }

    @Test
    fun theVeryFirstTapIsNeverADuplicate() {
        // lastMs starts at 0 and the clock is far past the window.
        assertEquals(false, isDuplicateTap(nowMs = 5_000_000, lastMs = 0, windowMs = 1500))
    }

    @Test
    fun versionTextIsParsed() {
        assertEquals(listOf(8L, 10L, 46L), parseVersionParts("v8.10.46"))
        assertEquals(listOf(8L, 10L, 46L), parseVersionParts(" 8.10.46 "))
        assertNull(parseVersionParts("8.10.x"))
        assertNull(parseVersionParts(""))
    }

    // The user's report 2026-12-01: after a download the installer opened and two buttons stood behind it.
    @Test
    fun thereIsOneUpdateButtonAndInstallTakesThePlaceOfCheck() {
        val downloading = AppUpdateManager.DownloadState.Downloading(50, 5, 10)
        assertEquals(UpdateButton.CHECK, updateButton(AppUpdateManager.DownloadState.Idle, downloaded = false))
        assertEquals(UpdateButton.CHECK, updateButton(AppUpdateManager.DownloadState.UpToDate, downloaded = false))
        assertEquals(UpdateButton.CHECK, updateButton(AppUpdateManager.DownloadState.Error("x"), downloaded = false))
        assertEquals(UpdateButton.CHECKING, updateButton(AppUpdateManager.DownloadState.Checking, downloaded = false))
        assertEquals(UpdateButton.DOWNLOADING, updateButton(downloading, downloaded = false))
        assertEquals(
            "the installer opens by itself: no Install button behind it",
            UpdateButton.OPENING, updateButton(AppUpdateManager.DownloadState.OpeningInstaller, downloaded = true)
        )
        assertEquals(
            "back without installing: Install instead of Check",
            UpdateButton.INSTALL, updateButton(AppUpdateManager.DownloadState.Idle, downloaded = true)
        )
        assertEquals(UpdateButton.INSTALL, updateButton(AppUpdateManager.DownloadState.Error("x"), downloaded = true))
        assertEquals("a tap on Install checks first", UpdateButton.CHECKING, updateButton(AppUpdateManager.DownloadState.Checking, downloaded = true))
        assertEquals(UpdateButton.DOWNLOADING, updateButton(downloading, downloaded = true))
    }

    @Test
    fun aDownloadedFileIsWrittenDownBeforeTheScreenIsTold() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "AppUpdateManager.kt").readText()
        val download = code.substringAfter("private fun directDownloadInApp").substringBefore("private fun verifyApkIntegrity")
        val written = download.indexOf(".putString(KEY_FILE_PATH, target.absolutePath)")
        val told = download.indexOf("_downloadState.value = DownloadState.Idle")
        assertEquals(true, written in 0 until told)
        // Only the activity callback ends "Opening installer...": MainActivity asks checkAndInstallPending a second time
        // in the same resume, which would end it while the installer is still on its way.
        val resumed = code.substringAfter("override fun onActivityResumed").substringBefore("override fun onActivityPaused")
        assertEquals(true, resumed.contains("DownloadState.OpeningInstaller"))
        val pending = code.substringAfter("fun checkAndInstallPending").substringBefore("fun getDownloadedUpdateFile")
        assertEquals(false, pending.contains("DownloadState.Idle"))
    }
}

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

    // The user 2026-12-10: after an update the installer's "Done / Open" screen sometimes came up inside the app when
    // it was opened. Started from the open app, the installer went into the app's own task; it must have its own.
    @Test
    fun theInstallerOpensInATaskOfItsOwn() {
        val code = File(folder, "AppUpdateManager.kt").readText().replace("\r\n", "\n")
        val open = code.substringAfter("private fun openInstaller(").substringBefore("private fun deleteInstalledUpdateIfSafe(")
        val install = open.substringAfter("val installIntent = ")
        assertEquals("both installer intents", 2,
            Regex.escape("addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)").toRegex().findAll(install).count())
        assertTrue("never only when started from outside an activity", !install.contains("if (activeContext !is Activity)"))
    }
}
