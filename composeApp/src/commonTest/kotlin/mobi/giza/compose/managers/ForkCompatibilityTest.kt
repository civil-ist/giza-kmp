package mobi.giza.compose.managers

import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Chain
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.byteVector32
import fr.acinq.secp256k1.Hex
import mobi.giza.compose.identity.StoredIdentity
import fr.acinq.lightning.crypto.LocalKeyManager
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.managers.NodeParamsManager
import fr.acinq.bitcoin.MnemonicCode
import fr.acinq.bitcoin.byteVector
import mobi.giza.compose.nostr.wallet.MemberWalletRequestEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Giza derives what Bennu derives (docs/giza-rebrand.md, Phase 8).
 *
 * The fork kept every derivation tag it found -- `mantra/` and the twelve `bennu/` --
 * because a Bennu peer and a Giza peer have to land on the same keys: in one group, in one
 * key ceremony, and for a Bennu seed restored in Giza. Those tags look like brand strings,
 * and the next sweep for a name is how they would change. Each one is pinned here, through
 * the public function that hashes it, so that a renamed tag fails a test instead of
 * silently moving a group's coins.
 *
 * The vectors were computed by this tree, whose derivation code is Bennu's at `4e106fb5`
 * line for line (the fork changed packages and comments in those files, nothing else).
 * Some are also pinned elsewhere -- GroupWalletDerivationTest and GuardianDerivationTest
 * freeze their own tags -- and this file is the one place that says why every one of
 * them must also match Bennu.
 */
class ForkCompatibilityTest {
    private fun key(seed: Long): PrivateKey =
        PrivateKey(ByteVector32(Hex.decode(seed.toString(16).padStart(64, '0'))))

    private val threshold = key(0x91fa).publicKey().toString()
    private val room = "00".repeat(31) + "2a"
    private val ceremony = ByteVector32("11".repeat(32))

    // mantra/chilldkg/host-key/v1
    @Test
    fun `chilldkg host key`() {
        assertEquals(
            PINNED_HOST_KEY,
            ChillDkgRitualManager.deriveHostPublicKey(key(0x5eed).value.toByteArray()).toString(),
        )
    }

    // mantra/shared-key/tweak/v1
    @Test
    fun `shared key tweak at the marmot admin path`() {
        assertEquals(PINNED_SHARED_KEY, SharedKeyDerivation.derive(threshold).hex)
    }

    // bennu/group-lightning/basepoints/v1
    @Test
    fun `group lightning basepoints`() {
        val basepoints = GroupLightningDerivation.basepoints(threshold, Chain.Mainnet, 0L)
        assertEquals(PINNED_PAYMENT_BASEPOINT, basepoints.payment.publicKey.toString())
        assertEquals(PINNED_DELAYED_BASEPOINT, basepoints.delayedPayment.publicKey.toString())
    }

    // bennu/iceberg/pool/v1
    @Test
    fun `iceberg pool label`() {
        assertEquals(PINNED_POOL_LABEL, GroupLightningCoSigner.poolLabel(threshold, 7L).toHex())
    }

    // bennu/iceberg-dkg/session/v1, …/contribution/v1, …/commit/v1 and …/seed/v1
    @Test
    fun `iceberg dkg session, contribution, commitment and seed`() {
        val params = IcebergDkg.Params.of(2, listOf(key(1).publicKey(), key(2).publicKey(), key(3).publicKey(), key(4).publicKey()), ceremony)
        assertEquals(PINNED_ICEBERG_SESSION, params.sessionId.toHex())
        val root = ByteVector32("22".repeat(32))
        // The first seed participant 1 holds, and the contributions of everyone who holds it.
        val rank = params.heldRanks(1).first()
        val contribution = IcebergDkg.contribution(params, 1, root, rank)
        assertEquals(PINNED_ICEBERG_CONTRIBUTION, contribution.toHex())
        assertEquals(PINNED_ICEBERG_COMMITMENT, IcebergDkg.commitment(params, 1, rank, contribution).toHex())
        val contributions = params.holders(params.subsets[rank]).map { IcebergDkg.contribution(params, it, root, rank) }
        assertEquals(PINNED_ICEBERG_SEED, IcebergDkg.seed(params, rank, contributions).toHex())
    }

    // bennu/iceberg-dkg/transcript/v1
    @Test
    fun `iceberg dkg transcript`() {
        val params = IcebergDkg.Params.of(2, listOf(key(1).publicKey(), key(2).publicKey(), key(3).publicKey(), key(4).publicKey()), ceremony)
        val root = ByteVector32("22".repeat(32))
        val commitments = (1..4).associateWith { IcebergDkg.round1(params, it, root) }
        assertEquals(PINNED_ICEBERG_TRANSCRIPT, IcebergDkg.transcriptHash(params, commitments).toHex())
    }

    // bennu/member-wallet/id/v1 and bennu/member-wallet/possession/v1
    @Test
    fun `member wallet id and possession message`() {
        val walletKey = key(0x3a11e7).publicKey()
        assertEquals(PINNED_MEMBER_WALLET_ID, MemberWalletDerivation.walletId(walletKey))
        assertEquals(
            PINNED_POSSESSION_MESSAGE,
            MemberWalletRequestEvent.possessionMessage(key(0xa11ce).publicKey().xOnly().value.toHex(), room, walletKey, Chain.Mainnet).toHex(),
        )
    }

