package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.nostr.frost.FrostSigningEvents

/**
 * Phase 1 of docs/group-stored-secrets.md: what the stored-secret work builds on, pinned
 * before it is built.
 *
 * - A proposal naming a key this device does not hold is dropped without a word. A member who
 *   is not a holder of a stored nsec must keep seeing nothing when the group signs with it.
 * - A group-signed row whose author is not the room does not verify. Phase 7 adds a column
 *   that lets a stored key's events verify as that key, and must leave this case as it is.
 */
class StoredSecretTodayJvmTest {
    private val harness = SigningProposalHarness()

    @AfterTest
    fun close() = harness.close()

    @Test
    fun `a proposal for a key this device does not hold is dropped silently`() = runBlocking<Unit> {
        val sent = harness.propose(harness.members[0]) { db, room ->
            FrostSigningManager.proposeSigning(db, room, harness.members[0], kind = 1, tags = arrayOf(), content = "Hello")!!
        }
        val unknownKey = "f".repeat(64)
        val retagged = sent.copy(
            tags = sent.tags.map { if (it.isNotEmpty() && it[0] == "frost_key") arrayOf("frost_key", unknownKey) else it }.toTypedArray()
        )
        harness.deliver(retagged, harness.members[1])

        assertTrue(harness.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, harness.publicKey).isEmpty(), "nothing is filed")
        assertTrue(harness.queued(FrostSigningEvents.DECLINE).isEmpty(), "nothing is said")
    }

    @Test
    fun `a signed row authored by another key does not verify as the room`() = runBlocking<Unit> {
        harness.openDevice(harness.members[0])
        val stranger = NostrSignerSync(KeyPair())
        val event: Event = stranger.signNormal<Event>(createdAt = 1_700_000_000, kind = 1, tags = arrayOf(), content = "Not the room")
        assertTrue(event.verify(), "the signature itself is good")
        assertFalse(GroupSignedEvent.fromEvent(event, harness.roomId).verifies())
    }
}
