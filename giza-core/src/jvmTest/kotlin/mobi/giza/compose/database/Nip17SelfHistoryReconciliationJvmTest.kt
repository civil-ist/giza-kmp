package mobi.giza.compose.database

import androidx.room3.Room
import androidx.room3.useReaderConnection
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatReaction
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.notifications.NotificationClassifier

class Nip17SelfHistoryReconciliationJvmTest {
    private val dbs = mutableListOf<GizaDatabase>()

    @AfterTest
    fun tearDown() {
        dbs.forEach { it.close() }
        dbs.clear()
    }

    private fun openDb(): GizaDatabase =
        getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { dbs += it }

    private suspend fun seedUsers(db: GizaDatabase, meHex: String, peerHex: String) {
        val anchorA = "a".repeat(64)
        val anchorB = "b".repeat(64)
        db.nostrEventDao().upsert(
            NostrEvent(id = anchorA, pubKey = meHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.nostrEventDao().upsert(
            NostrEvent(id = anchorB, pubKey = peerHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        db.profileDao().upsert(Profile(publicKey = meHex, userName = "Me", nostrEventId = anchorA))
        db.profileDao().upsert(Profile(publicKey = peerHex, userName = "Peer", nostrEventId = anchorB))
    }

    @Test
    fun senderDeviceDeduplicatesReturningSelfCopyAndSecondDeviceImportsSelfMessageAsSentWithZeroUnread() =
        runBlocking<Unit> {
            val me = KeyPair()
            val meHex = me.pubKey.toHexKey()
            val peerHex = KeyPair().pubKey.toHexKey()

            val senderDb = openDb()
            val secondDeviceDb = openDb()
            seedUsers(senderDb, meHex, peerHex)
            seedUsers(secondDeviceDb, meHex, peerHex)

            val senderRoom = assertNotNull(senderDb.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
            val secondRoom = assertNotNull(secondDeviceDb.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
            assertEquals(senderRoom.chatRoom.id, secondRoom.chatRoom.id)
            val roomId = senderRoom.chatRoom.id

            val createdAt = Instant.fromEpochSeconds(1_700_123_456L)
            val tags = arrayOf(arrayOf("p", peerHex))
            val content = "NIP-17 message from device 1"

            // Outbound message stored by sendChatMessage uses canonical rumorEventId().
            val canonicalPrototype = GiftWrapPayload(
                id = "temp",
                kind = ChatMessageEvent.KIND,
                tags = tags,
                createdAt = createdAt,
                content = content,
                chatRoomId = roomId,
                publicKey = meHex,
            )
            val canonicalRumorId = canonicalPrototype.rumorEventId()
            senderDb.giftWrapPayloadDao().upsert(canonicalPrototype.copy(id = canonicalRumorId))
            senderDb.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = meHex,
                    isUserMessage = true,
                    giftWrapPayloadId = canonicalRumorId,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = roomId,
                    content = content,
                    createdAt = createdAt,
                ),
            )

            // Returning copy on sending device carries a distinct seal id ("2"...), same canonical rumor hash.
            val seal1Id = "2".repeat(64)
            val returningPayload = GiftWrapPayload(
                id = seal1Id,
                kind = ChatMessageEvent.KIND,
                tags = tags,
                createdAt = createdAt,
                content = content,
                chatRoomId = roomId,
                publicKey = meHex,
            )
            senderDb.giftWrapPayloadDao().upsert(returningPayload)
            senderDb.nostrDao().persistInboundChatMessage(returningPayload, me)

            val senderMessages = senderDb.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            assertEquals(1, senderMessages.size)
            assertEquals(canonicalRumorId, senderMessages.single().chatMessage.giftWrapPayloadId)

            // Second device (no prior outbound row) receives the sender copy and imports it as sent, 0 unread, silent.
            secondDeviceDb.giftWrapPayloadDao().upsert(returningPayload)
            secondDeviceDb.nostrDao().persistInboundChatMessage(returningPayload, me)

            val secondMessages = secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            assertEquals(1, secondMessages.size)
            val imported = secondMessages.single().chatMessage
            assertTrue(imported.isUserMessage)
            assertEquals(content, imported.content)
            assertEquals(0, secondDeviceDb.notificationDao().unreadCount(roomId))
            assertNull(NotificationClassifier.categoryOf(imported))

            // Duplicate inbound wrap for the same canonical rumor must also deduplicate on second device.
            val seal2Id = "4".repeat(64)
            val duplicatePayload = returningPayload.copy(id = seal2Id)
            secondDeviceDb.giftWrapPayloadDao().upsert(duplicatePayload)
            secondDeviceDb.nostrDao().persistInboundChatMessage(duplicatePayload, me)

            val secondAfterDup = secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            assertEquals(1, secondAfterDup.size)

            // Peer-authored inbound messages must skip own-account dedup and file with isUserMessage = false.
            val peerPayload = GiftWrapPayload(
                id = "5".repeat(64),
                kind = ChatMessageEvent.KIND,
                tags = arrayOf(arrayOf("p", meHex)),
                createdAt = createdAt,
                content = content,
                chatRoomId = roomId,
                publicKey = peerHex,
            )
            secondDeviceDb.giftWrapPayloadDao().upsert(peerPayload)
            secondDeviceDb.nostrDao().persistInboundChatMessage(peerPayload, me)

            val afterPeer = secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            assertEquals(2, afterPeer.size)
            val peerMsg = assertNotNull(secondDeviceDb.chatMessageDao().getChatMessagesByGiftWrapPayloadId("5".repeat(64)))
            assertEquals(false, peerMsg.isUserMessage)
            assertEquals(1, secondDeviceDb.notificationDao().unreadCount(roomId))

            // Peer-authored duplicate second seal must also deduplicate cleanly.
            val peerDupPayload = peerPayload.copy(id = "6".repeat(64))
            secondDeviceDb.giftWrapPayloadDao().upsert(peerDupPayload)
            secondDeviceDb.nostrDao().persistInboundChatMessage(peerDupPayload, me)
            assertEquals(2, secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId).size)
            assertEquals(1, secondDeviceDb.notificationDao().unreadCount(roomId))

            // More than 16 matching-content same-timestamp candidates in the room must never miss a duplicate.
            val sharedContent = "identical-content-batch"
            repeat(20) { idx ->
                val batchId = "7${idx.toString().padStart(63, '0')}"
                val batchPayload = peerPayload.copy(
                    id = batchId,
                    tags = arrayOf(arrayOf("p", meHex), arrayOf("client", "batch-$idx")),
                    content = sharedContent,
                )
                secondDeviceDb.giftWrapPayloadDao().upsert(batchPayload)
                secondDeviceDb.nostrDao().persistInboundChatMessage(batchPayload, me)
            }
            assertEquals(22, secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId).size)

            val dupBatch0 = peerPayload.copy(
                id = "8".repeat(64),
                tags = arrayOf(arrayOf("p", meHex), arrayOf("client", "batch-0")),
                content = sharedContent,
            )
            secondDeviceDb.giftWrapPayloadDao().upsert(dupBatch0)
            secondDeviceDb.nostrDao().persistInboundChatMessage(dupBatch0, me)
            assertEquals(22, secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId).size)

            val dupBatch19 = peerPayload.copy(
                id = "9".repeat(64),
                tags = arrayOf(arrayOf("p", meHex), arrayOf("client", "batch-19")),
                content = sharedContent,
            )
            secondDeviceDb.giftWrapPayloadDao().upsert(dupBatch19)
            secondDeviceDb.nostrDao().persistInboundChatMessage(dupBatch19, me)
            assertEquals(22, secondDeviceDb.chatMessageDao().getChatMessagesByChatRoomId(roomId).size)
        }

    @Test
    fun unfiledSelfEchoDoesNotShadowSentRumorAliasesOrReactions() = runBlocking<Unit> {
        val me = KeyPair()
        val meHex = me.pubKey.toHexKey()
        val peerHex = KeyPair().pubKey.toHexKey()
        val db = openDb()
        seedUsers(db, meHex, peerHex)

        val localRoom = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
        val roomId = localRoom.chatRoom.id
        val createdAt = Instant.fromEpochSeconds(1_700_200_000L)
        val tags = arrayOf(arrayOf("p", peerHex))
        val content = "Local send before echo"

        val prototype = GiftWrapPayload(
            id = "temp",
            kind = ChatMessageEvent.KIND,
            tags = tags,
            createdAt = createdAt,
            content = content,
            chatRoomId = roomId,
            publicKey = meHex,
        )
        val canonicalRumorId = prototype.rumorEventId()
        db.giftWrapPayloadDao().upsert(prototype.copy(id = canonicalRumorId))
        db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = meHex,
                isUserMessage = true,
                giftWrapPayloadId = canonicalRumorId,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = roomId,
                content = content,
                createdAt = createdAt,
            ),
        )

