package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.BroadcastStatus

/**
 * Where a message this device sent has got to, as the person sees it under the bubble.
 *
 * Worked out from stored facts by [DeliveryStatus.of] and never written to a column, so it
 * cannot disagree with the queue that produces those facts. See docs/delivery-receipts.md, D1.
 */
sealed interface DeliveryStatus {
    /** No relay has acknowledged a copy that reaches some recipient, and retries are still queued. */
    data object Sending : DeliveryStatus

    /**
     * Every recipient's copy was acknowledged by at least one relay. [confirmed] of [total]
     * recipients are known to have it (D4); [total] is zero for a message sent before
     * recipients were recorded, which can only ever be [Sent].
     */
    data class Sent(val confirmed: Int, val total: Int) : DeliveryStatus

    /** Every recipient is known to have it (D4, D5). */
    data object Delivered : DeliveryStatus

    /**
     * For at least one recipient that is not known to have it, every relay attempt is stopped
     * (`rejected` or `failed` with none `pending` or `processing`), so the person can tap
     * **Send again** (D7).
     */
    data object NotSent : DeliveryStatus

    /** One person the message was for. [wrapEventId] is their own NIP-17 wrap; null when the event is shared. */
    data class Recipient(
        val publicKey: HexKey,
        val wrapEventId: HexKey?,
        val confirmed: Boolean,
    )

    /** One relay attempt: which event went where, and what came of it ([BroadcastStatus]). */
    data class Attempt(val eventId: HexKey, val status: String)

    /** Where one recipient's copy has got to. */
    enum class Leg { SENDING, SENT, CONFIRMED, NOT_SENT }

    companion object {
        /**
         * The status of one message.
         *
         * @param recipients the people it was for, never the sender (D2). Empty for a message
         *   sent before they were recorded, which takes the old rule: any acknowledged copy is sent.
         * @param sharedEventId the one event every recipient's copy is, for a Marmot message
         *   (its kind 445). Null for NIP-17, where each recipient has a wrap of their own.
         * @param acceptedEventIds the events of this message a relay has acknowledged.
         * @param attempts every relay attempt queued for this message, the sender's own copy included.
         * @param arrivedFromRelay the message reached this device in a wrap from a relay rather than
         *   being sent from it: written on another device of the user's. A relay holding it is
         *   all a tick can say then (docs/notes-to-self.md, D3 and D6).
         */
        fun of(
            recipients: List<Recipient>,
            sharedEventId: HexKey?,
            acceptedEventIds: Set<HexKey>,
            attempts: List<Attempt>,
            arrivedFromRelay: Boolean = false,
        ): DeliveryStatus {
            if (arrivedFromRelay && attempts.isEmpty() && recipients.isEmpty()) return Sent(confirmed = 0, total = 0)
            if (recipients.isEmpty()) {
                return when {
                    acceptedEventIds.isNotEmpty() -> Sent(confirmed = 0, total = 0)
                    attempts.isNotEmpty() && attempts.all { isStoppedAttempt(it.status) } -> NotSent
                    else -> Sending
                }
            }

            val legs = recipients.map { legOf(it, sharedEventId, acceptedEventIds, attempts) }
            val confirmed = legs.count { it == Leg.CONFIRMED }
            return when {
                confirmed == legs.size -> Delivered
                Leg.NOT_SENT in legs -> NotSent
                legs.all { it == Leg.SENT || it == Leg.CONFIRMED } -> Sent(confirmed, legs.size)
                else -> Sending
            }
        }

        /**
         * Where [recipient]'s copy has got to. A confirmation outranks everything: a peer who
         * has the message settles a copy that looked refused (D4). An unconfirmed, unaccepted
         * recipient whose attempts are all stopped (`rejected` or `failed`, with none `pending` or
         * `processing`) is [Leg.NOT_SENT], so **Send again** stays reachable even after automatic
         * retries stop; requeuing back to `pending` returns it to [Leg.SENDING].
         */
        fun legOf(
            recipient: Recipient,
            sharedEventId: HexKey?,
            acceptedEventIds: Set<HexKey>,
            attempts: List<Attempt>,
        ): Leg {
            if (recipient.confirmed) return Leg.CONFIRMED
            val eventId = recipient.wrapEventId ?: sharedEventId ?: return Leg.SENDING
            if (eventId in acceptedEventIds) return Leg.SENT
            val own = attempts.filter { it.eventId == eventId }
            return if (own.isNotEmpty() && own.all { isStoppedAttempt(it.status) }) {
                Leg.NOT_SENT
            } else {
                Leg.SENDING
            }
        }

        private fun isStoppedAttempt(status: String): Boolean =
            status == BroadcastStatus.REJECTED || status == BroadcastStatus.FAILED
    }
}
