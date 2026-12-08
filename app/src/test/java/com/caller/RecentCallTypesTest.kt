package com.caller

import android.provider.CallLog.Calls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertNull
import org.junit.Before
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/** Recents must never draw a call someone made TO this phone as an outgoing call that "didn't connect". */
class RecentCallTypesTest {
    @Test
    fun ordinaryCallsKeepTheirType() {
        assertEquals(CallType.OUTGOING, recentCallTypeFor(Calls.OUTGOING_TYPE))
        assertEquals(CallType.INCOMING, recentCallTypeFor(Calls.INCOMING_TYPE))
        assertEquals(CallType.MISSED, recentCallTypeFor(Calls.MISSED_TYPE))
    }

    @Test
    fun aStoppedIncomingCallIsAMissedCallNotAnOutgoingOne() {
        assertEquals(CallType.MISSED, recentCallTypeFor(Calls.BLOCKED_TYPE))
        assertEquals(CallType.MISSED, recentCallTypeFor(Calls.REJECTED_TYPE))
    }

    @Test
    fun voicemailAndAnsweredElsewhereAreIncomingCalls() {
        assertEquals(CallType.MISSED, recentCallTypeFor(Calls.VOICEMAIL_TYPE))
        assertEquals(CallType.INCOMING, recentCallTypeFor(Calls.ANSWERED_EXTERNALLY_TYPE))
    }

    @Test
    fun aNumberIsBlockedOnlyWhenItIsOnTheBlockList() {
        val list = setOf("912231394334")
        assertTrue(isOnBlockList("+91 22 3139 4334") { it in list })
        assertFalse(isOnBlockList("+918035792626") { it in list })
    }

    @Test
    fun theLastTenDigitsAlsoMatchTheBlockList() {
        val list = setOf("2231394334")
        assertTrue(isOnBlockList("+912231394334") { it in list })
    }

    @Test
    fun aHiddenNumberIsNeverOnTheBlockList() {
        assertFalse(isOnBlockList("") { true })
        assertFalse(isOnBlockList("Private") { true })
    }
}

// The user's idea 2026-12-02: when a call ends, Recents shows it at once from the app's own data, and Android's call
// log takes over when it has the call. Both are there, so nothing is lost and nothing is shown twice.
class JustEndedCallsTest {
    private val start = 1_000_000_000L
    private fun ended(number: String = "9876543210", endedAt: Long = start + 30_000) =
        EndedCall(number, start, CallType.INCOMING, 30, "sim1", "component", endedAt)

    @Before
    fun clear() = JustEndedCalls.clearForTest()

    @Test
    fun anEndedCallIsShownUntilAndroidHasIt() {
        JustEndedCalls.add(ended())
        assertEquals(1, JustEndedCalls.notLoggedYet(start + 31_000) { false }.size)
        assertEquals("Android's row takes over", 0, JustEndedCalls.notLoggedYet(start + 32_000) { true }.size)
        assertEquals("and the app's own copy is gone for good", 0, JustEndedCalls.notLoggedYet(start + 33_000) { false }.size)
    }

    @Test
    fun anEndedCallAndroidNeverLogsGoesAfterTwoMinutes() {
        JustEndedCalls.add(ended())
        assertEquals(1, JustEndedCalls.notLoggedYet(start + 30_000 + 119_000) { false }.size)
        assertEquals(0, JustEndedCalls.notLoggedYet(start + 30_000 + 120_000) { false }.size)
    }

    @Test
    fun theSameCallIsKeptOnce() {
        JustEndedCalls.add(ended())
        JustEndedCalls.add(ended())
        JustEndedCalls.add(ended(number = "9000000000"))
        assertEquals(2, JustEndedCalls.notLoggedYet(start + 31_000) { false }.size)
    }

    @Test
    fun theTypeIsTheOneAndroidWillLog() {
        assertEquals(CallType.OUTGOING, endedCallType("OUTGOING", connected = false))
        assertEquals(CallType.OUTGOING, endedCallType("OUTGOING", connected = true))
        assertEquals(CallType.INCOMING, endedCallType("INCOMING", connected = true))
        assertEquals("not answered, or declined", CallType.MISSED, endedCallType("INCOMING", connected = false))
        assertNull("not known: nothing is guessed", endedCallType("UNKNOWN", connected = true))
    }

