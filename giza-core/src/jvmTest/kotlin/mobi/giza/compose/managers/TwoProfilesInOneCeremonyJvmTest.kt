package mobi.giza.compose.managers

import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents

/**
 * One phone, two profiles, and a group both of them are in
 * (docs/two-profiles-in-one-group.md, D3). Ported from Mantra's test of the same name.
 *
 * A ceremony's id is minted by its coordinator and travels on every message, so it is
 * one string for every participant -- and two profiles on a phone are two participants.
 * While a `DkgSession` was keyed by that id alone there was one row for both: the
 * second profile found the first one's row on the proposal and ran the ritual out of
 * it, with the first one's host key and randomness, and in the end its share.
 *
 * A founding ceremony runs in a NIP-17 room, where no Welcome guards anything, so this
 * is where it matters most. Alice and Bob are signed in on one phone; Carol has her own.
 */
class TwoProfilesInOneCeremonyJvmTest {

    private suspend fun <T> threeMembersTwoOnOnePhone(block: suspend (CeremonyNetwork) -> T): T =
        CeremonyNetwork.nip17(size = 3, subject = "Two profiles, one group", onOneDevice = 2).use { block(it) }

    private val CeremonyNetwork.alice get() = devices[0]
    private val CeremonyNetwork.bob get() = devices[1]
    private val CeremonyNetwork.carol get() = devices[2]

    /** Alice opens it, and the proposal reaches the other two -- Bob on the same phone. */
    private suspend fun opened(network: CeremonyNetwork): DkgSession {
        assertSame(network.alice.db, network.bob.db, "the two profiles share one database")
        val session = network.propose(threshold = 2)
        network.deliver()
        return session
    }

    // ---- reads, as a profile ----------------------------------------------------------------------------------

    private suspend fun message(
        network: CeremonyNetwork,
        receiver: CeremonyNetwork.Device,
        sessionId: String,
        kind: Int,
        sender: CeremonyNetwork.Device,
    ): DkgParticipantMessage? =
        receiver.db.dkgSessionDao().getMessage(sessionId, receiver.publicKey, kind, sender.publicKey)

    private suspend fun count(receiver: CeremonyNetwork.Device, sessionId: String, kind: Int): Int =
        receiver.db.dkgSessionDao().countMessagesByKind(sessionId, receiver.publicKey, kind)

    // ---- the tests --------------------------------------------------------------------------------------------

    @Test
    fun `each profile opens a ritual row of its own`(): Unit = runBlocking {
        threeMembersTwoOnOnePhone { network ->
            val session = opened(network)

            val alices = assertNotNull(network.session(network.alice, session.id), "the opener has its row")
            val bobs = assertNotNull(network.session(network.bob, session.id), "and so does the profile beside it")

            assertEquals(session.id, alices.id)
            assertEquals(session.id, bobs.id, "one ceremony, named the same on both rows")
            assertEquals(network.alice.publicKey, alices.userPublicKey)
            assertEquals(network.bob.publicKey, bobs.userPublicKey)
            assertEquals(network.alice.publicKey, bobs.coordinatorPublicKey, "Alice coordinates it on either row")
        }
    }

    /** The sharp end: each row holds its own profile's host key and randomness. */
    @Test
    fun `the two rows hold different host keys and different randomness`(): Unit = runBlocking {
        threeMembersTwoOnOnePhone { network ->
            val session = opened(network)
            val alices = assertNotNull(network.session(network.alice, session.id))
            val bobs = assertNotNull(network.session(network.bob, session.id))

            assertEquals(ChillDkgRitualManager.deriveHostPublicKey(network.alice.privateKey).value.toHex(), alices.hostPublicKey)
            assertEquals(ChillDkgRitualManager.deriveHostPublicKey(network.bob.privateKey).value.toHex(), bobs.hostPublicKey)
            assertNotEquals(alices.round1Random, bobs.round1Random, "the seed a share is rebuilt from is not shared")
            assertNotEquals(alices.round2AuxRandom, bobs.round2AuxRandom)
        }
    }

