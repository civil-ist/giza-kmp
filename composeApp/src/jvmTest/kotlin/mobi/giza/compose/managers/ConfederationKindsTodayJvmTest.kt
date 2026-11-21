package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.text.ProposedEvent

/**
 * What a member's device does today with a proposal to sign one of the confederation's kinds
 * (docs/confederation.md, Phase 1): nothing refuses it, and the member is asked to approve
 * "Event of kind N". Phase 3 turns this into ConfederationDeclineJvmTest.
 */
class ConfederationKindsTodayJvmTest {
    private val harness = SigningProposalHarness()

    @AfterTest
    fun close() = harness.close()

    private fun asked(kind: Int) = runBlocking {
        val (alice, bob) = harness.members
        val sent = harness.propose(alice) { db, room ->
            FrostSigningManager.proposeSigning(db, room, alice, kind = kind, tags = arrayOf(), content = "{}")
        }
        harness.deliver(sent, bob)

        val db = harness.db
        val session = db.frostSigningSessionDao().getSessionById(sent.session.id)
        assertNotNull(session)
        assertNull(session.signDeclinedAt)
        val items = db.frostSigningSessionDao().getItems(session.id)
        assertTrue(FrostSigningManager.isAwaitingApproval(session, items))
        assertEquals(emptyList(), harness.queued(FrostSigningEvents.DECLINE))

        val event = Event.fromJson(items.single().unsignedEventJson)
        assertEquals("Event of kind $kind", ProposedEvent.summarize(event).label)
    }

    @Test
    fun `a proposal is put to the member as an unknown kind`() = asked(9430)

    @Test
    fun `an acceptance is put to the member as an unknown kind`() = asked(9431)

    @Test
    fun `a rejection is put to the member as an unknown kind`() = asked(9432)
}
