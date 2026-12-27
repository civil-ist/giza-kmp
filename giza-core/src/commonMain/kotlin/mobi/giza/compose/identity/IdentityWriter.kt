package mobi.giza.compose.identity

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.data.ElectrumConfig
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.managers.DataStoreManager
import fr.acinq.phoenix.managers.NostrCredentialManager
import fr.acinq.phoenix.managers.RecoveryCodeManager
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.managers.nostrPrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.security.EncryptedNostrCredentials
import fr.acinq.phoenix.security.EncryptedRecoveryCodes
import fr.acinq.phoenix.security.EncryptedSeed
import fr.acinq.phoenix.security.NostrCredential
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mobi.giza.compose.AppVersion
import mobi.giza.compose.identity.recoverycode.RecoveryCode
import mobi.giza.compose.identity.recoverycode.RecoveryCodeKeys
import mobi.giza.compose.identity.remote.EncryptedRemoteSigners
import mobi.giza.compose.identity.remote.HostKeySeedStore
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.remote.RemoteSignerStore
import mobi.giza.compose.identity.WritingSeedState

/**
 * Puts a new identity on disk, one function per kind, and prepares the per-identity
 * preferences every kind reads.
 *
 * [writeMnemonic] was an `expect` with three byte-identical actuals -- android, jvm, ios --
 * using nothing but commonMain: SeedManager, EncryptedSeed, PhraseKeys,
 * DataStoreManager, AppVersion. It was an expect because something once needed to
 * differ and nothing does now, so it is one function here, and the second writer sits
 * next to it rather than being triplicated in turn.
 *
 * All three refuse a duplicate **by nostr public key**, not only by id. A wallet and an
 * imported key can be the same npub under different ids -- one is hash160 of the node
 * key, the other hash160 of the nostr key -- and the database is keyed by pubkey, so two
 * identities for one pubkey would share every row and disagree about which is active.
 *
 * With two exceptions, which are the point of the credentials file. A public key already
 * here read-only is not a duplicate of the secret that signs as it: the device does not
 * have that secret, and refusing it would be false. [writeNostrKey] replaces the entry
 * in one write. And a bare secret already here is not a duplicate of the recovery phrase
 * that derives it: the device does not have that wallet, and pasting the phrase is the
 * profile acquiring the wallet that derives it. [writeMnemonic] writes the credential
 * first and then the seed -- see docs/multiple-profiles.md, Phase 1 -- and every seed's
 * key is a `Secret` entry in the credentials file, so that the file is the list of
 * profiles and the seed is a wallet attached to one of them.
 */
object IdentityWriter {

    /** Each seed's nostr public key and the wallet id it is filed under, or null if the store could not be read. */
    private fun seedWalletIds(phoenixGlobal: PhoenixGlobal): Map<HexKey, WalletId>? =
        SeedManager.loadAndDecryptOrNull(phoenixGlobal)
            ?.values
            ?.associate { StoredIdentity.nostrPublicKeyOf(it.words) to it.walletId }

    /**
     * Creates the preference files a new id needs and records the choices made before
     * the id was known. Tor and a custom Electrum server mean nothing to an identity
     * without a wallet; they are saved anyway, because `loadUserPrefsForWallet` is what
     * creates the file and the recovery screens read it.
     */
    private suspend fun prepareIdentity(
        phoenixGlobal: PhoenixGlobal,
        globalPrefs: GlobalPrefs,
        id: WalletId,
        isTorEnabled: Boolean,
        customElectrumServer: ElectrumConfig.Custom?,
    ) {
        globalPrefs.saveLastUsedAppCode(AppVersion.versionCode)
        val dataStoreManager = DataStoreManager(
            phoenixGlobal.ctx,
            chain = PROFILE_CHAIN,
        )
        val userPrefs = dataStoreManager.loadUserPrefsForWallet(walletId = id)
        userPrefs.saveIsTorEnabled(isTorEnabled)
        userPrefs.saveElectrumServer(customElectrumServer)
    }

