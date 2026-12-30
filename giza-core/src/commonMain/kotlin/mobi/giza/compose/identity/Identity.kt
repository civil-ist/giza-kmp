package mobi.giza.compose.identity

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.bitcoin.byteVector
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import mobi.giza.compose.identity.remote.RemoteSignerConfig

/**
 * What the device holds beside an identity's key, which decides what else it can have.
 *
 * The distinction is not cosmetic: the nostr key is a BIP32 leaf of the seed at
 * `m/44'/1237'/0'/0/0`, and that derivation runs one way. Twelve words yield the
 * key and a wallet; a bare key yields nothing further, so an identity made from
 * one can never grow a node behind it; and a bare public key yields nothing at all,
 * not even a signature. See docs/nsec-sign-in.md, docs/npub-sign-in.md and
 * docs/multiple-profiles.md.
 */
enum class IdentityKind {
    /**
     * A key the device also holds a seed for. The key is a credential like any other
     * -- it is read from the credentials file, not derived from the node -- and the seed
     * is the wallet attached to it. The name records the attachment, not the source.
     */
    Mnemonic,

    /**
     * A [Mnemonic] whose words came from a recovery code the device also holds. To
     * everything that reads `seed.dat` it is a phrase profile; the code is what a person
     * wrote down, and what the backup screen shows. See docs/recovery-code-v3.md.
     */
    RecoveryCode,

    /** A bare nostr secret. Nothing else can be derived from it. */
    NostrSecret,

    /**
     * A NIP-46 remote signer (e.g., Amber). The personal nsec never enters this device:
     * signing and NIP-44 operations run over kind:24133 RPC, while a separate device-local
     * seed derives ChillDKG / Inbox / Confederation host keys.
     */
    RemoteSigner,

    /** A bare nostr public key. Nothing can be signed, opened or derived from it. */
    NostrPublic,
}

/** A backup this device can show again: a phrase, or a code and the phrase it is. */
val IdentityKind.hasBackup: Boolean
    get() = this == IdentityKind.Mnemonic || this == IdentityKind.RecoveryCode

/**
 * The signing identity the app is running as -- or, for [IdentityKind.NostrPublic],
 * the identity it is looking at.
 *
 * This is what every consumer of "the active user" reads, in place of reaching
 * through the wallet -- `business.walletManager.keyManager.value.nostrPrivateKey()`
 * -- for a key that only some identities derive that way. Everything downstream of
 * the key is already independent of the seed: the notary and the sync pumps build
 * a quartz `KeyPair` from its bytes, the ChillDKG host key is a hash of it, and the
 * Marmot bundle password is `hash160` of it. None of them can tell where it came
 * from, and after this type none of them need to.
 *
 * [nostrPublicKey] is a field rather than a derivation because a read-only identity
 * has nothing to derive it from. The two checks in `init` keep the field and the key
 * from disagreeing, which a data class would otherwise happily allow; [signing] and
 * [readOnly] are the two ways to get one built without tripping them.
 *
 * @param id keys the per-identity preference files and the wallet metadata. For a
 *   [IdentityKind.Mnemonic] identity it is the hash160 of the node id, as it always
 *   was; for the two bare kinds it is the hash160 of the x-only public key
 *   ([toWalletId]) -- the *same* id whether the device holds the secret or only the
 *   public key, which is what lets a read-only identity become a signing one and keep
 *   its preferences. Same shape as a wallet's, so nothing downstream can tell the
 *   kinds apart by the id -- the kind is here, where it can be asked.
 * @param nostrPrivateKey null only for [IdentityKind.NostrPublic].
 */
