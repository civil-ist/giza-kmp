package mobi.giza.compose.ui.view.model

import mobi.giza.compose.identity.WritingSeedState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.data.WalletId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.identity.CredentialParser
import mobi.giza.compose.identity.CredentialProblem
import mobi.giza.compose.identity.IdentityWriter
import mobi.giza.compose.identity.SignInCredential
import mobi.giza.compose.identity.remote.NostrConnectPairing
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.remote.RemoteSignerPool
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.SignInToProfileUIState
import mobi.giza.compose.ui.view.state.form.SignInToProfileFormState
import mobi.giza.compose.identity.recoverycode.RecoveryCode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd

/** Applies an optional 32-byte host-key backup to a freshly paired remote identity. */
internal fun RemoteSignerConfig.withHostKeyBackup(backup: String): RemoteSignerConfig {
    if (backup.isBlank()) return this
    require(backup.length == 64 && backup.all { it in '0'..'9' || it in 'a'..'f' }) {
        "A host-key backup is 64 lowercase hex characters"
    }
    return copy(hostKeySeed = backup.hexToByteArray())
}

/**
 * Signs in with something the user already has: a recovery phrase, an nsec, a NIP-46 remote
 * signer (`bunker://` URI or `nostrconnect://` QR), or -- to look and not sign -- an npub.
 *
 * The writers and remote-signer connectors are injected as functions rather than reached for,
 * so the commit and pairing flows can be driven in tests without a key store or live relays.
 *
 * What this does not do is decide where the user goes next. It writes the credential, plants
 * the placeholder account, and hands the new id to [onSignedIn]; the nav host re-lists
 * identities, selects that one and goes to startup, which is the same tail the create
 * flow uses. The **order** inside [commit] is load-bearing: the account has to be in the
 * database before the identity is activated, because `NavigationViewModel.observeProfile`
 * starts reading the moment the identity flow emits, and an account that is not there
 * yet reads as "go and make one".
 */
