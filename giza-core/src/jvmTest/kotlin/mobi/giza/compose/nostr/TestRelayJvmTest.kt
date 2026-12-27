package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.marmot.mip00KeyPackages.tags.RelaysTag
import com.vitorpamplona.quartz.marmot.mip02Welcome.tags.WelcomeRelaysTag
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import com.vitorpamplona.quartz.nip17Dm.settings.tags.RelayTag as DmRelayTag

/**
 * The relay a test build talks to instead of every other -- `Relays.testRelay`, Curare's
 * 334d2151, for a device run of the round-robin regression.
 *
 * What differs from Curare: Giza refuses cleartext to anything but loopback at every gate
 * ([RelayUrlSecurity]), and loopback is exactly what quartz drops from a key package, a Welcome
 * and a DM relay list. So a test relay here is a `wss://` *name*, and anything else is refused
 * rather than half-working.
 */
class TestRelayJvmTest {
    private val testRelay = RelayUrlNormalizer.normalize("wss://relay.e2e.test")
    private val emulatorHost = "wss://10.0.2.2:7777"

    @Test
    fun `a wss name is taken as the test relay`() {
        assertEquals(testRelay, parseTestRelay("wss://relay.e2e.test", allowLoopbackCleartext = false))
        assertEquals(testRelay, parseTestRelay("  wss://relay.e2e.test  ", allowLoopbackCleartext = false))
    }

    @Test
    fun `cleartext, an address, loopback or nothing is no test relay`() {
        assertNull(parseTestRelay(null, allowLoopbackCleartext = false))
        assertNull(parseTestRelay("", allowLoopbackCleartext = false))
        // Cleartext to a name: every socket in the app would refuse it.
        assertNull(parseTestRelay("ws://relay.e2e.test:7777", allowLoopbackCleartext = false))
        // Private and loopback addresses: quartz drops them from the tags a group is built from.
        assertNull(parseTestRelay(emulatorHost, allowLoopbackCleartext = false))
        assertNull(parseTestRelay("ws://127.0.0.1:7777", allowLoopbackCleartext = true))
        assertNull(parseTestRelay("ws://localhost:7777", allowLoopbackCleartext = true))
    }

    @Test
    fun `a test relay stands in for any relay`() {
        assertEquals(testRelay, relayOrTestRelay("wss://nos.lol", testRelay))
        assertEquals(testRelay, relayOrTestRelay("wss://relay.damus.io", testRelay))
    }

    @Test
    fun `without one every relay is itself`() {
        assertEquals(RelayUrlNormalizer.normalize("wss://nos.lol"), relayOrTestRelay("wss://nos.lol", null))
    }

    @Test
    fun `a test relay sets the dm relay overrides aside`() {
        val overrides = listOf(RelayUrlNormalizer.normalize("wss://dm.example.com"))
        assertEquals(emptyList(), relayOverridesUnder(testRelay, overrides))
        assertEquals(overrides, relayOverridesUnder(null, overrides))
    }

    @Test
    fun `a run that sets nothing gets the public relays`() {
        // No `giza.testRelay` in this JVM, so this is what every shipped build reads.
        assertNull(Relays.testRelay)
        assertEquals(3, Relays.DefaultNIP65List.size)
        assertEquals(true, Relays.eventPublishRelaySet.size >= 8)
    }

    @Test
    fun `quartz keeps a test name where it drops the emulator's host address`() {
        // A key package's relays: where an inviter fetches it from.
        assertEquals(listOf(testRelay), RelaysTag.parse(arrayOf("relays", testRelay.url)))
        assertNull(RelaysTag.parse(arrayOf("relays", emulatorHost)))
        // A Welcome's relays: where the invited member finds the group's events.
        assertEquals(listOf(testRelay), WelcomeRelaysTag.parse(arrayOf("relays", testRelay.url)))
        assertNull(WelcomeRelaysTag.parse(arrayOf("relays", emulatorHost)))
        // A DM relay list: where a ceremony's gift wraps are addressed.
        assertEquals(testRelay, DmRelayTag.parse(arrayOf("relay", testRelay.url)))
        assertNull(DmRelayTag.parse(arrayOf("relay", emulatorHost)))
    }
}
