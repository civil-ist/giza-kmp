package mobi.giza.compose.identity

import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.data.UserWallet
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.security.NostrCredential
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/**
 * The merged list the startup screen reads, and the one derivation it rests on.
 *
 * The vector is NIP-06's own: twelve words, the key at `m/44'/1237'/0'/0/0`, and the
 * x-only public key. It pins that a wallet's `nostrPublicKey` is the same key an nsec
 * import of that wallet's nostr secret would produce -- which is what attaches a seed
 * to its credential, and what the duplicate check in `IdentityWriter` compares.
 */
class StoredIdentityJvmTest {

    private val words = "leader monkey parrot ring guide accident before fence cannon height naive bean".split(" ")
    private val nip06PrivateKey = PrivateKey(ByteVector32("7f7ff03d123792d6ac594bfa67bf6d0c0ab55b6b1fdb6249303fe861f1ccba9a"))
    private val nip06PublicKey = "17162c921dc4d2518f9a101db33695df1afb56ab82f5ff3e5da6eec3ca5cd917"

    private val wallet = UserWallet(
        walletId = WalletId("ab".repeat(20)),
        nodeId = "02" + "cd".repeat(32),
        words = words,
    )
    private val bareKey = PrivateKey(ByteVector32("02".repeat(32)))
    private val readOnlyKey = PrivateKey(ByteVector32("03".repeat(32))).publicKey().xOnly().value.toHex()

    @Test
    fun `a wallet's nostr key is the NIP-06 derivation of its words`() {
        assertEquals(nip06PublicKey, StoredIdentity.nostrPublicKeyOf(words))
        assertEquals(nip06PublicKey, StoredIdentity.nostrSecret(nip06PrivateKey).nostrPublicKey)
    }

    @Test
    fun `both stores land in one map, each under its own id`() {
        val merged = StoredIdentity.merge(
            wallets = mapOf(wallet.walletId to wallet),
            credentials = mapOf(
                nip06PublicKey to NostrCredential.Secret(nip06PrivateKey),
                bareKey.publicKey().xOnly().value.toHex() to NostrCredential.Secret(bareKey),
                readOnlyKey to NostrCredential.Public,
            ),
        )

        assertEquals(3, merged.size)
        val mnemonic = assertIs<StoredIdentity.Mnemonic>(merged[wallet.walletId])
        assertEquals(nip06PublicKey, mnemonic.nostrPublicKey)
        assertEquals(nip06PrivateKey, mnemonic.privateKey, "the credential's key, not a derivation")
        assertEquals(IdentityKind.Mnemonic, mnemonic.kind)

        val secret = assertIs<StoredIdentity.NostrSecret>(merged[bareKey.publicKey().xOnly().toWalletId()])
        assertEquals(IdentityKind.NostrSecret, secret.kind)
        assertEquals(40, secret.id.nodeIdHash.length, "same shape as a wallet's id")
        assertNotEquals(wallet.walletId, secret.id)

        val public = assertIs<StoredIdentity.NostrPublic>(merged[readOnlyKey.toXonlyPublicKey().toWalletId()])
        assertEquals(IdentityKind.NostrPublic, public.kind)
        assertEquals(readOnlyKey, public.nostrPublicKey)
    }

    /** The id a read-only identity gets is the one its secret would get, so an upgrade keeps it. */
    @Test
    fun `a public key and its secret get the same id`() {
        assertEquals(
            StoredIdentity.nostrSecret(bareKey).id,
            StoredIdentity.nostrPublic(bareKey.publicKey().xOnly().value.toHex()).id,
        )
    }

    /**
     * The normal state of a wallet since docs/multiple-profiles.md: its key is a secret
     * in the credentials file, and the seed is attached to that entry. Listed once, under
     * the wallet's id, with the credential's key -- not twice under two ids, which is what
     * this map held before the credentials file was the list of profiles.
     */
    @Test
    fun `a secret whose key a seed derives is listed once, as the wallet, with the credential's key`() {
        val merged = StoredIdentity.merge(
            wallets = mapOf(wallet.walletId to wallet),
            credentials = mapOf(nip06PublicKey to NostrCredential.Secret(nip06PrivateKey)),
        )

        assertEquals(1, merged.size)
        val mnemonic = assertIs<StoredIdentity.Mnemonic>(merged[wallet.walletId])
        assertEquals(nip06PrivateKey, mnemonic.privateKey)
        assertEquals(wallet, mnemonic.userWallet)
    }

    /**
     * The state a device from before the repair is in, and the one a failed repair
     * leaves: the seed is listed anyway, with its key derived from the words, so that a
     * missing entry never hides a wallet.
     */
    @Test
    fun `a seed with no credential is listed with its key derived`() {
        val merged = StoredIdentity.merge(
            wallets = mapOf(wallet.walletId to wallet),
            credentials = emptyMap(),
        )

        assertEquals(1, merged.size)
        val mnemonic = assertIs<StoredIdentity.Mnemonic>(merged[wallet.walletId])
        assertEquals(nip06PrivateKey, mnemonic.privateKey)
        assertEquals(nip06PublicKey, mnemonic.nostrPublicKey)
    }

    /**
     * A public entry for a key a seed derives is the state the seed writer's two-file
     * upgrade leaves if it dies between its writes, and the one the repair upgrades at
     * the next listing. Until then the wallet is listed by derivation, and the public
     * entry is not listed at all: one npub, once.
     */
    @Test
    fun `a public key a seed already derives is listed as the wallet only`() {
        val merged = StoredIdentity.merge(
            wallets = mapOf(wallet.walletId to wallet),
            credentials = mapOf(nip06PublicKey to NostrCredential.Public),
        )

        assertEquals(1, merged.size)
        val mnemonic = assertIs<StoredIdentity.Mnemonic>(merged[wallet.walletId])
        assertEquals(nip06PrivateKey, mnemonic.privateKey)
    }

