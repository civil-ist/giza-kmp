package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import mobi.giza.compose.bunker.ActiveGroupBunker
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.store_a_secret
import mobi.giza.compose.resources.stored_secret_bunker_connected
import mobi.giza.compose.resources.stored_secret_bunker_listening
import mobi.giza.compose.resources.stored_secret_kind_nsec
import mobi.giza.compose.resources.stored_secret_kind_opaque
import mobi.giza.compose.resources.stored_secret_open_proposals
import mobi.giza.compose.resources.stored_secret_state_awaiting_record
import mobi.giza.compose.resources.stored_secret_state_dealing
import mobi.giza.compose.resources.stored_secret_state_failed
import mobi.giza.compose.resources.stored_secret_state_held
import mobi.giza.compose.resources.stored_secret_state_retired
import mobi.giza.compose.resources.stored_secrets
import mobi.giza.compose.resources.stored_secrets_empty
import mobi.giza.compose.ui.composable.navigation.routes.GroupSecretRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.StoreGroupSecretRoute
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.GroupSecretsViewModel
import mobi.giza.compose.ui.view.state.GroupSecretsUIState
import org.jetbrains.compose.resources.stringResource

/**
 * The secrets stored with a group, for its holders (docs/group-stored-secrets.md, Phase 8):
 * one card each, with its kind and where it is, and for a stored nsec its npub and how many of
 * its proposals are open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupSecretsScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    initialUIState: GroupSecretsUIState = GroupSecretsUIState.Loading,
    chatRepository: ChatRepository,
    frostSigningRepository: FrostSigningRepository,
    storedSecretRepository: StoredSecretRepository,
    groupBunkerManager: GroupBunkerManager? = null,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: GroupSecretsViewModel = viewModel(
        factory = GroupSecretsViewModel.factory(
            chatRoomId = chatRoomId,
            initialUIState = initialUIState,
            chatRepository = chatRepository,
            frostSigningRepository = frostSigningRepository,
            storedSecretRepository = storedSecretRepository,
        )
    )

    LaunchedEffect(true) {
        if (initialUIState == GroupSecretsUIState.Loading) viewModel.initiate()
    }

    val canStore = (viewModel.uiState as? GroupSecretsUIState.Loaded)?.canStore == true

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.stored_secrets)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
        floatingActionButton = {
            if (canStore) {
                ExtendedFloatingActionButton(
                    onClick = { onNavigateToRoute(StoreGroupSecretRoute(activeUserPublicKey, chatRoomId)) },
                    icon = { Icon(Icons.Default.Add, contentDescription = Decorative) },
                    text = { Text(stringResource(Res.string.store_a_secret)) },
                )
            }
        },
    ) { padding ->
        ScreenStateTransition(viewModel.uiState) { uiState ->
            when (val state = uiState) {
                GroupSecretsUIState.Loading -> LoadingDataIndicator(
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent()
                )

                is GroupSecretsUIState.Error -> ErrorState(
                    message = state.message,
                    // The room is on this device or it is not; looking again changes nothing.
                    onRetry = null,
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                )

                is GroupSecretsUIState.Loaded -> if (state.secrets.isEmpty()) {
                    EmptyState(
                        message = stringResource(Res.string.stored_secrets_empty),
                        icon = Icons.Default.Lock,
                        modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                    )
                } else {
                    val activeBunkers = groupBunkerManager?.activeBunkers?.collectAsState()?.value.orEmpty()
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                        contentPadding = PaddingValues(MaterialTheme.spacing.screenMargin),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        items(state.secrets, key = { it.secret.id }) { row ->
                            val bunker = activeBunkers[GroupBunkerManager.bunkerKey(chatRoomId, row.secret.id)]
                            SecretCard(row, bunker) {
                                onNavigateToRoute(GroupSecretRoute(activeUserPublicKey, chatRoomId, row.secret.id))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SecretCard(
    row: GroupSecretsUIState.Row,
    activeBunker: ActiveGroupBunker?,
    onClick: () -> Unit,
) {
    val secret = row.secret
    Card(onClick = onClick) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                Icon(
                    imageVector = if (secret.type == StoredSecretType.NSEC) Icons.Default.Key else Icons.Default.Lock,
                    // The overline says the kind in words.
                    contentDescription = Decorative,
                )
            },
            overlineContent = {
                Text(
                    stringResource(
                        if (secret.type == StoredSecretType.NSEC) Res.string.stored_secret_kind_nsec else Res.string.stored_secret_kind_opaque
                    )
                )
            },
            headlineContent = { Text(secret.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
                secret.npub?.let {
                    Text(
                        text = formatStoredSecretNpub(it),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(stateText(secret))
                if (row.openProposals > 0) {
                    Text(stringResource(Res.string.stored_secret_open_proposals, row.openProposals))
                }
                if (secret.type == StoredSecretType.NSEC && secret.state == StoredSecretState.HELD && activeBunker != null) {
                    Text(
                        text = if (activeBunker.pairedClientCount > 0) {
                            stringResource(Res.string.stored_secret_bunker_connected, activeBunker.pairedClientCount)
                        } else {
                            stringResource(Res.string.stored_secret_bunker_listening)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                }
            },
            trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
        )
    }
}

@Composable
internal fun stateText(secret: StoredSecret): String = stringResource(
    when (secret.state) {
        StoredSecretState.DEALING -> Res.string.stored_secret_state_dealing
        StoredSecretState.AWAITING_RECORD -> Res.string.stored_secret_state_awaiting_record
        StoredSecretState.HELD -> Res.string.stored_secret_state_held
        StoredSecretState.RETIRED -> Res.string.stored_secret_state_retired
        StoredSecretState.FAILED -> Res.string.stored_secret_state_failed
    }
)

/** Formats a stored key's x-only hex pubkey as a Bech32 `npub1...` for display and copy. */
internal fun formatStoredSecretNpub(hexPubKey: HexKey): String =
    runCatching { hexPubKey.hexToByteArray().toNpub() }.getOrDefault(hexPubKey)
