package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Spellcheck
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.a_password_protected_key_ncryptsec_is_not
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.connect_with_remote_signer
import mobi.giza.compose.resources.connecting_to_remote_signer
import mobi.giza.compose.resources.connection_link_copied
import mobi.giza.compose.resources.copy_connection_link
import mobi.giza.compose.resources.could_not_connect_to_remote_signer
import mobi.giza.compose.resources.enter_a_recovery_phrase_or_an_nsec_to_sign_in
import mobi.giza.compose.resources.host_key_backup_description
import mobi.giza.compose.resources.host_key_backup_invalid
import mobi.giza.compose.resources.host_key_backup_optional
import mobi.giza.compose.resources.next
import mobi.giza.compose.resources.block_character_looks_wrong_did_you_mean
import mobi.giza.compose.resources.recognised_as_a_recovery_code
import mobi.giza.compose.resources.that_is_an_older_eight_block_code
import mobi.giza.compose.resources.that_is_not_a_recovery_code_check_it_has_nine_blocks
import mobi.giza.compose.resources.there_s_a_typo_in_this_code_check_each_block
import mobi.giza.compose.resources.use_this_code
import mobi.giza.compose.identity.recoverycode.RecoveryCode
import mobi.giza.compose.resources.paste
import mobi.giza.compose.resources.recognised_as_a_nostr_secret_key_no_wallet
import mobi.giza.compose.resources.recognised_as_a_public_key_you_will_see
import mobi.giza.compose.resources.once_restored_here_stop_using_this_phrase
import mobi.giza.compose.resources.recognised_as_a_recovery_phrase_it_also
import mobi.giza.compose.resources.recognised_as_a_remote_signer
import mobi.giza.compose.resources.recognised_as_an_external_signer
import mobi.giza.compose.resources.recovery_phrase_nsec_npub_or_bunker
import mobi.giza.compose.resources.remote_signer_relays
import mobi.giza.compose.resources.scan_with_amber_or_remote_signer
import mobi.giza.compose.resources.sign_in
import mobi.giza.compose.resources.sign_in_with_external_signer
import mobi.giza.compose.resources.signed_in
import mobi.giza.compose.resources.switch_to_it
import mobi.giza.compose.resources.signing_you_in
import mobi.giza.compose.resources.that_bunker_link_is_not_valid
import mobi.giza.compose.resources.that_is_not_a_recovery_phrase_or_a_nostr_key
import mobi.giza.compose.resources.that_nostr_secret_key_is_not_valid
import mobi.giza.compose.resources.that_recovery_phrase_is_not_valid_check
import mobi.giza.compose.resources.the_key_could_not_be_saved_on_this_device
import mobi.giza.compose.resources.the_words_or_the_key_never_leave_this_device
import mobi.giza.compose.resources.this_key_is_already_on_this_device
import mobi.giza.compose.resources.twelve_words_nsec1_npub1_or_bunker
import mobi.giza.compose.resources.use_a_different_key
import mobi.giza.compose.resources.waiting_for_remote_signer
import mobi.giza.compose.resources.you_are_signing_in_as
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.data.WalletId
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.extensions.hexToNpubHrp
import mobi.giza.compose.identity.CredentialProblem
import mobi.giza.compose.identity.IdentityWriter
import mobi.giza.compose.identity.SignInCredential
import mobi.giza.compose.identity.remote.NostrConnectPairing
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.remote.RemoteSignerKind
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.QRCodeView
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.SignInToProfileViewModel
import mobi.giza.compose.identity.WritingSeedState
import mobi.giza.compose.ui.view.state.SignInToProfileUIState

