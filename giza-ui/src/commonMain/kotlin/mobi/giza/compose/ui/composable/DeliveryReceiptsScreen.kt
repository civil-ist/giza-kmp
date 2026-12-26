package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import mobi.giza.compose.database.repository.DeliveryReceiptSettingsStore
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.delivery_receipts
import mobi.giza.compose.resources.delivery_receipts_explanation
import mobi.giza.compose.resources.delivery_receipts_supporting
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/** What the screen is showing: loading, or the switch. */
private sealed interface DeliveryReceiptsUIState {
    data object Loading : DeliveryReceiptsUIState
    data class Loaded(val enabled: Boolean) : DeliveryReceiptsUIState
}

/**
 * Whether this identity sends and asks for delivery receipts, and what that tells other people.
 * docs/delivery-receipts.md, Phase 7e.
 *
 * No empty state, because no row reads as off. No error state of its own: the switch is one row
 * in the local database, and a read that fails there has failed for every screen in the app.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeliveryReceiptsScreen(
    activeUserPublicKey: String,
    store: DeliveryReceiptSettingsStore,
    onNavigateBack: () -> Unit,
) {
    val enabledState by remember(activeUserPublicKey) { store.observeEnabled(activeUserPublicKey) }
        .collectAsState(initial = null)
    val uiState = enabledState?.let { DeliveryReceiptsUIState.Loaded(it) } ?: DeliveryReceiptsUIState.Loading
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.delivery_receipts)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).readableContent()) {
            ScreenStateTransition(uiState) { state ->
                when (state) {
                    DeliveryReceiptsUIState.Loading -> LoadingDataIndicator()
                    is DeliveryReceiptsUIState.Loaded -> {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                            item {
                                SwitchRow(
                                    headline = stringResource(Res.string.delivery_receipts),
                                    supporting = stringResource(Res.string.delivery_receipts_supporting),
                                    checked = state.enabled,
                                    enabled = true,
                                ) { on -> scope.launch { store.save(activeUserPublicKey, on) } }
                            }
                            item {
                                Text(
                                    text = stringResource(Res.string.delivery_receipts_explanation, appName()),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = MaterialTheme.spacing.screenMargin),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
