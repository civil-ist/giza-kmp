package mobi.giza.compose.nostr.media

import mobi.giza.compose.nostr.DisappearingMessages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** docs/p2p-media-webtorrent.md, D4: the offers and answers carried over Nostr. */
class PeerSignalsTest {

    private val offer = PeerSignal(
        type = PeerSignal.Type.OFFER,
        infoHashHex = "458082d024862ce065419740b852280730623299",
        offerIdHex = "00".repeat(20),
        peerIdHex = "2d4c54323130302d".padEnd(40, '0'),
        sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n",
    )

    @Test
    fun `a signal round trips through its JSON`() {
        val json = PeerSignals.encode(offer)
        assertEquals(
            """{"type":"offer","info_hash":"458082d024862ce065419740b852280730623299","offer_id":"${"00".repeat(20)}","peer_id":"${"2d4c54323130302d".padEnd(40, '0')}","sdp":"v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n"}""",
            json,
        )
        assertEquals(offer, PeerSignals.decode(json))
        assertEquals(offer.copy(type = PeerSignal.Type.ANSWER), PeerSignals.decode(PeerSignals.encode(offer.copy(type = PeerSignal.Type.ANSWER))))
    }

    @Test
    fun `a malformed signal decodes to null and cannot be encoded`() {
        assertNull(PeerSignals.decode("not json"))
        assertNull(PeerSignals.decode(PeerSignals.encode(offer).replace("\"offer\"", "\"hello\"")))
        assertNull(PeerSignals.decode(PeerSignals.encode(offer).replace("458082d0", "458082D0")))
        assertFailsWith<IllegalArgumentException> { PeerSignals.encode(offer.copy(offerIdHex = "00")) }
        assertFailsWith<IllegalArgumentException> { PeerSignals.encode(offer.copy(peerIdHex = "00")) }
        assertFailsWith<IllegalArgumentException> { PeerSignals.encode(offer.copy(sdp = "")) }
        assertFailsWith<IllegalArgumentException> { PeerSignals.encode(offer.copy(sdp = "x".repeat(PeerSignals.MAX_SDP_BYTES + 1))) }
    }

    @Test
    fun `the rumor expires in minutes - and a stamp keeps that expiry`() {
        val createdAt = 1_800_000_000L
        val tags = PeerSignals.rumorTags(createdAt)
        assertEquals(createdAt + PeerSignals.LIFETIME_SECONDS, DisappearingMessages.expirationOf(tags, createdAt))

        val stamped = DisappearingMessages.stamp(PeerSignals.KIND, createdAt, policy = DisappearingMessages.DAY, tags = tags)
        assertEquals(createdAt + PeerSignals.LIFETIME_SECONDS, DisappearingMessages.expirationOf(stamped, createdAt))
        assertEquals(1, stamped.count { it[0] == DisappearingMessages.TAG })
    }
}
