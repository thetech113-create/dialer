package com.caller

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

// The user 2026-12-05: a new-message notification showed the Phone logo instead of the Messages logo. Phone and Messages
// are one app to Android, and ColorOS shows the app's one icon (the Phone logo) on every notification, whatever small icon
// the app sets. Android's way for a message to show its own picture is a conversation notification, as Google Messages
// and WhatsApp use: the notification shows the conversation's picture instead of the app icon. That picture is the
// Messages logo, and the conversation belongs to the Messages launcher icon.

private const val TAG = "MessageNotification"

/** The Messages launcher entry (AndroidManifest.xml); its class name keeps the namespace, whatever the applicationId. */
internal const val MESSAGES_LAUNCHER_ALIAS = "com.caller.MessagingLauncherAlias"

/** One conversation per number: "+91 98450 12345" and "+919845012345" are the same one. */
internal fun messageShortcutId(address: String): String {
    val digits = address.filter { it.isDigit() || it == '+' }
    return "sms_" + digits.ifBlank { address.trim() }
}

/**
 * Makes [builder] a conversation notification for [address], pictured with the Messages logo. [openIntent] opens the
 * conversation. When the conversation cannot be published, the notification is left as it was (it still shows).
 */
internal fun applyMessageConversationStyle(
    context: Context,
    builder: NotificationCompat.Builder,
    address: String,
    title: String,
    text: CharSequence,
    timestampMs: Long,
    openIntent: Intent
): Boolean = try {
    val logo = IconCompat.createWithResource(context, R.drawable.ic_message_conversation)
    val sender = Person.Builder().setName(title).setKey(address).setIcon(logo).build()
    val shortcutId = messageShortcutId(address)
    ShortcutManagerCompat.pushDynamicShortcut(
        context,
        ShortcutInfoCompat.Builder(context, shortcutId)
            .setActivity(ComponentName(context.packageName, MESSAGES_LAUNCHER_ALIAS))
            .setShortLabel(title.ifBlank { address })
            .setLongLived(true)
            .setPerson(sender)
            .setIcon(logo)
            .setIntent(openIntent)
            .build()
    )
    builder
        .setShortcutId(shortcutId)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setStyle(NotificationCompat.MessagingStyle(Person.Builder().setName("You").build()).addMessage(text, timestampMs, sender))
    true
} catch (e: Exception) {
    Log.w(TAG, "message_conversation_style failed: ${e.message}")
    false
}
