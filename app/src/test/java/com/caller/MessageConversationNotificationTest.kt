package com.caller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The user 2026-12-05: a new-message notification showed the Phone logo. Messages are now conversation notifications
// pictured with the Messages logo and owned by the Messages launcher icon.
class MessageConversationNotificationTest {
    private val folder = listOf("src/main", "app/src/main").map(::File).first { it.exists() }

    @Test
    fun oneConversationPerNumberHoweverItIsWritten() {
        assertEquals("sms_+919845012345", messageShortcutId("+91 98450 12345"))
        assertEquals(messageShortcutId("+91 98450-12345"), messageShortcutId("+919845012345"))
        assertEquals("a sender name keeps its name", "sms_JIOINF", messageShortcutId("JIOINF"))
    }

    @Test
    fun theConversationBelongsToTheMessagesLauncherIcon() {
        val manifest = File(folder, "AndroidManifest.xml").readText()
        val alias = manifest.substringAfter("android:name=\".MessagingLauncherAlias\"").substringBefore("</activity-alias>")
        assertTrue("the alias exists", manifest.contains("android:name=\".MessagingLauncherAlias\""))
        assertTrue("it is a launcher entry (shortcuts need one)", alias.contains("android.intent.category.LAUNCHER"))
        assertEquals("com.caller.MessagingLauncherAlias", MESSAGES_LAUNCHER_ALIAS)
    }

    @Test
    fun smsAndMmsNotificationsUseIt() {
        val code = File(folder, "java/com/caller")
        listOf("SmsDeliverReceiver.kt", "MmsDeliverReceiver.kt").forEach { name ->
            assertTrue(name, File(code, name).readText().contains("applyMessageConversationStyle("))
        }
    }
}
