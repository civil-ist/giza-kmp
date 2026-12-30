package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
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
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.nostr.DeliveryStatus
import mobi.giza.compose.nostr.DisappearingMessages

class ChatReactionManagerJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val userKeys = KeyPair()
    private val aliceKeys = KeyPair()
    private val bobKeys = KeyPair()
    private val user = userKeys.pubKey.toHexKey()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val bob = bobKeys.pubKey.toHexKey()
    private val relay = "wss://relay.example"
    private val chats = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))

    private suspend fun seedProfile(publicKey: String) {
        val nostrEventId = publicKey.take(63) + "f"
        db.nostrEventDao().upsert(
            NostrEvent(
                id = nostrEventId,
                pubKey = publicKey,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            )
        )
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "member", nostrEventId = nostrEventId))
    }

    private suspend fun marmotRoom(vararg members: String): LocalChatRoom {
        seedProfile(user)
        members.forEach { seedProfile(it) }
        val roomId = "ab".repeat(32)
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = user,
                subject = "Group",
                description = null,
                mlsGroupState = "deadbeef",
            )
        )
        db.participantDao().upsert(
            (listOf(user) + members).distinct().map { pk ->
                Participant(participantPublicKey = pk, chatRoomId = roomId, relayHint = null)
            }
        )
        return assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
    }

    private suspend fun seedMarmotMessage(
        roomId: String,
        sender: String,
        innerId: String,
        content: String,
        isUserMessage: Boolean,
    ): ChatMessage {
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = innerId,
                publicKey = sender,
                chatRoomId = roomId,
                kind = ChatEvent.KIND,
                tags = emptyArray(),
                content = content,
            )
        )
        db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = sender,
                isUserMessage = isUserMessage,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = innerId,
                chatRoomId = roomId,
                content = content,
                createdAt = kotlin.time.Clock.System.now(),
            )
        )
        return db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single {
            it.chatMessage.marmotInnerEventId == innerId
        }.chatMessage
    }

    private suspend fun nip17Room(vararg members: String): LocalChatRoom {
        seedProfile(user)
        members.forEach { seedProfile(it) }
        return assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, members.toList()))
    }

    private suspend fun receiveMarmotInner(
        roomId: String,
        senderIdentity: String,
        inner: Event,
        groupEventIndex: Int,
    ) {
        val groupEventId = "%064x".format(groupEventIndex)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = groupEventId,
                pubKey = senderIdentity,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", roomId)),
                content = "ciphertext",
                sig = "0".repeat(128),
            )
        )
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = groupEventId,
                userPublicKey = user,
                publicKey = senderIdentity,
                chatRoomId = roomId,
                signature = "0".repeat(128),
                encryptedContent = "ciphertext",
                expiresAt = null,
                createdAt = Instant.fromEpochSeconds(inner.createdAt),
            )
        )
        val groupEvent = GroupEvent(
            id = groupEventId,
            pubKey = senderIdentity,
            createdAt = inner.createdAt,
            tags = arrayOf(arrayOf("h", roomId)),
            content = "ciphertext",
            sig = "0".repeat(128),
        )
        val result = GroupEventResult.ApplicationMessage(
            groupId = roomId,
            innerEventJson = inner.toJson(),
            senderLeafIndex = 1,
            epoch = 1,
        )
        val line = ChatMessage.fromGroupEventResult(
            database = db,
            activeKeyPair = userKeys,
            groupEvent = groupEvent,
            groupEventResult = result,
            senderIdentity = senderIdentity,
        )
        assertNull(line, "reaction/deletion inner events must not create chat lines")
        DeliveryEvidence.record(
            database = db,
            chatRoomId = roomId,
            senderPublicKey = senderIdentity,
            tags = inner.tags,
            evidenceEventId = inner.id,
            kind = inner.kind,
        )
    }

    private fun wrapFrom(
        senderKeys: KeyPair,
        to: List<String>,
        kind: Int,
        tags: List<Array<String>>,
        content: String,
        createdAt: Long = TimeUtils.now(),
    ): Pair<String, NostrEvent> {
        val senderHex = senderKeys.pubKey.toHexKey()
        val fullTags = (to.map { arrayOf("p", it) } + tags).toTypedArray()
        val rumor = RumorAssembler.assembleRumor(
            senderHex,
            EventTemplate(createdAt, kind, fullTags, content),
        )
        val signer = NostrSignerSync(senderKeys)
        val seal = signer.signNormal<SealEvent>(
            createdAt = createdAt - 100,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = signer.nip44Encrypt(plaintext = rumor.toJson(), toPublicKey = user),
        )
        val wrap = GiftWrapEvent.create(event = seal, recipientPubKey = user, createdAt = createdAt - 200)
        return rumor.id to NostrEvent(
            id = wrap.id,
            pubKey = wrap.pubKey,
            kind = wrap.kind,
            tags = wrap.tags,
            content = wrap.content,
            sig = wrap.sig,
            createdAt = Instant.fromEpochSeconds(wrap.createdAt),
        )
    }

    private suspend fun receiveNip17(wrap: NostrEvent) =
        db.nostrDao().storeNostrEvent(
            nostrEvent = wrap,
            relayURL = relay,
            synchronizationRelayURLs = listOf(relay),
            level = 0,
            activeKeyPair = userKeys,
        )

    @Test
    fun `marmot toggleReaction adds and retracts without colliding within the same second`(): Unit = runBlocking {
        val room = marmotRoom(alice)
        val targetEventId = "55".repeat(32)
        val message = seedMarmotMessage(
            roomId = room.chatRoom.id,
            sender = alice,
            innerId = targetEventId,
            content = "hi",
            isUserMessage = false,
        )

        assertTrue(chats.toggleReaction(room, message, "🔥"))
        assertEquals(1, db.chatReactionDao().getByChatRoomId(room.chatRoom.id).size)
        val queuedReaction = db.marmotInnerEventDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(ReactionEvent.KIND)).single()
        assertEquals("🔥", queuedReaction.content)
        assertEquals(targetEventId, ChatReactions.extractTargetEventId(queuedReaction.tags))

        assertFalse(chats.toggleReaction(room, message, "🔥"))
        assertTrue(db.chatReactionDao().getByChatRoomId(room.chatRoom.id).isEmpty())
        val queuedDeletion = db.marmotInnerEventDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(DeletionRequestEvent.KIND)).single()
        assertEquals(setOf(queuedReaction.id.lowercase()), ChatReactions.extractDeletedEventIds(queuedDeletion.tags))

        // Re-adding within the same second gets a distinct event ID.
        assertTrue(chats.toggleReaction(room, message, "🔥"))
        val allReactions = db.marmotInnerEventDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(ReactionEvent.KIND))
        assertEquals(2, allReactions.size)
        assertEquals(2, allReactions.map { it.id }.toSet().size)
    }

    @Test
    fun `whitenoise style e-only reaction inside marmot records reaction and confirms delivery`(): Unit = runBlocking {
        val room = marmotRoom(alice)
        val ownInnerId = "77".repeat(32)
        val ownChatMsg = seedMarmotMessage(
            roomId = room.chatRoom.id,
            sender = user,
            innerId = ownInnerId,
            content = "hi alice",
            isUserMessage = true,
        )
        db.chatMessageRecipientDao().insertAll(
            listOf(mobi.giza.compose.database.model.ChatMessageRecipient(chatMessageId = ownChatMsg.id, recipientPublicKey = alice))
        )

        val reactionId = EventHasher.hashId(
            pubKey = alice,
            createdAt = 1_700_000_000L,
            tags = arrayOf(arrayOf("e", ownInnerId)),
            content = "❤️",
            kind = ReactionEvent.KIND,
        )
        val reactionEvent = Event(
            id = reactionId,
            pubKey = alice,
            createdAt = 1_700_000_000L,
            kind = ReactionEvent.KIND,
            tags = arrayOf(arrayOf("e", ownInnerId)),
            content = "❤️",
            sig = "",
        )
        receiveMarmotInner(room.chatRoom.id, alice, reactionEvent, groupEventIndex = 10)

        val stored = db.chatReactionDao().getByChatRoomId(room.chatRoom.id).single()
        assertEquals("❤️", stored.emoji)
        assertEquals(ownInnerId, stored.targetEventId)
        assertEquals(alice.lowercase(), stored.reactorPublicKey)

        val after = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single()
        assertEquals(DeliveryStatus.Delivered, after.deliveryStatus)
    }

    @Test
    fun `unauthorized kind 5 deletion cannot delete another members reaction`(): Unit = runBlocking {
        val room = marmotRoom(alice, bob)
        val targetId = "88".repeat(32)
        val aliceReactionId = "99".repeat(32)
        val reactionEvent = Event(
            id = aliceReactionId,
            pubKey = alice,
            createdAt = 1_700_000_000L,
            kind = ReactionEvent.KIND,
            tags = arrayOf(arrayOf("e", targetId)),
            content = "👍",
            sig = "",
        )
        receiveMarmotInner(room.chatRoom.id, alice, reactionEvent, groupEventIndex = 20)
        assertEquals(1, db.chatReactionDao().getByChatRoomId(room.chatRoom.id).size)

        // Bob tries to delete Alice's reaction: must be ignored.
        val bobDeletion = Event(
            id = "aa".repeat(32),
            pubKey = bob,
            createdAt = 1_700_000_001L,
            kind = DeletionRequestEvent.KIND,
            tags = arrayOf(arrayOf("e", aliceReactionId)),
            content = "",
            sig = "",
        )
        receiveMarmotInner(room.chatRoom.id, bob, bobDeletion, groupEventIndex = 21)
        assertEquals(1, db.chatReactionDao().getByChatRoomId(room.chatRoom.id).size)

        // Alice deletes her own reaction: succeeds.
        val aliceDeletion = Event(
            id = "bb".repeat(32),
            pubKey = alice,
            createdAt = 1_700_000_002L,
            kind = DeletionRequestEvent.KIND,
            tags = arrayOf(arrayOf("e", aliceReactionId)),
            content = "",
            sig = "",
        )
        receiveMarmotInner(room.chatRoom.id, alice, aliceDeletion, groupEventIndex = 22)
        assertTrue(db.chatReactionDao().getByChatRoomId(room.chatRoom.id).isEmpty())
    }

    @Test
    fun `out of order kind 5 deletion suppresses late arriving reaction from same author`(): Unit = runBlocking {
        val room = marmotRoom(alice)
        val targetId = "cc".repeat(32)
        val reactionId = "dd".repeat(32)

        val deletion = Event(
            id = "ee".repeat(32),
            pubKey = alice,
            createdAt = 1_700_000_005L,
            kind = DeletionRequestEvent.KIND,
            tags = arrayOf(arrayOf("e", reactionId)),
            content = "",
            sig = "",
        )
        receiveMarmotInner(room.chatRoom.id, alice, deletion, groupEventIndex = 30)

        val lateReaction = Event(
            id = reactionId,
            pubKey = alice,
            createdAt = 1_700_000_001L,
            kind = ReactionEvent.KIND,
            tags = arrayOf(arrayOf("e", targetId)),
            content = "😂",
            sig = "",
        )
        receiveMarmotInner(room.chatRoom.id, alice, lateReaction, groupEventIndex = 31)
        assertTrue(db.chatReactionDao().getByChatRoomId(room.chatRoom.id).isEmpty())
    }

    @Test
    fun `nip17 multi-member reaction includes all participant p tags and expiration and sweeps when expired`(): Unit = runBlocking {
        val room = nip17Room(alice, bob)
        DisappearingSettingsStore(db).saveOverride(room.chatRoom.id, DisappearingMessages.HOUR)

        chats.sendChatMessage(text = "group dm", localChatRoom = room)
        val sentMsg = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single().chatMessage

        assertTrue(chats.toggleReaction(room, sentMsg, "🎉"))
        val storedReaction = db.chatReactionDao().getByChatRoomId(room.chatRoom.id).single()
        assertNotNull(storedReaction.expiresAt)

        val payload = db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(ReactionEvent.KIND)).single()
        assertEquals(room.chatRoom.id, payload.aggregatedParticipantsPublicKey())
        assertNotNull(DisappearingMessages.expirationOf(payload.tags, payload.createdAt.epochSeconds))

        // Sweep at future time deletes expired NIP-17 reaction row.
        val future = Instant.fromEpochSeconds(storedReaction.expiresAt!!.epochSeconds + 1)
        DisappearingMessageSweeper.sweep(db, WrittenOnlyRetention, now = future)
        assertTrue(db.chatReactionDao().getByChatRoomId(room.chatRoom.id).isEmpty())
    }

    @Test
    fun `nip17 inbound reaction and deletion update stored ChatReaction rows`(): Unit = runBlocking {
        val room = nip17Room(alice)
        chats.sendChatMessage(text = "ping", localChatRoom = room)
        val sent = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single().chatMessage
        val targetId = assertNotNull(sent.giftWrapPayloadId)

        val (reactionId, reactWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = ReactionEvent.KIND,
            tags = listOf(arrayOf("e", targetId)),
            content = "😮",
        )
        receiveNip17(reactWrap)
        assertEquals("😮", db.chatReactionDao().getByChatRoomId(room.chatRoom.id).single().emoji)

        val (_, deleteWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = DeletionRequestEvent.KIND,
            tags = listOf(arrayOf("e", reactionId)),
            content = "",
        )
        receiveNip17(deleteWrap)
        assertTrue(db.chatReactionDao().getByChatRoomId(room.chatRoom.id).isEmpty())
    }

    @Test
    fun `reacting to inbound nip17 message cites canonical rumor id and projects onto message pill`(): Unit = runBlocking {
        val room = nip17Room(alice)
        val (aliceRumorId, dmWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = ChatMessageEvent.KIND,
            tags = emptyList(),
            content = "hello from alice",
        )
        receiveNip17(dmWrap)

        val aliceMsg = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single().chatMessage
        val sealId = assertNotNull(aliceMsg.giftWrapPayloadId)

        assertTrue(chats.toggleReaction(room, aliceMsg, "🙏"))

        val outboundReaction = db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(ReactionEvent.KIND)).single()
        assertEquals(aliceRumorId.lowercase(), ChatReactions.extractTargetEventId(outboundReaction.tags))

        val projected = chats.observeChatReactionsByChatRoomId(room.chatRoom.id).first()
        val messageEntries = projected
            .filter { it.targetEventId == sealId.lowercase() }
            .map {
                ChatReactions.ReactionEntry(
                    eventId = it.eventId,
                    targetEventId = it.targetEventId,
                    reactorPublicKey = it.reactorPublicKey,
                    emoji = it.emoji,
                    createdAt = it.createdAt,
                )
            }
        val tallies = ChatReactions.tallyReactions(
            entries = messageEntries,
            viewerPublicKey = user,
        )
        assertEquals(1, tallies.size)
        assertEquals("🙏", tallies.single().emoji)
        assertTrue(tallies.single().mine)
    }

    @Test
    fun `nip17 kind 7 arriving before first kind 14 is replayed on room creation and respects prior kind 5 deletion`(): Unit = runBlocking {
        seedProfile(user)
        seedProfile(alice)
        val expectedRoomId = ChatRoom.deriveChatRoomId(setOf(user, alice))

        val baseTime = TimeUtils.now()
        val (dmRumorId, dmWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = ChatMessageEvent.KIND,
            tags = emptyList(),
            content = "first message in room",
            createdAt = baseTime,
        )
        val (_, fireReactWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = ReactionEvent.KIND,
            tags = listOf(arrayOf("e", dmRumorId)),
            content = "🔥",
            createdAt = baseTime + 1,
        )
        val (sadReactId, sadReactWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = ReactionEvent.KIND,
            tags = listOf(arrayOf("e", dmRumorId)),
            content = "😢",
            createdAt = baseTime + 2,
        )
        val (_, deleteSadWrap) = wrapFrom(
            senderKeys = aliceKeys,
            to = listOf(user),
            kind = DeletionRequestEvent.KIND,
            tags = listOf(arrayOf("e", sadReactId)),
            content = "",
            createdAt = baseTime + 3,
        )

        // Reactions + retraction arrive before the room's first kind:14 DM.
        receiveNip17(fireReactWrap)
        receiveNip17(sadReactWrap)
        receiveNip17(deleteSadWrap)

        assertNull(db.chatRoomDao().findChatRoomById(expectedRoomId), "Reactions alone must not create phantom rooms")
        assertTrue(db.chatReactionDao().getByChatRoomId(expectedRoomId).isEmpty())

        // Now the first kind:14 DM arrives and creates the room; stored non-retracted reactions replay cleanly.
        receiveNip17(dmWrap)

        assertNotNull(db.chatRoomDao().findChatRoomById(expectedRoomId))
        val stored = db.chatReactionDao().getByChatRoomId(expectedRoomId)
        assertEquals(1, stored.size)
        assertEquals("🔥", stored.single().emoji)
        assertEquals(dmRumorId.lowercase(), stored.single().targetEventId)

        val aliceMsg = db.chatMessageDao().getChatMessagesByChatRoomId(expectedRoomId).single().chatMessage
        val sealId = assertNotNull(aliceMsg.giftWrapPayloadId)
        val projected = chats.observeChatReactionsByChatRoomId(expectedRoomId).first()
        assertEquals(sealId.lowercase(), projected.single().targetEventId)
    }
}
