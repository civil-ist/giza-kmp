package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.cryptography.storedsecret.SecretCapsule
import mobi.giza.compose.managers.StoredSecretManager
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.store_a_secret
import mobi.giza.compose.resources.store_secret_caveat
import mobi.giza.compose.resources.store_secret_failed
import mobi.giza.compose.resources.store_secret_holders_open
import mobi.giza.compose.resources.store_secret_holders_sign
import mobi.giza.compose.resources.store_secret_label_field
import mobi.giza.compose.resources.store_secret_label_hint
import mobi.giza.compose.resources.store_secret_npub_preview
import mobi.giza.compose.resources.store_secret_nsec_field
import mobi.giza.compose.resources.store_secret_nsec_option
import mobi.giza.compose.resources.store_secret_opaque_option
import mobi.giza.compose.resources.store_secret_secret_field
import mobi.giza.compose.resources.store_secret_size
import mobi.giza.compose.resources.store_secret_store
import mobi.giza.compose.resources.store_secret_stored
import mobi.giza.compose.resources.store_secret_what
import mobi.giza.compose.resources.stored_secrets_empty
import mobi.giza.compose.ui.composable.navigation.routes.GroupSecretRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.StoreGroupSecretViewModel
import mobi.giza.compose.ui.view.state.StoreGroupSecretUIState
import org.jetbrains.compose.resources.stringResource

/**
 * Storing a secret with the group (docs/group-stored-secrets.md, Phase 8): what it is, the
 * secret in a masked field, a label, who will hold it and how many it takes, and the one
 * paragraph that says what the group cannot do about the copy the dealer started from.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StoreGroupSecretScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    initialUIState: StoreGroupSecretUIState = StoreGroupSecretUIState.Loading,
    chatRepository: ChatRepository,
    nostrRepository: NostrRepository,
    storedSecretRepository: StoredSecretRepository,
    onNavigateToRouteAndPopUpInclusive: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: StoreGroupSecretViewModel = viewModel(
        factory = StoreGroupSecretViewModel.factory(
            chatRoomId = chatRoomId,
            initialUIState = initialUIState,
            chatRepository = chatRepository,
            nostrRepository = nostrRepository,
            storedSecretRepository = storedSecretRepository,
        )
    )

    LaunchedEffect(true) {
        if (initialUIState == StoreGroupSecretUIState.Loading) viewModel.initiate()
    }

    // Read above the handlers: both are composable and an onClick is not. The notifier takes
    // this scope on purpose, since "stored" is shown as the screen is replaced.
    val notify = rememberNotifier(rememberCoroutineScope())
    val stored = stringResource(Res.string.store_secret_stored)
    val failedTemplate = stringResource(Res.string.store_secret_failed, "%s")

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.store_a_secret)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { padding ->
        ScreenStateTransition(viewModel.uiState) { uiState ->
            when (val state = uiState) {
                StoreGroupSecretUIState.Loading -> LoadingDataIndicator(
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent()
                )

                is StoreGroupSecretUIState.Error -> ErrorState(
                    message = state.message,
                    onRetry = null,
                    modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                )

                is StoreGroupSecretUIState.Loaded -> if (state.holderNames == null) {
                    EmptyState(
                        message = stringResource(Res.string.stored_secrets_empty),
                        modifier = Modifier.fillMaxSize().padding(padding).readableContent(),
                    )
                } else {
                    var type by remember { mutableStateOf(StoredSecretType.NSEC) }
                    val secretField = rememberTextFieldState()
                    var label by remember { mutableStateOf("") }
                    val secret = secretField.text.toString()
                    val npub = if (type == StoredSecretType.NSEC) viewModel.npubOf(secret) else null
                    val bytes = secret.encodeToByteArray().size
                    val ready = label.isNotBlank() && when (type) {
                        StoredSecretType.NSEC -> npub != null
                        StoredSecretType.OPAQUE -> secret.isNotBlank() && bytes <= SecretCapsule.MAX_PLAINTEXT_BYTES
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .readableContent()
                            .verticalScroll(rememberScrollState())
                            .padding(MaterialTheme.spacing.screenMargin),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
                    ) {
                        Text(stringResource(Res.string.store_secret_what), style = MaterialTheme.typography.titleMedium)
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            StoredSecretType.entries.forEachIndexed { index, option ->
                                SegmentedButton(
                                    selected = type == option,
                                    onClick = { type = option },
                                    shape = SegmentedButtonDefaults.itemShape(index, StoredSecretType.entries.size),
                                ) {
                                    Text(
                                        stringResource(
                                            if (option == StoredSecretType.NSEC) Res.string.store_secret_nsec_option else Res.string.store_secret_opaque_option
                                        )
                                    )
                                }
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                            OutlinedSecureTextField(
                                state = secretField,
                                modifier = Modifier.fillMaxWidth(),
                                label = {
                                    Text(
                                        stringResource(
                                            if (type == StoredSecretType.NSEC) Res.string.store_secret_nsec_field else Res.string.store_secret_secret_field
                                        )
                                    )
                                },
                            )
                            if (npub != null) {
                                Text(
                                    text = stringResource(Res.string.store_secret_npub_preview, formatStoredSecretNpub(npub)),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (type == StoredSecretType.OPAQUE) {
                                Text(
                                    text = stringResource(Res.string.store_secret_size, bytes, SecretCapsule.MAX_PLAINTEXT_BYTES),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (bytes > SecretCapsule.MAX_PLAINTEXT_BYTES) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        OutlinedTextField(
                            value = label,
                            onValueChange = { label = it.take(StoredSecretManager.MAX_LABEL_LENGTH) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(stringResource(Res.string.store_secret_label_field)) },
                            supportingText = { Text(stringResource(Res.string.store_secret_label_hint)) },
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                            Text(
                                text = stringResource(
                                    if (type == StoredSecretType.NSEC) Res.string.store_secret_holders_sign else Res.string.store_secret_holders_open,
                                    state.threshold,
                                    state.holderNames.size,
                                ),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(state.holderNames.joinToString(", "), style = MaterialTheme.typography.bodyMedium)
                        }

                        Text(
                            text = stringResource(Res.string.store_secret_caveat),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Button(
                            enabled = ready && !viewModel.isActionPending.value,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                viewModel.store(
                                    type = type,
                                    label = label,
                                    secret = secret,
                                    onSuccess = { secretId ->
                                        secretField.clearText()
                                        notify(stored)
                                        onNavigateToRouteAndPopUpInclusive(GroupSecretRoute(activeUserPublicKey, chatRoomId, secretId))
                                    },
                                    onFailure = { reason -> notify(failedTemplate.replace("%s", reason)) },
                                )
                            },
                        ) {
                            Text(stringResource(Res.string.store_secret_store))
                        }
                    }
                }
            }
        }
    }
}