data class Identity(
    val id: WalletId,
    val kind: IdentityKind,
    /**
     * X-only, hex -- the form every nostr call site wants.
     *
     * Not `publicKey().toHex()`: that is the 33-byte compressed encoding, sixty-six
     * hex characters, and it is what the library's own `nostrPublicKey()` returns.
     * Nostr keys are the 32-byte x coordinate.
     */
    val nostrPublicKey: HexKey,
    val nostrPrivateKey: PrivateKey?,
    val userPrefs: UserPrefs,
    val internalPrefs: InternalPrefs,
    /** Active NIP-46 signer, non-null only for [IdentityKind.RemoteSigner]. */
    val remoteSigner: NostrSigner? = null,
    /** Persisted NIP-46 pairing & device-local host-key seed, non-null only for [IdentityKind.RemoteSigner]. */
    val remoteSignerConfig: RemoteSignerConfig? = null,
    /** A recovered host seed retained when a remote identity becomes a local one. */
    val hostKeySeedOverride: ByteArray? = null,
) {
    private val localSigner: NostrSigner? = nostrPrivateKey?.let {
        NostrSignerInternal(KeyPair(privKey = it.value.toByteArray()))
    }

    /**
     * Unified suspending Nostr signer for this identity: local for [IdentityKind.Mnemonic] and
     * [IdentityKind.NostrSecret], NIP-46 remote for [IdentityKind.RemoteSigner], null for
     * [IdentityKind.NostrPublic].
     */
    val signer: NostrSigner? get() = localSigner ?: remoteSigner

    /**
     * 32-byte secret seed used to derive ChillDKG, NIP-4E inbox DKG, and confederation host keys.
     *
     * For local identities this defaults to the raw nostr private key bytes (preserving
     * deterministic recovery with existing Giza and Bennu backups), with an explicit recovered
     * override when a remote identity becomes local. For [IdentityKind.RemoteSigner] it is a
     * separate device-local 32-byte seed stored in `remote-signers.dat`.
     */
    val hostKeySeed: ByteArray? get() = hostKeySeedOverride ?: nostrPrivateKey?.value?.toByteArray() ?: remoteSignerConfig?.hostKeySeed

    /** Whether the device holds the personal secret key locally (as opposed to delegating to a remote signer). */
    val hasLocalSecret: Boolean get() = nostrPrivateKey != null

    /**
     * Device-group linking is available for any signing identity (local recovery-phrase/nsec or
     * NIP-46/NIP-55 remote signer), never read-only [IdentityKind.NostrPublic] identities.
     */
    val supportsDeviceGroups: Boolean get() = kind != IdentityKind.NostrPublic && signer != null

    /**
     * What the notary, the pumps and every write entrance ask.
     *
     * True for local signing keys and for [IdentityKind.RemoteSigner]; false only for
     * [IdentityKind.NostrPublic].
     */
    val canSign: Boolean get() = signer != null

    /**
     * Public-key-bearing [KeyPair] for APIs that still take a [KeyPair] (with `privKey` null for
     * read-only and remote-signer identities).
     */
    fun toKeyPair(): KeyPair = KeyPair(
        privKey = nostrPrivateKey?.value?.toByteArray(),
        pubKey = nostrPublicKey.hexToByteArray(),
    )

    init {
        when (kind) {
            IdentityKind.Mnemonic,
            IdentityKind.RecoveryCode,
            IdentityKind.NostrSecret -> {
                require(nostrPrivateKey != null) {
                    "identity kind $kind and its key disagree about whether there is one"
                }
                require(remoteSigner == null && remoteSignerConfig == null) {
                    "local identity kind $kind cannot carry a remote signer"
                }
                require(nostrPrivateKey.nostrPublicKeyHex() == nostrPublicKey) {
                    "identity key does not derive the public key it was given"
                }
            }
            IdentityKind.RemoteSigner -> {
                require(nostrPrivateKey == null) {
                    "remote signer identity must not carry a local personal private key"
                }
                require(remoteSigner != null && remoteSignerConfig != null) {
                    "remote signer identity requires both a signer and its configuration"
                }
                require(hostKeySeedOverride == null) {
                    "a remote identity takes its host seed from its remote configuration"
                }
                require(remoteSignerConfig.userPublicKey == nostrPublicKey && remoteSigner.pubKey == nostrPublicKey) {
                    "remote signer public key disagrees with identity public key"
                }
            }
            IdentityKind.NostrPublic -> {
                require(nostrPrivateKey == null && remoteSigner == null && remoteSignerConfig == null && hostKeySeedOverride == null) {
                    "identity kind $kind and its key disagree about whether there is one"
                }
            }
        }
    }

    /** The key must never reach a log. `data class` would print it. */
    override fun toString(): String = "Identity(id=$id, kind=$kind, key=<redacted>)"

    companion object {
        /** An identity that holds its secret: the public key is derived, never supplied. */
        fun signing(
            id: WalletId,
            kind: IdentityKind,
            nostrPrivateKey: PrivateKey,
            userPrefs: UserPrefs,
            internalPrefs: InternalPrefs,
            hostKeySeed: ByteArray? = null,
        ): Identity {
            require(
                kind == IdentityKind.Mnemonic ||
                    kind == IdentityKind.RecoveryCode ||
                    kind == IdentityKind.NostrSecret
            ) {
                "a $kind identity has no local personal secret to sign with"
            }
            return Identity(
                id = id,
                kind = kind,
                nostrPublicKey = nostrPrivateKey.nostrPublicKeyHex(),
                nostrPrivateKey = nostrPrivateKey,
                userPrefs = userPrefs,
                internalPrefs = internalPrefs,
                hostKeySeedOverride = hostKeySeed,
            )
        }

        /** An identity backed by a NIP-46 remote signer (e.g., Amber) plus a device-local host-key seed. */
        fun remoteSigner(
            id: WalletId,
            config: RemoteSignerConfig,
            signer: NostrSigner,
            userPrefs: UserPrefs,
            internalPrefs: InternalPrefs,
        ): Identity = Identity(
            id = id,
            kind = IdentityKind.RemoteSigner,
            nostrPublicKey = config.userPublicKey,
            nostrPrivateKey = null,
            userPrefs = userPrefs,
            internalPrefs = internalPrefs,
            remoteSigner = signer,
            remoteSignerConfig = config,
        )

        /** An identity the device holds only the public key of. No secret. */
        fun readOnly(
            id: WalletId,
            nostrPublicKey: HexKey,
            userPrefs: UserPrefs,
            internalPrefs: InternalPrefs,
        ): Identity = Identity(
            id = id,
            kind = IdentityKind.NostrPublic,
            nostrPublicKey = nostrPublicKey,
            nostrPrivateKey = null,
            userPrefs = userPrefs,
            internalPrefs = internalPrefs,
        )
    }
}

