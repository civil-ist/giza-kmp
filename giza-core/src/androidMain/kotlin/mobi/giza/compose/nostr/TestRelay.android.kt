package mobi.giza.compose.nostr

import mobi.giza.compose.core.BuildConfig

/** `-Pgiza.testRelay=<url>` on a debug build; never anything on a release one. */
internal actual val testRelayOverride: String? =
    BuildConfig.GIZA_TEST_RELAY.takeIf { BuildConfig.DEBUG && it.isNotBlank() }