    @Test
    fun androidsRowIsTheSameCallWhenItStartedWithinTenSeconds() {
        assertTrue(isSameCallStart(start, start))
        assertTrue(isSameCallStart(start, start + 10_000))
        assertTrue(isSameCallStart(start, start - 10_000))
        assertEquals("an earlier call with the same person", false, isSameCallStart(start, start - 60_000))
    }

    // The 1.5 s wait after a call only waited for Android; the call now shows without it.
    @Test
    fun recentsIsReloadedAtOnceWhenACallEnds() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText()
        val finish = code.substringAfter("\"FINISH_CALL_ACTIVITY\" -> {").substringBefore("return")
        assertTrue(finish.contains("refreshRecentCalls(withDelay = false)"))
        val openRecents = code.substringAfter("\"OPEN_RECENTS\" -> {").substringBefore("POWER_END_RECOVERY_ACTION ->")
        assertTrue(openRecents.contains("refreshRecentCalls(withDelay = false)"))
        assertTrue(code.contains("JustEndedCalls.notLoggedYet("))
        val service = File(folder, "MyInCallService.kt").readText()
        assertTrue(service.contains("JustEndedCalls.add("))
    }

    // Log 2026-11-21: every Recents rebuild took 3-5 s (66 s in the background with power saving): the own-number check
    // asked Android for the SIM list for each of the 1,000 call-log rows. It is read once per rebuild now.
    @Test
    fun theOwnNumbersAreReadOncePerRebuildNotPerRow() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText().replace("\r\n", "\n")
        val build = code.substringAfter("internal fun buildRecentCallsSnapshot(").substringBefore("\n}\n")
        assertEquals(1, Regex("ownNumberCallFilter[(]").findAll(build).count())
        assertTrue("read before the rows", build.indexOf("ownNumberCallFilter(") < build.indexOf("callRows.forEach { row ->"))
        assertEquals(2, Regex("isOwnNumber[(]").findAll(build).count())
        assertFalse(code.contains("shouldFilterCallHistoryItem"))
    }

    // The user 2026-12-08: on opening, Recents showed "No recent calls yet" for a moment, then the list. The saved list is
    // put in place in onCreate, before the screen is drawn, and nothing sets it again later.
    @Test
    fun theSavedListIsOnScreenFromTheFirstFrame() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText().replace("\r\n", "\n")
        val onCreate = code.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
        val beforeContent = onCreate.substringBefore("setContent {")
        assertTrue(beforeContent.contains("uiState = uiState.copy(groupedRecentCalls = loadRecentCallsFromPreferences())"))
        assertEquals("read in one place only", 1, Regex("(?<!fun )loadRecentCallsFromPreferences[(][)]").findAll(code).count())
    }

    // The user 2026-12-08: while opening, Recents went from the saved list to bare numbers and back to names. The first
    // rebuild started in onCreate before any contacts were known; the saved contacts are now in place before it starts.
    @Test
    fun theFirstRebuildHasTheSavedContacts() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText().replace("\r\n", "\n")
        val onCreate = code.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {")
        val beforeFirstRebuild = onCreate.substringBefore("handleIncomingCallIntent()")
        assertTrue(beforeFirstRebuild.contains("val cachedContacts = loadContactsFromPreferences()"))
        assertTrue(beforeFirstRebuild.contains("uiState = uiState.copy(contacts = cachedContacts)"))
    }

    // As Google Phone (247.0: "will display only filters and calls because it's the initial load"): "No recent calls yet"
    // only after Recents' own first load, not while it is still loading (the user 2026-12-08).
    @Test
    fun noRecentCallsOnlyAfterRecentsFirstLoad() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText().replace("\r\n", "\n")
        val load = code.substringAfter("private suspend fun loadRecentCalls(").substringBefore("\n    }\n")
        assertTrue("without permission and after a load", load.split("recentCallsLoaded = true").size - 1 == 2)
        val recents = code.substringAfter("RecentNormalContent(").substringBefore("isPowerSaveMode = ")
        assertTrue(recents.contains("isLoading = !recentCallsLoaded,"))
    }
}

