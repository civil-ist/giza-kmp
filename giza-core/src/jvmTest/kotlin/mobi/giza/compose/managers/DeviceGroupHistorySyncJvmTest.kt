package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingest
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.accountSync.HistoryAttachmentKey
import com.vitorpamplona.marmot.features.accountSync.HistoryBundles
import com.vitorpamplona.marmot.features.accountSync.HistoryDelivery
import com.vitorpamplona.marmot.features.accountSync.HistoryEvent
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupManager
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.protocolCore.GroupLifecycleState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip09Deletions.DeletionRequestEvent
import com.vitorpamplona.quartz.nip25Reactions.ReactionEvent
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.LinkPreviewSettingsStore
import mobi.giza.compose.nostr.LinkPreviews
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.media.AttachmentCrypto
import mobi.giza.compose.nostr.media.AttachmentFetcher
import mobi.giza.compose.nostr.media.AttachmentKeys
import mobi.giza.compose.nostr.media.AttachmentSweeper
import mobi.giza.compose.nostr.media.FetchContext
import mobi.giza.compose.nostr.media.MediaLocators
import mobi.giza.compose.nostr.media.TorrentSeeder
import mobi.giza.compose.nostr.media.Torrents
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.OwnCommitEvent
import mobi.giza.compose.nostr.frost.ShareRefreshEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.notifications.NotificationDispatcher
import mobi.giza.compose.notifications.NotificationStrings
import mobi.giza.compose.notifications.PlatformNotifier
import mobi.giza.compose.notifications.RoomNotification
import fr.acinq.phoenix.security.JvmKeyStore
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupHistorySyncJvmTest {
    private val openDatabases = mutableListOf<GizaDatabase>()
    private val openEngines = mutableListOf<MarmotEngine>()
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        runBlocking {
            openEngines.forEach { engine -> try { engine.awaitDrained() } catch (_: Throwable) {} }
        }
        openEngines.clear()
        openDatabases.forEach { db -> try { db.close() } catch (_: Throwable) {} }
        openDatabases.clear()
        JvmKeyStore.lock()
        tempDirs.forEach { dir -> try { dir.deleteRecursively() } catch (_: Throwable) {} }
        tempDirs.clear()
    }

    private fun openFileDb(appDir: File): GizaDatabase {
        appDir.mkdirs()
        JvmKeyStore.unlock("phase3b-history-test".toCharArray(), appDir)
        val dbFile = File(appDir, "aux.db")
        return getRoomDatabase(
            builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath),
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(appDir.absolutePath.toPath()),
        ).also { openDatabases += it }
    }

    private fun openMemoryDb(): GizaDatabase =
        getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { openDatabases += it }

    private inner class HistoryDevice(
        val keys: KeyPair,
        var now: Long = TimeUtils.now(),
        val db: GizaDatabase = openMemoryDb(),
        bindDbEngine: Boolean = false,
    ) {
        val owner = keys.pubKey.toHexKey()
        var allowAck = true
        val acked = java.util.concurrent.CopyOnWriteArrayList<Event>()
        val attempts = java.util.concurrent.CopyOnWriteArrayList<Event>()
        lateinit var manager: MarmotManager
            private set
        private var isEngineActive: () -> Boolean = { true }
        val stores = DeviceGroupStores(db, owner) { isEngineActive() }
        val messageStore = GizaHistoryMessageStore(db, owner, stores) { now }
        val engine: MarmotEngine = if (bindDbEngine) {
            db.prepareMarmotEngineForIdentity(deviceGroupOwner = owner, identityToken = owner) { database ->
                MarmotEngine(
                    database = database,
                    deviceStores = stores,
                    managerFactory = { store, obligations ->
                        MarmotManager(
                            signer = NostrSignerInternal(keys),
                            store = store,
                            messageStore = messageStore,
                            keyPackageStore = stores.keyPackageRotation,
                            publisher = MarmotPublisher { event, _ ->
                                attempts += event
                                if (!allowAck) {
                                    false
                                } else {
                                    acked += event
                                    true
                                }
                            },
                            publishObligationStore = obligations,
                            deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                        ).also { manager = it }
                    },
                ).also { created ->
                    created.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
                    isEngineActive = { created.isActive }
                    openEngines += created
                }
            }
            db.marmotEngine
        } else {
            MarmotEngine(
                database = db,
                deviceStores = stores,
                managerFactory = { store, obligations ->
                    MarmotManager(
                        signer = NostrSignerInternal(keys),
                        store = store,
                        messageStore = messageStore,
                        keyPackageStore = stores.keyPackageRotation,
                        publisher = MarmotPublisher { event, _ ->
                            attempts += event
                            if (!allowAck) {
                                false
                            } else {
                                acked += event
                                true
                            }
                        },
                        publishObligationStore = obligations,
                        deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                    ).also { manager = it }
                },
            ).also { created ->
                created.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
                isEngineActive = { created.isActive }
                openEngines += created
            }
        }
        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores) { now }
        val groups get() = manager.deviceGroups!!

        suspend fun closeDb() {
            engine.awaitDrained()
            db.close()
        }
    }

    private fun buildRumor(
        pubKey: HexKey,
        kind: Int,
        content: String,
        createdAt: Long,
        tags: Array<Array<String>> = emptyArray(),
    ): Event {
        val normalizedPub = pubKey.lowercase()
        val id = EventHasher.hashId(normalizedPub, createdAt, kind, tags, content)
        return Event(
            id = id,
            pubKey = normalizedPub,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content,
            sig = "",
        )
    }

    private suspend fun ensureProfile(db: GizaDatabase, pubKey: HexKey) {
        val normalized = pubKey.lowercase()
        val profileEventId = normalized.take(32).padEnd(64, 'a')
        db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = normalized,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            ),
        )
        db.profileDao().upsert(
            Profile(publicKey = normalized, userName = "user", nostrEventId = profileEventId),
        )
    }

    private suspend fun recordPublishedKeyPackage(target: HistoryDevice, event: KeyPackageEvent) {
        ensureProfile(target.db, target.owner)
        target.db.nostrEventDao().upsert(
            NostrEvent(
                id = event.id,
                pubKey = event.pubKey,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                sig = event.sig,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
            ),
        )
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = target.owner,
                tlsEncodedMarmotKeyPackage = Base64.decode(event.content),
            ),
        )
    }

    private suspend fun linkDevices(existing: HistoryDevice, joining: HistoryDevice) {
        existing.engine.ensureRestored()
        joining.engine.ensureRestored()

        val sessionId = joining.router.startPairing()
        val kpEvent = joining.acked.filterIsInstance<KeyPackageEvent>().last()
        recordPublishedKeyPackage(existing, kpEvent)
        val requestWrap = joining.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(existing.router.onGiftWrap(requestWrap))
        val answerWrap = existing.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(joining.router.onGiftWrap(answerWrap))
        val revealWrap = joining.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(existing.router.onGiftWrap(revealWrap))
        assertTrue(existing.router.confirmExistingDevice(sessionId, "Phone"))
        val confirmExisting = existing.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(joining.router.onGiftWrap(confirmExisting))
        assertTrue(joining.router.confirmNewDevice())
        val confirmNew = joining.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(existing.router.onGiftWrap(confirmNew))

        val welcomeWrap = existing.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(joining.router.onGiftWrap(welcomeWrap))
        val firstCommit = joining.acked.filterIsInstance<GroupEvent>().last()
        assertTrue(existing.router.onGroupEvent(firstCommit))
        assertTrue(existing.router.refresh())
        assertTrue(joining.router.refresh())
        assertTrue(existing.router.state.value.isLinked)
        assertTrue(joining.router.state.value.isLinked)
    }

    private suspend fun createCurrentProfileRoom(
        device: HistoryDevice,
        nostrGroupId: HexKey,
        roomName: String = "Test Room",
    ) {
        ensureProfile(device.db, device.owner)
        val group = CurrentProfileGroupFactory.createGroup(
            signer = NostrSignerInternal(device.keys),
            nostrGroupId = nostrGroupId.hexToByteArray(),
            relays = listOf("wss://relay.invalid"),
            profile = GroupProfileV1(name = roomName, description = ""),
        )
        device.db.chatRoomDao().upsert(
            ChatRoom(
                id = nostrGroupId,
                userPublicKey = device.owner,
                subject = roomName,
                description = null,
                mlsGroupState = "",
            ),
        )
        device.manager.groupManager.adoptGroup(nostrGroupId, group)
        device.manager.inboundProcessor.trackGroup(nostrGroupId)
        device.groups.onChatAdmitted(nostrGroupId, founded = true)
    }

    private suspend fun seedWireMessage(
        device: HistoryDevice,
        chatRoomId: HexKey,
        event: Event,
        epoch: Long,
        messageType: String = ChatMessage.TYPE_MESSAGE,
        expiresAt: Instant? = null,
        deletedAt: Instant? = null,
        directMessageRecipient: HexKey? = null,
        includeOuterGroupEvent: Boolean = true,
    ) {
        val outerId = if (includeOuterGroupEvent) {
            EventHasher.hashId(device.owner, event.createdAt, GroupEvent.KIND, arrayOf(arrayOf("h", chatRoomId)), event.id)
        } else {
            null
        }
        if (outerId != null) {
            device.db.nostrEventDao().upsert(
                NostrEvent(
                    id = outerId,
                    pubKey = device.owner,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", chatRoomId)),
                    content = "enc",
                    sig = "0".repeat(128),
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                ),
            )
            device.db.marmotGroupEventDao().upsert(
                MarmotGroupEvent(
                    id = outerId,
                    userPublicKey = device.owner,
                    publicKey = device.owner,
                    encryptedContent = "enc",
                    chatRoomId = chatRoomId,
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                    expiresAt = expiresAt,
                    signature = "0".repeat(128),
                ),
            )
        }
        device.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = event.id,
                publicKey = event.pubKey,
                chatRoomId = chatRoomId,
                kind = event.kind,
                tags = event.tags,
                content = event.content,
                marmotGroupEventId = outerId,
                directMessageRecipientPublicKey = directMessageRecipient,
                createdAt = Instant.fromEpochSeconds(event.createdAt),
                deletedAt = deletedAt,
            ),
        )
        if (event.kind == ChatEvent.KIND && directMessageRecipient == null) {
            device.db.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = event.pubKey,
                    isUserMessage = event.pubKey.equals(device.owner, ignoreCase = true),
                    giftWrapPayloadId = null,
                    marmotGroupEventId = outerId,
                    marmotInnerEventId = event.id,
                    chatRoomId = chatRoomId,
                    content = event.content,
                    messageType = messageType,
                    expiresAt = expiresAt,
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                    deletedAt = deletedAt,
                ),
            )
        }
        if (includeOuterGroupEvent) {
            device.stores.recordHistoryEventMeta(
                nostrGroupId = chatRoomId,
                eventId = event.id,
                epoch = epoch,
                expiresAt = expiresAt?.epochSeconds,
            )
        }
    }

    private suspend fun sendDirectHistoryBundle(
        sender: HistoryDevice,
        recipient: HistoryDevice,
        chatMlsGroupId: HexKey,
        events: List<HistoryEvent>,
        blossomServers: List<String>? = null,
    ): GroupEvent {
        val deviceGroupId = requireNotNull(sender.groups.deviceGroupNostrId())
        val roster = requireNotNull(sender.groups.roster())
        val recipientSlot = recipient.groups.trust().ownSlot
        val senderSlot = sender.groups.trust().ownSlot
        val recipientEntry = requireNotNull(roster.device(recipientSlot))
        val suite = requireNotNull(sender.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
        val historyKey = requireNotNull(recipientEntry.historyKey).hexToByteArray()

        val sorted = events.sortedBy { it.position }
        val plaintext = HistoryBundles.encode(chatMlsGroupId, sorted.first().position, sorted.last().position, sorted).encodeToByteArray()
        val (key, ciphertext) = HistoryBundles.encrypt(plaintext)
        val sealed = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, chatMlsGroupId, key, HistoryDelivery.hash(ciphertext), suite)
        val content = if (blossomServers != null) {
            HistoryDelivery(senderSlot, recipientSlot, chatMlsGroupId, sealed, null, blossomServers).content()
        } else {
            HistoryDelivery(senderSlot, recipientSlot, chatMlsGroupId, sealed, ciphertext, null).content()
        }

        val rumor = buildRumor(
            pubKey = sender.owner,
            kind = HistoryDelivery.KIND,
            content = content,
            createdAt = sender.now,
        )
        val payload = MarmotAppEvent.fromEvent(rumor).encodeToPayload()
        return sender.manager.outboundProcessor.buildGroupEventFromBytes(deviceGroupId, payload).signedEvent
    }

    private suspend fun joinReceiverToChat(
        sender: HistoryDevice,
        receiver: HistoryDevice,
        chatNostrGroupId: HexKey,
    ) {
        ensureProfile(receiver.db, receiver.owner)
        val kpEvent = receiver.manager.generateKeyPackageEvent(
            relays = listOf(NormalizedRelayUrl("wss://relay.invalid")),
            slotName = "chat-${chatNostrGroupId.take(8)}",
        )
        val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
        val addResult = sender.manager.groupManager.addMember(
            nostrGroupId = chatNostrGroupId,
            keyPackageBytes = kpBytes,
        )
        val welcomeBytes = requireNotNull(addResult.welcomeBytes)
        val welcomeEvent = WelcomeEvent(
            id = EventHasher.hashId(
                sender.owner,
                sender.now,
                WelcomeEvent.KIND,
                arrayOf(arrayOf("e", kpEvent.id), arrayOf("relays", "wss://relay.invalid")),
                Base64.encode(welcomeBytes),
            ),
            pubKey = sender.owner,
            createdAt = sender.now,
            tags = arrayOf(arrayOf("e", kpEvent.id), arrayOf("relays", "wss://relay.invalid")),
            content = Base64.encode(welcomeBytes),
            sig = "",
        )
        receiver.db.chatRoomDao().upsert(
            ChatRoom(
                id = chatNostrGroupId,
                userPublicKey = receiver.owner,
                subject = "Test Room",
                description = null,
                mlsGroupState = "",
            ),
        )
        val joined = receiver.manager.ingestWelcome(welcomeEvent)
        assertTrue(joined is com.vitorpamplona.marmot.client.MarmotIngestResult.JoinedGroup, "Expected JoinedGroup, got $joined")
    }

    @Test
    fun endToEndEncryptedInlineHistoryPreservesOrderThreadsReactionsEditsAndIsIdempotent() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)

        val chatId = "1".repeat(64)
        createCurrentProfileRoom(a, chatId)
        joinReceiverToChat(a, b, chatId)

        val peerPub = peer.pubKey.toHexKey()
        val m1 = buildRumor(peerPub, ChatEvent.KIND, "First message", now - 90)
        val m2 = buildRumor(a.owner, ChatEvent.KIND, "Second message same sec A", now - 80)
        val m3 = buildRumor(
            peerPub,
            ChatEvent.KIND,
            "Threaded reply",
            now - 80,
            tags = arrayOf(
                arrayOf("e", m1.id, "", "root"),
                arrayOf("e", m2.id, "", "reply"),
                arrayOf("p", a.owner),
            ),
        )
        val editV1 = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "First message edited v1", now - 70, arrayOf(arrayOf("e", m1.id)))
        val editV2 = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "First message edited v2", now - 60, arrayOf(arrayOf("e", m1.id)))
        val editV3Retracted = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "Should be retracted", now - 50, arrayOf(arrayOf("e", m1.id)))
        val forgedEdit = buildRumor(a.owner, MarmotAppEvent.KIND_EDIT, "Spoofed edit by wrong author", now - 10, arrayOf(arrayOf("e", m1.id)))
        val reactKeep = buildRumor(a.owner, ReactionEvent.KIND, "👍", now - 45, arrayOf(arrayOf("e", m1.id)))
        val reactRetracted = buildRumor(peerPub, ReactionEvent.KIND, "🔥", now - 44, arrayOf(arrayOf("e", m1.id)))
        val retractByPeer = buildRumor(
            peerPub,
            DeletionRequestEvent.KIND,
            "",
            now - 40,
            arrayOf(arrayOf("e", reactRetracted.id), arrayOf("e", editV3Retracted.id), arrayOf("e", reactKeep.id)),
        )

        seedWireMessage(a, chatId, m1, epoch = 1L)
        seedWireMessage(a, chatId, m2, epoch = 1L)
        seedWireMessage(a, chatId, m3, epoch = 2L)
        seedWireMessage(a, chatId, editV1, epoch = 2L)
        seedWireMessage(a, chatId, editV2, epoch = 2L)
        seedWireMessage(a, chatId, editV3Retracted, epoch = 2L)
        seedWireMessage(a, chatId, forgedEdit, epoch = 2L)
        seedWireMessage(a, chatId, reactKeep, epoch = 2L)
        seedWireMessage(a, chatId, reactRetracted, epoch = 2L)
        seedWireMessage(a, chatId, retractByPeer, epoch = 2L)

        // Queue owed history on Device A via persisted work store (same state produced by addSiblingToChat).
        val existingWork = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(
            existingWork.copy(
                owed = existingWork.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, a.now),
            ),
        )
        // Cold-refresh Device A's engine work by constructing deliveries on a fresh router sync pass.
        val aDb = a.db
        val a2 = HistoryDevice(account, now = a.now, db = aDb)
        a2.engine.ensureRestored()
        a2.router.syncHistory()

        val deliveries = a2.acked.filterIsInstance<GroupEvent>()
        assertTrue(deliveries.isNotEmpty(), "Expected at least one encrypted HistoryDelivery kind:445")

        deliveries.forEach { ev -> assertTrue(b.router.onGroupEvent(ev)) }
        b.router.syncHistory()

        val imported = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage }
        assertEquals(3, imported.size, "Edits/reactions/deletions must never create duplicate ChatMessage rows")
        val byInnerId = imported.associateBy { it.marmotInnerEventId }
        assertEquals("First message edited v2", byInnerId[m1.id]?.content)
        assertEquals(Instant.fromEpochSeconds(now - 90), byInnerId[m1.id]?.createdAt)
        assertEquals(Instant.fromEpochSeconds(now - 60), byInnerId[m1.id]?.updatedAt)
        assertEquals(m1.id, byInnerId[m3.id]?.threadRootEventId)
        assertEquals(m2.id, byInnerId[m3.id]?.replyToEventId)
        assertTrue(byInnerId[m2.id]?.isUserMessage == true)
        assertTrue(byInnerId[m1.id]?.isUserMessage == false)
        assertTrue(imported.all { it.viewedAt != null }, "All imported history messages must be marked read")

        val reactions = b.db.chatReactionDao().getByChatRoomId(chatId)
        assertEquals(1, reactions.size, "Peer's own reaction retracted; peer cannot delete owner's reaction")
        assertEquals(reactKeep.id, reactions.single().eventId)
        assertEquals("👍", reactions.single().emoji)

        // Own imported messages must NEVER be queued for outbound re-broadcast by NotaryViewModel.
        val queuedOutbound = b.db.marmotInnerEventDao().observeUnprocessedMarmotInnerEvents(b.owner).first()
        assertTrue(queuedOutbound.isEmpty(), "Imported own messages must not be re-broadcast by NotaryViewModel")

        // Re-delivering the exact same bundle and calling syncHistory again must be 100% idempotent.
        deliveries.forEach { ev -> assertTrue(b.router.onGroupEvent(ev)) }
        b.router.syncHistory()
        assertEquals(3, b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).size)
        assertEquals(1, b.db.chatReactionDao().getByChatRoomId(chatId).size)
    }

    @Test
    fun importedHistoryIsMarkedReadBeforeStorePreservesLiveUnreadAndPostsZeroNotifications() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)

        val chatId = "2".repeat(64)
        createCurrentProfileRoom(a, chatId)
        joinReceiverToChat(a, b, chatId)

        // Arm notifications on Device B BEFORE live message arrives, then insert one live unread message.
        assertTrue(b.db.notificationDao().arm(b.owner, Instant.fromEpochSeconds(now - 100)))
        val liveRumor = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Fresh live unread message", now - 10)
        seedWireMessage(b, chatId, liveRumor, epoch = 1L)
        assertEquals(1, b.db.notificationDao().unreadCount(chatId))

        // Send recent (< 72h, inside NotificationPolicy.HORIZON) historical messages to Device B.
        val hist1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Recent history 1", now - 300)
        val hist2 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Recent history 2", now - 200)
        val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
        val deliveryEvent = sendDirectHistoryBundle(
            sender = a,
            recipient = b,
            chatMlsGroupId = chatMlsId,
            events = listOf(HistoryEvent(hist1, epoch = 0L), HistoryEvent(hist2, epoch = 0L)),
        )
        assertTrue(b.router.onGroupEvent(deliveryEvent))
        b.router.syncHistory()

        // Live unread count must still be exactly 1 (neither inflated by history nor wiped!).
        assertEquals(1, b.db.notificationDao().unreadCount(chatId))

        val posted = mutableListOf<RoomNotification>()
        val dispatcher = NotificationDispatcher(
            database = b.db,
            notifier = object : PlatformNotifier {
                override val supportsReliableWithdrawal: Boolean = true
                override fun canPost(): Boolean = true
                override fun post(notification: RoomNotification) { posted += notification }
                override fun cancel(key: String) = Unit
            },
            strings = { NotificationStrings("New message", "Note to self", "Someone", { "$it more" }) },
            appVisible = MutableStateFlow(false),
            visibleChatRoomId = MutableStateFlow(null),
            syncPending = { flowOf(false) },
            clock = { Instant.fromEpochSeconds(now) },
        )
        dispatcher.dispatchPending(b.owner)

        assertEquals(1, posted.size, "Only the live unread message may notify; imported history must stay silent")
        assertEquals(1, posted.single().lines.size)
        assertTrue(posted.single().lines.single().text.contains("Fresh live unread message"))
    }

    @Test
    fun senderColdRestartRetriesUnackedOutboundHistoryDeliveryByteIdentically() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-history-sender-restart").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()

        val chatId = "3".repeat(64)
        val m1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Survives sender cold restart", now - 50)
        val b = HistoryDevice(account, now = now)
        val firstFailedEventId: HexKey

        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId)
            joinReceiverToChat(a, b, chatId)
            seedWireMessage(a, chatId, m1, epoch = 1L)
            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            a.closeDb()
        }

        // Sender cold restart #1: relay refuses ACK -> PendingHistoryDelivery persisted in encrypted blob.
        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            a.allowAck = false
            a.engine.ensureRestored()
            a.router.syncHistory()
            val pending = a.stores.loadPendingHistoryDeliveries()
            assertEquals(1, pending.size, "Unacknowledged history delivery must persist for retry")
            firstFailedEventId = pending.single().eventId
            assertEquals(1, a.router.state.value.historyStatus.pendingOutboundDeliveryCount)
            a.closeDb()
        }

        // Sender cold restart #2: relay accepts ACK -> exact byte-identical event published and cleared.
        val publishedDelivery: GroupEvent
        run {
            val a = HistoryDevice(account, now = now + 5, db = openFileDb(dirA))
            a.allowAck = true
            a.engine.ensureRestored()
            a.router.tick()
            publishedDelivery = a.acked.filterIsInstance<GroupEvent>().single()
            assertEquals(firstFailedEventId, publishedDelivery.id)
            assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
            assertEquals(0, a.router.state.value.historyStatus.pendingOutboundDeliveryCount)
            a.closeDb()
        }

        assertTrue(b.router.onGroupEvent(publishedDelivery))
        b.router.syncHistory()
        val messages = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId)
        assertEquals(1, messages.size)
        assertEquals(m1.content, messages.single().chatMessage.content)
        assertNotNull(messages.single().chatMessage.viewedAt)
    }

    @Test
    fun receiverColdRestartResumesPreJoinKeptDeliveryAndBeforeImportFailure() = runBlocking<Unit> {
        val dirB = Files.createTempDirectory("giza-history-receiver-restart").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()

        val chatId = "c".repeat(64)
        val m1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Survives receiver pre-join and hook failure restarts", now - 50)
        val a = HistoryDevice(account, now = now)
        val publishedDelivery: GroupEvent

        run {
            val b = HistoryDevice(account, now = now, db = openFileDb(dirB))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId)
            val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
            publishedDelivery = sendDirectHistoryBundle(
                sender = a,
                recipient = b,
                chatMlsGroupId = chatMlsId,
                events = listOf(HistoryEvent(m1, epoch = 1L)),
            )
            // Receiver gets delivery BEFORE joining the chat -> durably kept in encrypted workStore.
            assertTrue(b.router.onGroupEvent(publishedDelivery))
            assertEquals(1, b.router.state.value.historyStatus.keptDeliveryCount)
            assertTrue(b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).isEmpty())
            b.closeDb()
        }

        // Receiver cold restart #1: joins chat, then beforeHistoryImport throws once -> delivery stays kept.
        run {
            val b = HistoryDevice(account, now = now + 15, db = openFileDb(dirB))
            b.engine.ensureRestored()
            b.router.beforeHistoryImportHookForTest = { _, _ -> error("Simulated SQLite write failure") }
            joinReceiverToChat(a, b, chatId)
            b.router.syncHistory()
            assertEquals(1, b.router.state.value.historyStatus.keptDeliveryCount)
            assertTrue(b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).isEmpty())
            b.closeDb()
        }

        // Receiver cold restart #2: failure cleared -> syncHistory imports cleanly and clears kept delivery.
        run {
            val b = HistoryDevice(account, now = now + 20, db = openFileDb(dirB))
            b.engine.ensureRestored()
            b.router.syncHistory()
            val messages = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId)
            assertEquals(1, messages.size)
            assertEquals(m1.content, messages.single().chatMessage.content)
            assertNotNull(messages.single().chatMessage.viewedAt)
            assertEquals(0, b.router.state.value.historyStatus.keptDeliveryCount)
            b.closeDb()
        }
    }

    @Test
    fun exportAndHostileImportExcludeAllSecretsProtocolKindsSystemRowsDeletedAndExpired() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now)
        a.engine.ensureRestored()

        val chatId = "4".repeat(64)
        val otherRoomId = "5".repeat(64)
        createCurrentProfileRoom(a, chatId)
        createCurrentProfileRoom(a, otherRoomId, "Other Room")

        val peerPub = peer.pubKey.toHexKey()
        val validMsg = buildRumor(peerPub, ChatEvent.KIND, "Safe canonical chat message", now - 100)
        seedWireMessage(a, chatId, validMsg, epoch = 1L)

        // Seed EVERY forbidden protocol/secret/system/deleted/expired/draft category in Device A's room.
        val forbiddenEvents = listOf(
            buildRumor(peerPub, DkgRitualEvents.ALL.first(), "dkg-transcript-secret", now - 90),
            buildRumor(peerPub, FrostSigningEvents.ALL.first(), "frost-signing-proposal", now - 89),
            buildRumor(peerPub, ShareRefreshEvents.ALL.first(), "frost-share-refresh", now - 88),
            buildRumor(peerPub, ShareRepairEvents.ALL.first(), "frost-share-repair", now - 87),
            buildRumor(peerPub, StoredSecretEvents.DEAL, "stored-secret-deal-ciphertext", now - 86),
            buildRumor(peerPub, GroupEcdhEvents.ALL.first(), "group-ecdh-partial", now - 85),
            buildRumor(peerPub, OwnCommitEvent.KIND, "governance-commit", now - 84),
            buildRumor(peerPub, InboxKeyRitualEvents.ALL.first(), "inbox-dkg-round", now - 83),
            buildRumor(peerPub, MarmotAppEvent.KIND_SYSTEM, "Alice became an admin", now - 82),
            buildRumor(peerPub, GiftWrapEvent.KIND, "giftwrap-dm", now - 81),
            buildRumor(peerPub, MarmotDirectMessage.ENVELOPE_KIND, "dm-envelope", now - 80),
            buildRumor(peerPub, ChatEvent.KIND, "Approve command?", now - 79, arrayOf(arrayOf("giza-approval", "req-1"))),
        )
        forbiddenEvents.forEach { seedWireMessage(a, chatId, it, epoch = 1L) }

        val inGroupDm = buildRumor(a.owner, ChatEvent.KIND, "Private DM secret", now - 78)
        seedWireMessage(a, chatId, inGroupDm, epoch = 1L, directMessageRecipient = peerPub)

        val softDeleted = buildRumor(peerPub, ChatEvent.KIND, "Deleted message", now - 77)
        seedWireMessage(a, chatId, softDeleted, epoch = 1L, deletedAt = Instant.fromEpochSeconds(now - 5))

        val expired = buildRumor(peerPub, ChatEvent.KIND, "Expired message", now - 76, arrayOf(arrayOf("expiration", (now - 1).toString())))
        seedWireMessage(a, chatId, expired, epoch = 1L, expiresAt = Instant.fromEpochSeconds(now - 1))

        val unsentDraft = buildRumor(a.owner, ChatEvent.KIND, "Unsent local draft", now - 75)
        seedWireMessage(a, chatId, unsentDraft, epoch = 1L, includeOuterGroupEvent = false)

        val exported = a.messageStore.loadMessages(chatId).mapNotNull { Event.fromJsonOrNull(it) }
        assertEquals(listOf(validMsg.id), exported.map { it.id }, "Export allowlist must include ONLY safe canonical chat events")

        // Now test hostile import targeting otherRoomId, including cross-room ID collision with validMsg in chatId.
        val legitOther = buildRumor(peerPub, ChatEvent.KIND, "Legit imported message", now - 50)
        val forgedBadId = Event(
            id = "f".repeat(64),
            pubKey = peerPub,
            createdAt = now - 49,
            kind = ChatEvent.KIND,
            tags = emptyArray(),
            content = "Forged event ID",
            sig = "",
        )
        val expiredImport = buildRumor(peerPub, ChatEvent.KIND, "Already expired", now - 48, arrayOf(arrayOf("expiration", (now - 1).toString())))
        val hostileBatch = forbiddenEvents + listOf(validMsg, forgedBadId, expiredImport, legitOther)

        val outcome = MarmotHistoryImporter.importBatch(
            database = a.db,
            ownerPublicKey = a.owner,
            nostrGroupId = otherRoomId,
            events = hostileBatch,
            importedAt = Instant.fromEpochSeconds(now),
        )

        assertEquals(1, outcome.importedMessages)
        assertTrue(outcome.skippedDisallowedOrInvalid >= forbiddenEvents.size + 3)
        val importedInOther = a.db.chatMessageDao().getChatMessagesByChatRoomId(otherRoomId).map { it.chatMessage }
        assertEquals(listOf(legitOther.id), importedInOther.map { it.marmotInnerEventId })
        assertTrue(importedInOther.all { it.messageType == ChatMessage.TYPE_MESSAGE })
        // Cross-room collision must NOT touch chatId's original MarmotInnerEvent!
        assertEquals(chatId, a.db.marmotInnerEventDao().getById(validMsg.id)?.chatRoomId)
        // Zero fabricated participants/admins/FROST rows!
        assertTrue(a.db.participantDao().findParticipantsByChatRoomId(otherRoomId).isEmpty())
    }

    @Test
    fun importedAttachmentKeysAreScopedToNamedObjectAndSurviveColdRestart() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-history-att-keys").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()

        val chatId1 = "6".repeat(64)
        val chatId2 = "7".repeat(64)
        val hashA = "a".repeat(64)
        val hashOther = "b".repeat(64)
        val plaintextHashA = "c".repeat(64)
        val nonceHex = "1".repeat(24)
        val keyA = ByteArray(32) { (it + 7).toByte() }
        val keyAHex = keyA.toHexKey()
        val unreferencedKeyHex = ByteArray(32) { (it + 99).toByte() }.toHexKey()

        run {
            val a = HistoryDevice(account, now = now)
            val b = HistoryDevice(account, now = now, db = openFileDb(dir))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId1, "Media Room")
            joinReceiverToChat(a, b, chatId1)
            val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId1)).groupId.toHexKey()

            val imetaTag = arrayOf(
                "imeta",
                "v encrypted-media-v2",
                "m image/png",
                "filename photo.png",
                "ciphertext_sha256 $hashA",
                "plaintext_sha256 $plaintextHashA",
                "nonce $nonceHex",
                "locator url https://blossom.example.com/$hashA",
            )
            val msgWithMedia = buildRumor(
                peer.pubKey.toHexKey(),
                ChatEvent.KIND,
                "Photo caption",
                now - 20,
                tags = arrayOf(imetaTag),
            )
            val delivery = sendDirectHistoryBundle(
                sender = a,
                recipient = b,
                chatMlsGroupId = chatMlsId,
                events = listOf(
                    HistoryEvent(
                        event = msgWithMedia,
                        epoch = 0L,
                        keys = listOf(
                            HistoryAttachmentKey(ciphertextSha256 = hashA, fileKey = keyAHex),
                            HistoryAttachmentKey(ciphertextSha256 = hashOther, fileKey = unreferencedKeyHex),
                        ),
                    ),
                ),
            )
            assertTrue(b.router.onGroupEvent(delivery))
            b.router.syncHistory()
            assertContentEquals(keyA, b.router.importedAttachmentFileKey(chatId1, hashA))
            assertNull(b.router.importedAttachmentFileKey(chatId1, hashOther))
            assertNull(b.router.importedAttachmentFileKey(chatId2, hashA))
            b.closeDb()
        }

        // Cold restart Device B: per-object attachment key survives in encrypted DeviceGroupWorkStore.
        run {
            val b = HistoryDevice(account, now = now + 10, db = openFileDb(dir))
            b.engine.ensureRestored()
            b.router.syncHistory()
            assertContentEquals(keyA, b.router.importedAttachmentFileKey(chatId1, hashA))
            assertNull(b.router.importedAttachmentFileKey(chatId1, hashOther))
            assertNull(b.router.importedAttachmentFileKey(chatId2, hashA))
            b.closeDb()
        }
    }

    @Test
    fun longHistoryHonorsInlineBundleBoundAndReportsIncompleteHistoryHonestly() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-history-bounds").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "8".repeat(64)

        val b = HistoryDevice(account, now = now)
        val deliveries: List<GroupEvent>
        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dir))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Long Room")
            joinReceiverToChat(a, b, chatId)

            // Seed > 8 * 23,552 bytes (~240 KB) of canonical messages to exceed MAX_HISTORY_BUNDLES inline cap.
            val payload = "x".repeat(4_000)
            for (i in 0 until 65) {
                val rumor = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "msg-$i-$payload", now - 10_000 + i)
                seedWireMessage(a, chatId, rumor, epoch = 1L)
            }

            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            a.closeDb()
        }

        // Cold restart Device A to run syncHistory and verify inline bundle cap + persistent incomplete flag.
        run {
            val a = HistoryDevice(account, now = now + 5, db = openFileDb(dir))
            a.engine.ensureRestored()
            val status = a.router.syncHistory()
            deliveries = a.acked.filterIsInstance<GroupEvent>()
            assertEquals(
                MarmotDeviceGroupManager.MAX_HISTORY_BUNDLES,
                deliveries.size,
                "Inline-only sender must cap deliveries at MAX_HISTORY_BUNDLES",
            )
            assertTrue(status.hasIncompleteHistory)
            assertTrue(chatId in status.incompleteHistoryChatIds)
            assertTrue(a.stores.loadHistoryGroupMeta(chatId).incomplete)
            a.closeDb()
        }

        // Receiver imports the newest capped inline bundles cleanly.
        deliveries.forEach { ev -> assertTrue(b.router.onGroupEvent(ev)) }
        b.router.syncHistory()
        val importedOnB = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage }
        assertTrue(importedOnB.isNotEmpty() && importedOnB.size < 65)
        assertTrue(importedOnB.any { it.content.startsWith("msg-64-") }, "Newest messages must be preserved under truncation")

        // Blossom-only delivery arriving without a historyBlobFetcher stays kept and reports incomplete honestly.
        val aBlossom = HistoryDevice(account, now = now + 10, db = openFileDb(dir))
        aBlossom.engine.ensureRestored()
        val chatMlsId = requireNotNull(aBlossom.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
        val remoteMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Blossom offloaded message", now - 1)
        val blossomDelivery = sendDirectHistoryBundle(
            sender = aBlossom,
            recipient = b,
            chatMlsGroupId = chatMlsId,
            events = listOf(HistoryEvent(remoteMsg, epoch = 1L)),
            blossomServers = listOf("https://blossom.example.com"),
        )
        assertTrue(b.router.onGroupEvent(blossomDelivery))
        val bStatus = b.router.syncHistory()
        assertEquals(1, bStatus.keptDeliveryCount)
        assertTrue(bStatus.hasIncompleteHistory)
        assertTrue(chatId in bStatus.incompleteHistoryChatIds)
        aBlossom.closeDb()
    }

    @Test
    fun multiProfileIsolationAndLocalUnlinkScrubWorkAndHistoryWithoutTouchingOtherProfile() = runBlocking<Unit> {
        val sharedDb = openMemoryDb()
        val accountA = KeyPair()
        val accountB = KeyPair()
        val now = TimeUtils.now()

        val devA = HistoryDevice(accountA, now = now, db = sharedDb)
        val devB = HistoryDevice(accountB, now = now, db = sharedDb)
        devA.engine.ensureRestored()
        devB.engine.ensureRestored()

        val roomA = "9".repeat(64)
        val roomB = "a".repeat(64)
        createCurrentProfileRoom(devA, roomA, "Profile A Room")
        createCurrentProfileRoom(devB, roomB, "Profile B Room")

        val msgA = buildRumor(devA.owner, ChatEvent.KIND, "Profile A secret chat", now - 30)
        val msgB = buildRumor(devB.owner, ChatEvent.KIND, "Profile B secret chat", now - 20)
        seedWireMessage(devA, roomA, msgA, epoch = 1L)
        seedWireMessage(devB, roomB, msgB, epoch = 1L)

        // Profile A's message store MUST NOT read Profile B's room.
        assertTrue(devA.messageStore.loadMessages(roomB).isEmpty())
        assertTrue(devA.messageStore.loadEpochs(roomB).isEmpty())
        assertEquals(1, devA.messageStore.loadMessages(roomA).size)

        // Profile A's importer MUST refuse importing into Profile B's room.
        val crossImport = buildRumor(devA.owner, ChatEvent.KIND, "Cross-profile injection", now - 10)
        assertFailsWith<HistoryImportDeferredException> {
            MarmotHistoryImporter.importBatch(
                database = sharedDb,
                ownerPublicKey = devA.owner,
                nostrGroupId = roomB,
                events = listOf(crossImport),
                importedAt = Instant.fromEpochSeconds(now),
            )
        }
        assertEquals(1, sharedDb.chatMessageDao().getChatMessagesByChatRoomId(roomB).size)

        // Seed work & history metadata on both profiles, then unlink Profile A.
        devA.stores.work.save(DeviceGroupWork(owed = listOf(DeviceGroupWork.OwedHistory(roomA, "1".repeat(64), now))))
        devB.stores.work.save(DeviceGroupWork(owed = listOf(DeviceGroupWork.OwedHistory(roomB, "2".repeat(64), now))))
        assertTrue(devA.router.completeLocalUnlink())

        assertNull(devA.stores.work.load(), "Profile A workStore must be scrubbed on unlink")
        assertTrue(devA.stores.loadHistoryGroupMeta(roomA).epochs.isEmpty(), "Profile A history meta must be scrubbed")
        // Profile A's ordinary ChatMessage stays intact, and Profile B's work/history is completely untouched.
        assertEquals(1, sharedDb.chatMessageDao().getChatMessagesByChatRoomId(roomA).size)
        assertNotNull(devB.stores.work.load())
        assertEquals(1, devB.stores.loadHistoryGroupMeta(roomB).epochs.size)
        assertEquals(1, sharedDb.chatMessageDao().getChatMessagesByChatRoomId(roomB).size)
    }

    @Test
    fun roomRetentionPinsExpiresAtDropsExpiredHistoryAndRetiredEngineRefusesImport() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val dev = HistoryDevice(account, now = now)
        dev.engine.ensureRestored()

        val chatId = "d".repeat(64)
        createCurrentProfileRoom(dev, chatId, "Disappearing Room")

        val peerPub = peer.pubKey.toHexKey()
        val tooOld = buildRumor(peerPub, ChatEvent.KIND, "Already expired under retention", now - 600)
        val stillFresh = buildRumor(peerPub, ChatEvent.KIND, "Still fresh under retention", now - 60)
        val outcome = MarmotHistoryImporter.importBatch(
            database = dev.db,
            ownerPublicKey = dev.owner,
            nostrGroupId = chatId,
            events = listOf(tooOld, stillFresh),
            importedAt = Instant.fromEpochSeconds(now),
            retentionSeconds = 300L,
        )
        assertEquals(1, outcome.importedMessages)
        assertEquals(1, outcome.skippedDisallowedOrInvalid)
        val stored = dev.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).single().chatMessage
        assertEquals(stillFresh.id, stored.marmotInnerEventId)
        assertEquals(Instant.fromEpochSeconds(stillFresh.createdAt + 300L), stored.expiresAt)

        // Retired engine must fail closed if beforeHistoryImportEvents is invoked.
        dev.engine.awaitDrained()
        val hook = requireNotNull(dev.groups.beforeHistoryImportEvents)
        val lateMsg = buildRumor(peerPub, ChatEvent.KIND, "Late after retirement", now - 10)
        assertFailsWith<IllegalStateException> {
            hook(chatId, listOf(HistoryEvent(lateMsg, epoch = 1L, retention = 0L)))
        }
        assertEquals(1, dev.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).size)
    }

    @Test
    fun concurrentRoomTransactionAndHistoryMetaUpdatesDoNotDeadlock() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-history-deadlock").toFile().also { tempDirs += it }
        val account = KeyPair()
        val now = TimeUtils.now()
        val dev = HistoryDevice(account, now = now, db = openFileDb(dir))
        dev.engine.ensureRestored()
        val chatId = "e".repeat(64)
        createCurrentProfileRoom(dev, chatId, "Concurrency Room")

        withTimeout(15_000L) {
            val enteredOuterTx = CompletableDeferred<Unit>()
            val outerTxJob = async(Dispatchers.IO) {
                repeat(25) { i ->
                    dev.db.useWriterConnection { transactor ->
                        transactor.immediateTransaction {
                            if (i == 0) enteredOuterTx.complete(Unit)
                            val evId = i.toString(16).padStart(64, 'a')
                            dev.stores.recordHistoryEventMeta(
                                nostrGroupId = chatId,
                                eventId = evId,
                                epoch = i.toLong() + 1L,
                                expiresAt = now + 3_600L + i,
                            )
                        }
                    }
                }
            }
            val backgroundMetaJob = async(Dispatchers.IO) {
                enteredOuterTx.await()
                repeat(25) { i ->
                    val evId = i.toString(16).padStart(64, 'b')
                    dev.stores.recordHistoryEventMeta(chatId, evId, epoch = i.toLong() + 100L)
                    dev.stores.markHistoryIncomplete(chatId, i % 2 == 0)
                    if (i > 0 && i % 5 == 0) {
                        val oldId = (i - 1).toString(16).padStart(64, 'b')
                        dev.stores.removeHistoryEventMeta(chatId, setOf(oldId))
                    }
                }
            }
            awaitAll(outerTxJob, backgroundMetaJob)
        }

        val meta = dev.stores.loadHistoryGroupMeta(chatId)
        assertEquals(46, meta.epochs.size, "Expected all concurrent epoch writes minus 4 removals to persist without deadlocking")
        dev.closeDb()
    }

    @Test
    fun atomicOwedConsumptionRollsBackCleanlyOnFailureAndSurvivesColdRestart() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-history-atomic-owed").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "f".repeat(64)
        val m1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must not vanish on atomic commit rollback", now - 30)
        val b = HistoryDevice(account, now = now)

        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Atomic Owed Room")
            joinReceiverToChat(a, b, chatId)
            seedWireMessage(a, chatId, m1, epoch = 1L)
            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            a.engine.awaitDrained()
            a.db.close()
        }

        // Cold restart #1: fail INSIDE the atomic SQLite commit transaction after writes -> SQLite rolls back
        // both the pending delivery shard and the owed-history removal atomically.
        run {
            val a = HistoryDevice(account, now = now + 2, db = openFileDb(dirA))
            a.stores.beforeAtomicDeliveryCommitHookForTest = { error("Simulated SQLite commit failure") }
            a.engine.ensureRestored()
            a.router.syncHistory()

            assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty(), "Failed atomic commit must roll back pending delivery")
            val workAfterFail = requireNotNull(a.stores.work.load())
            assertEquals(1, workAfterFail.owed.size, "Owed history must remain durable in WORK on rollback")

            a.closeDb()
        }

        // Cold restart #2: failure cleared -> owed history is rebuilt, committed atomically, and published.
        val publishedDelivery: GroupEvent
        run {
            val a = HistoryDevice(account, now = now + 5, db = openFileDb(dirA))
            a.engine.ensureRestored()
            publishedDelivery = a.acked.filterIsInstance<GroupEvent>().single()
            assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
            assertTrue(a.stores.work.load()?.owed.orEmpty().isEmpty())
            a.engine.awaitDrained()
            a.db.close()
        }

        assertTrue(b.router.onGroupEvent(publishedDelivery))
        b.router.syncHistory()
        val messages = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage }
        assertEquals(listOf(m1.content), messages.map { it.content })
    }

    @Test
    fun pendingHistoryCapacityAppliesBackpressureWithoutSilentlyEvictingAcrossRestart() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-history-backpressure").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "10".repeat(32)
        val m1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Waits cleanly behind full queue", now - 25)
        val b = HistoryDevice(account, now = now)
        val totalPrefilled = DeviceGroupStores.MAX_PENDING_HISTORY_DELIVERIES

        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Backpressure Room")
            joinReceiverToChat(a, b, chatId)
            seedWireMessage(a, chatId, m1, epoch = 1L)

            // Seed MAX_PENDING_HISTORY_DELIVERIES (256) valid sharded GroupEvent deliveries.
            val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
            val templateEvent = GroupEvent(
                id = "0".repeat(64),
                pubKey = a.owner,
                createdAt = now,
                tags = arrayOf(arrayOf("h", deviceGroupId)),
                content = "dGVzdA==",
                sig = "0".repeat(128),
            )
            val prefilled = (0 until totalPrefilled).map { idx ->
                val evId = (idx + 1).toString(16).padStart(64, '0')
                val ev = GroupEvent(
                    id = evId,
                    pubKey = templateEvent.pubKey,
                    createdAt = templateEvent.createdAt,
                    tags = templateEvent.tags,
                    content = templateEvent.content,
                    sig = templateEvent.sig,
                )
                PendingHistoryDelivery(
                    eventId = evId,
                    chatNostrGroupId = chatId,
                    relays = listOf("wss://relay.invalid"),
                    expiresAt = now + HistoryDelivery.LIFETIME_SECS,
                    eventJson = ev.toJson(),
                )
            }
            a.stores.savePendingHistoryDeliveries(prefilled)
            assertEquals(totalPrefilled, a.stores.loadPendingHistoryDeliveries().size)

            // Saving one more delivery MUST throw PendingHistoryCapacityException instead of silently evicting.
            val overflowId = "ff".repeat(32)
            val overflowEvent = GroupEvent(
                id = overflowId,
                pubKey = templateEvent.pubKey,
                createdAt = templateEvent.createdAt,
                tags = templateEvent.tags,
                content = templateEvent.content,
                sig = templateEvent.sig,
            )
            assertFailsWith<PendingHistoryCapacityException> {
                a.stores.savePendingHistoryDeliveries(
                    listOf(
                        PendingHistoryDelivery(
                            eventId = overflowId,
                            chatNostrGroupId = chatId,
                            relays = listOf("wss://relay.invalid"),
                            expiresAt = now + HistoryDelivery.LIFETIME_SECS,
                            eventJson = overflowEvent.toJson(),
                        ),
                    ),
                )
            }
            assertEquals(totalPrefilled, a.stores.loadPendingHistoryDeliveries().size)

            // Queue owed history while queue is full and relay refuses ACK -> owed must stay intact.
            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            a.allowAck = false
            a.router.syncHistory()
            assertEquals(totalPrefilled, a.stores.loadPendingHistoryDeliveries().size)
            assertEquals(1, a.stores.work.load()?.owed?.size, "Backpressure must preserve owed history when outbound queue is full")
            a.engine.awaitDrained()
            a.db.close()
        }

        // Cold restart with relay accepting ACKs -> all 256 queued deliveries + owed history publish cleanly.
        val realDelivery: GroupEvent
        run {
            val a = HistoryDevice(account, now = now + 10, db = openFileDb(dirA))
            a.allowAck = true
            a.engine.ensureRestored()
            assertEquals(totalPrefilled + 1, a.acked.filterIsInstance<GroupEvent>().size)
            assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
            assertTrue(a.stores.work.load()?.owed.orEmpty().isEmpty())
            realDelivery = a.acked.filterIsInstance<GroupEvent>().last()
            a.engine.awaitDrained()
            a.db.close()
        }

        assertTrue(b.router.onGroupEvent(realDelivery))
        b.router.syncHistory()
        assertEquals(listOf(m1.content), b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage.content })
    }

    @Test
    fun inboundWorkSaveFailurePropagatesAnd256KeptOverflowPreservesAndImportsAfterRestart() = runBlocking<Unit> {
        val dirB = Files.createTempDirectory("giza-history-overflow").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "11".repeat(32)
        val fillerChatId = "12".repeat(32)
        val a = HistoryDevice(account, now = now)
        val targetMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Oldest kept delivery survives 256 overflow", now - 60)
        val failTestMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must fail closed if work.save throws", now - 50)
        val latestMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "257th delivery triggers overflow", now - 40)

        run {
            val b = HistoryDevice(account, now = now, db = openFileDb(dirB))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Overflow Target Room")
            createCurrentProfileRoom(a, fillerChatId, "Filler Room")
            val targetMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
            val fillerMlsId = requireNotNull(a.manager.groupManager.getGroup(fillerChatId)).groupId.toHexKey()

            // Part A: workStore.save() failure during onGroupEvent MUST propagate instead of returning true.
            val failDelivery = sendDirectHistoryBundle(a, b, targetMlsId, listOf(HistoryEvent(failTestMsg, epoch = 1L)))
            b.stores.beforeWorkSaveHookForTest = { error("Simulated workStore disk failure") }
            assertFailsWith<IllegalStateException> {
                b.router.onGroupEvent(failDelivery)
            }
            b.stores.beforeWorkSaveHookForTest = null
            // Flush failed in-memory work save cleanly before proceeding.
            b.router.syncHistory()
            assertEquals(1, b.stores.work.load()?.kept?.size)

            // Part B: Fill keptDeliveries to MAX_KEPT_DELIVERIES (256) with targetMsg as the oldest entry
            // (after failTestMsg), then deliver a 257th real HistoryDelivery via onGroupEvent so marmot-kmp evicts index 0.
            val targetDelivery = sendDirectHistoryBundle(a, b, targetMlsId, listOf(HistoryEvent(targetMsg, epoch = 1L)))
            assertTrue(b.router.onGroupEvent(targetDelivery))
            val currentWork = requireNotNull(b.stores.work.load())
            assertEquals(2, currentWork.kept.size)

            // Synthesize 254 additional valid KeptDelivery entries for fillerMlsId so kept.size == 256.
            val senderSlot = a.groups.trust().ownSlot
            val recipientSlot = b.groups.trust().ownSlot
            val roster = requireNotNull(a.groups.roster())
            val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
            val suite = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
            val historyKey = requireNotNull(roster.device(recipientSlot)?.historyKey).hexToByteArray()

            val paddedKept = currentWork.kept.toMutableList()
            for (i in 0 until (MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES - currentWork.kept.size)) {
                val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "filler-$i", now - 500 + i)
                val he = HistoryEvent(msg, epoch = 1L)
                val plaintext = HistoryBundles.encode(fillerMlsId, he.position, he.position, listOf(he)).encodeToByteArray()
                val (k, ct) = HistoryBundles.encrypt(plaintext)
                val h = HistoryDelivery.hash(ct)
                val sealed = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, fillerMlsId, k, h, suite)
                val content = HistoryDelivery(senderSlot, recipientSlot, fillerMlsId, sealed, ct, null).content()
                paddedKept += DeviceGroupWork.KeptDelivery(content = content, key = k, hash = h, readAt = now)
            }
            assertEquals(MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES, paddedKept.size)
            b.stores.work.save(currentWork.copy(kept = paddedKept))
            b.engine.awaitDrained()
            b.db.close()
        }

        // Cold restart B so marmot-kmp loads all 256 kept deliveries, then send 257th & 258th real deliveries
        // so both index 0 (failTestMsg) and index 1 (targetMsg) are evicted into durable kept_history_overflow:*!
        run {
            val b = HistoryDevice(account, now = now + 5, db = openFileDb(dirB))
            b.engine.ensureRestored()
            val targetMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
            val fillerMlsId = requireNotNull(a.manager.groupManager.getGroup(fillerChatId)).groupId.toHexKey()

            val d257 = sendDirectHistoryBundle(a, b, targetMlsId, listOf(HistoryEvent(latestMsg, epoch = 1L)))
            val d258 = sendDirectHistoryBundle(
                a,
                b,
                fillerMlsId,
                listOf(HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "filler-258", now - 35), epoch = 1L)),
            )
            assertTrue(b.router.onGroupEvent(d257))
            assertTrue(b.router.onGroupEvent(d258))

            val overflow = b.stores.loadKeptHistoryOverflow()
            assertEquals(2, overflow.size, "Both evicted kept deliveries must be durably preserved in kept_history_overflow:*")
            assertEquals(MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES + 2, b.router.state.value.historyStatus.keptDeliveryCount)
            b.engine.awaitDrained()
            b.db.close()
        }

        // Cold restart B again, join target chatId, and verify BOTH overflowed deliveries + latestMsg import!
        run {
            val b = HistoryDevice(account, now = now + 10, db = openFileDb(dirB))
            b.engine.ensureRestored()
            joinReceiverToChat(a, b, chatId)
            b.router.syncHistory()

            val importedContents = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage.content }.toSet()
            assertTrue(failTestMsg.content in importedContents, "Evicted #1 must import from durable overflow")
            assertTrue(targetMsg.content in importedContents, "Evicted #2 must import from durable overflow")
            assertTrue(latestMsg.content in importedContents, "Latest kept delivery must also import")
            assertTrue(b.stores.loadKeptHistoryOverflow().isEmpty(), "Imported overflow entries must be scrubbed")
            b.engine.awaitDrained()
            b.db.close()
        }
    }

    @Test
    fun engineColdStartEnsureRestoredAutomaticallyRecoversHistoryWithBackoffWithoutUiTicks() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-history-engine-pump").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "13".repeat(32)
        val m1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Engine recovery pump delivers without UI", now - 30)
        val b = HistoryDevice(account, now = now)
        val expectedEventId: HexKey

        // Set up A with an unacked PendingHistoryDelivery persisted on disk.
        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Engine Pump Room")
            joinReceiverToChat(a, b, chatId)
            seedWireMessage(a, chatId, m1, epoch = 1L)
            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            a.engine.awaitDrained()
            a.db.close()
        }

        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            a.allowAck = false
            a.engine.historyRecoveryBaseDelayMsForTest = 50L
            a.engine.ensureRestored()
            // Production engine.ensureRestored() builds & persists the pending delivery without any UI tick!
            val pending = a.stores.loadPendingHistoryDeliveries()
            assertEquals(1, pending.size, "ensureRestored() must build and persist owed delivery automatically")
            expectedEventId = pending.single().eventId
            a.engine.awaitDrained()
            a.db.close()
        }

        // Cold restart A: keep allowAck = false during ensureRestored(), then flip allowAck = true and
        // verify the engine's own backoff pump drains the pending delivery WITHOUT calling router.tick() or syncHistory()!
        val publishedDelivery: GroupEvent
        run {
            val a = HistoryDevice(account, now = now + 5, db = openFileDb(dirA))
            a.allowAck = false
            a.engine.historyRecoveryBaseDelayMsForTest = 25L
            a.engine.ensureRestored()
            assertEquals(1, a.stores.loadPendingHistoryDeliveries().size)

            a.allowAck = true
            withTimeout(5_000L) {
                while (
                    a.stores.loadPendingHistoryDeliveries().isNotEmpty() ||
                    a.engine.deviceGroupRouter!!.state.value.historyStatus.pendingOutboundDeliveryCount != 0
                ) {
                    delay(25L)
                }
            }
            publishedDelivery = a.acked.filterIsInstance<GroupEvent>().single()
            assertEquals(expectedEventId, publishedDelivery.id)
            assertEquals(0, a.engine.deviceGroupRouter!!.state.value.historyStatus.pendingOutboundDeliveryCount)
            a.closeDb()
        }

        assertTrue(b.router.onGroupEvent(publishedDelivery))
        b.router.syncHistory()
        assertEquals(listOf(m1.content), b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage.content })
    }

    @Test
    fun futureClockSkewRejectedMetaEvictionMarksIncompleteAndCompleteExportClearsTruncation() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)

        val chatSkew = "14".repeat(32)
        val chatTrunc = "15".repeat(32)
        createCurrentProfileRoom(a, chatSkew, "Clock Skew Room")
        createCurrentProfileRoom(a, chatTrunc, "Truncation Clear Room")
        joinReceiverToChat(a, b, chatTrunc)

        // P2-4: Far-future createdAt (> 15 min) rejected; mild skew (+5 min) accepted.
        val farFuture = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Far future spoof", now + 20 * 60)
        val mildSkew = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Mild skew ok", now + 5 * 60)
        val skewOutcome = MarmotHistoryImporter.importBatch(
            database = a.db,
            ownerPublicKey = a.owner,
            nostrGroupId = chatSkew,
            events = listOf(farFuture, mildSkew),
            importedAt = Instant.fromEpochSeconds(now),
        )
        assertEquals(1, skewOutcome.importedMessages)
        assertEquals(1, skewOutcome.skippedDisallowedOrInvalid)
        assertEquals(listOf(mildSkew.id), a.db.chatMessageDao().getChatMessagesByChatRoomId(chatSkew).map { it.chatMessage.marmotInnerEventId })

        // P2-1: history_meta eviction marks metaEvicted = true (incomplete = true) and clearing exportTruncated does not mask it.
        a.stores.maxHistoryMetaEntriesForTest = 3
        for (i in 0 until 4) {
            a.stores.recordHistoryEventMeta(chatSkew, i.toString(16).padStart(64, '9'), epoch = i.toLong() + 1L)
        }
        val evictedMeta = a.stores.loadHistoryGroupMeta(chatSkew)
        assertEquals(3, evictedMeta.epochs.size)
        assertTrue(evictedMeta.metaEvicted)
        assertTrue(evictedMeta.incomplete)
        a.stores.markHistoryIncomplete(chatSkew, false)
        assertTrue(a.stores.loadHistoryGroupMeta(chatSkew).incomplete, "Clearing exportTruncated must not clear sticky metaEvicted")

        // P2-2: exportTruncated flag clears cleanly after a later complete delivery fits within inline cap.
        a.stores.maxHistoryMetaEntriesForTest = DeviceGroupStores.MAX_HISTORY_META_ENTRIES
        val smallMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Small complete history", now - 20)
        seedWireMessage(a, chatTrunc, smallMsg, epoch = 1L)
        a.stores.markHistoryIncomplete(chatTrunc, true)
        assertTrue(a.stores.loadHistoryGroupMeta(chatTrunc).incomplete)

        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatTrunc, b.groups.trust().ownSlot, now)))
        val a2 = HistoryDevice(account, now = now + 1, db = a.db)
        a2.engine.ensureRestored()
        val status = a2.router.syncHistory()
        assertFalse(chatTrunc in status.incompleteHistoryChatIds, "Complete inline export must clear stale exportTruncated flag")
        assertFalse(a2.stores.loadHistoryGroupMeta(chatTrunc).incomplete)
        a2.engine.awaitDrained()
    }

    @Test
    fun oversizedMultiRoomOwedBacklogExceeding256CapDrainsInBoundedChunksWithoutStalling() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)

        val chatId = "16".repeat(32)
        createCurrentProfileRoom(a, chatId, "Chunked Backlog Room")
        val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Chunked history message", now - 30)
        seedWireMessage(a, chatId, msg, epoch = 1L)

        // Queue 260 distinct owed entries (> MAX_PENDING_HISTORY_DELIVERIES = 256) so an all-at-once
        // batch would exceed capacity; bounded per-owed chunking must commit 256 first and defer 4.
        val recipientSlot = b.groups.trust().ownSlot
        val totalOwed = DeviceGroupStores.MAX_PENDING_HISTORY_DELIVERIES + 4
        val owedBatch = (0 until totalOwed).map { idx ->
            DeviceGroupWork.OwedHistory(chat = chatId, slot = recipientSlot, owedAt = now - totalOwed + idx)
        }
        val currentWork = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(currentWork.copy(owed = owedBatch))

        // Pass 1 with relay refusing ACKs: fills up to exact 256 cap and leaves 4 owed durably.
        a.allowAck = false
        val status1 = a.router.syncHistory()
        assertEquals(DeviceGroupStores.MAX_PENDING_HISTORY_DELIVERIES, a.stores.loadPendingHistoryDeliveries().size)
        assertEquals(4, a.stores.work.load()?.owed?.size, "Remaining 4 owed entries must stay durable for next chunk")
        assertEquals(4, status1.owedHistoryCount)

        // Pass 2 with relay accepting ACKs: drains the 256 queued deliveries AND commits/publishes the remaining 4!
        a.allowAck = true
        val status2 = a.router.syncHistory()
        assertEquals(totalOwed, a.acked.filterIsInstance<GroupEvent>().size)
        assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
        assertTrue(a.stores.work.load()?.owed.orEmpty().isEmpty())
        assertEquals(0, status2.owedHistoryCount)
        assertEquals(0, status2.pendingOutboundDeliveryCount)
        a.closeDb()
        b.closeDb()
    }

    @Test
    fun failedWorkSaveFlushOnDuplicateRedeliveryPropagatesUntilFlushSucceedsAndSurvivesRestart() = runBlocking<Unit> {
        val dirB = Files.createTempDirectory("giza-history-dup-redelivery").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "17".repeat(32)
        val a = HistoryDevice(account, now = now)
        val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must survive duplicate redelivery after work-save failure", now - 25)

        run {
            val b = HistoryDevice(account, now = now, db = openFileDb(dirB))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Duplicate Redelivery Room")
            val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
            val delivery = sendDirectHistoryBundle(a, b, chatMlsId, listOf(HistoryEvent(msg, epoch = 1L)))

            // First attempt fails work.save() -> onGroupEvent MUST throw.
            b.stores.beforeWorkSaveHookForTest = { error("Persistent disk failure") }
            assertFailsWith<IllegalStateException> {
                b.router.onGroupEvent(delivery)
            }
            // Second (duplicate) redelivery while DB is STILL failing MUST STILL throw instead of returning true!
            assertFailsWith<IllegalStateException> {
                b.router.onGroupEvent(delivery)
            }
            assertTrue(b.stores.work.load()?.kept.orEmpty().isEmpty(), "Disk must not yet claim durability while failing")

            // Once disk recovers, redelivery flushes the pending work save durably and succeeds.
            b.stores.beforeWorkSaveHookForTest = null
            assertTrue(b.router.onGroupEvent(delivery))
            assertEquals(1, b.stores.work.load()?.kept?.size)
            b.closeDb()
        }

        // Cold restart B, join chatId, and confirm the delivery survived and imports cleanly.
        run {
            val b = HistoryDevice(account, now = now + 10, db = openFileDb(dirB))
            b.engine.ensureRestored()
            joinReceiverToChat(a, b, chatId)
            b.router.syncHistory()
            assertEquals(listOf(msg.content), b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage.content })
            b.closeDb()
        }
        a.closeDb()
    }

    @Test
    fun missingRosterDefersKeptAndOverflowImportsWithoutDeletingRecoverableHistory() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "18".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Missing Roster Room")
        val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()

        val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must not be pruned when roster is missing", now - 20)
        val delivery = sendDirectHistoryBundle(a, b, chatMlsId, listOf(HistoryEvent(msg, epoch = 1L)))
        assertTrue(b.router.onGroupEvent(delivery))
        assertEquals(1, b.stores.work.load()?.kept?.size)

        // Simulate transient missing-roster state by removing the hidden device group's in-memory MLS state.
        val deviceGroupId = requireNotNull(b.groups.deviceGroupNostrId())
        b.manager.groupManager.removeGroupState(deviceGroupId)
        assertNull(b.groups.roster(), "Expected missing roster state")

        // Calling syncHistory while roster == null MUST NOT delete kept deliveries.
        b.router.syncHistory()
        assertEquals(1, b.stores.work.load()?.kept?.size, "Missing roster must defer import without deleting kept deliveries")
        a.closeDb()
        b.closeDb()
    }

    @Test
    fun overflowAttachmentKeySurvivesSubsequentWorkSaveAndColdRestart() = runBlocking<Unit> {
        val dirB = Files.createTempDirectory("giza-history-overflow-att-key").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "19".repeat(32)
        val fillerChatId = "1a".repeat(32)
        val hashA = "d".repeat(64)
        val plaintextHashA = "e".repeat(64)
        val nonceHex = "2".repeat(24)
        val keyA = ByteArray(32) { (it + 19).toByte() }
        val keyAHex = keyA.toHexKey()
        val a = HistoryDevice(account, now = now)

        val imetaTag = arrayOf(
            "imeta",
            "v encrypted-media-v2",
            "m image/png",
            "filename overflow.png",
            "ciphertext_sha256 $hashA",
            "plaintext_sha256 $plaintextHashA",
            "nonce $nonceHex",
            "locator url https://blossom.example.com/$hashA",
        )
        val mediaMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Overflow photo", now - 40, tags = arrayOf(imetaTag))

        run {
            val b = HistoryDevice(account, now = now, db = openFileDb(dirB))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Overflow Media Room")
            createCurrentProfileRoom(a, fillerChatId, "Filler Media Room")
            val targetMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
            val fillerMlsId = requireNotNull(a.manager.groupManager.getGroup(fillerChatId)).groupId.toHexKey()

            // Deliver mediaMsg as index 0, pad to 256, then send 257th to evict mediaMsg into overflow.
            val mediaDelivery = sendDirectHistoryBundle(
                sender = a,
                recipient = b,
                chatMlsGroupId = targetMlsId,
                events = listOf(
                    HistoryEvent(
                        event = mediaMsg,
                        epoch = 1L,
                        keys = listOf(HistoryAttachmentKey(ciphertextSha256 = hashA, fileKey = keyAHex)),
                    ),
                ),
            )
            assertTrue(b.router.onGroupEvent(mediaDelivery))
            val currentWork = requireNotNull(b.stores.work.load())
            val senderSlot = a.groups.trust().ownSlot
            val recipientSlot = b.groups.trust().ownSlot
            val roster = requireNotNull(a.groups.roster())
            val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
            val suite = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
            val historyKey = requireNotNull(roster.device(recipientSlot)?.historyKey).hexToByteArray()

            val paddedKept = currentWork.kept.toMutableList()
            for (i in 0 until (MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES - currentWork.kept.size)) {
                val filler = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "att-filler-$i", now - 400 + i)
                val he = HistoryEvent(filler, epoch = 1L)
                val pt = HistoryBundles.encode(fillerMlsId, he.position, he.position, listOf(he)).encodeToByteArray()
                val (k, ct) = HistoryBundles.encrypt(pt)
                val h = HistoryDelivery.hash(ct)
                val sealed = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, fillerMlsId, k, h, suite)
                val content = HistoryDelivery(senderSlot, recipientSlot, fillerMlsId, sealed, ct, null).content()
                paddedKept += DeviceGroupWork.KeptDelivery(content = content, key = k, hash = h, readAt = now)
            }
            b.stores.work.save(currentWork.copy(kept = paddedKept))
            b.closeDb()
        }

        // Cold restart B, evict mediaMsg into overflow, join chatId, import overflow, then overwrite work with stale empty attachmentKeys!
        run {
            val b = HistoryDevice(account, now = now + 5, db = openFileDb(dirB))
            b.engine.ensureRestored()
            val fillerMlsId = requireNotNull(a.manager.groupManager.getGroup(fillerChatId)).groupId.toHexKey()
            val d257 = sendDirectHistoryBundle(
                a,
                b,
                fillerMlsId,
                listOf(HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "push-out", now - 10), epoch = 1L)),
            )
            assertTrue(b.router.onGroupEvent(d257))
            assertEquals(1, b.stores.loadKeptHistoryOverflow().size)

            joinReceiverToChat(a, b, chatId)
            b.router.syncHistory()
            assertTrue(b.stores.loadKeptHistoryOverflow().isEmpty())
            assertContentEquals(keyA, b.router.importedAttachmentFileKey(chatId, hashA))

            // Simulate marmot-kmp calling saveWork() with its stale in-memory empty attachmentKeys map!
            val currentWork = requireNotNull(b.stores.work.load())
            b.stores.work.save(currentWork.copy(attachmentKeys = emptyList()))
            assertContentEquals(keyA, b.router.importedAttachmentFileKey(chatId, hashA))
            b.closeDb()
        }

        // Cold restart B again: attachment key must still be durable on disk!
        run {
            val b = HistoryDevice(account, now = now + 10, db = openFileDb(dirB))
            b.engine.ensureRestored()
            assertContentEquals(keyA, b.router.importedAttachmentFileKey(chatId, hashA))
            b.closeDb()
        }
        a.closeDb()
    }

    @Test
    fun localUnlinkPreventsStaleWorkSaveResurrectionAndTransientPumpErrorRetriesUntilClean() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-history-unlink-and-pump-err").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "1b".repeat(32)
        val m1 = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Survives transient pump error", now - 20)
        val b = HistoryDevice(account, now = now)

        // Part A: Local unlink blocks stale pre-unlink work.save from resurrecting WORK.
        run {
            val a = HistoryDevice(account, now = now)
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Unlink Fence Room")
            val staleWork = DeviceGroupWork(owed = listOf(DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            a.stores.work.save(staleWork)
            assertTrue(a.router.completeLocalUnlink())
            assertNull(a.stores.work.load())

            // Stale work.save from in-memory manager after unlink MUST NOT resurrect scrubbed work!
            a.stores.work.save(staleWork)
            assertNull(a.stores.work.load(), "Stale work.save after completeLocalUnlink must not resurrect scrubbed work")
            assertEquals(0, a.router.state.value.historyStatus.owedHistoryCount)
            a.closeDb()
        }

        // Part B: Transient error during recovery pump pass must NOT exit the pump prematurely.
        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            val b2 = HistoryDevice(account, now = now)
            linkDevices(a, b2)
            createCurrentProfileRoom(a, chatId, "Pump Error Recovery Room")
            joinReceiverToChat(a, b2, chatId)
            seedWireMessage(a, chatId, m1, epoch = 1L)
            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b2.groups.trust().ownSlot, now)))
            a.closeDb()
            b2.closeDb()
        }

        run {
            val a = HistoryDevice(account, now = now + 5, db = openFileDb(dirA))
            a.allowAck = false
            a.engine.historyRecoveryBaseDelayMsForTest = 25L
            var injectedFailures = 2
            a.engine.deviceGroupRouter!!.readStateHookForTest = {
                if (injectedFailures > 0) {
                    injectedFailures -= 1
                    error("Simulated transient read failure during recovery pass")
                }
            }
            a.engine.ensureRestored()
            // Flip allowAck = true after initial transient read failures: pump MUST still be alive and drain!
            a.allowAck = true
            withTimeout(5_000L) {
                while (
                    a.stores.loadPendingHistoryDeliveries().isNotEmpty() ||
                    a.stores.work.load()?.owed.orEmpty().isNotEmpty() ||
                    a.engine.deviceGroupRouter!!.state.value.historyStatus.hasPendingWork
                ) {
                    delay(25L)
                }
            }
            assertEquals(1, a.acked.filterIsInstance<GroupEvent>().size)
            assertFalse(a.engine.deviceGroupRouter!!.state.value.historyStatus.hasRecoveryError)
            a.closeDb()
        }
        b.closeDb()
    }

    @Test
    fun importedHistoricalMediaRecordsNullEpochAttachmentAndDecryptsWithImportedFileKey() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "4d".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Media History Room")
        joinReceiverToChat(a, b, chatId)

        val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
        val historicalEpochSecret = ByteArray(32) { 0x42 }
        val photo = ByteArray(2048) { ((it * 31) and 0xff).toByte() }
        val encrypted = AttachmentCrypto.encryptForGroup(
            plaintext = photo,
            mediaSecret = historicalEpochSecret,
            mediaType = "image/jpeg",
            filename = "hist.jpg",
        )
        val torrent = Torrents.build(encrypted.ciphertext, encrypted.ciphertextSha256)
        val cipherHashHex = encrypted.ciphertextSha256.toHexKey()
        val blossomUrl = "https://blossom.example/$cipherHashHex"
        val imetaTag = encrypted.imetaTag(MediaLocators.forSending(torrent.infoHash, blossomUrl))
        val mediaReference = requireNotNull(EncryptedMediaV2.parseImetaTagOrNull(imetaTag))
        val fileKey = EncryptedMediaV2.fileKeyOf(historicalEpochSecret, mediaReference)
        val msgWithMedia = buildRumor(
            pubKey = peer.pubKey.toHexKey(),
            kind = ChatEvent.KIND,
            content = "Historical photo",
            createdAt = now - 30,
            tags = arrayOf(imetaTag),
        )

        val delivery = sendDirectHistoryBundle(
            sender = a,
            recipient = b,
            chatMlsGroupId = chatMlsId,
            events = listOf(
                HistoryEvent(
                    event = msgWithMedia,
                    epoch = 0L,
                    keys = listOf(HistoryAttachmentKey(ciphertextSha256 = cipherHashHex, fileKey = fileKey.toHexKey())),
                ),
            ),
        )
        assertTrue(b.router.onGroupEvent(delivery))
        b.router.syncHistory()

        val recordedRows = b.db.chatAttachmentDao().getByMessage(msgWithMedia.id)
        assertEquals(1, recordedRows.size, "Historical kind:9 imeta tag must be recorded in ChatAttachment")
        val recorded = recordedRows.single()
        assertNull(recorded.epoch, "Historical imported attachments must record epoch = null")
        assertEquals(cipherHashHex, recorded.ciphertextSha256)
        assertEquals(ChatAttachment.State.PENDING, recorded.state)

        val importedKey = requireNotNull(b.router.importedAttachmentFileKey(chatId, cipherHashHex))
        assertContentEquals(fileKey, importedKey)

        val files = mutableMapOf<String, ByteArray>()
        val fetcher = AttachmentFetcher(
            seeder = object : TorrentSeeder {
                override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) = Unit
                override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>) = ""
                override suspend fun unseed(infoHashHex: String) = Unit
            },
            fetchTorrent = { _, _, _ -> },
            httpGet = { url -> if (url == blossomUrl) encrypted.ciphertext else null },
            readFile = { files[it] },
            writeFile = { path, bytes -> files[path] = bytes },
            directory = "/media-history",
            attachments = b.db.chatAttachmentDao(),
            torrentTimeout = 100.milliseconds,
            now = { Instant.fromEpochSeconds(now) },
        )
        val state = fetcher.fetch(
            recorded,
            FetchContext(
                sender = peer.pubKey.toHexKey(),
                members = listOf(peer.pubKey.toHexKey(), account.pubKey.toHexKey()),
                allowedLocatorKinds = setOf(MediaLocators.WEBTORRENT_V1, MediaLocators.BLOSSOM_V1),
                defaultBlossomEndpoints = emptyList(),
                keys = AttachmentKeys.Group(mediaSecrets = emptyList(), fileKeys = listOf(importedKey)),
                messageExpiresAt = null,
            ),
        )
        assertEquals(ChatAttachment.State.AVAILABLE, state)
        val refreshed = b.db.chatAttachmentDao().getByMessage(msgWithMedia.id).single()
        assertEquals(ChatAttachment.State.AVAILABLE, refreshed.state)
        val localPath = requireNotNull(refreshed.localPath)
        assertContentEquals(photo, files[localPath])

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun transientReadFaultInExportBuildDefersAndRetainsOwedHistoryUntilRetry() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "4e".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Read Fault Room")
        joinReceiverToChat(a, b, chatId)

        val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must survive export read fault", now - 30)
        seedWireMessage(a, chatId, msg, epoch = 1L)
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))

        // Inject a transient storage read failure during export build -> owed MUST remain durable!
        a.router.beforeLoadHistoryForExportHookForTest = { error("Simulated transient Room/blob read failure") }
        val status1 = a.router.syncHistory()
        assertTrue(status1.hasRecoveryError, "Transient export read error must surface recovery error")
        assertEquals(1, a.stores.work.load()?.owed?.size, "Transient export read error must never drop owed history")
        assertTrue(a.acked.filterIsInstance<GroupEvent>().isEmpty())

        // Clearing the read fault lets retry build, send, and import cleanly.
        a.router.beforeLoadHistoryForExportHookForTest = null
        val status2 = a.router.syncHistory()
        assertFalse(status2.hasRecoveryError)
        assertTrue(a.stores.work.load()?.owed.orEmpty().isEmpty())
        val delivered = a.acked.filterIsInstance<GroupEvent>()
        assertEquals(1, delivered.size)
        delivered.forEach { ev -> assertTrue(b.router.onGroupEvent(ev)) }
        b.router.syncHistory()
        assertEquals(listOf(msg.content), b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage.content })

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun outboundCapacityShortfallDefersWithoutAdvancingDeviceGroupMlsRatchet() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "4f".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Ratchet Guard Room")
        joinReceiverToChat(a, b, chatId)

        // Seed 10 x 4KB messages (~40KB) so inline HistoryBundles.split produces >= 2 bundles (fits under 8-bundle cap).
        val largePayload = "r".repeat(4_000)
        val seededIds = ArrayList<HexKey>(10)
        for (i in 0 until 10) {
            val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "ratchet-msg-$i-$largePayload", now - 200 + i)
            seedWireMessage(a, chatId, msg, epoch = 1L)
            seededIds += msg.id
        }

        // Fill 255 of 256 pending delivery slots so remainingSlots == 1 (< >=2 bundles required).
        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val fillerDeliveries = (0 until DeviceGroupStores.MAX_PENDING_HISTORY_DELIVERIES - 1).map { idx ->
            val fillerEvent = buildRumor(
                pubKey = a.owner,
                kind = 445,
                content = "filler-$idx",
                createdAt = now,
                tags = arrayOf(arrayOf("h", deviceGroupId)),
            )
            PendingHistoryDelivery(
                eventId = fillerEvent.id,
                chatNostrGroupId = chatId,
                relays = emptyList(),
                expiresAt = now + 3600L,
                eventJson = Event(
                    id = fillerEvent.id,
                    pubKey = fillerEvent.pubKey,
                    createdAt = fillerEvent.createdAt,
                    kind = fillerEvent.kind,
                    tags = fillerEvent.tags,
                    content = fillerEvent.content,
                    sig = "0".repeat(128),
                ).toJson(),
            )
        }
        a.stores.savePendingHistoryDeliveries(fillerDeliveries)
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))

        val mlsStateBefore = requireNotNull(a.stores.mls.load(deviceGroupId))
        a.allowAck = false
        val statusDeferred = a.router.syncHistory()
        val mlsStateAfter = requireNotNull(a.stores.mls.load(deviceGroupId))

        assertContentEquals(
            mlsStateBefore,
            mlsStateAfter,
            "Capacity deferral must check slot/byte budget BEFORE advancing the device-group MLS ratchet",
        )
        assertEquals(DeviceGroupStores.MAX_PENDING_HISTORY_DELIVERIES - 1, a.stores.loadPendingHistoryDeliveries().size)
        assertEquals(1, a.stores.work.load()?.owed?.size)
        assertEquals(1, statusDeferred.owedHistoryCount)

        // Remove the dummy pending entries, re-sync, and verify B decrypts all real bundles + subsequent device-group traffic.
        fillerDeliveries.forEach { a.stores.removePendingHistoryDelivery(it.eventId) }
        a.allowAck = true
        a.router.syncHistory()
        val realDeliveries = a.acked.filterIsInstance<GroupEvent>()
        assertTrue(realDeliveries.size >= 2, "Expected >=2 bundles for 40KB history")
        realDeliveries.forEach { ev -> assertTrue(b.router.onGroupEvent(ev)) }
        b.router.syncHistory()
        val importedIds = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).mapNotNull { it.chatMessage.marmotInnerEventId }.toSet()
        assertEquals(seededIds.toSet(), importedIds)

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun importedHistoricalAttachmentsExpireAndStopSeedingViaAttachmentSweeper() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "50".repeat(32)
        val device = HistoryDevice(account, now = now)
        createCurrentProfileRoom(device, chatId, "Attachment Sweep Room")
        ensureProfile(device.db, peer.pubKey.toHexKey())

        fun buildMediaMessage(content: String, createdAt: Long, fillByte: Byte, extraTags: Array<Array<String>> = emptyArray()): Event {
            val bytes = ByteArray(512) { fillByte }
            val enc = AttachmentCrypto.encryptForGroup(bytes, ByteArray(32) { fillByte }, "image/jpeg", "$content.jpg")
            val torrent = Torrents.build(enc.ciphertext, enc.ciphertextSha256)
            val imeta = enc.imetaTag(MediaLocators.forSending(torrent.infoHash, "https://blossom.example/${enc.ciphertextSha256.toHexKey()}"))
            return buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, content, createdAt, tags = arrayOf(imeta) + extraTags)
        }

        val expiringMsg = buildMediaMessage(
            content = "expiring-history-media",
            createdAt = now - 50,
            fillByte = 0x11,
            extraTags = arrayOf(arrayOf("expiration", (now + 10L).toString())),
        )
        val seedingMsg = buildMediaMessage(
            content = "seeding-history-media",
            createdAt = now - 40,
            fillByte = 0x22,
        )
        val outcome = MarmotHistoryImporter.importBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            events = listOf(expiringMsg, seedingMsg),
            importedAt = Instant.fromEpochSeconds(now),
        )
        assertEquals(2, outcome.importedMessages)

        // Simulate fetched/seeding historical rows + add one genuinely unsent queued outbound attachment (viewedAt = null).
        val expAtt = device.db.chatAttachmentDao().getByMessage(expiringMsg.id).single()
        val seedAtt = device.db.chatAttachmentDao().getByMessage(seedingMsg.id).single()
        device.db.chatAttachmentDao().upsert(
            expAtt.copy(localPath = "/media/files/exp", state = ChatAttachment.State.AVAILABLE, seedingEndsAt = Instant.fromEpochSeconds(now + 10L)),
        )
        device.db.chatAttachmentDao().upsert(
            seedAtt.copy(localPath = "/media/files/seed", state = ChatAttachment.State.AVAILABLE, seedingEndsAt = Instant.fromEpochSeconds(now + 5L)),
        )

        val unsentOutboundMsg = buildMediaMessage("unsent-outbound", createdAt = now - 5, fillByte = 0x33)
        device.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = unsentOutboundMsg.id,
                publicKey = device.owner,
                chatRoomId = chatId,
                kind = ChatEvent.KIND,
                tags = unsentOutboundMsg.tags,
                content = unsentOutboundMsg.content,
                marmotGroupEventId = null,
                createdAt = Instant.fromEpochSeconds(now - 5),
                viewedAt = null,
            ),
        )
        val unsentAtt = mobi.giza.compose.nostr.media.AttachmentRecords.fromGroupMessage(
            messageEventId = unsentOutboundMsg.id,
            chatRoomId = chatId,
            tags = unsentOutboundMsg.tags,
            epoch = 1L,
            sentAt = Instant.fromEpochSeconds(now - 5),
            messageExpiresAt = Instant.fromEpochSeconds(now + 5L),
        ).single().copy(isOwn = true, seedingEndsAt = Instant.fromEpochSeconds(now + 5L))
        device.db.chatAttachmentDao().upsert(unsentAtt)

        val deletedFiles = mutableListOf<String>()
        val stoppedTorrents = mutableListOf<String>()
        val sweeper = AttachmentSweeper(
            attachments = device.db.chatAttachmentDao(),
            directory = "/media",
            deleteFile = { deletedFiles += it },
            deleteBlossom = { _, _, _ -> true },
            stopTorrent = { stoppedTorrents += it },
            cleanups = device.db.mediaCleanupDao(),
        )
        val swept = sweeper.sweep(Instant.fromEpochSeconds(now + 20L))

        assertEquals(1, swept.expired, "Expired imported historical attachment must be swept, not treated as UNSENT")
        assertEquals(1, swept.stoppedSeeding, "Seeding-ended imported historical attachment must stop seeding, not treated as UNSENT")
        assertTrue(device.db.chatAttachmentDao().getByMessage(expiringMsg.id).isEmpty())
        val updatedSeedAtt = device.db.chatAttachmentDao().getByMessage(seedingMsg.id).single()
        assertNull(updatedSeedAtt.seedingEndsAt)
        assertEquals("/media/files/seed", updatedSeedAtt.localPath)
        assertTrue(deletedFiles.containsAll(listOf("/media/${expAtt.ciphertextSha256}", "/media/files/exp", "/media/${seedAtt.ciphertextSha256}")))
        assertEquals(2, stoppedTorrents.size)
        // Genuinely unsent queued outbound attachment remains protected as UNSENT.
        assertEquals(1, device.db.chatAttachmentDao().getByMessage(unsentOutboundMsg.id).size)

        device.closeDb()
    }

    @Test
    fun disablingLinkPreviewsPreservesOwnImportedHistoricalMessagesAndDependents() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val chatId = "51".repeat(32)
        val device = HistoryDevice(account, now = now)
        createCurrentProfileRoom(device, chatId, "Link Preview History Room")

        val previewTag = arrayOf(LinkPreviews.TAG, "https://example.com/article", "Title", "Description")
        val ownHistMsg = buildRumor(device.owner, ChatEvent.KIND, "https://example.com/article", now - 100, tags = arrayOf(previewTag))
        val ownHistReply = buildRumor(device.owner, ChatEvent.KIND, "reply to own history", now - 90, tags = arrayOf(arrayOf("e", ownHistMsg.id, "", "reply")))
        val ownHistReaction = buildRumor(device.owner, ReactionEvent.KIND, "👍", now - 80, tags = arrayOf(arrayOf("e", ownHistMsg.id)))
        MarmotHistoryImporter.importBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            events = listOf(ownHistMsg, ownHistReply, ownHistReaction),
            importedAt = Instant.fromEpochSeconds(now),
        )

        // Add one genuinely queued unsent own message with a link-preview tag to verify queued stripping still works.
        val queuedUnsent = buildRumor(device.owner, ChatEvent.KIND, "https://example.com/queued", now - 10, tags = arrayOf(previewTag))
        device.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = queuedUnsent.id,
                publicKey = device.owner,
                chatRoomId = chatId,
                kind = ChatEvent.KIND,
                tags = queuedUnsent.tags,
                content = queuedUnsent.content,
                marmotGroupEventId = null,
                createdAt = Instant.fromEpochSeconds(now - 10),
                viewedAt = null,
            ),
        )
        device.db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = device.owner,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = queuedUnsent.id,
                chatRoomId = chatId,
                content = queuedUnsent.content,
                messageType = ChatMessage.TYPE_MESSAGE,
                createdAt = Instant.fromEpochSeconds(now - 10),
                viewedAt = null,
            ),
        )

        val settingsStore = LinkPreviewSettingsStore(device.db)
        settingsStore.setGenerate(device.owner, false)

        // Own imported historical message + dependents MUST remain intact with original IDs and tags.
        val preservedInner = requireNotNull(device.db.marmotInnerEventDao().getById(ownHistMsg.id))
        assertTrue(LinkPreviewSettingsStore.hasPreviewTag(preservedInner.tags))
        assertNotNull(device.db.marmotInnerEventDao().getById(ownHistReply.id))
        assertNotNull(device.db.marmotInnerEventDao().getById(ownHistReaction.id))
        val preservedMsg = requireNotNull(device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, ownHistMsg.id))
        assertEquals(ownHistMsg.id, preservedMsg.marmotInnerEventId)
        val preservedReply = requireNotNull(device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, ownHistReply.id))
        assertEquals(ownHistMsg.id, preservedReply.replyToEventId)
        assertEquals(ownHistMsg.id, device.db.chatReactionDao().getByChatRoomId(chatId).single().targetEventId)

        // Calling stripQueuedMarmotInnerEventInTx directly on the imported row must also no-op.
        settingsStore.stripQueuedMarmotInnerEventInTx(preservedInner)
        assertNotNull(device.db.marmotInnerEventDao().getById(ownHistMsg.id))

        // Meanwhile the genuinely queued unsent outbound row (`viewedAt == null`) was stripped & rekeyed.
        assertNull(device.db.marmotInnerEventDao().getById(queuedUnsent.id))
        val queuedAfter = device.db.marmotInnerEventDao().getByChatRoomAndKinds(chatId, listOf(ChatEvent.KIND))
            .firstOrNull { it.content == queuedUnsent.content }
        assertNotNull(queuedAfter)
        assertFalse(LinkPreviewSettingsStore.hasPreviewTag(queuedAfter.tags))

        device.closeDb()
    }

    @Test
    fun oversizedSingleEventReconcilesOmissionsAndDefersZeroDeliveryExport() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "52".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Oversized Reconcile Room")
        joinReceiverToChat(a, b, chatId)

        val chatMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val suite = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
        val inlineMax = HistoryBundles.inlineMaxPlaintext(suite)

        // Single event exceeding inlineMaxPlaintext cannot fit inline: without Blossom uploader,
        // export must NEVER delete owed history with 0 deliveries + truncated=false.
        val oversizedMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Z".repeat(inlineMax + 512), now - 50)
        seedWireMessage(a, chatId, oversizedMsg, epoch = 1L)
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))

        val statusDeferred = a.router.syncHistory()
        assertEquals(1, a.stores.work.load()?.owed?.size, "Oversized non-empty history producing 0 inline bundles must defer owed")
        assertTrue(statusDeferred.hasIncompleteHistory)
        assertTrue(chatId in statusDeferred.incompleteHistoryChatIds)
        assertTrue(a.acked.filterIsInstance<GroupEvent>().isEmpty())

        // With Blossom uploader configured, the inline omission triggers Blossom offload and B imports cleanly!
        val uploaded = mutableMapOf<String, ByteArray>()
        a.groups.historyBlobUploader = { ciphertext ->
            val url = "https://blossom.example/${HistoryDelivery.hash(ciphertext).toHexKey()}"
            uploaded[url] = ciphertext
            listOf("https://blossom.example")
        }
        b.groups.historyBlobFetcher = { blobUrl, _ -> uploaded[blobUrl] }

        val statusOffloaded = a.router.syncHistory()
        assertTrue(a.stores.work.load()?.owed.orEmpty().isEmpty())
        assertFalse(statusOffloaded.hasIncompleteHistory)
        val delivered = a.acked.filterIsInstance<GroupEvent>()
        assertEquals(1, delivered.size)
        delivered.forEach { ev -> assertTrue(b.router.onGroupEvent(ev)) }
        b.router.syncHistory()
        assertEquals(listOf(oversizedMsg.content), b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).map { it.chatMessage.content })
        assertTrue(HistoryBundles.split(chatMlsId, listOf(HistoryEvent(oversizedMsg, epoch = 1L)), inlineMax).isEmpty())

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun wirePerItemRetentionDistinguishesNonExpiringZeroFromDestinationRoomTtl() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "53".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Retention Export Room")

        val permanentMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Confirmed permanent history", now - 200)
        val expiringMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Explicit TTL history", now - 100)
        seedWireMessage(a, chatId, permanentMsg, epoch = 1L, expiresAt = null)
        seedWireMessage(a, chatId, expiringMsg, epoch = 1L, expiresAt = Instant.fromEpochSeconds(now + 400L))

        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
        a.router.syncHistory()

        val delivered = a.acked.filterIsInstance<GroupEvent>()
        assertEquals(1, delivered.size)

        // B has not joined chatId yet, so onGroupEvent retains keptDelivery on disk for wire inspection.
        assertTrue(b.router.onGroupEvent(delivered.single()))
        val keptDelivery = requireNotNull(b.stores.work.load()?.kept?.singleOrNull())
        val parsedContent = requireNotNull(HistoryDelivery.parse(keptDelivery.content))
        val parsedBundle = requireNotNull(
            HistoryBundles.parse(
                requireNotNull(HistoryBundles.decrypt(parsedContent.bundle!!, keptDelivery.key)).decodeToString(),
                parsedContent.chat,
                now,
            ),
        )
        val permanentWire = parsedBundle.events.first { it.event.id == permanentMsg.id }
        val expiringWire = parsedBundle.events.first { it.event.id == expiringMsg.id }
        assertEquals(0L, permanentWire.retention, "Export must encode confirmed non-expiring items as retention=0L")
        assertEquals(500L, expiringWire.retention)

        // Join B to chatId and verify MarmotHistoryImporter.importHistoryEventsBatch with destination room TTL = 50s
        // keeps permanentWire non-expiring (expiresAt == null) while preserving expiringWire's wire expiry!
        joinReceiverToChat(a, b, chatId)
        val outcome = MarmotHistoryImporter.importHistoryEventsBatch(
            database = b.db,
            ownerPublicKey = b.owner,
            nostrGroupId = chatId,
            historyEvents = parsedBundle.events,
            importedAt = Instant.fromEpochSeconds(now),
            retentionSeconds = 50L,
        )
        assertEquals(2, outcome.importedMessages)
        val importedPerm = requireNotNull(b.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, permanentMsg.id))
        val importedExp = requireNotNull(b.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, expiringMsg.id))
        assertNull(importedPerm.expiresAt, "Confirmed wire non-expiring message (retention=0L) must ignore destination room TTL")
        assertEquals(Instant.fromEpochSeconds(now + 400L), importedExp.expiresAt)

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun removeMessagesCanonicalDeletesMessagesReactionsAttachmentsAndMetaAtomically() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "54".repeat(32)
        val device = HistoryDevice(account, now = now)
        createCurrentProfileRoom(device, chatId, "Canonical Remove Room")
        ensureProfile(device.db, peer.pubKey.toHexKey())

        val enc = AttachmentCrypto.encryptForGroup(ByteArray(256) { 7 }, ByteArray(32) { 7 }, "image/jpeg", "rm.jpg")
        val torrent = Torrents.build(enc.ciphertext, enc.ciphertextSha256)
        val imeta = enc.imetaTag(MediaLocators.forSending(torrent.infoHash, "https://blossom.example/${enc.ciphertextSha256.toHexKey()}"))
        val expiredMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must be removed cleanly", now - 300, tags = arrayOf(imeta))
        val reactionToRemoved = buildRumor(peer.pubKey.toHexKey(), ReactionEvent.KIND, "🔥", now - 250, tags = arrayOf(arrayOf("e", expiredMsg.id)))

        MarmotHistoryImporter.importBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            events = listOf(expiredMsg, reactionToRemoved),
            importedAt = Instant.fromEpochSeconds(now - 200),
        )
        device.stores.recordHistoryEventMeta(chatId, expiredMsg.id, epoch = 1L, expiresAt = now - 10L)

        // Attach preview/reaction + mark attachment AVAILABLE before removeMessages runs.
        val att = device.db.chatAttachmentDao().getByMessage(expiredMsg.id).single()
        device.db.chatAttachmentDao().upsert(att.copy(localPath = "/media/files/rm", state = ChatAttachment.State.AVAILABLE))
        assertEquals(1, device.db.chatReactionDao().getByChatRoomId(chatId).size)

        device.messageStore.removeMessages(chatId, setOf(expiredMsg.id))

        val innerAfter = requireNotNull(device.db.marmotInnerEventDao().getById(expiredMsg.id))
        assertNotNull(innerAfter.deletedAt)
        assertEquals("", innerAfter.content)
        val msgAfter = requireNotNull(device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, expiredMsg.id))
        assertNotNull(msgAfter.deletedAt)
        assertEquals("", msgAfter.content)
        assertTrue(device.db.chatReactionDao().getByChatRoomId(chatId).isEmpty())
        assertTrue(device.messageStore.loadMessages(chatId).isEmpty(), "Removed messages must never re-export")
        assertFalse(expiredMsg.id in device.stores.loadHistoryGroupMeta(chatId).epochs)

        val deletedFiles = mutableListOf<String>()
        val sweeper = AttachmentSweeper(
            attachments = device.db.chatAttachmentDao(),
            directory = "/media",
            deleteFile = { deletedFiles += it },
            deleteBlossom = { _, _, _ -> true },
            stopTorrent = null,
            cleanups = device.db.mediaCleanupDao(),
        )
        val swept = sweeper.sweep(Instant.fromEpochSeconds(now))
        assertEquals(1, swept.expired, "Attachment for removed historical message must be marked expired and swept")
        assertTrue(device.db.chatAttachmentDao().getByMessage(expiredMsg.id).isEmpty())

        device.closeDb()
    }

    @Test
    fun recordExpiryRollsBackAtomicallyAndPropagatesFailure() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "55".repeat(32)
        val device = HistoryDevice(account, now = now)
        createCurrentProfileRoom(device, chatId, "Atomic Meta Room")

        val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Atomic metadata target", now - 30)
        seedWireMessage(device, chatId, msg, epoch = 1L, expiresAt = null)

        device.stores.beforeHistoryMetaWriteHookForTest = { error("Simulated metadata failure") }
        assertFailsWith<IllegalStateException> {
            device.messageStore.recordExpiry(chatId, msg.id, now + 120L)
        }
        assertNull(
            device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, msg.id)?.expiresAt,
            "Failed metadata write must roll back ChatMessage.expiresAt atomically",
        )
        assertNull(device.stores.loadHistoryGroupMeta(chatId).expiries[msg.id])

        device.stores.beforeHistoryMetaWriteHookForTest = null
        device.messageStore.recordExpiry(chatId, msg.id, now + 120L)
        assertEquals(
            Instant.fromEpochSeconds(now + 120L),
            device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, msg.id)?.expiresAt,
        )
        assertEquals(now + 120L, device.stores.loadHistoryGroupMeta(chatId).expiries[msg.id])

        device.closeDb()
    }

    @Test
    fun failedCapSizedWorkSavePreservesEvictedKeptDeliveryAcrossSmallerSubsequentSave() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-failed-cap-eviction").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "56".repeat(32)
        val a = HistoryDevice(account, now = now)
        val aMlsId: HexKey

        run {
            val b = HistoryDevice(account, now = now, db = openFileDb(dir))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Cap Eviction Room")
            aMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()

            // Fill WORK.kept on disk to exact MAX_KEPT_DELIVERIES (256), with K0 at index 0.
            val firstMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "k0-must-survive", now - 500)
            val d0 = sendDirectHistoryBundle(a, b, aMlsId, listOf(HistoryEvent(firstMsg, epoch = 1L)))
            assertTrue(b.router.onGroupEvent(d0))
            val baseWork = requireNotNull(b.stores.work.load())
            val senderSlot = a.groups.trust().ownSlot
            val recipientSlot = b.groups.trust().ownSlot
            val roster = requireNotNull(a.groups.roster())
            val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
            val suite = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
            val historyKey = requireNotNull(roster.device(recipientSlot)?.historyKey).hexToByteArray()

            val fullKept = baseWork.kept.toMutableList()
            for (i in 1 until MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES) {
                val he = HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "k-$i", now - 400 + i), epoch = 1L)
                val pt = HistoryBundles.encode(aMlsId, he.position, he.position, listOf(he)).encodeToByteArray()
                val (k, ct) = HistoryBundles.encrypt(pt)
                val h = HistoryDelivery.hash(ct)
                val sealed = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, aMlsId, k, h, suite)
                fullKept += DeviceGroupWork.KeptDelivery(HistoryDelivery(senderSlot, recipientSlot, aMlsId, sealed, ct, null).content(), k, h, now)
            }
            b.stores.work.save(baseWork.copy(kept = fullKept))
            val k0Hash = fullKept.first().hash.toHexKey()

            // Step 1: Fail a cap-sized (256) save that evicts K0 and adds K256 at the end.
            val he256 = HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "k-256", now - 50), epoch = 1L)
            val pt256 = HistoryBundles.encode(aMlsId, he256.position, he256.position, listOf(he256)).encodeToByteArray()
            val (k256, ct256) = HistoryBundles.encrypt(pt256)
            val h256 = HistoryDelivery.hash(ct256)
            val sealed256 = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, aMlsId, k256, h256, suite)
            val entry256 = DeviceGroupWork.KeptDelivery(HistoryDelivery(senderSlot, recipientSlot, aMlsId, sealed256, ct256, null).content(), k256, h256, now)
            val capWorkEvictingK0 = baseWork.copy(kept = fullKept.drop(1) + entry256)

            b.stores.beforeWorkSaveHookForTest = { error("Simulated failure on cap-sized eviction save") }
            assertFailsWith<IllegalStateException> {
                b.stores.work.save(capWorkEvictingK0)
            }

            // Step 2: Clear hook and save a smaller (<256) snapshot (e.g., partial import removed K200..K256).
            b.stores.beforeWorkSaveHookForTest = null
            val smallerAfterPartialImport = baseWork.copy(kept = fullKept.drop(1).take(100))
            b.stores.work.save(smallerAfterPartialImport)

            // K0 MUST have been moved into kept_history_overflow:*, while imported K101..K255 were NOT overflowed.
            val overflowHashes = b.stores.loadKeptHistoryOverflow().map { it.hash.toHexKey() }
            assertEquals(listOf(k0Hash), overflowHashes)

            b.closeDb()
        }
        a.closeDb()
    }

    @Test
    fun liveInboundReactionsEditsDeletionsInDisappearingRoomRecordHistoryMetaAndExportRetention() = runBlocking<Unit> {
        val account = KeyPair()
        val peerKeys = KeyPair()
        val now = TimeUtils.now()
        val chatId = "61".repeat(32)
        val a = HistoryDevice(account, now = now, bindDbEngine = true)
        val aSibling = HistoryDevice(account, now = now)
        val peer = HistoryDevice(peerKeys, now = now)
        linkDevices(a, aSibling)
        createCurrentProfileRoom(a, chatId, "Disappearing Live Reactions")
        ensureProfile(a.db, peer.owner)
        a.manager.setMessageRetention(chatId, 300uL, listOf(NormalizedRelayUrl("wss://relay.invalid")))
        joinReceiverToChat(a, peer, chatId)

        suspend fun deliverLiveFromPeer(rumor: Event): GroupEvent {
            val outbound = peer.manager.buildGroupMessage(chatId, rumor)
            val groupEvent = outbound.signedEvent
            val nostrEvent = NostrEvent(
                id = groupEvent.id,
                pubKey = groupEvent.pubKey,
                kind = groupEvent.kind,
                tags = groupEvent.tags,
                content = groupEvent.content,
                sig = groupEvent.sig,
                createdAt = Instant.fromEpochSeconds(groupEvent.createdAt),
            )
            a.db.nostrDao().storeNostrEvent(nostrEvent, "wss://relay.invalid", emptyList(), 0, a.keys)
            return groupEvent
        }

        val baseMsg = buildRumor(peer.owner, ChatEvent.KIND, "Base message", now - 20)
        val editRumor = buildRumor(peer.owner, MarmotAppEvent.KIND_EDIT, "Edited message", now - 15, arrayOf(arrayOf("e", baseMsg.id)))
        val rxnRetracted = buildRumor(peer.owner, ReactionEvent.KIND, "🔥", now - 10, arrayOf(arrayOf("e", baseMsg.id)))
        val rxnKept = buildRumor(peer.owner, ReactionEvent.KIND, "👍", now - 8, arrayOf(arrayOf("e", baseMsg.id)))
        val delRumor = buildRumor(peer.owner, DeletionRequestEvent.KIND, "", now - 5, arrayOf(arrayOf("e", rxnRetracted.id)))

        val baseOuter = deliverLiveFromPeer(baseMsg)
        val editOuter = deliverLiveFromPeer(editRumor)
        val rxnRetractedOuter = deliverLiveFromPeer(rxnRetracted)
        val rxnKeptOuter = deliverLiveFromPeer(rxnKept)
        val delOuter = deliverLiveFromPeer(delRumor)

        val expectedEpoch = requireNotNull(a.manager.groupManager.getGroup(chatId)).epoch
        val meta = a.stores.loadHistoryGroupMeta(chatId)
        for ((rumor, outer) in listOf(
            baseMsg to baseOuter,
            editRumor to editOuter,
            rxnKept to rxnKeptOuter,
            delRumor to delOuter,
        )) {
            assertEquals(expectedEpoch, meta.epochs[rumor.id], "Live inbound kind=${rumor.kind} must record epoch in history_meta")
            assertNotNull(outer.expiration(), "Disappearing room outer GroupEvent must carry NIP-40 expiration")
            assertEquals(outer.expiration(), meta.expiries[rumor.id], "Live inbound kind=${rumor.kind} must record outer expiration in history_meta")
        }

        // Export to sibling and confirm non-zero wire retention & expected epoch are preserved on edit/reaction/deletion.
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, aSibling.groups.trust().ownSlot, now)))
        a.router.syncHistory()

        val delivered = a.acked.filterIsInstance<GroupEvent>().last()
        assertTrue(aSibling.router.onGroupEvent(delivered))
        val kept = requireNotNull(aSibling.stores.work.load()?.kept?.singleOrNull())
        val content = requireNotNull(HistoryDelivery.parse(kept.content))
        val parsed = requireNotNull(
            HistoryBundles.parse(
                requireNotNull(HistoryBundles.decrypt(content.bundle!!, kept.key)).decodeToString(),
                content.chat,
                now,
            ),
        )
        for (id in listOf(editRumor.id, rxnKept.id, delRumor.id)) {
            val item = parsed.events.first { it.event.id == id }
            assertEquals(expectedEpoch, item.epoch)
            assertTrue((item.retention ?: 0L) > 0L, "Disappearing inbound kind=${item.event.kind} must export non-0L retention")
        }

        a.closeDb()
        aSibling.closeDb()
        peer.closeDb()
    }

    @Test
    fun outboundStrippedLinkPreviewInDisappearingRoomRecordsHistoryMetaUnderEffectiveId() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val chatId = "62".repeat(32)
        val a = HistoryDevice(account, now = now, bindDbEngine = true)
        createCurrentProfileRoom(a, chatId, "Outbound LinkPreview Room")
        a.manager.setMessageRetention(chatId, 300uL, listOf(NormalizedRelayUrl("wss://relay.invalid")))
        LinkPreviewSettingsStore(a.db).setGenerate(a.owner, false)

        val previewTag = arrayOf(LinkPreviews.TAG, "https://example.com")
        val initialTags = arrayOf(previewTag)
        val originalRumor = buildRumor(a.owner, ChatEvent.KIND, "See https://example.com", now - 10, initialTags)
        val strippedTags = LinkPreviewSettingsStore.stripPreviewTags(initialTags)
        val expectedEffectiveId = LinkPreviewSettingsStore.strippedRumorId(
            pubKey = a.owner,
            createdAt = originalRumor.createdAt - 1L,
            kind = ChatEvent.KIND,
            tags = strippedTags,
            content = originalRumor.content,
        )
        assertFalse(expectedEffectiveId == originalRumor.id)

        val createdAtInstant = Instant.fromEpochSeconds(originalRumor.createdAt)
        val queuedInner = MarmotInnerEvent(
            id = originalRumor.id,
            publicKey = a.owner,
            chatRoomId = chatId,
            kind = ChatEvent.KIND,
            tags = initialTags,
            content = originalRumor.content,
            marmotGroupEventId = null,
            directMessageRecipientPublicKey = null,
            createdAt = createdAtInstant,
            updatedAt = createdAtInstant,
            savedAt = createdAtInstant,
        )
        a.db.marmotInnerEventDao().upsert(queuedInner)

        val localChatRoom = requireNotNull(a.db.chatRoomDao().findChatRoomById(chatId))
        val mlsGroup = requireNotNull(a.manager.groupManager.getGroup(chatId))
        val sentOuter = a.db.marmotOutboundDao().encryptAndSendMarmotInnerEvent(
            localChatRoom = localChatRoom,
            mlsGroup = mlsGroup,
            marmotInnerEvent = queuedInner,
            senderPublicKey = a.owner,
        )

        val meta = a.stores.loadHistoryGroupMeta(chatId)
        assertEquals(mlsGroup.epoch, meta.epochs[expectedEffectiveId])
        assertNotNull(sentOuter.expiration())
        assertEquals(sentOuter.expiration(), meta.expiries[expectedEffectiveId])
        assertNull(meta.epochs[originalRumor.id], "Deleted pre-strip ID must not pollute history_meta")
        assertNull(meta.expiries[originalRumor.id])

        a.closeDb()
    }

    @Test
    fun overflowImportPreservesConfirmedZeroRetentionAndDefersOnTransientEpochError() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-overflow-retention").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "63".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now, db = openFileDb(dir))
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Overflow Zero Retention Room")
        a.manager.setMessageRetention(chatId, 60uL, listOf(NormalizedRelayUrl("wss://relay.invalid")))
        joinReceiverToChat(a, b, chatId)

        val permMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Permanent overflow item", now - 30)
        val expMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Expiring overflow item", now - 20)
        val overflowBundle = listOf(
            HistoryEvent(event = permMsg, epoch = 2L, retention = 0L),
            HistoryEvent(event = expMsg, epoch = 2L, retention = 120L),
        )
        val aMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
        val senderSlot = a.groups.trust().ownSlot
        val recipientSlot = b.groups.trust().ownSlot
        val roster = requireNotNull(a.groups.roster())
        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val suite = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
        val historyKey = requireNotNull(roster.device(recipientSlot)?.historyKey).hexToByteArray()

        val plaintext = HistoryBundles.encode(
            aMlsId,
            overflowBundle.first().position,
            overflowBundle.last().position,
            overflowBundle,
        ).encodeToByteArray()
        val (bundleKey, bundleCt) = HistoryBundles.encrypt(plaintext)
        val bundleHash = HistoryDelivery.hash(bundleCt)
        val sealed = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, aMlsId, bundleKey, bundleHash, suite)
        val overflowDelivery = DeviceGroupWork.KeptDelivery(
            HistoryDelivery(senderSlot, recipientSlot, aMlsId, sealed, bundleCt, null).content(),
            bundleKey,
            bundleHash,
            now,
        )

        // Force overflow out of WORK.kept (256 fillers + target overflow) then trigger transient recordEpoch error.
        val filler = List(MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES + 1) { idx ->
            if (idx == 0) {
                overflowDelivery
            } else {
                val fillerHe = HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "fill-$idx", now - 400 + idx), epoch = 1L)
                val pt = HistoryBundles.encode(aMlsId, fillerHe.position, fillerHe.position, listOf(fillerHe)).encodeToByteArray()
                val (k, ct) = HistoryBundles.encrypt(pt)
                val h = HistoryDelivery.hash(ct)
                val s = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, aMlsId, k, h, suite)
                DeviceGroupWork.KeptDelivery(HistoryDelivery(senderSlot, recipientSlot, aMlsId, s, ct, null).content(), k, h, now)
            }
        }
        val baseWork = b.stores.work.load() ?: DeviceGroupWork()
        b.stores.work.save(baseWork.copy(kept = filler.take(MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES)))
        b.stores.work.save(baseWork.copy(kept = filler.drop(1)))
        assertEquals(listOf(bundleHash.toHexKey()), b.stores.loadKeptHistoryOverflow().map { it.hash.toHexKey() })

        // Attempt 1: transient failure writing epoch/history_meta -> must keep overflow blob for retry!
        b.stores.beforeHistoryMetaWriteHookForTest = { error("Simulated transient epoch write fault") }
        b.router.syncHistory()
        assertEquals(1, b.stores.loadKeptHistoryOverflow().size, "Overflow blob must stay durable on epoch metadata write failure")

        // Attempt 2: retry succeeds cleanly; retention=0L stays non-expiring while retention=120L preserves TTL.
        b.stores.beforeHistoryMetaWriteHookForTest = null
        b.router.syncHistory()
        assertTrue(b.stores.loadKeptHistoryOverflow().isEmpty())
        val importedPerm = requireNotNull(b.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, permMsg.id))
        val importedExp = requireNotNull(b.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, expMsg.id))
        assertNull(importedPerm.expiresAt, "Overflow import with retention=0L must stay non-expiring even in disappearing room")
        assertEquals(Instant.fromEpochSeconds(expMsg.createdAt + 120L), importedExp.expiresAt)
        val bMeta = b.stores.loadHistoryGroupMeta(chatId)
        assertEquals(2L, bMeta.epochs[permMsg.id])
        assertNull(bMeta.expiries[permMsg.id])
        assertEquals(expMsg.createdAt + 120L, bMeta.expiries[expMsg.id])

        b.closeDb()
        a.closeDb()
    }

    @Test
    fun stagedEncryptionPreventsSkippedRatchetOnBuildAndCommitFailureAndRollsBackTruncatedFlag() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-staged-ratchet").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "64".repeat(32)
        val deviceGroupId: HexKey
        val aMlsId: HexKey
        val b = HistoryDevice(account, now = now)

        val genBefore: Int
        val totalSeeded = 40
        val msgs = (0 until totalSeeded).map { idx ->
            buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Staged message #$idx " + "Z".repeat(16_000), now - 500 + idx)
        }
        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            linkDevices(a, b)
            createCurrentProfileRoom(a, chatId, "Staged Ratchet Room")
            joinReceiverToChat(a, b, chatId)
            deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
            aMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
            msgs.forEach { msg -> seedWireMessage(a, chatId, msg, epoch = 1L) }

            val work = a.stores.work.load() ?: DeviceGroupWork()
            a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))
            genBefore = a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration ?: 0

            // Fault 1: mid-build failure after bundle 0 already encrypted on staged store.
            a.router.beforeBuildHistoryDeliveryHookForTest = { idx, _ ->
                if (idx == 1) error("Simulated mid-build failure after bundle 0")
            }
            a.router.syncHistory()
            assertEquals(
                genBefore,
                a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration ?: 0,
                "Mid-build failure must never advance live MLS sender ratchet",
            )
            assertEquals(
                genBefore,
                a.stores.mls.loadSenderRatchet(deviceGroupId)?.let { com.vitorpamplona.mls.group.OwnSenderRatchet.decodeTlsOrNull(it)?.applicationGeneration } ?: 0,
            )
            assertFalse(a.stores.loadHistoryGroupMeta(chatId).exportTruncated)

            // Fault 2: SQLite atomic commit rollback after all bundles built (also verifies exportTruncated rollback).
            a.router.beforeBuildHistoryDeliveryHookForTest = null
            a.stores.beforeAtomicDeliveryCommitHookForTest = { error("Simulated atomic commit failure") }
            a.router.syncHistory()
            assertEquals(
                genBefore,
                a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration ?: 0,
                "Atomic commit rollback must leave live MLS sender ratchet unchanged",
            )
            assertEquals(
                genBefore,
                a.stores.mls.loadSenderRatchet(deviceGroupId)?.let { com.vitorpamplona.mls.group.OwnSenderRatchet.decodeTlsOrNull(it)?.applicationGeneration } ?: 0,
            )
            assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
            assertFalse(a.stores.loadHistoryGroupMeta(chatId).exportTruncated, "exportTruncated must roll back atomically with owed removal")

            a.closeDb()
        }

        // Cold restart after failures: receiver decrypts EVERY delivered bundle with zero skipped generations.
        val deliveredGroups: List<GroupEvent>
        run {
            val a = HistoryDevice(account, now = now + 5, db = openFileDb(dirA))
            a.engine.ensureRestored()
            deliveredGroups = a.acked.filterIsInstance<GroupEvent>()
            assertTrue(deliveredGroups.size >= 2, "Expected multi-bundle export, got ${deliveredGroups.size}")
            assertEquals(
                genBefore + deliveredGroups.size,
                a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration ?: 0,
            )
            assertTrue(a.stores.loadHistoryGroupMeta(chatId).exportTruncated, "Truncated export must commit exportTruncated atomically")
            a.closeDb()
        }

        for (ge in deliveredGroups) {
            assertTrue(b.router.onGroupEvent(ge), "Receiver must decrypt every bundle cleanly with zero skipped ratchet generations")
        }
        b.router.syncHistory()
        val importedCount = b.db.chatMessageDao().getChatMessagesByChatRoomId(chatId).size
        assertTrue(importedCount in 1..totalSeeded, "Expected imported truncated history in 1..$totalSeeded, got $importedCount")

        b.closeDb()
    }

    @Test
    fun consecutiveCapAndSmallerFailedWorkSavesPreserveEvictedKeptDelivery() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-consecutive-cap-fail").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "65".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now, db = openFileDb(dir))
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Consecutive Cap Failure Room")
        val aMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()

        val firstMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "k0-consecutive", now - 500)
        val d0 = sendDirectHistoryBundle(a, b, aMlsId, listOf(HistoryEvent(firstMsg, epoch = 1L)))
        assertTrue(b.router.onGroupEvent(d0))
        val baseWork = requireNotNull(b.stores.work.load())
        val senderSlot = a.groups.trust().ownSlot
        val recipientSlot = b.groups.trust().ownSlot
        val roster = requireNotNull(a.groups.roster())
        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val suite = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)).cipherSuite
        val historyKey = requireNotNull(roster.device(recipientSlot)?.historyKey).hexToByteArray()

        val fullKept = baseWork.kept.toMutableList()
        for (i in 1 until MarmotDeviceGroupManager.MAX_KEPT_DELIVERIES) {
            val he = HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "k-$i", now - 400 + i), epoch = 1L)
            val pt = HistoryBundles.encode(aMlsId, he.position, he.position, listOf(he)).encodeToByteArray()
            val (k, ct) = HistoryBundles.encrypt(pt)
            val h = HistoryDelivery.hash(ct)
            val s = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, aMlsId, k, h, suite)
            fullKept += DeviceGroupWork.KeptDelivery(HistoryDelivery(senderSlot, recipientSlot, aMlsId, s, ct, null).content(), k, h, now)
        }
        b.stores.work.save(baseWork.copy(kept = fullKept))
        val k0Hash = fullKept.first().hash.toHexKey()

        val he256 = HistoryEvent(buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "k-256", now - 50), epoch = 1L)
        val pt256 = HistoryBundles.encode(aMlsId, he256.position, he256.position, listOf(he256)).encodeToByteArray()
        val (k256, ct256) = HistoryBundles.encrypt(pt256)
        val h256 = HistoryDelivery.hash(ct256)
        val s256 = HistoryDelivery.seal(historyKey, senderSlot, recipientSlot, aMlsId, k256, h256, suite)
        val entry256 = DeviceGroupWork.KeptDelivery(HistoryDelivery(senderSlot, recipientSlot, aMlsId, s256, ct256, null).content(), k256, h256, now)

        // Fail #1 (cap-sized = 256, evicts K0), then Fail #2 (smaller = 100), then Succeed #3 (smaller = 80).
        b.stores.beforeWorkSaveHookForTest = { error("Fail 1: cap save") }
        assertFailsWith<IllegalStateException> {
            b.stores.work.save(baseWork.copy(kept = fullKept.drop(1) + entry256))
        }
        b.stores.beforeWorkSaveHookForTest = { error("Fail 2: smaller save") }
        assertFailsWith<IllegalStateException> {
            b.stores.work.save(baseWork.copy(kept = fullKept.drop(1).take(100)))
        }
        b.stores.beforeWorkSaveHookForTest = null
        b.stores.work.save(baseWork.copy(kept = fullKept.drop(1).take(80)))

        val overflowHashes = b.stores.loadKeptHistoryOverflow().map { it.hash.toHexKey() }
        assertEquals(listOf(k0Hash), overflowHashes)

        b.closeDb()
        a.closeDb()
    }

    @Test
    fun shardedOverflowAttachmentKeysScaleWithoutTrimmingAndPersistBeforeImport() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-sharded-att-keys").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "66".repeat(32)
        val b = HistoryDevice(account, now = now, db = openFileDb(dir))
        val a = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Sharded Keys Room")
        joinReceiverToChat(a, b, chatId)

        // Store 4,105 keys (> prior 4096 silent cap) and confirm oldest & newest survive preflightRecovery.
        val totalKeys = 4105
        val keys = (0 until totalKeys).map { idx ->
            val digest = idx.toString(16).padStart(64, '0')
            val fileKey = (idx + 1).toString(16).padStart(64, 'a')
            DeviceGroupWork.AttachmentKey(chatId, digest, fileKey)
        }
        b.stores.recordOverflowAttachmentKeys(keys)
        b.stores.preflightRecovery()
        assertContentEquals(
            keys.first().fileKey.hexToByteArray(),
            b.stores.loadOverflowAttachmentKey(chatId, keys.first().ciphertextSha256),
        )
        assertContentEquals(
            keys.last().fileKey.hexToByteArray(),
            b.stores.loadOverflowAttachmentKey(chatId, keys.last().ciphertextSha256),
        )

        // Also confirm beforeHistoryImportEvents persists bundle attachment keys before ChatAttachment(PENDING) commits.
        val groupSecret = ByteArray(32) { 9 }
        val enc = AttachmentCrypto.encryptForGroup(ByteArray(128) { 9 }, groupSecret, "image/png", "shard.png")
        val torrent = Torrents.build(enc.ciphertext, enc.ciphertextSha256)
        val imeta = enc.imetaTag(MediaLocators.forSending(torrent.infoHash, "https://blossom.example/${enc.ciphertextSha256.toHexKey()}"))
        val mediaMsg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Sharded media", now - 25, tags = arrayOf(imeta))
        val mediaRef = HistoryBundles.mediaReferences(mediaMsg).single()
        val derivedFileKey = EncryptedMediaV2.fileKeyOf(groupSecret, mediaRef)
        val wireKey = HistoryAttachmentKey(enc.ciphertextSha256.toHexKey(), derivedFileKey.toHexKey())
        val aMlsId = requireNotNull(a.manager.groupManager.getGroup(chatId)).groupId.toHexKey()
        val bundleEvent = sendDirectHistoryBundle(a, b, aMlsId, listOf(HistoryEvent(mediaMsg, epoch = 1L, keys = listOf(wireKey))))

        assertTrue(b.router.onGroupEvent(bundleEvent))
        b.router.syncHistory()
        assertContentEquals(
            derivedFileKey,
            b.stores.loadOverflowAttachmentKey(chatId, enc.ciphertextSha256.toHexKey()),
        )
        assertEquals(1, b.db.chatAttachmentDao().getByMessage(mediaMsg.id).size)

        // clearWorkAndHistory wipes all sharded attachment keys cleanly.
        b.stores.clearWorkAndHistory()
        assertNull(b.stores.loadOverflowAttachmentKey(chatId, keys.first().ciphertextSha256))
        assertNull(b.stores.loadOverflowAttachmentKey(chatId, enc.ciphertextSha256.toHexKey()))

        b.closeDb()
        a.closeDb()
    }

    @Test
    fun expiringKind1009EditRevertsTargetMessageContentAtomically() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val peerPub = peer.pubKey.toHexKey()
        val now = TimeUtils.now()
        val chatId = "67".repeat(32)
        val device = HistoryDevice(account, now = now)
        createCurrentProfileRoom(device, chatId, "Edit Expiry Room")
        ensureProfile(device.db, peerPub)

        val orig = buildRumor(peerPub, ChatEvent.KIND, "Original content", now - 100)
        val editV1 = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "Edited v1", now - 80, arrayOf(arrayOf("e", orig.id)))
        val editV2 = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "Edited v2", now - 60, arrayOf(arrayOf("e", orig.id)))

        MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(
                HistoryEvent(orig, epoch = 1L),
                HistoryEvent(editV1, epoch = 1L),
                HistoryEvent(editV2, epoch = 1L),
            ),
            importedAt = Instant.fromEpochSeconds(now),
        )
        assertEquals("Edited v2", device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, orig.id)?.content)

        device.messageStore.removeMessages(chatId, setOf(editV2.id))
        assertEquals("Edited v1", device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, orig.id)?.content)

        device.messageStore.removeMessages(chatId, setOf(editV1.id))
        assertEquals("Original content", device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, orig.id)?.content)

        device.closeDb()
    }

    @Test
    fun expiringKind5DeletionTombstonesTargetsAndPreventsResurrection() = runBlocking<Unit> {
        val account = KeyPair()
        val peer1 = KeyPair()
        val peer2 = KeyPair()
        val peer1Pub = peer1.pubKey.toHexKey()
        val peer2Pub = peer2.pubKey.toHexKey()
        val now = TimeUtils.now()
        val chatId = "68".repeat(32)
        val device = HistoryDevice(account, now = now, bindDbEngine = true)
        createCurrentProfileRoom(device, chatId, "Deletion Fence Room")
        ensureProfile(device.db, peer1Pub)
        ensureProfile(device.db, peer2Pub)

        val msgByPeer1 = buildRumor(peer1Pub, ChatEvent.KIND, "Base by peer1", now - 200)
        val msgByPeer2 = buildRumor(peer2Pub, ChatEvent.KIND, "Base by peer2", now - 190)
        val retractedEdit = buildRumor(peer1Pub, MarmotAppEvent.KIND_EDIT, "Retracted edit", now - 150, arrayOf(arrayOf("e", msgByPeer1.id)))
        val retractedRxn = buildRumor(peer1Pub, ReactionEvent.KIND, "😈", now - 140, arrayOf(arrayOf("e", msgByPeer1.id)))
        val validDeletion = buildRumor(
            peer1Pub,
            DeletionRequestEvent.KIND,
            "",
            now - 100,
            arrayOf(arrayOf("e", retractedEdit.id), arrayOf("e", retractedRxn.id)),
        )
        val peer2Edit = buildRumor(peer2Pub, MarmotAppEvent.KIND_EDIT, "Surviving peer2 edit", now - 90, arrayOf(arrayOf("e", msgByPeer2.id)))
        val forgedDeletionByPeer1 = buildRumor(
            peer1Pub,
            DeletionRequestEvent.KIND,
            "",
            now - 80,
            arrayOf(arrayOf("e", peer2Edit.id)),
        )

        MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(
                HistoryEvent(msgByPeer1, epoch = 1L),
                HistoryEvent(msgByPeer2, epoch = 1L),
                HistoryEvent(retractedEdit, epoch = 1L),
                HistoryEvent(retractedRxn, epoch = 1L),
                HistoryEvent(validDeletion, epoch = 1L),
                HistoryEvent(peer2Edit, epoch = 1L),
                HistoryEvent(forgedDeletionByPeer1, epoch = 1L),
            ),
            importedAt = Instant.fromEpochSeconds(now),
        )
        device.messageStore.recordEpoch(chatId, retractedEdit.id, 1L)
        device.messageStore.recordEpoch(chatId, retractedRxn.id, 1L)

        // Expire the kind:5 deletion requests via removeMessages.
        device.messageStore.removeMessages(chatId, setOf(validDeletion.id, forgedDeletionByPeer1.id))

        val editRowAfter = requireNotNull(device.db.marmotInnerEventDao().getById(retractedEdit.id))
        val rxnRowAfter = requireNotNull(device.db.marmotInnerEventDao().getById(retractedRxn.id))
        assertNotNull(editRowAfter.deletedAt, "Expiring kind:5 must atomically tombstone retracted edit")
        assertNotNull(rxnRowAfter.deletedAt, "Expiring kind:5 must atomically tombstone retracted reaction")
        assertEquals("", editRowAfter.content)
        val metaAfter = device.stores.loadHistoryGroupMeta(chatId)
        assertFalse(retractedEdit.id in metaAfter.epochs)
        assertFalse(retractedRxn.id in metaAfter.epochs)

        // Subsequent history delivery containing the already-retracted items must NOT resurrect them;
        // whereas peer2's edit (only referenced by a non-author kind:5) remains unaffected.
        MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(
                HistoryEvent(retractedEdit, epoch = 1L),
                HistoryEvent(retractedRxn, epoch = 1L),
            ),
            importedAt = Instant.fromEpochSeconds(now + 10),
        )
        assertEquals("Base by peer1", device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, msgByPeer1.id)?.content)
        assertTrue(device.db.chatReactionDao().getByChatRoomId(chatId).isEmpty())
        assertEquals("Surviving peer2 edit", device.db.chatMessageDao().getChatMessageByRoomAndMarmotInnerEventId(chatId, msgByPeer2.id)?.content)
        assertFalse(device.stores.isHistoryRetracted(chatId, peer2Edit.id, peer2Pub))
        device.stores.preflightRecovery()

        device.closeDb()
    }

    @Test
    fun commitOwedHistoryDeliveriesAtomicallyRejectsStaleRatchetCASAndRollsBack() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val chatId = "69".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Ratchet CAS Room")
        joinReceiverToChat(a, b, chatId)

        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val dummyBaseline = buildRumor(a.owner, ChatEvent.KIND, "dummy-baseline", now - 20)
        a.manager.buildGroupMessage(deviceGroupId, dummyBaseline)
        val initialGroup = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId))
        val expectedEpoch = initialGroup.epoch
        val baselineStateBytes = requireNotNull(a.stores.mls.load(deviceGroupId))
        val initialRatchet = requireNotNull(initialGroup.exportOwnSenderRatchet())
        val initialRatchetBytes = initialRatchet.encodeTls()
        assertTrue(a.stores.mls.saveSenderRatchet(deviceGroupId, initialRatchetBytes))
        val dummyRumor = buildRumor(a.owner, ChatEvent.KIND, "dummy-cas", now - 10)
        // Advance durable ratchet on disk ahead of expectedApplicationGeneration!
        val outboundAdv = a.manager.buildGroupMessage(deviceGroupId, dummyRumor)
        val newerRatchetBytes = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()).encodeTls()
        val newerGen = requireNotNull(OwnSenderRatchet.decodeTlsOrNull(newerRatchetBytes)).applicationGeneration
        assertTrue(a.stores.mls.saveSenderRatchet(deviceGroupId, newerRatchetBytes))

        val owed = DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + owed))

        val syntheticDelivery = PendingHistoryDelivery(
            eventId = outboundAdv.signedEvent.id,
            chatNostrGroupId = chatId,
            relays = listOf("wss://relay.invalid"),
            expiresAt = now + 3600,
            eventJson = outboundAdv.signedEvent.toJson(),
        )
        val syntheticStagedBytes = initialRatchet.copy(applicationGeneration = initialRatchet.applicationGeneration + 1).encodeTls()

        // 1. Stale expectedSenderRatchetBytes / generation -> fail-closed & rollback.
        assertFailsWith<IllegalStateException> {
            a.stores.commitOwedHistoryDeliveriesAtomically(
                owed = owed,
                deliveries = listOf(syntheticDelivery),
                truncated = true,
                deviceGroupId = deviceGroupId,
                senderRatchetBytes = syntheticStagedBytes,
                expectedStateBytes = baselineStateBytes,
                expectedSenderRatchetBytes = initialRatchetBytes,
                requireBaselineRatchet = true,
                expectedRatchetEpoch = expectedEpoch,
                expectedApplicationGeneration = initialRatchet.applicationGeneration,
                expectedHandshakeGeneration = initialRatchet.handshakeGeneration,
            )
        }
        assertEquals(newerGen, a.stores.mls.loadSenderRatchet(deviceGroupId)?.let { OwnSenderRatchet.decodeTlsOrNull(it)?.applicationGeneration })
        assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
        assertFalse(a.stores.loadHistoryGroupMeta(chatId).exportTruncated)
        assertEquals(1, a.stores.work.load()?.owed?.size)

        // 2. Absent state row MUST fail-closed and never insert a blank state row.
        val missingGroupId = "fe".repeat(32)
        assertFailsWith<IllegalStateException> {
            a.stores.commitOwedHistoryDeliveriesAtomically(
                owed = owed,
                deliveries = listOf(syntheticDelivery),
                truncated = true,
                deviceGroupId = missingGroupId,
                senderRatchetBytes = syntheticStagedBytes,
                expectedStateBytes = baselineStateBytes,
                expectedSenderRatchetBytes = newerRatchetBytes,
                requireBaselineRatchet = true,
            )
        }
        assertNull(a.db.marmotDeviceGroupStateDao().get(a.owner, missingGroupId))
        assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())

        // 3. Equal-epoch divergent expectedStateBytes MUST fail-closed and roll back.
        val divergentStateBytes = baselineStateBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        val nextStagedBytes = initialRatchet.copy(
            epoch = expectedEpoch,
            applicationGeneration = newerGen + 1,
            handshakeGeneration = initialRatchet.handshakeGeneration,
        ).encodeTls()
        assertFailsWith<IllegalStateException> {
            a.stores.commitOwedHistoryDeliveriesAtomically(
                owed = owed,
                deliveries = listOf(syntheticDelivery),
                truncated = true,
                deviceGroupId = deviceGroupId,
                senderRatchetBytes = nextStagedBytes,
                expectedStateBytes = divergentStateBytes,
                expectedSenderRatchetBytes = newerRatchetBytes,
                requireBaselineRatchet = true,
                expectedRatchetEpoch = expectedEpoch,
                expectedApplicationGeneration = newerGen,
                expectedHandshakeGeneration = initialRatchet.handshakeGeneration,
            )
        }
        assertEquals(newerGen, a.stores.mls.loadSenderRatchet(deviceGroupId)?.let { OwnSenderRatchet.decodeTlsOrNull(it)?.applicationGeneration })
        assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
        assertEquals(1, a.stores.work.load()?.owed?.size)

        // 4. Corrupt durable senderRatchet on disk MUST fail-closed rather than skipping validation.
        a.db.marmotDeviceGroupStateDao().updateSenderRatchet(a.owner, deviceGroupId, byteArrayOf(1, 2, 3))
        assertFailsWith<IllegalStateException> {
            a.stores.commitOwedHistoryDeliveriesAtomically(
                owed = owed,
                deliveries = listOf(syntheticDelivery),
                truncated = true,
                deviceGroupId = deviceGroupId,
                senderRatchetBytes = nextStagedBytes,
                expectedStateBytes = baselineStateBytes,
                expectedSenderRatchetBytes = null,
                requireBaselineRatchet = false,
                expectedRatchetEpoch = expectedEpoch,
            )
        }
        assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())
        assertFalse(a.stores.loadHistoryGroupMeta(chatId).exportTruncated)
        assertEquals(1, a.stores.work.load()?.owed?.size)

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun postCommitThrowAfterSqliteCommitStillAdoptsLiveRatchet() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-post-commit-ratchet").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "6e".repeat(32)
        val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Post Commit Ratchet Room")
        joinReceiverToChat(a, b, chatId)
        seedWireMessage(a, chatId, buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must adopt live ratchet", now - 20), epoch = 1L)

        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val baselineRumor = buildRumor(a.owner, ChatEvent.KIND, "baseline", now - 15)
        a.manager.buildGroupMessage(deviceGroupId, baselineRumor)
        val baseGen = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()).applicationGeneration
        val baseRatchetBytes = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()).encodeTls()
        assertTrue(a.stores.mls.saveSenderRatchet(deviceGroupId, baseRatchetBytes))

        val owed = DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + owed))

        // Throw right AFTER SQLite COMMIT inside commitOwedHistoryDeliveriesAtomically (platform epoch flush).
        a.allowAck = false
        var armed = false
        a.stores.beforeAtomicDeliveryCommitHookForTest = { armed = true }
        a.db.secretCipherHolder.beforePlatformEpochCommitForTest = {
            if (armed) {
                armed = false
                throw DatabaseSecretKeyException("Simulated post-SQLite-COMMIT platform epoch finalize failure")
            }
        }
        try {
            a.router.syncHistory()
        } finally {
            a.stores.beforeAtomicDeliveryCommitHookForTest = null
            a.db.secretCipherHolder.beforePlatformEpochCommitForTest = null
        }

        // SQLite COMMIT landed before the throw -> durable delivery exists, AND live ratchet must already be adopted!
        val pendingAfter = a.stores.loadPendingHistoryDeliveries()
        assertEquals(1, pendingAfter.size)
        val durableGen = a.stores.mls.loadSenderRatchet(deviceGroupId)?.let { OwnSenderRatchet.decodeTlsOrNull(it)?.applicationGeneration }
        val liveGen = a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration
        assertEquals(baseGen + 1, durableGen)
        assertEquals(durableGen, liveGen, "Live group ratchet must match committed durable ratchet after post-commit throw")

        // Flush pending platform epoch and verify subsequent outbound message never reuses durableGen.
        assertTrue(a.db.flushPendingStateEpochCommit())
        val followUpRumor = buildRumor(a.owner, ChatEvent.KIND, "after-post-commit", now - 5)
        a.manager.buildGroupMessage(deviceGroupId, followUpRumor)
        val nextLiveGen = requireNotNull(a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()).applicationGeneration
        assertEquals((durableGen ?: 0) + 1, nextLiveGen)

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun durableUnlinkFencePersistsAcrossRestartAndClearsOnlyOnRelink() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-durable-unlink-fence").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "6f".repeat(32)
        val b = HistoryDevice(account, now = now)
        val attKeySameValue = DeviceGroupWork.AttachmentKey(chatId, "a1".repeat(32), "b2".repeat(32))
        lateinit var owedSameValue: DeviceGroupWork.OwedHistory

        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA))
            linkDevices(a, b)
            owedSameValue = DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)
            createCurrentProfileRoom(a, chatId, "Durable Fence Room")
            joinReceiverToChat(a, b, chatId)

            val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Pre-unlink durable", now - 10)
            seedWireMessage(a, chatId, msg, epoch = 1L)
            val preWork = (a.stores.work.load() ?: DeviceGroupWork()).let {
                it.copy(owed = it.owed + owedSameValue, attachmentKeys = listOf(attKeySameValue))
            }
            a.stores.work.save(preWork)
            a.stores.recordOverflowAttachmentKeys(listOf(attKeySameValue))
            a.stores.recordHistoryEventMeta(chatId, msg.id, epoch = 1L, expiresAt = now + 600)

            assertTrue(a.router.completeLocalUnlink())
            assertTrue(a.stores.isWorkScrubbedUntilRelink())

            // Generic trust.save MUST NOT clear the unlink fence or open writers prematurely!
            val currentTrust = a.stores.trust.load()
            if (currentTrust != null) {
                a.stores.trust.save(currentTrust.copy(unlinked = false))
            }
            assertTrue(a.stores.isWorkScrubbedUntilRelink())
            assertNotNull(a.db.marmotDeviceGroupBlobDao().get(a.owner, "work_scrub_fence"))

            // Simulate leftover WORK row surviving a mid-unlink crash right before process exit.
            a.db.marmotDeviceGroupBlobDao().upsert(
                MarmotDeviceGroupBlob(a.owner, "work", DeviceGroupWork(owed = listOf(owedSameValue)).encode()),
            )
            a.closeDb()
        }

        // Reopen fresh DB + fresh DeviceGroupStores without calling clearWorkAndHistory again.
        run {
            val db2 = openFileDb(dirA)
            val stores2 = DeviceGroupStores(db2, b.owner)
            stores2.preflightRecovery()

            // Durable fence MUST persist across restart and preflightRecovery MUST sweep leftover work!
            assertTrue(stores2.isWorkScrubbedUntilRelink())
            assertNull(stores2.work.load())
            assertNull(db2.marmotDeviceGroupBlobDao().get(b.owner, "work"))

            // Late writers remain blocked until authoritative relink transition completes.
            stores2.recordOverflowAttachmentKeys(listOf(attKeySameValue))
            assertNull(stores2.loadOverflowAttachmentKey(chatId, attKeySameValue.ciphertextSha256))

            // Explicit authoritative relink clears durable fence & generation-scoped overlays cleanly.
            stores2.completeRelinkTransition()
            assertFalse(stores2.isWorkScrubbedUntilRelink())
            assertNull(db2.marmotDeviceGroupBlobDao().get(b.owner, "work_scrub_fence"))

            // Legitimate post-relink copies matching pre-unlink values persist cleanly!
            stores2.recordOverflowAttachmentKeys(listOf(attKeySameValue))
            assertNotNull(stores2.loadOverflowAttachmentKey(chatId, attKeySameValue.ciphertextSha256))
            stores2.work.save(DeviceGroupWork(owed = listOf(owedSameValue)))
            assertEquals(listOf(owedSameValue), stores2.work.load()?.owed)
            db2.close()
        }

        b.closeDb()
    }

    @Test
    fun deliverOwedHistoryDefersWhenDeviceGroupLifecycleBlocked() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "6a".repeat(32)
        val a = HistoryDevice(account, now = now)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Lifecycle Gate Room")
        joinReceiverToChat(a, b, chatId)
        seedWireMessage(a, chatId, buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Must wait for safe lifecycle", now - 20), epoch = 1L)

        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)))

        val genBefore = a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration ?: 0
        a.manager.publishGate.setLifecycle(deviceGroupId, GroupLifecycleState.DISBANDED)
        a.router.syncHistory()

        assertEquals(
            genBefore,
            a.manager.groupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()?.applicationGeneration ?: 0,
            "DISBANDED device group must not advance ratchet or build deliveries",
        )
        assertEquals(1, a.stores.work.load()?.owed?.size)
        assertTrue(a.stores.loadPendingHistoryDeliveries().isEmpty())

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun unlinkScrubFenceBlocksLateMetaRetractionAndDeliveryWritesAndSweepsCleanly() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("giza-unlink-fence").toFile().also { tempDirs += it }
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "6b".repeat(32)
        val a = HistoryDevice(account, now = now, db = openFileDb(dir))
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Unlink Fence Room")
        joinReceiverToChat(a, b, chatId)

        val msg = buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "Pre-unlink", now - 10)
        seedWireMessage(a, chatId, msg, epoch = 1L)
        a.stores.recordOverflowAttachmentKeys(
            listOf(DeviceGroupWork.AttachmentKey(chatId, "a".repeat(64), "b".repeat(64))),
        )
        a.stores.recordHistoryEventMeta(chatId, msg.id, epoch = 1L, expiresAt = now + 600)

        assertTrue(a.router.completeLocalUnlink())
        assertTrue(a.stores.isWorkScrubbedUntilRelink())

        // Concurrent/late writers firing after unlink scrub must be blocked or rejected.
        a.stores.recordHistoryEventMeta(chatId, "c".repeat(64), epoch = 2L, expiresAt = now + 900)
        a.stores.markHistoryIncomplete(chatId, true)
        a.stores.recordOverflowAttachmentKeys(
            listOf(DeviceGroupWork.AttachmentKey(chatId, "d".repeat(64), "e".repeat(64))),
        )
        assertFailsWith<IllegalStateException> {
            a.stores.commitOwedHistoryDeliveriesAtomically(
                owed = DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now),
                deliveries = emptyList(),
                truncated = true,
            )
        }
        a.stores.sweepWorkAndHistoryAfterReset()

        val allBlobs = a.db.marmotDeviceGroupBlobDao().getByNameRange(a.owner, "", "~")
        assertTrue(allBlobs.none { it.name == "work" || it.name.startsWith("history_") || it.name.startsWith("overflow_attachment_key:") || it.name.startsWith("pending_history_delivery") })
        assertTrue(a.stores.loadIncompleteHistoryGroups().isEmpty())
        assertNull(a.stores.loadOverflowAttachmentKey(chatId, "a".repeat(64)))
        assertNull(a.stores.loadOverflowAttachmentKey(chatId, "d".repeat(64)))

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun expiringTargetKind9TombstonesDependentsAndRejectsDependentImports() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val peerPub = peer.pubKey.toHexKey()
        val now = TimeUtils.now()
        val chatId = "6c".repeat(32)
        val device = HistoryDevice(account, now = now, bindDbEngine = true)
        createCurrentProfileRoom(device, chatId, "Target Cascade Room")
        ensureProfile(device.db, peerPub)

        val targetMsg = buildRumor(peerPub, ChatEvent.KIND, "Target message", now - 200)
        val editOnTarget = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "Edited target", now - 150, arrayOf(arrayOf("e", targetMsg.id)))
        val rxnOnTarget = buildRumor(peerPub, ReactionEvent.KIND, "🔥", now - 140, arrayOf(arrayOf("e", targetMsg.id)))
        val lateEdit = buildRumor(peerPub, MarmotAppEvent.KIND_EDIT, "Late dependent edit", now - 130, arrayOf(arrayOf("e", targetMsg.id)))
        val lateRxn = buildRumor(peerPub, ReactionEvent.KIND, "❤️", now - 120, arrayOf(arrayOf("e", targetMsg.id)))

        MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(
                HistoryEvent(targetMsg, epoch = 1L),
                HistoryEvent(editOnTarget, epoch = 1L),
                HistoryEvent(rxnOnTarget, epoch = 1L),
            ),
            importedAt = Instant.fromEpochSeconds(now),
            deviceStores = device.stores,
        )
        device.messageStore.recordEpoch(chatId, targetMsg.id, 1L)
        device.messageStore.recordEpoch(chatId, editOnTarget.id, 1L)
        device.messageStore.recordEpoch(chatId, rxnOnTarget.id, 1L)

        // Expire ONLY the kind:9 target message (dependents omitted from removeMessages eventIds).
        device.messageStore.removeMessages(chatId, setOf(targetMsg.id))

        val editAfter = requireNotNull(device.db.marmotInnerEventDao().getById(editOnTarget.id))
        val rxnAfter = requireNotNull(device.db.marmotInnerEventDao().getById(rxnOnTarget.id))
        assertNotNull(editAfter.deletedAt, "Expiring target kind:9 must tombstone dependent edit")
        assertNotNull(rxnAfter.deletedAt, "Expiring target kind:9 must tombstone dependent reaction")
        assertEquals("", editAfter.content)
        assertTrue(device.db.chatReactionDao().getByChatRoomId(chatId).isEmpty())
        assertTrue(device.messageStore.loadMessages(chatId).isEmpty(), "Cascaded dependents must never export")
        val meta = device.stores.loadHistoryGroupMeta(chatId)
        assertFalse(editOnTarget.id in meta.epochs)
        assertFalse(rxnOnTarget.id in meta.epochs)

        // New dependent edits/reactions referencing the tombstoned target must be rejected on import.
        val lateOutcome = MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(
                HistoryEvent(lateEdit, epoch = 1L),
                HistoryEvent(lateRxn, epoch = 1L),
            ),
            importedAt = Instant.fromEpochSeconds(now + 10),
            deviceStores = device.stores,
        )
        assertEquals(2, lateOutcome.skippedDisallowedOrInvalid)
        assertNull(device.db.marmotInnerEventDao().getById(lateEdit.id))
        assertNull(device.db.marmotInnerEventDao().getById(lateRxn.id))
        assertTrue(device.db.chatReactionDao().getByChatRoomId(chatId).isEmpty())

        device.closeDb()
    }

    @Test
    fun directlyTombstonedReactionWithoutKind5CannotResurrectOnReimport() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val peerPub = peer.pubKey.toHexKey()
        val now = TimeUtils.now()
        val chatId = "6d".repeat(32)
        val device = HistoryDevice(account, now = now, bindDbEngine = true)
        createCurrentProfileRoom(device, chatId, "Direct Reaction Tombstone Room")
        ensureProfile(device.db, peerPub)

        val targetMsg = buildRumor(peerPub, ChatEvent.KIND, "Surviving target", now - 200)
        val rxn = buildRumor(peerPub, ReactionEvent.KIND, "👍", now - 100, arrayOf(arrayOf("e", targetMsg.id)))

        MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(
                HistoryEvent(targetMsg, epoch = 1L),
                HistoryEvent(rxn, epoch = 1L),
            ),
            importedAt = Instant.fromEpochSeconds(now),
            deviceStores = device.stores,
        )
        assertEquals(1, device.db.chatReactionDao().getByChatRoomId(chatId).size)

        // Expire ONLY the reaction directly (without any kind:5 deletion request).
        device.messageStore.removeMessages(chatId, setOf(rxn.id))
        assertTrue(device.db.chatReactionDao().getByChatRoomId(chatId).isEmpty())
        assertNotNull(device.db.marmotInnerEventDao().getById(rxn.id)?.deletedAt)

        // Redelivering the exact same reaction must be skipped cleanly and never recreate ChatReaction.
        val replayOutcome = MarmotHistoryImporter.importHistoryEventsBatch(
            database = device.db,
            ownerPublicKey = device.owner,
            nostrGroupId = chatId,
            historyEvents = listOf(HistoryEvent(rxn, epoch = 1L)),
            importedAt = Instant.fromEpochSeconds(now + 10),
            deviceStores = device.stores,
        )
        assertEquals(1, replayOutcome.skippedDisallowedOrInvalid)
        assertEquals(0, replayOutcome.importedReactions)
        assertTrue(device.db.chatReactionDao().getByChatRoomId(chatId).isEmpty())
        assertNotNull(device.db.marmotInnerEventDao().getById(rxn.id)?.deletedAt)

        device.closeDb()
    }

    @Test
    fun evictedDeviceGroupAutonomouslyReloadsAndDeliversOwedHistory() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val now = TimeUtils.now()
        val chatId = "70".repeat(32)
        val a = HistoryDevice(account, now = now, bindDbEngine = true)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        createCurrentProfileRoom(a, chatId, "Evicted Group Reload Room")
        joinReceiverToChat(a, b, chatId)
        seedWireMessage(a, chatId, buildRumor(peer.pubKey.toHexKey(), ChatEvent.KIND, "After eviction reload", now - 20), epoch = 1L)

        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())
        val owed = DeviceGroupWork.OwedHistory(chatId, b.groups.trust().ownSlot, now)
        val work = a.stores.work.load() ?: DeviceGroupWork()
        a.stores.work.save(work.copy(owed = work.owed + owed))

        // Simulate in-memory group eviction after an unprovable rollback inspection.
        withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(deviceGroupId)) {
            a.manager.groupManager.removeGroupState(deviceGroupId)
        }
        assertNull(a.manager.groupManager.getGroup(deviceGroupId))

        // Autonomous syncHistory MUST reload the evicted device group from durable state and deliver owed history!
        val status = a.router.syncHistory()
        assertNotNull(a.manager.groupManager.getGroup(deviceGroupId), "Evicted device group must reload autonomously")
        assertFalse(status.hasRecoveryError)
        assertEquals(0, a.stores.work.load()?.owed?.size ?: 0)
        assertTrue(a.acked.isNotEmpty(), "Reloaded device group must deliver owed history")

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun scrubPendingLocalResetResumesResetOnRestartAndRefusesRelinkCompletion() = runBlocking<Unit> {
        val dirA = Files.createTempDirectory("giza-scrub-pending-reset").toFile().also { tempDirs += it }
        val account = KeyPair()
        val now = TimeUtils.now()
        val b = HistoryDevice(account, now = now)

        run {
            val a = HistoryDevice(account, now = now, db = openFileDb(dirA), bindDbEngine = true)
            linkDevices(a, b)
            assertNotNull(a.groups.deviceGroupNostrId())

            // Crash after setting durable SCRUB_PENDING_LOCAL_RESET & scrubbing work, BEFORE resetLocalCopy()!
            a.stores.clearWorkAndHistory()
            assertEquals(
                DeviceGroupStores.UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET,
                a.stores.currentUnlinkScrubPhase(),
            )
            assertFailsWith<IllegalStateException> {
                a.stores.completeRelinkTransition()
            }
            a.closeDb()
        }

        // Reopen fresh engine+router on the same DB:
        // 1) Inside an outer transaction, cold restore MUST fail closed (restored=false) rather than opening old group.
        // 2) Outside outer transaction, ensureRestored MUST resume reset BEFORE restoring old group!
        run {
            val dev2 = HistoryDevice(account, now = now + 5, db = openFileDb(dirA), bindDbEngine = true)
            assertFailsWith<IllegalStateException> {
                dev2.db.useWriterConnection { tx ->
                    tx.immediateTransaction {
                        dev2.engine.ensureRestored()
                    }
                }
            }
            assertTrue(dev2.manager.groupManager.activeGroupIds().isEmpty())

            dev2.engine.ensureRestored()
            assertNull(dev2.groups.deviceGroupNostrId(), "Startup MUST finish resetLocalCopy before restoring old group")
            assertEquals(
                DeviceGroupStores.UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK,
                dev2.stores.currentUnlinkScrubPhase(),
            )
            assertTrue(dev2.stores.isWorkScrubbedUntilRelink())
            dev2.closeDb()
        }

        // Legacy v1 fence blob (2-byte version = 1) MUST decode as SCRUB_PENDING_LOCAL_RESET.
        run {
            val dirV1 = Files.createTempDirectory("giza-legacy-v1-fence").toFile().also { tempDirs += it }
            val a1 = HistoryDevice(account, now = now, db = openFileDb(dirV1), bindDbEngine = true)
            linkDevices(a1, b)
            assertNotNull(a1.groups.deviceGroupNostrId())
            a1.db.marmotDeviceGroupBlobDao().upsert(
                MarmotDeviceGroupBlob(a1.owner, "work_scrub_fence", byteArrayOf(0x00, 0x01)),
            )
            a1.closeDb()

            val a2 = HistoryDevice(account, now = now + 10, db = openFileDb(dirV1), bindDbEngine = true)
            assertEquals(
                DeviceGroupStores.UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET,
                a2.stores.currentUnlinkScrubPhase(),
            )
            a2.engine.ensureRestored()
            assertNull(a2.groups.deviceGroupNostrId(), "Legacy v1 fence must resume local reset before restoring old group")
            assertEquals(
                DeviceGroupStores.UnlinkScrubPhase.RESET_COMPLETE_AWAITING_RELINK,
                a2.stores.currentUnlinkScrubPhase(),
            )
            a2.closeDb()
        }

        b.closeDb()
    }

    @Test
    fun failedRelinkCompletionRetainedAsRetryObligationUntilRecovered() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now, bindDbEngine = true)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        val deviceGroupId = requireNotNull(a.groups.deviceGroupNostrId())

        // Simulate post-JoinedGroup state where new trusted device group is live while RESET_COMPLETE_AWAITING_RELINK fence remains.
        a.stores.markLocalResetCompleteInScrubFence()
        assertTrue(a.stores.isWorkScrubbedUntilRelink())
        assertTrue(a.stores.hasPendingRelinkCompletion(a.groups.trust()))

        // First attempt fails transiently inside completeRelinkTransition: refresh() MUST keep fence and report recovery obligation!
        a.stores.beforeCompleteRelinkHookForTest = { error("Simulated relink completion failure") }
        try {
            a.router.refresh()
        } finally {
            a.stores.beforeCompleteRelinkHookForTest = null
        }
        assertTrue(a.stores.isWorkScrubbedUntilRelink())
        assertTrue(a.stores.hasPendingRelinkCompletion(a.groups.trust()))
        assertTrue(a.router.state.value.historyStatus.hasRecoveryError)
        assertTrue(a.router.state.value.historyStatus.hasPendingWork)
        assertNotNull(a.manager.groupManager.getGroup(deviceGroupId))

        // Running syncHistory autonomously retries & clears RESET_COMPLETE_AWAITING_RELINK fence and error status!
        val status = a.router.syncHistory()
        assertFalse(a.stores.isWorkScrubbedUntilRelink(), "syncHistory must complete pending relink transition")
        assertNull(a.db.marmotDeviceGroupBlobDao().get(a.owner, "work_scrub_fence"))
        assertFalse(status.hasRecoveryError)

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun trustedReloadBoundToCurrentGenerationAndVerifiesParityAndReseedsConvergence() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now, bindDbEngine = true)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        val trustedId = requireNotNull(a.groups.deviceGroupNostrId())

        // Stale obsolete group ID MUST return STALE_TARGET and never load old incarnation.
        val obsoleteResult = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked("ee".repeat(32))
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.STALE_TARGET, obsoleteResult)

        // Cached group with matching state + clean convergence syncs subscriptions & returns READY.
        val readyResult = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.READY, readyResult)
        assertTrue(trustedId in a.manager.subscriptionManager.activeGroupIds())

        // If trust is unlinked/reset locally, restoreTrustedDeviceGroupLocked MUST return STALE_TARGET.
        assertTrue(a.router.completeLocalUnlink())
        val afterUnlinkResult = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.STALE_TARGET, afterUnlinkResult)

        a.closeDb()
        b.closeDb()
    }

    @Test
    fun trustedReloadEnforcesFullStateParityHealsMissingSidecarAndRejectsIncompatibleSidecar() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = HistoryDevice(account, now = now, bindDbEngine = true)
        val b = HistoryDevice(account, now = now)
        linkDevices(a, b)
        val trustedId = requireNotNull(a.groups.deviceGroupNostrId())
        val normalizedId = trustedId.lowercase()
        val liveGroup = requireNotNull(a.manager.groupManager.getGroup(trustedId))

        // 1) Internal MLS state divergence on cached live group (same header/ratchet, extra pending proposal):
        //    restoreTrustedDeviceGroupLocked MUST detect encoded-state mismatch, evict, and reload clean durable state.
        val cleanDurableStateBytes = requireNotNull(a.stores.mls.load(trustedId))
        liveGroup.proposeSigningKeyRotation()
        assertTrue(liveGroup.hasPendingProposals())
        assertFalse(liveGroup.saveState().encodeTls().contentEquals(cleanDurableStateBytes))
        val divergedReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.READY, divergedReload)
        val repairedLiveGroup = requireNotNull(a.manager.groupManager.getGroup(trustedId))
        assertFalse(repairedLiveGroup.hasPendingProposals())
        assertTrue(repairedLiveGroup.saveState().encodeTls().contentEquals(cleanDurableStateBytes))

        // 2) Missing durable senderRatchet sidecar when full MlsGroupState holds a valid own ratchet:
        //    restoreTrustedDeviceGroupLocked MUST heal the missing sidecar atomically and return READY.
        repairedLiveGroup.encrypt("seed-ratchet-1".encodeToByteArray())
        val stateAtGen1 = repairedLiveGroup.saveState().encodeTls()
        val olderCompatibleRatchet = requireNotNull(repairedLiveGroup.exportOwnSenderRatchet())
        val stateDao = a.db.marmotDeviceGroupStateDao()
        val existingRow = requireNotNull(stateDao.get(a.owner, normalizedId))
        stateDao.upsert(existingRow.copy(state = stateAtGen1, senderRatchet = null))
        withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(trustedId)) {
            a.manager.groupManager.removeGroupState(trustedId)
        }
        assertNull(a.stores.mls.loadSenderRatchet(trustedId))
        val healedReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.READY, healedReload)
        val healedGen1Sidecar = requireNotNull(a.stores.mls.loadSenderRatchet(trustedId))
        assertTrue(healedGen1Sidecar.contentEquals(olderCompatibleRatchet.encodeTls()))

        // 2b) Stale compatible sidecar (full state advanced after sidecar was written):
        //     restoreTrustedDeviceGroupLocked MUST accept, CAS-heal sidecar from older bytes, re-read parity, and return READY.
        val reloadedAtGen1 = requireNotNull(a.manager.groupManager.getGroup(trustedId))
        reloadedAtGen1.encrypt("seed-ratchet-2".encodeToByteArray())
        val stateAtGen2 = reloadedAtGen1.saveState().encodeTls()
        val expectedGen2RatchetBytes = requireNotNull(reloadedAtGen1.exportOwnSenderRatchet()).encodeTls()
        stateDao.upsert(requireNotNull(stateDao.get(a.owner, normalizedId)).copy(state = stateAtGen2, senderRatchet = healedGen1Sidecar))
        withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(trustedId)) {
            a.manager.groupManager.removeGroupState(trustedId)
        }
        val staleCompatibleReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.READY, staleCompatibleReload)
        val healedGen2Sidecar = requireNotNull(a.stores.mls.loadSenderRatchet(trustedId))
        assertTrue(healedGen2Sidecar.contentEquals(expectedGen2RatchetBytes))

        // 2c) Partially-merged compatible sidecar (sidecar leads handshake chain while full state leads application chain):
        //     restoreTrustedDeviceGroupLocked MUST merge both chains, CAS-heal sidecar to merged ratchet, and return READY.
        val mergedBaseline = requireNotNull(a.manager.groupManager.getGroup(trustedId))
        val handshakeClone = com.vitorpamplona.mls.group.MlsGroup.restore(mergedBaseline.saveState(), com.vitorpamplona.marmot.groups.MarmotGroupPolicy)
        handshakeClone.proposalMessage(handshakeClone.proposeSigningKeyRotation(), com.vitorpamplona.mls.framing.WireFormat.PRIVATE_MESSAGE)
        val higherHandshakeRatchet = requireNotNull(handshakeClone.exportOwnSenderRatchet())
        mergedBaseline.encrypt("seed-ratchet-3".encodeToByteArray())
        val appAdvancedStateBytes = mergedBaseline.saveState().encodeTls()
        val appAdvancedRatchet = requireNotNull(mergedBaseline.exportOwnSenderRatchet())
        val partialSidecarBytes = higherHandshakeRatchet.copy(
            applicationSecret = olderCompatibleRatchet.applicationSecret,
            applicationGeneration = olderCompatibleRatchet.applicationGeneration,
        ).encodeTls()
        stateDao.upsert(requireNotNull(stateDao.get(a.owner, normalizedId)).copy(state = appAdvancedStateBytes, senderRatchet = partialSidecarBytes))
        withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(trustedId)) {
            a.manager.groupManager.removeGroupState(trustedId)
        }
        val partialMergeReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.READY, partialMergeReload)
        val healedMergedSidecar = requireNotNull(a.stores.mls.loadSenderRatchet(trustedId))
        val decodedMerged = requireNotNull(OwnSenderRatchet.decodeTlsOrNull(healedMergedSidecar))
        assertEquals(higherHandshakeRatchet.handshakeGeneration, decodedMerged.handshakeGeneration)
        assertEquals(appAdvancedRatchet.applicationGeneration, decodedMerged.applicationGeneration)
        val mergedLiveState = requireNotNull(a.manager.groupManager.getGroup(trustedId)).saveState().encodeTls()

        // 3) Incompatible durable senderRatchet sidecar (wrong epoch or wrong tree binder):
        //    restoreTrustedDeviceGroupLocked MUST reject READY, evict the mismatched live group, and return RETRY_FAILED.
        val incompatibleByEpoch = decodedMerged.copy(epoch = decodedMerged.epoch + 99L).encodeTls()
        stateDao.updateSenderRatchet(a.owner, normalizedId, incompatibleByEpoch)
        val incompatibleReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.RETRY_FAILED, incompatibleReload)
        assertNull(a.manager.groupManager.getGroup(trustedId))

        val badBinder = decodedMerged.treeBinder.copyOf().also { it[0] = (it[0].toInt() xor 0x5A).toByte() }
        stateDao.updateSenderRatchet(a.owner, normalizedId, decodedMerged.copy(treeBinder = badBinder).encodeTls())
        val badBinderReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.RETRY_FAILED, badBinderReload)
        assertNull(a.manager.groupManager.getGroup(trustedId))

        // 3b) Per-chain equal-generation secret conflict MUST reject independently even when the other chain is stale:
        stateDao.upsert(requireNotNull(stateDao.get(a.owner, normalizedId)).copy(state = mergedLiveState, senderRatchet = healedMergedSidecar))
        val badAppSecret = decodedMerged.applicationSecret.copyOf().also { it[0] = (it[0].toInt() xor 0x33).toByte() }
        val staleHandshakeWrongApp = decodedMerged.copy(
            handshakeGeneration = (decodedMerged.handshakeGeneration - 1).coerceAtLeast(0),
            applicationSecret = badAppSecret,
        ).encodeTls()
        stateDao.updateSenderRatchet(a.owner, normalizedId, staleHandshakeWrongApp)
        val wrongAppReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.RETRY_FAILED, wrongAppReload)
        assertNull(a.manager.groupManager.getGroup(trustedId))

        val badHandshakeSecret = decodedMerged.handshakeSecret.copyOf().also { it[0] = (it[0].toInt() xor 0x77).toByte() }
        val staleAppWrongHandshake = decodedMerged.copy(
            handshakeSecret = badHandshakeSecret,
            applicationGeneration = (decodedMerged.applicationGeneration - 1).coerceAtLeast(0),
        ).encodeTls()
        stateDao.updateSenderRatchet(a.owner, normalizedId, staleAppWrongHandshake)
        val wrongHandshakeReload = a.engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            a.engine.restoreTrustedDeviceGroupLocked(trustedId)
        }
        assertEquals(MarmotEngine.DeviceGroupReloadResult.RETRY_FAILED, wrongHandshakeReload)
        assertNull(a.manager.groupManager.getGroup(trustedId))

        a.closeDb()
        b.closeDb()
    }
}
