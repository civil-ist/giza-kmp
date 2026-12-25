package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.nostr.SignInSync

/** Where a person's Blossom server list is asked for, and which list is believed. docs/p2p-media-webtorrent.md, D8. */
class BlossomServerListSyncTest {

    private val keyPair = KeyPair()
    private val me = keyPair.pubKey.toHexKey()

    private fun signed(kind: Int, createdAt: Long, tags: Array<Array<String>>, by: KeyPair = keyPair): NostrEvent {
        val event = NostrSignerSync(by).signNormal<Event>(createdAt = createdAt, kind = kind, tags = tags, content = "")
        return NostrEvent(
            id = event.id, pubKey = event.pubKey, kind = event.kind, tags = event.tags,
            content = event.content, sig = event.sig, createdAt = Instant.fromEpochSeconds(event.createdAt),
        )
    }

    private fun servers(createdAt: Long, vararg urls: String) =
        signed(BlossomServerListSync.KIND, createdAt, urls.map { arrayOf("server", it) }.toTypedArray())

    @Test
    fun `the list is asked for where sign-in asks - and on the person's own write relays`() {
        val relayList = signed(
            AdvertisedRelayListEvent.KIND, 1_800_000_000,
            arrayOf(arrayOf("r", "wss://mine.example", "write"), arrayOf("r", "wss://reading.example", "read")),
        )

        val requests = BlossomServerListSync.requests(me, relayList)

        val expected = SignInSync.bootstrapRelays.map { it.url } + RelayUrlNormalizer.normalize("wss://mine.example").url
        assertEquals(expected, requests.map { it.relayURL })
        requests.forEach { request ->
            assertEquals(BlossomServerListSync.PURPOSE, request.purpose)
            assertEquals(me, request.ownerPublicKey)
            val filter = request.synchronizationFilters.single()
            assertEquals(listOf(BlossomServerListSync.KIND), filter.kinds?.toList())
            assertEquals(listOf(me), filter.authors?.toList())
        }
    }

    @Test
    fun `with no relay list - or someone else's - only the sign-in relays are asked`() {
        assertEquals(SignInSync.bootstrapRelays.size, BlossomServerListSync.requests(me, null).size)
        val theirs = signed(AdvertisedRelayListEvent.KIND, 1, arrayOf(arrayOf("r", "wss://theirs.example")), by = KeyPair())
        assertEquals(SignInSync.bootstrapRelays.size, BlossomServerListSync.requests(me, theirs).size)
    }

    @Test
    fun `the newest list is read - in its order - https only and each server once`() {
        val older = servers(1_800_000_000, "https://old.example")
        val newer = servers(1_800_000_100, "https://b.example", "http://plain.example", "https://a.example", "https://b.example")

        assertEquals(listOf("https://b.example", "https://a.example"), BlossomServerListSync.serversOf(listOf(older, newer), me))
    }

    @Test
    fun `a newer list whose signature does not check is passed over - and so is someone else's`() {
        val real = servers(1_800_000_000, "https://real.example")
        val forged = servers(1_800_000_100, "https://forged.example").copy(sig = "0".repeat(128))
        val theirs = signed(BlossomServerListSync.KIND, 1_800_000_200, arrayOf(arrayOf("server", "https://theirs.example")), by = KeyPair())

        assertEquals(listOf("https://real.example"), BlossomServerListSync.serversOf(listOf(real, forged, theirs), me))
    }

    @Test
    fun `a newest list naming no servers says none - rather than falling back to an older one`() {
        val older = servers(1_800_000_000, "https://old.example")
        val emptied = servers(1_800_000_100)

        assertTrue(BlossomServerListSync.serversOf(listOf(older, emptied), me).isEmpty())
    }
}
