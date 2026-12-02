package com.slothspeak.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.ui.theme.AccentGreen
import com.slothspeak.ui.theme.TextSecondary

/**
 * Compact pill showing the active model id with a chevron; when no provider is
 * configured yet it shows "Add model" instead of a blank pill. Rendered directly
 * below the home-screen composer; tapping opens the [ModelSwitcherSheet].
 */
@Composable
fun ModelSwitcherPill(
    activeProvider: LlmProviderUiState?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            if (activeProvider != null) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    tint = AccentGreen,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = activeProvider?.modelId ?: "Add model",
                style = MaterialTheme.typography.labelMedium,
                color = AccentGreen
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                Icons.Default.KeyboardArrowDown,
                contentDescription = "Switch model",
                tint = AccentGreen,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * Bottom sheet hosting the model switcher. Kept separate from
 * [ModelSwitcherContent] so screenshot tests can render the content directly
 * inside a plain Surface.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSwitcherSheet(
    providers: List<LlmProviderUiState>,
    onSelectProvider: (LlmProviderUiState) -> Unit,
    onManageModels: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        ModelSwitcherContent(
            providers = providers,
            onSelectProvider = onSelectProvider,
            onManageModels = onManageModels,
            onDismiss = onDismiss
        )
    }
}

/**
 * Flat list of configured providers, one row each (every provider has a single
 * configured model). Tapping a row activates that provider and dismisses the
 * sheet; the active provider carries a check badge.
 */
@Composable
fun ModelSwitcherContent(
    providers: List<LlmProviderUiState>,
    onSelectProvider: (LlmProviderUiState) -> Unit,
    onManageModels: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit = {}
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
        ) {
            providers.forEachIndexed { index, provider ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onSelectProvider(provider)
                            onDismiss()
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = provider.displayName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = provider.modelId,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    if (provider.active) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = "Active",
                            tint = AccentGreen,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                }

                if (index < providers.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }

        TextButton(
            onClick = onManageModels,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(vertical = 8.dp)
        ) {
            Text("Manage models in Settings", color = AccentGreen)
        }
    }
}
