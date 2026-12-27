package mobi.giza.compose.ui.view.model

import mobi.giza.compose.managers.SynchronizationEngine
import mobi.giza.compose.managers.NotaryEngine
import mobi.giza.compose.identity.saveAvailableWalletMeta
import mobi.giza.compose.identity.loadAndDecryptSeed
import mobi.giza.compose.identity.getAvailableWalletsMeta
import mobi.giza.compose.identity.WritingSeedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.data.DecryptNostrCredentialsResult
import fr.acinq.phoenix.data.DecryptNostrKeysResult
import fr.acinq.phoenix.data.DecryptSeedResult
import fr.acinq.phoenix.data.ElectrumConfig
import fr.acinq.phoenix.data.ListWalletState
import fr.acinq.phoenix.data.UserWallet
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.managers.NostrCredentialManager
import fr.acinq.phoenix.managers.RecoveryCodeManager
import fr.acinq.phoenix.data.DecryptRecoveryCodesResult
import fr.acinq.phoenix.security.NostrCredential
import fr.acinq.phoenix.managers.nostrPrivateKey
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import fr.acinq.phoenix.utils.preferences.UserWalletMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.vitorpamplona.quartz.nip46RemoteSigner.signer.NostrSignerRemote
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityWriter
import mobi.giza.compose.identity.SeedCredentials
import mobi.giza.compose.identity.StoredIdentity
import mobi.giza.compose.identity.recoverycode.RecoveryCode
import mobi.giza.compose.identity.remote.DecryptRemoteSignersResult
import mobi.giza.compose.identity.remote.HostKeySeedStore
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.remote.RemoteSignerKind
import mobi.giza.compose.identity.remote.RemoteSignerPool
import mobi.giza.compose.identity.remote.RemoteSignerStore
import mobi.giza.compose.identity.remote.createNip55Signer
import mobi.giza.compose.identity.remote.detachNip55Signer

