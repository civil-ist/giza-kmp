package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * Phase 7 of docs/group-stored-secrets.md: the group signing as a stored nsec (D8), with the
 * signing sessions it already has and the key named.
 */
class StoredSecretSignJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2, extraMembers = 1)

    @AfterTest
    fun close() {
        network.close()
    }

    private val stored = KeyPair()

    /** Alice stores [type] and the group holds it, on every device. */
    private suspend fun held(type: StoredSecretType = StoredSecretType.NSEC): StoredSecret {
        val alice = network.all().first()
        val secret = if (type == StoredSecretType.NSEC) stored.privKey!!.toHex() else "the wifi password"
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, type, "Treasury", secret)
        network.pump(between = network.devices.take(3))
        network.approveAllSigning(network.devices.take(3))
        assertEquals(StoredSecretState.HELD, alice.secret(dealt.id)!!.state)
        return dealt
    }

    private suspend fun dealtKey(device: StoredSecretNetwork.Device, id: String) = device.db.dkgSessionDao().getSessionById(id, device.publicKey)!!

    @Test
    fun `the holders sign a post as the stored npub, and it is filed as that key's`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob) = network.devices
        val session = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Hello from the treasury", key = dealtKey(bob, secret.id),
        )
        assertEquals(secret.id, session.dkgSessionId)
        network.pump(between = network.devices.take(3))
        network.approveAllSigning(network.devices.take(3))

        network.devices.take(3).forEach { device ->
            val rows = device.db.groupSignedEventDao().getByChatRoomIdAndKind(network.roomId, 1)
            val row = rows.single()
            assertEquals(stored.pubKey.toHexKey(), row.publicKey, "device ${device.index}: authored by the stored npub")
            assertEquals(secret.id, row.signerKeyId)
            assertTrue(row.toEvent().verify(), "a stock nostr client accepts it")
            assertTrue(row.verifiesAsStoredKey(stored.pubKey.toHexKey()))
            assertFalse(row.verifies(), "and it is not the room's post")
        }
    }

    @Test
    fun `a member who is not a holder hears nothing of it`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob, _, dave) = network.devices
        FrostSigningManager.proposeSigning(bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "Quiet", key = dealtKey(bob, secret.id))
        network.pump(between = listOf(bob, dave))
        assertTrue(dave.db.frostSigningSessionDao().getSessionsForChatRoom(network.roomId, dave.publicKey).isEmpty())
    }

    @Test
    fun `the proposer is refused what a signer would decline`() = runBlocking<Unit> {
        val nsec = held()
        val (alice) = network.devices
        assertFailsWith<IllegalStateException> {
            FrostSigningManager.proposeSigning(alice.db, alice.room, alice.publicKey, kind = 7, tags = arrayOf(), content = "+", key = dealtKey(alice, nsec.id))
        }
    }

    @Test
    fun `a secret that is not an nsec never signs`() = runBlocking<Unit> {
        val opaque = held(StoredSecretType.OPAQUE)
        val (alice) = network.devices
        assertFailsWith<IllegalStateException> {
            FrostSigningManager.proposeSigning(alice.db, alice.room, alice.publicKey, kind = 1, tags = arrayOf(), content = "No", key = dealtKey(alice, opaque.id))
        }
    }

    @Test
    fun `a signer declines a kind outside the list, from a peer that did not check`() = runBlocking<Unit> {
        val secret = held()
        val (_, bob, carol) = network.devices
        FrostSigningManager.proposeSigning(bob.db, bob.room, bob.publicKey, kind = 1, tags = arrayOf(), content = "carrier", key = dealtKey(bob, secret.id))
        val proposal = network.outbox(bob).last { it.kind == FrostSigningEvents.PROPOSAL }
        // The same proposal, carrying a reaction by the stored npub instead: its id is right.
        val npub = stored.pubKey.toHexKey()
        val createdAt = 1_800_000_000L
        val reaction = Event(EventHasher.hashId(npub, createdAt, 7, arrayOf(), "+"), npub, createdAt, 7, arrayOf(), "+", "")
        val forged = proposal.copy(id = "f".repeat(64), content = FrostSigningEvents.encodeProposal(listOf(reaction)))
        carol.db.marmotInnerEventDao().upsert(forged)
        FrostSigningManager.processSigningPayload(
            carol.db, carol.room,
            Event(forged.id, forged.publicKey, forged.createdAt.epochSeconds, forged.kind, forged.tags, forged.content, ""),
            carol.publicKey, carol.privateKey,
        )
        val session = assertNotNull(carol.db.frostSigningSessionDao().getSessionById(FrostSigningEvents.parseSessionId(forged.tags)!!, carol.publicKey))
        assertNotNull(session.signDeclinedAt, "declined on arrival")
    }
}
