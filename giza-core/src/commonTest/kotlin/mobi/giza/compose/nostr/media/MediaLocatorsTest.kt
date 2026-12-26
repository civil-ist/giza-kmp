package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.EncryptedMediaReferenceV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.marmot.appComponents.MediaLocatorV2
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import mobi.giza.compose.nostr.DisappearingMessages.DAY
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/p2p-media-webtorrent.md, D3, D5, D9 and D10: locators, the fetch order and lifetimes. */
class MediaLocatorsTest {

    private val infoHash = ByteArray(20) { it.toByte() }
    private val ciphertextSha256 = ByteArray(32) { 0x11 }
    private val blossomUrl = "https://blossom.example/" + ciphertextSha256.toHexKey()

    private fun reference(locators: List<MediaLocatorV2>) = EncryptedMediaReferenceV2(
        locators = locators,
        ciphertextSha256 = ciphertextSha256,
        plaintextSha256 = ByteArray(32) { 0x22 },
        nonce = ByteArray(EncryptedMediaV2.NONCE_LENGTH) { 0x33 },
        mediaType = "image/jpeg",
        filename = "photo.jpg",
    )

    @Test
    fun `the torrent locator comes first - and the imeta tag round trips through marmot-kmp`() {
        val locators = MediaLocators.forSending(infoHash, blossomUrl)
        assertEquals(listOf(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1), locators.map { it.kind })

        val tag = reference(locators).toImetaTag()
        assertEquals("v encrypted-media-v2", tag[1])
        assertEquals("locator webtorrent-v1 magnet:?xt=urn:btih:" + infoHash.toHexKey(), tag[2])
        assertEquals("locator blossom-v1 $blossomUrl", tag[3])

        val parsed = EncryptedMediaV2.parseImetaTag(tag)
        assertContentEquals(infoHash, MediaLocators.infoHashOf(parsed))
        assertEquals(locators, parsed.locators)
    }

    @Test
    fun `an attachment needs a torrent - a Blossom copy - or both`() {
        assertEquals(1, MediaLocators.forSending(infoHash, null).size)
        assertEquals(1, MediaLocators.forSending(null, blossomUrl).size)
        assertFailsWith<IllegalArgumentException> { MediaLocators.forSending(null, null) }
    }

    @Test
    fun `a White Noise tag with only Blossom has no torrent - and is fetched from Blossom`() {
        val whiteNoise = reference(listOf(MediaLocatorV2(MediaLocators.BLOSSOM_V1, blossomUrl)))
        assertNull(MediaLocators.infoHashOf(whiteNoise))
        assertEquals(
            listOf(MediaSource.Blossom(blossomUrl)),
            MediaSources.fetchOrder(whiteNoise, setOf(MediaLocators.BLOSSOM_V1), emptyList()),
        )
    }

    @Test
    fun `the fetch order is torrent with web seeds - then Blossom - then the group's fallback`() {
        val both = reference(MediaLocators.forSending(infoHash, blossomUrl))
        val order = MediaSources.fetchOrder(
            both,
            allowedLocatorKinds = setOf(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1),
            defaultBlossomEndpoints = listOf("https://fallback.example/"),
        )
        val fallback = "https://fallback.example/" + ciphertextSha256.toHexKey()
        assertEquals(
            listOf(
                MediaSource.Torrent(infoHash.toHexKey(), listOf(blossomUrl, fallback)),
                MediaSource.Blossom(blossomUrl),
                MediaSource.Blossom(fallback),
            ),
            order,
        )
    }

    @Test
    fun `a locator kind the group has not allowed is skipped - and a NIP-17 room allows every kind`() {
        val torrentOnly = reference(MediaLocators.forSending(infoHash, null))
        assertEquals(emptyList(), MediaSources.fetchOrder(torrentOnly, setOf(MediaLocators.BLOSSOM_V1), emptyList()))
        assertEquals(
            listOf(MediaSource.Torrent(infoHash.toHexKey(), emptyList())),
            MediaSources.fetchOrder(torrentOnly, allowedLocatorKinds = null, defaultBlossomEndpoints = emptyList()),
        )
    }

    @Test
    fun `a kind-15 message's content is the Blossom URL when there is one - else the magnet`() {
        assertEquals(blossomUrl, MediaLocators.nip17ContentUrl(infoHash, blossomUrl))
        assertEquals(Torrents.magnetUri(infoHash), MediaLocators.nip17ContentUrl(infoHash, null))
    }

    @Test
    fun `seeding ends at the message's expiry or the cap - whichever is first`() {
        val sentAt = 1_800_000_000L
        assertEquals(sentAt + DAY, MediaLifetimes.seedingEndsAt(sentAt, sentAt + DAY))
        assertEquals(sentAt + MediaLifetimes.SEEDING_CAP_SECONDS, MediaLifetimes.seedingEndsAt(sentAt, null))
        assertEquals(sentAt + MediaLifetimes.SEEDING_CAP_SECONDS, MediaLifetimes.seedingEndsAt(sentAt, sentAt + 365 * DAY))
    }

    @Test
    fun `only small attachments fetch without a tap`() {
        assertTrue(MediaLifetimes.fetchesAutomatically(1))
        assertTrue(MediaLifetimes.fetchesAutomatically(MediaLifetimes.AUTO_FETCH_MAX_BYTES))
        assertFalse(MediaLifetimes.fetchesAutomatically(MediaLifetimes.AUTO_FETCH_MAX_BYTES + 1))
        assertFalse(MediaLifetimes.fetchesAutomatically(0))
    }
}