    /**
     * Joining is per profile, and so is what it publishes. Alice opened it, which is
     * her agreeing; Bob has agreed to nothing and must have published nothing.
     */
    @Test
    fun `one profile's join publishes only that profile's host key`(): Unit = runBlocking {
        threeMembersTwoOnOnePhone { network ->
            val session = opened(network)

            assertNull(network.session(network.bob, session.id)?.hostKeyApprovedAt, "Bob has agreed to nothing")
            assertTrue(network.sent(network.bob, DkgRitualEvents.HOST_KEY).isEmpty(), "so nothing of Bob's has gone out")
            assertEquals(DkgApprovalStep.HOST_KEY, network.pendingApproval(network.bob, session.id), "and Bob is asked")

            network.approve(network.bob, session.id, DkgApprovalStep.HOST_KEY)

            val bobsOwn = network.sent(network.bob, DkgRitualEvents.HOST_KEY).single()
            assertEquals(ChillDkgRitualManager.deriveHostPublicKey(network.bob.privateKey).value.toHex(), bobsOwn.content)
            assertEquals(1, network.sent(network.alice, DkgRitualEvents.HOST_KEY).size, "Alice's went out once, when she opened it")
            assertNotNull(network.session(network.alice, session.id)?.hostKeyApprovedAt, "Alice's row is untouched")
        }
    }

    /**
     * "Have I heard from everybody" is a question about one profile's view, and a count
     * over the phone's rows would answer it with somebody else's mail.
     */
    @Test
    fun `each profile counts the messages in its own view`(): Unit = runBlocking {
        threeMembersTwoOnOnePhone { network ->
            val (alice, bob) = network.devices
            val session = opened(network)

            assertEquals(1, count(alice, session.id, DkgRitualEvents.HOST_KEY), "Alice holds her own")
            assertEquals(1, count(bob, session.id, DkgRitualEvents.HOST_KEY), "Bob holds Alice's, off the replay")
            assertNotNull(message(network, bob, session.id, DkgRitualEvents.HOST_KEY, alice), "and it is Alice's")
            assertNull(message(network, bob, session.id, DkgRitualEvents.HOST_KEY, bob), "not his own")

            network.approve(bob, session.id, DkgApprovalStep.HOST_KEY)

            assertEquals(2, count(bob, session.id, DkgRitualEvents.HOST_KEY), "Bob holds Alice's and his own")
            assertEquals(1, count(alice, session.id, DkgRitualEvents.HOST_KEY), "Alice has not received Bob's yet")

            // Nobody has Carol's, so neither profile is walked onto a rung it has not earned.
            listOf(alice, bob).forEach { profile ->
                assertNull(network.pendingApproval(profile, session.id), "$profile is waiting on Carol, not asked")
            }
        }
    }

    /** Each legitimately holds a host key from the other, filed under itself. */
    @Test
    fun `a message from the other profile lands under the receiver`(): Unit = runBlocking {
        threeMembersTwoOnOnePhone { network ->
            val (alice, bob) = network.devices
            val session = opened(network)
            network.approve(bob, session.id, DkgApprovalStep.HOST_KEY)
            network.deliver()

            val received = assertNotNull(message(network, alice, session.id, DkgRitualEvents.HOST_KEY, bob), "Alice holds Bob's")
            assertEquals(ChillDkgRitualManager.deriveHostPublicKey(bob.privateKey).value.toHex(), received.payload)
            assertEquals(2, count(alice, session.id, DkgRitualEvents.HOST_KEY), "two of three: still waiting on Carol")
            assertEquals(2, count(bob, session.id, DkgRitualEvents.HOST_KEY))
        }
    }

    /**
     * The whole ceremony. Both profiles on the phone end holding a share of their own,
     * of the one key every member holds, at a place of its own in the public table.
     */
    @Test
    fun `two profiles in one founding ceremony each end holding their own share`(): Unit = runBlocking {
        threeMembersTwoOnOnePhone { network ->
            val session = opened(network)
            network.deliverUntilQuiet()
            network.devices.forEach { member ->
                if (network.pendingApproval(member, session.id) == DkgApprovalStep.HOST_KEY) {
                    network.approve(member, session.id, DkgApprovalStep.HOST_KEY)
                }
            }
            network.deliverUntilQuiet()

            val rows = network.devices.associateWith { member ->
                assertNotNull(network.session(member, session.id), "$member has the ceremony")
            }
            rows.forEach { (member, row) ->
                assertEquals(DkgRitualStage.COMPLETE, row.stage, "$member: ${row.failureReason}")
                assertEquals(member.publicKey, row.userPublicKey)
            }
            assertEquals(1, rows.values.map { assertNotNull(it.thresholdPublicKey) }.toSet().size, "one key")

            val table = assertNotNull(rows.values.first().publicShares).split(",")
            val places = rows.map { (member, row) ->
                val share = assertNotNull(row.secretShare, "$member holds a share")
                val publicShare = PrivateKey(ByteVector32(share)).publicKey().value.toHex()
                table.indexOf(publicShare).also { assertTrue(it >= 0, "$member's share is in the group's table") }
            }
            assertEquals(3, places.toSet().size, "and each at a place of its own")
        }
    }
}
