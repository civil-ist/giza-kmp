package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.MarmotGroupState
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.LinkChatInventory
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.eventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.dao.currentProfileKeyPackageEventFor
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.frost.OwnCommitEvent

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRoomSyncJvmTest {
    private val databases = mutableListOf<GizaDatabase>()
    private val devices = mutableListOf<Device>()

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        for (d in devices) {
            try {
                d.engine.awaitDrained()
            } catch (_: Throwable) {
            }
        }
        for (db in databases) {
            try {
                db.close()
            } catch (_: Throwable) {
            }
        }
    }

    private inner class Device(
        val keys: KeyPair,
        var now: Long = TimeUtils.now(),
        database: GizaDatabase? = null,
        defaultLabel: () -> String = { "Desktop" },
        bindToDatabase: Boolean = true,
        private val engineScope: CoroutineScope? = null,
    ) {
        val db = (database ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())).also { databases += it }
        val owner = keys.pubKey.toHexKey()
        var allowAck = true
        var publishInterceptor: (suspend (Event) -> Boolean?)? = null
        private val eventsLock = Any()
        val acked = mutableListOf<Event>()
        val attempts = mutableListOf<Event>()

        fun ackedSlice(fromCursor: Int): List<Event> = synchronized(eventsLock) {
            if (fromCursor >= acked.size) emptyList() else acked.subList(fromCursor, acked.size).toList()
        }

        lateinit var manager: MarmotManager
            private set
        private var selfEngine: MarmotEngine? = null
        private var isEngineActive: () -> Boolean = { selfEngine?.isActive ?: true }
        val stores = DeviceGroupStores(db, owner) { isEngineActive() }
        val messageStore = GizaHistoryMessageStore(db, owner, stores) { now }

        private fun buildEngine(dbInstance: GizaDatabase): MarmotEngine = MarmotEngine(
            database = dbInstance,
            scope = engineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = NostrSignerInternal(keys),
                    store = store,
                    messageStore = messageStore,
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        synchronized(eventsLock) { attempts += event }
                        val decision = publishInterceptor?.invoke(event) ?: allowAck
                        if (!decision) {
                            false
                        } else {
                            synchronized(eventsLock) { acked += event }
                            true
                        }
                    },
                    publishObligationStore = obligations,
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also { selfEngine = it }

        val engine: MarmotEngine = if (bindToDatabase) {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = stores,
                factory = { dbInstance -> buildEngine(dbInstance) },
            )
            db.marmotEngine
        } else {
            buildEngine(db)
        }

        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores, defaultLabel) { now }
        val groups get() = manager.deviceGroups!!
        val marmotRepo = DatabaseMarmotRepository(
            db,
            CoroutineScope(Dispatchers.Default),
            keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName,
        )

        init {
            devices += this
        }
    }

    private suspend fun seedPeerProfileAndCurrentKeyPackage(
        targetDb: GizaDatabase,
        peerKeys: KeyPair,
        name: String = "Peer",
    ): MarmotKeyPackage {
        val peerHex = peerKeys.pubKey.toHexKey()
        MarmotStandIn.seedProfile(targetDb, peerHex, name)
        val (kpEvent, _) = currentProfileKeyPackageEventFor(peerKeys)
        targetDb.nostrEventDao().upsert(
            NostrEvent(
                id = kpEvent.id,
                pubKey = kpEvent.pubKey,
                kind = kpEvent.kind,
                tags = kpEvent.tags,
                content = kpEvent.content,
                sig = kpEvent.sig,
                createdAt = Instant.fromEpochSeconds(kpEvent.createdAt),
            ),
        )
        val tlsBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content)).toTlsBytes()
        return MarmotKeyPackage(
            id = kpEvent.id,
            publicKey = peerHex,
            tlsEncodedMarmotKeyPackage = tlsBytes,
            profile = MarmotProfile.CURRENT.wireName,
        ).also { targetDb.marmotKeyPackageDao().upsert(it) }
    }

    private suspend fun recordPublishedKeyPackage(target: Device, event: KeyPackageEvent) {
        MarmotStandIn.seedProfile(target.db, target.owner, "Owner")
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
        val kpBytes = KeyPackageUtils.decodeKeyPackage(Base64.decode(event.content)).toTlsBytes()
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = event.pubKey,
                tlsEncodedMarmotKeyPackage = kpBytes,
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
    }

    private suspend fun pairDevicesOverSas(a: Device, b: Device, label: String = "Second Phone") {
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        assertTrue(a.router.confirmExistingDevice(sessionId, label))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.confirmNewDevice())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        val welcomeWrap = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        val decodedWelcome = assertNotNull(DeviceGroupDelivery.unwrapWelcome(welcomeWrap, b.manager.signer))
        b.manager.ingestWelcome(decodedWelcome)
        b.router.completePendingFirstCommit()
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(a.router.state.value.isLinked)
        assertTrue(b.router.state.value.isLinked)
    }

    private suspend fun drainDeviceGroupEventsBetween(from: Device, fromCursor: Int, to: Device): Int {
        val slice = from.ackedSlice(fromCursor)
        val dgId = to.groups.deviceGroupNostrId()
        for (ev in slice.filterIsInstance<GroupEvent>()) {
            if (dgId != null && ev.groupId()?.equals(dgId, ignoreCase = true) == true) {
                to.router.onGroupEvent(ev)
            }
        }
        return fromCursor + slice.size
    }

    private suspend fun createGovernedRoomForDevice(
        device: Device,
        dana: MarmotStandIn,
        roomKey: KeyPair = KeyPair(),
        accountDevices: Boolean = true,
    ): Pair<HexKey, HexKey> {
        val roomId = roomKey.pubKey.toHexKey()
        MarmotStandIn.seedProfile(device.db, device.owner, "Owner")
        MarmotStandIn.seedProfile(device.db, dana.hex, "Dana")
        val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
        val routingId = dana.createGroup("keyed", GovernanceMarker.describe(keyed, minimumAdmins = 1))
        if (accountDevices) {
            dana.commitLocally(routingId) {
                val activation = dana.manager.stageRequireAccountDevices(routingId)
                dana.manager.installState(routingId, activation.pendingState)
                activation.result
            }
        }
        dana.inviteApp(device.db, device.marmotRepo, device.keys, routingId, roomId = roomId)
        assertTrue(GovernanceGate.isGoverned(device.engine.groupFor(routingId)!!))
        assertEquals(accountDevices, AccountDevicesV1.isRequired(device.engine.groupFor(routingId)!!.view().extensions))
        return roomId to routingId
    }

    private suspend fun seedWireMessage(
        device: Device,
        chatRoomId: HexKey,
        routingId: HexKey,
        content: String,
        createdAt: Long,
    ) {
        val rumor = RumorAssembler.assembleRumor<Event>(
            device.owner,
            eventTemplate<Event>(ChatEvent.KIND, content, createdAt) {},
        )
        val epoch = device.engine.groupFor(routingId)!!.epoch
        val outerId = EventHasher.hashId(
            device.owner,
            createdAt,
            GroupEvent.KIND,
            arrayOf(arrayOf("h", routingId)),
            rumor.id,
        )
        device.db.nostrEventDao().upsert(
            NostrEvent(
                id = outerId,
                pubKey = device.owner,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", routingId)),
                content = "enc",
                sig = "0".repeat(128),
                createdAt = Instant.fromEpochSeconds(createdAt),
            ),
        )
        device.db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = outerId,
                userPublicKey = device.owner,
                publicKey = device.owner,
                encryptedContent = "enc",
                chatRoomId = chatRoomId,
                createdAt = Instant.fromEpochSeconds(createdAt),
                expiresAt = null,
                signature = "0".repeat(128),
            ),
        )
        device.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = rumor.id,
                publicKey = rumor.pubKey,
                chatRoomId = chatRoomId,
                kind = rumor.kind,
                tags = rumor.tags,
                content = rumor.content,
                marmotGroupEventId = outerId,
                directMessageRecipientPublicKey = null,
                createdAt = Instant.fromEpochSeconds(createdAt),
                deletedAt = null,
            ),
        )
        device.db.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = device.owner,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = outerId,
                marmotInnerEventId = rumor.id,
                chatRoomId = chatRoomId,
                content = content,
                messageType = ChatMessage.TYPE_MESSAGE,
                expiresAt = null,
                createdAt = Instant.fromEpochSeconds(createdAt),
                deletedAt = null,
            ),
        )
        device.stores.recordHistoryEventMeta(
            nostrGroupId = routingId,
            eventId = rumor.id,
            epoch = epoch,
            expiresAt = null,
        )
    }

    @Test
    fun ungovernedTwoDeviceAutoSyncAdmitsSiblingTransfersInventoryAndHistory() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Android")
        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "Carol")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Ungoverned Sync Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        seedWireMessage(a, roomId, routingId, "Pre-link ungoverned message", a.now - 10)

        var aCursor = a.acked.size
        var bCursor = b.acked.size

        // Pass 1 on A: sends 477 inventory + 459 PrivateKeyPackageRequest (since A holds 0 KPs for B)
        a.router.syncRooms()
        drainDeviceGroupEventsBetween(a, aCursor, b)
        aCursor = a.acked.size
        b.router.refresh()
        assertEquals(1L, b.router.state.value.chatSyncSummary.remainingExpectedChats)

        // Pass 1 on B: onGroupEvent(459) already queued & flushed 460 handoff; drain 460 back to A
        drainDeviceGroupEventsBetween(b, bCursor, a)
        bCursor = b.acked.size

        // Pass 2 on A: commits bare 445 Add for B, emits 461 SiblingWelcome + 473 HistoryDelivery
        a.now += 1
        a.router.syncRooms()
        drainDeviceGroupEventsBetween(a, aCursor, b)
        aCursor = a.acked.size

        b.router.syncRooms()
        b.router.syncHistory()

        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
        val bRoom = b.db.chatRoomDao().getChatRoomListByUserPublicKey(b.owner)
            .single { it.routingId.equals(routingId, ignoreCase = true) }
        assertEquals(0L, b.router.state.value.chatSyncSummary.remainingExpectedChats)
        val imported = b.db.chatMessageDao().getChatMessagesByChatRoomId(bRoom.chatRoom.id)
        assertTrue(
            imported.any { it.chatMessage.content == "Pre-link ungoverned message" },
            "imported=${imported.map { it.chatMessage.content }} " +
                "aOwed=${a.stores.work.load()?.owed} " +
                "aPending=${a.stores.loadPendingHistoryDeliveries().size} " +
                "bKept=${b.stores.work.load()?.kept?.size} " +
                "bHistory=${b.router.state.value.historyStatus} " +
                "aOutbox=${a.groups.peekOutbox().size}",
        )
    }

    @Test
    fun governedTwoDeviceAutoSyncUsesOwnCommitEnvelopeValidatedByPeerAndReceivesLaterMessages() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        val dana = MarmotStandIn()
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Phone")
        val (roomId, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)
        seedWireMessage(a, roomId, routingId, "Governed pre-link message", a.now - 10)

        var aCursor = a.acked.size
        var bCursor = b.acked.size

        // Pass 1: A requests KPs (459), sends inventory (477), and retags its own leaf via OwnCommitEvent; B answers with 460
        a.router.syncRooms()
        a.acked.drop(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(routingId, ignoreCase = true) == true }
            .forEach { retagCarrier ->
                val msg = dana.inbound.processGroupEvent(retagCarrier) as GroupEventResult.ApplicationMessage
                val inner = assertNotNull(msg.innerEvent)
                assertEquals(OwnCommitEvent.KIND, inner.kind)
                val innerCommit = GovernanceGate.admit(dana.manager.getGroup(routingId)!!, roomId, inner).getOrThrow()
                dana.inbound.processGroupEvent(innerCommit)
            }
        drainDeviceGroupEventsBetween(a, aCursor, b)
        aCursor = a.acked.size
        drainDeviceGroupEventsBetween(b, bCursor, a)
        bCursor = b.acked.size

        // Pass 2: A emits OwnCommitEvent (kind:30371) inside kind:445 carrier (NO bare commit!), plus 461 + 473
        a.now += 1
        a.router.syncRooms()
        val newRoomEvents = a.acked.drop(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(routingId, ignoreCase = true) == true }
        assertEquals(1, newRoomEvents.size, "Expected exactly one OwnCommitEvent carrier on governed room")
        val carrier = newRoomEvents.single()
        val epochBefore = dana.manager.getGroup(routingId)!!.epoch
        val appMsg = dana.inbound.processGroupEvent(carrier) as GroupEventResult.ApplicationMessage
        val innerEnvelope = assertNotNull(appMsg.innerEvent)
        assertEquals(OwnCommitEvent.KIND, innerEnvelope.kind)

        // 3rd peer validates the inner commit via GovernanceGate.admit(...) and advances epoch
        val admittedInnerCommit = GovernanceGate.admit(dana.manager.getGroup(routingId)!!, roomId, innerEnvelope).getOrThrow()
        dana.inbound.processGroupEvent(admittedInnerCommit)
        assertEquals(epochBefore + 1, dana.manager.getGroup(routingId)!!.epoch)

        // Deliver 461 SiblingWelcome + 473 HistoryDelivery to B
        drainDeviceGroupEventsBetween(a, aCursor, b)
        aCursor = a.acked.size
        b.router.syncRooms()
        b.router.syncHistory()

        val bGroup = b.engine.groupManager.getGroup(routingId)
        assertNotNull(bGroup)
        assertTrue(bGroup.isLocalMember())
        val bRoom = b.db.chatRoomDao().getChatRoomListByUserPublicKey(b.owner)
            .single { it.routingId.equals(routingId, ignoreCase = true) }
        assertEquals(0L, b.router.state.value.chatSyncSummary.remainingExpectedChats)
        val bHistory = b.db.chatMessageDao().getChatMessagesByChatRoomId(bRoom.chatRoom.id)
        assertTrue(
            bHistory.any { it.chatMessage.content == "Governed pre-link message" },
            "bHistory=${bHistory.map { it.chatMessage.content }} " +
                "aOwed=${a.stores.work.load()?.owed} " +
                "aPending=${a.stores.loadPendingHistoryDeliveries().size} " +
                "bKept=${b.stores.work.load()?.kept?.size} " +
                "bHistoryStatus=${b.router.state.value.historyStatus}",
        )

        // Verify post-join interoperability: Dana sends a message in the new epoch and both A & B decrypt it
        val postJoinRumor = RumorAssembler.assembleRumor<Event>(
            dana.hex,
            eventTemplate<Event>(9, "Hello multi-device governed room", a.now + 2) {},
        )
        val postJoinEvent = dana.outbound.buildGroupEvent(routingId, postJoinRumor).signedEvent
        val aMsg = a.engine.inbound.processGroupEvent(postJoinEvent) as GroupEventResult.ApplicationMessage
        val bMsg = b.engine.inbound.processGroupEvent(postJoinEvent) as GroupEventResult.ApplicationMessage
        assertEquals("Hello multi-device governed room", assertNotNull(aMsg.innerEvent).content)
        assertEquals("Hello multi-device governed room", assertNotNull(bMsg.innerEvent).content)
    }

    @Test
    fun governedRoomWithoutAccountDevicesIsSkippedWithoutBurningKeyPackages() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        val dana = MarmotStandIn()
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Laptop")
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = false)

        // Seed held KPs directly via B's topUpSiblings so A definitely has stock ready
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        val heldBefore = a.groups.heldFrom(b.groups.trust().ownSlot, a.now)
        assertTrue(heldBefore > 0)
        val ackedBefore = a.acked.size

        a.router.syncRooms()

        val heldAfter = a.groups.heldFrom(b.groups.trust().ownSlot, a.now)
        assertEquals(heldBefore, heldAfter, "Room without AccountDevicesV1 must not burn private KeyPackages")
        val newGroupEvents = a.acked.drop(ackedBefore).filterIsInstance<GroupEvent>()
        assertTrue(
            newGroupEvents.none { it.groupId()?.equals(routingId, ignoreCase = true) == true },
            "Room without AccountDevicesV1 must emit no commit or envelope",
        )
        assertEquals(1, a.engine.groupFor(routingId)!!.members().count { (_, leaf) ->
            (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(a.owner, ignoreCase = true) == true
        })
    }

    @Test
    fun removedDeviceCleanupPurgesRemovedSlotLeavesOnBothUngovernedAndGovernedRooms() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        val dana = MarmotStandIn()
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Old Phone")
        val bSlot = b.groups.trust().ownSlot

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "Carol")
        val ungovernedRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Ungoverned Cleanup Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val ungovernedRoutingId = a.db.chatRoomDao().findChatRoomById(ungovernedRoomId)!!.routingId
        val (govRoomId, govRoutingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        // Stock A with KPs from B and sync both rooms so B is present in both
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        val govSyncCursor = a.acked.size
        a.router.syncRooms()

        // Dana advances governed epoch with A's Add OwnCommitEvent
        val govAddCarrier = a.acked.drop(govSyncCursor).filterIsInstance<GroupEvent>()
            .single { it.groupId()?.equals(govRoutingId, ignoreCase = true) == true }
        val govAddMsg = dana.inbound.processGroupEvent(govAddCarrier) as GroupEventResult.ApplicationMessage
        val govAddInner = GovernanceGate.admit(dana.manager.getGroup(govRoutingId)!!, govRoomId, govAddMsg.innerEvent!!).getOrThrow()
        dana.inbound.processGroupEvent(govAddInner)

        assertEquals(2, a.engine.groupFor(ungovernedRoutingId)!!.members().count { (_, leaf) ->
            (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(a.owner, true) == true
        })
        assertEquals(2, a.engine.groupFor(govRoutingId)!!.members().count { (_, leaf) ->
            (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(a.owner, true) == true
        })

        // Remove B from the device group, then syncRooms() to prune RemovedSlot leaves from both rooms
        assertTrue(a.router.removeDevice(bSlot))
        val cleanupCursor = a.acked.size
        a.now += 1
        a.router.syncRooms()

        val cleanupEvents = a.acked.drop(cleanupCursor).filterIsInstance<GroupEvent>()
        assertTrue(cleanupEvents.any { it.groupId()?.equals(ungovernedRoutingId, ignoreCase = true) == true })
        val govRemoveCarrier = cleanupEvents.single { it.groupId()?.equals(govRoutingId, ignoreCase = true) == true }
        val govRemoveMsg = dana.inbound.processGroupEvent(govRemoveCarrier) as GroupEventResult.ApplicationMessage
        val govRemoveInner = GovernanceGate.admit(dana.manager.getGroup(govRoutingId)!!, govRoomId, govRemoveMsg.innerEvent!!).getOrThrow()
        dana.inbound.processGroupEvent(govRemoveInner)

        assertEquals(1, a.engine.groupFor(ungovernedRoutingId)!!.members().count { (_, leaf) ->
            (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(a.owner, true) == true
        })
        assertEquals(1, a.engine.groupFor(govRoutingId)!!.members().count { (_, leaf) ->
            (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(a.owner, true) == true
        })
    }

    @Test
    fun blockedRoomDoesNotBurnKpsOrStallHealthyRoomAndUnackedAppEventsRetryCleanly() = runBlocking<Unit> {
        val account = KeyPair()
        val peer1 = KeyPair()
        val peer2 = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Tablet")

        val p1Kp = seedPeerProfileAndCurrentKeyPackage(a.db, peer1, "Peer1")
        val blockedRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Blocked Room",
            creator = account,
            peerPublicKey = peer1.pubKey.toHexKey(),
            peerKeyPackage = p1Kp,
        )
        val blockedRoutingId = a.db.chatRoomDao().findChatRoomById(blockedRoomId)!!.routingId

        val p2Kp = seedPeerProfileAndCurrentKeyPackage(a.db, peer2, "Peer2")
        val healthyRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Healthy Room",
            creator = account,
            peerPublicKey = peer2.pubKey.toHexKey(),
            peerKeyPackage = p2Kp,
        )
        val healthyRoutingId = a.db.chatRoomDao().findChatRoomById(healthyRoomId)!!.routingId

        // Hold an unresolved outbound commit obligation on blockedRoom so canPrepareLocalCommit(blockedRoutingId) == false
        val blockerProposal = a.manager.groupManager.stageCommit(blockedRoutingId)
        a.engine.gate.prepare(
            groupId = blockedRoutingId,
            staged = blockerProposal,
            outboundBytes = blockerProposal.result.framedCommitBytes,
            recipientScope = listOf("wss://relay.invalid"),
        )
        assertFalse(a.engine.canPrepareLocalCommit(blockedRoutingId))

        // Stock A with KPs from B, fail ack on first syncRooms() pass so 461 retries on next pass
        val singleHandOff = b.groups.topUpSiblings(b.now).first()
        assertTrue(a.router.onGroupEvent(singleHandOff.signedEvent))

        a.allowAck = true
        a.publishInterceptor = { event ->
            // Let room commit succeed, drop device-group app event ack on first attempt
            (event as? GroupEvent)?.groupId()?.equals(a.groups.deviceGroupNostrId(), ignoreCase = true) != true
        }
        val pass1 = a.router.syncRooms()
        assertTrue(pass1.needsMoreWork)
        assertTrue(a.acked.filterIsInstance<GroupEvent>().none { it.groupId()?.equals(blockedRoutingId, ignoreCase = true) == true })
        assertTrue(a.acked.filterIsInstance<GroupEvent>().any { it.groupId()?.equals(healthyRoutingId, ignoreCase = true) == true })

        // Re-enable acks and verify un-acked 461/477 retry cleanly on tick() -> B joins healthyRoom!
        a.publishInterceptor = null
        val retryCursor = a.acked.size
        a.router.tick()
        drainDeviceGroupEventsBetween(a, retryCursor, b)
        assertTrue(b.engine.groupManager.getGroup(healthyRoutingId)?.isLocalMember() == true)
        assertEquals(null, b.engine.groupManager.getGroup(blockedRoutingId))
    }

    @Test
    fun backgroundPumpAutoSyncsRoomWithoutManualTickOrSyncRooms() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Auto Tablet")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        var pumpCursor = a.acked.size
        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "Peer3")
        val pumpRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Pump Auto Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val pumpRoutingId = a.db.chatRoomDao().findChatRoomById(pumpRoomId)!!.routingId

        a.engine.scheduleDeviceGroupRoomSyncPump(a.router)
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(pumpRoutingId)?.isLocalMember() != true) {
                pumpCursor = drainDeviceGroupEventsBetween(a, pumpCursor, b)
                delay(20L)
            }
        }
        assertTrue(b.engine.groupManager.getGroup(pumpRoutingId)?.isLocalMember() == true)
    }

    @Test
    fun multiProfileIsolationNeverTouchesAnotherProfileRooms() = runBlocking<Unit> {
        val accountA = KeyPair()
        val accountB = KeyPair()
        val peer = KeyPair()
        val sharedDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        databases += sharedDb

        val a1 = Device(accountA, database = sharedDb, bindToDatabase = false)
        val a2 = Device(accountA)
        a1.engine.ensureRestored()
        a2.engine.ensureRestored()
        pairDevicesOverSas(a1, a2, label = "Second")

        // Create a room owned by accountB inside the SAME database bound to accountB's engine
        val otherDevice = Device(accountB, database = sharedDb, bindToDatabase = true)
        otherDevice.engine.ensureRestored()
        MarmotStandIn.seedProfile(sharedDb, otherDevice.owner, "Account B")
        val peerKp = seedPeerProfileAndCurrentKeyPackage(sharedDb, peer, "Carol")
        val otherRoomId = sharedDb.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Account B Private Room",
            creator = accountB,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val otherRoutingId = sharedDb.chatRoomDao().findChatRoomById(otherRoomId)!!.routingId

        a2.groups.topUpSiblings(a2.now).forEach { ev -> a1.router.onGroupEvent(ev.signedEvent) }
        val ackedBefore = a1.acked.size

        a1.router.syncRooms()

        val newEvents = a1.acked.drop(ackedBefore).filterIsInstance<GroupEvent>()
        assertTrue(
            newEvents.none { it.groupId()?.equals(otherRoutingId, ignoreCase = true) == true },
            "Account A must never sync or touch Account B's room in shared DB",
        )
        assertEquals(0, otherDevice.engine.groupFor(otherRoutingId)!!.members().count { (_, leaf) ->
            (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(a1.owner, true) == true
        })
    }

    @Test
    fun unackedGovernedPublishReservesDistinctKeyPackagesAcrossTwoRooms() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana1 = MarmotStandIn()
        val dana2 = MarmotStandIn()
        val (_, routingId1) = createGovernedRoomForDevice(a, dana1, accountDevices = true)
        a.db.unsignedNostrEventDao().deleteAllForPublicKey(a.owner)
        val (_, routingId2) = createGovernedRoomForDevice(a, dana2, accountDevices = true)

        val heldBefore = a.stores.privateKeyPackages.load()!!.held.map { it.ref }.toSet()
        assertTrue(heldBefore.size >= 2, "Expected at least 2 held sibling KPs")

        // Fail publish on BOTH rooms during pass 1 so obligations stay pending.
        a.publishInterceptor = { event ->
            val gid = (event as? GroupEvent)?.groupId()?.lowercase()
            if (gid == routingId1.lowercase() || gid == routingId2.lowercase()) false else true
        }
        val pass1 = a.router.syncRooms()
        assertTrue(pass1.needsMoreWork)

        val pendingAdds = a.stores.loadPendingSiblingAdds()
        assertEquals(2, pendingAdds.size, "Both governed sibling adds must persist durably")
        val reservedRefs = pendingAdds.map { it.keyPackageRef }.toSet()
        assertEquals(2, reservedRefs.size, "Room 1 and Room 2 must reserve distinct KeyPackages")
        val heldAfter = a.stores.privateKeyPackages.load()!!.held.map { it.ref }.toSet()
        assertTrue(reservedRefs.none { it in heldAfter }, "Reserved KPs must be removed from held immediately")

        // Confirm both delayed commits and reconcile -> sibling joins BOTH rooms!
        a.publishInterceptor = null
        val cursor = a.acked.size
        for (pending in pendingAdds) {
            val outcome = a.engine.confirmPublished(pending.obligationId, pending.carrierId)
            assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)
        }
        a.router.syncRooms()
        drainDeviceGroupEventsBetween(a, cursor, b)
        assertTrue(b.engine.groupManager.getGroup(routingId1)?.isLocalMember() == true, "Sibling must join room 1")
        assertTrue(b.engine.groupManager.getGroup(routingId2)?.isLocalMember() == true, "Sibling must join room 2")
        assertTrue(a.stores.loadPendingSiblingAdds().isEmpty())
    }

    @Test
    fun governedSiblingAddFollowThroughSurvivesColdRestartBeforeConfirm() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Tablet")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        // Stage governed add while publish fails -> durable obligation + PendingSiblingAdd survive.
        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pendingBeforeRestart = a.stores.loadPendingSiblingAdds()
        assertEquals(1, pendingBeforeRestart.size)
        val pending = pendingBeforeRestart.single()
        assertTrue(a.db.marmotPublishObligationDao().getAll().any { it.obligationId.equals(pending.obligationId, true) })

        // Cold restart A over the exact same database (wiping all in-memory maps/follow-ups).
        a.engine.awaitDrained()
        val aRestarted = Device(account, database = a.db, now = a.now)
        aRestarted.engine.ensureRestored()
        val cursor = aRestarted.acked.size

        // Delayed broadcast confirms the commit AFTER restart (no in-memory follow-up exists).
        val outcome = aRestarted.engine.confirmPublished(pending.obligationId, pending.carrierId)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)

        // syncRooms reconciles the durable PendingSiblingAdd -> emits kind:461 + Repair + OwedHistory!
        aRestarted.router.syncRooms()
        drainDeviceGroupEventsBetween(aRestarted, cursor, b)
        assertTrue(aRestarted.stores.loadPendingSiblingAdds().isEmpty())
        assertTrue(aRestarted.stores.privateKeyPackages.load()!!.repairs.any {
            it.chat.equals(routingId, ignoreCase = true) && it.ref.equals(pending.keyPackageRef, ignoreCase = true)
        })
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun ungovernedSiblingAddAndRetagPersistCommitRowsAndRecoverAfterUnackedPublish() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Laptop")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerU")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Ungoverned Recovery",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        // Fail commit publish -> must persist MarmotCommitResult + BroadcastNostrEventRequest + PendingSiblingAdd.
        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        val pass1 = a.router.syncRooms()
        assertTrue(pass1.needsMoreWork)
        assertFalse(a.engine.canPrepareLocalCommit(routingId))
        val pending = a.stores.loadPendingSiblingAdds().single()
        assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        assertTrue(a.db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().any { it.nostrEventId.equals(pending.carrierId, true) })

        // Cold restart + delayed confirm -> resolves obligation, delivers Welcome, sibling joins!
        a.engine.awaitDrained()
        val aRestarted = Device(account, database = a.db, now = a.now)
        aRestarted.engine.ensureRestored()
        val cursor = aRestarted.acked.size
        assertEquals(
            MarmotEngine.CommitApplyOutcome.APPLIED,
            aRestarted.engine.confirmPublished(pending.obligationId, pending.carrierId),
        )
        assertTrue(aRestarted.engine.canPrepareLocalCommit(routingId))
        aRestarted.router.syncRooms()
        drainDeviceGroupEventsBetween(aRestarted, cursor, b)
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
        assertTrue(aRestarted.stores.loadPendingSiblingAdds().isEmpty())
    }

    @Test
    fun offlineSyncRoomsDeduplicatesAppEventsAndDoesNotAdvanceSenderRatchet() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Offline Phone")

        val dgId = assertNotNull(a.groups.deviceGroupNostrId())
        val dgRoomId = a.db.marmotRoutingDao().chatRoomIdFor(dgId)
        a.allowAck = false
        // Advance clock far enough that heartbeat / periodic sends are due.
        a.now += 7 * 24 * 3600L

        val pass1 = a.router.syncRooms()
        assertFalse(pass1.madeProgress, "Offline pass with zero acks must not report madeProgress")
        assertTrue(pass1.needsMoreWork)
        val ratchetAfterPass1 = a.db.marmotSenderRatchetDao().forChatRoomId(dgRoomId)?.applicationGeneration ?: 0
        val attemptsAfterPass1 = a.attempts.size

        repeat(4) {
            val pass = a.router.syncRooms()
            assertFalse(pass.madeProgress, "Repeated offline pass must not reset backoff via madeProgress")
            assertTrue(pass.needsMoreWork)
        }
        val ratchetAfterPass5 = a.db.marmotSenderRatchetDao().forChatRoomId(dgRoomId)?.applicationGeneration ?: 0
        assertEquals(
            ratchetAfterPass1,
            ratchetAfterPass5,
            "Repeated offline syncRooms passes must not advance the device-group MLS sender ratchet",
        )
        assertTrue(
            a.attempts.size <= attemptsAfterPass1 * 5,
            "Offline retries must reuse deduped pending events without unbounded growth",
        )
    }

    @Test
    fun creatingRoomAfterPumpBecomesIdleRearmsPumpAndSyncsAutomatically() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Rearm Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        // Let the initial room sync pump run and go idle with zero rooms.
        delay(200L)
        val cursor = a.acked.size
        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerIdle")

        // Create a brand new room WITHOUT calling syncRooms() or scheduleDeviceGroupRoomSyncPump().
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Rearm Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        var drainCursor = cursor
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                drainCursor = drainDeviceGroupEventsBetween(a, drainCursor, b)
                delay(20L)
            }
        }
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun outboundAppEventOutboxSurvivesRestartAndDeprioritizesFailingHeadEvent() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Persist Phone")
        val dgId = assertNotNull(a.groups.deviceGroupNostrId())

        // Create two real GroupEvents (bad head event that always times out / fails, plus healthy event).
        val badRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = a.owner,
            ev = eventTemplate<Event>(kind = 463, description = "bad", createdAt = a.now) {},
        )
        val goodRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = a.owner,
            ev = eventTemplate<Event>(kind = 463, description = "good", createdAt = a.now + 1) {},
        )
        val badEvent = a.manager.buildGroupMessage(dgId, badRumor).signedEvent
        val goodEvent = a.manager.buildGroupMessage(dgId, goodRumor).signedEvent
        a.stores.savePendingOutboundAppEvents(
            listOf(
                PersistedOutboundAppEvent(logicalKey = "test-bad", eventJson = badEvent.toJson()),
                PersistedOutboundAppEvent(logicalKey = "test-good", eventJson = goodEvent.toJson()),
            ),
        )

        // Cold restart A over same DB -> persisted app events reload, failing head event rotates behind healthy event!
        a.engine.awaitDrained()
        val aRestarted = Device(account, database = a.db, now = a.now)
        val restartedRouter = assertNotNull(aRestarted.engine.deviceGroupRouter)
        aRestarted.engine.deviceGroupRoomSyncBaseDelayMsForTest = 60_000L
        restartedRouter.outboxFlushBudgetMs = 150L
        restartedRouter.outboxRetryInitialDelayMs = 60_000L
        aRestarted.publishInterceptor = { event ->
            when (event.id) {
                badEvent.id -> CompletableDeferred<Boolean>().await()
                goodEvent.id -> true
                else -> true
            }
        }
        // ensureRestored() triggers Flush 1 automatically: badEvent is at head, hangs past budget, and gets deprioritized.
        aRestarted.engine.ensureRestored()
        assertFalse(aRestarted.acked.any { it.id == badEvent.id })
        assertFalse(aRestarted.acked.any { it.id == goodEvent.id })

        // Flush 2: goodEvent is now ahead of deprioritized badEvent and gets ACKed and removed from durable store!
        restartedRouter.flushDeviceGroupOutbox()
        assertTrue(aRestarted.acked.any { it.id == goodEvent.id }, "Healthy event must not be starved by timing-out head event")
        val remaining = aRestarted.stores.loadPendingOutboundAppEvents()
        assertEquals(listOf("test-bad"), remaining.map { it.logicalKey })
    }

    @Test
    fun concurrentConfirmBeforeAddSiblingReturnsStillFinalizesAndDeliversWelcome() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Race Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        var simulatedWorkerRan = false
        val cursor = a.acked.size
        // Simulate the Room-observed broadcast worker confirming the commit *during* publisher.publish,
        // so addSiblingToRoom's own engine.confirmPublished receives NOT_APPLICABLE.
        a.publishInterceptor = { event ->
            val gid = (event as? GroupEvent)?.groupId()?.lowercase()
            if (!simulatedWorkerRan && gid == routingId.lowercase()) {
                simulatedWorkerRan = true
                val pending = a.stores.loadPendingSiblingAdds().single()
                val outcome = a.engine.confirmPublished(pending.obligationId, event.id)
                assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)
                true
            } else {
                true
            }
        }
        val pass = a.router.syncRooms()
        assertTrue(simulatedWorkerRan)
        assertTrue(pass.madeProgress)

        // Wait for async launchEngineTask finalization without retiring a.engine (awaitDrained retires it).
        withTimeout(5_000L) {
            while (a.stores.loadPendingSiblingAdds().isNotEmpty()) {
                delay(20L)
            }
        }
        a.router.syncRooms()
        var drainCursor = cursor
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                drainCursor = drainDeviceGroupEventsBetween(a, drainCursor, b)
                delay(20L)
            }
        }
        assertTrue(a.stores.loadPendingSiblingAdds().isEmpty())
        assertTrue(a.stores.privateKeyPackages.load()!!.repairs.any {
            it.chat.equals(routingId, ignoreCase = true)
        })
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun reconcilePendingSiblingAddsHonorsM9RejectedRecoveryAndSkipsSupersededCommits() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "M9 Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana1 = MarmotStandIn()
        val dana2 = MarmotStandIn()
        val (_, routingId1) = createGovernedRoomForDevice(a, dana1, accountDevices = true)
        a.db.unsignedNostrEventDao().deleteAllForPublicKey(a.owner)
        val (_, routingId2) = createGovernedRoomForDevice(a, dana2, accountDevices = true)

        a.publishInterceptor = { event ->
            val gid = (event as? GroupEvent)?.groupId()?.lowercase()
            if (gid == routingId1.lowercase() || gid == routingId2.lowercase()) false else true
        }
        a.router.syncRooms()
        val pendingByRoom = a.stores.loadPendingSiblingAdds().associateBy { it.routingId.lowercase() }
        val pendingM9 = assertNotNull(pendingByRoom[routingId1.lowercase()])
        val pendingSuperseded = assertNotNull(pendingByRoom[routingId2.lowercase()])

        // Case A (M9 soft-discard): snapshot real pending obligation bytes before deleting obligation
        // so recovery executes real MarmotEngine.recoverRejectedCommit and installs the sibling leaf.
        val m9ObligationBytes = assertNotNull(
            a.engine.pendingObligationBytes(pendingM9.obligationId, pendingM9.carrierId),
        )
        val m9Row = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pendingM9.carrierId))
        a.engine.discardRejected(pendingM9.obligationId)
        a.db.marmotCommitResultDao().upsert(
            m9Row.copy(rejectedObligationBytes = m9ObligationBytes, confirmedAt = null, deletedAt = null),
        )

        // Case B (superseded): deletedAt != null with confirmedAt == null -> must drop without creating Repair.
        a.db.marmotPublishObligationDao().delete(pendingSuperseded.obligationId)
        val supRow = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pendingSuperseded.carrierId))
        a.db.marmotCommitResultDao().upsert(
            supRow.copy(confirmedAt = null, deletedAt = Instant.fromEpochSeconds(a.now)),
        )

        // Keep both rooms unacked during reconciliation so routingId2 isn't finalized by a fresh commit.
        a.router.syncRooms()

        val remainingIds = a.stores.loadPendingSiblingAdds().map { it.obligationId.lowercase() }
        assertTrue(pendingM9.obligationId.lowercase() in remainingIds, "M9-recoverable PendingSiblingAdd must be retained")
        assertTrue(pendingSuperseded.obligationId.lowercase() !in remainingIds, "Superseded PendingSiblingAdd must be dropped")
        assertTrue(a.stores.privateKeyPackages.load()!!.repairs.none {
            it.chat.equals(routingId2, ignoreCase = true)
        })

        // Simulate M9 echo recovery on the retained commit -> installs real MLS state (with sibling leaf)
        // and sets confirmedAt; reconciliation then finalizes it and creates Repair.
        val recovered = a.engine.recoverRejectedCommit(
            obligationBytes = m9ObligationBytes,
            commitEventId = pendingM9.carrierId,
        )
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, recovered)
        a.router.syncRooms()
        assertTrue(pendingM9.obligationId.lowercase() !in a.stores.loadPendingSiblingAdds().map { it.obligationId.lowercase() })
        assertTrue(a.stores.privateKeyPackages.load()!!.repairs.any {
            it.chat.equals(routingId1, ignoreCase = true) && it.ref.equals(pendingM9.keyPackageRef, ignoreCase = true)
        })
    }

    @Test
    fun fullAppOutboxDefersFinalizationAndRepairsWithoutAdvancingPublishedAt() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Cap Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dgId = assertNotNull(a.groups.deviceGroupNostrId())
        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerCap")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Outbox Cap Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        // Stage and confirm an unfinalized PendingSiblingAdd by filling the app outbox first.
        val dummyRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = a.owner,
            ev = eventTemplate<Event>(kind = 463, description = "filler", createdAt = a.now) {},
        )
        val dummyEventJson = a.manager.buildGroupMessage(dgId, dummyRumor).signedEvent.toJson()
        val fillers = (0 until 256).map { idx ->
            PersistedOutboundAppEvent(logicalKey = "filler:$idx", eventJson = dummyEventJson)
        }
        // Hold room commit unacked so we get a PendingSiblingAdd, then confirm it while outbox is full.
        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()
        assertEquals(
            MarmotEngine.CommitApplyOutcome.APPLIED,
            a.engine.confirmPublished(pending.obligationId, pending.carrierId),
        )

        // Seed a full persisted outbox + an existing Repair due for re-broadcast, and cold-restart.
        a.engine.awaitDrained()
        val aRestarted = Device(account, database = a.db, now = a.now + 3600L)
        aRestarted.engine.ensureRestored()
        aRestarted.allowAck = false
        val originalPublishedAt = a.now - 10_000L
        aRestarted.stores.privateKeyPackages.save(
            (aRestarted.stores.privateKeyPackages.load() ?: PrivateKeyPackages()).copy(
                repairs = listOf(
                    PrivateKeyPackages.Repair(
                        toSlot = pending.slot,
                        chat = routingId,
                        ref = pending.keyPackageRef,
                        notAfter = pending.keyPackageNotAfter,
                        publishedAt = originalPublishedAt,
                        content = "dummy-repair",
                    ),
                ),
            ),
        )
        aRestarted.stores.savePendingOutboundAppEvents(fillers)

        val pass = aRestarted.router.syncRooms()
        assertTrue(pass.needsMoreWork, "Full outbox must report needsMoreWork")
        assertTrue(
            aRestarted.stores.loadPendingSiblingAdds().any { it.obligationId.equals(pending.obligationId, true) },
            "PendingSiblingAdd must remain durable while outbox is full",
        )
        val afterRepair = aRestarted.stores.privateKeyPackages.load()!!.repairs.single {
            it.chat.equals(routingId, true)
        }
        assertEquals(originalPublishedAt, afterRepair.publishedAt, "Repair.publishedAt must not advance when outbox is full")

        // Drain fillers and confirm finalization now succeeds cleanly.
        aRestarted.allowAck = true
        aRestarted.stores.savePendingOutboundAppEvents(emptyList())
        aRestarted.engine.awaitDrained()
        val aDrained = Device(account, database = a.db, now = a.now + 3601L)
        aDrained.engine.ensureRestored()
        aDrained.router.syncRooms()
        assertTrue(aDrained.stores.loadPendingSiblingAdds().isEmpty())
    }

    @Test
    fun staleWorkSavePreservesNewerOwedAtInOverlay() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        a.engine.ensureRestored()
        val slot = "a".repeat(64)
        val chat = "b".repeat(64)

        a.stores.recordOwedHistory(DeviceGroupWork.OwedHistory(chat = chat, slot = slot, owedAt = 500L))
        // Saving a stale work snapshot carrying an older owedAt for the same (slot, chat) must keep 500L.
        a.stores.work.save(DeviceGroupWork(owed = listOf(DeviceGroupWork.OwedHistory(chat = chat, slot = slot, owedAt = 100L))))

        val persisted = assertNotNull(a.stores.work.load())
        val entry = persisted.owed.single { it.slot.equals(slot, true) && it.chat.equals(chat, true) }
        assertEquals(500L, entry.owedAt)
    }

    @Test
    fun sameProcessLeaveAndRejoinRearmsIdlePumpAndRollbackDoesNotLatch() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Rejoin Tablet")

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerR")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Rejoin Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val localRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
        val routingId = localRoom.routingId
        val encodedState = assertNotNull(a.engine.store.load(routingId))

        // Simulate leaving the room so it is unlatched and the room-sync pass settles idle.
        a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(leftGroupAt = Instant.fromEpochSeconds(a.now)))
        a.engine.forgetKnownOrdinaryRoom(routingId)
        a.router.syncRooms()
        delay(60L)

        // Rolled-back outer tx save must NOT falsely latch routingId.
        var rolledBack = false
        try {
            a.db.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(leftGroupAt = null))
                    a.engine.store.save(routingId, encodedState)
                    error("simulated outer tx rollback")
                }
            }
        } catch (_: IllegalStateException) {
            rolledBack = true
        }
        assertTrue(rolledBack)
        // Wait briefly for post-tx barrier to observe committed == false without latching.
        delay(80L)

        // Now top up B's key packages, durably rejoin, and save outside tx: idle pump must re-arm and add B.
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        var cursor = a.acked.size
        a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(leftGroupAt = null))
        a.engine.store.save(routingId, encodedState)
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                cursor = drainDeviceGroupEventsBetween(a, cursor, b)
                delay(20L)
            }
        }
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun m9ExactEchoRecoveryRearmsIdlePumpAndFinalizesPendingSiblingAdd() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "M9 Auto Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerM9")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "M9 Auto Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val routingId = a.db.chatRoomDao().findChatRoomById(roomId)!!.routingId

        // Hold room commit unacked so we get a PendingSiblingAdd, snapshot obligation bytes (as BroadcastWorker does),
        // then soft-discard it (M9).
        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()
        val rejectedBytes = assertNotNull(a.engine.pendingObligationBytes(pending.obligationId, pending.carrierId))
        val commitRow = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        a.db.marmotCommitResultDao().upsert(commitRow.copy(rejectedObligationBytes = rejectedBytes))
        assertTrue(a.engine.discardRejected(pending.obligationId, pending.carrierId))

        // With pump idle and publish unblocked, exact-echo recovery must re-arm the pump automatically
        // (without manual syncRooms()), finalize PendingSiblingAdd, emit Repair/kind:461, and admit B.
        a.publishInterceptor = null
        var cursor = a.acked.size
        val outcome = a.engine.recoverRejectedCommit(rejectedBytes, pending.carrierId)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)

        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                cursor = drainDeviceGroupEventsBetween(a, cursor, b)
                delay(20L)
            }
        }
        assertTrue(a.stores.loadPendingSiblingAdds().isEmpty())
        assertTrue(a.stores.privateKeyPackages.load()!!.repairs.any {
            it.chat.equals(routingId, ignoreCase = true) && it.ref.equals(pending.keyPackageRef, ignoreCase = true)
        })
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun softDeleteUnlatchesRoomSoSameProcessRejoinRearmsIdlePump() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "SoftDel Tablet")

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerSD")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "SoftDelete Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val localRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
        val routingId = localRoom.routingId
        val encodedState = assertNotNull(a.engine.store.load(routingId))

        // Soft-delete through DatabaseChatRepository (must unlatch knownOrdinaryRoomIds).
        val repo = DatabaseChatRepository(a.db, CoroutineScope(Dispatchers.Default))
        repo.softDeleteChatRoom(localRoom.chatRoom) {}
        a.router.syncRooms()
        delay(60L)

        // Now top up B's key packages, reopen the room, and save outside tx -> idle pump must re-arm and add B.
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        var cursor = a.acked.size
        a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(deletedAt = null, leftGroupAt = null))
        a.engine.store.save(routingId, encodedState)
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                cursor = drainDeviceGroupEventsBetween(a, cursor, b)
                delay(20L)
            }
        }
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun concurrentForgetCancelsStalePostTxRearmLatch() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "StaleLatch Tablet")

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerSL")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Stale Latch Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val localRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
        val routingId = localRoom.routingId
        val encodedState = assertNotNull(a.engine.store.load(routingId))

        a.engine.forgetKnownOrdinaryRoom(routingId)
        val forgetInsideTx = CompletableDeferred<Unit>()
        // Launch an outer tx that commits while forgetKnownOrdinaryRoom cancels its pending rearm token
        // before the barrier completes; a subsequent save after rejoin must still re-arm the idle pump.
        a.db.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                a.engine.store.save(routingId, encodedState)
                a.engine.forgetKnownOrdinaryRoom(routingId)
                forgetInsideTx.complete(Unit)
            }
        }
        forgetInsideTx.await()
        delay(80L)

        // Top up B's key packages and save outside tx; because the stale barrier token was invalidated,
        // routingId is NOT latched and the idle pump re-arms cleanly to admit sibling B.
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        var cursor = a.acked.size
        a.engine.store.save(routingId, encodedState)
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                cursor = drainDeviceGroupEventsBetween(a, cursor, b)
                delay(20L)
            }
        }
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun staleNonOuterSaveCallbackAfterConcurrentForgetDoesNotRelatchRoom() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 20L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "GenGuard Tablet")

        val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerGG")
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Gen Guard Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val localRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
        val routingId = localRoom.routingId
        val encodedState = assertNotNull(a.engine.store.load(routingId))
        val routedStore = a.engine.store as RoutedMlsGroupStateStore

        val staleGen = routedStore.beginOrdinaryRoomSave!!.invoke(routingId)
        a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(leftGroupAt = Instant.fromEpochSeconds(a.now)))
        a.engine.forgetKnownOrdinaryRoom(routingId)
        assertEquals(1, a.engine.roomForgetGenerationsSizeForTest(), "In-flight save must retain forget generation")
        a.router.syncRooms()
        delay(60L)

        // Simulate a stale non-outer save callback arriving after forgetKnownOrdinaryRoom bumped generation.
        routedStore.finishOrdinaryRoomSave!!.invoke(routingId, true, false, staleGen)
        assertEquals(0, a.engine.roomForgetGenerationsSizeForTest(), "Forget generation must be pruned once save settles")

        // An idle forgetKnownOrdinaryRoom must not retain any entry in roomForgetGenerations.
        a.engine.forgetKnownOrdinaryRoom(routingId)
        assertEquals(0, a.engine.roomForgetGenerationsSizeForTest(), "Idle forget must not retain generation entry")

        // Reopen and perform a real save outside tx; because the stale callback was ignored,
        // the room is still unlatched and the idle pump must re-arm and admit sibling B.
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        var cursor = a.acked.size
        a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(leftGroupAt = null))
        a.engine.store.save(routingId, encodedState)
        withTimeout(5_000L) {
            while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                cursor = drainDeviceGroupEventsBetween(a, cursor, b)
                delay(20L)
            }
        }
        assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
    }

    @Test
    fun oversizedInventory257PagesDefersBeforeEncryptionWithoutAdvancingSenderRatchet() = runBlocking<Unit> {
        // Exact boundary checks matching LinkChatInventory.PAGE_SIZE without clamping to 256.
        assertEquals(1, DeviceGroupRouter.estimateInventoryPages(0))
        assertEquals(1, DeviceGroupRouter.estimateInventoryPages(LinkChatInventory.PAGE_SIZE))
        assertEquals(2, DeviceGroupRouter.estimateInventoryPages(LinkChatInventory.PAGE_SIZE + 1))
        assertEquals(
            256,
            List(256 * LinkChatInventory.PAGE_SIZE) { it }.chunked(LinkChatInventory.PAGE_SIZE).size,
        )
        assertEquals(256, DeviceGroupRouter.estimateInventoryPages(256 * LinkChatInventory.PAGE_SIZE))
        assertEquals(257, DeviceGroupRouter.estimateInventoryPages(256 * LinkChatInventory.PAGE_SIZE + 1))

        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "InvCap Tablet")
        val dgId = assertNotNull(a.groups.deviceGroupNostrId())

        // Run baseline sync so heartbeat, pq-seed, and initial inventory (rev 1) are already settled.
        a.router.syncRooms()

        // Create a non-AccountDevices room so CLOSED inventory count increments (forcing a fresh inventory)
        // without triggering sibling add or key-package requests.
        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, accountDevices = false)

        val mlsBefore = assertNotNull(a.stores.mls.load(dgId))
        val ratchetBefore = a.stores.mls.loadSenderRatchet(dgId)
        val ackedBefore = a.acked.size

        // 32,769 listed chats -> 257 pages (> 256 cap): must defer BEFORE chatInventory encryption.
        a.router.inventoryListedCountOverrideForTest = 256 * LinkChatInventory.PAGE_SIZE + 1
        a.router.syncRooms()
        assertEquals(ackedBefore, a.acked.size, "257-page inventory must not publish any outbound event")
        assertTrue(
            a.stores.loadPendingOutboundAppEvents().none { it.logicalKey.startsWith("inventory:") },
            "257-page inventory must not enqueue partial inventory events",
        )
        assertContentEquals(mlsBefore, a.stores.mls.load(dgId), "257-page deferral must not mutate device-group MLS state")
        assertContentEquals(
            ratchetBefore,
            a.stores.mls.loadSenderRatchet(dgId),
            "257-page deferral must not advance device-group sender ratchet",
        )

        // 32,768 listed chats -> 256 pages (fits in empty 256-slot outbox): inventory publishes cleanly.
        a.router.inventoryListedCountOverrideForTest = 256 * LinkChatInventory.PAGE_SIZE
        a.router.syncRooms()
        assertTrue(a.acked.size > ackedBefore, "256-page inventory must fit and publish cleanly")
    }

    @Test
    fun asyncConfirmCallbackRetiringDuringWithStateTransitionDoesNotLeakUncaughtException() = runBlocking<Unit> {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val scopedHandler = CoroutineExceptionHandler { _, throwable ->
            uncaught.add(throwable)
        }
        val scopedEngineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + scopedHandler)
        val account = KeyPair()
        val a = Device(account, engineScope = scopedEngineScope)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "Retire Race Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        var capturedCarrierId: HexKey? = null
        // Defer publish so addSiblingToRoom persists PendingSiblingAdd and releases DeviceGroupRouter.mutex
        // without calling confirmPublished synchronously.
        a.publishInterceptor = { event ->
            val gid = (event as? GroupEvent)?.groupId()?.lowercase()
            if (capturedCarrierId == null && gid == routingId.lowercase()) {
                capturedCarrierId = event.id
                false
            } else {
                true
            }
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()
        assertEquals(assertNotNull(capturedCarrierId), pending.carrierId)

        val retiredDuringFinalize = AtomicBoolean(false)
        try {
            a.router.beforeFinalizePendingSiblingAddTransitionForTest = {
                a.router.beforeFinalizePendingSiblingAddTransitionForTest = null
                retiredDuringFinalize.set(true)
                // Flip active = false right before engine.withStateTransition throws
                // IllegalStateException("The profile's Marmot engine has been retired").
                a.engine.cancelForWipe()
            }
            val outcome = a.engine.confirmPublished(pending.obligationId, pending.carrierId)
            assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)

            withTimeout(5_000L) {
                while (!retiredDuringFinalize.get()) {
                    delay(10L)
                }
            }
            a.engine.awaitDrained()

            assertTrue(retiredDuringFinalize.get(), "Expected finalizePendingSiblingAddLocked to hit retirement hook")
            assertTrue(
                uncaught.isEmpty(),
                "Expected no uncaught exception from retired async confirmCallback, got: $uncaught",
            )
            assertTrue(
                a.stores.loadPendingSiblingAdds().any {
                    it.obligationId.equals(pending.obligationId, ignoreCase = true)
                },
                "Durable PendingSiblingAdd must remain persisted for reconciliation on next startup",
            )
        } finally {
            a.router.beforeFinalizePendingSiblingAddTransitionForTest = null
        }
    }

    @Test
    fun reconcileDropsConfirmedPendingAddWhenSiblingLeafIsAbsentOrRoomLeft() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "StaleLeaf Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()

        // Mark commitRow confirmed WITHOUT applying the commit into the live MLS group
        // so the sibling leaf is absent from live group state during reconciliation.
        a.db.marmotPublishObligationDao().delete(pending.obligationId)
        val row = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        a.db.marmotCommitResultDao().upsert(
            row.copy(confirmedAt = Instant.fromEpochSeconds(a.now), deletedAt = null),
        )

        a.router.syncRooms()
        assertTrue(
            a.stores.loadPendingSiblingAdds().none {
                it.obligationId.equals(pending.obligationId, ignoreCase = true)
            },
            "Confirmed PendingSiblingAdd without live sibling leaf must be dropped",
        )
        assertTrue(
            a.stores.privateKeyPackages.load()?.repairs.orEmpty().none {
                it.chat.equals(routingId, ignoreCase = true) && it.ref.equals(pending.keyPackageRef, ignoreCase = true)
            },
            "Dropped stale PendingSiblingAdd must not emit Repair or SiblingWelcome",
        )

        // Sub-case 2: simultaneous deletedAt != null && confirmedAt != null must drop without finalizing.
        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        a.router.syncRooms()
        val pendingDeletedAndConfirmed = a.stores.loadPendingSiblingAdds().single()
        a.db.marmotPublishObligationDao().delete(pendingDeletedAndConfirmed.obligationId)
        val row2 = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pendingDeletedAndConfirmed.carrierId))
        a.db.marmotCommitResultDao().upsert(
            row2.copy(
                confirmedAt = Instant.fromEpochSeconds(a.now),
                deletedAt = Instant.fromEpochSeconds(a.now),
            ),
        )
        a.router.syncRooms()
        assertTrue(
            a.stores.loadPendingSiblingAdds().none {
                it.obligationId.equals(pendingDeletedAndConfirmed.obligationId, ignoreCase = true)
            },
            "Simultaneously deleted and confirmed PendingSiblingAdd must be dropped",
        )
        assertTrue(
            a.stores.privateKeyPackages.load()?.repairs.orEmpty().none {
                it.chat.equals(routingId, ignoreCase = true) &&
                    it.ref.equals(pendingDeletedAndConfirmed.keyPackageRef, ignoreCase = true)
            },
        )

        // Sub-case 3: room deleted (removed from groupManager and activeOwnRoomExists == false) must drop.
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        a.router.syncRooms()
        val pendingRoomLeft = a.stores.loadPendingSiblingAdds().single()
        a.db.marmotPublishObligationDao().delete(pendingRoomLeft.obligationId)
        val row3 = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pendingRoomLeft.carrierId))
        a.db.marmotCommitResultDao().upsert(
            row3.copy(confirmedAt = Instant.fromEpochSeconds(a.now), deletedAt = null),
        )
        val localRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(
            a.db.marmotRoutingDao().chatRoomIdFor(routingId),
        ))
        a.db.chatRoomDao().upsert(localRoom.chatRoom.copy(leftGroupAt = Instant.fromEpochSeconds(a.now)))
        a.engine.groupManager.removeGroupState(routingId)
        a.router.syncRooms()
        assertTrue(
            a.stores.loadPendingSiblingAdds().none {
                it.obligationId.equals(pendingRoomLeft.obligationId, ignoreCase = true)
            },
            "Confirmed PendingSiblingAdd for a left/deleted room must be dropped",
        )
    }

    @Test
    fun reconcilePrunesExpiredM9PendingSiblingAddAfterAgeBound() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "AgeBound Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()
        val m9Bytes = assertNotNull(a.engine.pendingObligationBytes(pending.obligationId, pending.carrierId))
        val row = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        a.engine.discardRejected(pending.obligationId)
        a.db.marmotCommitResultDao().upsert(
            row.copy(rejectedObligationBytes = m9Bytes, confirmedAt = null, deletedAt = null),
        )

        val baseCreatedAt = pending.createdAt
        // Clock skew backwards must retain M9 entry.
        a.now = baseCreatedAt - 60L
        a.router.syncRooms()
        assertTrue(a.stores.loadPendingSiblingAdds().any { it.obligationId.equals(pending.obligationId, ignoreCase = true) })

        // Just before age bound must retain M9 entry.
        a.now = baseCreatedAt + DeviceGroupRouter.MAX_M9_PENDING_SIBLING_ADD_AGE_SECONDS - 1L
        a.router.syncRooms()
        assertTrue(a.stores.loadPendingSiblingAdds().any { it.obligationId.equals(pending.obligationId, ignoreCase = true) })

        // At age bound must atomically expire the old M9 commit row + continuation so a later
        // relay echo can never recover the old Add without its continuation.
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        a.now = baseCreatedAt + DeviceGroupRouter.MAX_M9_PENDING_SIBLING_ADD_AGE_SECONDS
        a.router.syncRooms()
        val expiredCommitRow = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        assertNull(expiredCommitRow.rejectedObligationBytes, "Expired M9 commit row must clear rejectedObligationBytes")
        assertNotNull(expiredCommitRow.deletedAt, "Expired M9 commit row must be marked deletedAt/superseded")
        assertEquals(
            MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
            a.engine.recoverRejectedCommit(obligationBytes = m9Bytes, commitEventId = pending.carrierId),
            "Old relay echo after M9 expiry must NOT recover the expired AddSibling commit",
        )
        assertEquals(
            MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
            a.engine.recoverRejectedCommit(obligationBytes = m9Bytes, commitEventId = null),
            "Old relay echo with null commitEventId after M9 expiry must NOT recover the expired AddSibling commit",
        )
        val postExpiryAdds = a.stores.loadPendingSiblingAdds()
        assertTrue(
            postExpiryAdds.none { it.obligationId.equals(pending.obligationId, ignoreCase = true) },
            "Expired M9 PendingSiblingAdd must be pruned at age bound",
        )
        assertEquals(1, postExpiryAdds.size, "Expected a fresh AddSibling to be planned once expired M9 entry is pruned")
        val freshPending = postExpiryAdds.single()
        // Publish and confirm the fresh commit -> reconciliation finalizes cleanly.
        val freshEvent = a.db.nostrEventDao().getNostrEventById(freshPending.carrierId)
        assertNotNull(freshEvent)
        val freshOutcome = a.engine.confirmPublished(freshPending.obligationId, freshPending.carrierId)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, freshOutcome)
        a.publishInterceptor = null
        a.router.syncRooms()
        assertTrue(
            a.stores.loadPendingSiblingAdds().isEmpty(),
            "Fresh sibling add after M9 expiration should complete cleanly",
        )
    }

    @Test
    fun realMultiPageInventoryPaginationEnforcesExactOutboxCapAndIgnoresClosedRooms() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "MultiPage Tablet")
        val dgId = assertNotNull(a.groups.deviceGroupNostrId())
        val bSlot = b.groups.trust().ownSlot.lowercase()

        // Settle baseline heartbeat, pq-seed, and initial inventory (rev 1) before filling the outbox
        // so the 255-slot test specifically checks chatInventory deferral without heartbeat taking slot 256.
        a.router.syncRooms()

        // Create 129 real LISTED AccountDevicesV1 rooms (2 real pages at PAGE_SIZE = 128)
        // plus 1 real CLOSED non-AccountDevicesV1 room.
        val listedCount = LinkChatInventory.PAGE_SIZE + 1
        repeat(listedCount) { idx ->
            val peer = KeyPair()
            val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerMP$idx")
            a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "MP Room $idx",
                creator = account,
                peerPublicKey = peer.pubKey.toHexKey(),
                peerKeyPackage = peerKp,
            )
        }
        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, accountDevices = false)

        val dummyRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = a.owner,
            ev = eventTemplate<Event>(kind = 463, description = "filler", createdAt = a.now) {},
        )
        val dummyEventJson = a.manager.buildGroupMessage(dgId, dummyRumor).signedEvent.toJson()

        // Pause publishing so we can inspect exact queued pages without draining the outbox.
        a.allowAck = false

        // Fill to 255 slots (1 free < 2 real pages), including the kp-req logical key so
        // requestKeyPackages does not claim slot 256 and mask chatInventory's capacity check.
        val invPrefix = "inventory:$bSlot:"
        val dgCipherSuiteId = assertNotNull(a.engine.groupManager.getGroup(dgId)).cipherSuite.id
        val fillers255 = listOf(
            PersistedOutboundAppEvent(logicalKey = "kp-req:$bSlot:$dgCipherSuiteId", eventJson = dummyEventJson),
        ) + (0 until 254).map { idx ->
            PersistedOutboundAppEvent(logicalKey = "filler:$idx", eventJson = dummyEventJson)
        }
        a.stores.savePendingOutboundAppEvents(fillers255)

        // Force fresh router instance so pendingOutboundAppEvents loads from the 255 persisted fillers.
        val router255 = DeviceGroupRouter(a.engine, a.db, a.engine.manager!!.publisher, a.stores, { "Desktop" }) { a.now }
        val mlsBefore = assertNotNull(a.stores.mls.load(dgId))
        val ratchetBefore = a.stores.mls.loadSenderRatchet(dgId)
        router255.syncRooms()
        assertTrue(
            a.stores.loadPendingOutboundAppEvents().none { it.logicalKey.startsWith(invPrefix) },
            "2-page inventory must defer when only 1 outbox slot is free",
        )
        assertEquals(255, a.stores.loadPendingOutboundAppEvents().size, "Deferred sync must not enqueue any event")
        assertContentEquals(mlsBefore, a.stores.mls.load(dgId), "Deferred 2-page inventory must not mutate MLS state")
        assertContentEquals(
            ratchetBefore,
            a.stores.mls.loadSenderRatchet(dgId),
            "Deferred 2-page inventory must not advance sender ratchet",
        )

        // Drop 1 filler -> 254 occupied (2 free == exact 2 real encrypted pages).
        val fillers254 = fillers255.take(254)
        a.stores.savePendingOutboundAppEvents(fillers254)
        val router254 = DeviceGroupRouter(a.engine, a.db, a.engine.manager.publisher, a.stores, { "Desktop" }) { a.now }
        router254.syncRooms()

        val queuedInvKeys = a.stores.loadPendingOutboundAppEvents()
            .map { it.logicalKey }
            .filter { it.startsWith(invPrefix) }
            .sorted()
        assertEquals(
            listOf("${invPrefix}0", "${invPrefix}1"),
            queuedInvKeys,
            "129 LISTED rooms (+1 CLOSED room) must enqueue exactly 2 real inventory pages",
        )
        assertEquals(256, a.stores.loadPendingOutboundAppEvents().size, "254 fillers + 2 real pages must fill all 256 slots")
    }

    @Test
    fun inventoryPreflightMatchesProducerWithDisbandedRoomAtOneFreeSlotBoundary() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "DisbandedInv Tablet")
        val dgId = assertNotNull(a.groups.deviceGroupNostrId())
        val bSlot = b.groups.trust().ownSlot.lowercase()

        // Settle baseline heartbeat, pq-seed, and rev-1 inventory before creating rooms.
        a.router.syncRooms()

        // Create 128 active current-profile AccountDevicesV1 rooms (1 page if producer matched router filter)
        // PLUS 1 active DISBANDED AccountDevicesV1 room that the router filters out but marmot-kmp 3.8.0
        // chatInventory still includes -> actual producer output is 2 pages.
        repeat(LinkChatInventory.PAGE_SIZE) { idx ->
            val peer = KeyPair()
            val peerKp = seedPeerProfileAndCurrentKeyPackage(a.db, peer, "PeerDI$idx")
            a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "DI Room $idx",
                creator = account,
                peerPublicKey = peer.pubKey.toHexKey(),
                peerKeyPackage = peerKp,
            )
        }
        val disbandedPeer = KeyPair()
        val disbandedKp = seedPeerProfileAndCurrentKeyPackage(a.db, disbandedPeer, "PeerDisbanded")
        val disbandedRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "DI Disbanded Room",
            creator = account,
            peerPublicKey = disbandedPeer.pubKey.toHexKey(),
            peerKeyPackage = disbandedKp,
        )
        val disbandedRoutingId = assertNotNull(a.db.chatRoomDao().findChatRoomById(disbandedRoomId)).routingId
        a.manager.disbandGroup(disbandedRoutingId, listOf(NormalizedRelayUrl("wss://relay.invalid")))
        val disbandedGroup = assertNotNull(a.engine.groupManager.getGroup(disbandedRoutingId))
        assertTrue(MarmotGroupState.fromExtensions(disbandedGroup.view().extensions).isDisbanded)
        assertTrue(disbandedRoutingId in a.engine.groupManager.activeGroupIds())

        val dummyRumor = RumorAssembler.assembleRumor<Event>(
            pubKey = a.owner,
            ev = eventTemplate<Event>(kind = 463, description = "filler", createdAt = a.now) {},
        )
        val dummyEventJson = a.manager.buildGroupMessage(dgId, dummyRumor).signedEvent.toJson()
        a.allowAck = false

        val invPrefix = "inventory:$bSlot:"
        val dgCipherSuiteId = assertNotNull(a.engine.groupManager.getGroup(dgId)).cipherSuite.id
        val fillers255 = listOf(
            PersistedOutboundAppEvent(logicalKey = "kp-req:$bSlot:$dgCipherSuiteId", eventJson = dummyEventJson),
        ) + (0 until 254).map { idx ->
            PersistedOutboundAppEvent(logicalKey = "filler:$idx", eventJson = dummyEventJson)
        }
        a.stores.savePendingOutboundAppEvents(fillers255)

        val router255 = DeviceGroupRouter(a.engine, a.db, a.engine.manager!!.publisher, a.stores, { "Desktop" }) { a.now }
        val mlsBefore = assertNotNull(a.stores.mls.load(dgId))
        val ratchetBefore = a.stores.mls.loadSenderRatchet(dgId)
        router255.syncRooms()
        assertTrue(
            a.stores.loadPendingOutboundAppEvents().none { it.logicalKey.startsWith(invPrefix) },
            "128 current + 1 disbanded room produces 2 pages and must defer with only 1 outbox slot free",
        )
        assertEquals(255, a.stores.loadPendingOutboundAppEvents().size)
        assertContentEquals(mlsBefore, a.stores.mls.load(dgId), "Preflight deferral must not mutate MLS state")
        assertContentEquals(
            ratchetBefore,
            a.stores.mls.loadSenderRatchet(dgId),
            "Preflight deferral must not advance sender ratchet",
        )

        val fillers254 = fillers255.take(254)
        a.stores.savePendingOutboundAppEvents(fillers254)
        val router254 = DeviceGroupRouter(a.engine, a.db, a.engine.manager.publisher, a.stores, { "Desktop" }) { a.now }
        router254.syncRooms()
        val queuedInvKeys = a.stores.loadPendingOutboundAppEvents()
            .map { it.logicalKey }
            .filter { it.startsWith(invPrefix) }
            .sorted()
        assertEquals(
            listOf("${invPrefix}0", "${invPrefix}1"),
            queuedInvKeys,
            "128 current + 1 disbanded room must enqueue exactly 2 real inventory pages at 254/256",
        )
        assertEquals(256, a.stores.loadPendingOutboundAppEvents().size)
    }

    @Test
    fun autonomousEvictedGroupRecoveryHandlesThrowOnceRestoreFailureAndFinalizesPendingAdd() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "EvictedRecovery Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }
        val dgId = assertNotNull(a.groups.deviceGroupNostrId())

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        // Defer room publish so PendingSiblingAdd stays durable without finalizing.
        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()

        // Prevent confirmPublished's async confirmCallback from finalizing immediately so PendingSiblingAdd
        // remains durable and confirmed while we simulate post-eviction recovery.
        val finalizeBlocked = AtomicBoolean(false)
        a.router.beforeFinalizePendingSiblingAddTransitionForTest = {
            a.router.beforeFinalizePendingSiblingAddTransitionForTest = null
            finalizeBlocked.set(true)
            throw IllegalStateException("simulated pre-finalize failure")
        }
        val outcome = a.engine.confirmPublished(pending.obligationId, pending.carrierId)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)
        withTimeout(5_000L) {
            while (!finalizeBlocked.get()) {
                delay(10L)
            }
        }
        a.engine.awaitDrained()

        // Cold-restart engine, then evict ONLY the in-memory live group (matching MarmotEngine.evictRejectedMaterializations)
        // while persisted MLS state and confirmed PendingSiblingAdd remain intact.
        val aRestarted = Device(account, database = a.db, now = a.now + 60L)
        aRestarted.engine.deviceGroupRoomSyncBaseDelayMsForTest = 50L
        aRestarted.engine.ensureRestored()
        val routedStore = aRestarted.engine.store as RoutedMlsGroupStateStore
        val throwOnceFired = AtomicBoolean(false)
        try {
            routedStore.beforeLoadSenderRatchetForTest = { gid ->
                if (gid.equals(routingId, ignoreCase = true) && throwOnceFired.compareAndSet(false, true)) {
                    routedStore.beforeLoadSenderRatchetForTest = null
                    throw IllegalStateException("simulated transient restore failure")
                }
            }
            kotlinx.coroutines.withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(routingId)) {
                aRestarted.engine.groupManager.removeGroupState(routingId)
            }
            assertNull(aRestarted.engine.groupManager.getGroup(routingId))
            assertNotNull(aRestarted.engine.store.load(routingId), "In-memory eviction must preserve persisted MLS state")
            assertEquals(pending.obligationId, aRestarted.stores.loadPendingSiblingAdds().single().obligationId)

            var cursor = aRestarted.acked.size
            // Trigger autonomous pump directly with NO manual groupFor(routingId) call.
            aRestarted.engine.scheduleDeviceGroupRoomSyncPump(aRestarted.router)

            withTimeout(5_000L) {
                while (b.engine.groupManager.getGroup(routingId)?.isLocalMember() != true) {
                    cursor = drainDeviceGroupEventsBetween(aRestarted, cursor, b)
                    delay(20L)
                }
            }

            assertTrue(throwOnceFired.get(), "Expected throw-once restore failure to fire on first retry")
            assertNotNull(aRestarted.engine.groupManager.getGroup(routingId), "Evicted room must be reloaded autonomously")
            assertTrue(aRestarted.stores.loadPendingSiblingAdds().isEmpty(), "PendingSiblingAdd must finalize after reload")
            assertTrue(
                aRestarted.stores.privateKeyPackages.load()?.repairs.orEmpty().any {
                    it.chat.equals(routingId, ignoreCase = true) &&
                        it.ref.equals(pending.keyPackageRef, ignoreCase = true)
                },
                "Expected Repair record after autonomous reload and finalization",
            )
            assertTrue(b.engine.groupManager.getGroup(routingId)?.isLocalMember() == true)
        } finally {
            routedStore.beforeLoadSenderRatchetForTest = null
            a.router.beforeFinalizePendingSiblingAddTransitionForTest = null
        }
    }

    @Test
    fun expireM9PendingSiblingAddNoOpsWhenCommitAlreadyConfirmed() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "ConfirmedNoOp Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()
        val m9Bytes = assertNotNull(a.engine.pendingObligationBytes(pending.obligationId, pending.carrierId))
        val row = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        val confirmedAt = Instant.fromEpochSeconds(a.now)
        a.db.marmotCommitResultDao().upsert(
            row.copy(
                rejectedObligationBytes = m9Bytes,
                confirmedAt = confirmedAt,
                deletedAt = null,
            ),
        )

        val expired = a.stores.expireM9PendingSiblingAdd(
            obligationId = pending.obligationId,
            carrierId = pending.carrierId,
            expiredAt = Instant.fromEpochSeconds(a.now + 120L),
        )
        assertFalse(expired, "expireM9PendingSiblingAdd must return false when commit is already confirmed")
        val rowAfter = assertNotNull(a.db.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId))
        assertEquals(confirmedAt, rowAfter.confirmedAt)
        assertNull(rowAfter.deletedAt)
        assertContentEquals(m9Bytes, rowAfter.rejectedObligationBytes)
        assertEquals(listOf(pending), a.stores.loadPendingSiblingAdds())
    }

    @Test
    fun producerOnlyInventoryChangeUpdatesFingerprintAndBumpsRevision() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "DisbandedFingerprint Tablet")
        val bSlot = b.groups.trust().ownSlot.lowercase()

        // Settle baseline inventory (rev 1) and deliver to B.
        a.router.syncRooms()
        val baselineRev = assertNotNull(a.stores.loadInventoryRevisions()[bSlot])
        var cursor = drainDeviceGroupEventsBetween(a, 0, b)

        // Create an AccountDevicesV1 room and immediately disband it so it is filtered out by
        // MarmotGroupState.isDisbanded yet still included by MarmotDeviceGroupManager.chatInventory.
        val disbandedPeer = KeyPair()
        val disbandedKp = seedPeerProfileAndCurrentKeyPackage(a.db, disbandedPeer, "PeerDisbandedFP")
        val disbandedRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "FP Disbanded Room",
            creator = account,
            peerPublicKey = disbandedPeer.pubKey.toHexKey(),
            peerKeyPackage = disbandedKp,
        )
        val disbandedRoutingId = assertNotNull(a.db.chatRoomDao().findChatRoomById(disbandedRoomId)).routingId
        a.manager.disbandGroup(disbandedRoutingId, listOf(NormalizedRelayUrl("wss://relay.invalid")))
        val disbandedGroup = assertNotNull(a.engine.groupManager.getGroup(disbandedRoutingId))
        assertTrue(MarmotGroupState.fromExtensions(disbandedGroup.view().extensions).isDisbanded)
        assertTrue(disbandedRoutingId in a.engine.groupManager.activeGroupIds())

        val ackedBefore = a.acked.size
        a.router.syncRooms()
        val updatedRev = assertNotNull(a.stores.loadInventoryRevisions()[bSlot])
        assertEquals(
            baselineRev + 1L,
            updatedRev,
            "Producer-only disbanded active room must change fingerprint and bump advisory inventory revision",
        )
        assertTrue(a.acked.size > ackedBefore, "Bumped inventory revision must be published")
        drainDeviceGroupEventsBetween(a, cursor, b)
    }

    @Test
    fun reconcileDropsConfirmedPendingSiblingAddWhenEvictedRoomPersistedStateIsUnreadable() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account)
        val b = Device(account)
        a.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        pairDevicesOverSas(a, b, label = "UnreadableEvicted Phone")
        b.groups.topUpSiblings(b.now).forEach { ev -> a.router.onGroupEvent(ev.signedEvent) }

        val dana = MarmotStandIn()
        val (_, routingId) = createGovernedRoomForDevice(a, dana, accountDevices = true)

        a.publishInterceptor = { event ->
            (event as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true
        }
        a.router.syncRooms()
        val pending = a.stores.loadPendingSiblingAdds().single()

        val finalizeBlocked = AtomicBoolean(false)
        a.router.beforeFinalizePendingSiblingAddTransitionForTest = {
            a.router.beforeFinalizePendingSiblingAddTransitionForTest = null
            finalizeBlocked.set(true)
            throw IllegalStateException("simulated pre-finalize failure")
        }
        val outcome = a.engine.confirmPublished(pending.obligationId, pending.carrierId)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)
        withTimeout(5_000L) {
            while (!finalizeBlocked.get()) {
                delay(10L)
            }
        }
        a.engine.awaitDrained()

        val aRestarted = Device(account, database = a.db, now = a.now + 60L)
        aRestarted.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        aRestarted.engine.ensureRestored()
        try {
            kotlinx.coroutines.withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(routingId)) {
                aRestarted.engine.groupManager.removeGroupState(routingId)
            }
            assertNull(aRestarted.engine.groupManager.getGroup(routingId))
            val chatRoomId = assertNotNull(aRestarted.db.marmotRoutingDao().chatRoomIdFor(routingId))
            val existingRoom = assertNotNull(aRestarted.db.chatRoomDao().findChatRoomById(chatRoomId))
            aRestarted.db.chatRoomDao().upsert(
                existingRoom.chatRoom.copy(mlsGroupState = "dead"),
            )

            aRestarted.router.syncRooms()
            assertNull(aRestarted.engine.groupManager.getGroup(routingId))
            assertTrue(
                aRestarted.stores.loadPendingSiblingAdds().none {
                    it.obligationId.equals(pending.obligationId, ignoreCase = true)
                },
                "Confirmed PendingSiblingAdd must be dropped when evicted room state is unreadable/quarantined",
            )
        } finally {
            a.router.beforeFinalizePendingSiblingAddTransitionForTest = null
        }
    }
}