class SovereignWalletViewModel(
    val phoenixGlobal: PhoenixGlobal,
    /**
     * Where [activeIdentity] is kept. The process's `GizaRuntime` passes its own, so the engines
     * that outlive this view model follow the identity it sets; a test passes nothing.
     */
    activeIdentityState: MutableStateFlow<Identity?> = MutableStateFlow(null),
    /** The runtime's pool, which knows the host's NIP-46 client name (docs/giza-library.md, Phase 3). */
    val remoteSignerPool: RemoteSignerPool,
    private val identityTransition: (Identity?) -> Unit = { activeIdentityState.value = it },
    private val beforeForgetIdentity: suspend (HexKey) -> Unit = {},
): ViewModel() {
    private val log = Logger.withTag("SovereignWalletViewModel")

    // A StateFlow, not a `mutableStateOf`, and it has to stay one. This view model is built by
    // `viewModel()` during composition, so a Compose state created in its constructor is created
    // inside that composition's snapshot -- and a write from another thread that lands before the
    // composition is applied is discarded. `listIdentities` runs from `init` and, on a device
    // with no seed file, answers in about four milliseconds, which is squarely inside that window:
    // the write to Success was lost and the app sat on "Decrypting..." for ever. A StateFlow has no
    // snapshot to belong to, so the same write from the same thread at the same moment is seen.
    private val _listWalletState = MutableStateFlow<ListWalletState>(ListWalletState.Init)
    val listWalletState = _listWalletState.asStateFlow()

    /**
     * Every profile this device holds something for -- the credentials file, with each
     * seed attached to the profile its key derives -- keyed by the id the preferences
     * and metadata use.
     */
    private val _availableIdentities = MutableStateFlow<Map<WalletId, StoredIdentity>>(emptyMap())
    val availableIdentities = _availableIdentities.asStateFlow()

    /** Recovered host seeds for identities converted from remote to local signing. */
    private var hostKeySeedOverrides: Map<HexKey, ByteArray> = emptyMap()

    fun hostKeySeedOverrideFor(publicKey: HexKey): ByteArray? = hostKeySeedOverrides[publicKey]

    private val _desiredWalletId = MutableStateFlow<WalletId?>(null)
    val desiredWalletId = _desiredWalletId.asStateFlow()
    val startWalletImmediately = MutableStateFlow(true)
    private sealed interface DefaultWalletWriteOp {
        data class Write(val block: suspend GlobalPrefs.() -> Unit) : DefaultWalletWriteOp
        data class Fence(val done: CompletableDeferred<Unit>) : DefaultWalletWriteOp
    }

    private val defaultWalletWrites = Channel<DefaultWalletWriteOp>(Channel.UNLIMITED)
    internal var beforeDefaultWalletWriteForTest: (suspend () -> Unit)? = null

    /**
     * The identity the app is running as, or null while nothing has been started.
     *
     * This replaces what used to be a flow of the active *wallet*: every reader of it
     * only ever wanted the nostr key, and reached it through the node --
     * `business.walletManager.keyManager.value.nostrPrivateKey()`. An [Identity]
     * carries the key directly, so a reader no longer needs a node to exist, and an
     * identity that never has one (a bare nsec) reads the same as one that does.
     */
    private val _activeIdentity = activeIdentityState
    val activeIdentity = _activeIdentity.asStateFlow()

    var walletUIState: mobi.giza.compose.ui.view.state.SovereignWalletUIState by mutableStateOf(
        mobi.giza.compose.ui.view.state.SovereignWalletUIState.Loading)
        private set

    fun retryLoad() {
        walletUIState = mobi.giza.compose.ui.view.state.SovereignWalletUIState.Loading
    }


    fun loadSovereignData(walletId: WalletId) {
        walletUIState = mobi.giza.compose.ui.view.state.SovereignWalletUIState.Success(
            publicKey = walletId.nodeIdHash,
            balanceInSatoshis = 0 // TODO: Get balance...
        )

        viewModelScope.launch {

        }
    }


    init {
        // A new view model is a new start: the selector or the default profile, chosen again.
        // The flow it writes now outlives it (it is the runtime's), so an activity recreated
        // over a living process would otherwise begin with the last activity's identity set
        // and skip the startup that decides it. Null first is what every start did before.
        transitionActiveIdentity(null)
        viewModelScope.launch(Dispatchers.IO) {
            for (op in defaultWalletWrites) {
                when (op) {
                    is DefaultWalletWriteOp.Write -> try {
                        beforeDefaultWalletWriteForTest?.invoke()
                        val block = op.block
                        getGlobalPrefs().block()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        log.e("could not record which profile is open", e)
                    }
                    is DefaultWalletWriteOp.Fence -> op.done.complete(Unit)
                }
            }
        }
        listIdentities(onDone = {})
    }

    /**
     * Makes [identity] the one the app runs as. Everything reading [activeIdentity]
     * follows, and the id is saved as the default: every activation goes through here
     * -- startup for all three kinds, the sign-in and create tails through startup -- so
     * the default is always the profile most recently open, and a cold boot with several
     * opens that one. It was read by startup and written by nothing, which made every
     * cold boot with two profiles the selector.
     */
    private fun transitionActiveIdentity(next: Identity?) {
        val previous = _activeIdentity.value
        if (previous !== next) {
            previous?.remoteSigner?.let { oldSigner ->
                detachNip55Signer(oldSigner)
                (oldSigner as? NostrSignerRemote)?.let { oldRemote ->
                    runCatching { oldRemote.closeSubscription() }
                        .onFailure { log.w("failed to close previous remote signer subscription: ${it.message}") }
                }
            }
            (next?.remoteSigner as? NostrSignerRemote)?.let { newRemote ->
                // Open the kind:24133 response subscription before publishing the identity
                // so NotaryEngine and SynchronizationEngine never race ahead of it.
                newRemote.openSubscription()
            }
        }
        identityTransition(next)
    }

    fun setActiveIdentity(identity: Identity) {
        transitionActiveIdentity(identity)
        rememberDefault { saveDefaultWallet(identity.id) }
//        scheduleAutoLock()
    }

    /**
     * Builds and activates a NIP-46 or Android NIP-55 external signer identity from its persisted
     * [stored] config. Returns a failed [Result] instead of throwing if a legacy persisted config
     * has no allowed `wss://` relays, clearing auto-start/default selection so startup recovers
     * cleanly to the profile selector for re-pairing.
     */
    fun activateRemoteSigner(
        stored: StoredIdentity.RemoteSigner,
        userPrefs: fr.acinq.phoenix.utils.preferences.UserPrefs,
        internalPrefs: fr.acinq.phoenix.utils.preferences.InternalPrefs,
    ): Result<Unit> = runCatching {
        val signer = when (stored.config.signerKind) {
            RemoteSignerKind.NIP55 -> createNip55Signer(stored.config)
            RemoteSignerKind.NIP46 -> remoteSignerPool.createSigner(
                config = stored.config,
                onRelaysSwitched = { newRelays ->
                    viewModelScope.launch(Dispatchers.IO) {
                        runCatching {
                            IdentityWriter.updateRemoteSignerRelays(
                                log = log,
                                phoenixGlobal = phoenixGlobal,
                                nostrPublicKey = stored.nostrPublicKey,
                                relays = newRelays.map { it.url },
                            )
                        }.onFailure { log.w("could not persist switched bunker relays", it) }
                    }
                },
            )
        }
        setActiveIdentity(
            Identity.remoteSigner(
                id = stored.id,
                config = stored.config,
                signer = signer,
                userPrefs = userPrefs,
                internalPrefs = internalPrefs,
            )
        )
    }.onFailure { err ->
        log.w("could not activate remote signer ${stored.nostrPublicKey.take(8)}…: ${err.message}", err)
        resetToSelector()
        forgetDefaultIdentity()
    }

    /**
     * Forgets which profile opens on launch. For the forget tails: the default is the
     * one memory of an identity that would otherwise outlive it, and a null read is
     * better than a miss that happens to be handled.
     */
    fun forgetDefaultIdentity() {
        rememberDefault { clearDefaultWallet() }
    }

    /** A default that could not be written is a selector on the next boot, not a crash now. */
    private fun rememberDefault(write: suspend GlobalPrefs.() -> Unit) {
        defaultWalletWrites.trySend(DefaultWalletWriteOp.Write(write))
    }

    internal suspend fun awaitDefaultWalletWritesForTest() {
        val done = CompletableDeferred<Unit>()
        check(defaultWalletWrites.trySend(DefaultWalletWriteOp.Fence(done)).isSuccess)
        done.await()
    }

    /**
     * Reads both stores, repairs the credentials file so that every seed's key is in it,
     * and publishes the merged list, registering metadata for any id seen for the first
     * time.
     *
     * A failure in either file is surfaced, not skipped: a corrupt `nostr-keys.dat` would
     * otherwise drop every imported identity from the list without a word, and the seed
     * file has always been handled this way. A failure of the *repair* is the one thing
     * logged and not surfaced -- the listing derives around it, see [SeedCredentials].
     */
    fun listIdentities(onDone: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO + CoroutineExceptionHandler { _, e ->
//            log.error("error when initialising startup-view: ", e)
            _listWalletState.value = ListWalletState.Error.Generic(e)
        }) {

            val wallets: Map<WalletId, UserWallet> = when (val result = loadAndDecryptSeed(phoenixGlobal)) {
                is DecryptSeedResult.Failure.SerializationError -> {
                    log.e {"cannot deserialize seed file: "}
                    _listWalletState.value = ListWalletState.Error.Serialization
                    return@launch
                }
                is DecryptSeedResult.Failure.DecryptionError -> {
                    log.e("cannot decrypt seed file: ", throwable = result.cause)
                    _listWalletState.value = ListWalletState.Error.DecryptionError.GeneralException(result.cause)
                    return@launch
                }
                is DecryptSeedResult.Failure.KeyStoreFailure -> {
                    log.e("key store failure: ", throwable = result.cause)
                    _listWalletState.value = ListWalletState.Error.DecryptionError.KeystoreFailure(result.cause)
                    return@launch
                }
                is DecryptSeedResult.Failure.SeedFileUnreadable -> {
                    log.e("aborting, unreadable seed file")
                    _listWalletState.value = ListWalletState.Error.Generic(null)
                    return@launch
                }
                is DecryptSeedResult.Failure.SeedInvalid -> {
                    log.e("aborting, seed is invalid")
                    _listWalletState.value = ListWalletState.Error.Generic(null)
                    return@launch
                }
                is DecryptSeedResult.Failure.SeedFileNotFound -> emptyMap()
                is DecryptSeedResult.Success -> result.userWalletsMap
            }

            // Before the read, and here rather than in the reader: a listing that writes
            // would be a surprise, and this runs from init, before anything else touches
            // either file. An old file that cannot be read is left alone and reported the
            // way an unreadable credentials file is, so the user sees the error rather
            // than silently losing every imported identity.
            when (val migration = NostrCredentialManager.migrateFromNostrKeys(phoenixGlobal)) {
                is NostrCredentialManager.MigrationResult.Migrated -> log.i { "migrated ${migration.count} nostr key(s) into the credentials file" }
                is NostrCredentialManager.MigrationResult.NotNeeded -> Unit
                is NostrCredentialManager.MigrationResult.Failed -> {
                    log.e { "nostr-keys.dat could not be migrated: ${migration.failure}" }
                    _listWalletState.value = when (val failure = migration.failure) {
                        is DecryptNostrKeysResult.Failure.SerializationError -> ListWalletState.Error.Serialization
                        is DecryptNostrKeysResult.Failure.DecryptionError -> ListWalletState.Error.DecryptionError.GeneralException(failure.cause)
                        is DecryptNostrKeysResult.Failure.KeyStoreFailure -> ListWalletState.Error.DecryptionError.KeystoreFailure(failure.cause)
                        is DecryptNostrKeysResult.Failure.FileUnreadable,
                        is DecryptNostrKeysResult.Failure.FileNotFound -> ListWalletState.Error.Generic(null)
                    }
                    return@launch
                }
            }

            val readCredentials: Map<HexKey, NostrCredential> = when (val result = NostrCredentialManager.loadAndDecrypt(phoenixGlobal)) {
                is DecryptNostrCredentialsResult.Failure.SerializationError -> {
                    log.e { "cannot deserialize nostr credentials file" }
                    _listWalletState.value = ListWalletState.Error.Serialization
                    return@launch
                }
                is DecryptNostrCredentialsResult.Failure.DecryptionError -> {
                    log.e("cannot decrypt nostr credentials file: ", throwable = result.cause)
                    _listWalletState.value = ListWalletState.Error.DecryptionError.GeneralException(result.cause)
                    return@launch
                }
                is DecryptNostrCredentialsResult.Failure.KeyStoreFailure -> {
                    log.e("key store failure: ", throwable = result.cause)
                    _listWalletState.value = ListWalletState.Error.DecryptionError.KeystoreFailure(result.cause)
                    return@launch
                }
                is DecryptNostrCredentialsResult.Failure.FileUnreadable -> {
                    log.e("aborting, unreadable nostr credentials file")
                    _listWalletState.value = ListWalletState.Error.Generic(null)
                    return@launch
                }
                is DecryptNostrCredentialsResult.Failure.FileNotFound -> emptyMap()
                is DecryptNostrCredentialsResult.Success -> result.credentials
            }

            // The second write a listing makes, and for the same reason as the first: a
            // seed's key belongs in the credentials file, and every seed from before that
            // was so gets its entry here, once. The listing uses what the repair returns --
            // the repaired map, or the one read if the write failed -- so a seed is listed
            // either way.
            val credentials = when (val repair = SeedCredentials.reconcile(log, phoenixGlobal, wallets, readCredentials)) {
                is SeedCredentials.Result.Written -> {
                    log.i { "wrote the credential of ${repair.count} seed(s) into the credentials file" }
                    repair.credentials
                }
                is SeedCredentials.Result.NotNeeded -> repair.credentials
                is SeedCredentials.Result.Failed -> {
                    log.e("the credentials of ${wallets.size} seed(s) could not be repaired; listing by derivation", repair.cause)
                    repair.credentials
                }
            }

            // Read, never written, and never fatal: every profile with a code is also the
            // phrase in seed.dat, so a codes file that cannot be read loses nothing but the
            // code itself, which the backup screen reports when it is asked for. See
            // docs/recovery-code-v3.md, Phase 4.
            val codes = when (val result = RecoveryCodeManager.loadAndDecrypt(phoenixGlobal)) {
                is DecryptRecoveryCodesResult.Success -> StoredIdentity.parseCodes(result.codes)
                is DecryptRecoveryCodesResult.Failure.FileNotFound -> emptyMap()
                is DecryptRecoveryCodesResult.Failure -> {
                    log.e { "cannot read the recovery codes file: $result; listing those profiles as their phrases" }
                    emptyMap()
                }
            }

            val remoteSigners: Map<HexKey, RemoteSignerConfig> = when (val result = RemoteSignerStore.loadAndDecrypt(phoenixGlobal)) {
                is DecryptRemoteSignersResult.Failure.SerializationError -> {
                    log.e { "cannot deserialize remote signers file" }
                    _listWalletState.value = ListWalletState.Error.Serialization
                    return@launch
                }
                is DecryptRemoteSignersResult.Failure.DecryptionError -> {
                    log.e("cannot decrypt remote signers file: ", throwable = result.cause)
                    _listWalletState.value = ListWalletState.Error.DecryptionError.GeneralException(result.cause)
                    return@launch
                }
                is DecryptRemoteSignersResult.Failure.KeyStoreFailure -> {
                    log.e("key store failure reading remote signers: ", throwable = result.cause)
                    _listWalletState.value = ListWalletState.Error.DecryptionError.KeystoreFailure(result.cause)
                    return@launch
                }
                is DecryptRemoteSignersResult.Failure.FileUnreadable -> {
                    log.e("aborting, unreadable remote signers file")
                    _listWalletState.value = ListWalletState.Error.Generic(null)
                    return@launch
                }
                is DecryptRemoteSignersResult.Failure.FileNotFound -> emptyMap()
                is DecryptRemoteSignersResult.Success -> result.configs
            }

            hostKeySeedOverrides = HostKeySeedStore.loadAndDecrypt(phoenixGlobal)
            val identities = StoredIdentity.merge(wallets, credentials, codes = codes, remoteSigners = remoteSigners)

            val metadataMap = getAvailableWalletsMeta(phoenixGlobal).first()
            identities.keys.forEach { walletId ->
                if (metadataMap[walletId] == null) {
                    saveAvailableWalletMeta(
                        phoenixGlobal = phoenixGlobal,
                        walletId = walletId,
                        name = null,
                        avatar = mobi.giza.compose.ui.composable.widgets.wallet.WalletAvatars.list.random(),
                        isHidden = false
                    )
                }
            }
            _availableIdentities.value = identities
            _listWalletState.value = ListWalletState.Success
            viewModelScope.launch(Dispatchers.Main) {
                onDone()
            }
        }
    }