// The user's request 2026-12-03: not just "Didn't connect" or "Missed call", but what happened, why and when, for every
// kind of call. Android's call log keeps none of this; the app records Telecom's disconnect cause when a call ends.
class CallOutcomeTest {
    private val start = 1_000_000_000L
    private fun rec(
        outgoing: Boolean,
        code: Int,
        connectAfterSec: Long? = null,
        endAfterSec: Long = 30,
        label: String = "",
        description: String = "",
        reason: String = ""
    ) = CallOutcomeRecord(
        number = "9876543210",
        startedAtMs = start,
        outgoing = outgoing,
        connectedAtMs = connectAfterSec?.let { start + it * 1000 } ?: 0L,
        endedAtMs = start + endAfterSec * 1000,
        causeCode = code,
        causeLabel = label,
        causeDescription = description,
        causeReason = reason
    )

    // Telecom's DisconnectCause codes.
    private val ERROR = 1; private val LOCAL = 2; private val REMOTE = 3; private val CANCELED = 4; private val MISSED = 5
    private val REJECTED = 6; private val BUSY = 7; private val RESTRICTED = 8; private val OTHER = 9
    private val ANSWERED_ELSEWHERE = 11

    @Test
    fun outgoingCallsThatDidNotConnectSayWhy() {
        assertEquals("Busy", describeCallOutcome(rec(true, BUSY, endAfterSec = 4)).short)
        assertEquals("Declined", describeCallOutcome(rec(true, REJECTED)).short)
        assertEquals("they ended it, or no answer", "Not answered", describeCallOutcome(rec(true, REMOTE, endAfterSec = 45)).short)
        assertEquals("Cancelled by you", describeCallOutcome(rec(true, LOCAL, endAfterSec = 8)).short)
        assertEquals("Cancelled by you", describeCallOutcome(rec(true, CANCELED, endAfterSec = 3)).short)
        assertEquals("Couldn't connect", describeCallOutcome(rec(true, ERROR)).short)
        assertEquals("Not allowed (restricted)", describeCallOutcome(rec(true, RESTRICTED)).short)
        assertEquals("Didn't connect", describeCallOutcome(rec(true, OTHER)).short)
    }

    @Test
    fun incomingCallsThatWereNotAnsweredSayWhy() {
        assertEquals("Declined by you", describeCallOutcome(rec(false, REJECTED, endAfterSec = 6)).short)
        assertEquals("Declined by you", describeCallOutcome(rec(false, LOCAL, endAfterSec = 6)).short)
        assertEquals("Missed", describeCallOutcome(rec(false, MISSED, endAfterSec = 23)).short)
        assertEquals("Missed", describeCallOutcome(rec(false, REMOTE, endAfterSec = 23)).short)
        assertEquals("Answered on another device", describeCallOutcome(rec(false, ANSWERED_ELSEWHERE)).short)
    }

    // The user 2026-12-03: every Recents row the same size, so its line says only how long; the person's history keeps who
    // ended it.
    @Test
    fun answeredCallsSayHowLongInRecentsAndWhoEndedThemInTheHistory() {
        val hungUp = describeCallOutcome(rec(true, LOCAL, connectAfterSec = 10, endAfterSec = 135))
        assertEquals("Talked 2 min 5 sec", hungUp.short)
        assertTrue(hungUp.detail, hungUp.detail.endsWith("You hung up"))
        val theyHungUp = describeCallOutcome(rec(false, REMOTE, connectAfterSec = 5, endAfterSec = 17))
        assertEquals("Talked 12 sec", theyHungUp.short)
        assertTrue(theyHungUp.detail, theyHungUp.detail.endsWith("They hung up"))
        val dropped = describeCallOutcome(rec(true, ERROR, connectAfterSec = 5, endAfterSec = 45))
        assertEquals("Talked 40 sec", dropped.short)
        assertTrue(dropped.detail, dropped.detail.endsWith("Call dropped"))
    }

