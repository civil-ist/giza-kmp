package mobi.giza.compose.nostr

import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.nostr.DeliveryStatus.Attempt
import mobi.giza.compose.nostr.DeliveryStatus.Recipient
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The status under a message this device sent, from the facts the queue stores
 * (docs/delivery-receipts.md, D1, D2, D4, D5 and D7).
 */
class DeliveryStatusTest {
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val selfWrap = "0".repeat(64)
    private val aliceWrap = "1".repeat(64)
    private val bobWrap = "2".repeat(64)
    private val groupEvent = "4".repeat(64)

    private fun nip17(aliceConfirmed: Boolean = false, bobConfirmed: Boolean = false) = listOf(
        Recipient(alice, aliceWrap, aliceConfirmed),
        Recipient(bob, bobWrap, bobConfirmed),
    )

    private fun marmot(aliceConfirmed: Boolean = false, bobConfirmed: Boolean = false) = listOf(
        Recipient(alice, null, aliceConfirmed),
        Recipient(bob, null, bobConfirmed),
    )

    private fun attempts(eventId: String, vararg statuses: String) = statuses.map { Attempt(eventId, it) }

    // -- Messages sent before recipients were recorded keep the old rule ---------------------

    @Test
    fun `a legacy message with an acknowledged copy is sent`() {
        val status = DeliveryStatus.of(
            recipients = emptyList(),
            sharedEventId = null,
            acceptedEventIds = setOf(selfWrap),
            attempts = attempts(selfWrap, BroadcastStatus.PUBLISHED),
        )
        assertEquals(DeliveryStatus.Sent(0, 0), status)
    }

    @Test
    fun `a legacy message refused by every relay is not sent`() {
        val status = DeliveryStatus.of(
            recipients = emptyList(),
            sharedEventId = null,
            acceptedEventIds = emptySet(),
            attempts = attempts(aliceWrap, BroadcastStatus.REJECTED, BroadcastStatus.REJECTED),
        )
        assertEquals(DeliveryStatus.NotSent, status)
    }

    @Test
    fun `a legacy message with nothing queued or pending is sending`() {
        assertEquals(DeliveryStatus.Sending, DeliveryStatus.of(emptyList(), null, emptySet(), emptyList()))
        assertEquals(
            DeliveryStatus.Sending,
            DeliveryStatus.of(emptyList(), null, emptySet(), attempts(aliceWrap, BroadcastStatus.PENDING)),
        )
    }

    // -- D2: a copy addressed to yourself never counts ---------------------------------------

    @Test
    fun `only the sender's own copy acknowledged is still sending`() {
        val status = DeliveryStatus.of(
            recipients = nip17(),
            sharedEventId = null,
            acceptedEventIds = setOf(selfWrap),
            attempts = attempts(selfWrap, BroadcastStatus.PUBLISHED) +
                attempts(aliceWrap, BroadcastStatus.FAILED, BroadcastStatus.PENDING) +
                attempts(bobWrap, BroadcastStatus.PENDING),
        )
        assertEquals(DeliveryStatus.Sending, status)
    }

    @Test
    fun `only the sender's own copy acknowledged and every recipient refused is not sent`() {
        val status = DeliveryStatus.of(
            recipients = nip17(),
            sharedEventId = null,
            acceptedEventIds = setOf(selfWrap),
            attempts = attempts(selfWrap, BroadcastStatus.PUBLISHED) +
                attempts(aliceWrap, BroadcastStatus.REJECTED) +
                attempts(bobWrap, BroadcastStatus.REJECTED),
        )
        assertEquals(DeliveryStatus.NotSent, status)
    }

    // -- NIP-17: each recipient has a wrap of their own --------------------------------------

    @Test
    fun `sent only once every recipient's wrap is acknowledged`() {
        val one = DeliveryStatus.of(nip17(), null, setOf(aliceWrap), attempts(bobWrap, BroadcastStatus.PROCESSING))
        assertEquals(DeliveryStatus.Sending, one)

        val both = DeliveryStatus.of(nip17(), null, setOf(aliceWrap, bobWrap), emptyList())
        assertEquals(DeliveryStatus.Sent(0, 2), both)
    }

    @Test
    fun `failed-only attempts make a recipient and legacy message not sent`() {
        assertEquals(
            DeliveryStatus.NotSent,
            DeliveryStatus.of(
                recipients = nip17(),
                sharedEventId = null,
                acceptedEventIds = setOf(aliceWrap),
                attempts = attempts(bobWrap, BroadcastStatus.FAILED),
            ),
        )
        assertEquals(
            DeliveryStatus.NotSent,
            DeliveryStatus.of(
                recipients = nip17(),
                sharedEventId = null,
                acceptedEventIds = setOf(aliceWrap),
                attempts = attempts(bobWrap, BroadcastStatus.FAILED, BroadcastStatus.REJECTED),
            ),
        )
        assertEquals(
            DeliveryStatus.NotSent,
            DeliveryStatus.of(
                recipients = marmot(),
                sharedEventId = groupEvent,
                acceptedEventIds = emptySet(),
                attempts = attempts(groupEvent, BroadcastStatus.FAILED),
            ),
        )
        assertEquals(
            DeliveryStatus.NotSent,
            DeliveryStatus.of(
                recipients = emptyList(),
                sharedEventId = null,
                acceptedEventIds = emptySet(),
                attempts = attempts(aliceWrap, BroadcastStatus.FAILED),
            ),
        )
    }

