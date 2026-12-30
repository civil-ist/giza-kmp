package mobi.giza.compose.managers

import androidx.compose.foundation.text.input.TextFieldState
import androidx.lifecycle.ViewModelStore
import androidx.room3.Room
import com.vitorpamplona.crypto.curve25519.Ed25519
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import mobi.giza.compose.ui.view.state.ChatMessageListUIState

class ChatReplyFlowJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val repoScope = CoroutineScope(Dispatchers.Unconfined)
    private val viewModelStore = ViewModelStore()

    @AfterTest
    fun closeDb() {
        viewModelStore.clear()
        repoScope.cancel()
        db.close()
    }

    private val user = KeyPair().pubKey.toHexKey()
    private val bob = KeyPair().pubKey.toHexKey()
    private val chats = DatabaseChatRepository(database = db, scope = repoScope)

    private suspend fun seedProfile(publicKey: String, name: String) {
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
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = name, nostrEventId = nostrEventId))
    }

    private suspend fun marmotRoom(): LocalChatRoom {
        seedProfile(user, "Me")
        seedProfile(bob, "Bob")
        val roomId = "ab".repeat(32)
        val metadata = MarmotGroupData(
            nostrGroupId = roomId,
            name = "Group",
            description = "",
            adminPubkeys = listOf(user, bob),
            relays = Relays.DefaultDMRelayList.map { it.url },
        )
        val mlsGroup = MlsGroup.create(
            KeyPair().pubKey,
            Ed25519.generateKeyPair().privateKey,
            listOf(metadata.toExtension()),
            policy = MarmotGroupPolicy,
        )
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = user,
                subject = "Group",
                description = null,
                mlsGroupState = mlsGroup.saveState().encodeTls().toHex(),
            )
        )
        db.participantDao().upsert(
            listOf(user, bob).map { pk ->
                Participant(participantPublicKey = pk, chatRoomId = roomId, relayHint = null)
            }
        )
        return assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
    }

    @Test
    fun `marmot inline reply emits NIP-10 reply tag without joining threads`() = runBlocking {
        val room = marmotRoom()
        val roomId = room.chatRoom.id
        val origInnerId = "1".repeat(64)
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = origInnerId,
                publicKey = bob,
                chatRoomId = roomId,
                kind = ChatEvent.KIND,
                tags = emptyArray(),
                content = "Original idea",
            )
        )
        db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = bob,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = origInnerId,
                chatRoomId = roomId,
                content = "Original idea",
                createdAt = kotlin.time.Clock.System.now(),
            )
        )
        val original = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single()

        chats.sendChatMessage(
            text = "Quoted answer",
            localChatRoom = room,
            replyToEventId = origInnerId,
            replyToMessageId = original.chatMessage.id,
        )

        val loaded = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        val reply = loaded.single { it.chatMessage.content == "Quoted answer" }
        assertEquals(origInnerId, reply.chatMessage.replyToEventId)
        assertEquals(original.chatMessage.id, reply.chatMessage.replyToMessageId)
        assertNull(reply.chatMessage.threadRootEventId)

        val replyInner = db.marmotInnerEventDao().getById(assertNotNull(reply.chatMessage.marmotInnerEventId))
        assertNotNull(replyInner)
        assertTrue(replyInner.tags.any { it.toList() == listOf("e", origInnerId, "", "reply") })
        assertTrue(replyInner.tags.none { it.getOrNull(3) == "root" })

        val partitioned = ChatThreads.partitionTranscript(loaded)
        assertEquals(2, partitioned.mainMessages.size)
        assertTrue(partitioned.threadsByRootId.isEmpty())
    }

    @Test
    fun `nip17 inline reply resolves inbound rumorEventId alias and stamps canonical id`() = runBlocking {
        seedProfile(user, "Me")
        seedProfile(bob, "Bob")
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(user, listOf(bob)))
        val roomId = room.chatRoom.id

        val sealId = "2".repeat(64)
        val rumorTags = arrayOf(arrayOf("p", user))
        val createdAt = 1_700_000_050L
        val expectedRumorId = EventHasher.hashId(
            pubKey = bob,
            createdAt = createdAt,
            tags = rumorTags,
            content = "DM from Bob",
            kind = ChatMessageEvent.KIND,
        )
        val payload = GiftWrapPayload(
            id = sealId,
            kind = ChatMessageEvent.KIND,
            tags = rumorTags,
            createdAt = Instant.fromEpochSeconds(createdAt),
            content = "DM from Bob",
            chatRoomId = roomId,
            publicKey = bob,
        )
        db.giftWrapPayloadDao().upsert(payload)
        db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = bob,
                isUserMessage = false,
                giftWrapPayloadId = sealId,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = roomId,
                content = "DM from Bob",
                createdAt = kotlin.time.Clock.System.now(),
            )
        )

        val aliases = chats.observeNip17RumorAliasesByChatRoomId(roomId).first()
        assertEquals(sealId, aliases[expectedRumorId])

        chats.sendChatMessage(
            text = "Reply to Bob",
            localChatRoom = room,
            replyToEventId = sealId,
            replyToMessageId = null,
        )

        val messages = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
        val outgoing = messages.single { it.chatMessage.content == "Reply to Bob" }
        assertEquals(expectedRumorId, outgoing.chatMessage.replyToEventId)

        val outgoingPayload = db.giftWrapPayloadDao().getById(assertNotNull(outgoing.chatMessage.giftWrapPayloadId))
        assertNotNull(outgoingPayload)
        assertTrue(outgoingPayload.tags.any { it.toList() == listOf("e", expectedRumorId, "", "reply") })
    }

    @Test
    fun `viewModel reply state clears on send or startDirectMessage and resolveQuotedMessage matches`() = runBlocking {
        val room = marmotRoom()
        val origId = "3".repeat(64)
        val original = LocalChatMessage(
            chatMessage = ChatMessage(
                id = 10L,
                senderPublicKey = bob,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = origId,
                chatRoomId = room.chatRoom.id,
                content = "Target",
                createdAt = kotlin.time.Clock.System.now(),
            ),
            profile = null,
        )
        val replyMsg = ChatMessage(
            id = 11L,
            senderPublicKey = user,
            isUserMessage = true,
            giftWrapPayloadId = null,
            marmotGroupEventId = null,
            marmotInnerEventId = "4".repeat(64),
            chatRoomId = room.chatRoom.id,
            replyToEventId = origId,
            content = "Reply",
            createdAt = kotlin.time.Clock.System.now(),
        )
        val vm = ChatMessageListViewModel(
            initialChatMessageListUIState = ChatMessageListUIState.Loaded(listOf(original)),
            localChatRoom = room,
            nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
            chatRepository = chats,
            frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
            dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
        ).also { viewModelStore.put("vm", it) }

        vm.startReply(original)
        assertEquals(10L, vm.replyingToMessage?.chatMessage?.id)

        val field = TextFieldState("Sounds good")
        vm.sendMessage(field)
        withTimeout(5_000) {
            while (db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).isEmpty()) {
                delay(10)
            }
        }
        assertNull(vm.replyingToMessage)

        val saved = db.chatMessageDao().getChatMessagesByChatRoomId(room.chatRoom.id).single()
        assertEquals(origId, saved.chatMessage.replyToEventId)
        assertEquals(10L, saved.chatMessage.replyToMessageId)

        assertEquals(10L, vm.resolveQuotedMessage(replyMsg, listOf(original))?.chatMessage?.id)

        vm.openSearch()
        vm.updateSearchQuery("Target")
        assertTrue(vm.isSearchOpen)
        assertEquals("Target", vm.searchQuery)
        vm.closeSearch()
        assertEquals("", vm.searchQuery)
    }

    @Test
    fun `inbound Marmot applyInnerEvent and NIP17 persistInboundChatMessage extract replyToEventId`() = runBlocking {
        val room = marmotRoom()
        val roomId = room.chatRoom.id
        val targetInnerId = "a".repeat(64)
        val rootThreadId = "b".repeat(64)

        val inlineReplyInnerId = "c".repeat(64)
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = inlineReplyInnerId,
                publicKey = bob,
                chatRoomId = roomId,
                kind = ChatEvent.KIND,
                tags = arrayOf(arrayOf("e", targetInnerId, "", "reply")),
                content = "Inbound Marmot quote",
            )
        )
        val marmotReplyRow = assertNotNull(
            ChatMessage.applyInnerEvent(
                database = db,
                groupId = roomId,
                event = Event(
                    id = inlineReplyInnerId,
                    pubKey = bob,
                    createdAt = 1_700_000_200L,
                    kind = ChatEvent.KIND,
                    tags = arrayOf(arrayOf("e", targetInnerId, "", "reply")),
                    content = "Inbound Marmot quote",
                    sig = "",
                ),
                marmotGroupEventId = null,
                marmotInnerEventId = inlineReplyInnerId,
                senderPublicKey = bob,
                isUserMessage = false,
                createdAt = Instant.fromEpochSeconds(1_700_000_200L),
            )
        )
        assertEquals(targetInnerId, marmotReplyRow.replyToEventId)
        assertNull(marmotReplyRow.threadRootEventId)

        val rootOnlyInnerId = "d".repeat(64)
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = rootOnlyInnerId,
                publicKey = bob,
                chatRoomId = roomId,
                kind = ChatEvent.KIND,
                tags = arrayOf(arrayOf("e", rootThreadId, "", "root")),
                content = "Inbound thread reply",
            )
        )
        val threadReplyRow = assertNotNull(
            ChatMessage.applyInnerEvent(
                database = db,
                groupId = roomId,
                event = Event(
                    id = rootOnlyInnerId,
                    pubKey = bob,
                    createdAt = 1_700_000_210L,
                    kind = ChatEvent.KIND,
                    tags = arrayOf(arrayOf("e", rootThreadId, "", "root")),
                    content = "Inbound thread reply",
                    sig = "",
                ),
                marmotGroupEventId = null,
                marmotInnerEventId = rootOnlyInnerId,
                senderPublicKey = bob,
                isUserMessage = false,
                createdAt = Instant.fromEpochSeconds(1_700_000_210L),
            )
        )
        assertNull(threadReplyRow.replyToEventId)
        assertEquals(rootThreadId, threadReplyRow.threadRootEventId)

        // Inbound NIP-17 unmarked e-tag + explicit reply via db.nostrDao().persistInboundChatMessage.
        val meKeyPair = KeyPair()
        val meHex = meKeyPair.pubKey.toHexKey()
        seedProfile(meHex, "Reader")
        val nip17 = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(meHex, listOf(bob)))
        val nostrDao = db.nostrDao()

        val unmarkedSealId = "e".repeat(64)
        val unmarkedPayload = GiftWrapPayload(
            id = unmarkedSealId,
            kind = ChatMessageEvent.KIND,
            tags = arrayOf(arrayOf("p", meHex), arrayOf("e", targetInnerId)),
            createdAt = Instant.fromEpochSeconds(1_700_000_220L),
            content = "NIP-17 unmarked reply",
            chatRoomId = nip17.chatRoom.id,
            publicKey = bob,
        )
        db.giftWrapPayloadDao().upsert(unmarkedPayload)
        nostrDao.persistInboundChatMessage(unmarkedPayload, meKeyPair)
        val unmarkedRow = db.chatMessageDao().getChatMessagesByGiftWrapPayloadId(unmarkedSealId)
        assertNotNull(unmarkedRow)
        assertEquals(targetInnerId, unmarkedRow.replyToEventId)

        // Explicit NIP-10 "reply" tag on NIP-17 inbound message overrides any other unmarked e tags.
        val explicitSealId = "f".repeat(64)
        val explicitPayload = GiftWrapPayload(
            id = explicitSealId,
            kind = ChatMessageEvent.KIND,
            tags = arrayOf(arrayOf("p", meHex), arrayOf("e", rootThreadId), arrayOf("e", targetInnerId, "", "reply")),
            createdAt = Instant.fromEpochSeconds(1_700_000_230L),
            content = "NIP-17 explicit reply",
            chatRoomId = nip17.chatRoom.id,
            publicKey = bob,
        )
        db.giftWrapPayloadDao().upsert(explicitPayload)
        nostrDao.persistInboundChatMessage(explicitPayload, meKeyPair)
        val explicitRow = db.chatMessageDao().getChatMessagesByGiftWrapPayloadId(explicitSealId)
        assertNotNull(explicitRow)
        assertEquals(targetInnerId, explicitRow.replyToEventId)
    }
}