    @Test
    fun theDetailSaysHowLongItRangAndWhatThePhoneSaid() {
        val missed = describeCallOutcome(rec(false, MISSED, endAfterSec = 23))
        assertEquals("only what is certain: the caller or the network ended it", "Rang 23 sec · Not answered", missed.detail)
        val talked = describeCallOutcome(rec(false, REMOTE, connectAfterSec = 6, endAfterSec = 18))
        assertEquals("Answered after 6 sec · Talked 12 sec · They hung up", talked.detail)
        val failed = describeCallOutcome(rec(true, ERROR, endAfterSec = 2, description = "Number not reachable", reason = "IMS_SIP_NOT_FOUND"))
        assertEquals("Couldn't connect", failed.short)
        assertTrue(failed.detail, failed.detail.contains("Phone says: Number not reachable"))
        // The user 2026-12-03: "Reason: Oplus_LocalQuickDisconnected, LOCAL" is not for people; it stays in the log only.
        assertEquals(false, failed.detail.contains("IMS_SIP_NOT_FOUND"))
        val oppo = describeCallOutcome(rec(false, LOCAL, connectAfterSec = 6, endAfterSec = 238, reason = "Oplus_LocalQuickDisconnected, LOCAL"))
        assertEquals("Answered after 6 sec · Talked 3 min 52 sec · You hung up", oppo.detail)
        val cancelled = describeCallOutcome(rec(true, LOCAL, endAfterSec = 8))
        assertEquals("Waited 8 sec · You ended it before it was answered", cancelled.detail)
    }

    @Test
    fun aRecordIsFoundForTheSameNumberAndStartOnly() {
        val r = rec(false, MISSED)
        val records = listOf(r)
        val key: (String) -> String = { it.filter(Char::isDigit).takeLast(10) }
        assertEquals(r, findCallOutcome(records, "+91 98765 43210", start + 3_000, key))
        assertNull("another call with the same person", findCallOutcome(records, "+91 98765 43210", start - 60_000, key))
        assertNull("another person", findCallOutcome(records, "9000000000", start, key))
    }
}

// Design review 2026-12-03: Recents and the person screen showed only "7:24 pm", so a call from last week looked like
// one from today; the time was also shown twice per row; the history said "OUTGOING".
class RecentTimeLabelsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val locale = Locale.US
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private val now = at("2026-12-03T19:42:00") // a Thursday

    private fun day(call: String) = recentsDayLabel(at(call), now, zone, locale)
    private fun rowTime(call: String) = recentsRowTime(at(call), now, zone, locale)
    private fun history(call: String) = historyTimeLabel(at(call), now, zone, locale)

    @Test
    fun aCallFromTodayShowsItsTimeOnce() {
        assertEquals("6:23 AM", day("2026-12-03T06:23:00"))
        assertNull("the row's own line does not repeat it", rowTime("2026-12-03T06:23:00"))
        assertEquals("6:23 AM", history("2026-12-03T06:23:00"))
    }

    @Test
    fun anOlderCallShowsItsDayAndKeepsItsTimeInTheRowsLine() {
        assertEquals("Yesterday", day("2026-12-02T19:24:00"))
        assertEquals("7:24 PM", rowTime("2026-12-02T19:24:00"))
        assertEquals("Yesterday, 7:24 PM", history("2026-12-02T19:24:00"))
        assertEquals("this week: the weekday", "Mon", day("2026-11-30T14:10:00"))
        assertEquals("Mon, 2:10 PM", history("2026-11-30T14:10:00"))
        assertEquals("a week or more: the date", "26 Nov", day("2026-11-26T10:00:00"))
        assertEquals("another year: with the year", "2 Dec 2025", day("2025-12-02T10:00:00"))
        assertEquals("2 Dec 2025, 10:00 AM", history("2025-12-02T10:00:00"))
    }

    @Test
    fun yesterdayStartsAtMidnightNotTwentyFourHoursAgo() {
        val justAfterMidnight = at("2026-12-03T00:05:00")
        assertEquals("Yesterday", recentsDayLabel(at("2026-12-02T23:58:00"), justAfterMidnight, zone, locale))
    }

    @Test
    fun callTypesReadAsWordsNotCodes() {
        assertEquals("Outgoing", callTypeLabel(CallType.OUTGOING))
        assertEquals("Incoming", callTypeLabel(CallType.INCOMING))
        assertEquals("Missed", callTypeLabel(CallType.MISSED))
    }
}