/**
 * Signing in with a secret the user already has.
 *
 * One field, two things it accepts -- a recovery phrase or an nsec -- because a user
 * does not choose an input type, they paste what they have. What was recognised, and
 * the npub it signs as, is shown before anything is written; that is the step that
 * catches the wrong key. Problems with the input stay on the field; problems after
 * confirming are a state of the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignInToProfileScreen(
    nostrRepository: NostrRepository,
    writeNostrKey: suspend (PrivateKey) -> IdentityWriter.WriteNostrCredentialResult,
    writeNostrPublicKey: suspend (HexKey) -> IdentityWriter.WriteNostrCredentialResult,
    writeRecoveryPhrase: (
        words: List<String>,
        onWritten: (WalletId) -> Unit,
        onError: (WritingSeedState.Error) -> Unit,
    ) -> Unit,
    writeRecoveryCode: suspend (RecoveryCode) -> IdentityWriter.WriteRecoveryCodeResult,
    writeRemoteSigner: suspend (RemoteSignerConfig) -> IdentityWriter.WriteNostrCredentialResult = {
        IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys
    },
    connectBunkerUri: suspend (String) -> RemoteSignerConfig = {
        throw IllegalStateException("Remote signer is not configured")
    },
    startNostrConnectPairing: ((List<String>) -> NostrConnectPairing)? = null,
    connectNip55Signer: (suspend () -> RemoteSignerConfig)? = null,
    onNavigateBack: () -> Unit,
    /**
     * The tail: re-list, select, go to startup. Also what "switch to it" does when the key
     * pasted is already here -- the same tail with the id it is here under, which makes a
     * duplicate paste the fastest switch in the app.
     */
    onSignedIn: (WalletId) -> Unit,
) {
    val viewModel: SignInToProfileViewModel = viewModel(
        factory = SignInToProfileViewModel.factory(
            nostrRepository = nostrRepository,
            writeNostrKey = writeNostrKey,
            writeNostrPublicKey = writeNostrPublicKey,
            writeRecoveryPhrase = writeRecoveryPhrase,
            writeRecoveryCode = writeRecoveryCode,
            writeRemoteSigner = writeRemoteSigner,
            connectBunkerUri = connectBunkerUri,
            startNostrConnectPairing = startNostrConnectPairing ?: {
                throw IllegalStateException("Remote signer is not configured")
            },
            connectNip55Signer = connectNip55Signer,
        )
    )

    // Both composable, and the handler that shows this is not: read above it.
    val notify = rememberNotifier(rememberCoroutineScope())
    val signedIn = stringResource(Res.string.signed_in)
    val linkCopied = stringResource(Res.string.connection_link_copied)

    // imePadding: there is a text field, and without it the keyboard covers it.
    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.sign_in)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) }
            )
        }
    ) { innerPadding ->
        ScreenStateTransition(
            state = viewModel.uiState.value,
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            label = "sign in",
        ) { uiState ->
            when (val state = uiState) {
                is SignInToProfileUIState.InputPrompt -> InputPrompt(
                    viewModel = viewModel,
                    showRemoteSignerQr = startNostrConnectPairing != null,
                    showNip55Signer = connectNip55Signer != null,
                )

                is SignInToProfileUIState.Connecting -> Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LoadingDataIndicator(
                        text = stringResource(Res.string.connecting_to_remote_signer)
                    )
                    TextButton(onClick = { viewModel.cancelQrConnect() }) {
                        Text(stringResource(Res.string.cancel))
                    }
                }

                is SignInToProfileUIState.RemoteConnectQr -> RemoteConnectQr(
                    uri = state.uri,
                    relays = state.relays,
                    onCopied = { notify(linkCopied) },
                    onCancel = { viewModel.cancelQrConnect() },
                )

                is SignInToProfileUIState.Confirm -> Confirm(
                    credential = state.credential,
                    hostKeyBackup = viewModel.hostKeyBackup.value,
                    hostKeyBackupInvalid = viewModel.hostKeyBackupInvalid.value,
                    onHostKeyBackupChange = {
                        viewModel.hostKeyBackup.value = it
                        viewModel.hostKeyBackupInvalid.value = false
                    },
                    onConfirm = {
                        viewModel.confirm(state.credential) { id ->
                            notify(signedIn)
                            onSignedIn(id)
                        }
                    },
                    onUseADifferentKey = { viewModel.useADifferentKey() },
                )

                is SignInToProfileUIState.Committing -> LoadingDataIndicator(
                    text = stringResource(Res.string.signing_you_in)
                )

                is SignInToProfileUIState.Error -> Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    ErrorState(
                        message = problemMessage(state.problem),
                        onRetry = { viewModel.retry() },
                    )
                    // "Already on this device" is a sentence with an obvious next step.
                    state.alreadyHere?.let { id ->
                        TextButton(onClick = { onSignedIn(id) }) {
                            Text(stringResource(Res.string.switch_to_it))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InputPrompt(
    viewModel: SignInToProfileViewModel,
    showRemoteSignerQr: Boolean,
    showNip55Signer: Boolean,
) {
    val field = viewModel.signInToProfileFormState.textFieldForm.textFieldState
    val problem = viewModel.inputProblem.value
    val suggestion = viewModel.typoSuggestion.value
    val clipboardManager = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .readableContent()
            .padding(MaterialTheme.spacing.screenMargin),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
    ) {
        Text(
            text = stringResource(Res.string.the_words_or_the_key_never_leave_this_device, appName()),
            style = MaterialTheme.typography.bodyMedium,
        )

        TextField(
            modifier = Modifier.fillMaxWidth(),
            state = field,
            isError = problem != null,
            supportingText = problem?.let { { Text(text = problemMessage(it, suggestion)) } },
            // Two lines shows a whole phrase without scrolling and an nsec on one; four is
            // room for a phrase pasted with line breaks.
            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 4),
            // A key is not prose: no capitalisation, no autocorrect, no suggestions rewriting
            // a word of the phrase. Monospace so an nsec can be read back character by character.
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
            ),
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            label = { Text(text = stringResource(Res.string.recovery_phrase_nsec_npub_or_bunker), maxLines = 1) },
            placeholder = { Text(text = stringResource(Res.string.twelve_words_nsec1_npub1_or_bunker), maxLines = 1) },
            trailingIcon = {
                IconButton(
                    onClick = {
                        clipboardManager.getText()?.text?.let { field.setTextAndPlaceCursorAtEnd(it) }
                    }
                ) {
                    Icon(
                        Icons.Default.ContentPaste,
                        contentDescription = stringResource(Res.string.paste)
                    )
                }
            },
        )

        // A located typo is offered, never applied: two typos can sit one symbol from
        // somebody else's code, so the corrected code becomes the input only on this press,
        // and the confirm step still shows the npub it derives before anything is written.
        if (suggestion != null) {
            Text(
                text = suggestion.suggested.canonical,
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            )
            OutlinedButton(
                modifier = Modifier.align(Alignment.End),
                onClick = { viewModel.acceptSuggestion() },
            ) {
                Text(text = stringResource(Res.string.use_this_code))
            }
        }

        Button(
            modifier = Modifier.align(Alignment.End),
            onClick = { viewModel.recognise() },
        ) {
            Text(text = stringResource(Res.string.next))
        }

        if (showNip55Signer || showRemoteSignerQr) {
            HorizontalDivider()
        }

        if (showNip55Signer) {
            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = { viewModel.startNip55Connect() },
            ) {
                Icon(Icons.Default.Key, contentDescription = Decorative)
                Spacer(modifier = Modifier.width(MaterialTheme.spacing.relatedGap))
                Text(text = stringResource(Res.string.sign_in_with_external_signer))
            }
        }

        if (showRemoteSignerQr) {
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = { viewModel.startQrConnect() },
            ) {
                Icon(Icons.Default.QrCode, contentDescription = Decorative)
                Spacer(modifier = Modifier.width(MaterialTheme.spacing.relatedGap))
                Text(text = stringResource(Res.string.connect_with_remote_signer))
            }
        }
    }
}

