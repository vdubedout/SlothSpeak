package com.slothspeak.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.slothspeak.MainActivity
import com.slothspeak.service.CompletionNotificationPolicy.Outcome

/**
 * Posts — and clears — the "Answer ready" / "Request failed" notification that tells the
 * user a prompt finished while SlothSpeak was in the background (issue #24).
 *
 * This is a normal, alerting notification with an auto-cancel flag, deliberately separate
 * from the silent, ongoing foreground-service progress notification
 * ([SlothSpeakService.CHANNEL_ID]). Tapping it opens [MainActivity] on the exact
 * conversation that just completed.
 *
 * Whether the notification may be posted at all is decided by
 * [CompletionNotificationPolicy]; this object only renders and delivers it, and never
 * throws when `POST_NOTIFICATIONS` is denied.
 */
object BackgroundCompletionNotifier {

    private const val TAG = "CompletionNotifier"

    const val CHANNEL_ID = "slothspeak_completion"
    const val CHANNEL_NAME = "Completed Answers"
    const val NOTIFICATION_ID = 2

    /** Long extra carrying the conversation to open when the notification is tapped. */
    const val EXTRA_CONVERSATION_ID = "com.slothspeak.extra.COMPLETION_CONVERSATION_ID"

    private const val PREFS_NAME = "slothspeak_completion_notifications"
    private const val KEY_PENDING_CONVERSATION_ID = "pending_conversation_id"
    private const val NO_CONVERSATION = -1L

    /** Creates the user-visible completion channel (importance DEFAULT, not silent). */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Tells you when an answer finished while SlothSpeak was in the background"
        }
        manager.createNotificationChannel(channel)
    }

    /** True when the app may post notifications (always true below Android 13). */
    fun canPostNotifications(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /**
     * Posts the completion notification for [outcome] and remembers [conversationId] so the
     * UI can restore that conversation when the app comes back to the foreground (see
     * [consumePendingConversationId]).
     *
     * The conversation is remembered *before* the permission check: the answer is already
     * saved, so a UI whose process was recreated while backgrounded must still be able to
     * restore it even when the notification itself could not be shown.
     *
     * @return true when the notification was posted; false when `POST_NOTIFICATIONS` is
     *   denied or the platform refused it (never throws).
     */
    fun post(
        context: Context,
        outcome: Outcome,
        conversationId: Long?,
        text: String?
    ): Boolean {
        ensureChannel(context)
        rememberPendingConversation(context, conversationId)
        if (!canPostNotifications(context)) {
            Log.i(TAG, "POST_NOTIFICATIONS not granted — skipping completion notification")
            return false
        }
        val content = CompletionNotificationPolicy.contentText(outcome, text)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(CompletionNotificationPolicy.title(outcome))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setSilent(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(contentIntent(context, conversationId))
            .build()
        return try {
            context.getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to post completion notification", e)
            false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Platform rejected completion notification", e)
            false
        }
    }

    /** Removes a stale completion notification (called when the app returns to the foreground). */
    fun clearNotification(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel completion notification", e)
        }
    }

    /**
     * Conversation recorded with the last posted completion notification, consumed exactly
     * once so a restored UI reloads it a single time.
     */
    fun consumePendingConversationId(context: Context): Long? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val conversationId = prefs.getLong(KEY_PENDING_CONVERSATION_ID, NO_CONVERSATION)
        if (conversationId < 0) return null
        prefs.edit().remove(KEY_PENDING_CONVERSATION_ID).apply()
        return conversationId
    }

    private fun rememberPendingConversation(context: Context, conversationId: Long?) {
        val id = conversationId ?: return
        if (id < 0) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_PENDING_CONVERSATION_ID, id)
            .apply()
    }

    private fun contentIntent(context: Context, conversationId: Long?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            // Reuse an existing MainActivity and deliver the id through onNewIntent().
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (conversationId != null && conversationId >= 0) {
                putExtra(EXTRA_CONVERSATION_ID, conversationId)
            }
        }
        return PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