//    fun scheduleAutoLock() {
//        // TODO: Run this through an expect...
//        viewModelScope.launch {
//            autoLockHandler.removeCallbacksAndMessages(null)
//            val activeUserPrefs = activeIdentity.first()?.userPrefs ?: return@launch
//
//            val biometricLockEnabled = activeUserPrefs.getLockBiometricsEnabled.first()
//            val customPinLockEnabled = activeUserPrefs.getLockPinEnabled.first()
//            val autoLockDelay = activeUserPrefs.getAutoLockDelay.first()
//
//            if ((biometricLockEnabled || customPinLockEnabled) && autoLockDelay != Duration.INFINITE) {
//                autoLockHandler.postDelayed(autoLockRunnable, autoLockDelay.inWholeMilliseconds)
//            }
//        }
//    }

    /**
     * Makes [id] the identity to open next and clears the active one, which is the whole
     * of a switch: the navigation observer sends a null identity to startup, startup
     * opens [id] through the lock gate, and the machine routes it from its account.
     * Everything reading [activeIdentity] is cancelled by the null and rebuilt by the
     * activation -- the notary, the pumps, the live subscriptions, the relay observer.
     * See docs/multiple-profiles.md, Phase 2.
     *
     * [startWalletImmediately] goes back to true: a switch is the user saying which one,
     * and the flag was only ever the user saying *show me the list*. Nothing set it back
     * before because nothing could switch.
     *
     * There is no node to stop behind any profile since docs/giza-wallet-removal.md,
     * Phase 6: clearing the identity is the whole of it.
     */
    fun switchToIdentity(id: WalletId) {
        _desiredWalletId.value = id
        startWalletImmediately.value = true
        transitionActiveIdentity(null)
    }

    /** Clears the active identity. It does not affect [desiredWalletId]. The UI may still auto-open a specific wallet, if [desiredWalletId] is not null. */
    fun clearActiveWallet() {
        transitionActiveIdentity(null)
    }

    /** Resets the active identity and [desiredWalletId]. The UI will redirect to the startup screen with the wallets selector prompt. */
    fun resetToSelector() {
        _desiredWalletId.value = null
        transitionActiveIdentity(null)
        startWalletImmediately.value = false
    }

    override fun onCleared() {
        transitionActiveIdentity(null)
        super.onCleared()
        log.i("AppViewModel cleared")
    }

    fun getGlobalPrefs(): GlobalPrefs {
        return mobi.giza.compose.extensions.getGlobalPrefs(
            phoenixGlobal
        )
    }

    // wallet initialisation options -- to be saved to user prefs once the wallet has been created and we know its walletId
    var isTorEnabled = mutableStateOf(false)
    var customElectrumServer = mutableStateOf<ElectrumConfig.Custom?>(null)

    /** Monitors the writing of a seed on disk ; used by the restore view and the create view thru [writeSeed]. */
    var writingState by mutableStateOf<WritingSeedState>(WritingSeedState.Init)
        private set


    /**
     * Attempts to write a seed on disk and updates the view model state. If a seed already
     * exists on disk, this method will put the [writingState] in error.
     */
    fun writeSeed(
        mnemonics: List<String>,
        isRestoringWallet: Boolean,
        onSeedWritten: (WalletId) -> Unit,
        onSeedWriteError: (WritingSeedState.Error) -> Unit = {}
    ) {
        if (writingState is WritingSeedState.Error || writingState is WritingSeedState.WrittenToDisk) {
            // A previous attempt finished; reset so writeMnemonic does not silently skip this one.
            writingState = WritingSeedState.Init
        }
        IdentityWriter.writeMnemonic(
            log = log,
            phoenixGlobal = phoenixGlobal,
            globalPrefs = getGlobalPrefs(),
            writingState = writingState,
            viewModelScope = viewModelScope,
            mnemonics = mnemonics,
            onWritingSeedError = { writingSeedStateError ->
                writingState = writingSeedStateError
                onSeedWriteError(writingSeedStateError)
            },
            onWritingSeedStateWriting = { writing ->
                writingState = writing
            },
            isRestoringWallet = isRestoringWallet,
            isTorEnabled = isTorEnabled.value,
            customElectrumServer = customElectrumServer.value,
            onSeedWritten = { walletId ->
                writingState = WritingSeedState.WrittenToDisk(walletId)
                onSeedWritten(walletId)
            }
        )
    }

    /**
     * Writes a bare nostr key as a new identity, with the same initialisation options
     * [writeSeed] applies. Suspends; the caller is the sign-in view model's coroutine.
     */
    suspend fun writeNostrKey(privateKey: PrivateKey): IdentityWriter.WriteNostrCredentialResult =
        IdentityWriter.writeNostrKey(
            log = log,
            phoenixGlobal = phoenixGlobal,
            globalPrefs = getGlobalPrefs(),
            privateKey = privateKey,
            isTorEnabled = isTorEnabled.value,
            customElectrumServer = customElectrumServer.value,
        )

    /** Writes a recovery code, its words and its key, with the same options. See [IdentityWriter.writeRecoveryCode]. */
    suspend fun writeRecoveryCode(code: RecoveryCode): IdentityWriter.WriteRecoveryCodeResult =
        IdentityWriter.writeRecoveryCode(
            log = log,
            phoenixGlobal = phoenixGlobal,
            globalPrefs = getGlobalPrefs(),
            code = code,
            isTorEnabled = isTorEnabled.value,
            customElectrumServer = customElectrumServer.value,
        )

    /** Writes a public key as a read-only identity, with the same options. */
    suspend fun writeNostrPublicKey(nostrPublicKey: HexKey): IdentityWriter.WriteNostrCredentialResult =
        IdentityWriter.writeNostrPublicKey(
            log = log,
            phoenixGlobal = phoenixGlobal,
            globalPrefs = getGlobalPrefs(),
            nostrPublicKey = nostrPublicKey,
            isTorEnabled = isTorEnabled.value,
            customElectrumServer = customElectrumServer.value,
        )

    /** Writes a paired NIP-46 remote signer identity to `remote-signers.dat`. */
    suspend fun writeRemoteSigner(config: RemoteSignerConfig): IdentityWriter.WriteNostrCredentialResult =
        IdentityWriter.writeRemoteSigner(
            log = log,
            phoenixGlobal = phoenixGlobal,
            globalPrefs = getGlobalPrefs(),
            config = config,
            isTorEnabled = isTorEnabled.value,
            customElectrumServer = customElectrumServer.value,
        )

    /** The inverse of both writers above. Only for a credential; see [IdentityWriter.forgetNostrCredential]. */
    suspend fun forgetNostrCredential(identity: Identity): IdentityWriter.ForgetNostrCredentialResult {
        val result = IdentityWriter.forgetNostrCredential(
            log = log,
            phoenixGlobal = phoenixGlobal,
            id = identity.id,
            nostrPublicKey = identity.nostrPublicKey,
            beforeDestructiveDelete = { beforeForgetIdentity(identity.nostrPublicKey) },
        )
        if (result is IdentityWriter.ForgetNostrCredentialResult.Forgotten) {
            hostKeySeedOverrides = hostKeySeedOverrides - identity.nostrPublicKey
        }
        return result
    }

    /**
     * Hides a forgotten identity's entry in the wallet metadata rather than deleting it:
     * the metadata store has no delete, and `isHidden` is what the selector filters on.
     */
    suspend fun hideIdentityMetadata(identity: Identity) {
        val existing = getAvailableWalletsMeta(phoenixGlobal).first()[identity.id] ?: return
        saveAvailableWalletMeta(
            phoenixGlobal = phoenixGlobal,
            walletId = identity.id,
            name = existing.name,
            avatar = existing.avatar,
            isHidden = true,
        )
    }

    companion object {
        private const val TAG = "SovereignWalletViewModel"
        fun factory(
            phoenixGlobal: PhoenixGlobal,
            activeIdentityState: MutableStateFlow<Identity?> = MutableStateFlow(null),
            remoteSignerPool: RemoteSignerPool,
            identityTransition: (Identity?) -> Unit = { activeIdentityState.value = it },
            beforeForgetIdentity: suspend (HexKey) -> Unit = {},
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SovereignWalletViewModel(
                    phoenixGlobal = phoenixGlobal,
                    activeIdentityState = activeIdentityState,
                    remoteSignerPool = remoteSignerPool,
                    identityTransition = identityTransition,
                    beforeForgetIdentity = beforeForgetIdentity,
                )
            }
        }
    }
}
