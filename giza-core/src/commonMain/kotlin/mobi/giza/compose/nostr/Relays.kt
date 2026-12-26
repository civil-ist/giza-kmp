package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip28PublicChat.list.tags.ChannelTag
import com.vitorpamplona.quartz.nip65RelayList.tags.AdvertisedRelayInfo
import com.vitorpamplona.quartz.nip65RelayList.tags.AdvertisedRelayType
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import mobi.giza.compose.getPlatform

@OptIn(ExperimentalAtomicApi::class)
object Relays {
    // Still on the mantra.press host four renames later -- Mantra to Curated, Curated
    // to Curare, Curare to Bennu, Bennu to Giza -- because this is a running relay, not a
    // brand string. It is in the bootstrap, publish, finder and DM sets, so pointing it at
    // a name nobody has stood up yet would take the app off the network. When a Giza relay
    // exists, add it beside this one rather than in its place: Bennu users are still here,
    // and a group with members on both apps needs a relay they share.
    val ephemeral = RelayUrlNormalizer.normalize("wss://ephemeral.mantra.press")

    val nos = RelayUrlNormalizer.normalize("wss://nos.lol")
    val mom = RelayUrlNormalizer.normalize("wss://nostr.mom")
    val primal = RelayUrlNormalizer.normalize("wss://relay.primal.net")
    val damus = RelayUrlNormalizer.normalize("wss://relay.damus.io")
    val wine = RelayUrlNormalizer.normalize("wss://nostr.wine")

    val where = RelayUrlNormalizer.normalize("wss://relay.noswhere.com")
    val elites = RelayUrlNormalizer.normalize("wss://nostrelites.org")

    val bitcoiner = RelayUrlNormalizer.normalize("wss://nostr.bitcoiner.social")
    val oxtr = RelayUrlNormalizer.normalize("wss://nostr.oxtr.dev")

    val nostoday = RelayUrlNormalizer.normalize("wss://search.nos.today")
    val antiprimal = RelayUrlNormalizer.normalize("wss://antiprimal.net")
    val ditto = RelayUrlNormalizer.normalize("wss://relay.ditto.pub")

    val auth = RelayUrlNormalizer.normalize("wss://auth.nostr1.com")
    val oxchat = RelayUrlNormalizer.normalize("wss://relay.0xchat.com")

    val news = RelayUrlNormalizer.normalize("wss://news.utxo.one")

    val purplepages = RelayUrlNormalizer.normalize("wss://purplepag.es")
    val coracle = RelayUrlNormalizer.normalize("wss://indexer.coracle.social")
    val userkinds = RelayUrlNormalizer.normalize("wss://user.kindpag.es")
    val yabu = RelayUrlNormalizer.normalize("wss://directory.yabu.me")
    val nostr1 = RelayUrlNormalizer.normalize("wss://profiles.nostr1.com")

    internal fun parseDmRelayOverrides(
        raw: String?,
        allowLoopbackCleartext: Boolean = RelayUrlSecurity.isLoopbackCleartextAllowed(),
    ): List<NormalizedRelayUrl> =
        raw?.split(",")
            ?.map { it.trim() }
            ?.mapNotNull { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it, allowLoopbackCleartext) }
            ?.distinct()
            .orEmpty()

    internal fun resolveDefaultDmRelays(
        overrides: List<NormalizedRelayUrl>,
    ): List<NormalizedRelayUrl> =
        if (overrides.isNotEmpty() && overrides.all { RelayUrlSecurity.isLoopbackRelay(it) }) {
            overrides
        } else {
            (overrides + ephemeral).distinct()
        }

    private val envDmRelayOverrides: List<NormalizedRelayUrl> by lazy {
        parseDmRelayOverrides(getPlatform().env("GIZA_DM_RELAYS"))
    }

    private val hostDmRelayOverrides = AtomicReference<List<NormalizedRelayUrl>>(emptyList())

    /**
     * Installs host-supplied DM relay overrides (direct comma-separated string and/or an optional
     * host-specific environment / Info.plist key) ahead of the library defaults.
     */
    internal fun installHostDmRelayOverrides(raw: String?, envVar: String? = null) {
        val fromRaw = parseDmRelayOverrides(raw)
        val fromEnv = envVar?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { parseDmRelayOverrides(getPlatform().env(it)) }
            .orEmpty()
        hostDmRelayOverrides.store((fromRaw + fromEnv).distinct())
    }

    internal fun resetHostDmRelayOverridesForTest() {
        hostDmRelayOverrides.store(emptyList())
    }

    private val dmRelayOverrides: List<NormalizedRelayUrl>
        get() = (hostDmRelayOverrides.load() + envDmRelayOverrides).distinct()

    val bootstrapInboxRelaySet: Set<NormalizedRelayUrl>
        get() = (dmRelayOverrides + listOf(ephemeral, damus, primal, mom, nos, bitcoiner, oxtr, yabu)).toSet()
    val eventFinderRelaySet: Set<NormalizedRelayUrl>
        get() = (dmRelayOverrides + listOf(ephemeral, wine, damus, mom, primal, nos, bitcoiner, oxtr)).toSet()
    val eventPublishRelaySet: Set<NormalizedRelayUrl>
        get() = (dmRelayOverrides + listOf(ephemeral, oxtr, damus, wine, mom, primal, nos, bitcoiner)).toSet()

    val negentropicRelaySet: Set<NormalizedRelayUrl>
        get() = (dmRelayOverrides + listOf(ephemeral, damus, yabu, oxtr, bitcoiner, nos)).toSet()
    val searchQuerableRelaySet = setOf(primal)

    val DefaultNIP65RelaySet = setOf(mom, nos, bitcoiner, wine)

    val DefaultNIP65List =
        listOf(
            AdvertisedRelayInfo(mom, AdvertisedRelayType.BOTH),
            AdvertisedRelayInfo(nos, AdvertisedRelayType.BOTH),
            AdvertisedRelayInfo(bitcoiner, AdvertisedRelayType.BOTH),
        )

    val DefaultGlobalRelays = listOf(wine, news)

    val DefaultDMRelayList: List<NormalizedRelayUrl>
        get() = resolveDefaultDmRelays(dmRelayOverrides)

    val DefaultSearchRelayList: Set<NormalizedRelayUrl>
        get() = (dmRelayOverrides + listOf(ephemeral, wine, where, nostoday, antiprimal, ditto)).toSet()

    val DefaultIndexerRelayList = setOf(purplepages, coracle, userkinds, yabu, nostr1)

    val DefaultChannels =
        listOf(
            // Anigma's Nostr
            ChannelTag("25e5c82273a271cb1a840d0060391a0bf4965cafeb029d5ab55350b418953fbb", nos),
            // Amethyst's Group
            ChannelTag("42224859763652914db53052103f0b744df79dfc4efef7e950fc0802fc3df3c5", nos),
        )
}