// The user's report 2026-12-02: every unsaved +91 number showed "9" (the country code) in its circle.
class AvatarInitialTest {
    @Test
    fun aBareNumberGetsThePersonIconNotItsFirstDigit() {
        assertNull(avatarInitial("+91 74113 35816"))
        assertNull(avatarInitial("+912071210400"))
        assertNull(avatarInitial("09266106331"))
        assertNull(avatarInitial("199"))
        assertNull(avatarInitial(""))
    }

    // The user 2026-12-03: the letter and the person icon were too small for their circle. The circles keep their size
    // (Recents 54 dp, the person screen 80 dp; Contacts was 48 dp, the Recents circle since 8.10.192); the letter is 0.6
    // and the icon 0.65 of the circle.
    @Test
    fun theLetterAndIconFillTheCircle() {
        assertEquals("Recents letter (was 22)", 32.4f, avatarLetterSp(54f), 0.05f)
        assertEquals("Recents icon (was 28)", 35.1f, avatarIconDp(54f), 0.05f)
        assertEquals("a 48 dp circle's letter (was 20)", 28.8f, avatarLetterSp(48f), 0.05f)
        assertEquals("a 48 dp circle's icon (was 24)", 31.2f, avatarIconDp(48f), 0.05f)
        assertEquals("the person screen", 48f, avatarLetterSp(80f), 0.05f)
    }

    // The user 2026-12-08 "clone recent into contact": both Contacts rows use the Recents row's circle, name and lines.
    @Test
    fun contactRowsUseTheRecentsRowLook() {
        val folder = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }
        val code = File(folder, "MainActivity.kt").readText().replace("\r\n", "\n")
        val single = code.substringAfter("    fun ContactItem(").substringBefore("    fun MergedContactItem(")
        val merged = code.substringAfter("    fun MergedContactItem(").substringBefore("    private fun RecentInitialBadge(")
        for ((row, text) in listOf("ContactItem" to single, "MergedContactItem" to merged)) {
            assertTrue("$row circle", text.contains("RecentInitialBadge(") && text.contains("opticalCentre = true"))
            assertTrue("$row photo as big as the circle", text.contains(".size(54.dp)") && !text.contains("48.dp"))
            assertTrue("$row name as in Recents", text.contains("titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp)"))
            assertTrue("$row never \u2026", !text.contains("TextOverflow.Ellipsis"))
            assertTrue("$row divider under the text", text.contains("start = 86.dp"))
        }
        assertTrue("one height for every single-number row", single.contains(".heightIn(min = 66.dp)"))
    }

    @Test
    fun aNameKeepsItsFirstLetter() {
        assertEquals('A', avatarInitial("appa"))
        assertEquals('N', avatarInitial("  Nagaraj"))
        assertEquals("a name that starts with a digit is unchanged", '1', avatarInitial("1mg Pharmacy"))
    }
}

// The user 2026-12-04: the letters in the Recents circles sat low (H) or looked heavy at the top left (R). Only the rule
// and the ink measurement can run here; the glyph itself is measured on the phone, in the phone's own font.
class RecentBadgeInitialTest {
    @Test
    fun aLetterWhoseInkIsCentredIsPlacedByItsOutline() {
        assertEquals(10f, opticalAnchor(10f, 10f, 2f), 0.001f)
    }

    @Test
    fun theAnchorMovesHalfWayToTheInkButNoFurtherThanTheLimit() {
        assertEquals("half way", 9.25f, opticalAnchor(10f, 8.5f, 2f), 0.001f)
        assertEquals("held at the limit", 8f, opticalAnchor(10f, 4f, 2f), 0.001f)
        assertEquals("the other way too", 12f, opticalAnchor(10f, 20f, 2f), 0.001f)
    }

