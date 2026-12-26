package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.nostr.SignInSync

/**
 * A person's Blossom servers, BUD-03's kind 10063, which the file server picker suggests
 * (docs/p2p-media-webtorrent.md, D8).
 *
 * Asked for where a person's lists are found: the indexers and Giza's own relay, which is where
 * sign-in asks, and the write relays their kind 10002 names, where their own lists are
 * authoritative. Read from the newest list whose signature checks, as the DM relay list is: a
 * relay can hand over anything, and a forged newer list must not hide a real older one.
 */
object BlossomServerListSync {
    /** BUD-03's list of a person's Blossom servers. */
    const val KIND = 10063

    /** What the queue files these requests under. */
    const val PURPOSE = "blossom-server-list"

    /** BUD-03 lists them in order of preference; more than this is not a list anyone picks from. */
    const val MAX_SERVERS = 16

    /** One REQ per relay for [publicKey]'s list: the sign-in relays, then [latestRelayList]'s write relays. */
    fun requests(publicKey: HexKey, latestRelayList: NostrEvent?): List<SynchronizeNostrEventRequest> {
        val filter = SynchronizationFilter(kinds = arrayOf(KIND), authors = arrayOf(publicKey))
        val asked = SignInSync.bootstrapRelays
        val writeRelays: List<NormalizedRelayUrl> = latestRelayList
            ?.takeIf { it.kind == AdvertisedRelayListEvent.KIND && it.pubKey.equals(publicKey, ignoreCase = true) }
            ?.let { SignInSync.writeRelaysOf(it.tags, alreadyAsked = asked) }
            .orEmpty()
        return (asked + writeRelays).map { relay ->
            SynchronizeNostrEventRequest(
                purpose = PURPOSE,
                synchronizationFilters = arrayOf(filter),
                relayURL = relay.url,
                level = 0,
                ownerPublicKey = publicKey,
            )
        }
    }

    /**
     * The servers in [publicKey]'s newest list whose signature checks, in its order, `https` only
     * (D5) and each once. Empty when there is none, and when the newest says none.
     */
    fun serversOf(candidates: List<NostrEvent>, publicKey: HexKey): List<String> =
        candidates
            .sortedWith(compareByDescending<NostrEvent> { it.createdAt.epochSeconds }.thenBy { it.id })
            .firstOrNull { candidate ->
                candidate.kind == KIND &&
                    candidate.pubKey.equals(publicKey, ignoreCase = true) &&
                    candidate.sig.length == 128 &&
                    runCatching { candidate.toEvent().verify() }.getOrDefault(false)
            }
            ?.tags
            ?.filter { it.size >= 2 && it[0] == "server" && it[1].startsWith("https://") }
            ?.map { it[1].trim() }
            ?.distinct()
            ?.take(MAX_SERVERS)
            .orEmpty()
}
