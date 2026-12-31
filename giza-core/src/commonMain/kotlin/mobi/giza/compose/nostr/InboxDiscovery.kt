package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Finding where a peer reads their direct messages: their kind 10050, wherever they announced it.
 *
 * NIP-17 delivery is the sender writing to the recipient's inbox, so a sender that cannot find
 * that inbox can only write where it happens to read itself. The DM relays this library uses by
 * default hold the lists of people who use it; everyone else's live on the indexers and on their
 * own write relays (NIP-65), which is where other clients put them. So all three are asked, plus
 * whatever hints the caller has for this peer -- the relay their last wrap came in on, or their
 * hint in a room. See docs/nip17-inbox-routing.md, Phase 1.
 *
 * Every request carries a deterministic id bucketed by day: asking again inside the day finds
 * the row already queued (`insertIfAbsent`), so callers on hot paths -- every wrap from a member
 * with no inbox -- cost one row a day per peer per relay, not one per wrap.
 */
object InboxDiscovery {
    const val PURPOSE = "inbox-discovery"

    /** The inbox, and the outbox list that says where else to look for it. */
    val KINDS = arrayOf(DmRelayListEvent.KIND, AdvertisedRelayListEvent.KIND)

    /** A peer's inbox held longer than this is asked for again, in case they moved it. */
    val STALE_AFTER = 1.days

    /** Authors per request, as `MemberProfileSync` bounds it: a relay may refuse a larger filter. */
    const val MAX_AUTHORS_PER_REQUEST = 100

    /** Where to ask: the default DM relays, the indexers, then [hints], each once. */
    fun relaysToAsk(hints: Collection<String> = emptyList()): List<NormalizedRelayUrl> =
        (Relays.DefaultDMRelayList + SignInSync.bootstrapRelays + hints.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) })
            .distinctBy { it.url }

    /**
     * One REQ per relay per chunk of [peers] for their inbox and outbox lists, at level 0 so an
     * outbox list that comes back is followed one hop ([outboxRequests]).
     */
    fun requests(
        peers: Collection<HexKey>,
        hints: Collection<String> = emptyList(),
        ownerPublicKey: HexKey? = null,
        now: Instant = Clock.System.now(),
    ): List<SynchronizeNostrEventRequest> {
        val asked = peers.map { it.lowercase() }.distinct().sorted()
        if (asked.isEmpty()) return emptyList()
        val relays = relaysToAsk(hints)
        return asked.chunked(MAX_AUTHORS_PER_REQUEST).flatMap { chunk ->
            val filter = SynchronizationFilter(kinds = KINDS, authors = chunk.toTypedArray())
            relays.map { relay ->
                SynchronizeNostrEventRequest(
                    id = requestId("l0", chunk, relay.url, now),
                    purpose = PURPOSE,
                    synchronizationFilters = arrayOf(filter),
                    relayURL = relay.url,
                    level = 0,
                    ownerPublicKey = ownerPublicKey,
                )
            }
        }
    }

    /**
     * The hop: [peer]'s inbox asked for at the relays their outbox list says they write to, less
     * those already asked. Level 1, so what comes back is never followed further.
     */
    fun outboxRequests(
        peer: HexKey,
        outboxTags: Array<Array<String>>,
        ownerPublicKey: HexKey? = null,
        now: Instant = Clock.System.now(),
    ): List<SynchronizeNostrEventRequest> {
        val writeRelays = SignInSync.writeRelaysOf(outboxTags, alreadyAsked = relaysToAsk())
        if (writeRelays.isEmpty()) return emptyList()
        val filter = SynchronizationFilter(kinds = arrayOf(DmRelayListEvent.KIND), authors = arrayOf(peer.lowercase()))
        return writeRelays.map { relay ->
            SynchronizeNostrEventRequest(
                id = requestId("l1", listOf(peer.lowercase()), relay.url, now),
                purpose = PURPOSE,
                synchronizationFilters = arrayOf(filter),
                relayURL = relay.url,
                level = 1,
                ownerPublicKey = ownerPublicKey,
            )
        }
    }

    /**
     * Whether [peer]'s inbox has to be asked for: no verified kind 10050 is held, or the one held
     * was stored more than [STALE_AFTER] ago.
     */
    fun needsLookup(candidates: List<NostrEvent>, peer: HexKey, now: Instant = Clock.System.now()): Boolean {
        val held = DmRelayRouting.extractVerifiedEvent(candidates, peer) ?: return true
        return now - held.savedAt > STALE_AFTER
    }

    private fun requestId(level: String, authors: List<HexKey>, relayUrl: String, now: Instant): String {
        val day = now.epochSeconds / 1.days.inWholeSeconds
        val who = if (authors.size == 1) authors.single() else authors.hashCode().toUInt().toString(16)
        return "$PURPOSE:$level:$who:$relayUrl:$day"
    }
}
