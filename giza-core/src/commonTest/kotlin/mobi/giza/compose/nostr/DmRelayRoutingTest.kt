package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.model.NostrEvent

class DmRelayRoutingTest {

    private suspend fun signedDmRelayList(
        keyPair: KeyPair,
        createdAt: Long,
        relays: List<String>,
    ): NostrEvent {
        val signer = NostrSignerSync(keyPair)
        val tags = relays.map { arrayOf("relay", it) }.toTypedArray()
        val event = signer.signNormal<Event>(
            createdAt = createdAt,
            kind = DmRelayListEvent.KIND,
            tags = tags,
            content = "",
        )
        return NostrEvent(
            id = event.id,
            pubKey = event.pubKey,
            kind = event.kind,
            tags = event.tags,
            content = event.content,
            sig = event.sig,
            createdAt = Instant.fromEpochSeconds(event.createdAt),
        )
    }

    @Test
    fun `parseAnnouncedRelays keeps public wss and https upgrades and deduplicates and caps at 5`() {
        val tags = arrayOf(
            arrayOf("p", "a".repeat(64)),
            arrayOf("relay", "wss://one.example"),
            arrayOf("relay", "HTTPS://two.example/"),
            arrayOf("relay", "wss://one.example"),
            arrayOf("relay", "wss://three.example"),
            arrayOf("relay", "wss://four.example"),
            arrayOf("relay", "wss://five.example"),
            arrayOf("relay", "wss://six.example"),
        )

        val parsed = DmRelayRouting.parseAnnouncedRelays(tags)

        assertEquals(
            listOf(
                "wss://one.example/",
                "wss://two.example/",
                "wss://three.example/",
                "wss://four.example/",
                "wss://five.example/",
            ),
            parsed.map { it.url },
        )
    }

    @Test
    fun `parseAnnouncedRelays rejects cleartext and credentials and control chars and loopback and LAN and single-label hosts`() {
        val tags = arrayOf(
            arrayOf("relay", "ws://cleartext.example"),
            arrayOf("relay", "http://http.example"),
            arrayOf("relay", "wss://user:pass@creds.example"),
            arrayOf("relay", "wss://bad host.example"),
            arrayOf("relay", "wss://bad\ncontrol.example"),
            arrayOf("relay", "wss://localhost"),
            arrayOf("relay", "wss://127.0.0.1"),
            arrayOf("relay", "wss://[::1]"),
            arrayOf("relay", "wss://192.168.1.50"),
            arrayOf("relay", "wss://10.0.0.5"),
            arrayOf("relay", "wss://box.local"),
            arrayOf("relay", "wss://intranet"),
            arrayOf("relay", "wss://valid.twentyone.ist"),
        )

        val parsed = DmRelayRouting.parseAnnouncedRelays(tags)

        assertEquals(listOf("wss://valid.twentyone.ist/"), parsed.map { it.url })
    }

    @Test
    fun `extractVerifiedAnnouncedRelays picks newest verified event and skips forged newer events`() = runTest {
        val alice = KeyPair()
        val mallory = KeyPair()
        val aliceHex = alice.pubKey.toHexKey()

        val olderValid = signedDmRelayList(alice, 1_000L, listOf("wss://older.example"))
        val newerValid = signedDmRelayList(alice, 2_000L, listOf("wss://newer.example"))
        val newerForgedBySig = newerValid.copy(
            id = "f".repeat(64),
            createdAt = Instant.fromEpochSeconds(3_000L),
            tags = arrayOf(arrayOf("relay", "wss://evil.example")),
            sig = "0".repeat(128),
        )
        val wrongAuthor = signedDmRelayList(mallory, 4_000L, listOf("wss://mallory.example"))
            .copy(pubKey = aliceHex)

        val extracted = DmRelayRouting.extractVerifiedAnnouncedRelays(
            candidates = listOf(olderValid, newerForgedBySig, wrongAuthor, newerValid),
            expectedAuthor = aliceHex,
        )

        assertEquals(listOf("wss://newer.example/"), extracted.map { it.url })
    }

    @Test
    fun `extractVerifiedAnnouncedRelays returns empty when newest verified kind 10050 clears relays`() = runTest {
        val alice = KeyPair()
        val aliceHex = alice.pubKey.toHexKey()

        val olderValid = signedDmRelayList(alice, 1_000L, listOf("wss://older.example"))
        val cleared = signedDmRelayList(alice, 2_000L, emptyList())

        val extracted = DmRelayRouting.extractVerifiedAnnouncedRelays(
            candidates = listOf(olderValid, cleared),
            expectedAuthor = aliceHex,
        )

        assertTrue(extracted.isEmpty(), "cleared newer kind:10050 must not resurrect superseded relays")
    }

    @Test
    fun `unionWithDefaults and unionRoomRelays preserve defaults first and deduplicate`() {
        val defaultRelay = RelayUrlNormalizer.normalize("wss://default.example")
        val inboxRelay = RelayUrlNormalizer.normalize("wss://inbox.example")
        val roomRelay = "wss://room.example/"
        val extraRoomRelay = "wss://default.example"

        val dmUnion = DmRelayRouting.unionWithDefaults(
            announced = listOf(defaultRelay, inboxRelay),
            defaults = listOf(defaultRelay),
        )
        assertEquals(listOf("wss://default.example/", "wss://inbox.example/"), dmUnion.map { it.url })

        val roomUnion = DmRelayRouting.unionRoomRelays(
            roomRelays = listOf("ws://bad.example", roomRelay, extraRoomRelay),
            userDmRelays = dmUnion,
            defaults = listOf(defaultRelay),
        )
        assertEquals(
            listOf("wss://default.example/", "wss://room.example/", "wss://inbox.example/"),
            roomUnion.map { it.url },
        )
    }

    @Test
    fun `extractVerifiedAnnouncedRelays uses NIP-01 lower event id tie-break on equal createdAt`() = runTest {
        val alice = KeyPair()
        val aliceHex = alice.pubKey.toHexKey()

        val evA = signedDmRelayList(alice, 5_000L, listOf("wss://tie-alpha.example"))
        val evB = signedDmRelayList(alice, 5_000L, listOf("wss://tie-beta.example"))
        val (lower, higher) = if (evA.id < evB.id) evA to evB else evB to evA

        val extracted = DmRelayRouting.extractVerifiedAnnouncedRelays(
            candidates = listOf(higher, lower),
            expectedAuthor = aliceHex,
        )

        assertEquals(DmRelayRouting.parseAnnouncedRelays(lower.tags), extracted)
    }

    @Test
    fun `parseAnnouncedRelays rejects non-dialable reserved and multicast IP literals via isDialableFromOthers`() {
        val tags = arrayOf(
            arrayOf("relay", "wss://0.0.0.0"),
            arrayOf("relay", "wss://192.0.2.1"),
            arrayOf("relay", "wss://224.0.0.1"),
            arrayOf("relay", "wss://[2001:db8::1]"),
            arrayOf("relay", "wss://valid.twentyone.ist"),
        )

        val parsed = DmRelayRouting.parseAnnouncedRelays(tags)

        assertEquals(listOf("wss://valid.twentyone.ist/"), parsed.map { it.url })
    }
}
