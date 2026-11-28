package com.slothspeak.service

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.service.CompletionNotificationPolicy.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Robolectric coverage for the background completion notification (issue #24): channel
 * creation, posting/cancellation, `POST_NOTIFICATIONS` safety, the pending-conversation
 * restore that must survive a denied `POST_NOTIFICATIONS`, and the
 * `EXTRA_CONVERSATION_ID` plumbing that opens the right conversation on tap.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class BackgroundCompletionNotifierTest {

    private lateinit var context: Context
    private lateinit var notificationManager: NotificationManager
    private lateinit var application: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        application = ApplicationProvider.getApplicationContext()
        notificationManager = context.getSystemService(NotificationManager::class.java)
        // Android 13+ runtime grant: Robolectric denies runtime permissions by default.
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // The pending-conversation marker survives inside one Robolectric test session.
        BackgroundCompletionNotifier.consumePendingConversationId(context)
    }

    private fun postedNotification(): Notification? =
        shadowOf(notificationManager).getNotification(BackgroundCompletionNotifier.NOTIFICATION_ID)

    // ---- channel ---------------------------------------------------------------

    @Test
    fun `ensureChannel creates a default-importance completion channel`() {
        BackgroundCompletionNotifier.ensureChannel(context)

        val channel = shadowOf(notificationManager).notificationChannels
            .first { it.id == BackgroundCompletionNotifier.CHANNEL_ID }
        assertEquals(BackgroundCompletionNotifier.CHANNEL_NAME, channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        // Separated from the silent, low-importance foreground-service progress channel.
        assertTrue(BackgroundCompletionNotifier.CHANNEL_ID != SlothSpeakService.CHANNEL_ID)
    }

    // ---- posting ---------------------------------------------------------------

    @Test
    fun `post publishes answer notification with preview and auto cancel`() {
        val posted = BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = 42L,
            text = "The capital of France is Paris."
        )

        assertTrue(posted)
        val notification = requireNotNull(postedNotification())
        assertEquals(
            "Answer ready",
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString()
        )
        assertEquals(
            "The capital of France is Paris.",
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
        )
        assertEquals(
            "The capital of France is Paris.",
            notification.extras.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString()
        )
        assertTrue(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertEquals(BackgroundCompletionNotifier.CHANNEL_ID, notification.channelId)
    }

    @Test
    fun `post publishes failure notification with the error message`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.FAILED,
            conversationId = 7L,
            text = "HTTP 500: upstream provider unavailable"
        )

        val notification = requireNotNull(postedNotification())
        assertEquals(
            "Request failed",
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString()
        )
        assertEquals(
            "HTTP 500: upstream provider unavailable",
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
        )
    }

    @Test
    fun `post falls back to a neutral body when the text is blank`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = null,
            text = "   "
        )

        val notification = requireNotNull(postedNotification())
        assertEquals(
            "Your answer is ready.",
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
        )
    }

    @Test
    fun `content intent carries the conversation id and opens MainActivity`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = 123L,
            text = "Done"
        )

        val notification = requireNotNull(postedNotification())
        val pendingIntent = requireNotNull(notification.contentIntent)
        val savedIntent = shadowOf(pendingIntent).savedIntent
        assertEquals(
            "com.slothspeak.MainActivity",
            savedIntent.component?.className
        )
        assertEquals(
            123L,
            savedIntent.getLongExtra(BackgroundCompletionNotifier.EXTRA_CONVERSATION_ID, -1L)
        )
    }

    @Test
    fun `content intent has no conversation id when there is no conversation`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = null,
            text = "Done"
        )

        val notification = requireNotNull(postedNotification())
        val savedIntent = shadowOf(requireNotNull(notification.contentIntent)).savedIntent
        assertFalse(savedIntent.hasExtra(BackgroundCompletionNotifier.EXTRA_CONVERSATION_ID))
    }

    // ---- POST_NOTIFICATIONS ----------------------------------------------------

    @Test
    fun `post is a no-op when POST_NOTIFICATIONS is denied`() {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val posted = BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = 5L,
            text = "Done"
        )

        assertFalse(posted)
        assertNull(postedNotification())
    }

    // ---- cancellation ----------------------------------------------------------

    @Test
    fun `clearNotification removes a posted completion notification`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = 9L,
            text = "Done"
        )
        assertTrue(postedNotification() != null)

        BackgroundCompletionNotifier.clearNotification(context)

        assertNull(postedNotification())
    }

    @Test
    fun `clearNotification is safe when nothing was posted`() {
        BackgroundCompletionNotifier.clearNotification(context)
        assertNull(postedNotification())
    }

    // ---- pending conversation restore ------------------------------------------

    @Test
    fun `pending conversation id is remembered once and consumed once`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = 77L,
            text = "Done"
        )

        assertEquals(77L, BackgroundCompletionNotifier.consumePendingConversationId(context))
        assertNull(BackgroundCompletionNotifier.consumePendingConversationId(context))
    }

    @Test
    fun `posting without a conversation leaves no pending conversation`() {
        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.FAILED,
            conversationId = null,
            text = "Boom"
        )

        assertNull(BackgroundCompletionNotifier.consumePendingConversationId(context))
    }

    // ---- pending conversation restore without POST_NOTIFICATIONS ---------------

    @Test
    fun `pending conversation id is still remembered when POST_NOTIFICATIONS is denied`() {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val posted = BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = 5L,
            text = "Done"
        )

        // No notification could be shown, but the answer is saved: a UI whose process was
        // recreated while backgrounded must still restore the conversation on return.
        assertFalse(posted)
        assertNull(postedNotification())
        assertEquals(5L, BackgroundCompletionNotifier.consumePendingConversationId(context))
        // Still consumed exactly once.
        assertNull(BackgroundCompletionNotifier.consumePendingConversationId(context))
    }

    @Test
    fun `failed outcome is remembered for restore when POST_NOTIFICATIONS is denied`() {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.FAILED,
            conversationId = 8L,
            text = "HTTP 500: upstream provider unavailable"
        )

        assertNull(postedNotification())
        assertEquals(8L, BackgroundCompletionNotifier.consumePendingConversationId(context))
    }

    @Test
    fun `denied POST_NOTIFICATIONS with no conversation leaves nothing pending`() {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        BackgroundCompletionNotifier.post(
            context = context,
            outcome = Outcome.ANSWER_READY,
            conversationId = null,
            text = "Done"
        )

        assertNull(BackgroundCompletionNotifier.consumePendingConversationId(context))
    }
}
