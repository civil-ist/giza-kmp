package mobi.giza.compose.nostr.media

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent

/**
 * docs/p2p-media-webtorrent.md, D4: a peer signal that arrives in the stored fallback wrap
 * (kind 1059) is handed to the peer-signal inbox, never filed as a message, and its wrap is
 * dropped as an expired one is, so a re-sync does not open it again.
 */
class PeerSignalFallbackJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val me = KeyPair()
    private val meHex = me.pubKey.toHexKey()
    private val sender = NostrSignerInternal(KeyPair())

    @Test
    fun `a stored peer signal reaches the inbox and is never filed`() = runBlocking {
        while (PeerSignalInbox.pollOpened() != null) Unit

        val signal = PeerSignal(
            type = PeerSignal.Type.OFFER,
            infoHashHex = "d54c6fd2d929b4b17310323aec5d2c149dfc4b6e",
            offerIdHex = "11".repeat(20),
            peerIdHex = "22".repeat(20),
            sdp = "v=0\r\n",
        )
        val wrap = PeerSignalWraps.wrap(sender, meHex, signal, Clock.System.now().epochSeconds, ephemeral = false)
        val wrapEvent = NostrEvent(
            id = wrap.id, pubKey = wrap.pubKey, kind = wrap.kind, tags = wrap.tags, content = wrap.content,
            sig = wrap.sig, createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )

        db.nostrDao().storeNostrEvent(
            nostrEvent = wrapEvent,
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = me,
        )

        val (recipient, opened) = assertNotNull(PeerSignalInbox.pollOpened())
        assertEquals(meHex, recipient, "the signal does not say whose it is")
        assertEquals(PeerSignalWraps.Opened(sender.pubKey, signal), opened.copy(createdAt = null))
        assertNull(PeerSignalInbox.pollOpened())
        assertTrue(db.giftWrapPayloadDao().observeUnsealedGiftWrapPayloads(meHex).first().isEmpty())
        assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(meHex).isEmpty())
        assertTrue(db.disappearingDao().isTombstoned(wrap.id), "the wrap is dropped as an expired one is")
    }
}