        // Returning self-echo sits in GiftWrapPayload under its seal id, unfiled in ChatMessage.
        val echoSealId = "e".repeat(64)
        db.giftWrapPayloadDao().upsert(prototype.copy(id = echoSealId))
        db.nostrDao().persistInboundChatMessage(prototype.copy(id = echoSealId), me)

        // Reaction targets the canonical rumor id of the locally-sent message.
        val reaction = ChatReaction(
            eventId = "r".repeat(64),
            chatRoomId = roomId,
            targetEventId = canonicalRumorId,
            reactorPublicKey = peerHex,
            emoji = "👍",
            createdAt = createdAt,
        )
        db.chatReactionDao().upsert(reaction)

        val repo = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
        val aliases = repo.observeNip17RumorAliasesByChatRoomId(roomId).first()
        assertFalse(aliases.containsKey(canonicalRumorId), "Unfiled self-echo must not shadow local canonical rumor id")

        val reactions = repo.observeChatReactionsByChatRoomId(roomId).first()
        assertEquals(canonicalRumorId, reactions.single().targetEventId)
    }

    @Test
    fun unfiledDuplicateInboundSealDoesNotShadowFiledRumorAliasesOrReactions() = runBlocking<Unit> {
        val me = KeyPair()
        val meHex = me.pubKey.toHexKey()
        val peerHex = KeyPair().pubKey.toHexKey()
        val db = openDb()
        seedUsers(db, meHex, peerHex)

        val localRoom = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
        val roomId = localRoom.chatRoom.id
        val createdAt = Instant.fromEpochSeconds(1_700_300_000L)
        val tags = arrayOf(arrayOf("p", meHex))
        val content = "Inbound with duplicate wraps"

        // Filed under seal1 ("11..."), then duplicate seal2 ("ff...") arrives later and sorts after seal1.
        val seal1Id = "1".repeat(64)
        val seal2Id = "f".repeat(64)
        val base = GiftWrapPayload(
            id = seal1Id,
            kind = ChatMessageEvent.KIND,
            tags = tags,
            createdAt = createdAt,
            content = content,
            chatRoomId = roomId,
            publicKey = peerHex,
        )
        val canonicalRumorId = base.rumorEventId()

        db.giftWrapPayloadDao().upsert(base)
        db.nostrDao().persistInboundChatMessage(base, me)

        db.giftWrapPayloadDao().upsert(base.copy(id = seal2Id))
        db.nostrDao().persistInboundChatMessage(base.copy(id = seal2Id), me)

        db.chatReactionDao().upsert(
            ChatReaction(
                eventId = "a".repeat(64),
                chatRoomId = roomId,
                targetEventId = canonicalRumorId,
                reactorPublicKey = meHex,
                emoji = "🔥",
                createdAt = createdAt,
            ),
        )

        val repo = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
        val aliases = repo.observeNip17RumorAliasesByChatRoomId(roomId).first()
        assertEquals(seal1Id, aliases[canonicalRumorId])

        val reactions = repo.observeChatReactionsByChatRoomId(roomId).first()
        assertEquals(seal1Id, reactions.single().targetEventId)
    }

    @Test
    fun mixedCaseSenderPublicKeyDeduplicatesAgainstFiledLowercaseRumor() = runBlocking<Unit> {
        val me = KeyPair()
        val meHex = me.pubKey.toHexKey()
        val peerHex = KeyPair().pubKey.toHexKey()
        val db = openDb()
        seedUsers(db, meHex, peerHex)

        val localRoom = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
        val roomId = localRoom.chatRoom.id
        val createdAt = Instant.fromEpochSeconds(1_700_400_000L)
        val tags = arrayOf(arrayOf("p", meHex))
        val content = "Mixed-case pubkey duplicate"

        val first = GiftWrapPayload(
            id = "2".repeat(64),
            kind = ChatMessageEvent.KIND,
            tags = tags,
            createdAt = createdAt,
            content = content,
            chatRoomId = roomId,
            publicKey = peerHex.lowercase(),
        )
        db.giftWrapPayloadDao().upsert(first)
        db.nostrDao().persistInboundChatMessage(first, me)

        val second = first.copy(id = "3".repeat(64), publicKey = peerHex.uppercase())
        db.giftWrapPayloadDao().upsert(second)
        db.nostrDao().persistInboundChatMessage(second, me)

        assertEquals(1, db.chatMessageDao().getChatMessagesByChatRoomId(roomId).size)
    }

    @Test
    fun sendChatMessageAtomicallyPersistsPayloadAndRowSoReturningSelfEchoDeduplicatesCleanly() =
        runBlocking<Unit> {
            val me = KeyPair()
            val meHex = me.pubKey.toHexKey()
            val peerHex = KeyPair().pubKey.toHexKey()
            val db = openDb()
            seedUsers(db, meHex, peerHex)

            val localRoom = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(peerHex)))
            val roomId = localRoom.chatRoom.id
            val repo = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))

            repo.sendChatMessage(
                localChatRoom = localRoom,
                text = "Atomic outbound test",
            )

            val filedRow = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single().chatMessage
            val storedPayload = assertNotNull(db.giftWrapPayloadDao().getById(assertNotNull(filedRow.giftWrapPayloadId)))

            val echo = storedPayload.copy(id = "d".repeat(64))
            db.giftWrapPayloadDao().upsert(echo)
            db.nostrDao().persistInboundChatMessage(echo, me)

            assertEquals(1, db.chatMessageDao().getChatMessagesByChatRoomId(roomId).size)
            assertFalse(repo.observeNip17RumorAliasesByChatRoomId(roomId).first().containsKey(storedPayload.id))
        }

    @Test
    fun dedupAndFiledAliasQueriesUseChatRoomIndexWithoutFullTableScans() = runBlocking<Unit> {
        val db = openDb()

        suspend fun explain(sql: String): List<String> = db.useReaderConnection { connection ->
            connection.usePrepared("EXPLAIN QUERY PLAN $sql") { stmt ->
                buildList {
                    while (stmt.step()) {
                        add(stmt.getText(3))
                    }
                }
            }
        }

        val candidatesPlan = explain(
            """
            SELECT p.* FROM GiftWrapPayload p
            INNER JOIN ChatMessage m ON m.giftWrapPayloadId = p.id
            WHERE m.chatRoomId = 'room' AND p.chatRoomId = 'room'
              AND p.kind = 14 AND LOWER(p.publicKey) = LOWER('pub')
              AND p.createdAt = 1700000000 AND p.content = 'hi' AND p.id != 'other'
            ORDER BY p.id ASC
            """.trimIndent(),
        )
        assertTrue(candidatesPlan.none { it.contains("SCAN ") }, "Unexpected scan in $candidatesPlan")
        assertTrue(candidatesPlan.any { it.contains("index_ChatMessage_chatRoomId") }, "Missing room index in $candidatesPlan")

        val filedAliasPlan = explain(
            """
            SELECT p.* FROM GiftWrapPayload p
            INNER JOIN ChatMessage m ON m.giftWrapPayloadId = p.id
            WHERE m.chatRoomId = 'room' AND p.chatRoomId = 'room' AND p.kind = 14
            ORDER BY m.id ASC, p.id ASC
            """.trimIndent(),
        )
        assertTrue(filedAliasPlan.none { it.contains("SCAN ") }, "Unexpected scan in $filedAliasPlan")
        assertTrue(filedAliasPlan.any { it.contains("index_ChatMessage_chatRoomId") }, "Missing room index in $filedAliasPlan")

        val byRoomAndPayloadPlan = explain(
            """
            SELECT * FROM ChatMessage WHERE chatRoomId = 'room'
              AND LOWER(giftWrapPayloadId) = LOWER('id')
            ORDER BY createdAt DESC LIMIT 1
            """.trimIndent(),
        )
        assertTrue(byRoomAndPayloadPlan.none { it.contains("SCAN ") }, "Unexpected scan in $byRoomAndPayloadPlan")
        assertTrue(byRoomAndPayloadPlan.any { it.contains("index_ChatMessage_chatRoomId") }, "Missing room index in $byRoomAndPayloadPlan")
    }
}