    /**
     * Adds [mnemonics] to `seed.dat`. Callback-shaped, driving [WritingSeedState], because
     * that is what the create flow and its view model were built around.
     */
    fun writeMnemonic(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        globalPrefs: GlobalPrefs,
        writingState: WritingSeedState,
        viewModelScope: CoroutineScope,
        mnemonics: List<String>,
        onWritingSeedError: (WritingSeedState.Error) -> Unit,
        onWritingSeedStateWriting: (WritingSeedState.Writing) -> Unit,
        isRestoringWallet: Boolean,
        isTorEnabled: Boolean,
        customElectrumServer: ElectrumConfig.Custom?,
        onSeedWritten: (WalletId) -> Unit
    ) {
        if (writingState !is WritingSeedState.Init) return
        viewModelScope.launch(Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            log.e("failed to write mnemonics to disk: ${e.message}")
            onWritingSeedError.invoke(
                WritingSeedState.Error.Generic(e)
            )
        }) {
            log.d("writing mnemonics to disk...")

            onWritingSeedStateWriting.invoke(
                WritingSeedState.Writing(mnemonics)
            )
            val existingSeeds = SeedManager.loadAndDecryptOrNull(phoenixGlobal)?.map {
                it.key to it.value.words
            }?.toMap()
            // Null when nostr-credentials.dat exists and cannot be read; an empty map when it is absent.
            val existingCredentials = NostrCredentialManager.loadAndDecryptOrNull(phoenixGlobal)
            val existingRemoteSigners = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal)

            val newWalletId = PhraseKeys.profileId(mnemonics)
            val newNostrPrivateKey = PhraseKeys.nostrPrivateKey(mnemonics)
            val newNostrPublicKey = newNostrPrivateKey.nostrPublicKeyHex()

            when {
                existingSeeds == null || existingCredentials == null || existingRemoteSigners == null -> {
                    log.e("could not load the existing seed map, aborting...")
                    onWritingSeedError.invoke(
                        WritingSeedState.Error.CannotLoadSeedMap
                    )
                    return@launch
                }
                existingSeeds.containsKey(newWalletId) -> {
                    // The same seed, and so the same nostr key with a wallet already attached.
                    // Two different seeds cannot derive one nostr key, so this is the only
                    // way a profile with a wallet attached is offered its phrase again. The
                    // id goes with the refusal: from inside the app, "already here" has an
                    // obvious next step, which is to switch to it.
                    log.i("attempting to import a seed that already exists, aborting...")
                    onWritingSeedError.invoke(
                        WritingSeedState.Error.SeedAlreadyExists(newWalletId)
                    )
                    return@launch
                }
                else -> {
                    // The credential first, then the seed. What the credentials file holds
                    // for this key beforehand decides what the write means, not whether it
                    // happens: nothing, and this is a new profile with a wallet; a public
                    // entry, and it is the read-only upgrade landing on a wallet; a secret,
                    // and it is a bare key acquiring the wallet that derives it, which used
                    // to be refused as a duplicate and is not one -- the device did not have
                    // the wallet. In every case the entry becomes the derived key.
                    //
                    // A crash between the two writes leaves a bare-key profile whose key
                    // the phrase derives: a valid thing to hold, and pasting the phrase
                    // again completes it. The reverse order would leave a seed with no
                    // credential, which the listing derives around and the repair fixes --
                    // also recoverable, but this order says the model out loud: the profile
                    // exists, and then a wallet is attached to it.
                    val existingEntry = existingCredentials[newNostrPublicKey]
                    val bareKeyId = if (existingEntry != null) StoredIdentity.nostrPublic(newNostrPublicKey).id else null
                    when (existingEntry) {
                        null -> Unit
                        is NostrCredential.Public -> log.i("the seed's nostr key is here read-only; it becomes a profile with a wallet")
                        is NostrCredential.Secret -> log.i("the seed's nostr key is here as a bare key; attaching the wallet")
                    }
                    // Preserve the host identity before any local credential can take precedence
                    // over the remote config. A failure here leaves the remote profile intact.
                    existingRemoteSigners[newNostrPublicKey]?.let { remote ->
                        preserveRemoteHostSeed(phoenixGlobal, newNostrPublicKey, remote)
                    }
                    NostrCredentialManager.writeToDisk(
                        phoenixGlobal,
                        EncryptedNostrCredentials.encrypt(
                            existingCredentials + (newNostrPublicKey to NostrCredential.Secret(newNostrPrivateKey))
                        ),
                    )
                    if (existingRemoteSigners.containsKey(newNostrPublicKey)) {
                        RemoteSignerStore.writeToDisk(
                            phoenixGlobal,
                            EncryptedRemoteSigners.encrypt(existingRemoteSigners - newNostrPublicKey),
                        )
                    }
                    val newSeedMap = existingSeeds + (newWalletId to mnemonics)
                    val encrypted = EncryptedSeed.V2.encrypt(newSeedMap)
                    SeedManager.writeSeedToDisk(phoenixGlobal, encrypted, overwrite = true)
                    if (isRestoringWallet) {
                        log.i("successfully restored wallet=$newWalletId")
                    } else {
                        log.i("successfully created wallet=$newWalletId")
                    }
                    if (bareKeyId != null) {
                        // The profile's id is its wallet's now, so its preferences are the
                        // wallet's -- fresh, as a new wallet's are, which is right: there is
                        // a new secret to back up. The files under the bare key's id would
                        // otherwise sit on the disk with nothing reading them.
                        DataStoreManager(phoenixGlobal.ctx, chain = PROFILE_CHAIN).deleteNodeUserPrefs(bareKeyId)
                    }
                }
            }