@Composable
private fun RemoteConnectQr(
    uri: String,
    relays: List<String>,
    onCopied: () -> Unit,
    onCancel: () -> Unit,
) {
    val clipboardManager = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .readableContent()
            .padding(MaterialTheme.spacing.screenMargin),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(Res.string.scan_with_amber_or_remote_signer),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )

        Row(
            modifier = Modifier.padding(horizontal = MaterialTheme.spacing.space500),
            horizontalArrangement = Arrangement.Center,
        ) {
            QRCodeView(
                data = uri,
                showLogo = false,
            )
        }

        Text(
            text = stringResource(Res.string.waiting_for_remote_signer),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Text(
                text = stringResource(Res.string.remote_signer_relays),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = relays.joinToString("\n"),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            )
        }

        OutlinedButton(
            onClick = {
                clipboardManager.setText(buildAnnotatedString { append(uri) })
                onCopied()
            },
        ) {
            Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
            Spacer(modifier = Modifier.width(MaterialTheme.spacing.relatedGap))
            Text(text = stringResource(Res.string.copy_connection_link))
        }

        TextButton(onClick = onCancel) {
            Text(text = stringResource(Res.string.cancel))
        }
    }
}

@Composable
private fun Confirm(
    credential: SignInCredential,
    hostKeyBackup: String,
    hostKeyBackupInvalid: Boolean,
    onHostKeyBackupChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onUseADifferentKey: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .readableContent()
            .padding(MaterialTheme.spacing.screenMargin),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
    ) {
        Text(
            text = stringResource(Res.string.you_are_signing_in_as),
            style = MaterialTheme.typography.bodyMedium,
        )

        // In full, so a wrong paste can be seen for what it is. The secret is never echoed.
        Text(
            text = credential.nostrPublicKey.hexToNpubHrp(),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )

        Column(
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            // The label beside each icon says what it is; the icon only decorates it.
            when (credential) {
                is SignInCredential.RecoveryPhrase -> {
                    Icon(Icons.Default.Spellcheck, contentDescription = Decorative)
                    Text(
                        text = stringResource(Res.string.recognised_as_a_recovery_phrase_it_also),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    // A phrase restored here may also be a wallet in Bennu, which shares the
                    // derivation. Giza runs no node, so the danger of one wallet in two places
                    // is not Giza's to warn about; what it can say is that nothing but the
                    // profile comes back here (docs/giza-wallet-removal.md, Phase 6).
                    Text(
                        text = stringResource(Res.string.once_restored_here_stop_using_this_phrase, appName()),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is SignInCredential.RecoveryCode -> {
                    Icon(Icons.Default.Password, contentDescription = Decorative)
                    Text(
                        text = stringResource(Res.string.recognised_as_a_recovery_code),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is SignInCredential.NostrSecret -> {
                    Icon(Icons.Default.Key, contentDescription = Decorative)
                    Text(
                        text = stringResource(Res.string.recognised_as_a_nostr_secret_key_no_wallet),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is SignInCredential.NostrPublicKey -> {
                    // What the user is about to get and not get, said here and nowhere
                    // else: this is the one step before the choice is made.
                    Icon(Icons.Default.Visibility, contentDescription = Decorative)
                    Text(
                        text = stringResource(Res.string.recognised_as_a_public_key_you_will_see),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is SignInCredential.RemoteSigner -> {
                    val isNip55 = credential.config.signerKind == RemoteSignerKind.NIP55
                    Icon(
                        if (isNip55) Icons.Default.Key else Icons.Default.QrCode,
                        contentDescription = Decorative,
                    )
                    Text(
                        text = stringResource(
                            if (isNip55) {
                                Res.string.recognised_as_an_external_signer
                            } else {
                                Res.string.recognised_as_a_remote_signer
                            },
                            appName(),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val transportDetail = if (isNip55) {
                        credential.config.signerPackageName.orEmpty()
                    } else {
                        credential.config.relays.joinToString("\n")
                    }
                    if (transportDetail.isNotBlank()) {
                        Text(
                            text = transportDetail,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = hostKeyBackup,
                        onValueChange = onHostKeyBackupChange,
                        label = { Text(stringResource(Res.string.host_key_backup_optional)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (hostKeyBackupInvalid) {
                                        Res.string.host_key_backup_invalid
                                    } else {
                                        Res.string.host_key_backup_description
                                    }
                                )
                            )
                        },
                        isError = hostKeyBackupInvalid,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Button(onClick = onConfirm) {
                Text(text = stringResource(Res.string.sign_in))
            }
            TextButton(onClick = onUseADifferentKey) {
                Text(text = stringResource(Res.string.use_a_different_key))
            }
        }
    }
}

/**
 * Each refusal is a sentence that says what to do instead, not a code. A recovery code with
 * one located typo says where, and what the symbol should be.
 */
@Composable
private fun problemMessage(problem: CredentialProblem, suggestion: RecoveryCode.Parse.Typo? = null): String =
    if (problem == CredentialProblem.RecoveryCodeTypo && suggestion != null) {
        stringResource(
            Res.string.block_character_looks_wrong_did_you_mean,
            suggestion.block,
            suggestion.character,
            suggestion.suggestedSymbol.toString(),
        )
    } else {
        problemMessageOf(problem)
    }

@Composable
private fun problemMessageOf(problem: CredentialProblem): String = stringResource(
    when (problem) {
        CredentialProblem.Empty -> Res.string.enter_a_recovery_phrase_or_an_nsec_to_sign_in
        CredentialProblem.NotRecognised -> Res.string.that_is_not_a_recovery_phrase_or_a_nostr_key
        CredentialProblem.InvalidPhrase -> Res.string.that_recovery_phrase_is_not_valid_check
        CredentialProblem.InvalidKey -> Res.string.that_nostr_secret_key_is_not_valid
        CredentialProblem.InvalidRecoveryCode -> Res.string.that_is_not_a_recovery_code_check_it_has_nine_blocks
        CredentialProblem.RecoveryCodeTypo -> Res.string.there_s_a_typo_in_this_code_check_each_block
        CredentialProblem.UnsupportedRecoveryCode -> Res.string.that_is_an_older_eight_block_code
        CredentialProblem.EncryptedKey -> Res.string.a_password_protected_key_ncryptsec_is_not
        CredentialProblem.InvalidBunkerUri -> Res.string.that_bunker_link_is_not_valid
        CredentialProblem.RemoteSignerFailed -> Res.string.could_not_connect_to_remote_signer
        CredentialProblem.AlreadyOnThisDevice -> Res.string.this_key_is_already_on_this_device
        CredentialProblem.CouldNotWrite -> Res.string.the_key_could_not_be_saved_on_this_device
    },
    // One sentence of these names the app; the rest ignore the extra argument.
    appName(),
)

@ConformancePreviews
@Composable
private fun SignInToProfileScreenPreview() {
    mobi.giza.compose.ui.theme.GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            SignInToProfileScreen(
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                writeNostrKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
                writeNostrPublicKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
                writeRecoveryPhrase = { _, _, onError -> onError(WritingSeedState.Error.CannotLoadSeedMap) },
                writeRecoveryCode = { IdentityWriter.WriteRecoveryCodeResult.CannotLoadKeys },
                onNavigateBack = {},
                onSignedIn = {},
            )
        }
    }
}
