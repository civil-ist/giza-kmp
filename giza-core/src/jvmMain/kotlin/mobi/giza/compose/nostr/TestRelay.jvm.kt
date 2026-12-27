package mobi.giza.compose.nostr

/** `-Dgiza.testRelay=<url>` on the desktop run. */
internal actual val testRelayOverride: String? =
    System.getProperty("giza.testRelay")?.takeIf { it.isNotBlank() }
