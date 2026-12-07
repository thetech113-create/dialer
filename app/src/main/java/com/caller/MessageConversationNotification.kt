package com.caller

import android.content.Context
import android.util.Log
import androidx.core.content.pm.ShortcutManagerCompat
import java.util.concurrent.atomic.AtomicBoolean

// 8.10.177 to 8.10.179 made message notifications "conversation" notifications (MessagingStyle with one long-lived shortcut
// per number, id "sms_..."), so they would show the Messages logo. On the user's OPPO, ColorOS draws a conversation with the
// app's icon (the Phone logo) in its header and not the notification's own icon, so messages kept the Phone logo while
// calls and the PC link, plain notifications, showed their own icons after 8.10.178 (the user 2026-12-05). Messages are
// plain notifications again, drawn with the Messages bubble (ic_stat_message), and the conversation shortcuts are removed.

private const val TAG = "MessageNotification"

/** The ids the conversation shortcuts were published under. */
internal fun isMessageConversationShortcut(id: String): Boolean = id.startsWith("sms_")

private val retired = AtomicBoolean(false)

/** Removes the conversation shortcuts left by 8.10.177 to 8.10.179, once per process. */
internal fun retireMessageConversations(context: Context) {
    if (!retired.compareAndSet(false, true)) return
    try {
        val ids = ShortcutManagerCompat.getShortcuts(
            context,
            ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED
        ).map { it.id }.filter(::isMessageConversationShortcut)
        if (ids.isNotEmpty()) {
            ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
            ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
            Log.w(TAG, "message_conversations_retired count=${ids.size}")
        }
    } catch (e: Exception) {
        Log.w(TAG, "message_conversations_retire failed: ${e.message}")
    }
}
