package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import kotlin.time.Clock

/**
 * Putting our own inbox (kind 10050) and outbox (kind 10002) lists where other people look for
 * them (docs/nip17-inbox-routing.md, Phase 3).
 *
 * A sender finds a recipient's inbox on the indexers and on the recipient's own write relays --
 * [InboxDiscovery] looks there, and so do other clients. These lists used to go to the default DM
 * relays alone, where only this library looks. Now each goes to those, the relays it names, our
 * write relays, and the indexers. A relay that refuses one answers `OK false`, and nothing else
 * changes.
 */
object InboxPublishing {
    /** The kinds this decides the relays for; any other kind is not its business. */
    val KINDS = setOf(DmRelayListEvent.KIND, AdvertisedRelayListEvent.KIND)

    /**
     * Where our list of [kind] with [tags] goes: the default DM relays, the relays it names (an
     * inbox list's relays, an outbox list's write relays), [ownWriteRelays], then the indexers.
     */
    fun relaysFor(
        kind: Int,
        tags: Array<Array<String>>,
        ownWriteRelays: List<NormalizedRelayUrl>,
    ): List<NormalizedRelayUrl> {
        val named = when (kind) {
            DmRelayListEvent.KIND -> DmRelayRouting.parseAnnouncedRelays(tags)
            AdvertisedRelayListEvent.KIND -> SignInSync.writeRelaysOf(tags, alreadyAsked = emptyList())
            else -> emptyList()
        }
        return (Relays.DefaultDMRelayList + named + ownWriteRelays + Relays.DefaultIndexerRelayList).distinctBy { it.url }
    }

    /** [relaysFor], reading our write relays from the outbox list held for [publicKey]. */
    suspend fun relaysFor(database: GizaDatabase, publicKey: HexKey, kind: Int, tags: Array<Array<String>>): List<NormalizedRelayUrl> {
        val outbox = database.nostrEventDao().getNostrEventByPublicKeyAndKind(publicKey.lowercase(), AdvertisedRelayListEvent.KIND)
        val ownWrite = outbox?.let { SignInSync.writeRelaysOf(it.tags, alreadyAsked = emptyList()) }.orEmpty()
        return relaysFor(kind, tags, ownWrite)
    }

    /**
     * Makes sure our newest inbox and outbox lists have been sent everywhere [relaysFor] names:
     * queues a broadcast of the stored, signed event to each relay it has not been sent to. That
     * covers a list written before this rule, and one another client wrote for an imported key,
     * which is the same signed event spread further. The number of broadcasts queued.
     */
    suspend fun ensureAnnounced(database: GizaDatabase, publicKey: HexKey): Int {
        val now = Clock.System.now()
        return KINDS.sumOf { kind ->
            val newest = database.nostrEventDao()
                .getNostrEventsByPublicKeyAndKind(publicKey.lowercase(), kind)
                .filter { it.pubKey.equals(publicKey, ignoreCase = true) }
                .maxByOrNull { it.createdAt }
                ?: return@sumOf 0
            if (kind == DmRelayListEvent.KIND && DmRelayRouting.extractVerifiedEvent(listOf(newest), publicKey) == null) return@sumOf 0
            val sent = database.broadcastNostrEventRequestDao()
                .getBroadcastNostrEventRequestsByNostrEventId(newest.id)
                .mapTo(HashSet()) { it.relayURL }
            val missing = relaysFor(database, publicKey, kind, newest.tags).map { it.url }.filter { it !in sent }
            if (missing.isEmpty()) return@sumOf 0
            database.broadcastNostrEventRequestDao().insert(
                missing.map { BroadcastNostrEventRequest(nostrEventId = newest.id, relayURL = it, createdAt = now, updatedAt = now) }
            ).size
        }
    }
}
