package mobi.giza.compose.database.repository

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.managers.MarmotStandIn

/**
 * The sender's own line is dated by the rumor it sent, to the second, after any bump that
 * kept two identical sends apart -- the time the recipients and the sender's other devices
 * file it under (docs/message-timestamps.md, Phase 1).
 */
class OwnMessageTimestampJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val senderKeys = KeyPair()
    private val senderHex = senderKeys.pubKey.toHexKey()
    private val peerHex = KeyPair().pubKey.toHexKey()
    private val repository = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
    private val second = 1_800_002_000L

    @Test
    fun `a NIP-17 send is dated by its rumor, including a bumped second send`() = runBlocking {
        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(senderHex, listOf(peerHex)))
        repository.sendClockEpochSecondsForTest = { second }

        repository.sendChatMessage(text = "twice", localChatRoom = room)
        repository.sendChatMessage(text = "twice", localChatRoom = room)

        val lines = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).map { it.chatMessage }
        assertEquals(2, lines.size)
        lines.forEach { line ->
            val payload = assertNotNull(db.giftWrapPayloadDao().getById(assertNotNull(line.giftWrapPayloadId)))
            assertEquals(payload.createdAt, line.createdAt)
        }
        assertEquals(
            listOf(Instant.fromEpochSeconds(second), Instant.fromEpochSeconds(second + 1)),
            lines.map { it.createdAt }.sorted(),
            "the second identical send is bumped a second, and its line with it",
        )
    }

    @Test
    fun `a Marmot send is dated by its inner event, including a bumped second send`() = runBlocking {
        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")
        val standIn = MarmotStandIn()
        val marmotRepo = DatabaseMarmotRepository(
            db,
            CoroutineScope(Dispatchers.Unconfined),
            keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName,
        )
        val roomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("timestamps"))
        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        repository.sendClockEpochSecondsForTest = { second }

        repository.sendChatMessage(text = "twice", localChatRoom = room)
        repository.sendChatMessage(text = "twice", localChatRoom = room)

        val lines = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }.filter { it.isUserMessage && it.content == "twice" }
        assertEquals(2, lines.size)
        lines.forEach { line ->
            val inner = assertNotNull(db.marmotInnerEventDao().getById(assertNotNull(line.marmotInnerEventId)))
            assertEquals(inner.createdAt, line.createdAt)
        }
        assertEquals(
            listOf(Instant.fromEpochSeconds(second), Instant.fromEpochSeconds(second + 1)),
            lines.map { it.createdAt }.sorted(),
        )
    }
}
