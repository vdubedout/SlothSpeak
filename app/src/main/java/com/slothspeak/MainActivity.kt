package com.slothspeak

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.slothspeak.service.BackgroundCompletionNotifier
import com.slothspeak.ui.screens.HistoryScreen
import com.slothspeak.ui.screens.MainScreen
import com.slothspeak.ui.screens.MemoryScreen
import com.slothspeak.ui.screens.SettingsScreen
import com.slothspeak.ui.theme.SlothSpeakTheme
import com.slothspeak.viewmodel.ConversationViewModel
import com.slothspeak.viewmodel.HistoryViewModel
import com.slothspeak.viewmodel.MemoryViewModel
import com.slothspeak.viewmodel.SettingsViewModel

class MainActivity : ComponentActivity() {

    private val conversationViewModel: ConversationViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Passive listening (wake word / follow-up VAD) is only allowed while the
        // app is in the foreground — tear it down when we go to the background.
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> conversationViewModel.onAppForegrounded()
                Lifecycle.Event.ON_STOP -> conversationViewModel.onAppBackgrounded()
                else -> Unit
            }
        })

        setContent {
            SlothSpeakTheme {
                SlothSpeakNavigation(conversationViewModel)
            }
        }

        // Cold start from a completion notification: open the exact conversation.
        openConversationFromIntent(intent)
    }

    /**
     * Warm start (the app is alive) from a completion notification. The PendingIntent uses
     * `SINGLE_TOP | CLEAR_TOP`, so the running activity receives the id here (issue #24).
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openConversationFromIntent(intent)
    }

    /**
     * Opens the conversation carried by a completion-notification tap
     * ([BackgroundCompletionNotifier.EXTRA_CONVERSATION_ID]) and consumes the extra so an
     * activity recreation does not reload it again.
     */
    private fun openConversationFromIntent(intent: Intent?) {
        val conversationId = intent?.getLongExtra(
            BackgroundCompletionNotifier.EXTRA_CONVERSATION_ID, -1L
        ) ?: -1L
        if (conversationId < 0L) return
        intent?.removeExtra(BackgroundCompletionNotifier.EXTRA_CONVERSATION_ID)
        conversationViewModel.openConversationFromNotification(conversationId)
    }
}

@Composable
fun SlothSpeakNavigation(conversationViewModel: ConversationViewModel) {
    val navController = rememberNavController()

    // A tap on the background completion notification (issue #24) always lands on the
    // main screen showing the conversation that just finished.
    val notificationConversationId by conversationViewModel.notificationConversationId
        .collectAsState()
    LaunchedEffect(notificationConversationId) {
        if (notificationConversationId != null) {
            navController.popBackStack(route = "main", inclusive = false)
            conversationViewModel.consumeNotificationConversation()
        }
    }

    NavHost(
        navController = navController,
        startDestination = "main"
    ) {
        composable("main") {
            MainScreen(
                viewModel = conversationViewModel,
                onNavigateToSettings = { navController.navigate("settings") },
                onNavigateToHistory = { navController.navigate("history") }
            )
        }

        composable("settings") {
            val settingsViewModel: SettingsViewModel = viewModel()
            SettingsScreen(
                viewModel = settingsViewModel,
                onBack = { navController.popBackStack() },
                onNavigateToMemory = { navController.navigate("memory") }
            )
        }

        composable("memory") {
            val memoryViewModel: MemoryViewModel = viewModel()
            MemoryScreen(
                viewModel = memoryViewModel,
                onBack = { navController.popBackStack() }
            )
        }

        composable("history") {
            val historyViewModel: HistoryViewModel = viewModel()
            HistoryScreen(
                viewModel = historyViewModel,
                onBack = { navController.popBackStack() },
                onLoadConversation = { conversationId ->
                    conversationViewModel.loadConversation(conversationId)
                    navController.popBackStack()
                }
            )
        }
    }
}
