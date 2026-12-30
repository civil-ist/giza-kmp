package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import mobi.giza.compose.nostr.MarmotDirectMessage
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The nearby key's NIP-17 (D14): Giza's own wraps, and a stock client's legacy `v2:` ones. */
class BitchatNostrJvmTest {
    private val alice = KeyPair()
    private val bob = KeyPair()
    private val bobHex = bob.pubKey.toHexKey()
    private val now = 1_800_000_000L

    @Test
    fun `a wrap from the nearby key opens for its recipient and nobody else`() {
        val wrap = BitchatNostr.wrap(alice, bobHex, "bitchat1:abc", now, expiresAt = now + 86_400, random = Random(1))
        assertEquals(GiftWrapEvent.KIND, wrap.kind)
        val opened = assertNotNull(BitchatNostr.open(wrap, bob))
        assertEquals(alice.pubKey.toHexKey(), opened.senderPublicKey)
        assertEquals("bitchat1:abc", opened.content)
        assertEquals(now, opened.createdAt)
        assertNull(BitchatNostr.open(wrap, KeyPair()))
    }

    /** What a stock client sends before it has heard NIP-44 from a peer (check 11). */
    private fun legacyWrap(rumorTags: Array<Array<String>>, rumorAuthor: KeyPair = alice): Event {
        val rumor = MarmotDirectMessage.rumor(rumorAuthor.pubKey.toHexKey(), 14, now, rumorTags, "bitchat1:legacy")
        val sealContent = BitchatLegacyEnvelope.seal(rumor.toJson().encodeToByteArray(), alice.privKey!!, bobHex, Random(2).nextBytes(24))
        val seal: SealEvent = NostrSignerSync(alice).sign(now, SealEvent.KIND, emptyArray(), sealContent)
        val wrapKey = KeyPair()
        val wrapContent = BitchatLegacyEnvelope.seal(seal.toJson().encodeToByteArray(), wrapKey.privKey!!, bobHex, Random(3).nextBytes(24))
        return NostrSignerSync(wrapKey).sign(now, GiftWrapEvent.KIND, arrayOf(arrayOf("p", bobHex)), wrapContent)
    }

    @Test
    fun `a stock client's legacy envelope opens on both layers`() {
        val opened = assertNotNull(BitchatNostr.open(legacyWrap(arrayOf(arrayOf("p", bobHex))), bob))
        assertEquals("bitchat1:legacy", opened.content)
        assertNotNull(BitchatNostr.open(legacyWrap(emptyArray()), bob))
    }

    @Test
    fun `a legacy rumor with other tags, or claiming another author, is refused`() {
        assertNull(BitchatNostr.open(legacyWrap(arrayOf(arrayOf("p", bobHex), arrayOf("e", "00".repeat(32)))), bob))
        assertNull(BitchatNostr.open(legacyWrap(arrayOf(arrayOf("p", bobHex)), rumorAuthor = KeyPair()), bob))
    }

    @Test
    fun `the nearby key's relay list is a kind 10050 of its relays`() {
        val list = BitchatNostr.relayList(alice, BitchatNostr.BITCHAT_RELAYS, now)
        assertEquals(10050, list.kind)
        assertEquals(BitchatNostr.BITCHAT_RELAYS, list.tags.map { it[1] })
        assertTrue(list.tags.all { it[0] == "relay" })
    }
}
