package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.repository.LinkPreviewSettingsStore
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Wraps owed to an inbox found after they left (docs/nip17-inbox-routing.md, Phase 2).
 *
 * A wrap for someone whose inbox this device did not know goes to the default DM relays alone,
 * which nobody outside this library reads. When that person's inbox (kind 10050) is stored, or
 * replaced by one naming other relays, every wrap still owed to them -- sent within [WINDOW], not
 * expired, not revoked -- is queued to the relays it has not been tried on. `sendAgain` did this
 * for one message on a tap; this does it for all of them on the list's arrival.
 *
 * Bounded three ways: by the wrap's own expiry (docs/disappearing-messages.md), so nothing that
 * should be gone is spread further; by [WINDOW] for wraps with none; and by the relays already
 * tried, so a list that arrives twice queues nothing the second time.
 */
object InboxRedelivery {
    /** How far back a wrap with no expiry is still owed to a newly found inbox. */
    val WINDOW = 7.days

    /** Queues [recipient]'s owed wraps to their inbox; the number of broadcasts queued. */
    suspend fun redeliver(database: GizaDatabase, recipient: HexKey, now: Instant = Clock.System.now()): Int {
        val targets = DmRelayRouting.targetsFor(database, recipient)
        if (!targets.inboxKnown) return 0
        val wanted = targets.relays.map { it.url }
        val revocations = LinkPreviewSettingsStore(database)

        return database.giftWrapMessageDao().getSentToSince(recipient.lowercase(), since = now - WINDOW, now = now)
            .sumOf { wrap ->
                val wrapId = wrap.nostrEventId
                if (database.nostrEventDao().getNostrEventById(wrapId) == null) return@sumOf 0
                if (revocations.isBroadcastEventRevoked(wrapId)) return@sumOf 0
                val tried = database.broadcastNostrEventRequestDao()
                    .getBroadcastNostrEventRequestsByNostrEventId(wrapId)
                    .mapTo(HashSet()) { it.relayURL }
                val fresh = wanted.filter { it !in tried }
                if (fresh.isEmpty()) return@sumOf 0
                val ids = database.broadcastNostrEventRequestDao().insert(
                    fresh.map { BroadcastNostrEventRequest(nostrEventId = wrapId, relayURL = it, createdAt = now, updatedAt = now) }
                )
                database.chatMessageNostrEventRelationDao().getChatMessageIdsByNostrEventId(wrapId).forEach { chatMessageId ->
                    ids.forEach { id ->
                        database.chatMessageBroadcastNostrEventRequestRelationDao().upsert(
                            ChatMessageBroadcastNostrEventRequestRelation(
                                chatMessageId = chatMessageId,
                                broadcastNostrEventRequestId = id,
                            )
                        )
                    }
                }
                ids.size
            }
    }
}
