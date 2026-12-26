package mobi.giza.compose.identity

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.phoenix.data.UserWallet
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.managers.nostrPrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.security.NostrCredential
import mobi.giza.compose.identity.recoverycode.RecoveryCodeKeys
import mobi.giza.compose.identity.recoverycode.RecoveryCode as Code
import mobi.giza.compose.identity.remote.RemoteSignerConfig

/**
 * A profile this device holds something for, as listed before any of them is started.
 *
 * The credentials file is the list of profiles: a `Secret` entry for every key the
 * device can sign as, a `Public` one for every key it can only look at. `seed.dat` is
 * the list of wallets, and a wallet is *attached* to the profile whose key it derives
 * -- matched by public key, since a seed's key is written to the credentials file when
 * the seed is (`IdentityWriter.writeMnemonic`) and repaired into it for every seed
 * already here (`SeedCredentials.reconcile`). See docs/multiple-profiles.md, Phase 1.
 * The nostr public key is on every kind because it is the one thing they have in
 * common and the one thing that attaches a wallet to a profile or refuses a duplicate.
 *
 * On what this holds: `SovereignWalletViewModel.availableWallets` has always carried
 * decrypted words for the view model's life, because starting the node needs them.
 * [NostrSecret] and [Mnemonic] carry their key for the same reason and are no worse;
 * decrypting at activation instead would be an improvement for every kind and belongs
 * to all of them.
 */
sealed interface StoredIdentity {
    val id: WalletId
    val kind: IdentityKind
    val nostrPublicKey: HexKey

    /**
     * A key the device also holds a seed for. The key is the credential's, so that
     * activating this profile does not depend on the node to learn who it is; the seed
     * is the wallet attached to it, and its id is the wallet's -- `hash160(nodeId)`, as
     * it has always been -- because the library keys the node's preferences and
     * metadata by that id and nothing has to move.
     */
    data class Mnemonic(
        val userWallet: UserWallet,
        val privateKey: PrivateKey,
    ) : StoredIdentity {
        override val id: WalletId get() = userWallet.walletId
        override val kind: IdentityKind get() = IdentityKind.Mnemonic
        override val nostrPublicKey: HexKey = privateKey.nostrPublicKeyHex()
        override fun toString(): String = "StoredIdentity.Mnemonic(id=$id, npub=$nostrPublicKey, key=<redacted>)"
    }

    /**
     * A [Mnemonic] whose 24 words a recovery code derives, and the code. Everything a
     * phrase profile is, this is too -- same id, same key, same seed -- and the code is the
     * one thing more: what the person wrote down, which the words cannot give back. Listed
     * only when [code] derives [userWallet]'s words; see [merge].
     */
    data class RecoveryCode(
        val userWallet: UserWallet,
        val code: Code,
        val privateKey: PrivateKey,
    ) : StoredIdentity {
        override val id: WalletId get() = userWallet.walletId
        override val kind: IdentityKind get() = IdentityKind.RecoveryCode
        override val nostrPublicKey: HexKey = privateKey.nostrPublicKeyHex()
        override fun toString(): String = "StoredIdentity.RecoveryCode(id=$id, npub=$nostrPublicKey, key=<redacted>)"
    }

    data class NostrSecret(
        override val id: WalletId,
        override val nostrPublicKey: HexKey,
        val privateKey: PrivateKey,
    ) : StoredIdentity {
        override val kind: IdentityKind get() = IdentityKind.NostrSecret
        override fun toString(): String = "StoredIdentity.NostrSecret(id=$id, npub=$nostrPublicKey, key=<redacted>)"
    }

    /**
     * A NIP-46 remote signer (e.g., Amber). Its id is the hash160 of its x-only public key,
     * matching [NostrPublic] and [NostrSecret] so upgrading a read-only profile keeps its
     * preferences and metadata.
     */
    data class RemoteSigner(
        override val id: WalletId,
        override val nostrPublicKey: HexKey,
        val config: RemoteSignerConfig,
    ) : StoredIdentity {
        override val kind: IdentityKind get() = IdentityKind.RemoteSigner
        override fun toString(): String = "StoredIdentity.RemoteSigner(id=$id, npub=$nostrPublicKey, relays=${config.relays.size})"
    }

    /**
     * A public key the device holds nothing else for. Its id is the one its secret would
     * have, so that pasting the nsec later keeps the preferences and metadata.
     */
    data class NostrPublic(
        override val id: WalletId,
        override val nostrPublicKey: HexKey,
    ) : StoredIdentity {
        override val kind: IdentityKind get() = IdentityKind.NostrPublic
    }

