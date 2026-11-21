package mobi.giza.compose

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.crypto.confederation.Confederation
import fr.acinq.bitcoin.crypto.confederation.ConfederationBroadcast
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkg
import fr.acinq.bitcoin.crypto.confederation.ConfederationSignerSelection
import fr.acinq.bitcoin.crypto.confederation.ConfederationSigning
import fr.acinq.bitcoin.crypto.confederation.ConfederationSigningSession
import fr.acinq.bitcoin.crypto.confederation.ConfederationTweak
import mobi.giza.compose.managers.SharedKeyDerivation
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
 * Nothing in the app calls it yet. [Confederation.dkgLocal] and [Confederation.signLocal] run
 * every role in one process, holding every host key and every share: upstream's test harness.
 * The last test runs the same protocols the way a ceremony will, through [ConfederationDkg] and
 * [ConfederationSigning], one role at a time with only bytes between them -- the distributed
 * rounds docs/confederation-upstream.md made public. The module is experimental and unaudited.
 * Seeds are fixed so a failure reproduces; a real caller would use fresh randomness.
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
        val sig = Confederation.signLocal(dkg.keyState, dkg.shares, hostSecrets, selection, emptyList(), seed(0x7a, 0), message, ConfederationFixture.nonces(0x7a)).right!!
        assertTrue(Crypto.verifySignatureSchnorr(message, sig, dkg.keyState.publicKey))
    }

    @Test
    fun `a taproot tweak signs for the P2TR output key and not the internal key`() {
        val internalKey = dkg.keyState.publicKey
        val tapTweak = Crypto.TaprootTweak.KeyPathTweak
        val message = seed(0x99, 1)
        val sig = Confederation.signLocal(
            dkg.keyState, dkg.shares, hostSecrets, selection,
            listOf(ConfederationTweak.taproot(internalKey, tapTweak)), seed(0x7a, 1), message, ConfederationFixture.nonces(0x7b),
        ).right!!
        assertTrue(Crypto.verifySignatureSchnorr(message, sig, internalKey.outputKey(tapTweak).first))
        assertFalse(Crypto.verifySignatureSchnorr(message, sig, internalKey))
    }

    @Test
    fun `three groups make a key one role at a time and sign as their room`() {
        // The DKG: each role on its own device, the coordinator relaying bytes.
        val sessionSeed = seed(0x5f, 0)
        val roles = roster.roleIds
        val dealings = roles.withIndex().associate { (i, role) ->
            role to ConfederationDkg.participantStep1(roster, role, hostSecrets.getValue(role), seed(0xd1, i), sessionSeed).right!!
        }
        val broadcast = ConfederationDkg.coordinatorStep1(roster, sessionSeed, dealings).right!!.broadcast!!
        val step2 = roles.associateWith { role ->
            ConfederationDkg.participantStep2(roster, role, hostSecrets.getValue(role), sessionSeed, dealings.getValue(role).record, ConfederationBroadcast(ByteVector(broadcast.toByteArray()))).right!!
        }
        val keyState = step2.getValue(roles[0]).keyState!!
        val authorizations = ConfederationDkg.evidenceList(roster, step2.mapValues { it.value.authorization!! }).right!!
        val acknowledgments = ConfederationDkg.evidenceList(
            roster,
            roles.associateWith { role ->
                ConfederationDkg.participantAcknowledge(roster, role, hostSecrets.getValue(role), step2.getValue(role).transitionHash!!, authorizations).right!!.acknowledgment!!
            },
        ).right!!
        val genesis = ConfederationDkg.coordinatorFinalize(ConfederationDkg.deriveKeyState(roster, broadcast).right!!, authorizations, acknowledgments).right!!.genesis!!
        val shares = roles.withIndex().associate { (i, role) ->
            role to ConfederationDkg.participantFinalize(genesis, keyState, role, hostSecrets.getValue(role), dealings.getValue(role).record, broadcast, seed(0x43, i)).right!!.share
        }

        // Signing as the room: all three groups, two admins each, under the room path's tweaks.
        val thresholdPublicKey = "02" + keyState.publicKey.value.toHex()
        val room = SharedKeyDerivation.derive(thresholdPublicKey)
        val selection = ConfederationSignerSelection(mapOf(0u to setOf(0u, 1u), 1u to setOf(1u, 2u), 2u to setOf(0u, 2u)))
        val session = ConfederationSigningSession.create(keyState, seed(0x7c, 0), selection, room.tweaks.map { ConfederationTweak(it, isXonly = true) }).right!!
        val message = seed(0x99, 3)
        val signers = session.signers.withIndex().map { (i, role) ->
            val own = ConfederationSigningSession.create(keyState, session.sessionId, selection, session.tweaks).right!!
            assertTrue(own.check(session.dSign))
            ConfederationSigning.generateNonce(own, role, shares.getValue(role), seed(0x4e, i)).right!!
        }
        val transcript = ConfederationSigning.transcript(session, signers.associate { it.role to it.publicNonce }).right!!
        val certificate = ConfederationSigning.certificate(
            session, transcript, message,
            signers.associate { it.role to ConfederationSigning.confirm(it, transcript, message, hostSecrets.getValue(it.role)).right!! },
        ).right!!
        val partials = signers.associate { it.role to ConfederationSigning.sign(it, shares.getValue(it.role), transcript, message, certificate).right!! }
        val groupPartials = session.groups.associateWith { g ->
            ConfederationSigning.aggregateGroup(session, transcript, message, certificate, g, partials.filterKeys { it.groupId == g }).right!!
        }
        val sig = ConfederationSigning.aggregate(session, transcript, message, certificate, groupPartials).right!!

        assertEquals(SharedKeyDerivation.marmotGroupId(thresholdPublicKey), room.hex)
        assertTrue(Crypto.verifySignatureSchnorr(message, sig, room.publicKey))
        assertFalse(Crypto.verifySignatureSchnorr(message, sig, keyState.publicKey))
        signers.forEach { assertTrue(it.isSpent) }
    }
}