    @Test
    fun theInkCentreIsWeightedByOpacity() {
        // 4x2 image, row bytes 8 (padded like a bitmap row): one solid pixel at (0,0) and a half one at (3,1).
        val alpha = ByteArray(16)
        alpha[0] = 0xFF.toByte()
        alpha[8 + 3] = 0x80.toByte()
        val (x, y) = inkCentre(alpha, 4, 2, 8)!!
        val w = 255.0 + 128.0
        assertEquals(((255 * 0.5 + 128 * 3.5) / w).toFloat(), x, 0.001f)
        assertEquals(((255 * 0.5 + 128 * 1.5) / w).toFloat(), y, 0.001f)
        assertNull("nothing drawn", inkCentre(ByteArray(16), 4, 2, 8))
    }

    @Test
    fun anLShapedLetterHasItsInkLowAndLeftOfItsOutlineCentre() {
        // A 10x10 "L": the upright at the left, the foot at the bottom.
        val alpha = ByteArray(100)
        for (y in 0 until 10) alpha[y * 10] = 0xFF.toByte()
        for (x in 0 until 10) alpha[9 * 10 + x] = 0xFF.toByte()
        val (x, y) = inkCentre(alpha, 10, 10, 10)!!
        assertTrue("left of 5: $x", x < 5f)
        assertTrue("below 5: $y", y > 5f)
    }

    // Measured from the user's screenshot of 2026-12-03 20:40 (720 px wide, circles about 102 px, letter about 61.7 px):
    // each letter's outline centre and ink centre, in px from the circle's centre (+x right, +y down). A cross-check of the
    // rule, not numbers the app uses: after the move every letter's outline centre ends within 1 px of the circle's centre.
    @Test
    fun theLettersFromTheUsersScreenshotEndWithin1PxOfTheCircleCentre() {
        val limit = 0.035f * 61.7f
        val fixture = mapOf(
            'S' to floatArrayOf(0.0f, 2.5f, 0.5f, 2.8f),
            'H' to floatArrayOf(-1.0f, 2.5f, -0.6f, 2.4f),
            'R' to floatArrayOf(0.5f, 2.5f, -1.0f, 1.1f),
            'U' to floatArrayOf(0.0f, 3.0f, -0.3f, 4.2f)
        )
        for ((letter, m) in fixture) {
            val moveX = -opticalAnchor(m[0], m[2], limit)
            val moveY = -opticalAnchor(m[1], m[3], limit)
            val outlineAfterX = m[0] + moveX
            val outlineAfterY = m[1] + moveY
            assertTrue("$letter outline x after: $outlineAfterX", abs(outlineAfterX) <= 1f)
            assertTrue("$letter outline y after: $outlineAfterY", abs(outlineAfterY) <= 1f)
            assertTrue("$letter moves up (it sat low): $moveY", moveY < -1.5f)
        }
    }
}

// The user 2026-12-04: "180042512… (21)" in Recents; no "…" is allowed, everything shown in full. A line too long for its
// space gets smaller, just enough to fit.
class FitTextTest {
    // Text about 0.6 of its size wide per letter, like the digits of a phone number.
    private fun widthOf(letters: Int): (Float) -> Float = { size -> letters * size * 0.6f }

    @Test
    fun textThatFitsKeepsItsSize() {
        assertEquals(18f, fittedFontSize(18f, 14.4f, 200f, widthOf(10)), 0.001f)
    }

    @Test
    fun aLongNumberGetsJustSmallEnoughToFit() {
        // "18004251234 (21)": 16 letters at 18 sp is 172.8 wide; the space is 153.
        val size = fittedFontSize(18f, 14.4f, 153f, widthOf(16))
        assertTrue("fits: ${widthOf(16)(size)}", widthOf(16)(size) <= 153f)
        assertTrue("only as small as needed: $size", size > 15.5f)
    }

    @Test
    fun itNeverGoesBelowTheSmallestSize() {
        assertEquals(14.4f, fittedFontSize(18f, 14.4f, 100f, widthOf(40)), 0.001f)
    }

    @Test
    fun anUnevenWidthStillEndsAtASizeThatFits() {
        // Width not exactly in step with size (font hinting): the first guess is too wide, so it steps down.
        val width: (Float) -> Float = { size -> 16 * size * 0.6f + 3f }
        val size = fittedFontSize(18f, 14.4f, 153f, width)
        assertTrue(width(size) <= 153f)
    }
}
