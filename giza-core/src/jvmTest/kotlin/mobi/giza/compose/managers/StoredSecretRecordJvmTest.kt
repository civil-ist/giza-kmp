package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretStatement
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * Phase 5 of docs/group-stored-secrets.md: once every holder has its share, the dealer's device
 * asks the group to hold it, and the room's key signing the record is that decision (D7).
 */
class StoredSecretRecordJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2)

    @AfterTest
    fun close() {
        network.close()
    }

    @Test
    fun `the dealer proposes the record, the group signs it, and every holder holds the secret`() = runBlocking<Unit> {
        val all = network.all()
        val (alice, bob, carol) = all
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Treasury", KeyPair().privKey!!.toHex())
        network.pump()

        val recordSession = assertNotNull(alice.secret(dealt.id)!!.recordSessionId, "the dealer proposed the record")
        // Nobody else proposed one.
        listOf(bob, carol).forEach { device ->
            val proposals = device.db.frostSigningSessionDao().getSessionsForChatRoom(network.roomId, device.publicKey)
            assertEquals(listOf(recordSession), proposals.map { it.id }, "device ${device.index} was asked once")
        }

        network.approveAllSigning()

        all.forEach { device ->
            val secret = device.secret(dealt.id)!!
            assertEquals(StoredSecretState.HELD, secret.state, "device ${device.index}")
            val signed = device.db.groupSignedEventDao().getByChatRoomIdAndKind(network.roomId, StoredSecretEvents.RECORD)
            assertEquals(1, signed.size)
            assertTrue(signed.single().verifies(), "the record is the room's own signature")
            assertEquals(StoredSecretStatement(secret = dealt.id, deal = dealt.dealHash), StoredSecretStatement.decode(signed.single().content))
        }
        val held = alice.db.chatMessageDao().countLines(network.roomId, ChatMessage.TYPE_STORED_SECRET_HELD, alice.publicKey, "The group now holds “Treasury”.")
        assertEquals(1, held)
    }

    @Test
    fun `a record naming another deal is declined by the holders`() = runBlocking<Unit> {
        val all = network.all()
        val (alice, bob, carol) = all
        val dealt = StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.OPAQUE, "Wifi", "hunter2")
        // The dealer's record is held back; Bob proposes one with the wrong hash.
        network.pump(hold = { event, _ -> event.kind == mobi.giza.compose.nostr.frost.FrostSigningEvents.PROPOSAL })
        // An honest device refuses to propose a record it would itself decline, so Bob's is a
        // modified one: it believes in a deal nobody else was sent.
        bob.db.storedSecretDao().upsert(bob.secret(dealt.id)!!.copy(dealHash = "0".repeat(64)))
        val forged = FrostSigningManager.proposeSigning(
            bob.db, bob.room, bob.publicKey, kind = StoredSecretEvents.RECORD,
            tags = arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, dealt.id)),
            content = StoredSecretStatement(secret = dealt.id, deal = "0".repeat(64)).encode(),
        )
        network.pump(between = listOf(bob, carol))
        val atCarol = assertNotNull(carol.db.frostSigningSessionDao().getSessionById(forged.id, carol.publicKey))
        assertNotNull(atCarol.signDeclinedAt, "Carol declined it on arrival")
        assertEquals(StoredSecretState.AWAITING_RECORD, carol.secret(dealt.id)!!.state)
    }
}