/**
 * The one place a quartz [KeyPair] is built from an identity.
 *
 * With a secret, quartz recomputes the public key from it and the second argument is a
 * cross-check. Without one it is quartz's read-only constructor, which its own source
 * comments as "this is a read-only account". What it must never be is
 * `KeyPair(privKey = null)` with nothing else: that is quartz's *make me a new key*, and
 * a read-only pair forwarded into it would try to open the user's gift wraps with a key
 * nobody has, fail, and look in the logs like a decryption failure. This helper exists so
 * that the trap has one place to be avoided.
 */
fun Identity.toKeyPair(): KeyPair = KeyPair(
    privKey = nostrPrivateKey?.value?.toByteArray(),
    pubKey = nostrPublicKey.hexToByteArray(),
)

/**
 * The [WalletId] of an identity that has no node id to hash.
 *
 * `WalletId(nodeId: PublicKey)` is the hash160 of the compressed node key; this is
 * the hash160 of the x-only nostr key. The two are over different keys -- the node
 * key sits at `m/50'/0'`, the nostr key at `m/44'/1237'/...` -- so a mnemonic wallet
 * and its own nostr identity would never share an id even if both were registered.
 * Which is exactly why a duplicate has to be caught by public key instead.
 */
fun XonlyPublicKey.toWalletId(): WalletId =
    WalletId(Crypto.hash160(value).byteVector().toHex())
