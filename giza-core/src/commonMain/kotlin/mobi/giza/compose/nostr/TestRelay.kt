package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.isLocalHost

/**
 * The one relay a test build was told to use in place of every other, or null.
 *
 * Read once, by [Relays.testRelay]. Set from outside the code on purpose -- a Gradle property
 * for an Android debug build, a system property for the desktop target -- so a release build
 * cannot carry one: the Android field is empty in every build type but debug, whatever the
 * property says.
 */
internal expect val testRelayOverride: String?

/**
 * [raw] as a test relay, or null when it cannot be one.
 *
 * **It has to be a `wss://` name.** Every socket refuses cleartext to anything but loopback
 * ([RelayUrlSecurity]), and quartz drops loopback, private addresses and `*.local` from a key
 * package's relays, a Welcome's and a DM relay list -- the three places a group is assembled
 * from. A reserved `.test` name with a certificate the device trusts passes both.
 */
internal fun parseTestRelay(
    raw: String?,
    allowLoopbackCleartext: Boolean = RelayUrlSecurity.isLoopbackCleartextAllowed(),
): NormalizedRelayUrl? =
    raw?.takeIf { it.isNotBlank() }
        ?.let { RelayUrlSecurity.normalizeAllowedRelayUrlOrNull(it, allowLoopbackCleartext) }
        ?.takeUnless { it.isLocalHost() }

/** [url], unless a [testRelay] stands in for every relay. Apart from [Relays] so it can be tested. */
internal fun relayOrTestRelay(url: String, testRelay: NormalizedRelayUrl?): NormalizedRelayUrl =
    testRelay ?: RelayUrlNormalizer.normalize(url)

/**
 * The DM relay overrides, set aside while a test relay stands in: they would put relays beside it
 * in every set, and the point of a test relay is that the app chooses no other.
 */
internal fun relayOverridesUnder(
    testRelay: NormalizedRelayUrl?,
    overrides: List<NormalizedRelayUrl>,
): List<NormalizedRelayUrl> = if (testRelay != null) emptyList() else overrides