    // bennu/group-wallet/account/v1, bennu/group-wallet/guardian/v1 and …/guardian/child/v1
    @Test
    fun `group wallet account and guardian root`() {
        assertEquals(PINNED_GROUP_ADDRESS, GroupWalletDerivation.derive(GroupWalletDerivation.account(threshold, Chain.Mainnet), GroupWalletDerivation.RECEIVE, 0L).address(Chain.Mainnet))
        assertEquals(PINNED_GUARDIAN_ROOT, GuardianDerivation.root(threshold).publicKey.toString())
        assertEquals(PINNED_GUARDIAN_CHILD_INDEX, GuardianDerivation.childIndex(room))
    }

    // NIP-06's own test vector, and the id this app files a recovery phrase's profile under.
    //
    // Pinned through the code docs/giza-wallet-removal.md Phase 6 replaces: lightning-kmp's
    // LocalKeyManager, which derives the nostr key at m/44'/1237'/0'/0/0 and the node key the
    // id is the hash160 of. Phase 6 derives both without it, and has to land on these values
    // byte for byte -- a different npub is a different person, and a different id loses the
    // profile's preference files without a word.
    @Test
    fun `a recovery phrase's npub, profile id and host key`() {
        val words = PHRASE.split(" ")
        val secret = StoredIdentity.nostrPrivateKeyOf(words)
        assertEquals(PINNED_PHRASE_SECRET, secret.value.toHex())
        assertEquals(PINNED_PHRASE_NPUB, StoredIdentity.nostrPublicKeyOf(words))
        val nodeId = LocalKeyManager(
            seed = MnemonicCode.toSeed(words, "").byteVector(),
            chain = NodeParamsManager.chain,
            remoteSwapInExtendedPublicKey = NodeParamsManager.remoteSwapInXpub,
        ).nodeKeys.nodeKey.publicKey
        assertEquals(PINNED_PHRASE_PROFILE_ID, WalletId(nodeId).nodeIdHash)
        assertEquals(PINNED_PHRASE_HOST_KEY, ChillDkgRitualManager.deriveHostPublicKey(secret.value.toByteArray()).toString())
    }

    companion object {
        /** NIP-06's test vector: https://github.com/nostr-protocol/nips/blob/master/06.md */
        const val PHRASE = "leader monkey parrot ring guide accident before fence cannon height naive bean"
        const val PINNED_PHRASE_SECRET = "7f7ff03d123792d6ac594bfa67bf6d0c0ab55b6b1fdb6249303fe861f1ccba9a"
        const val PINNED_PHRASE_NPUB = "17162c921dc4d2518f9a101db33695df1afb56ab82f5ff3e5da6eec3ca5cd917"
        const val PINNED_PHRASE_PROFILE_ID = "c0d0687be5cc7bb9cf053697868bdbcdbc1c0530"
        const val PINNED_PHRASE_HOST_KEY = "03b93ca2ea2bac313457180953bbede99450d59ce01916e98d42df09fdabbbe83f"
        const val PINNED_HOST_KEY = "028871ab105eac8812fa7aab4b9110ad20b5dcfba9f65271431dcb417258da08af"
        const val PINNED_SHARED_KEY = "5eb33e9c2a5a90ae4d273b687eb1265f8b79c2bcee28f9ae9dc44dba6e788444"
        const val PINNED_PAYMENT_BASEPOINT = "02973930314ffd75c72fc909bc0b3586b7f2f1196d6423281a24eec32671f3b510"
        const val PINNED_DELAYED_BASEPOINT = "02531089bc88fe949dc54394b8bbb7db2439cb2865495bd239b4ecf0264904a270"
        const val PINNED_POOL_LABEL = "9490bb167e551d6e247329d60392e0e9b127c978e9b3a89bd4ddbcb2c2f17b99"
        const val PINNED_ICEBERG_SESSION = "fba343265271b4c2ee52d54cf4ea99963ae7205333e36b92af81d9d43aaaceed"
        const val PINNED_ICEBERG_CONTRIBUTION = "bd11ce00c8d1a1a825395cd32116e606cba857644e7ef2823b03fedbba362360"
        const val PINNED_ICEBERG_COMMITMENT = "ee2b1e4e0a92d2d2722a9149bb8f0487e2dc75d4cd9d76a9510a3e60153c960e"
        const val PINNED_ICEBERG_SEED = "d68eeef4eafd2581b55e74e59eb7f6872b0aafd2afe12d3baf6d837fa916d755"
        const val PINNED_ICEBERG_TRANSCRIPT = "a0e23009ad3462804bfef145de94ad23901bf188f6ea9a259a30e3db00509316"
        const val PINNED_MEMBER_WALLET_ID = "2282987a87614b622a25500102158d65ed01165919f98bc372aa3d39c828d5db"
        const val PINNED_POSSESSION_MESSAGE = "43a8cc800f2205edb6384d2758e53b40692859524255449521036f11cdca3396"
        const val PINNED_GROUP_ADDRESS = "bc1paul0w26tuf9sm75htghayux7xf6vep4zsqrrm0sysawghqjkdm9smddcqp"
        const val PINNED_GUARDIAN_ROOT = "03be02bea3b2feeb8d104c537db973f062211c89a2b82a0d2f9789184c260cbab4"
        const val PINNED_GUARDIAN_CHILD_INDEX = 1976210374L
    }
}