    @Test
    fun `a key filed under a public key it does not derive is dropped`() {
        val merged = StoredIdentity.merge(
            wallets = emptyMap(),
            credentials = mapOf(nip06PublicKey to NostrCredential.Secret(bareKey)),
        )

        assertEquals(emptyMap(), merged)
    }

    @Test
    fun `the nsec form and the hex form name the same key`() {
        assertEquals(nip06PublicKey.toXonlyPublicKey().value.toHex(), nip06PublicKey)
    }

    // --- recovery codes (docs/recovery-code-v3.md, Phase 4) ---

    private val code = (mobi.giza.compose.identity.recoverycode.RecoveryCode.parse("LBZC-MYTK-E9P3-7C7B-AHJN-KX79-22CY-WAY7-K7QZ")
        as mobi.giza.compose.identity.recoverycode.RecoveryCode.Parse.Valid).code
    private val codeWords = mobi.giza.compose.identity.recoverycode.RecoveryCodeKeys.words(code)
    private val codeWallet = UserWallet(walletId = PhraseKeys.profileId(codeWords), nodeId = "", words = codeWords)

    @Test
    fun `a seed whose code derives its words is listed as a recovery code`() {
        val merged = StoredIdentity.merge(
            wallets = mapOf(codeWallet.walletId to codeWallet, wallet.walletId to wallet),
            credentials = emptyMap(),
            codes = mapOf(codeWallet.walletId to code),
        )

        assertEquals(2, merged.size)
        val coded = assertIs<StoredIdentity.RecoveryCode>(merged[codeWallet.walletId])
        assertEquals(code, coded.code)
        assertEquals(IdentityKind.RecoveryCode, coded.kind)
        assertEquals(StoredIdentity.nostrPublicKeyOf(codeWords), coded.nostrPublicKey)
        assertIs<StoredIdentity.Mnemonic>(merged[wallet.walletId])
    }

    /** Two files that disagree: the words are what every build reads, so the words win. */
    @Test
    fun `a code that does not derive the words beside it is dropped, and the phrase stays`() {
        val merged = StoredIdentity.merge(
            wallets = mapOf(wallet.walletId to wallet),
            credentials = emptyMap(),
            codes = mapOf(wallet.walletId to code),
        )

        assertIs<StoredIdentity.Mnemonic>(merged[wallet.walletId])
    }

    @Test
    fun `a code with no seed attaches to nothing`() {
        val merged = StoredIdentity.merge(
            wallets = emptyMap(),
            credentials = mapOf(bareKey.publicKey().xOnly().value.toHex() to NostrCredential.Secret(bareKey)),
            codes = mapOf(codeWallet.walletId to code),
        )

        assertEquals(1, merged.size)
        assertIs<StoredIdentity.NostrSecret>(merged.values.single())
    }

    @Test
    fun `a stored code that does not parse is ignored`() {
        val parsed = StoredIdentity.parseCodes(
            mapOf(
                codeWallet.walletId to code.canonical,
                WalletId("12".repeat(20)) to "not a code",
                WalletId("34".repeat(20)) to "LBZC-MYTK-E9P3-7C7B-AHJN-KX79-22CY-WAY7-K7QA",
            )
        )

        assertEquals(mapOf(codeWallet.walletId to code), parsed)
    }

    @Test
    fun `a remote signer gets the same id as its public key and secret, and sits between them in precedence`() {
        val remoteConfig = RemoteSignerConfig(
            userPublicKey = readOnlyKey,
            remoteSignerPublicKey = bareKey.publicKey().xOnly().value.toHex(),
            relays = listOf("wss://relay.twentyone.ist"),
            clientPrivateKey = PrivateKey(ByteVector32("04".repeat(32))),
            hostKeySeed = ByteArray(32) { 0x05 },
        )

        assertEquals(
            StoredIdentity.nostrPublic(readOnlyKey).id,
            StoredIdentity.remoteSigner(remoteConfig).id,
        )

        // Remote signer takes precedence over read-only public entry for the same pubkey.
        val upgradedFromPublic = StoredIdentity.merge(
            wallets = emptyMap(),
            credentials = mapOf(readOnlyKey to NostrCredential.Public),
            remoteSigners = mapOf(readOnlyKey to remoteConfig),
        )
        assertEquals(1, upgradedFromPublic.size)
        val remote = assertIs<StoredIdentity.RemoteSigner>(upgradedFromPublic.values.single())
        assertEquals(IdentityKind.RemoteSigner, remote.kind)
        assertEquals(remoteConfig, remote.config)

        // Local secret takes precedence over remote signer for the same pubkey.
        val barePub = bareKey.publicKey().xOnly().value.toHex()
        val bareRemote = remoteConfig.copy(userPublicKey = barePub)
        val overriddenBySecret = StoredIdentity.merge(
            wallets = emptyMap(),
            credentials = mapOf(barePub to NostrCredential.Secret(bareKey)),
            remoteSigners = mapOf(barePub to bareRemote),
        )
        assertEquals(1, overriddenBySecret.size)
        assertIs<StoredIdentity.NostrSecret>(overriddenBySecret.values.single())

        // Wallet seed takes precedence over remote signer for the same pubkey.
        val walletRemote = remoteConfig.copy(userPublicKey = nip06PublicKey)
        val overriddenByWallet = StoredIdentity.merge(
            wallets = mapOf(wallet.walletId to wallet),
            credentials = emptyMap(),
            remoteSigners = mapOf(nip06PublicKey to walletRemote),
        )
        assertEquals(1, overriddenByWallet.size)
        assertIs<StoredIdentity.Mnemonic>(overriddenByWallet.values.single())
    }
}
