package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
}