    companion object {
        /**
         * The nostr key a recovery phrase derives, at the NIP-06 path -- see [PhraseKeys].
         * It is what attaches a seed to its credential, and what the credential is
         * repaired from when a seed has none.
         */
        fun nostrPrivateKeyOf(words: List<String>): PrivateKey = PhraseKeys.nostrPrivateKey(words)

        /** The x-only public key of [nostrPrivateKeyOf]. */
        fun nostrPublicKeyOf(words: List<String>): HexKey = nostrPrivateKeyOf(words).nostrPublicKeyHex()

        /** A wallet whose credential is missing: the key is derived from the words, as it always was. */
        fun mnemonic(userWallet: UserWallet): Mnemonic =
            Mnemonic(userWallet, nostrPrivateKeyOf(userWallet.words))

        fun nostrSecret(privateKey: PrivateKey): NostrSecret {
            val xOnly = privateKey.publicKey().xOnly()
            return NostrSecret(
                id = xOnly.toWalletId(),
                nostrPublicKey = xOnly.value.toHex(),
                privateKey = privateKey,
            )
        }

        fun nostrPublic(publicKeyHex: HexKey): NostrPublic = NostrPublic(
            id = publicKeyHex.toXonlyPublicKey().toWalletId(),
            nostrPublicKey = publicKeyHex,
        )

        fun remoteSigner(config: RemoteSignerConfig): RemoteSigner = RemoteSigner(
            id = config.userPublicKey.toXonlyPublicKey().toWalletId(),
            nostrPublicKey = config.userPublicKey,
            config = config,
        )

        /**
         * One map from the four stores: local credentials, NIP-46 remote signers, seeds,
         * and recovery codes. Local secrets (and seeds) take precedence over a remote signer
         * entry for the same public key, and a remote signer takes precedence over a bare
         * public entry. Last, [codes] attach to matching [Mnemonic] profiles as [RecoveryCode].
         */
        fun merge(
            wallets: Map<WalletId, UserWallet>,
            credentials: Map<HexKey, NostrCredential>,
            codes: Map<WalletId, Code> = emptyMap(),
            remoteSigners: Map<HexKey, RemoteSignerConfig> = emptyMap(),
        ): Map<WalletId, StoredIdentity> {
            val walletsByPublicKey = wallets.values.associateBy { nostrPublicKeyOf(it.words) }
            val merged = LinkedHashMap<WalletId, StoredIdentity>()
            val listedPublicKeys = HashSet<HexKey>()
            credentials.forEach { (publicKeyHex, credential) ->
                when (credential) {
                    is NostrCredential.Secret -> {
                        val wallet = walletsByPublicKey[publicKeyHex]
                        val stored = if (wallet != null) Mnemonic(wallet, credential.privateKey) else nostrSecret(credential.privateKey)
                        if (stored.nostrPublicKey == publicKeyHex) {
                            merged[stored.id] = stored
                            listedPublicKeys += publicKeyHex
                        }
                    }
                    is NostrCredential.Public -> {
                        when {
                            publicKeyHex in walletsByPublicKey ->
                                log.w { "public credential for a key a seed derives; the next repair upgrades it" }
                            publicKeyHex in remoteSigners ->
                                log.w { "public credential for a key backed by a remote signer; remote signer takes precedence" }
                            else -> {
                                val stored = runCatching { nostrPublic(publicKeyHex) }.getOrNull()
                                if (stored != null) {
                                    merged[stored.id] = stored
                                    listedPublicKeys += publicKeyHex
                                }
                            }
                        }
                    }
                }
            }
            remoteSigners.forEach { (publicKeyHex, config) ->
                if (publicKeyHex in listedPublicKeys || publicKeyHex in walletsByPublicKey) {
                    log.w { "remote signer entry for a key already held locally; local secret takes precedence" }
                } else if (config.userPublicKey == publicKeyHex) {
                    val stored = runCatching { remoteSigner(config) }.getOrNull()
                    if (stored != null) {
                        merged[stored.id] = stored
                        listedPublicKeys += publicKeyHex
                    }
                }
            }
            walletsByPublicKey.values.forEach { wallet ->
                if (wallet.walletId !in merged) {
                    log.w { "wallet=${wallet.walletId} has no credential for its nostr key; deriving it" }
                    merged[wallet.walletId] = mnemonic(wallet)
                }
            }
            codes.forEach { (id, code) ->
                val phrase = merged[id] as? Mnemonic ?: return@forEach
                if (RecoveryCodeKeys.words(code) == phrase.userWallet.words) {
                    merged[id] = RecoveryCode(phrase.userWallet, code, phrase.privateKey)
                } else {
                    log.w { "the recovery code for wallet=$id does not derive its words; listing it as its phrase" }
                }
            }
            return merged
        }

        /**
         * The codes `recovery-codes.dat` holds, parsed. A stored code that does not parse as a
         * valid code -- a file edited by hand, a bug -- is dropped with a log line: it derives
         * nothing, and its profile is still the phrase in `seed.dat`.
         */
        fun parseCodes(stored: Map<WalletId, String>): Map<WalletId, Code> =
            stored.mapNotNull { (id, text) ->
                when (val parsed = Code.parse(text)) {
                    is Code.Parse.Valid -> id to parsed.code
                    else -> {
                        log.w { "the stored recovery code for wallet=$id does not parse; ignoring it" }
                        null
                    }
                }
            }.toMap()

        private val log = Logger.withTag("StoredIdentity")
    }
}

/** The x-only key as bitcoin-kmp types it, from the hex nostr carries it as. */
fun HexKey.toXonlyPublicKey(): XonlyPublicKey = XonlyPublicKey(ByteVector32(this))
