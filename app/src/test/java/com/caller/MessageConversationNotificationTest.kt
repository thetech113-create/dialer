package com.caller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The user 2026-12-05: message notifications kept the Phone logo while calls and the PC link showed their own icons
// after 8.10.178. Messages were the only "conversation" notifications (8.10.177), which ColorOS draws with the app icon.
// They are plain notifications with the Messages bubble again, and the conversation shortcuts are removed.
class MessageConversationNotificationTest {
    private val code = listOf("src/main/java/com/caller", "app/src/main/java/com/caller").map(::File).first { it.exists() }

    @Test
    fun messageNotificationsArePlainNotificationsWithTheBubble() {
        listOf("SmsDeliverReceiver.kt", "MmsDeliverReceiver.kt").forEach { name ->
            val text = File(code, name).readText()
            assertFalse("$name: no conversation style", text.contains("MessagingStyle"))
            assertFalse("$name: no conversation shortcut", text.contains("setShortcutId"))
            assertTrue("$name: the Messages bubble", text.contains("setSmallIcon(R.drawable.ic_stat_message)"))
            assertTrue("$name: old conversation shortcuts removed", text.contains("retireMessageConversations(context)"))
        }
    }

    @Test
    fun onlyTheOldMessageConversationShortcutsAreRemoved() {
        assertTrue(isMessageConversationShortcut("sms_+919845012345"))
        assertTrue(isMessageConversationShortcut("sms_JX-JioSvc-S"))
        assertFalse(isMessageConversationShortcut("speed_dial_1"))
    }
}