            prepareIdentity(phoenixGlobal, globalPrefs, newWalletId, isTorEnabled, customElectrumServer)

            viewModelScope.launch(Dispatchers.Main) {
                delay(1000)
                onSeedWritten(newWalletId)
            }
        }
    }

    sealed class WriteRecoveryCodeResult {
        /** The code is on the device, with its words and its key. [isNew] is false when it attached to a phrase profile already here. */
        data class Written(val id: WalletId, val isNew: Boolean) : WriteRecoveryCodeResult()

        /** This code is already on the device, under [id]. */
        data class AlreadyExists(val id: WalletId) : WriteRecoveryCodeResult()

        /** One of the existing key stores exists and could not be read; nothing was written. */
        data object CannotLoadKeys : WriteRecoveryCodeResult()
    }

    /**
     * Puts [code] on the device: its key in the credentials file, its 24 words in `seed.dat`,
     * and the code in `recovery-codes.dat` -- in that order, the order [writeMnemonic]
     * established with the code last, so that a crash between any two leaves something
     * valid: a bare key the code derives, or a phrase profile the code attaches to the next
     * time it is entered. See docs/recovery-code-v3.md, Phase 4.
     *
     * What is already here for the derived key decides what the write means, not whether
     * it happens -- with one refusal, the same code twice:
     *
     *  - nothing: a new profile;
     *  - a public entry: the read-only upgrade landing on a backup;
     *  - a bare secret: the key acquiring the code that derives it. The id changes to the
     *    words', so the bare key's preference files are deleted, as [writeMnemonic] does;
     *  - the code's words, no code: the code attached to the phrase profile it already is.
     *    Same id, same preferences, and nothing but the code is written.
     */
    suspend fun writeRecoveryCode(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        globalPrefs: GlobalPrefs,
        code: RecoveryCode,
        isTorEnabled: Boolean,
        customElectrumServer: ElectrumConfig.Custom?,
    ): WriteRecoveryCodeResult {
        log.d("writing recovery code to disk...")
        val words = RecoveryCodeKeys.words(code)
        val id = PhraseKeys.profileId(words)
        val privateKey = PhraseKeys.nostrPrivateKey(words)
        val publicKey = privateKey.nostrPublicKeyHex()

        val seeds = SeedManager.loadAndDecryptOrNull(phoenixGlobal)?.mapValues { it.value.words }
        val credentials = NostrCredentialManager.loadAndDecryptOrNull(phoenixGlobal)
        val codes = RecoveryCodeManager.loadAndDecryptOrNull(phoenixGlobal)
        val existingRemoteSigners = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal)
        if (seeds == null || credentials == null || codes == null || existingRemoteSigners == null) {
            log.e("could not load the existing keys, aborting...")
            return WriteRecoveryCodeResult.CannotLoadKeys
        }
        if (codes[id] == code.canonical) {
            log.i("attempting to import a recovery code that is already here, aborting...")
            return WriteRecoveryCodeResult.AlreadyExists(id)
        }

        val phraseHere = seeds.containsKey(id)
        val existingEntry = credentials[publicKey]
        // Preserve the host identity before any local credential can take precedence
        // over the remote config. A failure here leaves the remote profile intact.
        existingRemoteSigners[publicKey]?.let { existingRemote ->
            preserveRemoteHostSeed(phoenixGlobal, publicKey, existingRemote)
        }
        if (existingEntry !is NostrCredential.Secret) {
            NostrCredentialManager.writeToDisk(
                phoenixGlobal,
                EncryptedNostrCredentials.encrypt(credentials + (publicKey to NostrCredential.Secret(privateKey))),
            )
        }
        if (existingRemoteSigners.containsKey(publicKey)) {
            RemoteSignerStore.writeToDisk(
                phoenixGlobal,
                EncryptedRemoteSigners.encrypt(existingRemoteSigners - publicKey),
            )
        }
        if (!phraseHere) {
            SeedManager.writeSeedToDisk(phoenixGlobal, EncryptedSeed.V2.encrypt(seeds + (id to words)), overwrite = true)
        }
        RecoveryCodeManager.writeToDisk(phoenixGlobal, EncryptedRecoveryCodes.encrypt(codes + (id to code.canonical)))

        if (phraseHere) {
            log.i("attached a recovery code to wallet=$id")
            return WriteRecoveryCodeResult.Written(id, isNew = false)
        }
        if (existingEntry != null) {
            log.i("the code's nostr key was here without a backup; it is now a profile with one")
            DataStoreManager(phoenixGlobal.ctx, chain = PROFILE_CHAIN).deleteNodeUserPrefs(StoredIdentity.nostrPublic(publicKey).id)
        }
        prepareIdentity(phoenixGlobal, globalPrefs, id, isTorEnabled, customElectrumServer)
        log.i("successfully wrote recovery code for wallet=$id")
        return WriteRecoveryCodeResult.Written(id, isNew = true)
    }

    sealed class WriteNostrCredentialResult {
        data class Written(val id: WalletId) : WriteNostrCredentialResult()

        /**
         * An identity with this nostr public key is already on the device and holds at least
         * what was pasted: a wallet or a secret, for either input; a public key, for an npub.
         * [id] is the one it is listed under -- the wallet's where a seed derives the key --
         * so that the refusal can offer to switch to it.
         */
        data class AlreadyExists(val id: WalletId) : WriteNostrCredentialResult()

        /** One of the two stores exists and could not be read; nothing was written. */
        data object CannotLoadKeys : WriteNostrCredentialResult()
    }

    /**
     * Adds [privateKey] to `nostr-credentials.dat` as a secret and prepares its
     * preferences. Suspending and result-shaped rather than callback-shaped: nothing was
     * built around a state machine for it, and the caller is a coroutine already. Throws
     * on an I/O or key store failure during the write, as [writeMnemonic]'s handler would
     * have caught.
     *
     * A public entry for the same key is the one thing that is not a duplicate: the entry
     * becomes a secret one, in a single write, under the id it already had.
     */
    suspend fun writeNostrKey(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        globalPrefs: GlobalPrefs,
        privateKey: PrivateKey,
        isTorEnabled: Boolean,
        customElectrumServer: ElectrumConfig.Custom?,
    ): WriteNostrCredentialResult {
        log.d("writing nostr key to disk...")
        val stored = StoredIdentity.nostrSecret(privateKey)

        val seeds = seedWalletIds(phoenixGlobal)
        val existing = NostrCredentialManager.loadAndDecryptOrNull(phoenixGlobal)
        val existingRemoteSigners = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal)
        if (seeds == null || existing == null || existingRemoteSigners == null) {
            log.e("could not load the existing keys, aborting...")
            return WriteNostrCredentialResult.CannotLoadKeys
        }
        seeds[stored.nostrPublicKey]?.let { walletId ->
            log.i("attempting to import the nostr key of a wallet that is already here, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(walletId)
        }
        if (existing[stored.nostrPublicKey] is NostrCredential.Secret) {
            log.i("attempting to import a nostr key that is already here, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(stored.id)
        }
        val upgrading = existing[stored.nostrPublicKey] is NostrCredential.Public ||
            existingRemoteSigners.containsKey(stored.nostrPublicKey)

        existingRemoteSigners[stored.nostrPublicKey]?.let { remote ->
            preserveRemoteHostSeed(phoenixGlobal, stored.nostrPublicKey, remote)
        }
        val encrypted = EncryptedNostrCredentials.encrypt(
            existing + (stored.nostrPublicKey to NostrCredential.Secret(privateKey))
        )
        NostrCredentialManager.writeToDisk(phoenixGlobal, encrypted)
        if (existingRemoteSigners.containsKey(stored.nostrPublicKey)) {
            RemoteSignerStore.writeToDisk(
                phoenixGlobal,
                EncryptedRemoteSigners.encrypt(existingRemoteSigners - stored.nostrPublicKey),
            )
        }
        if (upgrading) {
            log.i("identity=${stored.id} now holds its local key")
        } else {
            log.i("successfully imported nostr key for identity=${stored.id}")
        }

        prepareIdentity(phoenixGlobal, globalPrefs, stored.id, isTorEnabled, customElectrumServer)

        return WriteNostrCredentialResult.Written(stored.id)
    }

    /**
     * Adds a NIP-46 remote signer connection to `remote-signers.dat` and prepares its
     * preferences. Refused if the device already holds a local secret, phrase, or remote
     * signer for the same public key; upgrades a read-only `Public` entry under the same id.
     */
    suspend fun writeRemoteSigner(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        globalPrefs: GlobalPrefs,
        config: RemoteSignerConfig,
        isTorEnabled: Boolean,
        customElectrumServer: ElectrumConfig.Custom?,
    ): WriteNostrCredentialResult {
        log.d("writing remote signer config to disk...")
        val stored = StoredIdentity.remoteSigner(config)

        val seeds = seedWalletIds(phoenixGlobal)
        val existingCredentials = NostrCredentialManager.loadAndDecryptOrNull(phoenixGlobal)
        val existingRemoteSigners = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal)
        if (seeds == null || existingCredentials == null || existingRemoteSigners == null) {
            log.e("could not load the existing keys, aborting...")
            return WriteNostrCredentialResult.CannotLoadKeys
        }
        seeds[stored.nostrPublicKey]?.let { walletId ->
            log.i("attempting to pair a remote signer for a phrase identity already here, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(walletId)
        }
        if (existingCredentials[stored.nostrPublicKey] is NostrCredential.Secret) {
            log.i("attempting to pair a remote signer for a local nsec identity already here, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(stored.id)
        }
        if (existingRemoteSigners.containsKey(stored.nostrPublicKey)) {
            log.i("attempting to pair a remote signer that is already here, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(stored.id)
        }

        val upgradingReadOnly = existingCredentials[stored.nostrPublicKey] is NostrCredential.Public
        RemoteSignerStore.writeToDisk(
            phoenixGlobal,
            EncryptedRemoteSigners.encrypt(existingRemoteSigners + (stored.nostrPublicKey to config)),
        )
        if (upgradingReadOnly) {
            // Remote signer was written first, so a crash before this cleanup still lists the
            // remote signer via merge() precedence rather than losing the profile.
            NostrCredentialManager.writeToDisk(
                phoenixGlobal,
                EncryptedNostrCredentials.encrypt(existingCredentials - stored.nostrPublicKey),
            )
            log.i("upgraded read-only identity=${stored.id} to remote signer")
        } else {
            log.i("added remote signer identity=${stored.id}")
        }

        prepareIdentity(phoenixGlobal, globalPrefs, stored.id, isTorEnabled, customElectrumServer)

        return WriteNostrCredentialResult.Written(stored.id)
    }

    /**
     * Updates the persisted relay list for an existing NIP-46 remote signer (e.g., when
     * the remote signer answers `switch_relays`). No-op if the entry is absent.
     */
    suspend fun updateRemoteSignerRelays(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        nostrPublicKey: HexKey,
        relays: List<String>,
    ) {
        if (relays.isEmpty()) return
        val existing = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal) ?: return
        val current = existing[nostrPublicKey] ?: return
        if (current.relays == relays) return
        RemoteSignerStore.writeToDisk(
            phoenixGlobal,
            EncryptedRemoteSigners.encrypt(existing + (nostrPublicKey to current.copy(relays = relays))),
        )
        log.i("updated remote signer relays for ${nostrPublicKey.take(8)} to ${relays.size} relay(s)")
    }

    /**
     * Adds [nostrPublicKey] to `nostr-credentials.dat` as a public entry -- an identity
     * the device can look at and not sign as -- and prepares its preferences. Refused if
     * the device already holds anything at all for the key, since anything is more than
     * this.
     */
    suspend fun writeNostrPublicKey(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        globalPrefs: GlobalPrefs,
        nostrPublicKey: HexKey,
        isTorEnabled: Boolean,
        customElectrumServer: ElectrumConfig.Custom?,
    ): WriteNostrCredentialResult {
        log.d("writing nostr public key to disk...")
        val stored = StoredIdentity.nostrPublic(nostrPublicKey)

        val seeds = seedWalletIds(phoenixGlobal)
        val existing = NostrCredentialManager.loadAndDecryptOrNull(phoenixGlobal)
        val existingRemoteSigners = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal)
        if (seeds == null || existing == null || existingRemoteSigners == null) {
            log.e("could not load the existing keys, aborting...")
            return WriteNostrCredentialResult.CannotLoadKeys
        }
        seeds[stored.nostrPublicKey]?.let { walletId ->
            log.i("attempting to add the public key of a wallet that is already here, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(walletId)
        }
        if (existing.containsKey(stored.nostrPublicKey) || existingRemoteSigners.containsKey(stored.nostrPublicKey)) {
            log.i("attempting to add a public key the device already holds something for, aborting...")
            return WriteNostrCredentialResult.AlreadyExists(stored.id)
        }

        NostrCredentialManager.writeToDisk(
            phoenixGlobal,
            EncryptedNostrCredentials.encrypt(existing + (stored.nostrPublicKey to NostrCredential.Public)),
        )
        log.i("added read-only identity=${stored.id}")

        prepareIdentity(phoenixGlobal, globalPrefs, stored.id, isTorEnabled, customElectrumServer)

        return WriteNostrCredentialResult.Written(stored.id)
    }

    /** Keeps the host identity while the bunker transport config is removed on a local upgrade. */
    private suspend fun preserveRemoteHostSeed(
        phoenixGlobal: PhoenixGlobal,
        nostrPublicKey: HexKey,
        remote: RemoteSignerConfig,
    ) {
        val existing = HostKeySeedStore.loadAndDecrypt(phoenixGlobal)
        if (existing[nostrPublicKey]?.contentEquals(remote.hostKeySeed) != true) {
            HostKeySeedStore.writeToDisk(phoenixGlobal, existing + (nostrPublicKey to remote.hostKeySeed))
        }
    }

    sealed class ForgetNostrCredentialResult {
        data object Forgotten : ForgetNostrCredentialResult()

        /**
         * A recovery phrase derives the key, and this does not remove phrases. Also the answer for a key that is not in
         * `nostr-credentials.dat` at all, which since the repair can only be a seed's key
         * the repair could not write -- and either way, taking the entry would not take the
         * key: the seed would derive it again and the next listing would put it back.
         */
        data object PhraseAttached : ForgetNostrCredentialResult()

        data object CannotLoadKeys : ForgetNostrCredentialResult()
    }

    /**
     * The inverse of [writeNostrKey] and [writeNostrPublicKey] alike: removes the entry,
     * whichever kind it is, from `nostr-credentials.dat` and deletes the identity's
     * preference files. The profile stays on the relays, and the same key can be signed
     * in again. Only for a profile not made from a recovery phrase -- see
     * [ForgetNostrCredentialResult.PhraseAttached].
     */
    suspend fun forgetNostrCredential(
        log: Logger,
        phoenixGlobal: PhoenixGlobal,
        id: WalletId,
        nostrPublicKey: HexKey,
        beforeDestructiveDelete: suspend () -> Unit = {},
    ): ForgetNostrCredentialResult {
        val seeds = seedWalletIds(phoenixGlobal)
        val existing = NostrCredentialManager.loadAndDecryptOrNull(phoenixGlobal)
        val existingRemoteSigners = RemoteSignerStore.loadAndDecryptOrNull(phoenixGlobal)
        if (seeds == null || existing == null || existingRemoteSigners == null) {
            log.e("could not load the existing keys, aborting...")
            return ForgetNostrCredentialResult.CannotLoadKeys
        }
        if (seeds.containsKey(nostrPublicKey)) {
            log.i("asked to forget a key a recovery phrase derives; the phrase would derive it again")
            return ForgetNostrCredentialResult.PhraseAttached
        }
        val inCredentials = existing.containsKey(nostrPublicKey)
        val inRemoteSigners = existingRemoteSigners.containsKey(nostrPublicKey)
        if (!inCredentials && !inRemoteSigners) {
            log.i("asked to forget a key that is not a credential on this device")
            return ForgetNostrCredentialResult.PhraseAttached
        }

        // Record durable host erasure intent only after passing the non-forgettable guards
        // and strictly before the first destructive credential or preference write.
        beforeDestructiveDelete()

        if (inCredentials) {
            NostrCredentialManager.writeToDisk(phoenixGlobal, EncryptedNostrCredentials.encrypt(existing - nostrPublicKey))
        }
        if (inRemoteSigners) {
            RemoteSignerStore.writeToDisk(phoenixGlobal, EncryptedRemoteSigners.encrypt(existingRemoteSigners - nostrPublicKey))
        }
        val hostSeeds = HostKeySeedStore.loadAndDecrypt(phoenixGlobal)
        if (hostSeeds.containsKey(nostrPublicKey)) {
            HostKeySeedStore.writeToDisk(phoenixGlobal, hostSeeds - nostrPublicKey)
        }
        log.i("forgot nostr credential for identity=$id")

        DataStoreManager(phoenixGlobal.ctx, chain = PROFILE_CHAIN).deleteNodeUserPrefs(id)

        return ForgetNostrCredentialResult.Forgotten
    }
}
