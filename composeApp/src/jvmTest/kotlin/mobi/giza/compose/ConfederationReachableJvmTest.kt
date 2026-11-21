package mobi.giza.compose

import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.crypto.confederation.Confederation
import fr.acinq.bitcoin.crypto.confederation.ConfederationTweak
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * That bitcoin-kmp's confederation API reaches Giza, and that the native library Giza loads has
 * the module in it (docs/confederation-submodule-update.md, Phase 4).
 *
 * A compile only proves the classes are on the classpath. A libsecp256k1 built from an older
 * secp256k1-zkp compiles just the same and fails at the first call, with an
 * UnsatisfiedLinkError -- here, rather than in whatever first needs a confederation.
 *
 * This is not a ceremony and nothing in the app calls it. [Confederation.dkgLocal] and
 * [Confederation.signLocal] run every role in one process, holding every host key and every
 * share: upstream's test harness, because the distributed rounds are not public at the pinned
 * native revision. The module is experimental and unaudited. Seeds are fixed so a failure
 * reproduces; a real caller would use fresh randomness.
 */
class ConfederationReachableJvmTest {

    private val roster = ConfederationFixture.roster
    private val hostSecrets = ConfederationFixture.hostSecrets
    private val dkg = ConfederationFixture.dkg
    private val selection = ConfederationFixture.selection
    private fun seed(tag: Int, i: Int) = ConfederationFixture.seed(tag, i)

    @Test
    fun `the roster is the vectors' roster`() {
        assertEquals(ByteVector32("7cae865ba55ff2433a59cbc25795f6a2b968694daf2c8ecc8980e3ed584c4973"), roster.hash)
        assertEquals(9, roster.roleIds.size)
        assertEquals(9, dkg.shares.size)
    }

    @Test
    fun `a confederation key signs and the signature verifies`() {
        val message = seed(0x99, 0)
        val sig = Confederation.signLocal(dkg.keyState, dkg.shares, hostSecrets, selection, emptyList(), seed(0x7a, 0), message).right!!
        assertTrue(Crypto.verifySignatureSchnorr(message, sig, dkg.keyState.publicKey))
    }

    @Test
    fun `a taproot tweak signs for the P2TR output key and not the internal key`() {
        val internalKey = dkg.keyState.publicKey
        val tapTweak = Crypto.TaprootTweak.KeyPathTweak
        val message = seed(0x99, 1)
        val sig = Confederation.signLocal(
            dkg.keyState, dkg.shares, hostSecrets, selection,
            listOf(ConfederationTweak.taproot(internalKey, tapTweak)), seed(0x7a, 1), message,
        ).right!!
        assertTrue(Crypto.verifySignatureSchnorr(message, sig, internalKey.outputKey(tapTweak).first))
        assertFalse(Crypto.verifySignatureSchnorr(message, sig, internalKey))
    }
}
