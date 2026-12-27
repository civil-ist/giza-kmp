package mobi.giza.compose.nostr

import co.touchlab.kermit.Logger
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
    /**
     * The one relay a test build talks to instead of all of the ones below, or null.
     *
     * Every relay in this object resolves through it, so each set collapses to that one relay
     * and no relay the app chooses for itself is a public one. A relay somebody else names -- in
     * their relay list, or as a hint on an event -- is still theirs to name, which in a run whose
     * every identity is built this way is the same relay. For a device run of the round-robin
     * regression, which needs seven test identities and fifty proposals kept off the public
     * relays. See [parseTestRelay] for why it has to be a `wss://` name, and [testRelayOverride]
     * for why a release build cannot have one.
     */
    val testRelay: NormalizedRelayUrl? = run {
        val raw = testRelayOverride
        parseTestRelay(raw).also {
            when {
                it != null -> Logger.withTag("Relays").w { "Test relay ${it.url} stands in for every relay" }
                raw != null -> Logger.withTag("Relays").w { "Test relay $raw refused: it has to be a wss:// name" }
            }
        }
    }

    private fun relay(url: String): NormalizedRelayUrl = relayOrTestRelay(url, testRelay)

    // Still on the mantra.press host four renames later -- Mantra to Curated, Curated
    // to Curare, Curare to Bennu, Bennu to Giza -- because this is a running relay, not a
    // brand string. It is in the bootstrap, publish, finder and DM sets, so pointing it at
    // a name nobody has stood up yet would take the app off the network. When a Giza relay
    // exists, add it beside this one rather than in its place: Bennu users are still here,
    // and a group with members on both apps needs a relay they share.
    val ephemeral = relay("wss://ephemeral.mantra.press")

    val nos = relay("wss://nos.lol")
    val mom = relay("wss://nostr.mom")
    val primal = relay("wss://relay.primal.net")
    val damus = relay("wss://relay.damus.io")
    val wine = relay("wss://nostr.wine")

    val where = relay("wss://relay.noswhere.com")
    val elites = relay("wss://nostrelites.org")

    val bitcoiner = relay("wss://nostr.bitcoiner.social")
    val oxtr = relay("wss://nostr.oxtr.dev")

    val nostoday = relay("wss://search.nos.today")
    val antiprimal = relay("wss://antiprimal.net")
    val ditto = relay("wss://relay.ditto.pub")

    val auth = relay("wss://auth.nostr1.com")
    val oxchat = relay("wss://relay.0xchat.com")

    val news = relay("wss://news.utxo.one")

    val purplepages = relay("wss://purplepag.es")
    val coracle = relay("wss://indexer.coracle.social")
    val userkinds = relay("wss://user.kindpag.es")
    val yabu = relay("wss://directory.yabu.me")
    val nostr1 = relay("wss://profiles.nostr1.com")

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
        get() = relayOverridesUnder(testRelay, (hostDmRelayOverrides.load() + envDmRelayOverrides).distinct())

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
        ).distinctBy { it.relayUrl }

    val DefaultGlobalRelays = listOf(wine, news).distinct()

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