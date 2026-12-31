package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.isDialableFromOthers
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.isLocalHost
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip17Dm.settings.tags.RelayTag
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.NostrEvent

/**
 * Validated, bounded DM (`kind:10050`) and Marmot room relay routing helpers.
 *
 * Keeps [Relays.DefaultDMRelayList] (including `GIZA_DM_RELAYS`) as the guaranteed fallback floor
 * while incorporating verified user/recipient `kind:10050` announcements and Marmot room relays.
 */
object DmRelayRouting {
    const val MAX_ANNOUNCED_DM_RELAYS = 5

    /**
     * Where a wrap for one recipient goes: [relays], the default DM relays with the recipient's
     * verified inbox, and whether that inbox ([inboxKnown]) was there to add. With it unknown the
     * wrap still leaves for the defaults, and is owed to the inbox once it is found
     * (`InboxRedelivery`).
     */
    data class Targets(val relays: List<NormalizedRelayUrl>, val inboxKnown: Boolean)

    /**
     * The relay to hint for [publicKey] in a room and in the `p` tags sent there: the first relay
     * of their verified inbox, or null. Never the relay one of their wraps came in on, which
     * holds their inbox only by chance (docs/nip17-inbox-routing.md, Phase 4).
     */
    suspend fun inboxHintFor(database: GizaDatabase, publicKey: HexKey): String? =
        extractVerifiedAnnouncedRelays(
            database.nostrEventDao().getNostrEventsByPublicKeyAndKind(publicKey.lowercase(), DmRelayListEvent.KIND),
            publicKey,
        ).firstOrNull()?.url

    /**
     * The one answer to "where does a wrap for [recipient] go", for every producer of one
     * (docs/nip17-inbox-routing.md, Phase 2): each used to read the list itself, so a fix to one
     * missed the rest.
     */
    suspend fun targetsFor(database: GizaDatabase, recipient: HexKey): Targets {
        val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
            publicKey = recipient.lowercase(),
            kind = DmRelayListEvent.KIND,
        )
        val announced = extractVerifiedAnnouncedRelays(candidates, recipient)
        return Targets(relays = unionWithDefaults(announced), inboxKnown = announced.isNotEmpty())
    }

    /**
     * [raw] as a relay anyone else could dial, or null: [RelayUrlSecurity]'s `wss://` with no
     * loopback cleartext, and neither local nor unreachable from another machine. The one rule
     * for a relay this app tells strangers about, a DM relay list's and a group's alike.
     */
    fun publicRelayOrNull(raw: String): NormalizedRelayUrl? =
        RelayUrlSecurity
            .normalizeAllowedRelayUrlOrNull(raw, allowLoopbackCleartext = false)
            ?.takeIf { !it.isLocalHost() && it.isDialableFromOthers() }

    private fun sanitizePublicRelays(rawUrls: Sequence<String>): List<NormalizedRelayUrl> =
        rawUrls
            .mapNotNull(::publicRelayOrNull)
            .distinct()
            .take(MAX_ANNOUNCED_DM_RELAYS)
            .toList()

    /**
     * Parses `["relay", "<url>"]` tags from a `kind:10050` event, keeping only public `wss://`
     * (or upgraded `https://`) relays and bounding the result to [MAX_ANNOUNCED_DM_RELAYS].
     */
    fun parseAnnouncedRelays(tags: Array<Array<String>>): List<NormalizedRelayUrl> =
        sanitizePublicRelays(
            tags.asSequence()
                .filter { tag -> tag.size >= 2 && tag[0] == RelayTag.TAG_NAME }
                .map { tag -> tag[1] },
        )

    /** Validates and bounds raw room relay strings using the same strict public-`wss://` rules. */
    fun parseRoomRelays(rawRelays: List<String>): List<NormalizedRelayUrl> =
        sanitizePublicRelays(rawRelays.asSequence())

    /**
     * Selects the newest replaceable `kind:10050` candidate for [expectedAuthor] whose signature
     * verifies, skipping invalid or forged newer rows.
     */
    fun extractVerifiedEvent(
        candidates: List<NostrEvent>,
        expectedAuthor: HexKey,
    ): NostrEvent? =
        candidates
            .sortedWith(compareByDescending<NostrEvent> { it.createdAt.epochSeconds }.thenBy { it.id })
            .firstOrNull { candidate ->
                candidate.kind == DmRelayListEvent.KIND &&
                    candidate.pubKey.equals(expectedAuthor, ignoreCase = true) &&
                    candidate.sig.length == 128 &&
                    runCatching { candidate.toEvent().verify() }.getOrDefault(false)
            }

    /**
     * Extracts validated relays from the newest verified `kind:10050` candidate for
     * [expectedAuthor]. A newer verified empty list returns `emptyList()` without falling back
     * to older superseded events.
     */
    fun extractVerifiedAnnouncedRelays(
        candidates: List<NostrEvent>,
        expectedAuthor: HexKey,
    ): List<NormalizedRelayUrl> =
        extractVerifiedEvent(candidates, expectedAuthor)
            ?.let { parseAnnouncedRelays(it.tags) }
            .orEmpty()

    /** Unions [defaults] (first, preserved intact) with up to [MAX_ANNOUNCED_DM_RELAYS] announced relays. */
    fun unionWithDefaults(
        announced: List<NormalizedRelayUrl>,
        defaults: List<NormalizedRelayUrl> = Relays.DefaultDMRelayList,
    ): List<NormalizedRelayUrl> =
        (defaults + announced.take(MAX_ANNOUNCED_DM_RELAYS)).distinct()

    /** Unions [defaults], validated [roomRelays], and [userDmRelays] for outbound Marmot room traffic. */
    fun unionRoomRelays(
        roomRelays: List<String>,
        userDmRelays: List<NormalizedRelayUrl> = Relays.DefaultDMRelayList,
        defaults: List<NormalizedRelayUrl> = Relays.DefaultDMRelayList,
    ): List<NormalizedRelayUrl> =
        (defaults + parseRoomRelays(roomRelays) + userDmRelays).distinct()
}
