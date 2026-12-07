package com.caller

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.caller.logging.UltraForensicLogger
import java.util.concurrent.ConcurrentHashMap
import androidx.core.content.pm.ShortcutManagerCompat
import java.util.concurrent.atomic.AtomicBoolean

class SmsDeliverReceiver : BroadcastReceiver() {
    companion object {
        private const val SMS_NOTIFICATION_CHANNEL_ID = NotificationChannelIds.SMS
        private const val TAG = "SmsDeliverReceiver"
        private const val DEDUP_WINDOW_MS = 10_000L
        private val recentSmsCache = ConcurrentHashMap<String, Long>()
    }

    override fun onReceive(context: Context, intent: Intent) {
        UltraForensicLogger.debug("=== SmsDeliverReceiver Triggered ===")
        UltraForensicLogger.debug("Action: ${intent.action}")

        // 1. CRITICAL: Only handle SMS_DELIVER_ACTION
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) {
            return
        }

        // 2. Verify this app is currently the Default SMS App before processing
        if (!isDefaultSmsApp(context)) {
            return
        }

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // 3. Combine all PDUs into ONE single message (fixes multi-part Sender ID messages)
        val firstMessage = messages.first()
        val sender = firstMessage.displayOriginatingAddress
            ?: firstMessage.originatingAddress
            ?: return
        val fullBody = messages.joinToString(separator = "") {
            it.displayMessageBody.orEmpty().ifBlank { it.messageBody.orEmpty() }
        }.trim()
        if (fullBody.isEmpty()) return

        val timestamp = firstMessage.timestampMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        val now = System.currentTimeMillis()

        // 4. In-memory deduplication guard (blocks double-broadcasts within 10 seconds)
        val signature = "${sender.trim().uppercase()}|${fullBody.hashCode()}"
        val previousTime = recentSmsCache[signature]
        if (previousTime != null && (now - previousTime) < DEDUP_WINDOW_MS) {
            Log.w(TAG, "Blocked duplicate in-memory SMS from ${maskP2PNumberForLog(sender)}")
            return
        }
        recentSmsCache[signature] = now
        recentSmsCache.entries.removeIf { now - it.value > 60_000L }

        // Do the slow work (DB write, relay, spam check, contact lookup) off the main thread.
        val pendingResult = goAsync()
        Thread {
            try {
                processIncoming(context, intent, sender, fullBody, timestamp)
            } catch (e: Exception) {
                Log.e(TAG, "Error processing SMS", e)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun processIncoming(
        context: Context,
        intent: Intent,
        sender: String,
        fullBody: String,
        timestamp: Long
    ) {

        // 5. Store message into system SMS database (with DB deduplication check)
        persistIncomingSmsFromIntent(context, intent)

        // 6. Relay to CallerIdReceiver for P2P Caller ID processing
        runCatching {
            val relayIntent = Intent(intent).apply {
                setAction(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            }
            CallerIdReceiver().onReceive(context, relayIntent)
        }.onFailure { error ->
            Log.e(TAG, "Failed to relay SMS_DELIVER to CallerIdReceiver: ${error.message}", error)
        }

        // 7. Show single consolidated Notification
        try {
            val contactName = if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_CONTACTS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                getContactName(context, sender)
            } else {
                sender
            }

            showSmsNotification(
                context,
                sender,
                contactName,
                fullBody,
                timestamp
            )

            broadcastSmsUpdate(context, sender)
        } catch (e: Exception) {
            UltraForensicLogger.deepest("Error processing SMS: ${e.message}")
            Log.e(TAG, "Error processing SMS notification", e)
        }
    }

    private fun getContactName(context: Context, phoneNumber: String): String {
        return try {
            val uri = android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon()
                .appendPath(android.net.Uri.encode(phoneNumber))
                .build()

            context.contentResolver.query(
                uri,
                arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else {
                    phoneNumber
                }
            } ?: phoneNumber
        } catch (_: Exception) {
            phoneNumber
        }
    }

    private fun showSmsNotification(
        context: Context,
        phoneNumber: String,
        contactName: String,
        messageBody: String,
        timestamp: Long
    ) {
        try {
            createNotificationChannel(context)

            val notificationId = phoneNumber.hashCode()
            val notificationText = if (messageBody.length > 100) {
                messageBody.take(100) + "..."
            } else {
                messageBody
            }

            val intent = Intent(context, MessagingActivity::class.java).apply {
                action = ACTION_OPEN_MESSAGES
                data = Uri.parse("smsto:$phoneNumber")
                putExtra(EXTRA_SMS_ADDRESS, phoneNumber)
                putExtra("address", phoneNumber)
                putExtra("phoneNumber", phoneNumber)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }

            val pendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val spamVerdict = analyzeSmsSpam(context, phoneNumber, messageBody)
            val finalTitle = if (spamVerdict.isPotentialSpam) "⚠️ Spam Warning: $contactName" else contactName
            val finalNotificationText = if (spamVerdict.isPotentialSpam) "[Spam Warning] $notificationText" else notificationText

            val builder = NotificationCompat.Builder(context, SMS_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_message)
                .setContentTitle(finalTitle)
                .setContentText(finalNotificationText)
                .setStyle(
                    NotificationCompat.BigTextStyle()
                        .bigText(if (spamVerdict.isPotentialSpam) "${spamVerdict.summary}\n\n$messageBody" else messageBody)
                )
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVibrate(longArrayOf(0, 500))
                .setLights(-0x1, 500, 500)
                // On the lock screen show only that a message came, not its text (it may hold an OTP).
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    NotificationCompat.Builder(context, SMS_NOTIFICATION_CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_stat_message)
                        .setContentTitle("New message")
                        .build()
                )

            // A plain notification with the Messages bubble: a conversation one made ColorOS draw the Phone logo
            // (retireMessageConversations, below).
            retireMessageConversations(context)

            val otpCode = extractOtpCode(messageBody)
            if (otpCode.isNotEmpty()) {
                val copyIntent = Intent(context, CopyOtpReceiver::class.java).apply {
                    action = "com.caller.COPY_OTP"
                    putExtra("otp_code", otpCode)
                }
                val copyPendingIntent = PendingIntent.getBroadcast(
                    context,
                    notificationId + 1000,
                    copyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(
                    android.R.drawable.ic_menu_edit,
                    "Copy Code",
                    copyPendingIntent
                )
                Log.w(TAG, "OTP detected and copy button added (${otpCode.length} characters)")
            }

            val notification = builder.build()

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify("sms_$phoneNumber", notificationId, notification)

            Log.w(TAG, "SMS notification shown for ${maskP2PDisplayValueForLog(contactName)}")
        } catch (e: Exception) {
            Log.e(TAG, "Error showing SMS notification", e)
        }
    }

    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                SMS_NOTIFICATION_CHANNEL_ID,
                "SMS Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for incoming SMS messages"
                enableVibration(true)
                enableLights(true)
            }

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createReplacingChannel(channel)
        }
    }

    private fun broadcastSmsUpdate(context: Context, phoneNumber: String) {
        try {
            val updateIntent = Intent(SMS_THREADS_UPDATED_ACTION).apply {
                `package` = context.packageName
                putExtra(EXTRA_SMS_ADDRESS, phoneNumber)
                putExtra("timestamp", System.currentTimeMillis())
            }
            context.sendBroadcast(updateIntent)
            Log.w(TAG, "SMS update broadcast sent for ${maskP2PNumberForLog(phoneNumber)}")
        } catch (e: Exception) {
            Log.e(TAG, "Error broadcasting SMS update", e)
        }
    }
}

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