class SignInToProfileViewModel(
    private val nostrRepository: NostrRepository,
    private val writeNostrKey: suspend (PrivateKey) -> IdentityWriter.WriteNostrCredentialResult,
    private val writeNostrPublicKey: suspend (HexKey) -> IdentityWriter.WriteNostrCredentialResult,
    private val writeRecoveryPhrase: (
        words: List<String>,
        onWritten: (WalletId) -> Unit,
        onError: (WritingSeedState.Error) -> Unit,
    ) -> Unit,
    private val writeRecoveryCode: suspend (RecoveryCode) -> IdentityWriter.WriteRecoveryCodeResult,
    private val writeRemoteSigner: suspend (RemoteSignerConfig) -> IdentityWriter.WriteNostrCredentialResult = {
        IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys
    },
    private val connectBunkerUri: suspend (String) -> RemoteSignerConfig = {
        throw IllegalStateException("Remote signer is not configured")
    },
    private val startNostrConnectPairing: (List<String>) -> NostrConnectPairing = {
        throw IllegalStateException("Remote signer is not configured")
    },
    private val connectNip55Signer: (suspend () -> RemoteSignerConfig)? = null,
    val signInToProfileFormState: SignInToProfileFormState = SignInToProfileFormState(),
) : ViewModel() {

    companion object {
        private const val TAG = "SignInToProfileViewModel"

        fun factory(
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
            startNostrConnectPairing: (List<String>) -> NostrConnectPairing = {
                throw IllegalStateException("Remote signer is not configured")
            },
            connectNip55Signer: (suspend () -> RemoteSignerConfig)? = null,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SignInToProfileViewModel(
                    nostrRepository = nostrRepository,
                    writeNostrKey = writeNostrKey,
                    writeNostrPublicKey = writeNostrPublicKey,
                    writeRecoveryPhrase = writeRecoveryPhrase,
                    writeRecoveryCode = writeRecoveryCode,
                    writeRemoteSigner = writeRemoteSigner,
                    connectBunkerUri = connectBunkerUri,
                    startNostrConnectPairing = startNostrConnectPairing,
                    connectNip55Signer = connectNip55Signer,
                )
            }
        }
    }

    private val logger = Logger.withTag(TAG)

    val uiState: MutableState<SignInToProfileUIState> = mutableStateOf(SignInToProfileUIState.InputPrompt)

    /** Why the field's contents were refused, shown as its supporting text; null when they were not. */
    val inputProblem: MutableState<CredentialProblem?> = mutableStateOf(null)

    /**
     * For a recovery code with one wrong symbol, the code it is one symbol away from; null
     * otherwise. Shown beside the field, and applied only by [acceptSuggestion].
     */
    val typoSuggestion: MutableState<RecoveryCode.Parse.Typo?> = mutableStateOf(null)

    /** Optional host-key continuity for a fresh remote pairing; blank starts a new host identity. */
    val hostKeyBackup: MutableState<String> = mutableStateOf("")
    val hostKeyBackupInvalid: MutableState<Boolean> = mutableStateOf(false)

    private var activeConnectJob: Job? = null
    private var activePairing: NostrConnectPairing? = null

    /** Reads the field and either moves to [SignInToProfileUIState.Confirm], starts a bunker handshake, or marks the field. */
    fun recognise() {
        when (val result = CredentialParser.parse(signInToProfileFormState.textFieldForm.textFieldState.text.toString())) {
            is CredentialParser.Result.Refused -> {
                inputProblem.value = result.problem
                typoSuggestion.value = result.suggestion
            }
            is CredentialParser.Result.Recognised -> {
                inputProblem.value = null
                typoSuggestion.value = null
                uiState.value = SignInToProfileUIState.Confirm(result.credential)
            }
            is CredentialParser.Result.BunkerUri -> {
                inputProblem.value = null
                typoSuggestion.value = null
                connectBunker(result.uri)
            }
        }
    }

    /**
     * The person accepted the suggested correction: the field becomes the corrected code and
     * is read again, so the confirm step -- the npub it derives -- still stands between the
     * suggestion and the disk.
     */
    fun acceptSuggestion() {
        val suggestion = typoSuggestion.value ?: return
        signInToProfileFormState.textFieldForm.textFieldState.setTextAndPlaceCursorAtEnd(suggestion.suggested.canonical)
        recognise()
    }

    private fun connectBunker(uri: String) {
        cancelRemoteConnect()
        uiState.value = SignInToProfileUIState.Connecting
        activeConnectJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val config = connectBunkerUri(uri)
                withContext(Dispatchers.Main) {
                    uiState.value = SignInToProfileUIState.Confirm(SignInCredential.RemoteSigner(config))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w("NIP-46 bunker connection failed", e)
                withContext(Dispatchers.Main) {
                    uiState.value = SignInToProfileUIState.Error(CredentialProblem.RemoteSignerFailed)
                }
            }
        }
    }

    /** Generates a `nostrconnect://` QR pairing session and awaits remote-signer approval. */
    fun startQrConnect(relays: List<String> = RemoteSignerPool.DEFAULT_PAIRING_RELAYS) {
        cancelRemoteConnect()
        inputProblem.value = null
        typoSuggestion.value = null
        val pairing = try {
            startNostrConnectPairing(relays)
        } catch (e: Throwable) {
            logger.w("Could not start nostrconnect pairing", e)
            uiState.value = SignInToProfileUIState.Error(CredentialProblem.RemoteSignerFailed)
            return
        }
        activePairing = pairing
        uiState.value = SignInToProfileUIState.RemoteConnectQr(uri = pairing.uri, relays = pairing.relays)
        activeConnectJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val config = pairing.awaitPaired()
                withContext(Dispatchers.Main) {
                    activePairing = null
                    uiState.value = SignInToProfileUIState.Confirm(SignInCredential.RemoteSigner(config))
                }
            } catch (e: CancellationException) {
                pairing.cancel()
                throw e
            } catch (e: Throwable) {
                pairing.cancel()
                logger.w("NIP-46 nostrconnect pairing failed", e)
                withContext(Dispatchers.Main) {
                    activePairing = null
                    uiState.value = SignInToProfileUIState.Error(CredentialProblem.RemoteSignerFailed)
                }
            }
        }
    }

    /** Launches the same-device Android NIP-55 signer app (e.g., Amber) for one-tap login. */
    fun startNip55Connect() {
        val connector = connectNip55Signer ?: return
        cancelRemoteConnect()
        inputProblem.value = null
        typoSuggestion.value = null
        uiState.value = SignInToProfileUIState.Connecting
        activeConnectJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val config = connector()
                withContext(Dispatchers.Main) {
                    uiState.value = SignInToProfileUIState.Confirm(SignInCredential.RemoteSigner(config))
                }
            } catch (e: CancellationException) {
                withContext(Dispatchers.Main) {
                    if (uiState.value == SignInToProfileUIState.Connecting) {
                        uiState.value = SignInToProfileUIState.InputPrompt
                    }
                }
            } catch (e: Throwable) {
                logger.w("NIP-55 external signer connection failed", e)
                withContext(Dispatchers.Main) {
                    uiState.value = SignInToProfileUIState.Error(CredentialProblem.RemoteSignerFailed)
                }
            }
        }
    }

    /** Cancels any in-flight `bunker://` handshake or `nostrconnect://` QR session and returns to input. */
    fun cancelQrConnect() {
        cancelRemoteConnect()
        uiState.value = SignInToProfileUIState.InputPrompt
    }

    private fun cancelRemoteConnect() {
        activeConnectJob?.cancel()
        activeConnectJob = null
        activePairing?.cancel()
        activePairing = null
    }

    override fun onCleared() {
        cancelRemoteConnect()
        super.onCleared()
    }

    /** Back to the field, keeping what was typed. */
    fun useADifferentKey() {
        cancelRemoteConnect()
        hostKeyBackup.value = ""
        hostKeyBackupInvalid.value = false
        uiState.value = SignInToProfileUIState.InputPrompt
    }

    /** The outcome of [commit], for the screen to act on and the tests to assert. */
    sealed interface Outcome {
        data class SignedIn(val id: WalletId) : Outcome

        /** @param alreadyHere for [CredentialProblem.AlreadyOnThisDevice], the id the key is listed under. */
        data class Failed(val problem: CredentialProblem, val alreadyHere: WalletId? = null) : Outcome
    }

    private suspend fun write(what: String, writer: suspend () -> IdentityWriter.WriteNostrCredentialResult): Outcome = try {
        when (val result = writer()) {
            is IdentityWriter.WriteNostrCredentialResult.Written -> Outcome.SignedIn(result.id)
            is IdentityWriter.WriteNostrCredentialResult.AlreadyExists -> Outcome.Failed(CredentialProblem.AlreadyOnThisDevice, alreadyHere = result.id)
            is IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys -> Outcome.Failed(CredentialProblem.CouldNotWrite)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.e("could not write the $what", e)
        Outcome.Failed(CredentialProblem.CouldNotWrite)
    }

    /**
     * Writes the credential to its store, then plants the placeholder account that tells
     * the navigation machine this pubkey has a history to fetch rather than a profile to
     * create. Suspends until both are done or one has failed. The plant is idempotent by
     * pubkey, which is what lets the nsec of a key held read-only sign in over it.
     */
    suspend fun commit(credential: SignInCredential): Outcome {
        val written: Outcome = when (credential) {
            is SignInCredential.NostrSecret -> write("nostr key") { writeNostrKey(credential.privateKey) }

            is SignInCredential.NostrPublicKey -> write("nostr public key") { writeNostrPublicKey(credential.nostrPublicKey) }

            is SignInCredential.RecoveryCode -> try {
                when (val result = writeRecoveryCode(credential.code)) {
                    is IdentityWriter.WriteRecoveryCodeResult.Written -> Outcome.SignedIn(result.id)
                    is IdentityWriter.WriteRecoveryCodeResult.AlreadyExists -> Outcome.Failed(CredentialProblem.AlreadyOnThisDevice, alreadyHere = result.id)
                    is IdentityWriter.WriteRecoveryCodeResult.CannotLoadKeys -> Outcome.Failed(CredentialProblem.CouldNotWrite)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e("could not write the recovery code", e)
                Outcome.Failed(CredentialProblem.CouldNotWrite)
            }

            is SignInCredential.RemoteSigner -> write("remote signer") { writeRemoteSigner(credential.config) }

            is SignInCredential.RecoveryPhrase -> {
                // Callback-shaped writer, awaited: the seed writer drives WritingSeedState and
                // reports through two callbacks, exactly one of which fires.
                val outcome = CompletableDeferred<Outcome>()
                writeRecoveryPhrase(
                    credential.words,
                    { id -> outcome.complete(Outcome.SignedIn(id)) },
                    { error ->
                        outcome.complete(
                            when (error) {
                                is WritingSeedState.Error.SeedAlreadyExists -> Outcome.Failed(CredentialProblem.AlreadyOnThisDevice, alreadyHere = error.id)
                                is WritingSeedState.Error.CannotLoadSeedMap,
                                is WritingSeedState.Error.Generic -> Outcome.Failed(CredentialProblem.CouldNotWrite)
                            }
                        )
                    },
                )
                outcome.await()
            }
        }

        if (written is Outcome.SignedIn) {
            // Before the identity is activated -- see the class comment.
            nostrRepository.signInToProfile(publicKey = credential.nostrPublicKey)
        }
        return written
    }

    /** [commit] from the confirm button, moving the screen through Committing to wherever it ends. */
    fun confirm(credential: SignInCredential, onSignedIn: (WalletId) -> Unit) {
        if (uiState.value is SignInToProfileUIState.Committing) return
        val effectiveCredential = if (credential is SignInCredential.RemoteSigner) {
            try {
                credential.copy(config = credential.config.withHostKeyBackup(hostKeyBackup.value.trim()))
            } catch (_: IllegalArgumentException) {
                hostKeyBackupInvalid.value = true
                return
            }
        } else {
            credential
        }
        hostKeyBackupInvalid.value = false
        uiState.value = SignInToProfileUIState.Committing

        viewModelScope.launch(Dispatchers.IO) {
            when (val outcome = commit(effectiveCredential)) {
                is Outcome.SignedIn -> withContext(Dispatchers.Main) { onSignedIn(outcome.id) }
                is Outcome.Failed -> uiState.value = SignInToProfileUIState.Error(outcome.problem, outcome.alreadyHere)
            }
        }
    }

    /** From the error state back to the field. */
    fun retry() {
        uiState.value = SignInToProfileUIState.InputPrompt
    }
}
