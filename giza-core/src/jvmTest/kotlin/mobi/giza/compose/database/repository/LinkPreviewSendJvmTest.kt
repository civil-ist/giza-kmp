package mobi.giza.compose.database.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.files.ChatMessageEncryptedFileHeaderEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.nio.file.Files
import java.util.Collections
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.cancelAndJoin
import okio.Path.Companion.toPath
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.LinkPreviewRevokedException
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.MarmotGroupFactory
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.network.dto.toRelayDTO
import mobi.giza.compose.network.relays.RelayPool
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.network.sockets.NostrSocketClient
import mobi.giza.compose.network.sockets.NostrSocketClientFactory
import mobi.giza.compose.network.sockets.SocketConnectionClosedCallback
import mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback
import mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.LinkPreviews
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.media.AttachmentCrypto
import mobi.giza.compose.nostr.media.MediaLocators
import mobi.giza.compose.nostr.media.Torrents
import mobi.giza.compose.repository.CachingImportRepository
import mobi.giza.compose.repository.RelayRepository
import mobi.giza.compose.managers.SynchronizationEngine

/**
 * docs/link-previews.md, Phase 5: the preview the composer made goes into the rumor, before the
 * expiry and before the hash, and the sender's own line shows it. Also the identity's setting.
 */
class LinkPreviewSendJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair().pubKey.toHexKey()
    private val roomId = "b".repeat(64)
    private val repository = DatabaseChatRepository(database = db, scope = CoroutineScope(Dispatchers.Unconfined))
    private val url = "https://example.com/article"

    /** A NIP-17 room: no MLS state. */
    private suspend fun room(): LocalChatRoom {
        db.nostrEventDao().upsert(NostrEvent(id = "c".repeat(64), pubKey = user, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = user, userName = "user", nostrEventId = "c".repeat(64)))
        val chatRoom = ChatRoom(id = roomId, userPublicKey = user, subject = null, description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(chatRoom)
        return LocalChatRoom(chatRoom = chatRoom)
    }

    private suspend fun send(room: LocalChatRoom, text: String, preview: LinkPreviews.LinkPreview?) =
        repository.sendChatMessage(
            text = text,
            localChatRoom = room,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = preview,
        )

    @Test
    fun `the preview is signed with the message, before its expiry, and the sender sees it`() = runBlocking<Unit> {
        val room = room()
        send(room, "read $url", LinkPreviews.LinkPreview(url = url, title = "The title", description = "About it"))

        val line = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single()
        val payload = assertNotNull(db.giftWrapPayloadDao().getById(line.chatMessage.giftWrapPayloadId!!))
        val names = payload.tags.map { it.first() }
        assertTrue(LinkPreviews.TAG in names, "tags: $names")
        assertTrue(names.indexOf(LinkPreviews.TAG) < names.indexOf("expiration"), "the preview goes on before the stamp: $names")
        assertEquals(
            payload.id,
            EventHasher.hashId(pubKey = user, createdAt = payload.createdAt.epochSeconds, kind = payload.kind, tags = payload.tags, content = payload.content),
            "the id the recipient arrives at covers the preview",
        )
        assertEquals("The title", assertNotNull(line.linkPreview).title)
    }

    @Test
    fun `a preview that no longer belongs to the text is not sent`() = runBlocking<Unit> {
        val room = room()
        send(room, "the link was deleted", LinkPreviews.LinkPreview(url = url, title = "Stale"))
        send(room, "and this one had none $url", null)

        db.chatMessageDao().getChatMessagesByChatRoomId(roomId).forEach { line ->
            val payload = assertNotNull(db.giftWrapPayloadDao().getById(line.chatMessage.giftWrapPayloadId!!))
            assertFalse(payload.tags.any { it.first() == LinkPreviews.TAG })
            assertNull(line.linkPreview)
        }
    }

    @Test
    fun `previews are on until turned off, and the notice is answered once`() = runBlocking<Unit> {
        val store = LinkPreviewSettingsStore(db)
        val fresh = store.observe(user).first()
        assertTrue(fresh.generateLinkPreviews, "no row means on")
        assertFalse(fresh.linkPreviewNoticeAnswered)

        store.answerNotice(user, turnOff = false)
        assertTrue(store.get(user).generateLinkPreviews)
        assertTrue(store.get(user).linkPreviewNoticeAnswered)

        store.answerNotice(user, turnOff = true)
        assertFalse(store.get(user).generateLinkPreviews)
        store.setGenerate(user, true)
        assertTrue(store.observe(user).first().generateLinkPreviews)
        assertTrue(store.get(user).linkPreviewNoticeAnswered, "turning it back on does not bring the notice back")
    }

    @Test
    fun `concurrent answerNotice and setGenerate false never restore generateLinkPreviews`() = runBlocking<Unit> {
        val store = LinkPreviewSettingsStore(db)
        repeat(20) { trial ->
            val identity = KeyPair().pubKey.toHexKey()
            coroutineScope {
                val jobs = listOf(
                    async(Dispatchers.IO) { store.setGenerate(identity, false) },
                    async(Dispatchers.IO) { store.answerNotice(identity, turnOff = false) },
                )
                jobs.awaitAll()
            }
            val prefs = store.get(identity)
            assertFalse(prefs.generateLinkPreviews, "trial $trial lost opt-out")
            assertTrue(prefs.linkPreviewNoticeAnswered, "trial $trial lost notice answer")
        }
    }

    private suspend fun sealAndMeasureWraps(chatMessageId: Long, payloadId: String, senderKeys: KeyPair): List<Int> {
        val payload = assertNotNull(db.giftWrapPayloadDao().getById(payloadId))
        repository.sealGiftWrapPayload(payload, NostrSignerSync(senderKeys))
        val wrapIds = db.broadcastNostrEventRequestDao()
            .getByChatMessageId(chatMessageId)
            .map { it.nostrEventId }
            .distinct()
        assertTrue(wrapIds.isNotEmpty(), "expected persisted gift wrap broadcast requests")
        val wrapEvents = db.nostrEventDao().getNostrEventsByIds(wrapIds)
        assertEquals(wrapIds.size, wrapEvents.size, "expected persisted GiftWrapEvent rows")
        return wrapEvents.map { ev ->
            GiftWrapEvent(
                id = ev.id,
                pubKey = ev.pubKey,
                createdAt = ev.createdAt.epochSeconds,
                kind = ev.kind,
                tags = ev.tags,
                content = ev.content,
                sig = ev.sig,
            ).toJson().encodeToByteArray().size
        }
    }

    @Test
    fun `NIP-17 send with long relay hint and disappearing messages stays within 64 KiB wrap budget`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val bobHex = KeyPair().pubKey.toHexKey()
        val longHint = "wss://relay.example/" + "a".repeat(11_000)

        db.nostrEventDao().upsert(NostrEvent(id = "d".repeat(64), pubKey = senderHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = senderHex, userName = "sender", nostrEventId = "d".repeat(64)))
        db.nostrEventDao().upsert(NostrEvent(id = "e".repeat(64), pubKey = bobHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = bobHex, userName = "bob", nostrEventId = "e".repeat(64)))
        val longRoomId = "f".repeat(64)
        val chatRoom = ChatRoom(id = longRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(chatRoom)
        val bobParticipant = Participant(
            participantPublicKey = bobHex,
            chatRoomId = longRoomId,
            relayHint = longHint,
        )
        db.participantDao().upsert(listOf(bobParticipant))
        DisappearingSettingsStore(db).saveOverride(longRoomId, DisappearingMessages.HOUR)

        val localRoom = LocalChatRoom(
            chatRoom = chatRoom,
            localParticipants = listOf(LocalParticipant(participant = bobParticipant, profile = null)),
        )
        val text = "$url " + "x".repeat(9_100)
        repository.sendChatMessage(
            text = text,
            localChatRoom = localRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = LinkPreviews.LinkPreview(url = url, title = "The title", description = "About it"),
        )

        val line = db.chatMessageDao().getChatMessagesByChatRoomId(longRoomId).single()
        val wrapSizes = sealAndMeasureWraps(
            chatMessageId = line.chatMessage.id,
            payloadId = line.chatMessage.giftWrapPayloadId!!,
            senderKeys = senderKeys,
        )
        wrapSizes.forEach { wrapBytes ->
            assertTrue(wrapBytes <= LinkPreviews.NIP17_WRAP_BUDGET_BYTES, "wrap was $wrapBytes bytes")
        }
    }

    @Test
    fun `NIP-17 self-only send with long relay hint and disappearing messages stays within 64 KiB wrap budget`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val longHint = "wss://relay.example/" + "a".repeat(11_000)

        db.nostrEventDao().upsert(NostrEvent(id = "a".repeat(64), pubKey = senderHex, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = senderHex, userName = "sender", nostrEventId = "a".repeat(64)))
        val selfRoomId = "0".repeat(64)
        val chatRoom = ChatRoom(id = selfRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(chatRoom)
        val selfParticipant = Participant(
            participantPublicKey = senderHex,
            chatRoomId = selfRoomId,
            relayHint = longHint,
        )
        db.participantDao().upsert(listOf(selfParticipant))
        DisappearingSettingsStore(db).saveOverride(selfRoomId, DisappearingMessages.HOUR)

        val localRoom = LocalChatRoom(
            chatRoom = chatRoom,
            localParticipants = listOf(LocalParticipant(participant = selfParticipant, profile = null)),
        )
        val text = "$url " + "x".repeat(9_100)
        repository.sendChatMessage(
            text = text,
            localChatRoom = localRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = LinkPreviews.LinkPreview(url = url, title = "The title", description = "About it"),
        )

        val line = db.chatMessageDao().getChatMessagesByChatRoomId(selfRoomId).single()
        val payload = assertNotNull(db.giftWrapPayloadDao().getById(line.chatMessage.giftWrapPayloadId!!))
        // A room of one addresses its author (docs/notes-to-self.md, D2), long relay hint and all,
        // so the budget below has to hold with that tag in the rumor too.
        assertTrue(
            payload.tags.any { it.firstOrNull() == "p" && it.getOrNull(1)?.equals(senderHex, ignoreCase = true) == true },
            "a self-only rumor names its author",
        )
        val wrapSizes = sealAndMeasureWraps(
            chatMessageId = line.chatMessage.id,
            payloadId = payload.id,
            senderKeys = senderKeys,
        )
        wrapSizes.forEach { wrapBytes ->
            assertTrue(wrapBytes <= LinkPreviews.NIP17_WRAP_BUDGET_BYTES, "self wrap was $wrapBytes bytes")
        }
    }

    @Test
    fun `committed opt-out suppresses cached preview on both NIP-17 and Marmot send paths`() = runBlocking<Unit> {
        val nip17Room = room()
        val store = LinkPreviewSettingsStore(db)
        store.setGenerate(user, false)

        val stalePreview = LinkPreviews.LinkPreview(url = url, title = "Cached preview", description = "Should not send")
        send(nip17Room, "read $url", stalePreview)
        val nip17Line = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single()
        val nip17Payload = assertNotNull(db.giftWrapPayloadDao().getById(nip17Line.chatMessage.giftWrapPayloadId!!))
        assertFalse(nip17Payload.tags.any { it.first() == LinkPreviews.TAG })
        assertNull(nip17Line.linkPreview)

        val marmotRoomId = "d".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = KeyPair(),
            roomId = marmotRoomId,
            name = "Opt Out Marmot",
            description = null,
            adminPublicKeys = listOf(user),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val marmotChatRoom = ChatRoom(
            id = marmotRoomId,
            userPublicKey = user,
            subject = "Opt Out Marmot",
            description = null,
            mlsGroupState = created.group.saveState().encodeTls().toHexString(),
        )
        db.chatRoomDao().upsert(marmotChatRoom)
        val marmotLocalRoom = LocalChatRoom(chatRoom = marmotChatRoom)
        send(marmotLocalRoom, "read $url", stalePreview)
        val marmotLine = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).single()
        val marmotInner = assertNotNull(db.marmotInnerEventDao().getById(marmotLine.chatMessage.marmotInnerEventId!!))
        assertFalse(marmotInner.tags.any { it.first() == LinkPreviews.TAG })
        assertNull(marmotLine.linkPreview)
    }

    @Test
    fun `link preview opt-out store writes complete even if caller job cancels immediately`() = runBlocking<Unit> {
        room()
        val store = LinkPreviewSettingsStore(db)
        val callerScope = CoroutineScope(Dispatchers.IO + Job())
        val writeJob = callerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.answerNotice(user, turnOff = true)
        }
        callerScope.cancel()
        writeJob.join()
        val saved = store.get(user)
        assertFalse(saved.generateLinkPreviews)
        assertTrue(saved.linkPreviewNoticeAnswered)
    }

    private fun decryptGroupEventAppRumor(standIn: MarmotStandIn, groupEvent: GroupEvent, isDirectMessage: Boolean): Event = runBlocking {
        val result = assertIs<GroupEventResult.ApplicationMessage>(standIn.inbound.processGroupEvent(groupEvent))
        val inner = assertNotNull(result.innerEvent ?: Event.fromJsonOrNull(result.innerEventJson))
        if (!isDirectMessage) {
            inner
        } else {
            val wrap = assertNotNull(Event.fromJsonOrNull(inner.content))
            assertNotNull(MarmotDirectMessage.open(wrap, standIn.keyPair)).rumor
        }
    }

    @Test
    fun `NIP-17 enqueue then opt-out before drain strips queued preview and sealed wrap has no link_preview`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")
        val nip17RoomId = "1a".repeat(32)
        val chatRoom = ChatRoom(id = nip17RoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(chatRoom)
        val peerParticipant = Participant(participantPublicKey = peerHex, chatRoomId = nip17RoomId, relayHint = "wss://relay.example")
        db.participantDao().upsert(listOf(peerParticipant))
        val localRoom = LocalChatRoom(chatRoom = chatRoom, localParticipants = listOf(LocalParticipant(peerParticipant, null)))

        repository.sendChatMessage(
            text = "read $url",
            localChatRoom = localRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = LinkPreviews.LinkPreview(url = url, title = "Queued Preview", description = "Before opt-out"),
        )
        val lineBeforeOptOut = db.chatMessageDao().getChatMessagesByChatRoomId(nip17RoomId).single()
        val stalePayloadSnapshot = assertNotNull(db.giftWrapPayloadDao().getById(lineBeforeOptOut.chatMessage.giftWrapPayloadId!!))
        assertTrue(stalePayloadSnapshot.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertNotNull(lineBeforeOptOut.linkPreview)

        // Opt out before NotaryEngine drains the queued payload, then seal passing the stale snapshot.
        LinkPreviewSettingsStore(db).setGenerate(senderHex, false)
        assertNull(db.giftWrapPayloadDao().getById(stalePayloadSnapshot.id))

        assertTrue(repository.sealGiftWrapPayload(stalePayloadSnapshot, NostrSignerInternal(senderKeys)))

        val lineAfter = db.chatMessageDao().getChatMessagesByChatRoomId(nip17RoomId).single()
        assertNull(lineAfter.linkPreview)
        val strippedPayload = assertNotNull(db.giftWrapPayloadDao().getById(lineAfter.chatMessage.giftWrapPayloadId!!))
        assertFalse(strippedPayload.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertNotNull(strippedPayload.giftWrapSealId)

        val wrapIds = db.broadcastNostrEventRequestDao().getByChatMessageId(lineAfter.chatMessage.id).map { it.nostrEventId }.distinct()
        val peerWraps = db.nostrEventDao().getNostrEventsByIds(wrapIds).filter { ev ->
            ev.tags.any { it.firstOrNull() == "p" && it.getOrNull(1)?.equals(peerHex, ignoreCase = true) == true }
        }
        assertTrue(peerWraps.isNotEmpty())
        val unwrappedRumor = assertNotNull(
            GiftWrapEvent(
                id = peerWraps.single().id,
                pubKey = peerWraps.single().pubKey,
                createdAt = peerWraps.single().createdAt.epochSeconds,
                kind = peerWraps.single().kind,
                tags = peerWraps.single().tags,
                content = peerWraps.single().content,
                sig = peerWraps.single().sig,
            ).unwrapAndUnsealOrNull(NostrSignerInternal(peerKeys)),
        )
        assertFalse(unwrappedRumor.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertEquals(strippedPayload.id, unwrappedRumor.id)
    }

    @Test
    fun `Marmot group and DM enqueue then opt-out before drain strips queued previews before encryption`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val standIn = MarmotStandIn()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
        val chatRepo = DatabaseChatRepository(db, scope)
        val store = LinkPreviewSettingsStore(db)

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        val groupRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("previews"))
        val groupLocalRoom = assertNotNull(db.chatRoomDao().findChatRoomById(groupRoomId))

        // Enqueue both a group message and an in-group 1-to-1 DM while previews are enabled.
        val preview = LinkPreviews.LinkPreview(url = url, title = "Marmot Preview", description = "Before opt-out")
        chatRepo.sendChatMessage(
            text = "group $url",
            localChatRoom = groupLocalRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = preview,
        )
        chatRepo.sendChatMessage(
            text = "dm $url",
            localChatRoom = groupLocalRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = preview,
            directMessageRecipientPublicKey = standIn.hex,
        )

        val queuedBeforeOptOut = db.chatMessageDao().getChatMessagesByChatRoomId(groupRoomId)
        val groupLineBefore = queuedBeforeOptOut.single { it.chatMessage.directMessageRecipientPublicKey == null }
        val dmLineBefore = queuedBeforeOptOut.single { it.chatMessage.directMessageRecipientPublicKey != null }
        val staleGroupInner = assertNotNull(db.marmotInnerEventDao().getById(groupLineBefore.chatMessage.marmotInnerEventId!!))
        val staleDmInner = assertNotNull(db.marmotInnerEventDao().getById(dmLineBefore.chatMessage.marmotInnerEventId!!))
        assertTrue(staleGroupInner.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertTrue(staleDmInner.tags.any { it.firstOrNull() == LinkPreviews.TAG })

        // Opt out before draining, then drain using the stale snapshots captured prior to opt-out.
        store.setGenerate(senderHex, false)
        assertNull(db.marmotInnerEventDao().getById(staleGroupInner.id))
        assertNull(db.marmotInnerEventDao().getById(staleDmInner.id))

        marmotRepo.encryptAndSendMarmotInnerEvent(staleGroupInner, NostrSignerSync(senderKeys))
        marmotRepo.encryptAndSendMarmotInnerEvent(staleDmInner, NostrSignerSync(senderKeys))

        val linesAfter = db.chatMessageDao().getChatMessagesByChatRoomId(groupRoomId)
        val groupLineAfter = linesAfter.single { it.chatMessage.isUserMessage && it.chatMessage.directMessageRecipientPublicKey == null }
        val dmLineAfter = linesAfter.single { it.chatMessage.isUserMessage && it.chatMessage.directMessageRecipientPublicKey != null }
        assertNull(groupLineAfter.linkPreview)
        assertNull(dmLineAfter.linkPreview)

        val storedGroupEvent = assertNotNull(db.nostrEventDao().getNostrEventById(assertNotNull(groupLineAfter.chatMessage.marmotGroupEventId)))
        val storedDmGroupEvent = assertNotNull(db.nostrEventDao().getNostrEventById(assertNotNull(dmLineAfter.chatMessage.marmotGroupEventId)))
        val decryptedGroupRumor = decryptGroupEventAppRumor(
            standIn,
            GroupEvent(storedGroupEvent.id, storedGroupEvent.pubKey, storedGroupEvent.createdAt.epochSeconds, storedGroupEvent.tags, storedGroupEvent.content, storedGroupEvent.sig),
            isDirectMessage = false,
        )
        val decryptedDmRumor = decryptGroupEventAppRumor(
            standIn,
            GroupEvent(storedDmGroupEvent.id, storedDmGroupEvent.pubKey, storedDmGroupEvent.createdAt.epochSeconds, storedDmGroupEvent.tags, storedDmGroupEvent.content, storedDmGroupEvent.sig),
            isDirectMessage = true,
        )
        assertFalse(decryptedGroupRumor.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertFalse(decryptedDmRumor.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertEquals(groupLineAfter.chatMessage.marmotInnerEventId, decryptedGroupRumor.id)
        assertEquals(dmLineAfter.chatMessage.marmotInnerEventId, decryptedDmRumor.id)
    }

    @Test
    fun `check-to-write opt-out race during enqueue leaves no preview on NIP-17 or Marmot`() = runBlocking<Unit> {
        val nip17Room = room()
        val store = LinkPreviewSettingsStore(db)
        val preview = LinkPreviews.LinkPreview(url = url, title = "Race Preview")

        // NIP-17 path: opt-out races right before the enqueue transaction commits.
        repository.beforeLinkPreviewEnqueueWriteForTest = {
            store.setGenerate(user, false)
        }
        send(nip17Room, "nip17 $url", preview)
        repository.beforeLinkPreviewEnqueueWriteForTest = null

        val nip17Line = db.chatMessageDao().getChatMessagesByChatRoomId(roomId).single()
        val nip17Payload = assertNotNull(db.giftWrapPayloadDao().getById(nip17Line.chatMessage.giftWrapPayloadId!!))
        assertFalse(nip17Payload.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertNull(nip17Line.linkPreview)

        // Reset preference and test Marmot enqueue race.
        store.setGenerate(user, true)
        val marmotRoomId = "2b".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = KeyPair(),
            roomId = marmotRoomId,
            name = "Enqueue Race Marmot",
            description = null,
            adminPublicKeys = listOf(user),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val marmotChatRoom = ChatRoom(
            id = marmotRoomId,
            userPublicKey = user,
            subject = "Enqueue Race Marmot",
            description = null,
            mlsGroupState = created.group.saveState().encodeTls().toHexString(),
        )
        db.chatRoomDao().upsert(marmotChatRoom)
        repository.beforeLinkPreviewEnqueueWriteForTest = {
            store.setGenerate(user, false)
        }
        send(LocalChatRoom(chatRoom = marmotChatRoom), "marmot $url", preview)
        repository.beforeLinkPreviewEnqueueWriteForTest = null

        val marmotLine = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).single()
        val marmotInner = assertNotNull(db.marmotInnerEventDao().getById(marmotLine.chatMessage.marmotInnerEventId!!))
        assertFalse(marmotInner.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertNull(marmotLine.linkPreview)
    }

    @Test
    fun `opt-out mid-sealing discards stale preview wraps and seals clean replacement`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")
        val chatRoom = ChatRoom(id = "3c".repeat(32), userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(chatRoom)
        val peerParticipant = Participant(participantPublicKey = peerHex, chatRoomId = chatRoom.id, relayHint = "wss://relay.example")
        db.participantDao().upsert(listOf(peerParticipant))

        repository.sendChatMessage(
            text = "mid-seal $url",
            localChatRoom = LocalChatRoom(chatRoom = chatRoom, localParticipants = listOf(LocalParticipant(peerParticipant, null))),
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = LinkPreviews.LinkPreview(url = url, title = "Mid Seal Preview"),
        )
        val queuedPayload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
        val store = LinkPreviewSettingsStore(db)
        var hookCalls = 0
        val sealedBeforeOptOut = CompletableDeferred<Unit>()
        val optOutCommitted = CompletableDeferred<Unit>()

        val sealJob = async(Dispatchers.Default) {
            repository.beforePersistSealedGiftWrapForTest = {
                if (hookCalls++ == 0) {
                    sealedBeforeOptOut.complete(Unit)
                    optOutCommitted.await()
                }
            }
            try {
                repository.sealGiftWrapPayload(queuedPayload, NostrSignerInternal(senderKeys))
            } finally {
                repository.beforePersistSealedGiftWrapForTest = null
            }
        }

        withTimeout(5_000) { sealedBeforeOptOut.await() }
        store.setGenerate(senderHex, false)
        optOutCommitted.complete(Unit)
        assertTrue(withTimeout(5_000) { sealJob.await() })
        assertEquals(2, hookCalls, "expected attempt 1 discard + attempt 2 clean seal")

        val finalLine = db.chatMessageDao().getChatMessagesByChatRoomId(chatRoom.id).single()
        assertNull(finalLine.linkPreview)
        val wrapIds = db.broadcastNostrEventRequestDao().getByChatMessageId(finalLine.chatMessage.id).map { it.nostrEventId }.distinct()
        val peerWraps = db.nostrEventDao().getNostrEventsByIds(wrapIds).filter { ev ->
            ev.tags.any { it.firstOrNull() == "p" && it.getOrNull(1)?.equals(peerHex, ignoreCase = true) == true }
        }
        val unwrapped = assertNotNull(
            GiftWrapEvent(
                id = peerWraps.single().id,
                pubKey = peerWraps.single().pubKey,
                createdAt = peerWraps.single().createdAt.epochSeconds,
                kind = peerWraps.single().kind,
                tags = peerWraps.single().tags,
                content = peerWraps.single().content,
                sig = peerWraps.single().sig,
            ).unwrapAndUnsealOrNull(NostrSignerInternal(peerKeys)),
        )
        assertFalse(unwrapped.tags.any { it.firstOrNull() == LinkPreviews.TAG })
    }

    @Test
    fun `opt-out after Marmot DM pre-wrap retries and encrypts without link_preview`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val standIn = MarmotStandIn()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
        val chatRepo = DatabaseChatRepository(db, scope)
        val store = LinkPreviewSettingsStore(db)

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        val groupRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("dm-race"))
        val groupLocalRoom = assertNotNull(db.chatRoomDao().findChatRoomById(groupRoomId))

        chatRepo.sendChatMessage(
            text = "dm-race $url",
            localChatRoom = groupLocalRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = LinkPreviews.LinkPreview(url = url, title = "Mid DM Wrap Preview"),
            directMessageRecipientPublicKey = standIn.hex,
        )
        val queuedDm = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()

        var hookCalls = 0
        val preWrappedBeforeOptOut = CompletableDeferred<Unit>()
        val optOutCommitted = CompletableDeferred<Unit>()
        val outboundDao = db.marmotOutboundDao()
        val sendJob = async(Dispatchers.Default) {
            outboundDao.beforeMarmotEncryptTxForTest = {
                if (hookCalls++ == 0) {
                    preWrappedBeforeOptOut.complete(Unit)
                    optOutCommitted.await()
                }
            }
            try {
                marmotRepo.encryptAndSendMarmotInnerEvent(queuedDm, NostrSignerSync(senderKeys))
            } finally {
                outboundDao.beforeMarmotEncryptTxForTest = null
            }
        }

        withTimeout(5_000) { preWrappedBeforeOptOut.await() }
        store.setGenerate(senderHex, false)
        optOutCommitted.complete(Unit)
        withTimeout(5_000) { sendJob.await() }
        assertEquals(2, hookCalls, "expected DM wrap rollback retry without link_preview")

        val finalLine = db.chatMessageDao().getChatMessagesByChatRoomId(groupRoomId).single { it.chatMessage.isUserMessage }
        assertNull(finalLine.linkPreview)
        val outerEvent = assertNotNull(db.nostrEventDao().getNostrEventById(assertNotNull(finalLine.chatMessage.marmotGroupEventId)))
        val dmRumor = decryptGroupEventAppRumor(
            standIn,
            GroupEvent(outerEvent.id, outerEvent.pubKey, outerEvent.createdAt.epochSeconds, outerEvent.tags, outerEvent.content, outerEvent.sig),
            isDirectMessage = true,
        )
        assertFalse(dmRumor.tags.any { it.firstOrNull() == LinkPreviews.TAG })
        assertEquals(finalLine.chatMessage.marmotInnerEventId, dmRumor.id)
    }

    @Test
    fun `post-encryption opt-out revokes unfinished NIP-17, Marmot group, and DM broadcasts and cancels in-flight jobs`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()
        val standIn = MarmotStandIn()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
        val chatRepo = DatabaseChatRepository(db, scope)
        val nostrRepo = DatabaseNostrRepository(db, scope)
        val store = LinkPreviewSettingsStore(db)
        val preview = LinkPreviews.LinkPreview(url = url, title = "Encrypted Preview")

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")

        // 1) NIP-17 sealed preview wrap
        val nip17RoomId = "4d".repeat(32)
        val nip17Room = ChatRoom(id = nip17RoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null)
        db.chatRoomDao().upsert(nip17Room)
        val peerParticipant = Participant(participantPublicKey = peerHex, chatRoomId = nip17RoomId, relayHint = "wss://relay.example")
        db.participantDao().upsert(listOf(peerParticipant))
        chatRepo.sendChatMessage(
            text = "nip17 $url",
            localChatRoom = LocalChatRoom(nip17Room, listOf(LocalParticipant(peerParticipant, null))),
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = preview,
        )
        val nip17Line = db.chatMessageDao().getChatMessagesByChatRoomId(nip17RoomId).single()
        val nip17Payload = assertNotNull(db.giftWrapPayloadDao().getById(nip17Line.chatMessage.giftWrapPayloadId!!))
        assertTrue(chatRepo.sealGiftWrapPayload(nip17Payload, NostrSignerInternal(senderKeys)))

        // 2) Marmot group + prewrapped DM encrypted preview events
        val groupRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("broadcast-fence"))
        val groupLocalRoom = assertNotNull(db.chatRoomDao().findChatRoomById(groupRoomId))
        chatRepo.sendChatMessage(text = "group $url", localChatRoom = groupLocalRoom, replyToEventId = null, replyToMessageId = null, linkPreview = preview)
        chatRepo.sendChatMessage(
            text = "dm $url",
            localChatRoom = groupLocalRoom,
            replyToEventId = null,
            replyToMessageId = null,
            linkPreview = preview,
            directMessageRecipientPublicKey = standIn.hex,
        )
        val queuedMarmot = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex)
        assertEquals(2, queuedMarmot.size)
        queuedMarmot.forEach { marmotRepo.encryptAndSendMarmotInnerEvent(it, NostrSignerSync(senderKeys)) }

        val allRequests = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
        assertTrue(allRequests.size >= 3, "expected queued broadcasts for NIP-17, Marmot group, and Marmot DM")

        // Mark one request per event PROCESSING (claimed-but-unpublished) and register active publisher Jobs.
        val distinctEventIds = allRequests.map { it.nostrEventId }.distinct()
        assertTrue(distinctEventIds.size >= 3)
        val claimedRequests = distinctEventIds.map { eventId ->
            val req = allRequests.first { it.nostrEventId == eventId }
            val updated = req.copy(status = BroadcastStatus.PROCESSING)
            db.broadcastNostrEventRequestDao().upsert(updated)
            updated
        }
        val inFlightJobs = claimedRequests.map { req ->
            val job = Job()
            assertTrue(nostrRepo.registerLinkPreviewPublish(req.nostrEventId, job))
            job
        }

        // Opt out: must delete every unfinished broadcast, cancel in-flight jobs, and block future registrations.
        store.setGenerate(senderHex, false)
        assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())
        inFlightJobs.forEach { assertTrue(it.isCancelled, "expected in-flight preview publish job to be cancelled") }
        distinctEventIds.forEach { eventId ->
            assertFalse(nostrRepo.registerLinkPreviewPublish(eventId, Job()), "expected registerLinkPreviewPublish to refuse $eventId")
        }

        // Late callbacks from claimed publishers must never resurrect deleted requests or write receipts.
        val stale = claimedRequests.first()
        listOf(
            BroadcastStatus.FAILED,
            BroadcastStatus.REJECTED,
            BroadcastStatus.PUBLISHED,
            BroadcastStatus.PENDING,
        ).forEach { status ->
            nostrRepo.broadcastProcessed(stale, status, reason = "late callback after preview opt-out")
            assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())
            assertEquals(emptyList(), db.broadcastNostrEventReceiptDao().getAllBroadcastNostrEventReceipts())
        }
    }

    @Test
    fun `same-second NIP-17 sends with and without preview stay independent on opt-out`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()
        val store = LinkPreviewSettingsStore(db)
        val sameSecond = 1_800_000_000L
        val text = "same second $url"
        val roomIdLocal = "5e".repeat(32)

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")
        db.chatRoomDao().upsert(ChatRoom(id = roomIdLocal, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
        db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = roomIdLocal, relayHint = "wss://relay.example")))

        val baseTags = arrayOf(arrayOf("p", peerHex, "wss://relay.example"))
        val previewTags = LinkPreviews.withPreview(baseTags, text, LinkPreviews.LinkPreview(url = url, title = "Collision Preview"), sameSecond)

        suspend fun enqueue(tags: Array<Array<String>>): GiftWrapPayload {
            val id = EventHasher.hashId(pubKey = senderHex, createdAt = sameSecond, kind = 14, tags = tags, content = text)
            val payload = GiftWrapPayload(
                id = id,
                kind = 14,
                tags = tags,
                createdAt = Instant.fromEpochSeconds(sameSecond),
                content = text,
                chatRoomId = roomIdLocal,
                publicKey = senderHex,
            )
            db.giftWrapPayloadDao().upsert(payload)
            db.chatMessageDao().upsert(
                ChatMessage(
                    content = text,
                    chatRoomId = roomIdLocal,
                    senderPublicKey = senderHex,
                    isUserMessage = true,
                    giftWrapPayloadId = id,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    createdAt = kotlin.time.Clock.System.now(),
                ),
            )
            return payload
        }

        // Case A: queued collision (both unsealed in the same second).
        val plainQueued = enqueue(baseTags)
        val previewQueued = enqueue(previewTags)
        assertNotEquals(plainQueued.id, previewQueued.id)

        store.setGenerate(senderHex, false)
        val linesQueued = db.chatMessageDao().getChatMessagesByChatRoomId(roomIdLocal)
        assertEquals(2, linesQueued.size)
        val idsAfterQueued = linesQueued.map { assertNotNull(it.chatMessage.giftWrapPayloadId) }.toSet()
        assertEquals(2, idsAfterQueued.size, "same-second queued sends must NOT collapse into one row")
        assertTrue(plainQueued.id in idsAfterQueued)
        assertFalse(previewQueued.id in idsAfterQueued)
        linesQueued.forEach { line ->
            val p = assertNotNull(db.giftWrapPayloadDao().getById(line.chatMessage.giftWrapPayloadId!!))
            assertFalse(p.tags.any { it.firstOrNull() == LinkPreviews.TAG })
            assertNull(line.linkPreview)
        }
        assertTrue(repository.sealGiftWrapPayload(plainQueued, NostrSignerInternal(senderKeys)))
        assertTrue(repository.sealGiftWrapPayload(previewQueued, NostrSignerInternal(senderKeys)))
        assertEquals(2, db.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.giftWrapSealId != null })

        // Case B: already-sealed collision (plain sent first in another room at the exact same second).
        val roomB = "6f".repeat(32)
        db.chatRoomDao().upsert(ChatRoom(id = roomB, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
        db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = roomB, relayHint = "wss://relay.example")))
        val sentSecond = sameSecond + 10
        val previewTagsB = LinkPreviews.withPreview(baseTags, text, LinkPreviews.LinkPreview(url = url, title = "Sent Collision"), sentSecond)
        val plainSentId = EventHasher.hashId(pubKey = senderHex, createdAt = sentSecond, kind = 14, tags = baseTags, content = text)
        val plainSent = GiftWrapPayload(id = plainSentId, kind = 14, tags = baseTags, createdAt = Instant.fromEpochSeconds(sentSecond), content = text, chatRoomId = roomB, publicKey = senderHex)
        db.giftWrapPayloadDao().upsert(plainSent)
        db.chatMessageDao().upsert(ChatMessage(content = text, chatRoomId = roomB, senderPublicKey = senderHex, isUserMessage = true, giftWrapPayloadId = plainSentId, marmotGroupEventId = null, marmotInnerEventId = null, createdAt = kotlin.time.Clock.System.now()))
        assertTrue(repository.sealGiftWrapPayload(plainSent, NostrSignerInternal(senderKeys)))
        assertNotNull(db.giftWrapPayloadDao().getById(plainSentId)?.giftWrapSealId)

        store.setGenerate(senderHex, true)
        val previewCollisionId = EventHasher.hashId(pubKey = senderHex, createdAt = sentSecond, kind = 14, tags = previewTagsB, content = text)
        val previewCollision = GiftWrapPayload(id = previewCollisionId, kind = 14, tags = previewTagsB, createdAt = Instant.fromEpochSeconds(sentSecond), content = text, chatRoomId = roomB, publicKey = senderHex)
        db.giftWrapPayloadDao().upsert(previewCollision)
        db.chatMessageDao().upsert(ChatMessage(content = text, chatRoomId = roomB, senderPublicKey = senderHex, isUserMessage = true, giftWrapPayloadId = previewCollisionId, marmotGroupEventId = null, marmotInnerEventId = null, createdAt = kotlin.time.Clock.System.now()))

        store.setGenerate(senderHex, false)
        val roomBLines = db.chatMessageDao().getChatMessagesByChatRoomId(roomB)
        assertEquals(2, roomBLines.size)
        val secondPayloadId = roomBLines.map { assertNotNull(it.chatMessage.giftWrapPayloadId) }.single { it != plainSentId }
        val secondPayloadBeforeSeal = assertNotNull(db.giftWrapPayloadDao().getById(secondPayloadId))
        assertNull(secondPayloadBeforeSeal.giftWrapSealId, "preview send must NOT adopt already-sealed sibling row")
        assertFalse(secondPayloadBeforeSeal.tags.any { it.firstOrNull() == LinkPreviews.TAG })

        // Draining via stale pre-opt-out snapshot must seal the independent replacement cleanly.
        assertTrue(repository.sealGiftWrapPayload(previewCollision, NostrSignerInternal(senderKeys)))
        assertNotNull(db.giftWrapPayloadDao().getById(secondPayloadId)?.giftWrapSealId)
    }

    @Test
    fun `same-second Marmot sends with and without preview stay independent on opt-out`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val standIn = MarmotStandIn()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
        val store = LinkPreviewSettingsStore(db)
        val sameSecond = 1_800_000_100L
        val text = "same second marmot $url"

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        val groupRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("marmot-collision"))
        val plainTags = emptyArray<Array<String>>()
        val previewTags = LinkPreviews.withPreview(plainTags, text, LinkPreviews.LinkPreview(url = url, title = "Marmot Collision"), sameSecond)

        suspend fun enqueue(ts: Long, tags: Array<Array<String>>): MarmotInnerEvent {
            val id = EventHasher.hashId(pubKey = senderHex, createdAt = ts, kind = ChatEvent.KIND, tags = tags, content = text)
            val inner = MarmotInnerEvent(
                id = id,
                publicKey = senderHex,
                createdAt = Instant.fromEpochSeconds(ts),
                tags = tags,
                content = text,
                chatRoomId = groupRoomId,
                kind = ChatEvent.KIND,
            )
            db.marmotInnerEventDao().upsert(inner)
            db.chatMessageDao().upsert(
                ChatMessage(
                    content = text,
                    chatRoomId = groupRoomId,
                    senderPublicKey = senderHex,
                    isUserMessage = true,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = id,
                    createdAt = kotlin.time.Clock.System.now(),
                ),
            )
            return inner
        }

        // Case A: queued collision in the same second.
        val plainQueued = enqueue(sameSecond, plainTags)
        val previewQueued = enqueue(sameSecond, previewTags)
        assertNotEquals(plainQueued.id, previewQueued.id)

        store.setGenerate(senderHex, false)
        val unprocessed = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex)
        assertEquals(2, unprocessed.size, "same-second Marmot queued sends must NOT collapse into one row")
        unprocessed.forEach { assertFalse(it.tags.any { t -> t.firstOrNull() == LinkPreviews.TAG }) }

        marmotRepo.encryptAndSendMarmotInnerEvent(plainQueued, NostrSignerSync(senderKeys))
        marmotRepo.encryptAndSendMarmotInnerEvent(previewQueued, NostrSignerSync(senderKeys))
        val userLinesA = db.chatMessageDao().getChatMessagesByChatRoomId(groupRoomId).filter { it.chatMessage.isUserMessage }
        assertEquals(2, userLinesA.size)
        assertEquals(2, userLinesA.mapNotNull { it.chatMessage.marmotGroupEventId }.distinct().size)

        // Case B: already-sent collision at the exact same second.
        val sentSecond = sameSecond + 20
        val previewTagsB = LinkPreviews.withPreview(plainTags, text, LinkPreviews.LinkPreview(url = url, title = "Marmot Sent Collision"), sentSecond)
        val plainSent = enqueue(sentSecond, plainTags)
        marmotRepo.encryptAndSendMarmotInnerEvent(plainSent, NostrSignerSync(senderKeys))
        assertNotNull(db.marmotInnerEventDao().getById(plainSent.id)?.marmotGroupEventId)

        store.setGenerate(senderHex, true)
        val previewCollision = enqueue(sentSecond, previewTagsB)
        store.setGenerate(senderHex, false)

        val userLinesB = db.chatMessageDao().getChatMessagesByChatRoomId(groupRoomId).filter { it.chatMessage.isUserMessage }
        assertEquals(4, userLinesB.size)
        val newInnerId = userLinesB
            .mapNotNull { it.chatMessage.marmotInnerEventId }
            .single { it !in userLinesA.mapNotNull { l -> l.chatMessage.marmotInnerEventId } && it != plainSent.id }
        val newInnerBeforeSend = assertNotNull(db.marmotInnerEventDao().getById(newInnerId))
        assertNull(newInnerBeforeSend.marmotGroupEventId, "preview send must NOT adopt already-sent sibling row")
        assertFalse(newInnerBeforeSend.tags.any { it.firstOrNull() == LinkPreviews.TAG })

        marmotRepo.encryptAndSendMarmotInnerEvent(previewCollision, NostrSignerSync(senderKeys))
        assertNotNull(db.marmotInnerEventDao().getById(newInnerId)?.marmotGroupEventId)
    }

    @Test
    fun `socket-send barrier blocks preview send on opt-out without cancelling publisher and waits for in-flight handoff`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()
        val store = LinkPreviewSettingsStore(db)
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val poolScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val nostrRepo = DatabaseNostrRepository(db, repoScope, MutableStateFlow(null))
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")
            val dmRoomId = "8a".repeat(32)
            val relayUrl = "wss://barrier.example/"
            db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
            db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = relayUrl)))
            val preview = LinkPreviews.LinkPreview(url = url, title = "Barrier Preview")
            repository.sendChatMessage(
                text = "barrier $url",
                localChatRoom = LocalChatRoom(
                    chatRoom = db.chatRoomDao().findChatRoomById(dmRoomId)!!.chatRoom,
                    localParticipants = db.chatRoomDao().findChatRoomById(dmRoomId)!!.localParticipants,
                ),
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val payload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
            assertTrue(repository.sealGiftWrapPayload(payload, NostrSignerInternal(senderKeys)))
            val req = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().first()
            val eventRow = assertNotNull(db.nostrEventDao().getNostrEventById(req.nostrEventId))

            val sentIds = Collections.synchronizedList(mutableListOf<String>())
            val socketFactory = object : NostrSocketClientFactory {
                override fun create(
                    wssUrl: String,
                    incomingCompressionEnabled: Boolean,
                    onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                    onSocketConnectionClosed: SocketConnectionClosedCallback?,
                    onSocketConnectionReopened: SocketConnectionReopenedCallback?,
                ): NostrSocketClient = object : NostrSocketClient {
                    private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 8)
                    override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
                    override val socketUrl: String = wssUrl
                    override var autoReconnect: Boolean = false
                    override suspend fun close() = Unit
                    override suspend fun ensureSocketConnectionOrThrow() {
                        onSocketConnectionOpened?.invoke(wssUrl)
                    }
                    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
                    override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
                    override suspend fun sendCLOSE(subscriptionId: String) = Unit
                    override suspend fun sendCOUNT(data: JsonObject): String = "unused"
                    override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
                    override suspend fun sendEVENT(signedEvent: JsonObject) {
                        val id = signedEvent["id"]?.jsonPrimitive?.content ?: return
                        sentIds.add(id)
                        _incoming.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
                    }
                }
            }

            // Part A: Direct RelayPool.publishEvent barrier WITHOUT job cancellation.
            val pool = RelayPool(
                scope = poolScope,
                nostrSocketClientFactory = socketFactory,
                cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
            )
            val beforeGuard = CompletableDeferred<Unit>()
            val releaseGuard = CompletableDeferred<Unit>()
            val publishResult = async {
                pool.publishEvent(
                    nostrEvent = eventRow,
                    relays = setOf(relayUrl.toRelayDTO()),
                    wrapSocketSend = { doSend ->
                        beforeGuard.complete(Unit)
                        releaseGuard.await()
                        nostrRepo.guardLinkPreviewSocketSend(eventRow.id, send = doSend)
                    },
                ).toList()
            }
            withTimeout(5_000) { beforeGuard.await() }
            store.setGenerate(senderHex, false)
            releaseGuard.complete(Unit)
            val results = withTimeout(5_000) { publishResult.await() }
            assertEquals(emptyList(), sentIds, "Revoked preview event must NEVER enter sendEVENT even without job cancellation")
            assertIs<LinkPreviewRevokedException>(results.single().error)
            assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())

            // Part B: Opt-out must wait for an already-entered socket handoff to exit before returning,
            // for BOTH NIP-17 and Marmot preview broadcasts (synchronized deterministically without delay()).
            store.setGenerate(senderHex, true)
            repository.sendChatMessage(
                text = "barrier drain nip17 $url",
                localChatRoom = LocalChatRoom(
                    chatRoom = db.chatRoomDao().findChatRoomById(dmRoomId)!!.chatRoom,
                    localParticipants = db.chatRoomDao().findChatRoomById(dmRoomId)!!.localParticipants,
                ),
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val payloadB = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
            assertTrue(repository.sealGiftWrapPayload(payloadB, NostrSignerInternal(senderKeys)))
            val wrapIdB = db.giftWrapPayloadDao().getWrapNostrEventIdsByPayloadIds(listOf(payloadB.id)).single()
            val eventRowB = assertNotNull(db.nostrEventDao().getNostrEventById(wrapIdB))

            suspend fun assertOptOutDrainsInFlightHandoff(targetEvent: NostrEvent, label: String) {
                store.setGenerate(senderHex, true)
                val inSendEvent = CompletableDeferred<Unit>()
                val awaitingHandoffs = CompletableDeferred<Unit>()
                val allowSendExit = CompletableDeferred<Unit>()
                val optOutFinished = CompletableDeferred<Unit>()
                val drainSocketFactory = object : NostrSocketClientFactory {
                    override fun create(
                        wssUrl: String,
                        incomingCompressionEnabled: Boolean,
                        onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                        onSocketConnectionClosed: SocketConnectionClosedCallback?,
                        onSocketConnectionReopened: SocketConnectionReopenedCallback?,
                    ): NostrSocketClient = object : NostrSocketClient {
                        private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 8)
                        override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
                        override val socketUrl: String = wssUrl
                        override var autoReconnect: Boolean = false
                        override suspend fun close() = Unit
                        override suspend fun ensureSocketConnectionOrThrow() {
                            onSocketConnectionOpened?.invoke(wssUrl)
                        }
                        override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
                        override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
                        override suspend fun sendCLOSE(subscriptionId: String) = Unit
                        override suspend fun sendCOUNT(data: JsonObject): String = "unused"
                        override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
                        override suspend fun sendEVENT(signedEvent: JsonObject) {
                            val id = signedEvent["id"]?.jsonPrimitive?.content ?: return
                            inSendEvent.complete(Unit)
                            // Simulate an already-entered blocking socket write that cannot unwind until completion.
                            withContext(NonCancellable) {
                                allowSendExit.await()
                            }
                            _incoming.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
                        }
                    }
                }
                val drainPool = RelayPool(
                    scope = poolScope,
                    nostrSocketClientFactory = drainSocketFactory,
                    cachingImportRepository = CachingImportRepository.NO_OP_CACHING_IMPORT_REPOSITORY,
                )
                db.linkPreviewDispatchRegistry.onOptOutAwaitingHandoffsForTest = {
                    awaitingHandoffs.complete(Unit)
                }
                try {
                    val handoffJob = launch {
                        drainPool.publishEvent(
                            nostrEvent = targetEvent,
                            relays = setOf(relayUrl.toRelayDTO()),
                            wrapSocketSend = { doSend ->
                                nostrRepo.guardLinkPreviewSocketSend(targetEvent.id, send = doSend)
                            },
                        ).toList()
                    }
                    withTimeout(5_000) { inSendEvent.await() }
                    val optOutJob = launch {
                        store.setGenerate(senderHex, false)
                        optOutFinished.complete(Unit)
                    }
                    withTimeout(5_000) { awaitingHandoffs.await() }
                    assertFalse(optOutFinished.isCompleted, "$label: opt-out must wait for an already-entered sendEVENT handoff to exit")
                    allowSendExit.complete(Unit)
                    withTimeout(5_000) {
                        handoffJob.join()
                        optOutJob.join()
                    }
                    assertTrue(optOutFinished.isCompleted, "$label: opt-out must complete once sendEVENT exits")
                    assertFalse(store.get(senderHex).generateLinkPreviews)
                } finally {
                    allowSendExit.complete(Unit)
                    db.linkPreviewDispatchRegistry.onOptOutAwaitingHandoffsForTest = null
                }
            }
            assertOptOutDrainsInFlightHandoff(eventRowB, "NIP-17")

            // Seed Marmot preview event after NIP-17's opt-out so it is not pre-revoked before its own handoff.
            val standInB = MarmotStandIn()
            val marmotRepoB = DatabaseMarmotRepository(db, repoScope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
            val groupRoomIdB = standInB.inviteApp(db, marmotRepoB, senderKeys, standInB.createGroup("barrier-marmot-drain"))
            store.setGenerate(senderHex, true)
            repository.sendChatMessage(
                text = "barrier marmot $url",
                localChatRoom = db.chatRoomDao().findChatRoomById(groupRoomIdB)!!,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val marmotInnerB = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()
            marmotRepoB.encryptAndSendMarmotInnerEvent(marmotInnerB, NostrSignerSync(senderKeys))
            val marmotEventIdB = assertNotNull(db.marmotInnerEventDao().getById(marmotInnerB.id)?.marmotGroupEventId)
            val marmotEventRowB = assertNotNull(db.nostrEventDao().getNostrEventById(marmotEventIdB))
            assertOptOutDrainsInFlightHandoff(marmotEventRowB, "Marmot")
        } finally {
            poolScope.cancelAndJoin()
            repoScope.cancelAndJoin()
        }
    }

    @Test
    fun `a mesh send is guarded as a socket send is, refused after an opt-out, and an opt-out waits for one under way`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerHex = KeyPair().pubKey.toHexKey()
        val store = LinkPreviewSettingsStore(db)
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val nostrRepo = DatabaseNostrRepository(db, repoScope, MutableStateFlow(null))
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")
            val dmRoomId = "8b".repeat(32)
            db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
            db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = "wss://mesh-guard.example/")))
            suspend fun sealedPreview(text: String): String {
                repository.sendChatMessage(
                    text = "$text $url",
                    localChatRoom = LocalChatRoom(
                        chatRoom = db.chatRoomDao().findChatRoomById(dmRoomId)!!.chatRoom,
                        localParticipants = db.chatRoomDao().findChatRoomById(dmRoomId)!!.localParticipants,
                    ),
                    replyToEventId = null,
                    replyToMessageId = null,
                    linkPreview = LinkPreviews.LinkPreview(url = url, title = "Mesh Preview"),
                )
                val payload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
                assertTrue(repository.sealGiftWrapPayload(payload, NostrSignerInternal(senderKeys)))
                return db.giftWrapPayloadDao().getWrapNostrEventIdsByPayloadIds(listOf(payload.id)).single()
            }

            // Allowed while previews are on.
            val first = sealedPreview("first")
            var sends = 0
            assertTrue(nostrRepo.guardMeshSend(first) { sends++ })
            assertEquals(1, sends)

            // The check passes, then the opt-out commits: the guarded send does not run.
            val second = sealedPreview("second")
            assertTrue(nostrRepo.isMeshSendAuthorized(second))
            store.setGenerate(senderHex, false)
            assertFalse(nostrRepo.guardMeshSend(second) { sends++ })
            assertEquals(1, sends)

            // One under way when the opt-out begins: the opt-out waits for it and cancels it, and the
            // caller, the carrier's work loop, carries on.
            store.setGenerate(senderHex, true)
            val third = sealedPreview("third")
            val inSend = CompletableDeferred<Unit>()
            val awaitingHandoffs = CompletableDeferred<Unit>()
            db.linkPreviewDispatchRegistry.onOptOutAwaitingHandoffsForTest = { awaitingHandoffs.complete(Unit) }
            try {
                val guarded = async {
                    val ran = nostrRepo.guardMeshSend(third) {
                        inSend.complete(Unit)
                        awaitCancellation()
                    }
                    ran to isActive
                }
                withTimeout(5_000) { inSend.await() }
                val optOut = launch { store.setGenerate(senderHex, false) }
                withTimeout(5_000) { awaitingHandoffs.await() }
                val (ran, callerActive) = withTimeout(5_000) { guarded.await() }
                withTimeout(5_000) { optOut.join() }
                assertFalse(ran, "a send the opt-out cancelled did not go")
                assertTrue(callerActive, "the opt-out cancels the send, never the loop that asked for it")
                assertFalse(store.get(senderHex).generateLinkPreviews)
            } finally {
                db.linkPreviewDispatchRegistry.onOptOutAwaitingHandoffsForTest = null
            }
        } finally {
            repoScope.cancelAndJoin()
        }
    }

    @Test
    fun `SynchronizationEngine blocks post-registration NIP-17 and Marmot preview broadcasts on opt-out`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()
        val relayUrl = "wss://sync-barrier.example/"
        val store = LinkPreviewSettingsStore(db)
        val standIn = MarmotStandIn()
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tempDir = Files.createTempDirectory("link-preview-sync-barrier").toFile()
        try {
            val nostrRepo = DatabaseNostrRepository(db, repoScope, MutableStateFlow(null))
            val marmotRepo = DatabaseMarmotRepository(db, repoScope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
            val chatRepo = DatabaseChatRepository(db, repoScope, MutableStateFlow(null))
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")

            // Seed sealed NIP-17 preview broadcast.
            val dmRoomId = "9a".repeat(32)
            db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
            db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = relayUrl)))
            val preview = LinkPreviews.LinkPreview(url = url, title = "Sync Barrier Preview")
            chatRepo.sendChatMessage(
                text = "sync nip17 $url",
                localChatRoom = db.chatRoomDao().findChatRoomById(dmRoomId)!!,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val nip17Payload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
            assertTrue(chatRepo.sealGiftWrapPayload(nip17Payload, NostrSignerInternal(senderKeys)))

            // Seed published Marmot preview broadcast.
            val groupRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("sync-barrier-group"))
            chatRepo.sendChatMessage(
                text = "sync marmot $url",
                localChatRoom = db.chatRoomDao().findChatRoomById(groupRoomId)!!,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val marmotInner = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()
            marmotRepo.encryptAndSendMarmotInnerEvent(marmotInner, NostrSignerSync(senderKeys))
            // Point all seeded broadcast requests at the controlled test relay URL.
            val existingReqs = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            assertTrue(existingReqs.size >= 2)
            existingReqs.forEach { r ->
                db.broadcastNostrEventRequestDao().upsert(r.copy(relayURL = relayUrl, status = BroadcastStatus.PENDING))
            }

            val connectEntered = CompletableDeferred<Unit>()
            val releaseConnect = CompletableDeferred<Unit>()
            val sentIds = Collections.synchronizedList(mutableListOf<String>())
            val socketFactory = object : NostrSocketClientFactory {
                override fun create(
                    wssUrl: String,
                    incomingCompressionEnabled: Boolean,
                    onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                    onSocketConnectionClosed: SocketConnectionClosedCallback?,
                    onSocketConnectionReopened: SocketConnectionReopenedCallback?,
                ): NostrSocketClient = object : NostrSocketClient {
                    private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 8)
                    override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
                    override val socketUrl: String = wssUrl
                    override var autoReconnect: Boolean = false
                    override suspend fun close() = Unit
                    override suspend fun ensureSocketConnectionOrThrow() {
                        // Only the broadcast relay is held: other sockets -- the inbox lookups a
                        // Welcome queues (docs/nip17-inbox-routing.md) -- must not stand in for it.
                        if (wssUrl.trimEnd('/') == relayUrl.trimEnd('/')) {
                            connectEntered.complete(Unit)
                            releaseConnect.await()
                        }
                        onSocketConnectionOpened?.invoke(wssUrl)
                    }
                    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
                    override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
                    override suspend fun sendCLOSE(subscriptionId: String) = Unit
                    override suspend fun sendCOUNT(data: JsonObject): String = "unused"
                    override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
                    override suspend fun sendEVENT(signedEvent: JsonObject) {
                        val id = signedEvent["id"]?.jsonPrimitive?.content ?: return
                        sentIds.add(id)
                        _incoming.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
                    }
                }
            }

            val key = PrivateKey(ByteVector32(senderKeys.privKey!!.toHexKey()))
            val identity = Identity.signing(
                id = key.publicKey().xOnly().toWalletId(),
                kind = IdentityKind.NostrSecret,
                nostrPrivateKey = key,
                userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { tempDir.resolve("u.preferences_pb").path.toPath() }),
                internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { tempDir.resolve("i.preferences_pb").path.toPath() }),
            )
            val activeIdentity = MutableStateFlow<Identity?>(identity)
            val relayRepository = object : RelayRepository {
                override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                    emit(listOf(Relay(publicKey = publicKey, type = "user", url = relayUrl, read = true, write = true)))
                }
            }
            val firstWorkerExited = CompletableDeferred<Unit>()
            val vm = SynchronizationEngine(
                activeIdentityStateFlow = activeIdentity,
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                relayRepository = relayRepository,
                scope = vmScope,
                nostrSocketClientFactory = socketFactory,
            )
            vm.afterBroadcastWorkerExitForTest = {
                firstWorkerExited.complete(Unit)
            }

            withTimeout(10_000) { connectEntered.await() }
            store.setGenerate(senderHex, false)
            releaseConnect.complete(Unit)
            withTimeout(10_000) { firstWorkerExited.await() }
            assertEquals(emptyList(), sentIds, "Opt-out must prevent preview-bearing NIP-17 and Marmot events from reaching sendEVENT")
            assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())
        } finally {
            vmScope.cancelAndJoin()
            repoScope.cancelAndJoin()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `opt-out then re-enable rejects stale claimed NIP-17 and Marmot preview workers`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()
        val relayUrl = "wss://stale-reenable.example/"
        val store = LinkPreviewSettingsStore(db)
        val standIn = MarmotStandIn()
        val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tempDir = Files.createTempDirectory("link-preview-stale-reenable").toFile()
        try {
            val nostrRepo = DatabaseNostrRepository(db, repoScope, MutableStateFlow(null))
            val marmotRepo = DatabaseMarmotRepository(db, repoScope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
            val chatRepo = DatabaseChatRepository(db, repoScope, MutableStateFlow(null))
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")
            val preview = LinkPreviews.LinkPreview(url = url, title = "Stale Claim Preview")

            // Seed sealed NIP-17 preview broadcast.
            val dmRoomId = "9c".repeat(32)
            db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
            db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = relayUrl)))
            chatRepo.sendChatMessage(
                text = "stale nip17 $url",
                localChatRoom = db.chatRoomDao().findChatRoomById(dmRoomId)!!,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val nip17Payload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
            assertTrue(chatRepo.sealGiftWrapPayload(nip17Payload, NostrSignerInternal(senderKeys)))

            // Seed published Marmot preview broadcast.
            val groupRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("stale-reenable-group"))
            chatRepo.sendChatMessage(
                text = "stale marmot $url",
                localChatRoom = db.chatRoomDao().findChatRoomById(groupRoomId)!!,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val marmotInner = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()
            marmotRepo.encryptAndSendMarmotInnerEvent(marmotInner, NostrSignerSync(senderKeys))

            val seeded = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            assertTrue(seeded.size >= 2)
            val nip17Req = seeded.first { db.giftWrapPayloadDao().getByWrapNostrEventId(it.nostrEventId).isNotEmpty() }
            val marmotReq = seeded.first { db.marmotInnerEventDao().getByMarmotGroupEventId(it.nostrEventId).isNotEmpty() }
            // Clear all seeded rows so each transport runs cleanly through the live VM one at a time.
            db.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(seeded.map { it.nostrEventId })

            var pausedBeforeRegister = CompletableDeferred<Long>()
            var releaseRegister = CompletableDeferred<Unit>()
            var exitedReqId = CompletableDeferred<Long>()
            val sentIds = Collections.synchronizedList(mutableListOf<String>())
            val socketFactory = object : NostrSocketClientFactory {
                override fun create(
                    wssUrl: String,
                    incomingCompressionEnabled: Boolean,
                    onSocketConnectionOpened: SocketConnectionOpenedCallback?,
                    onSocketConnectionClosed: SocketConnectionClosedCallback?,
                    onSocketConnectionReopened: SocketConnectionReopenedCallback?,
                ): NostrSocketClient = object : NostrSocketClient {
                    private val _incoming = MutableSharedFlow<NostrIncomingMessage>(extraBufferCapacity = 8)
                    override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incoming.asSharedFlow()
                    override val socketUrl: String = wssUrl
                    override var autoReconnect: Boolean = false
                    override suspend fun close() = Unit
                    override suspend fun ensureSocketConnectionOrThrow() {
                        onSocketConnectionOpened?.invoke(wssUrl)
                    }
                    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) = Unit
                    override suspend fun sendAUTH(signedEvent: JsonObject) = Unit
                    override suspend fun sendCLOSE(subscriptionId: String) = Unit
                    override suspend fun sendCOUNT(data: JsonObject): String = "unused"
                    override suspend fun sendREQ(subscriptionId: String, data: JsonObject) = Unit
                    override suspend fun sendEVENT(signedEvent: JsonObject) {
                        val id = signedEvent["id"]?.jsonPrimitive?.content ?: return
                        sentIds.add(id)
                        _incoming.emit(NostrIncomingMessage.OkMessage(eventId = id, success = true, message = ""))
                    }
                }
            }

            val key = PrivateKey(ByteVector32(senderKeys.privKey!!.toHexKey()))
            val identity = Identity.signing(
                id = key.publicKey().xOnly().toWalletId(),
                kind = IdentityKind.NostrSecret,
                nostrPrivateKey = key,
                userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { tempDir.resolve("u.preferences_pb").path.toPath() }),
                internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { tempDir.resolve("i.preferences_pb").path.toPath() }),
            )
            val relayRepository = object : RelayRepository {
                override suspend fun observePublicKeyRelays(publicKey: String): Flow<List<Relay>> = flow {
                    emit(listOf(Relay(publicKey = publicKey, type = "user", url = relayUrl, read = true, write = true)))
                }
            }
            val activeIdentityFlow = MutableStateFlow<Identity?>(null)
            val vm = SynchronizationEngine(
                activeIdentityStateFlow = activeIdentityFlow,
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                relayRepository = relayRepository,
                scope = vmScope,
                nostrSocketClientFactory = socketFactory,
            )
            vm.beforeLinkPreviewRegisterForTest = { reqId ->
                pausedBeforeRegister.complete(reqId)
                releaseRegister.await()
            }
            vm.afterBroadcastWorkerExitForTest = { reqId ->
                exitedReqId.complete(reqId)
            }
            // Start identity pumping only AFTER both deterministic hooks are installed.
            activeIdentityFlow.value = identity

            // Exercise the full stale-claimed-worker race independently for BOTH NIP-17 and Marmot.
            val deletedReqIds = mutableListOf<Pair<String, Long>>()
            listOf("NIP-17" to nip17Req, "Marmot" to marmotReq).forEach { (label, seedReq) ->
                pausedBeforeRegister = CompletableDeferred()
                releaseRegister = CompletableDeferred()
                exitedReqId = CompletableDeferred()
                store.setGenerate(senderHex, true)
                val insertedReqId = db.broadcastNostrEventRequestDao().upsert(
                    seedReq.copy(id = 0L, relayURL = relayUrl, status = BroadcastStatus.PENDING),
                )
                deletedReqIds += seedReq.nostrEventId to insertedReqId

                val claimedReqId = withTimeout(10_000) { pausedBeforeRegister.await() }
                assertEquals(insertedReqId, claimedReqId, "$label: expected exact seeded request to be claimed")
                assertEquals(BroadcastStatus.PROCESSING, db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(claimedReqId)?.status)

                // Opt out (deletes pending/processing preview broadcasts) and immediately re-enable previews.
                store.setGenerate(senderHex, false)
                assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())
                store.setGenerate(senderHex, true)

                // Release the stale claimed worker: registration MUST refuse it because its exact PROCESSING row is gone.
                releaseRegister.complete(Unit)
                assertEquals(claimedReqId, withTimeout(10_000) { exitedReqId.await() })
                assertEquals(emptyList(), sentIds, "$label: stale claimed worker must NEVER send after opt-out -> re-enable")
                assertEquals(emptyList(), db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests())
            }

            // Verify direct socket guard ALSO rejects both NIP-17 and Marmot deleted request IDs after re-enable.
            deletedReqIds.forEach { (eventId, deletedReqId) ->
                val threw = runCatching {
                    nostrRepo.guardLinkPreviewSocketSend(eventId, requestId = deletedReqId) {
                        sentIds.add("direct-$eventId")
                    }
                }.exceptionOrNull()
                assertIs<LinkPreviewRevokedException>(threw)
            }
            assertEquals(emptyList(), sentIds)

            // Stop the live pump before exercising static DB status controls so the pump does not
            // re-claim the PENDING control row back into PROCESSING underneath the assertion.
            vmScope.cancelAndJoin()

            // A previously revoked preview event stays blocked even if a fresh PROCESSING row appears.
            val revokedReinsertReqId = db.broadcastNostrEventRequestDao().upsert(
                nip17Req.copy(id = 0L, status = BroadcastStatus.PROCESSING),
            )
            assertFalse(nostrRepo.registerLinkPreviewPublish(nip17Req.nostrEventId, Job(), requestId = revokedReinsertReqId))
            assertIs<LinkPreviewRevokedException>(
                runCatching {
                    nostrRepo.guardLinkPreviewSocketSend(nip17Req.nostrEventId, requestId = revokedReinsertReqId) {
                        sentIds.add("revoked-reinsert")
                    }
                }.exceptionOrNull(),
            )

            // Positive and negative request-guard controls for exact PROCESSING matching on a fresh non-revoked event.
            chatRepo.sendChatMessage(
                text = "fresh positive control $url",
                localChatRoom = db.chatRoomDao().findChatRoomById(dmRoomId)!!,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val freshPayload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
            assertTrue(chatRepo.sealGiftWrapPayload(freshPayload, NostrSignerInternal(senderKeys)))
            val freshWrapId = db.giftWrapPayloadDao().getWrapNostrEventIdsByPayloadIds(listOf(freshPayload.id)).single()
            val freshControlReq = BroadcastNostrEventRequest(
                nostrEventId = freshWrapId,
                relayURL = relayUrl,
                status = BroadcastStatus.PROCESSING,
            )
            val controlReqId = db.broadcastNostrEventRequestDao().upsert(freshControlReq)
            assertTrue(nostrRepo.registerLinkPreviewPublish(freshControlReq.nostrEventId, Job(), requestId = controlReqId))
            var positiveSent = false
            nostrRepo.guardLinkPreviewSocketSend(freshControlReq.nostrEventId, requestId = controlReqId) {
                positiveSent = true
            }
            assertTrue(positiveSent, "matching PROCESSING request with previews enabled must be authorized")

            // Mismatched nostrEventId MUST be rejected even while row is PROCESSING.
            assertFalse(nostrRepo.registerLinkPreviewPublish(marmotReq.nostrEventId, Job(), requestId = controlReqId))
            assertIs<LinkPreviewRevokedException>(
                runCatching {
                    nostrRepo.guardLinkPreviewSocketSend(marmotReq.nostrEventId, requestId = controlReqId) {
                        sentIds.add("mismatch")
                    }
                }.exceptionOrNull(),
            )
            // Non-PROCESSING statuses (PENDING / FAILED) MUST be rejected.
            listOf(BroadcastStatus.PENDING, BroadcastStatus.FAILED).forEach { badStatus ->
                db.broadcastNostrEventRequestDao().upsert(
                    freshControlReq.copy(id = controlReqId, status = badStatus),
                )
                assertFalse(nostrRepo.registerLinkPreviewPublish(freshControlReq.nostrEventId, Job(), requestId = controlReqId))
                assertIs<LinkPreviewRevokedException>(
                    runCatching {
                        nostrRepo.guardLinkPreviewSocketSend(freshControlReq.nostrEventId, requestId = controlReqId) {
                            sentIds.add("bad-status-$badStatus")
                        }
                    }.exceptionOrNull(),
                )
            }
            assertEquals(emptyList(), sentIds)
        } finally {
            vmScope.cancelAndJoin()
            repoScope.cancelAndJoin()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `preview then opt-out then identical plain send at same second stays independent for NIP-17 and Marmot`() = runBlocking<Unit> {
        val senderKeys = KeyPair()
        val senderHex = senderKeys.pubKey.toHexKey()
        val peerKeys = KeyPair()
        val peerHex = peerKeys.pubKey.toHexKey()
        val standIn = MarmotStandIn()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
        val store = LinkPreviewSettingsStore(db)
        val text = "preview first $url"
        val preview = LinkPreviews.LinkPreview(url = url, title = "First Preview")
        val baseSecond = 1_800_001_000L

        MarmotStandIn.seedProfile(db, senderHex, "sender")
        MarmotStandIn.seedProfile(db, peerHex, "peer")

        // 1. NIP-17 queued: preview -> opt-out -> plain at same second S.
        val nip17QueuedRoom = "7a".repeat(32)
        db.chatRoomDao().upsert(ChatRoom(id = nip17QueuedRoom, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
        db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = nip17QueuedRoom, relayHint = "wss://relay.example")))
        repository.sendClockEpochSecondsForTest = { baseSecond }
        val nip17QueuedLocal = db.chatRoomDao().findChatRoomById(nip17QueuedRoom)!!
        repository.sendChatMessage(text = text, localChatRoom = nip17QueuedLocal, replyToEventId = null, replyToMessageId = null, linkPreview = preview)
        store.setGenerate(senderHex, false)
        repository.sendChatMessage(text = text, localChatRoom = nip17QueuedLocal, replyToEventId = null, replyToMessageId = null, linkPreview = null)

        val nip17QueuedMsgs = db.chatMessageDao().getChatMessagesByChatRoomId(nip17QueuedRoom)
        assertEquals(2, nip17QueuedMsgs.size)
        val nip17QueuedIds = nip17QueuedMsgs.map { assertNotNull(it.chatMessage.giftWrapPayloadId) }.toSet()
        assertEquals(2, nip17QueuedIds.size)
        nip17QueuedIds.forEach { pid ->
            val p = assertNotNull(db.giftWrapPayloadDao().getById(pid))
            assertFalse(p.tags.any { it.firstOrNull() == LinkPreviews.TAG })
            assertTrue(repository.sealGiftWrapPayload(p, NostrSignerInternal(senderKeys)))
        }
        assertEquals(2, nip17QueuedIds.mapNotNull { db.giftWrapPayloadDao().getById(it)?.giftWrapSealId }.distinct().size)

        // 2. NIP-17 terminal: preview -> seal -> opt-out -> plain at same second S+10.
        store.setGenerate(senderHex, true)
        val nip17TermRoom = "7b".repeat(32)
        db.chatRoomDao().upsert(ChatRoom(id = nip17TermRoom, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
        db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = nip17TermRoom, relayHint = "wss://relay.example")))
        repository.sendClockEpochSecondsForTest = { baseSecond + 10 }
        val nip17TermLocal = db.chatRoomDao().findChatRoomById(nip17TermRoom)!!
        repository.sendChatMessage(text = text, localChatRoom = nip17TermLocal, replyToEventId = null, replyToMessageId = null, linkPreview = preview)
        val nip17TermFirst = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
        assertTrue(repository.sealGiftWrapPayload(nip17TermFirst, NostrSignerInternal(senderKeys)))
        val originalSealId = assertNotNull(db.giftWrapPayloadDao().getById(nip17TermFirst.id)?.giftWrapSealId)
        store.setGenerate(senderHex, false)
        repository.sendChatMessage(text = text, localChatRoom = nip17TermLocal, replyToEventId = null, replyToMessageId = null, linkPreview = null)

        val nip17TermMsgs = db.chatMessageDao().getChatMessagesByChatRoomId(nip17TermRoom)
        assertEquals(2, nip17TermMsgs.size)
        assertEquals(originalSealId, db.giftWrapPayloadDao().getById(nip17TermFirst.id)?.giftWrapSealId, "terminal NIP-17 seal must NOT be cleared")
        val nip17TermSecondId = nip17TermMsgs.map { assertNotNull(it.chatMessage.giftWrapPayloadId) }.single { it != nip17TermFirst.id }
        assertNull(db.giftWrapPayloadDao().getById(nip17TermSecondId)?.giftWrapSealId)

        // 3. Marmot queued: preview -> opt-out -> plain at same second S+20.
        store.setGenerate(senderHex, true)
        val marmotRoom = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("preview-first-marmot"))
        val marmotLocal = db.chatRoomDao().findChatRoomById(marmotRoom)!!
        repository.sendClockEpochSecondsForTest = { baseSecond + 20 }
        repository.sendChatMessage(text = text, localChatRoom = marmotLocal, replyToEventId = null, replyToMessageId = null, linkPreview = preview)
        store.setGenerate(senderHex, false)
        repository.sendChatMessage(text = text, localChatRoom = marmotLocal, replyToEventId = null, replyToMessageId = null, linkPreview = null)

        val marmotQueuedUnprocessed = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex)
        assertEquals(2, marmotQueuedUnprocessed.size)
        marmotQueuedUnprocessed.forEach { inner ->
            assertFalse(inner.tags.any { it.firstOrNull() == LinkPreviews.TAG })
            marmotRepo.encryptAndSendMarmotInnerEvent(inner, NostrSignerSync(senderKeys))
        }
        val marmotQueuedMsgs = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoom).filter { it.chatMessage.isUserMessage }
        assertEquals(2, marmotQueuedMsgs.size)
        assertEquals(2, marmotQueuedMsgs.mapNotNull { it.chatMessage.marmotGroupEventId }.distinct().size)

        // 4. Marmot terminal: preview -> encrypt+send -> opt-out -> plain at same second S+30.
        store.setGenerate(senderHex, true)
        repository.sendClockEpochSecondsForTest = { baseSecond + 30 }
        repository.sendChatMessage(text = text, localChatRoom = marmotLocal, replyToEventId = null, replyToMessageId = null, linkPreview = preview)
        val marmotTermFirst = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()
        marmotRepo.encryptAndSendMarmotInnerEvent(marmotTermFirst, NostrSignerSync(senderKeys))
        val originalGroupEventId = assertNotNull(db.marmotInnerEventDao().getById(marmotTermFirst.id)?.marmotGroupEventId)
        store.setGenerate(senderHex, false)
        repository.sendChatMessage(text = text, localChatRoom = marmotLocal, replyToEventId = null, replyToMessageId = null, linkPreview = null)

        val marmotTermMsgs = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoom).filter { it.chatMessage.isUserMessage }
        assertEquals(4, marmotTermMsgs.size)
        assertEquals(originalGroupEventId, db.marmotInnerEventDao().getById(marmotTermFirst.id)?.marmotGroupEventId, "terminal Marmot groupEventId must NOT be cleared")
        val marmotTermSecond = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()
        assertNull(marmotTermSecond.marmotGroupEventId)
        assertFalse(marmotTermSecond.tags.any { it.firstOrNull() == LinkPreviews.TAG })
    }

    @Test
    fun revokedLinkPreviewBroadcastTombstoneBlocksNegentropyRescheduleAndSendAfterReenable() = runBlocking {
        val store = LinkPreviewSettingsStore(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val marmotRepo = DatabaseMarmotRepository(database = db, scope = scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
            val nostrRepo = DatabaseNostrRepository(database = db, scope = scope)

            val senderKeys = KeyPair()
            val senderHex = senderKeys.pubKey.toHexKey()
            val peerHex = KeyPair().pubKey.toHexKey()
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")
            store.setGenerate(senderHex, true)

            val preview = LinkPreviews.LinkPreview(
                url = "https://example.com/tombstone",
                title = "Tombstone Example",
                description = "Should stay revoked after re-enable",
            )

            // 1. NIP-17: seal preview-bearing message with an unfinished BroadcastNostrEventRequest.
            val dmRoomId = "8a".repeat(32)
            db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
            db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = "wss://relay.example")))
            val dmLocal = db.chatRoomDao().findChatRoomById(dmRoomId)!!
            repository.sendChatMessage(
                text = "See https://example.com/tombstone",
                localChatRoom = dmLocal,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val dmPayload = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex).single()
            assertTrue(repository.sealGiftWrapPayload(dmPayload, NostrSignerInternal(senderKeys)))
            val dmWrapId = db.giftWrapPayloadDao().getWrapNostrEventIdsByPayloadIds(listOf(dmPayload.id)).single()

            // 2. Marmot: encrypt preview-bearing message with an unfinished BroadcastNostrEventRequest.
            val standIn = MarmotStandIn()
            val marmotRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("tombstone-marmot"))
            val marmotLocal = db.chatRoomDao().findChatRoomById(marmotRoomId)!!
            repository.sendChatMessage(
                text = "See https://example.com/tombstone",
                localChatRoom = marmotLocal,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = preview,
            )
            val marmotInner = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex).single()
            marmotRepo.encryptAndSendMarmotInnerEvent(marmotInner, NostrSignerSync(senderKeys))
            val marmotEventId = assertNotNull(db.marmotInnerEventDao().getById(marmotInner.id)?.marmotGroupEventId)

            // Opt out: unfinished requests are deleted AND durable revocation tombstones are persisted.
            store.setGenerate(senderHex, false)
            assertTrue(db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().isEmpty())
            assertTrue(store.isBroadcastEventRevoked(dmWrapId))
            assertTrue(store.isBroadcastEventRevoked(marmotEventId))

            // Re-enable previews: Negentropy reconciliation must NOT resurrect requests for revoked events.
            store.setGenerate(senderHex, true)
            nostrRepo.rescheduleBroadcastNostrEventRequests(
                listOf(
                    BroadcastNostrEventRequest(nostrEventId = dmWrapId, relayURL = "wss://relay.example"),
                    BroadcastNostrEventRequest(nostrEventId = marmotEventId, relayURL = "wss://relay.example"),
                )
            )
            assertTrue(
                db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().isEmpty(),
                "revoked preview events must never be rescheduled after re-enabling previews",
            )

            // Even if a fresh PROCESSING request row were manually inserted, both publish fences fail closed.
            listOf(dmWrapId, marmotEventId).forEach { revokedId ->
                val reqId = db.broadcastNostrEventRequestDao().upsert(
                    BroadcastNostrEventRequest(
                        nostrEventId = revokedId,
                        relayURL = "wss://relay.example",
                        status = BroadcastStatus.PROCESSING,
                    )
                )
                assertFalse(nostrRepo.registerLinkPreviewPublish(revokedId, Job(), requestId = reqId))
                assertIs<LinkPreviewRevokedException>(
                    runCatching {
                        nostrRepo.guardLinkPreviewSocketSend(revokedId, requestId = reqId) {
                            error("must never send revoked preview event $revokedId")
                        }
                    }.exceptionOrNull()
                )
            }
        } finally {
            scope.cancelAndJoin()
        }
    }

    @Test
    fun optOutTransitivelyRekeysQueuedRepliesThreadRepliesReactionsAndRetractions() = runBlocking {
        val store = LinkPreviewSettingsStore(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val marmotRepo = DatabaseMarmotRepository(database = db, scope = scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

            val senderKeys = KeyPair()
            val senderHex = senderKeys.pubKey.toHexKey()
            val senderLower = senderHex.lowercase()
            val peerHex = KeyPair().pubKey.toHexKey()
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")
            store.setGenerate(senderHex, true)

        val previewA = LinkPreviews.LinkPreview(
            url = "https://example.com/root",
            title = "Root Preview",
        )
        val previewB = LinkPreviews.LinkPreview(
            url = "https://example.com/reply",
            title = "Reply Preview",
        )

        // --- Part A: NIP-17 queued chain (A[preview] <- B[preview, replyTo=A] <- C[replyTo=B], plus Reaction R -> A and Retraction D -> R) ---
        val dmRoomId = "8b".repeat(32)
        db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
        db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = "wss://relay.example")))
        val dmLocal = db.chatRoomDao().findChatRoomById(dmRoomId)!!

        val baseSec = 1_800_100_000L
        repository.sendClockEpochSecondsForTest = { baseSec }
        repository.sendChatMessage("Root https://example.com/root", dmLocal, replyToEventId = null, replyToMessageId = null, linkPreview = previewA)
        val dmMsgA = db.chatMessageDao().getChatMessagesByChatRoomId(dmRoomId).single().chatMessage
        val dmIdA = assertNotNull(dmMsgA.giftWrapPayloadId)

        repository.sendClockEpochSecondsForTest = { baseSec + 1 }
        repository.sendChatMessage("Reply B https://example.com/reply", dmLocal, replyToEventId = dmIdA, replyToMessageId = dmMsgA.id, linkPreview = previewB)
        val dmMsgB = db.chatMessageDao().getChatMessagesByChatRoomId(dmRoomId).single { it.chatMessage.id != dmMsgA.id }.chatMessage
        val dmIdB = assertNotNull(dmMsgB.giftWrapPayloadId)

        repository.sendClockEpochSecondsForTest = { baseSec + 2 }
        repository.sendChatMessage("Nested reply C", dmLocal, replyToEventId = dmIdB, replyToMessageId = dmMsgB.id, linkPreview = null)
        val dmMsgC = db.chatMessageDao().getChatMessagesByChatRoomId(dmRoomId).single { it.chatMessage.id != dmMsgA.id && it.chatMessage.id != dmMsgB.id }.chatMessage
        val dmIdC = assertNotNull(dmMsgC.giftWrapPayloadId)

        val dmReactionTags = arrayOf(arrayOf("e", dmIdA.lowercase()), arrayOf("p", senderLower), arrayOf("k", "14"))
        val dmReactionId = EventHasher.hashId(senderHex, baseSec + 3, 7, dmReactionTags, "👍")
        db.giftWrapPayloadDao().insert(
            GiftWrapPayload(
                id = dmReactionId,
                kind = 7,
                tags = dmReactionTags,
                createdAt = Instant.fromEpochSeconds(baseSec + 3),
                content = "👍",
                chatRoomId = dmRoomId,
                publicKey = senderHex,
            )
        )
        db.chatReactionDao().upsert(
            mobi.giza.compose.database.model.ChatReaction(
                eventId = dmReactionId.lowercase(),
                chatRoomId = dmRoomId,
                targetEventId = dmIdA.lowercase(),
                reactorPublicKey = senderLower,
                emoji = "👍",
                createdAt = Instant.fromEpochSeconds(baseSec + 3),
            )
        )
        val dmRetractTags = arrayOf(arrayOf("e", dmReactionId.lowercase()), arrayOf("k", "7"))
        val dmRetractId = EventHasher.hashId(senderHex, baseSec + 4, 5, dmRetractTags, "")
        db.giftWrapPayloadDao().insert(
            GiftWrapPayload(
                id = dmRetractId,
                kind = 5,
                tags = dmRetractTags,
                createdAt = Instant.fromEpochSeconds(baseSec + 4),
                content = "",
                chatRoomId = dmRoomId,
                publicKey = senderHex,
            )
        )

        // --- Part B: Marmot queued chain (MA[preview] <- MB[preview, root=MA, reply=MA] <- MC[root=MA, reply=MB], plus Reaction MR -> MA and Retraction MD -> MR) ---
        val standIn = MarmotStandIn()
        val marmotRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("rekey-cascade-marmot"))
        val marmotLocal = db.chatRoomDao().findChatRoomById(marmotRoomId)!!

        repository.sendClockEpochSecondsForTest = { baseSec + 10 }
        repository.sendChatMessage("Marmot Root https://example.com/root", marmotLocal, messageType = ChatEvent.KIND, directMessageRecipientPublicKey = null, threadRootEventId = null, replyToEventId = null, replyToMessageId = null, linkPreview = previewA)
        val mMsgA = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).single { it.chatMessage.isUserMessage }.chatMessage
        val mIdA = assertNotNull(mMsgA.marmotInnerEventId)

        repository.sendClockEpochSecondsForTest = { baseSec + 11 }
        repository.sendChatMessage("Marmot Reply B https://example.com/reply", marmotLocal, messageType = ChatEvent.KIND, directMessageRecipientPublicKey = null, threadRootEventId = mIdA, replyToEventId = mIdA, replyToMessageId = mMsgA.id, linkPreview = previewB)
        val mMsgB = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).single { it.chatMessage.isUserMessage && it.chatMessage.id != mMsgA.id }.chatMessage
        val mIdB = assertNotNull(mMsgB.marmotInnerEventId)

        repository.sendClockEpochSecondsForTest = { baseSec + 12 }
        repository.sendChatMessage("Marmot Reply C", marmotLocal, messageType = ChatEvent.KIND, directMessageRecipientPublicKey = null, threadRootEventId = mIdA, replyToEventId = mIdB, replyToMessageId = mMsgB.id, linkPreview = null)
        val mMsgC = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).single { it.chatMessage.isUserMessage && it.chatMessage.id != mMsgA.id && it.chatMessage.id != mMsgB.id }.chatMessage
        val mIdC = assertNotNull(mMsgC.marmotInnerEventId)

        val mReactionTags = arrayOf(arrayOf("e", mIdA.lowercase()), arrayOf("k", "9"))
        val mReactionId = EventHasher.hashId(senderHex, baseSec + 13, 7, mReactionTags, "❤️")
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = mReactionId,
                chatRoomId = marmotRoomId,
                publicKey = senderHex,
                kind = 7,
                tags = mReactionTags,
                content = "❤️",
                createdAt = Instant.fromEpochSeconds(baseSec + 13),
            )
        )
        db.chatReactionDao().upsert(
            mobi.giza.compose.database.model.ChatReaction(
                eventId = mReactionId.lowercase(),
                chatRoomId = marmotRoomId,
                targetEventId = mIdA.lowercase(),
                reactorPublicKey = senderLower,
                emoji = "❤️",
                createdAt = Instant.fromEpochSeconds(baseSec + 13),
            )
        )
        val mRetractTags = arrayOf(arrayOf("e", mReactionId.lowercase()), arrayOf("k", "7"))
        val mRetractId = EventHasher.hashId(senderHex, baseSec + 14, 5, mRetractTags, "")
        db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = mRetractId,
                chatRoomId = marmotRoomId,
                publicKey = senderHex,
                kind = 5,
                tags = mRetractTags,
                content = "",
                createdAt = Instant.fromEpochSeconds(baseSec + 14),
            )
        )

        // Opt out: strips A/B and MA/MB and transitively rekeys all queued dependents + local refs.
        store.setGenerate(senderHex, false)

        // Verify NIP-17 final IDs & references.
        val newDmIdA = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_NIP17, senderHex, dmIdA))
        val newDmIdB = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_NIP17, senderHex, dmIdB))
        val newDmIdC = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_NIP17, senderHex, dmIdC))
        val newDmReactionId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_NIP17, senderHex, dmReactionId))
        val newDmRetractId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_NIP17, senderHex, dmRetractId))

        val unsealed = db.giftWrapPayloadDao().getUnsealedByPublicKey(senderHex)
        assertEquals(5, unsealed.size)
        assertTrue(unsealed.none { LinkPreviewSettingsStore.hasPreviewTag(it.tags) }, "all queued NIP-17 previews must be stripped")
        assertNull(db.giftWrapPayloadDao().getById(dmIdA))
        assertNull(db.giftWrapPayloadDao().getById(dmIdB))
        assertNull(db.giftWrapPayloadDao().getById(dmIdC))
        assertNull(db.giftWrapPayloadDao().getById(dmReactionId))
        assertNull(db.giftWrapPayloadDao().getById(dmRetractId))

        val dmPayloadB = assertNotNull(db.giftWrapPayloadDao().getById(newDmIdB))
        assertTrue(dmPayloadB.tags.any { it.size >= 2 && it[0] == "e" && it[1] == newDmIdA.lowercase() })
        val dmPayloadC = assertNotNull(db.giftWrapPayloadDao().getById(newDmIdC))
        assertTrue(dmPayloadC.tags.any { it.size >= 2 && it[0] == "e" && it[1] == newDmIdB.lowercase() })
        val dmPayloadR = assertNotNull(db.giftWrapPayloadDao().getById(newDmReactionId))
        assertTrue(dmPayloadR.tags.any { it.size >= 2 && it[0] == "e" && it[1] == newDmIdA.lowercase() })
        val dmPayloadD = assertNotNull(db.giftWrapPayloadDao().getById(newDmRetractId))
        assertTrue(dmPayloadD.tags.any { it.size >= 2 && it[0] == "e" && it[1] == newDmReactionId.lowercase() })

        val dmRowsById = db.chatMessageDao().getChatMessagesByChatRoomId(dmRoomId).associateBy { it.chatMessage.id }
        assertEquals(newDmIdA, dmRowsById[dmMsgA.id]?.chatMessage?.giftWrapPayloadId)
        assertEquals(newDmIdB, dmRowsById[dmMsgB.id]?.chatMessage?.giftWrapPayloadId)
        assertEquals(newDmIdA.lowercase(), dmRowsById[dmMsgB.id]?.chatMessage?.replyToEventId)
        assertEquals(newDmIdC, dmRowsById[dmMsgC.id]?.chatMessage?.giftWrapPayloadId)
        assertEquals(newDmIdB.lowercase(), dmRowsById[dmMsgC.id]?.chatMessage?.replyToEventId)

        val dmReactionRow = db.chatReactionDao().getByChatRoomId(dmRoomId).single()
        assertEquals(newDmReactionId.lowercase(), dmReactionRow.eventId)
        assertEquals(newDmIdA.lowercase(), dmReactionRow.targetEventId)

        // Verify Marmot final IDs & references.
        val newMIdA = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mIdA))
        val newMIdB = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mIdB))
        val newMIdC = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mIdC))
        val newMReactionId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mReactionId))
        val newMRetractId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mRetractId))

        val unprocessed = db.marmotInnerEventDao().getUnprocessedByPublicKey(senderHex)
        assertEquals(5, unprocessed.size)
        assertTrue(unprocessed.none { LinkPreviewSettingsStore.hasPreviewTag(it.tags) }, "all queued Marmot previews must be stripped")
        assertNull(db.marmotInnerEventDao().getById(mIdA))
        assertNull(db.marmotInnerEventDao().getById(mIdB))
        assertNull(db.marmotInnerEventDao().getById(mIdC))
        assertNull(db.marmotInnerEventDao().getById(mReactionId))
        assertNull(db.marmotInnerEventDao().getById(mRetractId))

        val mInnerB = assertNotNull(db.marmotInnerEventDao().getById(newMIdB))
        assertTrue(mInnerB.tags.any { it.size >= 4 && it[0] == "e" && it[1] == newMIdA.lowercase() && it[3] == "root" })
        assertTrue(mInnerB.tags.any { it.size >= 4 && it[0] == "e" && it[1] == newMIdA.lowercase() && it[3] == "reply" })
        val mInnerC = assertNotNull(db.marmotInnerEventDao().getById(newMIdC))
        assertTrue(mInnerC.tags.any { it.size >= 4 && it[0] == "e" && it[1] == newMIdA.lowercase() && it[3] == "root" })
        assertTrue(mInnerC.tags.any { it.size >= 4 && it[0] == "e" && it[1] == newMIdB.lowercase() && it[3] == "reply" })
        val mInnerR = assertNotNull(db.marmotInnerEventDao().getById(newMReactionId))
        assertTrue(mInnerR.tags.any { it.size >= 2 && it[0] == "e" && it[1] == newMIdA.lowercase() })
        val mInnerD = assertNotNull(db.marmotInnerEventDao().getById(newMRetractId))
        assertTrue(mInnerD.tags.any { it.size >= 2 && it[0] == "e" && it[1] == newMReactionId.lowercase() })

        val mRowsById = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).associateBy { it.chatMessage.id }
        assertEquals(newMIdA, mRowsById[mMsgA.id]?.chatMessage?.marmotInnerEventId)
        assertEquals(newMIdB, mRowsById[mMsgB.id]?.chatMessage?.marmotInnerEventId)
        assertEquals(newMIdA.lowercase(), mRowsById[mMsgB.id]?.chatMessage?.threadRootEventId)
        assertEquals(newMIdA.lowercase(), mRowsById[mMsgB.id]?.chatMessage?.replyToEventId)
        assertEquals(newMIdC, mRowsById[mMsgC.id]?.chatMessage?.marmotInnerEventId)
        assertEquals(newMIdA.lowercase(), mRowsById[mMsgC.id]?.chatMessage?.threadRootEventId)
        assertEquals(newMIdB.lowercase(), mRowsById[mMsgC.id]?.chatMessage?.replyToEventId)

        val mReactionRow = db.chatReactionDao().getByChatRoomId(marmotRoomId).single()
        assertEquals(newMReactionId.lowercase(), mReactionRow.eventId)
        assertEquals(newMIdA.lowercase(), mReactionRow.targetEventId)
        } finally {
            scope.cancelAndJoin()
        }
    }

    @Test
    fun optOutRekeysQueuedRootAndDependentChatAttachments() = runBlocking {
        val store = LinkPreviewSettingsStore(db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val marmotRepo = DatabaseMarmotRepository(database = db, scope = scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

            val senderKeys = KeyPair()
            val senderHex = senderKeys.pubKey.toHexKey()
            val peerHex = KeyPair().pubKey.toHexKey()
            MarmotStandIn.seedProfile(db, senderHex, "sender")
            MarmotStandIn.seedProfile(db, peerHex, "peer")
            store.setGenerate(senderHex, true)

            val previewA = LinkPreviews.LinkPreview(
                url = "https://example.com/root-file",
                title = "Root File Preview",
            )
            val baseSec = 1_800_200_000L

            // 1. NIP-17 queued root with link preview + queued kind-15 attachment reply.
            val dmRoomId = "9c".repeat(32)
            db.chatRoomDao().upsert(ChatRoom(id = dmRoomId, userPublicKey = senderHex, subject = null, description = null, mlsGroupState = null))
            db.participantDao().upsert(listOf(Participant(participantPublicKey = peerHex, chatRoomId = dmRoomId, relayHint = "wss://relay.example")))
            val dmLocal = db.chatRoomDao().findChatRoomById(dmRoomId)!!

            repository.sendClockEpochSecondsForTest = { baseSec }
            repository.sendChatMessage("Root https://example.com/root-file", dmLocal, replyToEventId = null, replyToMessageId = null, linkPreview = previewA)
            val dmRootMsg = db.chatMessageDao().getChatMessagesByChatRoomId(dmRoomId).single().chatMessage
            val dmRootId = assertNotNull(dmRootMsg.giftWrapPayloadId)

            val nip17Bytes = Random(11).nextBytes(256)
            val nip17Enc = AttachmentCrypto.encryptForNip17(nip17Bytes, "image/jpeg", "dm-reply.jpg")
            val nip17Torrent = Torrents.build(nip17Enc.ciphertext, nip17Enc.ciphertextSha256)
            val nip17Template = ChatMessageEncryptedFileHeaderEvent.build(
                to = emptyList(),
                url = nip17Torrent.magnetUri,
                cipher = nip17Enc.nip17Cipher!!,
                mimeType = "image/jpeg",
                hash = nip17Enc.ciphertextSha256.toHexKey(),
                originalHash = nip17Enc.plaintextSha256.toHexKey(),
                magnetUri = nip17Torrent.magnetUri,
                torrentInfoHash = nip17Torrent.infoHashHex,
            )
            repository.sendClockEpochSecondsForTest = { baseSec + 1 }
            val dmFileReplyId = repository.sendAttachmentMessage(
                text = nip17Torrent.magnetUri,
                localChatRoom = dmLocal,
                messageType = ChatMessageEncryptedFileHeaderEvent.KIND,
                extraTags = nip17Template.tags,
                attachments = listOf(
                    ChatAttachment(
                        messageEventId = "",
                        position = 0,
                        chatRoomId = dmRoomId,
                        isOwn = true,
                        scheme = ChatAttachment.Scheme.NIP17_AES_GCM,
                        mediaType = "image/jpeg",
                        filename = "dm-reply.jpg",
                        plaintextSha256 = nip17Enc.plaintextSha256.toHexKey(),
                        ciphertextSha256 = nip17Enc.ciphertextSha256.toHexKey(),
                        nonceHex = nip17Enc.nonce.toHexKey(),
                        infoHash = nip17Torrent.infoHashHex,
                        state = ChatAttachment.State.AVAILABLE,
                    ),
                ),
                replyToEventId = dmRootId,
                replyToMessageId = dmRootMsg.id,
            )
            assertEquals(1, db.chatAttachmentDao().getByMessage(dmFileReplyId.lowercase()).size)

            // 2. Marmot queued root carrying both preview + ChatAttachment, plus a queued Marmot attachment reply.
            val standIn = MarmotStandIn()
            val marmotRoomId = standIn.inviteApp(db, marmotRepo, senderKeys, standIn.createGroup("rekey-attachment-marmot"))
            val marmotLocal = db.chatRoomDao().findChatRoomById(marmotRoomId)!!

            repository.sendClockEpochSecondsForTest = { baseSec + 10 }
            repository.sendChatMessage(
                "Marmot root https://example.com/root-file",
                marmotLocal,
                messageType = ChatEvent.KIND,
                directMessageRecipientPublicKey = null,
                threadRootEventId = null,
                replyToEventId = null,
                replyToMessageId = null,
                linkPreview = previewA,
            )
            val mRootMsg = db.chatMessageDao().getChatMessagesByChatRoomId(marmotRoomId).single { it.chatMessage.isUserMessage }.chatMessage
            val mRootId = assertNotNull(mRootMsg.marmotInnerEventId)
            val rootEnc = AttachmentCrypto.encryptForGroup(Random(12).nextBytes(256), ByteArray(32) { 1 }, "image/jpeg", "root.jpg")
            db.chatAttachmentDao().upsert(
                ChatAttachment(
                    messageEventId = mRootId.lowercase(),
                    position = 0,
                    chatRoomId = marmotRoomId,
                    isOwn = true,
                    scheme = ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2,
                    mediaType = "image/jpeg",
                    filename = "root.jpg",
                    plaintextSha256 = rootEnc.plaintextSha256.toHexKey(),
                    ciphertextSha256 = rootEnc.ciphertextSha256.toHexKey(),
                    nonceHex = rootEnc.nonce.toHexKey(),
                    epoch = 1L,
                    infoHash = "c".repeat(40),
                    state = ChatAttachment.State.AVAILABLE,
                ),
            )

            val replyEnc = AttachmentCrypto.encryptForGroup(Random(13).nextBytes(256), ByteArray(32) { 2 }, "image/jpeg", "reply.jpg")
            val replyImeta = replyEnc.imetaTag(MediaLocators.forSending(ByteArray(20) { 0x0d }, null))
            repository.sendClockEpochSecondsForTest = { baseSec + 11 }
            val mReplyId = repository.sendAttachmentMessage(
                text = "Attachment reply",
                localChatRoom = marmotLocal,
                messageType = ChatEvent.KIND,
                extraTags = arrayOf(replyImeta),
                attachments = listOf(
                    ChatAttachment(
                        messageEventId = "",
                        position = 0,
                        chatRoomId = marmotRoomId,
                        isOwn = true,
                        scheme = ChatAttachment.Scheme.ENCRYPTED_MEDIA_V2,
                        mediaType = "image/jpeg",
                        filename = "reply.jpg",
                        plaintextSha256 = replyEnc.plaintextSha256.toHexKey(),
                        ciphertextSha256 = replyEnc.ciphertextSha256.toHexKey(),
                        nonceHex = replyEnc.nonce.toHexKey(),
                        epoch = 1L,
                        infoHash = "d".repeat(40),
                        state = ChatAttachment.State.AVAILABLE,
                    ),
                ),
                replyToEventId = mRootId,
                replyToMessageId = mRootMsg.id,
                threadRootEventId = mRootId,
            )

            // Opt out: strips roots and transitively rekeys queued replies and their ChatAttachment rows.
            store.setGenerate(senderHex, false)

            val newDmFileReplyId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_NIP17, senderHex, dmFileReplyId))
            assertNotEquals(dmFileReplyId, newDmFileReplyId)
            assertTrue(db.chatAttachmentDao().getByMessage(dmFileReplyId.lowercase()).isEmpty())
            val rekeyedDmAttachment = db.chatAttachmentDao().getByMessage(newDmFileReplyId.lowercase()).single()
            assertEquals("dm-reply.jpg", rekeyedDmAttachment.filename)
            assertEquals(1, db.chatAttachmentDao().getByChatRoomId(dmRoomId).size)

            val newMRootId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mRootId))
            val newMReplyId = assertNotNull(store.lookupStrippedReplacementIdInTx(LinkPreviewSettingsStore.SCOPE_MARMOT, senderHex, mReplyId))
            assertNotEquals(mRootId, newMRootId)
            assertNotEquals(mReplyId, newMReplyId)
            assertTrue(db.chatAttachmentDao().getByMessage(mRootId.lowercase()).isEmpty())
            assertTrue(db.chatAttachmentDao().getByMessage(mReplyId.lowercase()).isEmpty())
            assertEquals("root.jpg", db.chatAttachmentDao().getByMessage(newMRootId.lowercase()).single().filename)
            assertEquals("reply.jpg", db.chatAttachmentDao().getByMessage(newMReplyId.lowercase()).single().filename)
            assertEquals(2, db.chatAttachmentDao().getByChatRoomId(marmotRoomId).size)
        } finally {
            scope.cancelAndJoin()
        }
    }
}
