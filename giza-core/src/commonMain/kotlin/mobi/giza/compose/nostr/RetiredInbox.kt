package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import mobi.giza.compose.database.model.NostrEvent
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Relays our inbox stopped naming lately, still worth reading (docs/nip17-inbox-routing.md,
 * Phase 5).
 *
 * A peer holding our previous inbox list keeps writing to it until they ask again, which
 * `InboxDiscovery` does at most daily, and a wrap is back-dated by up to two days. So a relay
 * dropped from our kind 10050 is read for [GRACE] after the list that dropped it, then let go.
 *
 * Derived from the older lists still held -- the event table keeps every version of a list it
 * stored -- rather than recorded, so there is nothing to migrate and nothing to forget to write.
 */
object RetiredInbox {
    /** Longer than a wrap's two days of back-dating plus a sender's daily re-ask, with room to spare. */
    val GRACE = 7.days

    /**
     * The relays [owner]'s inbox lists named before a list published within [GRACE] of [now]
     * dropped them, less those the newest list names.
     */
    fun relays(candidates: List<NostrEvent>, owner: HexKey, now: Instant = Clock.System.now()): List<NormalizedRelayUrl> {
        val lists = candidates
            .filter { DmRelayRouting.extractVerifiedEvent(listOf(it), owner) != null }
            .sortedByDescending { it.createdAt }
        if (lists.size < 2) return emptyList()
        val current = DmRelayRouting.parseAnnouncedRelays(lists.first().tags).mapTo(HashSet()) { it.url }
        val retired = mutableListOf<NormalizedRelayUrl>()
        for (i in 1 until lists.size) {
            val supersededAt = lists[i - 1].createdAt
            if (now - supersededAt > GRACE) break
            retired += DmRelayRouting.parseAnnouncedRelays(lists[i].tags)
        }
        return retired.distinctBy { it.url }.filter { it.url !in current }
    }
}