    @Test
    fun `a failed attempt beside a pending attempt stays sending`() {
        assertEquals(
            DeliveryStatus.Sending,
            DeliveryStatus.of(
                recipients = nip17(),
                sharedEventId = null,
                acceptedEventIds = setOf(aliceWrap),
                attempts = attempts(bobWrap, BroadcastStatus.FAILED, BroadcastStatus.PENDING),
            ),
        )
        assertEquals(
            DeliveryStatus.Sending,
            DeliveryStatus.of(
                recipients = marmot(),
                sharedEventId = groupEvent,
                acceptedEventIds = emptySet(),
                attempts = attempts(groupEvent, BroadcastStatus.FAILED, BroadcastStatus.PROCESSING),
            ),
        )
    }

    @Test
    fun `one recipient refused everywhere makes the message not sent`() {
        val status = DeliveryStatus.of(
            recipients = nip17(),
            sharedEventId = null,
            acceptedEventIds = setOf(aliceWrap),
            attempts = attempts(bobWrap, BroadcastStatus.REJECTED, BroadcastStatus.REJECTED),
        )
        assertEquals(DeliveryStatus.NotSent, status)
    }

    // -- Marmot: one shared event ------------------------------------------------------------

    @Test
    fun `a marmot message is sent once its group event is acknowledged`() {
        assertEquals(DeliveryStatus.Sending, DeliveryStatus.of(marmot(), groupEvent, emptySet(), attempts(groupEvent, BroadcastStatus.PENDING)))
        assertEquals(DeliveryStatus.Sent(0, 2), DeliveryStatus.of(marmot(), groupEvent, setOf(groupEvent), emptyList()))
        assertEquals(
            DeliveryStatus.NotSent,
            DeliveryStatus.of(marmot(), groupEvent, emptySet(), attempts(groupEvent, BroadcastStatus.REJECTED)),
        )
    }

    @Test
    fun `a marmot recipient with no event yet is sending`() {
        assertEquals(DeliveryStatus.Sending, DeliveryStatus.of(marmot(), null, emptySet(), emptyList()))
    }

    // -- D4, D5: confirmations ---------------------------------------------------------------

    @Test
    fun `delivered only when every recipient is confirmed`() {
        val one = DeliveryStatus.of(marmot(aliceConfirmed = true), groupEvent, setOf(groupEvent), emptyList())
        assertEquals(DeliveryStatus.Sent(1, 2), one)

        val both = DeliveryStatus.of(marmot(aliceConfirmed = true, bobConfirmed = true), groupEvent, setOf(groupEvent), emptyList())
        assertEquals(DeliveryStatus.Delivered, both)
    }

    @Test
    fun `a confirmation settles a copy that looked refused`() {
        val status = DeliveryStatus.of(
            recipients = marmot(aliceConfirmed = true, bobConfirmed = true),
            sharedEventId = groupEvent,
            acceptedEventIds = emptySet(),
            attempts = attempts(groupEvent, BroadcastStatus.REJECTED),
        )
        assertEquals(DeliveryStatus.Delivered, status)
    }

    @Test
    fun `a confirmed recipient beside a refused one is still not sent`() {
        val status = DeliveryStatus.of(
            recipients = nip17(aliceConfirmed = true),
            sharedEventId = null,
            acceptedEventIds = emptySet(),
            attempts = attempts(aliceWrap, BroadcastStatus.REJECTED) + attempts(bobWrap, BroadcastStatus.REJECTED),
        )
        assertEquals(DeliveryStatus.NotSent, status)
    }

    @Test
    fun `a confirmed recipient beside one still sending is sending`() {
        val status = DeliveryStatus.of(
            recipients = nip17(aliceConfirmed = true),
            sharedEventId = null,
            acceptedEventIds = emptySet(),
            attempts = attempts(bobWrap, BroadcastStatus.PENDING),
        )
        assertEquals(DeliveryStatus.Sending, status)
    }

    @Test
    fun `a one to one message is delivered when its one recipient is confirmed`() {
        val status = DeliveryStatus.of(listOf(Recipient(alice, aliceWrap, true)), null, setOf(aliceWrap), emptyList())
        assertEquals(DeliveryStatus.Delivered, status)
    }

    @Test
    fun `an own message that arrived from a relay is sent, with nothing to attempt here`() {
        // Written on another device of the user's (docs/notes-to-self.md, D3 and D6).
        assertEquals(DeliveryStatus.Sent(0, 0), DeliveryStatus.of(emptyList(), null, emptySet(), emptyList(), arrivedFromRelay = true))
        // The device that wrote it still goes by its own attempts.
        assertEquals(
            DeliveryStatus.NotSent,
            DeliveryStatus.of(emptyList(), null, emptySet(), attempts(aliceWrap, BroadcastStatus.FAILED), arrivedFromRelay = true),
        )
    }
}
