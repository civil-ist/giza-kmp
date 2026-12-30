package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareRefreshStage
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseDkgRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.frost.ShareRefreshEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents
import mobi.giza.compose.repository.model.SharesSummary
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import okio.Path.Companion.toPath

@OptIn(ExperimentalEncodingApi::class)
class DeviceCeremonyLeadershipJvmTest {
    private val databases = mutableListOf<GizaDatabase>()
    private val engines = mutableListOf<MarmotEngine>()

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        for (engine in engines) {
            try {
                engine.awaitDrained()
            } catch (_: Throwable) {
            }
        }
        for (db in databases) {
            try {
                db.close()
            } catch (_: Throwable) {
            }
        }
        RoomAdmins.override = null
    }

    private fun newDb(): GizaDatabase =
        getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }

    private inner class LinkedDevice(
        val keys: KeyPair,
        val label: String,
        val hostKeySeed: ByteArray = keys.privKey!!,
        var now: Long = TimeUtils.now(),
        existingDb: GizaDatabase? = null,
    ) {
        val db: GizaDatabase = existingDb ?: newDb()
        val owner: HexKey = keys.pubKey.toHexKey()
        private val eventsLock = Any()
        val acked = mutableListOf<Event>()
        lateinit var manager: MarmotManager
            private set
        private var selfEngine: MarmotEngine? = null
        val stores = DeviceGroupStores(db, owner) { selfEngine?.isActive ?: true }

        private fun buildEngine(dbInstance: GizaDatabase): MarmotEngine = MarmotEngine(
            database = dbInstance,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = NostrSignerInternal(keys),
                    store = store,
                    messageStore = GizaHistoryMessageStore(dbInstance, owner, stores) { now },
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        synchronized(eventsLock) { acked += event }
                        true
                    },
                    publishObligationStore = obligations,
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also {
            selfEngine = it
            engines += it
        }

        val engine: MarmotEngine = run {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = stores,
                factory = { dbInstance -> buildEngine(dbInstance) },
            )
            db.marmotEngine
        }

        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores, { label }) { now }
        val groups get() = manager.deviceGroups!!

        fun publishedGroupEvents(): List<GroupEvent> = synchronized(eventsLock) {
            acked.filterIsInstance<GroupEvent>().toList()
        }

        suspend fun slot(): HexKey = groups.trust().ownSlot.lowercase()
    }

    /** Delivers all published MLS Device Group events (retrying out-of-order epoch events until quiescent). */
    private suspend fun pumpDeviceGroup(vararg devices: LinkedDevice, maxRounds: Int = 12) {
        val appliedByRecipient = devices.associateWith { linkedSetOf<String>() }
        repeat(maxRounds) {
            var progressed = false
            for (sender in devices) {
                val published = sender.publishedGroupEvents()
                for (event in published) {
                    for (recipient in devices) {
                        if (recipient === sender) continue
                        val applied = appliedByRecipient.getValue(recipient)
                        if (event.id in applied) continue
                        if (recipient.router.onGroupEvent(event)) {
                            applied += event.id
                            progressed = true
                        }
                    }
                }
            }
            for (device in devices) {
                if (runCatching { device.router.syncCeremonyLeadership() }.getOrDefault(false)) {
                    progressed = true
                }
            }
            if (!progressed) return
        }
    }

    private suspend fun recordPublishedKeyPackage(target: LinkedDevice, event: KeyPackageEvent) {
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
                publicKey = target.owner,
                tlsEncodedMarmotKeyPackage = kpBytes,
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
    }

    private suspend fun pairDevices(a: LinkedDevice, b: LinkedDevice) {
        a.engine.ensureRestored()
        b.engine.ensureRestored()
        val sessionId = b.router.startPairing()
        recordPublishedKeyPackage(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(b.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
        assertTrue(a.router.onGiftWrap(b.acked.last { it is GiftWrapEvent } as GiftWrapEvent))

        assertTrue(a.router.confirmExistingDevice(sessionId, b.label))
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

    private suspend fun seedNip17Room(
        db: GizaDatabase,
        roomId: String,
        ownerPublicKey: HexKey,
        members: List<HexKey>,
    ): LocalChatRoom {
        members.forEach { member ->
            val eventId = "p$member".take(64)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = eventId,
                    pubKey = member,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                ),
            )
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = eventId))
        }
        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = ownerPublicKey,
            subject = "Civilist Founders",
            description = null,
            mlsGroupState = null,
        )
        db.chatRoomDao().upsert(chatRoom)
        db.participantDao().upsert(
            members.map { member ->
                Participant(
                    participantPublicKey = member,
                    chatRoomId = roomId,
                    relayHint = null,
                )
            },
        )
        return checkNotNull(db.chatRoomDao().findChatRoomById(roomId))
    }

    private class RefreshGroup(
        val keyPairs: List<KeyPair>,
        val t: Int,
        val ceremonyId: String = "ce0e0001".padEnd(64, '0'),
        val secretSeed: String = "7e57ab1e".padEnd(64, '2'),
    ) {
        val members: List<HexKey> = keyPairs.map { it.pubKey.toHexKey() }
        val hostKeys: List<HexKey> = keyPairs.map { ChillDkgRitualManager.deriveHostPublicKey(it.privKey!!).value.toHex() }
        val idOf: List<Int> = hostKeys.map { hostKeys.sorted().indexOf(it) }
        val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
            PrivateKey(ByteVector32(secretSeed)),
            keyPairs.size,
            t,
        )
        val thresholdPublicKey: HexKey = keyMaterial.thresholdPublicKey.value.toHex()
        val roomId: HexKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
    }

    private suspend fun seedGovernedKeyRoom(
        db: GizaDatabase,
        group: RefreshGroup,
        memberIndex: Int,
        holdsSecretShare: Boolean,
        hostKeyOverride: HexKey? = null,
    ): LocalChatRoom {
        group.members.forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = nostrEventId,
                    pubKey = member,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                ),
            )
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }
        val publicKey = group.members[memberIndex]
        val chatRoom = ChatRoom(
            id = group.roomId,
            userPublicKey = publicKey,
            subject = "Ekklesia",
            description = SharedKeyDerivation.describe("Admins."),
            mlsGroupState = "00",
        )
        db.chatRoomDao().upsert(chatRoom)
        val id = group.idOf[memberIndex]
        db.dkgSessionDao().upsert(
            DkgSession(
                id = group.ceremonyId,
                chatRoomId = group.roomId,
                coordinatorPublicKey = group.members.first(),
                userPublicKey = publicKey,
                threshold = group.t,
                participantCount = group.members.size,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeyOverride ?: group.hostKeys[memberIndex],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = group.thresholdPublicKey,
                secretShare = if (holdsSecretShare) group.keyMaterial.secretShares[id].value.toHex() else null,
                publicShares = group.keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            ),
        )
        group.members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = group.ceremonyId,
                    userPublicKey = publicKey,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = group.hostKeys[i],
                ),
            )
        }
        db.groupKeyStateDao().upsert(
            GroupKeyState(
                chatRoomId = group.roomId,
                dkgSessionId = group.ceremonyId,
                thresholdPublicKey = group.thresholdPublicKey,
                derivationPath = SharedKeyDerivation.formatPath(),
                announcedBy = group.roomId,
                announcedAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        return checkNotNull(db.chatRoomDao().findChatRoomById(group.roomId))
    }

    private data class WireNode(
        val name: String,
        val db: GizaDatabase,
        val room: LocalChatRoom,
        val publicKey: HexKey,
        val hostKeySeed: ByteArray,
        val received: MutableSet<String> = mutableSetOf(),
    )

    private suspend fun pumpDkgNip17(nodes: List<WireNode>, roomId: String) {
        val kinds = DkgRitualEvents.ALL.toList()
        var moved = true
        while (moved) {
            moved = false
            for (from in nodes) {
                val outbound = from.db.giftWrapPayloadDao()
                    .getByChatRoomAndKinds(chatRoomId = roomId, kinds = kinds)
                    .filter { it.publicKey.equals(from.publicKey, ignoreCase = true) }
                for (to in nodes) {
                    if (from === to) continue
                    for (payload in outbound) {
                        if (payload.id in to.received) continue
                        to.received += payload.id
                        moved = true
                        to.db.giftWrapPayloadDao().upsert(payload.copy(chatRoomId = roomId))
                        val event = Event(
                            id = payload.id,
                            pubKey = payload.publicKey,
                            createdAt = payload.createdAt.epochSeconds,
                            kind = payload.kind,
                            tags = payload.tags,
                            content = payload.content,
                            sig = "",
                        )
                        ChillDkgRitualManager.processRitualPayload(
                            database = to.db,
                            localChatRoom = to.room,
                            innerEvent = event,
                            userPublicKey = to.publicKey,
                            nostrPrivateKey = to.hostKeySeed,
                        )
                    }
                }
            }
        }
    }

    private suspend fun pumpMarmotCeremonies(nodes: List<WireNode>, roomId: String) {
        val kinds = (ShareRefreshEvents.ALL + ShareRepairEvents.ALL + FrostSigningEvents.ALL).toList()
        var moved = true
        while (moved) {
            moved = false
            for (from in nodes) {
                val outbound = from.db.marmotInnerEventDao()
                    .getByChatRoomAndKinds(chatRoomId = roomId, kinds = kinds)
                    .filter { it.publicKey.equals(from.publicKey, ignoreCase = true) }
                    .sortedWith(compareBy({ it.createdAt }, { it.kind }))
                for (to in nodes) {
                    if (from === to) continue
                    for (queued in outbound) {
                        if (queued.id in to.received) continue
                        to.received += queued.id
                        moved = true
                        to.db.marmotInnerEventDao().upsert(queued.copy(chatRoomId = roomId))
                        val event = Event(
                            id = queued.id,
                            pubKey = queued.publicKey,
                            createdAt = queued.createdAt.epochSeconds,
                            kind = queued.kind,
                            tags = queued.tags,
                            content = queued.content,
                            sig = "",
                        )
                        if (ShareRefreshEvents.isShareRefreshKind(event.kind)) {
                            ShareRefreshManager.processRefreshPayload(
                                database = to.db,
                                localChatRoom = to.room,
                                innerEvent = event,
                                userPublicKey = to.publicKey,
                                nostrPrivateKey = to.hostKeySeed,
                            )
                        } else if (ShareRepairEvents.isShareRepairKind(event.kind)) {
                            ShareRepairManager.processRepairPayload(
                                database = to.db,
                                localChatRoom = to.room,
                                innerEvent = event,
                                userPublicKey = to.publicKey,
                                nostrPrivateKey = to.hostKeySeed,
                            )
                        } else if (event.kind in FrostSigningEvents.ALL) {
                            // FrostSigningManager multi-device custody is owned by a separate PR;
                            // only feed signing traffic to signing-capable nodes in this test harness.
                            if (to.name != "devB" && to.name != "newDev") {
                                FrostSigningManager.processSigningPayload(
                                    database = to.db,
                                    localChatRoom = to.room,
                                    innerEvent = event,
                                    userPublicKey = to.publicKey,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun signOpenKeyStates(nodes: List<WireNode>, roomId: String, signers: List<WireNode> = nodes) {
        var approved = true
        while (approved) {
            approved = false
            for (node in signers) {
                val signingDao = node.db.frostSigningSessionDao()
                signingDao.getSessionsForChatRoom(roomId, node.publicKey)
                    .filter {
                        it.signApprovedAt == null &&
                            it.signDeclinedAt == null &&
                            it.stage != FrostSigningStage.COMPLETE &&
                            it.stage != FrostSigningStage.FAILED
                    }
                    .forEach { session ->
                        val items = signingDao.getItems(session.id, session.userPublicKey)
                        val isKeyState = items.singleOrNull()?.let { Event.fromJsonOrNull(it.unsignedEventJson)?.kind } == GroupKeyStateEvent.KIND
                        if (isKeyState) {
                            FrostSigningManager.approve(node.db, node.room, session.id, node.publicKey)
                            approved = true
                        }
                    }
            }
            pumpMarmotCeremonies(nodes, roomId)
        }
    }

    // ---- 1. Single-device unchanged behavior --------------------------------------------------------------------

    @Test
    fun `single-device account runs DKG, ShareRefresh, and ShareRepair unchanged`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val aliceUnpaired = LinkedDevice(alice, label = "Solo Desktop")
        aliceUnpaired.engine.ensureRestored()

        assertIs<AccountDeviceContext.SingleDevice>(
            DeviceCeremonyLeadership.readAccountDeviceContext(aliceUnpaired.db, aliceUnpaired.owner),
        )
        val dkgLeadership = DeviceCeremonyLeadership.resolveForDkg(aliceUnpaired.db, aliceUnpaired.owner)
        val dkgLeader = assertIs<CeremonyLeadership.Leader>(dkgLeadership)
        assertTrue(dkgLeader.isSingleDevice)

        // 1a. ChillDKG 2-of-3
        val members = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey(), carol.pubKey.toHexKey())
        val dkgRoomId = ChatRoom.deriveChatRoomId(members.toSet())
        val bobDb = newDb()
        val carolDb = newDb()
        val aliceDkgRoom = seedNip17Room(aliceUnpaired.db, dkgRoomId, aliceUnpaired.owner, members)
        val bobDkgRoom = seedNip17Room(bobDb, dkgRoomId, bob.pubKey.toHexKey(), members)
        val carolDkgRoom = seedNip17Room(carolDb, dkgRoomId, carol.pubKey.toHexKey(), members)
        val dkgNodes = listOf(
            WireNode("alice", aliceUnpaired.db, aliceDkgRoom, aliceUnpaired.owner, alice.privKey!!),
            WireNode("bob", bobDb, bobDkgRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolDkgRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )

        val dkgSession = ChillDkgRitualManager.proposeRitual(
            database = aliceUnpaired.db,
            localChatRoom = aliceDkgRoom,
            userPublicKey = aliceUnpaired.owner,
            nostrPrivateKey = alice.privKey!!,
            threshold = 2,
        )
        pumpDkgNip17(dkgNodes, dkgRoomId)
        assertEquals(DkgApprovalStep.HOST_KEY, ChillDkgRitualManager.pendingApproval(bobDb, bobDb.dkgSessionDao().getSessionById(dkgSession.id, bob.pubKey.toHexKey())!!))
        assertEquals(DkgApprovalStep.HOST_KEY, ChillDkgRitualManager.pendingApproval(carolDb, carolDb.dkgSessionDao().getSessionById(dkgSession.id, carol.pubKey.toHexKey())!!))
        ChillDkgRitualManager.approve(bobDb, bobDkgRoom, dkgSession.id, bob.pubKey.toHexKey(), DkgApprovalStep.HOST_KEY, bob.privKey!!)
        ChillDkgRitualManager.approve(carolDb, carolDkgRoom, dkgSession.id, carol.pubKey.toHexKey(), DkgApprovalStep.HOST_KEY, carol.privKey!!)
        pumpDkgNip17(dkgNodes, dkgRoomId)

        dkgNodes.forEach { node ->
            val stored = assertNotNull(node.db.dkgSessionDao().getSessionById(dkgSession.id, node.publicKey))
            assertEquals(DkgRitualStage.COMPLETE, stored.stage, "DKG did not complete on ${node.name}")
            assertNotNull(stored.secretShare)
        }

        // 1b. ShareRefresh (withholding Carol as STALE so we can also run ShareRepair)
        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val aliceRefreshRoom = seedGovernedKeyRoom(aliceUnpaired.db, group, 0, holdsSecretShare = true)
        val bobRefreshRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRefreshRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)
        val refreshNodes = listOf(
            WireNode("alice", aliceUnpaired.db, aliceRefreshRoom, aliceUnpaired.owner, alice.privKey!!),
            WireNode("bob", bobDb, bobRefreshRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRefreshRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        val carolId = group.idOf[2]
        val refresh = ShareRefreshManager.proposeRefresh(
            database = aliceUnpaired.db,
            localChatRoom = aliceRefreshRoom,
            userPublicKey = aliceUnpaired.owner,
            nostrPrivateKey = alice.privKey!!,
            key = aliceUnpaired.db.dkgSessionDao().getSessionById(group.ceremonyId, aliceUnpaired.owner)!!,
            withheld = mapOf(carolId to ShareStanding.STALE),
        )
        pumpMarmotCeremonies(refreshNodes, group.roomId)
        ShareRefreshManager.approve(bobDb, bobRefreshRoom, refresh.id, bob.pubKey.toHexKey(), bob.privKey!!)
        pumpMarmotCeremonies(refreshNodes, group.roomId)

        refreshNodes.forEach { node ->
            assertEquals(ShareRefreshStage.COMPLETE, node.db.shareRefreshDao().getSessionById(refresh.id, node.publicKey)?.stage)
            val active = ShareGenerations.active(node.db, node.db.dkgSessionDao().getSessionById(group.ceremonyId, node.publicKey)!!)
            assertEquals(1, active.generation)
        }
        assertNotNull(aliceUnpaired.db.shareRefreshDao().getConfirmation(group.ceremonyId, aliceUnpaired.owner, 0))

        // 1c. ShareRepair (Carol requests repair, Alice & Bob help)
        val repair = ShareRepairManager.requestRepair(
            database = carolDb,
            localChatRoom = carolRefreshRoom,
            userPublicKey = carol.pubKey.toHexKey(),
            nostrPrivateKey = carol.privKey!!,
            key = carolDb.dkgSessionDao().getSessionById(group.ceremonyId, carol.pubKey.toHexKey())!!,
        )
        pumpMarmotCeremonies(refreshNodes, group.roomId)
        assertTrue(ShareRepairManager.isAwaitingApproval(aliceUnpaired.db, aliceUnpaired.db.shareRepairDao().getSessionById(repair.id, aliceUnpaired.owner)!!))
        assertTrue(ShareRepairManager.isAwaitingApproval(bobDb, bobDb.shareRepairDao().getSessionById(repair.id, bob.pubKey.toHexKey())!!))
        ShareRepairManager.approve(aliceUnpaired.db, aliceRefreshRoom, repair.id, aliceUnpaired.owner, alice.privKey!!)
        ShareRepairManager.approve(bobDb, bobRefreshRoom, repair.id, bob.pubKey.toHexKey(), bob.privKey!!)
        pumpMarmotCeremonies(refreshNodes, group.roomId)

        refreshNodes.forEach { node ->
            assertEquals(ShareRepairStage.COMPLETE, node.db.shareRepairDao().getSessionById(repair.id, node.publicKey)?.stage)
        }
        val carolRepaired = ShareGenerations.active(carolDb, carolDb.dkgSessionDao().getSessionById(group.ceremonyId, carol.pubKey.toHexKey())!!)
        assertNotNull(carolRepaired.secretShare)
    }

    // ---- 2. Two linked devices in the same room: ChillDKG, ShareRefresh, and ShareRepair ------------------------

    @Test
    fun `two linked devices in same room - only leader emits ChillDKG messages even with per-device hostKeySeeds`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        // Give sibling B a distinct hostKeySeed (simulating NIP-46 per-device host keys!)
        val distinctHostSeedB = ByteArray(32) { (it + 77).toByte() }
        val devA = LinkedDevice(alice, label = "Desktop", hostKeySeed = alice.privKey!!)
        val devB = LinkedDevice(alice, label = "Phone", hostKeySeed = distinctHostSeedB)
        pairDevices(devA, devB)
        pumpDeviceGroup(devA, devB)

        val (leader, passive) = if (devA.slot() < devB.slot()) devA to devB else devB to devA
        assertTrue(DeviceCeremonyLeadership.resolveForDkg(leader.db, leader.owner).isLeader)
        val passiveDecision = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(passive.db, passive.owner),
        )
        assertEquals(leader.slot(), passiveDecision.leaderSlot)
        assertEquals(leader.label, passiveDecision.leaderLabel)
        assertEquals("Ceremony handled on ${leader.label}", passiveDecision.passiveMessage())

        val members = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey())
        val roomId = ChatRoom.deriveChatRoomId(members.toSet())
        val bobDb = newDb()
        val leaderRoom = seedNip17Room(leader.db, roomId, leader.owner, members)
        val passiveRoom = seedNip17Room(passive.db, roomId, passive.owner, members)
        val bobRoom = seedNip17Room(bobDb, roomId, bob.pubKey.toHexKey(), members)

        // Passive device refuses to propose a new DKG
        val refused = assertFailsWith<IllegalStateException> {
            ChillDkgRitualManager.proposeRitual(
                database = passive.db,
                localChatRoom = passiveRoom,
                userPublicKey = passive.owner,
                nostrPrivateKey = passive.hostKeySeed,
                threshold = 2,
            )
        }
        assertTrue(refused.message.orEmpty().contains(leader.label))
        assertTrue(passive.db.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, DkgRitualEvents.ALL.toList()).isEmpty())

        // Bob proposes the ceremony; both Alice's leader and passive sibling receive it
        val nodes = listOf(
            WireNode("leader", leader.db, leaderRoom, leader.owner, leader.hostKeySeed),
            WireNode("passive", passive.db, passiveRoom, passive.owner, passive.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
        )
        val session = ChillDkgRitualManager.proposeRitual(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            threshold = 2,
        )
        pumpDkgNip17(nodes, roomId)

        // Leader sees pending approval; passive sibling sees NO pending approval and refuses approve/abandon
        val leaderSession = assertNotNull(leader.db.dkgSessionDao().getSessionById(session.id, leader.owner))
        val passiveSession = assertNotNull(passive.db.dkgSessionDao().getSessionById(session.id, passive.owner))
        assertEquals(DkgApprovalStep.HOST_KEY, ChillDkgRitualManager.pendingApproval(leader.db, leaderSession))
        assertNull(ChillDkgRitualManager.pendingApproval(passive.db, passiveSession))

        // Repository layer also surfaces passive leadership cleanly for UI
        val passiveDkgRepo = DatabaseDkgRepository(passive.db, CoroutineScope(Dispatchers.Default))
        assertNull(passiveDkgRepo.pendingApproval(passiveSession))
        val repoLeadership = assertIs<CeremonyLeadership.Passive>(
            passiveDkgRepo.ceremonyLeadership(passive.owner, session.id),
        )
        assertEquals(leader.label, repoLeadership.leaderLabel)

        // Attempting approve, resumeRunning, or abandon on passive emits ZERO wire events
        ChillDkgRitualManager.approve(passive.db, passiveRoom, session.id, passive.owner, DkgApprovalStep.HOST_KEY, passive.hostKeySeed)
        ChillDkgRitualManager.resumeRunning(passive.db, passive.owner, passive.hostKeySeed)
        assertFalse(ChillDkgRitualManager.abandon(passive.db, passiveRoom, session.id, passive.owner))
        val passiveSentBefore = passive.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, DkgRitualEvents.ALL.toList())
            .filter { it.publicKey.equals(passive.owner, ignoreCase = true) }
        assertTrue(passiveSentBefore.isEmpty(), "Passive device must emit zero DKG payloads before leader approves")

        // Leader approves -> ceremony completes cleanly with Bob, while passive observes every message without colliding
        ChillDkgRitualManager.approve(leader.db, leaderRoom, session.id, leader.owner, DkgApprovalStep.HOST_KEY, leader.hostKeySeed)
        pumpDkgNip17(nodes, roomId)

        val leaderFinal = assertNotNull(leader.db.dkgSessionDao().getSessionById(session.id, leader.owner))
        val bobFinal = assertNotNull(bobDb.dkgSessionDao().getSessionById(session.id, bob.pubKey.toHexKey()))
        assertEquals(DkgRitualStage.COMPLETE, leaderFinal.stage)
        assertEquals(DkgRitualStage.COMPLETE, bobFinal.stage)
        assertEquals(leaderFinal.thresholdPublicKey, bobFinal.thresholdPublicKey)
        assertNotNull(leaderFinal.secretShare)

        // Passive sibling cryptographically verified the certificate and completed DkgSession with public shares only
        val passiveFinal = assertNotNull(passive.db.dkgSessionDao().getSessionById(session.id, passive.owner))
        assertEquals(DkgRitualStage.COMPLETE, passiveFinal.stage, "Passive sibling must complete DkgSession on verified certificate")
        assertEquals(leaderFinal.thresholdPublicKey, passiveFinal.thresholdPublicKey)
        assertEquals(leaderFinal.publicShares, passiveFinal.publicShares)
        assertNotNull(passiveFinal.recoveryData)
        assertNull(passiveFinal.secretShare, "Passive sibling must NOT hold a secret share")

        // Passive sibling recorded leader's HOST_KEY (even with different hostKeySeed!) and emitted ZERO wire events
        val passiveHostKeys = passive.db.dkgSessionDao().getMessagesByKind(session.id, passive.owner, DkgRitualEvents.HOST_KEY)
        val passiveRound1 = passive.db.dkgSessionDao().getMessagesByKind(session.id, passive.owner, DkgRitualEvents.ROUND_1)
        assertTrue(
            passiveHostKeys.any { it.participantPublicKey == leader.owner },
            "Passive sibling should record leader's HOST_KEY even when hostKeySeeds differ",
        )
        assertTrue(
            passiveRound1.any { it.participantPublicKey == leader.owner },
        )
        val passiveOutbox = passive.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, DkgRitualEvents.ALL.toList())
            .filter { it.publicKey.equals(passive.owner, ignoreCase = true) }
        // Verify every payload in passive DB for alice was received from leader (none originated locally on passive).
        val leaderOutboxIds = leader.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, DkgRitualEvents.ALL.toList())
            .filter { it.publicKey.equals(leader.owner, ignoreCase = true) }
            .map { it.id }
            .toSet()
        assertTrue(
            passiveOutbox.all { it.id in leaderOutboxIds },
            "Passive sibling emitted unexpected local DKG payload(s): ${passiveOutbox.map { it.id } - leaderOutboxIds}",
        )

        // Sync authenticated share holdings over the private MLS Device Group (no manual seeding!)
        leader.router.syncCeremonyLeadership()
        passive.router.syncCeremonyLeadership()
        pumpDeviceGroup(leader, passive)

        assertEquals(setOf(leader.slot()), leader.stores.loadCeremonyLeadership().confirmedHolders(session.id, requiredGeneration = 0))
        assertEquals(setOf(leader.slot()), passive.stores.loadCeremonyLeadership().confirmedHolders(session.id, requiredGeneration = 0))
        assertEquals(setOf(passive.slot()), leader.stores.loadCeremonyLeadership().confirmedNonHolders(session.id, requiredGeneration = 0))

        // Now run a REAL ShareRefresh in the governed room derived from that passive DKG session
        // (NO hand-seeded DkgSession!) to prove passive DKG completion unlocks downstream ShareRefresh cleanly.
        val governedRoomId = SharedKeyDerivation.marmotGroupId(assertNotNull(leaderFinal.thresholdPublicKey))
        suspend fun createGovernedRoomForCompletedDkg(db: GizaDatabase, userPubKey: HexKey): LocalChatRoom {
            db.chatRoomDao().upsert(
                ChatRoom(
                    id = governedRoomId,
                    userPublicKey = userPubKey,
                    subject = "Ekklesia",
                    description = SharedKeyDerivation.describe("Admins."),
                    mlsGroupState = "00",
                ),
            )
            return checkNotNull(db.chatRoomDao().findChatRoomById(governedRoomId))
        }
        val leaderGovRoom = createGovernedRoomForCompletedDkg(leader.db, leader.owner)
        val passiveGovRoom = createGovernedRoomForCompletedDkg(passive.db, passive.owner)
        val bobGovRoom = createGovernedRoomForCompletedDkg(bobDb, bob.pubKey.toHexKey())

        val bobRefresh = ShareRefreshManager.proposeRefresh(
            database = bobDb,
            localChatRoom = bobGovRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = bobFinal,
        )
        val refreshNodes = listOf(
            WireNode("leader", leader.db, leaderGovRoom, leader.owner, leader.hostKeySeed),
            WireNode("passive", passive.db, passiveGovRoom, passive.owner, passive.hostKeySeed),
            WireNode("bob", bobDb, bobGovRoom, bob.pubKey.toHexKey(), bob.privKey!!),
        )
        pumpMarmotCeremonies(refreshNodes, governedRoomId)
        assertNotNull(ShareRefreshManager.pendingApproval(leader.db, leader.db.shareRefreshDao().getSessionById(bobRefresh.id, leader.owner)!!))
        assertNull(ShareRefreshManager.pendingApproval(passive.db, passive.db.shareRefreshDao().getSessionById(bobRefresh.id, passive.owner)!!))
        ShareRefreshManager.approve(leader.db, leaderGovRoom, bobRefresh.id, leader.owner, leader.hostKeySeed)
        pumpMarmotCeremonies(refreshNodes, governedRoomId)

        assertEquals(ShareRefreshStage.COMPLETE, leader.db.shareRefreshDao().getSessionById(bobRefresh.id, leader.owner)?.stage)
        assertEquals(ShareRefreshStage.COMPLETE, passive.db.shareRefreshDao().getSessionById(bobRefresh.id, passive.owner)?.stage)
        val passiveGen1 = ShareGenerations.active(passive.db, passive.db.dkgSessionDao().getSessionById(session.id, passive.owner)!!)
        assertEquals(1, passiveGen1.generation)
        assertNull(passiveGen1.secretShare)
        assertEquals(
            ShareGenerations.active(leader.db, leader.db.dkgSessionDao().getSessionById(session.id, leader.owner)!!).publicShares,
            passiveGen1.publicShares,
        )
    }

    @Test
    fun `two linked devices in same room - only leader participates in ShareRepair as helper and target`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Desktop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)

        // Pick the HIGHER-slot device as the existing share holder (harder case: passive devB has smaller slot!)
        val (devA, devB) = if (dev1.slot() > dev2.slot()) dev1 to dev2 else dev2 to dev1
        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val carolDb = newDb()
        val devARoom = seedGovernedKeyRoom(devA.db, group, 0, holdsSecretShare = true)
        val devBRoom = seedGovernedKeyRoom(devB.db, group, 0, holdsSecretShare = false)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        // Sync authenticated share holdings over the private MLS Device Group (no manual seeding!)
        devA.router.syncCeremonyLeadership()
        devB.router.syncCeremonyLeadership()
        pumpDeviceGroup(devA, devB)

        // First run a refresh withholding Carol so Carol is STALE at generation 1
        val nodes = listOf(
            WireNode("devA", devA.db, devARoom, devA.owner, devA.hostKeySeed),
            WireNode("devB", devB.db, devBRoom, devB.owner, devB.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        val carolId = group.idOf[2]
        val refresh = ShareRefreshManager.proposeRefresh(
            database = devA.db,
            localChatRoom = devARoom,
            userPublicKey = devA.owner,
            nostrPrivateKey = devA.hostKeySeed,
            key = devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!,
            withheld = mapOf(carolId to ShareStanding.STALE),
        )
        pumpMarmotCeremonies(nodes, group.roomId)
        ShareRefreshManager.approve(bobDb, bobRoom, refresh.id, bob.pubKey.toHexKey(), bob.privKey!!)
        pumpMarmotCeremonies(nodes, group.roomId)
        signOpenKeyStates(nodes, group.roomId, signers = nodes.filter { it.name != "devB" })

        // Propagate devA's updated generation-1 share holding over the Device Group (async pump in production)
        devA.router.syncCeremonyLeadership()
        devB.router.syncCeremonyLeadership()
        pumpDeviceGroup(devA, devB)

        // Part A: Helper role — Carol asks to be repaired; Alice (devA leader, devB passive) & Bob are helpers
        val repair = ShareRepairManager.requestRepair(
            database = carolDb,
            localChatRoom = carolRoom,
            userPublicKey = carol.pubKey.toHexKey(),
            nostrPrivateKey = carol.privKey!!,
            key = carolDb.dkgSessionDao().getSessionById(group.ceremonyId, carol.pubKey.toHexKey())!!,
        )
        pumpMarmotCeremonies(nodes, group.roomId)

        val devASession = assertNotNull(devA.db.shareRepairDao().getSessionById(repair.id, devA.owner))
        val devBSession = assertNotNull(devB.db.shareRepairDao().getSessionById(repair.id, devB.owner))
        assertTrue(ShareRepairManager.isAwaitingApproval(devA.db, devASession))
        assertFalse(ShareRepairManager.isAwaitingApproval(devB.db, devBSession))

        // Calling approve on passive devB must be a silent no-op and emit zero wire events
        ShareRepairManager.approve(devB.db, devBRoom, repair.id, devB.owner, devB.hostKeySeed)
        val devBRepairEventsBefore = devB.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, listOf(ShareRepairEvents.SHARE, ShareRepairEvents.SIGMA))
            .filter { it.publicKey == devB.owner }
        assertTrue(devBRepairEventsBefore.isEmpty())

        // Leader devA and Bob approve -> Carol repairs cleanly; devB passively observes DONE -> COMPLETE
        ShareRepairManager.approve(devA.db, devARoom, repair.id, devA.owner, devA.hostKeySeed)
        ShareRepairManager.approve(bobDb, bobRoom, repair.id, bob.pubKey.toHexKey(), bob.privKey!!)
        pumpMarmotCeremonies(nodes, group.roomId)

        assertEquals(ShareRepairStage.COMPLETE, devA.db.shareRepairDao().getSessionById(repair.id, devA.owner)?.stage)
        assertEquals(ShareRepairStage.COMPLETE, devB.db.shareRepairDao().getSessionById(repair.id, devB.owner)?.stage)
        assertEquals(ShareRepairStage.COMPLETE, carolDb.shareRepairDao().getSessionById(repair.id, carol.pubKey.toHexKey())?.stage)
        assertNotNull(ShareGenerations.active(carolDb, carolDb.dkgSessionDao().getSessionById(group.ceremonyId, carol.pubKey.toHexKey())!!).secretShare)

        // Verify devB emitted ZERO SHARE/SIGMA/DONE events of its own
        val devASentIds = devA.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, ShareRepairEvents.ALL.toList())
            .filter { it.publicKey == devA.owner }
            .map { it.id }
            .toSet()
        val devBAliceRepairEvents = devB.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, ShareRepairEvents.ALL.toList())
            .filter { it.publicKey == devB.owner }
        assertTrue(devBAliceRepairEvents.all { it.id in devASentIds })

        // Part B: Target role — Bob proposes refresh withholding Alice as STALE; only Alice's target-leader may request repair
        val aliceId = group.idOf[0]
        val refreshWithoutAlice = ShareRefreshManager.proposeRefresh(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())!!,
            withheld = mapOf(aliceId to ShareStanding.STALE),
        )
        pumpMarmotCeremonies(nodes, group.roomId)
        ShareRefreshManager.approve(carolDb, carolRoom, refreshWithoutAlice.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(nodes, group.roomId)

        assertEquals(2, ShareGenerations.active(devA.db, devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!).generation)
        assertEquals(2, ShareGenerations.active(devB.db, devB.db.dkgSessionDao().getSessionById(group.ceremonyId, devB.owner)!!).generation)

        // SHARE_REPAIR_TARGET elects strictly from the MLS Device Roster (zero async-holdings split-brain):
        // lower-slot active devB leads the repair target request, and higher-slot devA is Passive!
        assertTrue(DeviceCeremonyLeadership.resolveForShareRepairTarget(devB.db, devB.owner, devB.db.dkgSessionDao().getSessionById(group.ceremonyId, devB.owner)!!).isLeader)
        assertFalse(DeviceCeremonyLeadership.resolveForShareRepairTarget(devA.db, devA.owner, devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!).isLeader)

        // Passive devA refuses requestRepair
        assertFailsWith<IllegalStateException> {
            ShareRepairManager.requestRepair(
                database = devA.db,
                localChatRoom = devARoom,
                userPublicKey = devA.owner,
                nostrPrivateKey = devA.hostKeySeed,
                key = devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!,
            )
        }

        // Leader devB requests repair and completes cleanly; passive devA never emits DONE or stores secret share
        val aliceRepair = ShareRepairManager.requestRepair(
            database = devB.db,
            localChatRoom = devBRoom,
            userPublicKey = devB.owner,
            nostrPrivateKey = devB.hostKeySeed,
            key = devB.db.dkgSessionDao().getSessionById(group.ceremonyId, devB.owner)!!,
        )
        pumpMarmotCeremonies(nodes, group.roomId)
        ShareRepairManager.approve(bobDb, bobRoom, aliceRepair.id, bob.pubKey.toHexKey(), bob.privKey!!)
        ShareRepairManager.approve(carolDb, carolRoom, aliceRepair.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(nodes, group.roomId)

        assertEquals(ShareRepairStage.COMPLETE, devA.db.shareRepairDao().getSessionById(aliceRepair.id, devA.owner)?.stage)
        assertEquals(ShareRepairStage.COMPLETE, devB.db.shareRepairDao().getSessionById(aliceRepair.id, devB.owner)?.stage)
        assertNotNull(ShareGenerations.active(devB.db, devB.db.dkgSessionDao().getSessionById(group.ceremonyId, devB.owner)!!).secretShare)
        assertNull(ShareGenerations.active(devA.db, devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!).secretShare)
    }

    // ---- 3. Existing share-holding device wins leadership for ShareRefresh over smaller-slot new device ---------

    @Test
    fun `existing share-holding device wins ShareRefresh over newly linked device with lexicographically smaller slot`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Primary Desktop")
        val dev2 = LinkedDevice(alice, label = "New Phone")
        pairDevices(dev1, dev2)

        // Pick the device with the LARGER slot to be the existing share holder, and the SMALLER slot to be the newly linked device
        val (existingHolder, smallerSlotNewDevice) = if (dev1.slot() > dev2.slot()) dev1 to dev2 else dev2 to dev1
        assertTrue(
            smallerSlotNewDevice.slot() < existingHolder.slot(),
            "Expected newly linked device slot (${smallerSlotNewDevice.slot()}) < existing holder slot (${existingHolder.slot()})",
        )

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val carolDb = newDb()
        val holderRoom = seedGovernedKeyRoom(existingHolder.db, group, 0, holdsSecretShare = true)
        val newDevRoom = seedGovernedKeyRoom(smallerSlotNewDevice.db, group, 0, holdsSecretShare = false)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        // Replicate share holdings authentically over the private MLS Device Group (zero manual seeding!)
        existingHolder.router.syncCeremonyLeadership()
        smallerSlotNewDevice.router.syncCeremonyLeadership()
        pumpDeviceGroup(existingHolder, smallerSlotNewDevice)

        val holderKey = existingHolder.db.dkgSessionDao().getSessionById(group.ceremonyId, existingHolder.owner)!!
        val newDevKey = smallerSlotNewDevice.db.dkgSessionDao().getSessionById(group.ceremonyId, smallerSlotNewDevice.owner)!!

        // Both devices agree via replicated Device Group custody that existingHolder leads over smaller-slot new device!
        val holderDecision = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForShareRefresh(existingHolder.db, existingHolder.owner, holderKey),
        )
        assertEquals(existingHolder.slot(), holderDecision.leaderSlot)
        assertEquals(CeremonyLeadership.Leader.Reason.EXISTING_SHARE_HOLDER, holderDecision.reason)

        val newDevDecision = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallerSlotNewDevice.db, smallerSlotNewDevice.owner, newDevKey),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE, newDevDecision.reason)
        assertEquals(existingHolder.slot(), newDevDecision.leaderSlot)
        assertEquals(existingHolder.label, newDevDecision.leaderLabel)

        // Verify SharesSummary UI model on the smaller-slot passive device
        val passiveChatRepo = DatabaseChatRepository(
            database = smallerSlotNewDevice.db,
            scope = CoroutineScope(Dispatchers.Default),
            activeIdentity = MutableStateFlow(null),
        )
        val passiveSummaryBefore = assertNotNull(passiveChatRepo.sharesSummary(newDevRoom))
        assertTrue(passiveSummaryBefore.isPassiveDevice)
        assertEquals(existingHolder.label, passiveSummaryBefore.handledOnDeviceLabel)
        assertEquals(SharesSummary.Rotation.Unavailable, passiveSummaryBefore.rotation)
        assertTrue(passiveSummaryBefore.pending.isEmpty())

        // Smaller-slot device refuses to propose ShareRefresh
        val proposeRefusal = assertFailsWith<IllegalStateException> {
            ShareRefreshManager.proposeRefresh(
                database = smallerSlotNewDevice.db,
                localChatRoom = newDevRoom,
                userPublicKey = smallerSlotNewDevice.owner,
                nostrPrivateKey = smallerSlotNewDevice.hostKeySeed,
                key = newDevKey,
            )
        }
        assertTrue(proposeRefusal.message.orEmpty().contains(existingHolder.label))

        // Bob proposes ShareRefresh; both Alice devices receive it
        val nodes = listOf(
            WireNode("holder", existingHolder.db, holderRoom, existingHolder.owner, existingHolder.hostKeySeed),
            WireNode("newDev", smallerSlotNewDevice.db, newDevRoom, smallerSlotNewDevice.owner, smallerSlotNewDevice.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        val refresh = ShareRefreshManager.proposeRefresh(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())!!,
        )
        pumpMarmotCeremonies(nodes, group.roomId)

        // Existing holder gets approval prompt; smaller-slot passive sibling gets NONE and cannot approve/abandon
        assertNotNull(ShareRefreshManager.pendingApproval(existingHolder.db, existingHolder.db.shareRefreshDao().getSessionById(refresh.id, existingHolder.owner)!!))
        assertNull(ShareRefreshManager.pendingApproval(smallerSlotNewDevice.db, smallerSlotNewDevice.db.shareRefreshDao().getSessionById(refresh.id, smallerSlotNewDevice.owner)!!))
        assertFalse(ShareRefreshManager.progress(smallerSlotNewDevice.db, smallerSlotNewDevice.db.shareRefreshDao().getSessionById(refresh.id, smallerSlotNewDevice.owner)!!)!!.canAbandon)

        ShareRefreshManager.approve(smallerSlotNewDevice.db, newDevRoom, refresh.id, smallerSlotNewDevice.owner, smallerSlotNewDevice.hostKeySeed)
        ShareRefreshManager.abandon(smallerSlotNewDevice.db, newDevRoom, refresh.id, smallerSlotNewDevice.owner)
        assertNull(smallerSlotNewDevice.db.shareRefreshDao().getConfirmation(group.ceremonyId, smallerSlotNewDevice.owner, 0))
        val passiveSentBefore = smallerSlotNewDevice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, ShareRefreshEvents.ALL.toList())
            .filter { it.publicKey == smallerSlotNewDevice.owner }
        assertTrue(passiveSentBefore.isEmpty(), "Passive smaller-slot device must emit zero refresh messages")

        // Existing holder and Carol approve -> refresh completes to generation 1!
        ShareRefreshManager.approve(existingHolder.db, holderRoom, refresh.id, existingHolder.owner, existingHolder.hostKeySeed)
        ShareRefreshManager.approve(carolDb, carolRoom, refresh.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(nodes, group.roomId)

        assertEquals(ShareRefreshStage.COMPLETE, existingHolder.db.shareRefreshDao().getSessionById(refresh.id, existingHolder.owner)?.stage)
        assertEquals(ShareRefreshStage.COMPLETE, smallerSlotNewDevice.db.shareRefreshDao().getSessionById(refresh.id, smallerSlotNewDevice.owner)?.stage)
        assertEquals(ShareRefreshStage.COMPLETE, bobDb.shareRefreshDao().getSessionById(refresh.id, bob.pubKey.toHexKey())?.stage)
        assertEquals(ShareRefreshStage.COMPLETE, carolDb.shareRefreshDao().getSessionById(refresh.id, carol.pubKey.toHexKey())?.stage)

        // Existing holder claimed ShareRefreshConfirmation and holds gen 1 secret share
        assertEquals(refresh.id, existingHolder.db.shareRefreshDao().getConfirmation(group.ceremonyId, existingHolder.owner, 0)?.refreshSessionId)
        val holderGen1 = ShareGenerations.active(existingHolder.db, existingHolder.db.dkgSessionDao().getSessionById(group.ceremonyId, existingHolder.owner)!!)
        assertEquals(1, holderGen1.generation)
        assertNotNull(holderGen1.secretShare)

        // Passive sibling did NOT claim ShareRefreshConfirmation, holds NO gen 1 secret share, and observed gen 1 public table
        assertNull(smallerSlotNewDevice.db.shareRefreshDao().getConfirmation(group.ceremonyId, smallerSlotNewDevice.owner, 0))
        val passiveGen1 = ShareGenerations.active(smallerSlotNewDevice.db, smallerSlotNewDevice.db.dkgSessionDao().getSessionById(group.ceremonyId, smallerSlotNewDevice.owner)!!)
        assertEquals(1, passiveGen1.generation)
        assertNull(passiveGen1.secretShare)
        assertEquals(holderGen1.publicShares, passiveGen1.publicShares)

        // Verify passive sibling emitted ZERO local refresh events
        val holderSentIds = existingHolder.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, ShareRefreshEvents.ALL.toList())
            .filter { it.publicKey == existingHolder.owner }
            .map { it.id }
            .toSet()
        val passiveAliceEvents = smallerSlotNewDevice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, ShareRefreshEvents.ALL.toList())
            .filter { it.publicKey == smallerSlotNewDevice.owner }
        assertTrue(passiveAliceEvents.all { it.id in holderSentIds })
    }

    // ---- 4. Explicit overrides, restart persistence, and roster-change determinism ------------------------------

    @Test
    fun `explicit custodians and anchorSlot overrides work without refactoring and survive restart`() = runBlocking<Unit> {
        val alice = KeyPair()
        val devA = LinkedDevice(alice, label = "Desktop")
        val devB = LinkedDevice(alice, label = "Phone")
        pairDevices(devA, devB)
        pumpDeviceGroup(devA, devB)

        val (lower, higher) = if (devA.slot() < devB.slot()) devA to devB else devB to devA
        val keyId = "deadbeef".repeat(8)

        // Default DKG leader is the lower slot
        assertEquals(lower.slot(), DeviceCeremonyLeadership.resolveForDkg(lower.db, lower.owner).leaderSlot)
        assertEquals(lower.slot(), DeviceCeremonyLeadership.resolveForDkg(higher.db, higher.owner).leaderSlot)

        // Explicit anchor override via DeviceGroupRouter replicates to sibling automatically (zero manual copy!)
        lower.router.setCeremonyAnchorSlot(higher.slot())
        pumpDeviceGroup(lower, higher)

        val lowerAfterOverride = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(lower.db, lower.owner),
        )
        assertEquals(higher.slot(), lowerAfterOverride.leaderSlot)
        assertEquals(higher.label, lowerAfterOverride.leaderLabel)

        val higherAfterOverride = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForDkg(higher.db, higher.owner),
        )
        assertEquals(higher.slot(), higherAfterOverride.leaderSlot)
        assertEquals(CeremonyLeadership.Leader.Reason.ANCHOR_SLOT, higherAfterOverride.reason)

        // Simulate app restart over the SAME database (fresh MarmotEngine + fresh DeviceGroupStores)
        // Check BOTH before ensureRestored() (cold MLS state fallback) and after ensureRestored()!
        val restartedHigher = LinkedDevice(alice, label = higher.label, existingDb = higher.db)
        val coldDecision = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForDkg(restartedHigher.db, restartedHigher.owner),
        )
        assertEquals(higher.slot(), coldDecision.leaderSlot)
        assertEquals(CeremonyLeadership.Leader.Reason.ANCHOR_SLOT, coldDecision.reason)

        restartedHigher.engine.ensureRestored()
        val warmDecision = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForDkg(restartedHigher.db, restartedHigher.owner),
        )
        assertEquals(higher.slot(), warmDecision.leaderSlot)
        assertEquals(CeremonyLeadership.Leader.Reason.ANCHOR_SLOT, warmDecision.reason)
        assertEquals(higher.slot(), restartedHigher.stores.loadCeremonyLeadership().anchorSlot)

        // Corrupted ceremony_leadership blob MUST fail closed (never silently fall back to empty config!)
        restartedHigher.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = restartedHigher.owner.lowercase(),
                name = "ceremony_leadership",
                bytes = byteArrayOf(0x7f, 0x7f, 0x01),
            ),
        )
        val failedClosed = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(restartedHigher.db, restartedHigher.owner),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.ROSTER_UNAVAILABLE, failedClosed.reason)
    }

    @Test
    fun `two pre-upgrade share holders with empty custody never both lead and inactive custodian yields to active sibling`() = runBlocking<Unit> {
        val slotA = "1".repeat(64)
        val slotB = "2".repeat(64)
        val keyId = "cafe".repeat(16)

        val bothActive = listOf(
            RosterDevice(slot = slotA, label = "Phone", isActive = true, isEligible = true),
            RosterDevice(slot = slotB, label = "Desktop", isActive = true, isEligible = true),
        )

        // 1. Two pre-upgrade share-holding devices with EMPTY custodians: ONLY slotA leads, slotB is Passive!
        val aRefresh = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotA, bothActive),
                CeremonyContext(kind = CeremonyKind.SHARE_REFRESH, dkgSessionId = keyId, localHoldsShare = true),
            ),
        )
        val bRefresh = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, bothActive),
                CeremonyContext(kind = CeremonyKind.SHARE_REFRESH, dkgSessionId = keyId, localHoldsShare = true),
            ),
        )
        assertEquals(slotA, aRefresh.leaderSlot)
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, bRefresh.reason)
        assertNull(bRefresh.leaderSlot)
        // Once slotA's holding is confirmed via custody sync, slotB delegates directly with slotA's label!
        val bRefreshConfirmed = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, bothActive),
                CeremonyContext(
                    kind = CeremonyKind.SHARE_REFRESH,
                    dkgSessionId = keyId,
                    localHoldsShare = true,
                    confirmedHolders = setOf(slotA),
                ),
            ),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, bRefreshConfirmed.reason)
        assertEquals(slotA, bRefreshConfirmed.leaderSlot)

        // Explicit anchorSlot = slotB overrides even when custodians is empty and both hold a share
        assertFalse(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotA, bothActive),
                CeremonyContext(kind = CeremonyKind.SHARE_REFRESH, dkgSessionId = keyId, localHoldsShare = true, anchorSlot = slotB),
            ).isLeader,
        )
        assertTrue(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, bothActive),
                CeremonyContext(kind = CeremonyKind.SHARE_REFRESH, dkgSessionId = keyId, localHoldsShare = true, anchorSlot = slotB),
            ).isLeader,
        )

        // 2. Inactive custodian yields to active sibling on BOTH devices for CHILL_DKG and SHARE_REPAIR_TARGET
        val aInactive = listOf(
            RosterDevice(slot = slotA, label = "Phone", isActive = false, isEligible = true),
            RosterDevice(slot = slotB, label = "Desktop", isActive = true, isEligible = true),
        )
        for (kind in listOf(CeremonyKind.CHILL_DKG, CeremonyKind.SHARE_REPAIR_TARGET)) {
            val onA = assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(slotA, aInactive),
                    CeremonyContext(kind = kind, dkgSessionId = keyId, custodians = setOf(slotA)),
                ),
            )
            val onB = assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(slotB, aInactive),
                    CeremonyContext(kind = kind, dkgSessionId = keyId, custodians = setOf(slotA)),
                ),
            )
            assertEquals(slotB, onA.leaderSlot)
            assertEquals(slotB, onB.leaderSlot)
        }
    }

    @Test
    fun `out-of-order passive ShareRefresh proposal does not wedge and catches up after preceding refresh completes`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val devA = LinkedDevice(alice, label = "Desktop")
        val devB = LinkedDevice(alice, label = "Phone")
        pairDevices(devA, devB)
        pumpDeviceGroup(devA, devB)

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val carolDb = newDb()
        val devARoom = seedGovernedKeyRoom(devA.db, group, 0, holdsSecretShare = true)
        val devBRoom = seedGovernedKeyRoom(devB.db, group, 0, holdsSecretShare = false)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        devA.router.syncCeremonyLeadership()
        devB.router.syncCeremonyLeadership()
        pumpDeviceGroup(devA, devB)

        // Run refresh 0 -> 1 AND refresh 1 -> 2 among active holders (devA, bob, carol) WITHOUT delivering to devB yet
        val activeNodes = listOf(
            WireNode("devA", devA.db, devARoom, devA.owner, devA.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        val r1 = ShareRefreshManager.proposeRefresh(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())!!,
        )
        pumpMarmotCeremonies(activeNodes, group.roomId)
        ShareRefreshManager.approve(devA.db, devARoom, r1.id, devA.owner, devA.hostKeySeed)
        ShareRefreshManager.approve(carolDb, carolRoom, r1.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(activeNodes, group.roomId)
        assertEquals(1, ShareGenerations.active(devA.db, devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!).generation)

        val r2 = ShareRefreshManager.proposeRefresh(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())!!,
        )
        pumpMarmotCeremonies(activeNodes, group.roomId)
        ShareRefreshManager.approve(devA.db, devARoom, r2.id, devA.owner, devA.hostKeySeed)
        ShareRefreshManager.approve(carolDb, carolRoom, r2.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(activeNodes, group.roomId)
        assertEquals(2, ShareGenerations.active(devA.db, devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!).generation)

        // Deliver refresh 2's messages (gen 1 -> 2) to passive devB FIRST while devB is still at gen 0!
        val allRefreshEvents = bobDb.marmotInnerEventDao()
            .getByChatRoomAndKinds(group.roomId, ShareRefreshEvents.ALL.toList())
        val r1Events = allRefreshEvents.filter { ShareRefreshEvents.parseSessionId(it.tags) == r1.id }
        val r2Events = allRefreshEvents.filter { ShareRefreshEvents.parseSessionId(it.tags) == r2.id }

        for (stored in r2Events.sortedWith(compareBy({ it.createdAt }, { it.kind }))) {
            devB.db.marmotInnerEventDao().upsert(stored.copy(chatRoomId = group.roomId))
            val ev = Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")
            ShareRefreshManager.processRefreshPayload(devB.db, devBRoom, ev, devB.owner, devB.hostKeySeed)
        }
        // r2 must NOT be wedged as FAILED on passive devB!
        assertNull(devB.db.shareRefreshDao().getSessionById(r2.id, devB.owner))

        // Now deliver refresh 1 (gen 0 -> 1) to passive devB -> r1 completes AND automatically replays deferred r2 -> gen 2!
        for (stored in r1Events.sortedWith(compareBy({ it.createdAt }, { it.kind }))) {
            devB.db.marmotInnerEventDao().upsert(stored.copy(chatRoomId = group.roomId))
            val ev = Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")
            ShareRefreshManager.processRefreshPayload(devB.db, devBRoom, ev, devB.owner, devB.hostKeySeed)
        }

        assertEquals(ShareRefreshStage.COMPLETE, devB.db.shareRefreshDao().getSessionById(r1.id, devB.owner)?.stage)
        assertEquals(ShareRefreshStage.COMPLETE, devB.db.shareRefreshDao().getSessionById(r2.id, devB.owner)?.stage)
        val devBGen2 = ShareGenerations.active(devB.db, devB.db.dkgSessionDao().getSessionById(group.ceremonyId, devB.owner)!!)
        assertEquals(2, devBGen2.generation)
        assertNull(devBGen2.secretShare)
        assertEquals(
            ShareGenerations.active(devA.db, devA.db.dkgSessionDao().getSessionById(group.ceremonyId, devA.owner)!!).publicShares,
            devBGen2.publicShares,
        )
    }

    @Test
    fun `roster changes deterministically recompute leader across active, inactive, leaving, and multi-custodian sets`() = runBlocking<Unit> {
        val slotA = "1".repeat(64)
        val slotB = "2".repeat(64)
        val slotC = "3".repeat(64)

        val allActive = listOf(
            RosterDevice(slot = slotC, label = "Tablet", isActive = true, isEligible = true),
            RosterDevice(slot = slotA, label = "Phone", isActive = true, isEligible = true),
            RosterDevice(slot = slotB, label = "Desktop", isActive = true, isEligible = true),
        )

        // 1. Deterministic regardless of input roster order: lowest active slot (slotA) wins
        assertEquals(
            slotA,
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotA, allActive),
                CeremonyContext(kind = CeremonyKind.CHILL_DKG),
            ).leaderSlot,
        )
        assertEquals(
            slotA,
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, allActive.reversed()),
                CeremonyContext(kind = CeremonyKind.CHILL_DKG),
            ).leaderSlot,
        )

        // 2. When slotA becomes INACTIVE, slotB (lowest ACTIVE slot) deterministically takes over
        val aInactive = listOf(
            RosterDevice(slot = slotA, label = "Phone", isActive = false, isEligible = true),
            RosterDevice(slot = slotB, label = "Desktop", isActive = true, isEligible = true),
            RosterDevice(slot = slotC, label = "Tablet", isActive = true, isEligible = true),
        )
        assertEquals(
            slotB,
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, aInactive),
                CeremonyContext(kind = CeremonyKind.CHILL_DKG),
            ).leaderSlot,
        )
        assertFalse(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotA, aInactive),
                CeremonyContext(kind = CeremonyKind.CHILL_DKG),
            ).isLeader,
        )

        // 3. When slotA is unmade / being removed (isEligible = false), it fails closed to Passive
        val aLeaving = listOf(
            RosterDevice(slot = slotA, label = "Phone", isActive = false, isEligible = false),
            RosterDevice(slot = slotB, label = "Desktop", isActive = true, isEligible = true),
        )
        val leavingDecision = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotA, aLeaving),
                CeremonyContext(kind = CeremonyKind.CHILL_DKG),
            ),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DEVICE_NOT_ELIGIBLE, leavingDecision.reason)
        assertEquals(slotB, leavingDecision.leaderSlot)

        // 4. Multi-custodian set (future D1-B readiness): custodians = {slotB, slotC} excludes slotA even though slotA is smallest
        val multiCustodianContext = CeremonyContext(
            kind = CeremonyKind.SHARE_REFRESH,
            dkgSessionId = "abcd".repeat(16),
            localHoldsShare = true,
            custodians = setOf(slotB, slotC),
        )
        assertFalse(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotA, allActive),
                multiCustodianContext,
            ).isLeader,
        )
        assertEquals(
            slotB,
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, allActive),
                multiCustodianContext,
            ).leaderSlot,
        )
        // With anchorSlot = slotC inside the custodian set, slotC wins
        val anchoredMulti = multiCustodianContext.copy(anchorSlot = slotC)
        assertTrue(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotC, allActive),
                anchoredMulti,
            ).isLeader,
        )
        assertFalse(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.LinkedGroup(slotB, allActive),
                anchoredMulti,
            ).isLeader,
        )

        // 5. Roster unavailable fails closed to Passive
        val unavailable = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolve(
                AccountDeviceContext.Unavailable(slotA),
                CeremonyContext(kind = CeremonyKind.CHILL_DKG),
            ),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.ROSTER_UNAVAILABLE, unavailable.reason)

        // 6. Live device-group removal shifts leadership deterministically to the remaining active device
        val alice = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        // Converge initial empty-holdings rosterEpoch before seeding key K1 locally so Part A tests
        // pre-coverage local custody updates before K1 is cross-delivered.
        pumpDeviceGroup(dev1, dev2)
        val (lower, higher) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1
        assertFalse(DeviceCeremonyLeadership.resolveForDkg(higher.db, higher.owner).isLeader)

        assertTrue(higher.router.removeDevice(lower.slot()))
        val afterRemoval = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForDkg(higher.db, higher.owner),
        )
        assertEquals(higher.slot(), afterRemoval.leaderSlot)
    }

    // ---- 5. Round-2 P1 regression suite: partial views, generation mismatch, AB-BA lock, replay & custodian loss --

    @Test
    fun `pre-coverage and post-coverage local custody updates before cross-delivery never elect two leaders`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        // Converge initial empty-holdings rosterEpoch before seeding key K1 locally so Part A tests
        // pre-coverage local custody updates before K1 is cross-delivered.
        pumpDeviceGroup(dev1, dev2)
        val (lower, higher) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        // Part A: Pre-coverage dual-holder — higher runs syncCeremonyLeadership locally BEFORE pumpDeviceGroup.
        val group1 = RefreshGroup(listOf(alice, bob, carol), t = 2)
        seedGovernedKeyRoom(lower.db, group1, 0, holdsSecretShare = true)
        seedGovernedKeyRoom(higher.db, group1, 0, holdsSecretShare = true)

        assertTrue(higher.router.syncCeremonyLeadership(flushOutbox = false))

        val lowerKey1 = lower.db.dkgSessionDao().getSessionById(group1.ceremonyId, lower.owner)!!
        val higherKey1 = higher.db.dkgSessionDao().getSessionById(group1.ceremonyId, higher.owner)!!
        val onLowerBefore = DeviceCeremonyLeadership.resolveForShareRefresh(lower.db, lower.owner, lowerKey1)
        val onHigherBefore = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(higher.db, higher.owner, higherKey1),
        )
        assertTrue(onLowerBefore.isLeader)
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, onHigherBefore.reason)
        assertNull(onHigherBefore.leaderSlot)

        // SHARE_REPAIR_TARGET also agrees strictly on lower before cross-delivery.
        assertTrue(DeviceCeremonyLeadership.resolveForShareRepairTarget(lower.db, lower.owner, lowerKey1).isLeader)
        assertFalse(DeviceCeremonyLeadership.resolveForShareRepairTarget(higher.db, higher.owner, higherKey1).isLeader)

        // Part B: Post-coverage mutation BEFORE pumpDeviceGroup (pr-gpt P1-1):
        // First let BOTH siblings reach full coverage (`reportedSeqBySlot > 0` for every slot).
        lower.router.syncCeremonyLeadership()
        higher.router.syncCeremonyLeadership()
        pumpDeviceGroup(lower, higher)
        assertTrue((lower.stores.loadCeremonyLeadership().reportedSeqBySlot[higher.slot()] ?: 0L) > 0L)
        assertTrue((higher.stores.loadCeremonyLeadership().reportedSeqBySlot[lower.slot()] ?: 0L) > 0L)

        // Now BOTH acquire a brand-new key K2 AFTER initial coverage, and ONLY higher runs its local pump!
        val group2 = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "ce0e0002".padEnd(64, '0'))
        seedGovernedKeyRoom(lower.db, group2, 0, holdsSecretShare = true)
        seedGovernedKeyRoom(higher.db, group2, 0, holdsSecretShare = true)
        assertTrue(higher.router.syncCeremonyLeadership(flushOutbox = false))

        val lowerKey2 = lower.db.dkgSessionDao().getSessionById(group2.ceremonyId, lower.owner)!!
        val higherKey2 = higher.db.dkgSessionDao().getSessionById(group2.ceremonyId, higher.owner)!!
        // ZERO split-brain on SHARE_REFRESH or SHARE_REPAIR_TARGET post-coverage!
        assertTrue(DeviceCeremonyLeadership.resolveForShareRefresh(lower.db, lower.owner, lowerKey2).isLeader)
        val higherK2Refresh = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(higher.db, higher.owner, higherKey2),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, higherK2Refresh.reason)
        assertTrue(DeviceCeremonyLeadership.resolveForShareRepairTarget(lower.db, lower.owner, lowerKey2).isLeader)
        assertFalse(DeviceCeremonyLeadership.resolveForShareRepairTarget(higher.db, higher.owner, higherKey2).isLeader)

        // Part C: Pre-coverage smaller-slot non-holder (pr-gpt P1-2(a)):
        // Fresh pair where ONLY higher holds K3 and smaller-slot lower holds NO share; BEFORE custody sync,
        // neither delegates to non-holder lower and both expose matching `leaderSlot == null`;
        // AFTER custody sync, higher leads and lower points to higher!
        val dev3 = LinkedDevice(alice, label = "New Phone")
        val dev4 = LinkedDevice(alice, label = "Existing Laptop")
        pairDevices(dev3, dev4)
        val (smallNonHolder, largeHolder) = if (dev3.slot() < dev4.slot()) dev3 to dev4 else dev4 to dev3
        val group3 = RefreshGroup(listOf(alice, bob, carol), t = 2)
        seedGovernedKeyRoom(smallNonHolder.db, group3, 0, holdsSecretShare = false)
        seedGovernedKeyRoom(largeHolder.db, group3, 0, holdsSecretShare = true)

        val smallKey3 = smallNonHolder.db.dkgSessionDao().getSessionById(group3.ceremonyId, smallNonHolder.owner)!!
        val largeKey3 = largeHolder.db.dkgSessionDao().getSessionById(group3.ceremonyId, largeHolder.owner)!!
        val smallBefore = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallNonHolder.db, smallNonHolder.owner, smallKey3),
        )
        val largeBefore = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(largeHolder.db, largeHolder.owner, largeKey3),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE, smallBefore.reason)
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, largeBefore.reason)
        assertNull(smallBefore.leaderSlot)
        assertNull(largeBefore.leaderSlot)

        // Once custody syncs, smallNonHolder attests nonHolderGenerations[K3] = 0 -> largeHolder leads immediately!
        largeHolder.router.syncCeremonyLeadership()
        smallNonHolder.router.syncCeremonyLeadership()
        pumpDeviceGroup(smallNonHolder, largeHolder)

        val largeAfter = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForShareRefresh(largeHolder.db, largeHolder.owner, largeKey3),
        )
        assertEquals(largeHolder.slot(), largeAfter.leaderSlot)
        val smallAfter = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallNonHolder.db, smallNonHolder.owner, smallKey3),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE, smallAfter.reason)
        assertEquals(largeHolder.slot(), smallAfter.leaderSlot)
        assertEquals(largeHolder.label, smallAfter.leaderLabel)
    }

    @Test
    fun `historical gen-0-only holder never blocks active gen-1 holder and inactive custodian yields on Refresh`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Old Laptop")
        val dev2 = LinkedDevice(alice, label = "Current Phone")
        pairDevices(dev1, dev2)
        // Put the gen-0-only device on the LOWER slot (harder case: would win lowest-slot tie-break!)
        val (gen0Only, gen1Holder) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val carolDb = newDb()
        val gen0Room = seedGovernedKeyRoom(gen0Only.db, group, 0, holdsSecretShare = true)
        val gen1Room = seedGovernedKeyRoom(gen1Holder.db, group, 0, holdsSecretShare = true)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        // Run refresh 0 -> 1 with gen1Holder + bob + carol (gen0Only observes passively -> retains old gen 0 secretShare,
        // while active gen 1 on gen0Only has secretShare = null!)
        gen0Only.router.setCeremonyAnchorSlot(gen1Holder.slot())
        pumpDeviceGroup(gen0Only, gen1Holder)
        val nodes = listOf(
            WireNode("gen1Holder", gen1Holder.db, gen1Room, gen1Holder.owner, gen1Holder.hostKeySeed),
            WireNode("gen0Only", gen0Only.db, gen0Room, gen0Only.owner, gen0Only.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        val r1 = ShareRefreshManager.proposeRefresh(
            database = gen1Holder.db,
            localChatRoom = gen1Room,
            userPublicKey = gen1Holder.owner,
            nostrPrivateKey = gen1Holder.hostKeySeed,
            key = gen1Holder.db.dkgSessionDao().getSessionById(group.ceremonyId, gen1Holder.owner)!!,
        )
        pumpMarmotCeremonies(nodes, group.roomId)
        ShareRefreshManager.approve(bobDb, bobRoom, r1.id, bob.pubKey.toHexKey(), bob.privKey!!)
        ShareRefreshManager.approve(carolDb, carolRoom, r1.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(nodes, group.roomId)

        // Re-inject unwiped gen-0 secretShare on gen0Only (simulating before GroupKeyState wipe completes
        // or a pre-upgrade device) so getKeyHoldingSessions() returns this key on gen0Only while active
        // gen 1 has secretShare = null!
        val gen0Session = assertNotNull(gen0Only.db.dkgSessionDao().getSessionById(group.ceremonyId, gen0Only.owner))
        gen0Only.db.dkgSessionDao().upsert(
            gen0Session.copy(secretShare = group.keyMaterial.secretShares[group.idOf[0]].value.toHex()),
        )
        assertNotNull(gen0Only.db.dkgSessionDao().getSessionById(group.ceremonyId, gen0Only.owner)?.secretShare)
        assertNull(ShareGenerations.active(gen0Only.db, gen0Only.db.dkgSessionDao().getSessionById(group.ceremonyId, gen0Only.owner)!!).secretShare)
        assertNotNull(ShareGenerations.active(gen1Holder.db, gen1Holder.db.dkgSessionDao().getSessionById(group.ceremonyId, gen1Holder.owner)!!).secretShare)

        // Clear anchor so lowest-slot tie-breaking would favor gen0Only if generation filtering were broken!
        gen1Holder.router.setCeremonyAnchorSlot(null)
        gen0Only.router.syncCeremonyLeadership()
        gen1Holder.router.syncCeremonyLeadership()
        pumpDeviceGroup(gen0Only, gen1Holder)

        // For gen-1 ShareRefresh: ONLY gen1Holder is elected Leader; gen0Only is Passive(NO_LOCAL_SHARE)!
        val gen1Decision = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForShareRefresh(
                gen1Holder.db,
                gen1Holder.owner,
                gen1Holder.db.dkgSessionDao().getSessionById(group.ceremonyId, gen1Holder.owner)!!,
                baseGeneration = 1,
            ),
        )
        assertEquals(gen1Holder.slot(), gen1Decision.leaderSlot)
        val gen0Decision = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(
                gen0Only.db,
                gen0Only.owner,
                gen0Only.db.dkgSessionDao().getSessionById(group.ceremonyId, gen0Only.owner)!!,
                baseGeneration = 1,
            ),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE, gen0Decision.reason)
        assertEquals(gen1Holder.slot(), gen0Decision.leaderSlot)

        // Inactive sole holder vs active non-holder AND dual-holder active-over-inactive (pr-glm P1-2 & pr-gpt P1-2(b)):
        val slotA = "1".repeat(64)
        val slotB = "2".repeat(64)
        val aInactive = listOf(
            RosterDevice(slot = slotA, label = "Offline", isActive = false, isEligible = true),
            RosterDevice(slot = slotB, label = "Online", isActive = true, isEligible = true),
        )
        for (kind in listOf(CeremonyKind.SHARE_REFRESH, CeremonyKind.SHARE_REPAIR_HELP)) {
            // Case 1: BOTH hold the share -> active slotB outranks inactive slotA.
            assertTrue(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(slotB, aInactive),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = true,
                        custodians = setOf(slotA),
                        confirmedHolders = setOf(slotA, slotB),
                    ),
                ).isLeader,
            )
            val inactiveDual = assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(slotA, aInactive),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = true,
                        custodians = setOf(slotA),
                        confirmedHolders = setOf(slotA, slotB),
                    ),
                ),
            )
            assertEquals(slotB, inactiveDual.leaderSlot)

            // Case 2: SOLE holder slotA is INACTIVE and active slotB is a confirmed non-holder ->
            // slotA MUST lead (no mutual passivity!) and slotB agrees on leaderSlot = slotA, label = "Offline".
            val inactiveSole = assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(slotA, aInactive),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = true,
                        confirmedHolders = setOf(slotA),
                        confirmedNonHolders = setOf(slotB),
                    ),
                ),
            )
            assertEquals(slotA, inactiveSole.leaderSlot)
            val activeNonHolder = assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(slotB, aInactive),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = false,
                        confirmedHolders = setOf(slotA),
                        confirmedNonHolders = setOf(slotB),
                    ),
                ),
            )
            assertEquals(CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE, activeNonHolder.reason)
            assertEquals(slotA, activeNonHolder.leaderSlot)
            assertEquals("Offline", activeNonHolder.leaderLabel)
        }
    }

    @Test
    fun `notifyLocalShareHoldingsChanged inside withStateTransition never deadlocks with router mutex`() = runBlocking<Unit> {
        val alice = KeyPair()
        val devA = LinkedDevice(alice, label = "Desktop")
        val devB = LinkedDevice(alice, label = "Phone")
        pairDevices(devA, devB)
        pumpDeviceGroup(devA, devB)

        // Simulate inbound ceremony completion inside engine.withStateTransition while a concurrent
        // router worker runs syncCeremonyLeadership (which takes router.mutex -> engine.withStateTransition).
        withTimeout(5_000) {
            val routerJob = async(Dispatchers.Default) {
                repeat(10) { devA.router.syncCeremonyLeadership(flushOutbox = false) }
            }
            devA.engine.withStateTransition {
                DeviceCeremonyLeadership.notifyLocalShareHoldingsChanged(devA.db, devA.owner)
            }
            routerJob.await()
        }
    }

    @Test
    fun `out-of-order derived-room ShareRefresh replays automatically after passive DKG completes and survives restart`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Desktop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val (leader, passive) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        val members = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey())
        val dkgRoomId = ChatRoom.deriveChatRoomId(members.toSet())
        val bobDb = newDb()
        val leaderDkgRoom = seedNip17Room(leader.db, dkgRoomId, leader.owner, members)
        val passiveDkgRoom = seedNip17Room(passive.db, dkgRoomId, passive.owner, members)
        val bobDkgRoom = seedNip17Room(bobDb, dkgRoomId, bob.pubKey.toHexKey(), members)

        // Complete ChillDKG between leader and bob ONLY (hold CERTIFICATE back from passive!)
        val dkgSession = ChillDkgRitualManager.proposeRitual(bobDb, bobDkgRoom, bob.pubKey.toHexKey(), bob.privKey!!, threshold = 2)
        val activeDkgNodes = listOf(
            WireNode("leader", leader.db, leaderDkgRoom, leader.owner, leader.hostKeySeed),
            WireNode("bob", bobDb, bobDkgRoom, bob.pubKey.toHexKey(), bob.privKey!!),
        )
        pumpDkgNip17(activeDkgNodes, dkgRoomId)
        ChillDkgRitualManager.approve(leader.db, leaderDkgRoom, dkgSession.id, leader.owner, DkgApprovalStep.HOST_KEY, leader.hostKeySeed)
        pumpDkgNip17(activeDkgNodes, dkgRoomId)

        val leaderFinal = assertNotNull(leader.db.dkgSessionDao().getSessionById(dkgSession.id, leader.owner))
        val bobFinal = assertNotNull(bobDb.dkgSessionDao().getSessionById(dkgSession.id, bob.pubKey.toHexKey()))
        assertEquals(DkgRitualStage.COMPLETE, leaderFinal.stage)

        // Create the SEPARATE derived governed room on all 3 DBs
        val derivedRoomId = SharedKeyDerivation.marmotGroupId(assertNotNull(leaderFinal.thresholdPublicKey))
        suspend fun seedDerived(db: GizaDatabase, userPubKey: HexKey): LocalChatRoom {
            db.chatRoomDao().upsert(
                ChatRoom(
                    id = derivedRoomId,
                    userPublicKey = userPubKey,
                    subject = "Derived",
                    description = SharedKeyDerivation.describe("Admins."),
                    mlsGroupState = "00",
                ),
            )
            return checkNotNull(db.chatRoomDao().findChatRoomById(derivedRoomId))
        }
        val leaderGovRoom = seedDerived(leader.db, leader.owner)
        val passiveGovRoom = seedDerived(passive.db, passive.owner)
        val bobGovRoom = seedDerived(bobDb, bob.pubKey.toHexKey())

        // Run ShareRefresh (gen 0 -> 1) in the derived room between leader and bob
        val refresh = ShareRefreshManager.proposeRefresh(bobDb, bobGovRoom, bob.pubKey.toHexKey(), bob.privKey!!, bobFinal)
        val activeRefreshNodes = listOf(
            WireNode("leader", leader.db, leaderGovRoom, leader.owner, leader.hostKeySeed),
            WireNode("bob", bobDb, bobGovRoom, bob.pubKey.toHexKey(), bob.privKey!!),
        )
        pumpMarmotCeremonies(activeRefreshNodes, derivedRoomId)
        ShareRefreshManager.approve(leader.db, leaderGovRoom, refresh.id, leader.owner, leader.hostKeySeed)
        pumpMarmotCeremonies(activeRefreshNodes, derivedRoomId)
        assertEquals(ShareRefreshStage.COMPLETE, leader.db.shareRefreshDao().getSessionById(refresh.id, leader.owner)?.stage)

        // Deliver ALL derived-room ShareRefresh events to passive BEFORE passive receives the DKG CERTIFICATE!
        val refreshEvents = bobDb.marmotInnerEventDao()
            .getByChatRoomAndKinds(derivedRoomId, ShareRefreshEvents.ALL.toList())
            .sortedWith(compareBy({ it.createdAt }, { it.kind }))
        for (stored in refreshEvents) {
            passive.db.marmotInnerEventDao().upsert(stored.copy(chatRoomId = derivedRoomId))
            val ev = Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")
            ShareRefreshManager.processRefreshPayload(passive.db, passiveGovRoom, ev, passive.owner, passive.hostKeySeed)
        }
        assertNull(passive.db.shareRefreshDao().getSessionById(refresh.id, passive.owner))

        // Now deliver DKG messages in the CEREMONY room (dkgRoomId != derivedRoomId) to passive ->
        // passive completes DKG AND automatically replays the derived-room ShareRefresh WITHOUT redelivery!
        val dkgPayloads = bobDb.giftWrapPayloadDao()
            .getByChatRoomAndKinds(dkgRoomId, DkgRitualEvents.ALL.toList())
            .sortedWith(compareBy({ it.createdAt }, { it.kind }))
        for (p in dkgPayloads) {
            val ev = Event(p.id, p.publicKey, p.createdAt.epochSeconds, p.kind, p.tags, p.content, "")
            ChillDkgRitualManager.processRitualPayload(passive.db, passiveDkgRoom, ev, passive.owner, passive.hostKeySeed)
        }
        assertEquals(DkgRitualStage.COMPLETE, passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner)?.stage)
        assertEquals(ShareRefreshStage.COMPLETE, passive.db.shareRefreshDao().getSessionById(refresh.id, passive.owner)?.stage)
        assertEquals(1, ShareGenerations.active(passive.db, passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner)!!).generation)

        // Restart-safety: simulate a second refresh (1 -> 2) stored in marmotInnerEventDao while passive
        // crashed before replay; calling ShareRefreshManager.resumeRunning replays and completes it!
        val r2 = ShareRefreshManager.proposeRefresh(bobDb, bobGovRoom, bob.pubKey.toHexKey(), bob.privKey!!, bobFinal)
        pumpMarmotCeremonies(activeRefreshNodes, derivedRoomId)
        ShareRefreshManager.approve(leader.db, leaderGovRoom, r2.id, leader.owner, leader.hostKeySeed)
        pumpMarmotCeremonies(activeRefreshNodes, derivedRoomId)
        val r2Events = bobDb.marmotInnerEventDao()
            .getByChatRoomAndKinds(derivedRoomId, ShareRefreshEvents.ALL.toList())
            .filter { ShareRefreshEvents.parseSessionId(it.tags) == r2.id }
        r2Events.forEach { passive.db.marmotInnerEventDao().upsert(it.copy(chatRoomId = derivedRoomId)) }
        assertNull(passive.db.shareRefreshDao().getSessionById(r2.id, passive.owner))

        ShareRefreshManager.resumeRunning(passive.db, passive.owner, passive.hostKeySeed)
        assertEquals(ShareRefreshStage.COMPLETE, passive.db.shareRefreshDao().getSessionById(r2.id, passive.owner)?.stage)
        assertEquals(2, ShareGenerations.active(passive.db, passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner)!!).generation)
    }

    @Test
    fun `mid-refresh leadership shift never erases confirmed PENDING secret share`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Desktop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        val (leader, sibling) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val carolDb = newDb()
        val leaderRoom = seedGovernedKeyRoom(leader.db, group, 0, holdsSecretShare = true)
        val siblingRoom = seedGovernedKeyRoom(sibling.db, group, 0, holdsSecretShare = true)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        leader.router.syncCeremonyLeadership()
        sibling.router.syncCeremonyLeadership()
        pumpDeviceGroup(leader, sibling)

        val refresh = ShareRefreshManager.proposeRefresh(bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!, bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())!!)
        val nodes = listOf(
            WireNode("leader", leader.db, leaderRoom, leader.owner, leader.hostKeySeed),
            WireNode("sibling", sibling.db, siblingRoom, sibling.owner, sibling.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        pumpMarmotCeremonies(nodes, group.roomId)
        ShareRefreshManager.approve(leader.db, leaderRoom, refresh.id, leader.owner, leader.hostKeySeed)
        ShareRefreshManager.approve(carolDb, carolRoom, refresh.id, carol.pubKey.toHexKey(), carol.privKey!!)

        // Deliver ROUND_1 and COORDINATOR_ROUND_1 ONLY (hold CERTIFICATE back!) so leader stores PENDING secretShare
        fun pumpExceptCertificate() = runBlocking {
            var moved = true
            while (moved) {
                moved = false
                for (sender in nodes) {
                    val events = sender.db.marmotInnerEventDao()
                        .getByChatRoomAndKinds(group.roomId, ShareRefreshEvents.ALL.toList())
                        .filter { it.kind != ShareRefreshEvents.CERTIFICATE }
                    for (stored in events) {
                        val ev = Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")
                        for (recipient in nodes) {
                            if (recipient === sender) continue
                            if (!recipient.received.add(stored.id)) continue
                            recipient.db.marmotInnerEventDao().upsert(stored.copy(chatRoomId = group.roomId))
                            ShareRefreshManager.processRefreshPayload(recipient.db, recipient.room, ev, recipient.publicKey, recipient.hostKeySeed)
                            moved = true
                        }
                    }
                }
            }
        }
        pumpExceptCertificate()
        val pendingRow = assertNotNull(leader.db.keyShareDao().getGeneration(group.ceremonyId, leader.owner, 1))
        assertEquals(ShareGenerationState.PENDING, pendingRow.state)
        val pendingSecret = assertNotNull(pendingRow.secretShare)

        // Shift anchor/custody to sibling BEFORE CERTIFICATE arrives (making leader Passive!)
        leader.stores.setKeyCustodians(group.ceremonyId, setOf(sibling.slot()))
        leader.router.setCeremonyAnchorSlot(sibling.slot())
        pumpDeviceGroup(leader, sibling)
        assertFalse(
            DeviceCeremonyLeadership.resolveForShareRefresh(
                leader.db,
                leader.owner,
                leader.db.dkgSessionDao().getSessionById(group.ceremonyId, leader.owner)!!,
                baseGeneration = 0,
            ).isLeader,
        )

        // Now deliver CERTIFICATE -> leader activates gen 1 and MUST preserve its confirmed PENDING secretShare!
        pumpMarmotCeremonies(nodes, group.roomId)
        val activated = assertNotNull(leader.db.keyShareDao().getGeneration(group.ceremonyId, leader.owner, 1))
        assertEquals(ShareGenerationState.ACTIVE, activated.state)
        assertEquals(pendingSecret, activated.secretShare, "Leadership shift must never erase an already-confirmed PENDING secret share")
    }

    private fun testSigningIdentity(keyPair: KeyPair, hostKeySeed: ByteArray? = null): Identity {
        val dir = Files.createTempDirectory("giza-leadership-prefs").toFile().apply { deleteOnExit() }
        val privateKey = PrivateKey(ByteVector32(requireNotNull(keyPair.privKey)))
        return Identity.signing(
            id = privateKey.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = privateKey,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("user.preferences_pb").path.toPath() }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { dir.resolve("internal.preferences_pb").path.toPath() }),
            hostKeySeed = hostKeySeed,
        )
    }

    @Test
    fun `custodian loss on LIVE public-only sibling recovers through DatabaseChatRepository (2-of-2 takeover and 2-of-3 ShareRepair)`() = runBlocking<Unit> {
        // Part A: 2-of-2 custodian loss -> DatabaseChatRepository.sharesSummary + askToBeRepaired runs local takeover!
        val alice = KeyPair()
        val bob = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Lost Desktop")
        val dev2 = LinkedDevice(alice, label = "Surviving Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val (custodian, survivor) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        val members2 = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey())
        val dkgRoomId = ChatRoom.deriveChatRoomId(members2.toSet())
        val bobDb2 = newDb()
        val custodianRoom = seedNip17Room(custodian.db, dkgRoomId, custodian.owner, members2)
        val survivorRoom = seedNip17Room(survivor.db, dkgRoomId, survivor.owner, members2)
        val bobRoom2 = seedNip17Room(bobDb2, dkgRoomId, bob.pubKey.toHexKey(), members2)

        val dkgNodes = listOf(
            WireNode("custodian", custodian.db, custodianRoom, custodian.owner, custodian.hostKeySeed),
            WireNode("survivor", survivor.db, survivorRoom, survivor.owner, survivor.hostKeySeed),
            WireNode("bob", bobDb2, bobRoom2, bob.pubKey.toHexKey(), bob.privKey!!),
        )
        val dkgSession = ChillDkgRitualManager.proposeRitual(bobDb2, bobRoom2, bob.pubKey.toHexKey(), bob.privKey!!, threshold = 2)
        pumpDkgNip17(dkgNodes, dkgRoomId)
        ChillDkgRitualManager.approve(custodian.db, custodianRoom, dkgSession.id, custodian.owner, DkgApprovalStep.HOST_KEY, custodian.hostKeySeed)
        pumpDkgNip17(dkgNodes, dkgRoomId)
        custodian.router.syncCeremonyLeadership()
        survivor.router.syncCeremonyLeadership()
        pumpDeviceGroup(custodian, survivor)

        // Create the governed room backed by the completed 2-of-2 key so DatabaseChatRepository.sharesSummary works.
        val survivorKeyBefore = assertNotNull(survivor.db.dkgSessionDao().getSessionById(dkgSession.id, survivor.owner))
        assertEquals(DkgRitualStage.COMPLETE, survivorKeyBefore.stage)
        assertNull(survivorKeyBefore.secretShare)
        val govRoomId2 = SharedKeyDerivation.marmotGroupId(assertNotNull(survivorKeyBefore.thresholdPublicKey))
        survivor.db.chatRoomDao().upsert(
            ChatRoom(
                id = govRoomId2,
                userPublicKey = survivor.owner,
                subject = "TwoOfTwo",
                description = SharedKeyDerivation.describe("Admins."),
                mlsGroupState = "00",
            ),
        )
        val survivorGovRoom = checkNotNull(survivor.db.chatRoomDao().findChatRoomById(govRoomId2))
        val survivorRepo = DatabaseChatRepository(
            database = survivor.db,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            activeIdentity = MutableStateFlow(testSigningIdentity(alice, survivor.hostKeySeed)),
        )

        // While custodian is still in the Device Roster: survivor is passive and cannot steal custody or repair.
        val summaryBefore = assertNotNull(survivorRepo.sharesSummary(survivorGovRoom))
        assertFalse(summaryBefore.canAskToBeRepaired, "Passive sibling must not show repair while custodian is in roster")
        assertTrue(summaryBefore.isPassiveDevice)
        assertEquals(custodian.label, summaryBefore.handledOnDeviceLabel)
        assertEquals(SharesSummary.Rotation.Unavailable, summaryBefore.rotation)
        assertFalse(DeviceCeremonyLeadership.recoverShareForCustodyTakeover(survivor.db, survivor.owner, survivorKeyBefore, survivor.hostKeySeed))

        // Custodian is lost and removed -> sharesSummary unlocks canAskToBeRepaired on the survivor!
        assertTrue(survivor.router.removeDevice(custodian.slot()))
        val summaryAfterRemoval = assertNotNull(survivorRepo.sharesSummary(survivorGovRoom))
        assertTrue(summaryAfterRemoval.canAskToBeRepaired, "Surviving leader must be able to recover missing LIVE share after custodian removal")
        assertFalse(summaryAfterRemoval.isPassiveDevice)

        // Production entry point: askToBeRepaired recovers the 2-of-2 share locally via recoverShareForCustodyTakeover!
        assertNull(survivorRepo.askToBeRepaired(survivorGovRoom))
        val recovered = assertNotNull(survivor.db.dkgSessionDao().getSessionById(dkgSession.id, survivor.owner)?.secretShare)
        assertEquals(custodian.db.dkgSessionDao().getSessionById(dkgSession.id, custodian.owner)?.secretShare, recovered)
        val summaryAfterTakeover = assertNotNull(survivorRepo.sharesSummary(survivorGovRoom))
        assertFalse(summaryAfterTakeover.canAskToBeRepaired)
        assertEquals(SharesSummary.Rotation.Available, summaryAfterTakeover.rotation)

        // Part B: 2-of-3 custodian loss without local recoveryData (e.g. repaired/imported key) ->
        // local takeover returns false, so DatabaseChatRepository.askToBeRepaired falls back to ShareRepair!
        val carol = KeyPair()
        val dev3 = LinkedDevice(alice, label = "Lost Laptop")
        val dev4 = LinkedDevice(alice, label = "Surviving Tablet")
        pairDevices(dev3, dev4)
        val (lostHolder, tablet) = if (dev3.slot() < dev4.slot()) dev3 to dev4 else dev4 to dev3
        val tabletHostSeed = tablet.hostKeySeed

        val group3 = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb3 = newDb()
        val carolDb3 = newDb()
        seedGovernedKeyRoom(lostHolder.db, group3, 0, holdsSecretShare = true)
        val tabletRoom = seedGovernedKeyRoom(tablet.db, group3, 0, holdsSecretShare = false)
        val bobRoom3 = seedGovernedKeyRoom(bobDb3, group3, 1, holdsSecretShare = true)
        val carolRoom3 = seedGovernedKeyRoom(carolDb3, group3, 2, holdsSecretShare = true)

        lostHolder.router.syncCeremonyLeadership()
        tablet.router.syncCeremonyLeadership()
        pumpDeviceGroup(lostHolder, tablet)

        val tabletRepo = DatabaseChatRepository(
            database = tablet.db,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            activeIdentity = MutableStateFlow(testSigningIdentity(alice, tabletHostSeed)),
        )
        // Before removing lostHolder, tablet is passive and cannot start repair.
        val tabletBefore = assertNotNull(tabletRepo.sharesSummary(tabletRoom))
        assertFalse(tabletBefore.canAskToBeRepaired)
        assertTrue(tabletBefore.isPassiveDevice)

        // Remove lostHolder -> tablet becomes sole leader with LIVE standing and missing local share!
        assertTrue(tablet.router.removeDevice(lostHolder.slot()))
        val tabletAfterRemoval = assertNotNull(tabletRepo.sharesSummary(tabletRoom))
        assertTrue(tabletAfterRemoval.canAskToBeRepaired)
        assertFalse(tabletAfterRemoval.isPassiveDevice)

        // Production entry point: askToBeRepaired falls back from local takeover to ShareRepairManager.requestRepair!
        assertNull(tabletRepo.askToBeRepaired(tabletRoom))
        val liveRepair = assertNotNull(tablet.db.shareRepairDao().getSessionsForKey(group3.ceremonyId, tablet.owner).firstOrNull())
        val repairNodes = listOf(
            WireNode("tablet", tablet.db, tabletRoom, tablet.owner, tabletHostSeed),
            WireNode("bob", bobDb3, bobRoom3, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb3, carolRoom3, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        pumpMarmotCeremonies(repairNodes, group3.roomId)
        ShareRepairManager.approve(bobDb3, bobRoom3, liveRepair.id, bob.pubKey.toHexKey(), bob.privKey!!)
        ShareRepairManager.approve(carolDb3, carolRoom3, liveRepair.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(repairNodes, group3.roomId)

        assertEquals(ShareRepairStage.COMPLETE, tablet.db.shareRepairDao().getSessionById(liveRepair.id, tablet.owner)?.stage)
        val repairedShare = assertNotNull(ShareGenerations.active(tablet.db, tablet.db.dkgSessionDao().getSessionById(group3.ceremonyId, tablet.owner)!!).secretShare)
        assertEquals(group3.keyMaterial.publicShares[group3.idOf[0]], repairedShare.publicKey())
    }

    @Test
    fun `legacy v1 and v2 ceremony leadership blobs upgrade cleanly to valid v3 blobs`() = runBlocking<Unit> {
        val alice = KeyPair()
        val dev = LinkedDevice(alice, label = "Upgrading Device")
        val owner = dev.owner
        val anchorSlot = "a".repeat(64)
        val keyId = "b".repeat(64)

        // 1. Legacy v1 blob with anchorSlot (no anchorVersion/anchorSetBySlot) must decode and re-save as valid v3!
        val v1Bytes = TlsWriter().apply {
            putUint16(1)
            putOpaque2(anchorSlot.encodeToByteArray())
            putUint32(1L)
            putOpaque2(keyId.encodeToByteArray())
            putUint32(1L)
            putOpaque2(anchorSlot.encodeToByteArray())
        }.toByteArray()
        dev.db.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, "ceremony_leadership", v1Bytes))
        val loadedV1 = dev.stores.loadCeremonyLeadership()
        assertEquals(anchorSlot, loadedV1.anchorSlot)
        assertEquals(1L, loadedV1.anchorVersion)
        assertEquals(anchorSlot, loadedV1.anchorSetBySlot)
        assertEquals(setOf(anchorSlot), loadedV1.custodiansByKey[keyId])
        // Re-saving must produce a valid v3 blob that round-trips cleanly!
        dev.stores.saveCeremonyLeadership(loadedV1)
        val reloadedV3 = dev.stores.loadCeremonyLeadership()
        assertEquals(loadedV1, reloadedV3)

        // 2. Legacy v2 blob with unversioned holdings & reportedSeqs must drop stale holdings/seqs and clear fingerprint!
        val v2Bytes = TlsWriter().apply {
            putUint16(2)
            putOpaque2(anchorSlot.encodeToByteArray())
            putUint32(0L) // custodiansByKey
            putUint64(2L) // anchorVersion
            putOpaque2(anchorSlot.encodeToByteArray()) // anchorSetBySlot
            putUint64(5L) // localSeq
            putOpaque2("old-fingerprint".encodeToByteArray())
            putUint32(1L) // holdingSlotCount
            putOpaque2(anchorSlot.encodeToByteArray())
            putUint32(1L) // heldCount (no generation in v2)
            putOpaque2(keyId.encodeToByteArray())
            putUint32(1L) // seqSlotCount
            putOpaque2(anchorSlot.encodeToByteArray())
            putUint64(5L)
        }.toByteArray()
        dev.db.marmotDeviceGroupBlobDao().upsert(MarmotDeviceGroupBlob(owner, "ceremony_leadership", v2Bytes))
        val loadedV2 = dev.stores.loadCeremonyLeadership()
        assertEquals(anchorSlot, loadedV2.anchorSlot)
        assertEquals(2L, loadedV2.anchorVersion)
        assertEquals(5L, loadedV2.localSeq)
        assertTrue(loadedV2.reportedHoldingsBySlot.isEmpty(), "v2 unversioned holdings must not be fabricated as gen 0")
        assertTrue(loadedV2.reportedSeqBySlot.isEmpty(), "v2 seqs must be cleared so fresh v3 custody sync runs")
        assertNull(loadedV2.lastPublishedFingerprint)
    }

    @Test
    fun `mid-DKG leadership shift never faults on foreign sibling rows and passive DKG resumes on restart`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Initial Leader")
        val dev2 = LinkedDevice(alice, label = "Passive Sibling", hostKeySeed = ByteArray(32) { (0x71 + it).toByte() })
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val (leader, passive) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        val members = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey())
        val roomId = ChatRoom.deriveChatRoomId(members.toSet())
        val bobDb = newDb()
        val leaderRoom = seedNip17Room(leader.db, roomId, leader.owner, members)
        val passiveRoom = seedNip17Room(passive.db, roomId, passive.owner, members)
        val bobRoom = seedNip17Room(bobDb, roomId, bob.pubKey.toHexKey(), members)

        val dkgSession = ChillDkgRitualManager.proposeRitual(bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!, threshold = 2)
        val nodes = listOf(
            WireNode("leader", leader.db, leaderRoom, leader.owner, leader.hostKeySeed),
            WireNode("passive", passive.db, passiveRoom, passive.owner, passive.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
        )
        pumpDkgNip17(nodes, roomId)

        // Shift anchor BEFORE leader emits HOST_KEY/ROUND_1 (promotion-before-delivery regression — pr-kimi #1):
        // Because PROPOSAL pinned `leader.slot()` in `pinnedDkgLeaderBySession`, `passive` MUST stay Passive for
        // this in-flight session even with zero contributions delivered yet (while brand-new DKG sessions use `passive`)!
        passive.router.setCeremonyAnchorSlot(passive.slot())
        pumpDeviceGroup(leader, passive)
        assertFalse(
            DeviceCeremonyLeadership.resolveForDkg(passive.db, passive.owner, dkgSession.id).isLeader,
            "In-flight pinned DKG session must keep passive sibling passive even if anchor shifts before HOST_KEY delivery",
        )
        assertTrue(
            DeviceCeremonyLeadership.resolveForDkg(passive.db, passive.owner, "f".repeat(64)).isLeader,
            "New unpinned DKG sessions must honor the updated anchor",
        )
        assertNull(ChillDkgRitualManager.pendingApproval(passive.db, passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner)!!))
        ChillDkgRitualManager.approve(passive.db, passiveRoom, dkgSession.id, passive.owner, DkgApprovalStep.HOST_KEY, passive.hostKeySeed)
        assertTrue(
            passive.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(roomId, DkgRitualEvents.ALL.toList())
                .filter { it.publicKey.equals(passive.owner, ignoreCase = true) }
                .isEmpty(),
            "Promoted sibling must emit zero DKG payloads for an already-pinned in-flight session",
        )

        // Leader approves and drives HOST_KEY + ROUND_1; deliver up to COORDINATOR_ROUND_1 ONLY (hold CERTIFICATE back).
        ChillDkgRitualManager.approve(leader.db, leaderRoom, dkgSession.id, leader.owner, DkgApprovalStep.HOST_KEY, leader.hostKeySeed)
        fun pumpExceptCertificate() = runBlocking {
            var moved = true
            while (moved) {
                moved = false
                for (sender in nodes) {
                    val payloads = sender.db.giftWrapPayloadDao()
                        .getByChatRoomAndKinds(roomId, DkgRitualEvents.ALL.toList())
                        .filter { it.kind != DkgRitualEvents.CERTIFICATE }
                    for (p in payloads) {
                        val ev = Event(p.id, p.publicKey, p.createdAt.epochSeconds, p.kind, p.tags, p.content, "")
                        for (recipient in nodes) {
                            if (recipient === sender) continue
                            if (!recipient.received.add(p.id)) continue
                            recipient.db.giftWrapPayloadDao().upsert(p.copy(chatRoomId = roomId))
                            ChillDkgRitualManager.processRitualPayload(recipient.db, recipient.room, ev, recipient.publicKey, recipient.hostKeySeed)
                            moved = true
                        }
                    }
                }
            }
        }
        pumpExceptCertificate()
        val passiveMid = assertNotNull(passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner))
        assertNull(passiveMid.hostKeyApprovedAt)
        assertNotNull(passive.db.dkgSessionDao().getMessage(dkgSession.id, passive.owner, DkgRitualEvents.ROUND_1, alice.pubKey.toHexKey()))

        // Now demote `leader` mid-ceremony after ROUND_2 via corrupt leadership blob (`ROSTER_UNAVAILABLE`) AND
        // verify `isOwnInFlightContribution` still lets `leader` finish `participantFinalize` with its real `secretShare`!
        leader.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(leader.owner, "ceremony_leadership", byteArrayOf(0x00, 0x99.toByte())),
        )
        assertFalse(DeviceCeremonyLeadership.resolveForDkg(leader.db, leader.owner, dkgSession.id).isLeader)
        val passiveFailures = passive.db.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.FAILURE))
        assertTrue(passiveFailures.isEmpty(), "Mid-DKG leadership shift must never broadcast FAILURE against foreign sibling rows")

        // Finish the ceremony on demoted/fail-closed leader + bob: leader MUST persist its real `secretShare != null`!
        val activeNodes = listOf(nodes[0], nodes[2])
        ChillDkgRitualManager.resumeRunning(leader.db, leader.owner, leader.hostKeySeed)
        pumpDkgNip17(activeNodes, roomId)
        val leaderDone = assertNotNull(leader.db.dkgSessionDao().getSessionById(dkgSession.id, leader.owner))
        assertEquals(DkgRitualStage.COMPLETE, leaderDone.stage)
        assertNotNull(leaderDone.secretShare, "Demoted contributing device must persist its real FROST secret share")

        // Write CERTIFICATE directly into passive's session row (simulating crash before observePassiveProgress)
        // and verify `resumeRunning` finishes the unapproved passive DKG session with secretShare = null!
        val certPayload = assertNotNull(
            bobDb.giftWrapPayloadDao()
                .getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.CERTIFICATE))
                .firstOrNull(),
        )
        val passiveBeforeResume = assertNotNull(passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner))
        passive.db.dkgSessionDao().upsert(passiveBeforeResume.copy(certificate = certPayload.content))
        assertNull(passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner)?.hostKeyApprovedAt)
        assertTrue(passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner)?.stage != DkgRitualStage.COMPLETE)

        val resumed = ChillDkgRitualManager.resumeRunning(passive.db, passive.owner, passive.hostKeySeed)
        assertTrue(resumed >= 1)
        val passiveDone = assertNotNull(passive.db.dkgSessionDao().getSessionById(dkgSession.id, passive.owner))
        assertEquals(DkgRitualStage.COMPLETE, passiveDone.stage)
        assertEquals(leaderDone.thresholdPublicKey, passiveDone.thresholdPublicKey)
        assertNull(passiveDone.secretShare)
    }

    @Test
    fun `attestation retraction after out-of-band share acquisition never elects two leaders before pumpDeviceGroup`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Phone")
        val dev2 = LinkedDevice(alice, label = "Desktop")
        pairDevices(dev1, dev2)
        val (smallNonHolder, largeHolder) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        seedGovernedKeyRoom(smallNonHolder.db, group, 0, holdsSecretShare = false)
        seedGovernedKeyRoom(largeHolder.db, group, 0, holdsSecretShare = true)

        // Sync custody: smallNonHolder attests nonHolderGenerations[K] = 0 -> largeHolder leads!
        largeHolder.router.syncCeremonyLeadership()
        smallNonHolder.router.syncCeremonyLeadership()
        pumpDeviceGroup(smallNonHolder, largeHolder)

        val largeKey = largeHolder.db.dkgSessionDao().getSessionById(group.ceremonyId, largeHolder.owner)!!
        assertTrue(DeviceCeremonyLeadership.resolveForShareRefresh(largeHolder.db, largeHolder.owner, largeKey).isLeader)

        // Now smallNonHolder acquires the gen-0 share out-of-band (e.g. backup restore / repair / test)
        // AND even runs local syncCeremonyLeadership(flushOutbox = false) BEFORE pumpDeviceGroup delivers retraction!
        val smallRow = smallNonHolder.db.dkgSessionDao().getSessionById(group.ceremonyId, smallNonHolder.owner)!!
        smallNonHolder.db.dkgSessionDao().upsert(
            smallRow.copy(secretShare = group.keyMaterial.secretShares[group.idOf[0]].value.toHex()),
        )
        val smallKeyAcquired = smallNonHolder.db.dkgSessionDao().getSessionById(group.ceremonyId, smallNonHolder.owner)!!

        // BEFORE local sync and AFTER local sync (before pumpDeviceGroup): ONLY largeHolder leads — ZERO split-brain!
        val smallBeforeSync = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallNonHolder.db, smallNonHolder.owner, smallKeyAcquired),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, smallBeforeSync.reason)
        assertEquals(largeHolder.slot(), smallBeforeSync.leaderSlot)
        assertTrue(DeviceCeremonyLeadership.resolveForShareRefresh(largeHolder.db, largeHolder.owner, largeKey).isLeader)

        assertTrue(smallNonHolder.router.syncCeremonyLeadership(flushOutbox = false))
        val smallAfterLocalSync = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallNonHolder.db, smallNonHolder.owner, smallKeyAcquired),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, smallAfterLocalSync.reason)
        assertEquals(largeHolder.slot(), smallAfterLocalSync.leaderSlot)
        assertTrue(DeviceCeremonyLeadership.resolveForShareRefresh(largeHolder.db, largeHolder.owner, largeKey).isLeader)

        // Regression (pr-glm Round-6 P1): ACTUALLY pump the held retraction to largeHolder!
        // Because `yieldedGenerations` is replicated monotonically, largeHolder (unyielded) STILL
        // sees smallNonHolder as yielded and stays Leader while smallNonHolder stays Passive
        // delegated to largeHolder — ZERO mutual delegation, EXACTLY ONE Leader!
        pumpDeviceGroup(smallNonHolder, largeHolder)
        val largeAfterRetraction = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForShareRefresh(largeHolder.db, largeHolder.owner, largeKey),
        )
        assertEquals(largeHolder.slot(), largeAfterRetraction.leaderSlot)
        val smallAfterRetraction = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallNonHolder.db, smallNonHolder.owner, smallKeyAcquired),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, smallAfterRetraction.reason)
        assertEquals(largeHolder.slot(), smallAfterRetraction.leaderSlot)

        // Once largeHolder is removed from the Device Roster, smallNonHolder immediately becomes sole Leader!
        assertTrue(smallNonHolder.router.removeDevice(largeHolder.slot()))
        val smallAfterRemoval = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForShareRefresh(smallNonHolder.db, smallNonHolder.owner, smallKeyAcquired),
        )
        assertEquals(smallNonHolder.slot(), smallAfterRemoval.leaderSlot)

        // Regression (pr-glm Round-5 P1 + pr-gpt Round-6 P1-1):
        // (1) Pure resolver: two yielded siblings H & W both holding shares with mutual cached
        //     confirmedNonHolders BEFORE causal ack (`localHeldRetractionAckedByAll = false`) MUST
        //     NOT elect two Leaders (both fail safe to CUSTODY_SYNC_PENDING).
        // (2) Pure resolver: once causally acked (`localHeldRetractionAckedByAll = true`), a sole
        //     recovered inactive holder beats an active lower-slot anchor confirmed non-holder.
        val lowerNonHolderSlot = "0".repeat(64)
        val recoveredHolderSlot = "f".repeat(64)
        val rosterWithHigherRankedNonHolder = listOf(
            RosterDevice(slot = lowerNonHolderSlot, label = "New Low-Slot Phone", isActive = true, isEligible = true),
            RosterDevice(slot = recoveredHolderSlot, label = "Recovered Inactive Laptop", isActive = false, isEligible = true),
        )
        for (kind in listOf(CeremonyKind.SHARE_REFRESH, CeremonyKind.SHARE_REPAIR_HELP)) {
            // Unacked mutual out-of-band acquisition: NEITHER leads!
            val hUnacked = assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(lowerNonHolderSlot, rosterWithHigherRankedNonHolder),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = true,
                        confirmedNonHolders = setOf(recoveredHolderSlot),
                        localYieldedNonHolder = true,
                        localHeldRetractionAckedByAll = false,
                    ),
                ),
            )
            assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, hUnacked.reason)
            val wUnacked = assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(recoveredHolderSlot, rosterWithHigherRankedNonHolder),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = true,
                        confirmedNonHolders = setOf(lowerNonHolderSlot),
                        localYieldedNonHolder = true,
                        localHeldRetractionAckedByAll = false,
                    ),
                ),
            )
            assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, wUnacked.reason)

            // Causally acked sole recovered holder vs active lower-slot anchor non-holder: sole holder leads!
            val holderLeads = assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(recoveredHolderSlot, rosterWithHigherRankedNonHolder),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = true,
                        anchorSlot = lowerNonHolderSlot,
                        confirmedNonHolders = setOf(lowerNonHolderSlot),
                        localYieldedNonHolder = true,
                        localHeldRetractionAckedByAll = true,
                    ),
                ),
            )
            assertEquals(recoveredHolderSlot, holderLeads.leaderSlot)
            val nonHolderPassive = assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(lowerNonHolderSlot, rosterWithHigherRankedNonHolder),
                    CeremonyContext(
                        kind = kind,
                        dkgSessionId = group.ceremonyId,
                        localHoldsShare = false,
                        anchorSlot = lowerNonHolderSlot,
                        confirmedHolders = setOf(recoveredHolderSlot),
                        confirmedNonHolders = setOf(lowerNonHolderSlot),
                    ),
                ),
            )
            assertEquals(CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE, nonHolderPassive.reason)
            assertEquals(recoveredHolderSlot, nonHolderPassive.leaderSlot)
        }
    }

    @Test
    fun `two yielded siblings acquiring out-of-band never split-brain before ack and converge to exactly one leader after sync`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)

        val (small, large) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1
        val k1 = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "ce0e0101".padEnd(64, '0'))
        val k2 = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "ce0e0102".padEnd(64, '0'))
        // Both siblings start public-only for K1 and K2 -> both publish non-holder attestations & yield!
        seedGovernedKeyRoom(small.db, k1, 0, holdsSecretShare = false)
        seedGovernedKeyRoom(large.db, k1, 0, holdsSecretShare = false)
        seedGovernedKeyRoom(small.db, k2, 0, holdsSecretShare = false)
        seedGovernedKeyRoom(large.db, k2, 0, holdsSecretShare = false)
        small.router.syncCeremonyLeadership()
        large.router.syncCeremonyLeadership()
        pumpDeviceGroup(small, large)

        assertTrue(small.stores.loadCeremonyLeadership().hasSelfYielded(k1.ceremonyId, 0))
        assertTrue(large.stores.loadCeremonyLeadership().hasSelfYielded(k1.ceremonyId, 0))

        // Scenario A (pr-gpt Round-6 P1-1): BOTH yielded siblings acquire K1 out-of-band BEFORE cross-delivery!
        val shareHex1 = k1.keyMaterial.secretShares[k1.idOf[0]].value.toHex()
        small.db.dkgSessionDao().upsert(small.db.dkgSessionDao().getSessionById(k1.ceremonyId, small.owner)!!.copy(secretShare = shareHex1))
        large.db.dkgSessionDao().upsert(large.db.dkgSessionDao().getSessionById(k1.ceremonyId, large.owner)!!.copy(secretShare = shareHex1))
        small.router.syncCeremonyLeadership(flushOutbox = false)
        large.router.syncCeremonyLeadership(flushOutbox = false)

        val smallK1 = small.db.dkgSessionDao().getSessionById(k1.ceremonyId, small.owner)!!
        val largeK1 = large.db.dkgSessionDao().getSessionById(k1.ceremonyId, large.owner)!!
        val smallBeforeK1 = DeviceCeremonyLeadership.resolveForShareRefresh(small.db, small.owner, smallK1)
        val largeBeforeK1 = DeviceCeremonyLeadership.resolveForShareRefresh(large.db, large.owner, largeK1)
        assertFalse(smallBeforeK1.isLeader, "yielded sibling must not lead before causal ack")
        assertFalse(largeBeforeK1.isLeader, "yielded sibling must not lead before causal ack")

        // After pumpDeviceGroup, causal stateSeq acks converge and EXACTLY ONE sibling (small) leads!
        pumpDeviceGroup(small, large)
        val smallAfterK1 = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForShareRefresh(small.db, small.owner, smallK1),
        )
        assertEquals(small.slot(), smallAfterK1.leaderSlot)
        val largeAfterK1 = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(large.db, large.owner, largeK1),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, largeAfterK1.reason)
        assertEquals(small.slot(), largeAfterK1.leaderSlot)

        // Scenario B (pr-kimi Round-7 #3): Sole larger-slot yielded device recovers K2 at rank 1
        // while smaller-slot stays non-holder (committing to monotonic yield rank 2 > 1 when it
        // acks large). When small LATER acquires K2 out-of-band, even after small's held update
        // is delivered ONE-WAY to large (with NO ack returning to small, or if small goes offline),
        // large (rank 1) NEVER steps down — ZERO zero-leader window, ZERO split-brain!
        val shareHex2 = k2.keyMaterial.secretShares[k2.idOf[0]].value.toHex()
        large.db.dkgSessionDao().upsert(large.db.dkgSessionDao().getSessionById(k2.ceremonyId, large.owner)!!.copy(secretShare = shareHex2))
        large.router.syncCeremonyLeadership()
        pumpDeviceGroup(small, large)

        val largeK2 = large.db.dkgSessionDao().getSessionById(k2.ceremonyId, large.owner)!!
        val smallK2 = small.db.dkgSessionDao().getSessionById(k2.ceremonyId, small.owner)!!
        assertEquals(1, large.stores.loadCeremonyLeadership().selfYieldRank(k2.ceremonyId, 0))
        assertEquals(2, small.stores.loadCeremonyLeadership().selfYieldRank(k2.ceremonyId, 0))
        assertEquals(
            large.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolveForShareRefresh(large.db, large.owner, largeK2),
            ).leaderSlot,
        )
        assertEquals(
            CeremonyLeadership.Passive.Reason.NO_LOCAL_SHARE,
            assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolveForShareRefresh(small.db, small.owner, smallK2),
            ).reason,
        )

        // Small acquires K2 out-of-band and delivers its held retraction ONE-WAY to large (before
        // any reply returns to small): large (rank 1) stays Leader and small (rank 2) stays
        // Passive(DELEGATED_TO_LEADER, large) — ZERO zero-leader window!
        val smallAckCursor = small.acked.size
        small.db.dkgSessionDao().upsert(smallK2.copy(secretShare = shareHex2))
        assertTrue(small.router.syncCeremonyLeadership())
        val smallK2Acquired = small.db.dkgSessionDao().getSessionById(k2.ceremonyId, small.owner)!!
        val oneWayEvents = small.acked.drop(smallAckCursor).filterIsInstance<GroupEvent>()
        assertTrue(oneWayEvents.isNotEmpty())
        oneWayEvents.forEach { ev -> large.router.onGroupEvent(ev) }

        assertEquals(
            large.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolveForShareRefresh(large.db, large.owner, largeK2),
            ).leaderSlot,
            "acked incumbent (rank 1) must keep leading after one-way delivery from rank-2 sibling",
        )
        val smallAfterOneWay = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(small.db, small.owner, smallK2Acquired),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, smallAfterOneWay.reason)
        assertEquals(large.slot(), smallAfterOneWay.leaderSlot)

        // After full pumpDeviceGroup, large (rank 1) still leads cleanly with zero mutual delegation.
        pumpDeviceGroup(small, large)
        assertEquals(
            large.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolveForShareRefresh(large.db, large.owner, largeK2),
            ).leaderSlot,
        )
        assertEquals(
            large.slot(),
            assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolveForShareRefresh(small.db, small.owner, smallK2Acquired),
            ).leaderSlot,
        )

        // Once incumbent large is removed from the roster, small (rank 2) immediately becomes sole Leader!
        assertTrue(small.router.removeDevice(large.slot()))
        assertEquals(
            small.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolveForShareRefresh(small.db, small.owner, smallK2Acquired),
            ).leaderSlot,
        )
    }

    @Test
    fun `replicated DKG leader pin converges via CRDT even when sibling promotes anchor before receiving PROPOSAL`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        val (firstLeader, latePromoted) = if (dev1.slot() < dev2.slot()) dev1 to dev2 else dev2 to dev1
        val bobDb = newDb()
        val roomId = "nip17-dkg-pin-crdt-room"
        val members = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey())
        val leaderRoom = seedNip17Room(firstLeader.db, roomId, firstLeader.owner, members)
        val lateRoom = seedNip17Room(latePromoted.db, roomId, latePromoted.owner, members)
        val bobRoom = seedNip17Room(bobDb, roomId, bob.pubKey.toHexKey(), members)

        // Bob proposes session S while anchorVersion = 0 (firstLeader is the default leader).
        val bobProposed = ChillDkgRitualManager.proposeRitual(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            threshold = 2,
            subject = "Pin CRDT Group",
        )
        val proposalRow = bobDb.giftWrapPayloadDao()
            .getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.PROPOSAL))
            .single()
        val proposalEvent = Event(
            id = proposalRow.id,
            pubKey = proposalRow.publicKey,
            createdAt = proposalRow.createdAt.epochSeconds,
            kind = proposalRow.kind,
            tags = proposalRow.tags,
            content = proposalRow.content,
            sig = "",
        )

        // 1. PROPOSAL reaches firstLeader FIRST (at anchorVersion = 0) -> pins S -> (firstLeader, 0).
        ChillDkgRitualManager.processRitualPayload(
            database = firstLeader.db,
            localChatRoom = leaderRoom,
            innerEvent = proposalEvent,
            userPublicKey = firstLeader.owner,
            nostrPrivateKey = firstLeader.hostKeySeed,
        )
        assertEquals(
            PinnedDkgLeader(firstLeader.slot(), 0L),
            firstLeader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[bobProposed.id],
        )

        // 2. BEFORE latePromoted receives PROPOSAL (and before firstLeader's pin or HOST_KEY arrives),
        //    latePromoted promotes itself as anchor (anchorVersion = 1, unacked!) and THEN receives PROPOSAL!
        latePromoted.router.setCeremonyAnchorSlot(latePromoted.slot())
        ChillDkgRitualManager.processRitualPayload(
            database = latePromoted.db,
            localChatRoom = lateRoom,
            innerEvent = proposalEvent,
            userPublicKey = latePromoted.owner,
            nostrPrivateKey = latePromoted.hostKeySeed,
        )
        // Regression (pr-kimi Round-7 #1): BEFORE custody delivery, latePromoted's self-authored
        // anchor promotion is unacknowledged -> latePromoted resolves Passive(CUSTODY_SYNC_PENDING),
        // writes NO conflicting pin, and EVEN IF BOTH siblings call approve() before custody
        // delivery, ONLY firstLeader emits HOST_KEY while latePromoted emits ZERO wire messages!
        val lateBeforeAck = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(latePromoted.db, latePromoted.owner, bobProposed.id),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, lateBeforeAck.reason)
        assertNull(latePromoted.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[bobProposed.id])

        ChillDkgRitualManager.approve(
            database = firstLeader.db,
            localChatRoom = leaderRoom,
            sessionId = bobProposed.id,
            userPublicKey = firstLeader.owner,
            step = DkgApprovalStep.HOST_KEY,
            nostrPrivateKey = firstLeader.hostKeySeed,
        )
        ChillDkgRitualManager.approve(
            database = latePromoted.db,
            localChatRoom = lateRoom,
            sessionId = bobProposed.id,
            userPublicKey = latePromoted.owner,
            step = DkgApprovalStep.HOST_KEY,
            nostrPrivateKey = latePromoted.hostKeySeed,
        )
        assertEquals(
            1,
            firstLeader.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.HOST_KEY))
                .count { it.publicKey.equals(firstLeader.owner, ignoreCase = true) },
            "firstLeader must emit its HOST_KEY",
        )
        assertEquals(
            0,
            latePromoted.db.giftWrapPayloadDao()
                .getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.HOST_KEY, DkgRitualEvents.ROUND_1))
                .count { it.publicKey.equals(latePromoted.owner, ignoreCase = true) },
            "unacked self-promoted sibling must emit zero HOST_KEY/ROUND_1 before custody ack",
        )

        // 3. Device Group sync runs: firstLeader's pin (firstLeader, 0) + ack for latePromoted's
        //    anchor promotion (v=1) converge on BOTH siblings — bobProposed.id stays pinned to
        //    firstLeader, while brand-new unpinned sessions now elect latePromoted on BOTH!
        firstLeader.router.syncCeremonyLeadership()
        latePromoted.router.syncCeremonyLeadership()
        pumpDeviceGroup(firstLeader, latePromoted)

        assertEquals(
            PinnedDkgLeader(firstLeader.slot(), 0L),
            firstLeader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[bobProposed.id],
        )
        assertEquals(
            PinnedDkgLeader(firstLeader.slot(), 0L),
            latePromoted.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[bobProposed.id],
        )
        assertEquals(
            firstLeader.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolveForDkg(firstLeader.db, firstLeader.owner, bobProposed.id),
            ).leaderSlot,
        )
        val lateForPinnedSession = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(latePromoted.db, latePromoted.owner, bobProposed.id),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, lateForPinnedSession.reason)
        assertEquals(firstLeader.slot(), lateForPinnedSession.leaderSlot)

        // Brand-new unpinned session uses the LWW anchor (latePromoted) on BOTH devices!
        val brandNewSession = "b".repeat(64)
        assertEquals(
            latePromoted.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolveForDkg(latePromoted.db, latePromoted.owner, brandNewSession),
            ).leaderSlot,
        )
        assertEquals(
            latePromoted.slot(),
            assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolveForDkg(firstLeader.db, firstLeader.owner, brandNewSession),
            ).leaderSlot,
        )

        // Regression (pr-kimi Round-6 P1 #3): Pinned DKG leader survives ACTIVE -> INACTIVE and
        // roster departure/unlink without electing a conflicting replacement sibling!
        val inactivePinnedRoster = listOf(
            RosterDevice(slot = firstLeader.slot(), label = "Laptop", isActive = false, isEligible = true),
            RosterDevice(slot = latePromoted.slot(), label = "Phone", isActive = true, isEligible = true),
        )
        assertEquals(
            firstLeader.slot(),
            assertIs<CeremonyLeadership.Leader>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(firstLeader.slot(), inactivePinnedRoster),
                    CeremonyContext(
                        kind = CeremonyKind.CHILL_DKG,
                        dkgSessionId = bobProposed.id,
                        anchorSlot = latePromoted.slot(),
                        pinnedSlot = firstLeader.slot(),
                    ),
                ),
            ).leaderSlot,
        )
        assertEquals(
            firstLeader.slot(),
            assertIs<CeremonyLeadership.Passive>(
                DeviceCeremonyLeadership.resolve(
                    AccountDeviceContext.LinkedGroup(latePromoted.slot(), inactivePinnedRoster),
                    CeremonyContext(
                        kind = CeremonyKind.CHILL_DKG,
                        dkgSessionId = bobProposed.id,
                        anchorSlot = latePromoted.slot(),
                        pinnedSlot = firstLeader.slot(),
                    ),
                ),
            ).leaderSlot,
        )
        // Even after firstLeader is removed from the Device Roster, latePromoted MUST keep
        // bobProposed.id pinned to firstLeader (never emitting conflicting HOST_KEY/ROUND_1 for
        // the old session), YET as the surviving roster leader it CAN abandon the orphaned session
        // and immediately open a fresh ceremony in the room (pr-gpt Round-7 P1 + pr-kimi Round-6 #3)!
        assertFalse(
            DeviceCeremonyLeadership.canAbandonDkg(latePromoted.db, latePromoted.owner, bobProposed.id),
            "passive sibling must not abandon while pinned leader is still eligible",
        )
        assertTrue(latePromoted.router.removeDevice(firstLeader.slot()))
        assertEquals(
            PinnedDkgLeader(firstLeader.slot(), 0L),
            latePromoted.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[bobProposed.id],
        )
        val lateAfterUnlink = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(latePromoted.db, latePromoted.owner, bobProposed.id),
        )
        assertEquals(firstLeader.slot(), lateAfterUnlink.leaderSlot)
        assertTrue(
            DeviceCeremonyLeadership.canAbandonDkg(latePromoted.db, latePromoted.owner, bobProposed.id),
            "surviving roster leader must be authorized to abandon an orphaned ceremony after pinned leader unlink",
        )
        assertTrue(
            ChillDkgRitualManager.abandon(latePromoted.db, lateRoom, bobProposed.id, latePromoted.owner),
            "abandon must mark orphaned session FAILED and broadcast FAILURE",
        )
        assertEquals(
            DkgRitualStage.FAILED,
            latePromoted.db.dkgSessionDao().getSessionById(bobProposed.id, latePromoted.owner)?.stage,
        )
        // Room is immediately unblocked for a fresh DKG ceremony proposed by surviving leader latePromoted!
        val replacement = ChillDkgRitualManager.proposeRitual(
            database = latePromoted.db,
            localChatRoom = lateRoom,
            userPublicKey = latePromoted.owner,
            nostrPrivateKey = latePromoted.hostKeySeed,
            threshold = 2,
            subject = "Pin CRDT Group",
        )
        assertTrue(bobProposed.id != replacement.id)
        assertEquals(
            PinnedDkgLeader(latePromoted.slot(), 1L),
            latePromoted.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[replacement.id],
        )
    }

    @Test
    fun `final ceremony config write failure burns localSeq and concurrent pin commit is never overwritten by router save`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        val group1 = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "ce0e0011".padEnd(64, '0'))
        seedGovernedKeyRoom(dev1.db, group1, 0, holdsSecretShare = true)

        val configBefore = dev1.stores.loadCeremonyLeadership()
        val seqBefore = configBefore.localSeq
        val stateSeqBefore = configBefore.localStateSeq
        // Inject failure right after persistPendingOutboundAppEventsLocked(), BEFORE the final config save!
        var failOnce = true
        dev1.router.beforeFinalCeremonyLeadershipSaveForTest = {
            if (failOnce) {
                failOnce = false
                throw IllegalStateException("injected final ceremony_leadership save failure")
            }
        }
        assertFailsWith<IllegalStateException> {
            dev1.router.syncCeremonyLeadership(flushOutbox = false)
        }
        val burnedConfig = dev1.stores.loadCeremonyLeadership()
        val burnedSeq = burnedConfig.localSeq
        val burnedStateSeq = burnedConfig.localStateSeq
        assertEquals(seqBefore + 1L, burnedSeq, "localSeq N must be durably burned BEFORE queueing outbound event")
        assertEquals(stateSeqBefore + 1L, burnedStateSeq, "localStateSeq must be durably burned BEFORE queueing outbound event")
        assertEquals(
            configBefore.lastPublishedFingerprint,
            burnedConfig.lastPublishedFingerprint,
            "lastPublishedFingerprint must not advance on failed final save",
        )

        // Regression (pr-kimi Round-6 P1 #4): commit a concurrent DKG pin right before the router's
        // final save — atomic updateCeremonyLeadership MUST preserve the pin and leave the
        // fingerprint dirty so the subsequent sync replicates it to dev2!
        val concurrentSessionId = "d".repeat(64)
        var injectPinOnce = true
        dev1.router.beforeFinalCeremonyLeadershipSaveForTest = {
            if (injectPinOnce) {
                injectPinOnce = false
                dev1.stores.pinDkgSessionLeader(concurrentSessionId, PinnedDkgLeader(dev1.slot(), 0L))
            }
        }

        // Holdings change (new key K2) before the previously queued seq N is flushed, and dev1
        // retries syncCeremonyLeadership(): retry advances to seq N+1 without sibling stale-drop,
        // preserves the concurrently committed pin, and replicates it on the follow-up sync!
        val group2 = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "ce0e0022".padEnd(64, '0'))
        seedGovernedKeyRoom(dev1.db, group2, 0, holdsSecretShare = true)
        assertTrue(dev1.router.syncCeremonyLeadership())
        assertEquals(
            PinnedDkgLeader(dev1.slot(), 0L),
            dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[concurrentSessionId],
            "atomic updateCeremonyLeadership must never clobber a concurrently committed DKG pin",
        )
        // Because the pin raced in mid-save, lastPublishedFingerprint stayed dirty -> follow-up sync publishes it!
        assertTrue(dev1.router.syncCeremonyLeadership())
        pumpDeviceGroup(dev1, dev2)

        assertTrue(dev1.stores.loadCeremonyLeadership().localStateSeq >= burnedStateSeq + 1L)
        assertEquals(
            dev1.stores.loadCeremonyLeadership().localStateSeq,
            dev2.stores.loadCeremonyLeadership().reportedStateSeqBySlot[dev1.slot()],
        )
        assertTrue(dev1.stores.loadCeremonyLeadership().localSeq >= burnedSeq + 1L)
        assertEquals(
            dev1.stores.loadCeremonyLeadership().localSeq,
            dev2.stores.loadCeremonyLeadership().reportedSeqBySlot[dev1.slot()],
        )
        assertEquals(setOf(dev1.slot()), dev2.stores.loadCeremonyLeadership().confirmedHolders(group1.ceremonyId, requiredGeneration = 0))
        assertEquals(setOf(dev1.slot()), dev2.stores.loadCeremonyLeadership().confirmedHolders(group2.ceremonyId, requiredGeneration = 0))
        assertEquals(
            PinnedDkgLeader(dev1.slot(), 0L),
            dev2.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[concurrentSessionId],
        )
    }

    @Test
    fun `proposeRitual pin write failure stays fail-closed across resumeRunning until pin persists`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val roomId = "nip17-pin-fail-restart-room"
        val members = listOf(alice.pubKey.toHexKey(), bob.pubKey.toHexKey())
        val leaderRoom = seedNip17Room(leader.db, roomId, leader.owner, members)

        // Inject persistent failure during pinDkgSessionLeader so proposeRitual fails closed before HOST_KEY!
        var failPinWrites = true
        leader.stores.beforePinDkgSessionSaveForTest = {
            if (failPinWrites) throw IllegalStateException("injected pin persistence failure")
        }
        assertFailsWith<IllegalStateException> {
            ChillDkgRitualManager.proposeRitual(
                database = leader.db,
                localChatRoom = leaderRoom,
                userPublicKey = leader.owner,
                nostrPrivateKey = leader.hostKeySeed,
                threshold = 2,
                subject = "Fail-Closed Pin Group",
            )
        }
        val persistedSession = leader.db.dkgSessionDao().getOwnSessionsForChatRoom(roomId, leader.owner).single()
        assertNull(leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[persistedSession.id])
        assertEquals(
            0,
            leader.db.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.HOST_KEY)).size,
            "failed pin write must prevent HOST_KEY publication in proposeRitual",
        )

        // Regression (pr-kimi Round-7 #2): simulating restart -> resumeRunning while pin write
        // STILL fails MUST stay fail-closed and MUST NOT publish HOST_KEY unpinned!
        ChillDkgRitualManager.resumeRunning(leader.db, leader.owner, leader.hostKeySeed)
        assertNull(leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[persistedSession.id])
        assertEquals(
            0,
            leader.db.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.HOST_KEY)).size,
            "resumeRunning must stay fail-closed when pin write still fails",
        )

        // Once pin persistence recovers, resumeRunning persists the pin AND publishes HOST_KEY cleanly!
        failPinWrites = false
        ChillDkgRitualManager.resumeRunning(leader.db, leader.owner, leader.hostKeySeed)
        assertEquals(
            PinnedDkgLeader(leader.slot(), 0L),
            leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[persistedSession.id],
        )
        assertEquals(
            1,
            leader.db.giftWrapPayloadDao().getByChatRoomAndKinds(roomId, listOf(DkgRitualEvents.HOST_KEY)).size,
        )
    }

    @Test
    fun `512 existing pins plus one new pin evicts terminal pins without breaking custody replication and fails closed when 512 active`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        // 1. Seed 512 existing pins (pointing to absent/terminal sessions) + a real key holding K1.
        val group1 = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "ce0e5120".padEnd(64, '0'))
        seedGovernedKeyRoom(dev1.db, group1, 0, holdsSecretShare = true)
        val initialPins = linkedMapOf<HexKey, PinnedDkgLeader>()
        repeat(CeremonyCustodyPayloadV1.MAX_HELD_KEYS) { idx ->
            val id = idx.toString(16).padStart(64, '0')
            initialPins[id] = PinnedDkgLeader(dev1.slot(), 0L)
        }
        dev1.stores.updateCeremonyLeadership { it.copy(pinnedDkgLeaderBySession = initialPins) }
        assertEquals(512, dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession.size)

        // Adding a 513th pin MUST evict a terminal/missing pin so count stays <= 512 and custody
        // replication (holdings + 513th pin) encodes & decodes cleanly on sibling dev2!
        val pin513 = "f".repeat(64)
        assertTrue(dev1.stores.pinDkgSessionLeader(pin513, PinnedDkgLeader(dev1.slot(), 0L)))
        assertEquals(512, dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession.size)
        assertEquals(PinnedDkgLeader(dev1.slot(), 0L), dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[pin513])

        assertTrue(dev1.router.syncCeremonyLeadership())
        pumpDeviceGroup(dev1, dev2)
        assertEquals(
            setOf(dev1.slot()),
            dev2.stores.loadCeremonyLeadership().confirmedHolders(group1.ceremonyId, requiredGeneration = 0),
            "custody replication must never drop holdings when adding the 513th pin",
        )
        assertEquals(
            PinnedDkgLeader(dev1.slot(), 0L),
            dev2.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[pin513],
        )

        // 2. When all 512 pinned sessions are LIVE (nonterminal), pinning a 513th MUST fail closed
        //    instead of silently evicting a live session or exceeding the 512 wire decode cap!
        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val liveRoomId = "live-pin-capacity-room"
        seedNip17Room(leader.db, liveRoomId, leader.owner, listOf(leader.owner, bob.pubKey.toHexKey()))
        val livePins = linkedMapOf<HexKey, PinnedDkgLeader>()
        repeat(CeremonyCustodyPayloadV1.MAX_HELD_KEYS) { idx ->
            val id = "1" + idx.toString(16).padStart(63, '0')
            leader.db.dkgSessionDao().upsert(
                DkgSession(
                    id = id,
                    chatRoomId = liveRoomId,
                    coordinatorPublicKey = leader.owner,
                    userPublicKey = leader.owner,
                    threshold = 2,
                    participantCount = 2,
                    hostPublicKey = "2".repeat(66),
                    round1Random = "3".repeat(64),
                    round2AuxRandom = "4".repeat(64),
                    stage = DkgRitualStage.COLLECTING_HOST_KEYS,
                ),
            )
            livePins[id] = PinnedDkgLeader(leader.slot(), 0L)
        }
        leader.stores.updateCeremonyLeadership { it.copy(pinnedDkgLeaderBySession = livePins) }
        val overflowSession = "e".repeat(64)
        val overflowDecision = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.pinDkgLeaderIfUnset(leader.db, leader.owner, overflowSession),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.ROSTER_UNAVAILABLE, overflowDecision.reason)
        assertEquals(512, leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession.size)
        assertNull(leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[overflowSession])
    }

    @Test
    fun `own-slot pin does not bypass unacked self-authored anchor barrier until siblings acknowledge`() = runBlocking<Unit> {
        val alice = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        val dev3 = LinkedDevice(alice, label = "Tablet")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        pairDevices(dev1, dev3)
        pumpDeviceGroup(dev1, dev2, dev3)

        val sorted = listOf(dev1 to dev1.slot(), dev2 to dev2.slot(), dev3 to dev3.slot())
            .sortedBy { it.second }
            .map { it.first }
        val devA = sorted[0]
        val devB = sorted[1]
        val devC = sorted[2]
        val sessionId = "aa01".padEnd(64, '0')

        // devB self-promotes anchor (anchorVersion = 1) with unacked localAnchorPendingStateSeq.
        devB.router.setCeremonyAnchorSlot(devB.slot())
        assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(devB.db, devB.owner, sessionId),
        ).also { assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, it.reason) }

        // Deliver devB's custody update ONLY to devC (devA has NOT acked yet), let devC pin (devB, 1),
        // and deliver devC's transitive own-slot pin back to devB without devA ever acking!
        pumpDeviceGroup(devB, devC)
        val cDecision = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.pinDkgLeaderIfUnset(devC.db, devC.owner, sessionId),
        )
        assertEquals(devB.slot(), cDecision.leaderSlot)
        assertEquals(
            PinnedDkgLeader(devB.slot(), 1L),
            devC.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[sessionId],
        )
        devC.router.syncCeremonyLeadership()
        pumpDeviceGroup(devB, devC)

        // devB now holds a transitive own-slot pin (devB, 1), but devA still hasn't acked!
        // Own-slot pin MUST NOT bypass localAnchorPendingAck!
        assertEquals(
            PinnedDkgLeader(devB.slot(), 1L),
            devB.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[sessionId],
        )
        val blockedBeforeAck = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(devB.db, devB.owner, sessionId),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, blockedBeforeAck.reason)

        // Even a second self-authored anchor bump (anchorVersion = 2 > pin.anchorVersion = 1)
        // must remain blocked until devA causally acknowledges!
        devB.router.setCeremonyAnchorSlot(devB.slot())
        val blockedAfterSecondBump = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(devB.db, devB.owner, sessionId),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, blockedAfterSecondBump.reason)

        // Once all eligible siblings (including devA) receive and acknowledge devB's anchor update,
        // devB cleanly unblocks as Leader!
        pumpDeviceGroup(devA, devB, devC)
        val unblocked = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.resolveForDkg(devB.db, devB.owner, sessionId),
        )
        assertEquals(devB.slot(), unblocked.leaderSlot)
    }

    @Test
    fun `atomic pin creation derives leader slot and anchorVersion from one fresh snapshot under mutex`() = runBlocking<Unit> {
        val alice = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val lower = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val higher = if (dev1.slot() < dev2.slot()) dev2 else dev1

        // lower promotes higher to anchorVersion = 1 and replicates to higher.
        lower.router.setCeremonyAnchorSlot(higher.slot())
        pumpDeviceGroup(lower, higher)
        assertEquals(1L, higher.stores.loadCeremonyLeadership().anchorVersion)

        // Atomic pinDkgLeaderIfUnset on higher must stamp the exact anchorVersion (1L) matching the
        // anchor that elected higher — never stale 0L — so an earlier (lower, 0L) pin always wins CRDT merge!
        val sessionId = "bb02".padEnd(64, '0')
        val decision = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.pinDkgLeaderIfUnset(higher.db, higher.owner, sessionId),
        )
        assertEquals(higher.slot(), decision.leaderSlot)
        val writtenPin = assertNotNull(higher.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[sessionId])
        assertEquals(PinnedDkgLeader(higher.slot(), 1L), writtenPin)
        assertEquals(
            PinnedDkgLeader(lower.slot(), 0L),
            DeviceCeremonyLeadership.mergePinnedDkgLeader(PinnedDkgLeader(lower.slot(), 0L), writtenPin),
        )
    }

    @Test
    fun `remote custody merge at 512 capacity never evicts live pins and evicts only confirmed terminal pins`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        val roomId = "remote-merge-pin-cap-room"
        seedNip17Room(dev1.db, roomId, dev1.owner, listOf(dev1.owner, bob.pubKey.toHexKey()))
        val livePins = linkedMapOf<HexKey, PinnedDkgLeader>()
        val firstLiveId = "2" + 0.toString(16).padStart(63, '0')
        repeat(CeremonyCustodyPayloadV1.MAX_HELD_KEYS) { idx ->
            val id = "2" + idx.toString(16).padStart(63, '0')
            dev1.db.dkgSessionDao().upsert(
                DkgSession(
                    id = id,
                    chatRoomId = roomId,
                    coordinatorPublicKey = dev1.owner,
                    userPublicKey = dev1.owner,
                    threshold = 2,
                    participantCount = 2,
                    hostPublicKey = "2".repeat(66),
                    round1Random = "3".repeat(64),
                    round2AuxRandom = "4".repeat(64),
                    stage = DkgRitualStage.COLLECTING_HOST_KEYS,
                ),
            )
            livePins[id] = PinnedDkgLeader(dev1.slot(), 0L)
        }
        dev1.stores.updateCeremonyLeadership { it.copy(pinnedDkgLeaderBySession = livePins) }
        assertEquals(512, dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession.size)

        // dev2 pins a 513th session and replicates it to dev1 while all 512 pins on dev1 are LIVE.
        val remotePin513 = "d".repeat(64)
        assertTrue(dev2.stores.pinDkgSessionLeader(remotePin513, PinnedDkgLeader(dev2.slot(), 0L)))
        assertTrue(dev2.router.syncCeremonyLeadership())
        pumpDeviceGroup(dev1, dev2)

        // Remote merge MUST NOT evict any of the 512 live pins on dev1!
        val pinsWhileAllLive = dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession
        assertEquals(512, pinsWhileAllLive.size)
        assertEquals(livePins.keys, pinsWhileAllLive.keys)
        assertNull(pinsWhileAllLive[remotePin513])

        // Mark firstLiveId terminal (FAILED) on dev1 and deliver another remote custody payload carrying remotePin513:
        // now ONLY the confirmed terminal pin is evicted and remotePin513 is merged!
        val firstRow = assertNotNull(dev1.db.dkgSessionDao().getSessionById(firstLiveId, dev1.owner))
        dev1.db.dkgSessionDao().upsert(firstRow.copy(stage = DkgRitualStage.FAILED))
        val remotePin514 = "c".repeat(64)
        assertTrue(dev2.stores.pinDkgSessionLeader(remotePin514, PinnedDkgLeader(dev2.slot(), 0L)))
        assertTrue(dev2.router.syncCeremonyLeadership())
        pumpDeviceGroup(dev1, dev2)

        val pinsAfterTerminal = dev1.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession
        assertEquals(512, pinsAfterTerminal.size)
        assertNull(pinsAfterTerminal[firstLiveId], "confirmed terminal pin should be evicted to make room")
        assertTrue(
            pinsAfterTerminal.containsKey(remotePin513) || pinsAfterTerminal.containsKey(remotePin514),
            "at least one remote pin should replace the evicted terminal pin",
        )
        // All remaining 511 live pins remain untouched.
        assertEquals(511, (livePins.keys - firstLiveId).count { it in pinsAfterTerminal })
    }

    @Test
    fun `in-flight ShareRefresh and ShareRepair pins survive ACTIVE-INACTIVE transition and allow abandon after leader unlink`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val passive = if (dev1.slot() < dev2.slot()) dev2 else dev1

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val carolDb = newDb()
        val leaderRoom = seedGovernedKeyRoom(leader.db, group, 0, holdsSecretShare = true)
        val passiveRoom = seedGovernedKeyRoom(passive.db, group, 0, holdsSecretShare = true)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        leader.router.syncCeremonyLeadership()
        passive.router.syncCeremonyLeadership()
        pumpDeviceGroup(leader, passive)

        val nodes = listOf(
            WireNode("leader", leader.db, leaderRoom, leader.owner, leader.hostKeySeed),
            WireNode("passive", passive.db, passiveRoom, passive.owner, passive.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )

        // Leader proposes ShareRefresh (both leader and passive are unyielded rank-0 holders).
        val leaderKey = assertNotNull(leader.db.dkgSessionDao().getSessionById(group.ceremonyId, leader.owner))
        val refresh = ShareRefreshManager.proposeRefresh(
            database = leader.db,
            localChatRoom = leaderRoom,
            userPublicKey = leader.owner,
            nostrPrivateKey = leader.hostKeySeed,
            key = leaderKey,
        )
        assertEquals(
            PinnedDkgLeader(leader.slot(), 0L),
            leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[refresh.id],
        )

        // Replicate pin over Device Group and deliver PROPOSAL + leader's ROUND_1 to passive.
        pumpDeviceGroup(leader, passive)
        pumpMarmotCeremonies(nodes, group.roomId)
        assertEquals(
            PinnedDkgLeader(leader.slot(), 0L),
            passive.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[refresh.id],
        )

        // Pure resolver check: even if leader transitions ACTIVE -> INACTIVE while passive is ACTIVE,
        // pinned ShareRefresh and ShareRepair helper ownership stays on leader (no dual-leader window!).
        val inactiveLeaderGroup = AccountDeviceContext.LinkedGroup(
            ownSlot = passive.slot(),
            devices = listOf(
                RosterDevice(slot = leader.slot(), label = "Laptop", isActive = false, isEligible = true),
                RosterDevice(slot = passive.slot(), label = "Phone", isActive = true, isEligible = true),
            ),
        )
        val pinnedRefreshUnderInactive = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolve(
                inactiveLeaderGroup,
                CeremonyContext(
                    kind = CeremonyKind.SHARE_REFRESH,
                    dkgSessionId = group.ceremonyId,
                    localHoldsShare = true,
                    pinnedSlot = leader.slot(),
                ),
            ),
        )
        assertEquals(leader.slot(), pinnedRefreshUnderInactive.leaderSlot)
        val pinnedRepairUnderInactive = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolve(
                inactiveLeaderGroup,
                CeremonyContext(
                    kind = CeremonyKind.SHARE_REPAIR_HELP,
                    dkgSessionId = group.ceremonyId,
                    localHoldsShare = true,
                    pinnedSlot = leader.slot(),
                ),
            ),
        )
        assertEquals(leader.slot(), pinnedRepairUnderInactive.leaderSlot)

        // While leader is still in the roster, passive cannot abandon the pinned ShareRefresh.
        val passiveKey = assertNotNull(passive.db.dkgSessionDao().getSessionById(group.ceremonyId, passive.owner))
        assertFalse(
            DeviceCeremonyLeadership.canAbandonShareRefresh(
                database = passive.db,
                userPublicKey = passive.owner,
                key = passiveKey,
                baseGeneration = 0,
                refreshSessionId = refresh.id,
            ),
        )
        ShareRefreshManager.abandon(passive.db, passiveRoom, refresh.id, passive.owner)
        assertTrue(passive.db.shareRefreshDao().getSessionById(refresh.id, passive.owner)?.stage != ShareRefreshStage.FAILED)

        // Remove/unlink leader from passive's Device Roster mid-refresh:
        // 1) Passive STILL refuses to emit conflicting ROUND_1/ROUND_2 (pin preserved across removal),
        // 2) Passive's canAbandonShareRefresh becomes true so it can cleanly abandon the orphaned refresh!
        passive.router.removeDevice(leader.slot())
        pumpDeviceGroup(passive, leader)
        assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForShareRefresh(
                database = passive.db,
                userPublicKey = passive.owner,
                key = passiveKey,
                baseGeneration = 0,
                refreshSessionId = refresh.id,
            ),
        )
        assertTrue(
            DeviceCeremonyLeadership.canAbandonShareRefresh(
                database = passive.db,
                userPublicKey = passive.owner,
                key = passiveKey,
                baseGeneration = 0,
                refreshSessionId = refresh.id,
            ),
        )
        ShareRefreshManager.abandon(passive.db, passiveRoom, refresh.id, passive.owner)
        assertEquals(ShareRefreshStage.FAILED, passive.db.shareRefreshDao().getSessionById(refresh.id, passive.owner)?.stage)
    }

    @Test
    fun `unacked roster epoch transition blocks one-way dual leadership until sibling observes new epoch`() = runBlocking<Unit> {
        val alice = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        val dev3 = LinkedDevice(alice, label = "Tablet")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        // Both dev1 and dev2 converged at the initial MLS epoch; lower slot leads cleanly.
        val epoch2LeaderSlot = minOf(dev1.slot(), dev2.slot())
        assertEquals(epoch2LeaderSlot, DeviceCeremonyLeadership.resolveForDkg(dev1.db, dev1.owner).leaderSlot)
        assertEquals(epoch2LeaderSlot, DeviceCeremonyLeadership.resolveForDkg(dev2.db, dev2.owner).leaderSlot)

        // One-way roster transition: dev1 pairs a 3rd device dev3 (advancing MLS epoch on
        // dev1 & dev3), BEFORE dev2 receives the new epoch or replicates any pins!
        pairDevices(dev1, dev3)
        pumpDeviceGroup(dev1, dev3)

        // Neither dev3 nor dev1 may lead or pin at the new epoch while dev2 has not yet observed
        // and reported the new MLS epoch!
        val sessionId = "cc03".padEnd(64, '0')
        val dev3Blocked = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.pinDkgLeaderIfUnset(dev3.db, dev3.owner, sessionId),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, dev3Blocked.reason)
        assertNull(dev3.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[sessionId])

        val dev1Blocked = assertIs<CeremonyLeadership.Passive>(
            DeviceCeremonyLeadership.resolveForDkg(dev1.db, dev1.owner, sessionId),
        )
        assertEquals(CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING, dev1Blocked.reason)

        // Meanwhile dev2 (still at the previous epoch) pins sessionId -> epoch2LeaderSlot.
        val dev2Decision = DeviceCeremonyLeadership.pinDkgLeaderIfUnset(dev2.db, dev2.owner, sessionId)
        assertEquals(epoch2LeaderSlot, dev2Decision.leaderSlot)

        // Deliver the new MLS commits + custody sync across all 3 devices:
        // 1) dev2's prior-epoch pin for sessionId replicates to dev1 & dev3 (all 3 agree on epoch2LeaderSlot),
        // 2) Once all 3 report the new epoch, the lowest slot among all 3 leads any fresh ceremony cleanly!
        pumpDeviceGroup(dev1, dev2, dev3)
        assertEquals(
            epoch2LeaderSlot,
            DeviceCeremonyLeadership.resolveForDkg(dev3.db, dev3.owner, sessionId).leaderSlot,
        )
        val lowestAll = listOf(
            dev1 to dev1.slot(),
            dev2 to dev2.slot(),
            dev3 to dev3.slot(),
        ).minBy { it.second }.first
        val freshSessionId = "cc04".padEnd(64, '0')
        assertTrue(DeviceCeremonyLeadership.resolveForDkg(lowestAll.db, lowestAll.owner, freshSessionId).isLeader)
    }

    @Test
    fun `requestRepairLocked enforces durable target pin before emitting REQUEST`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val leaderRoom = seedGovernedKeyRoom(leader.db, group, 0, holdsSecretShare = false)
        // Seed generation 1 where Alice is STALE so requestRepairLocked reaches the pin check cleanly.
        val key = assertNotNull(leader.db.dkgSessionDao().getSessionById(group.ceremonyId, leader.owner))
        val gen0Shares = ShareGenerations.active(leader.db, key)
        leader.db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = key.id,
                userPublicKey = key.userPublicKey,
                generation = 1,
                secretShare = null,
                publicShares = gen0Shares.publicShares!!.joinToString(",") { it.value.toHex() },
                state = ShareGenerationState.ACTIVE,
            ),
        )
        leader.db.keyShareDao().upsert(
            gen0Shares.roster.map { entry ->
                KeyShareMember(
                    dkgSessionId = key.id,
                    userPublicKey = key.userPublicKey,
                    generation = 1,
                    participantId = entry.participantId,
                    memberPublicKey = entry.memberPublicKey,
                    hostPublicKey = entry.hostPublicKey,
                    standing = if (entry.memberPublicKey.equals(leader.owner, ignoreCase = true)) {
                        ShareStanding.STALE
                    } else {
                        ShareStanding.LIVE
                    },
                )
            },
        )

        // Calling requestRepairLocked with an unpinned sessionId MUST fail closed without emitting REQUEST.
        val unpinnedId = "dd01".padEnd(64, '0')
        assertFailsWith<IllegalStateException> {
            ShareRepairManager.requestRepairLocked(
                database = leader.db,
                localChatRoom = leaderRoom,
                userPublicKey = leader.owner,
                nostrPrivateKey = leader.hostKeySeed,
                key = key,
                sessionId = unpinnedId,
            )
        }
        assertNull(leader.db.shareRepairDao().getSessionById(unpinnedId, leader.owner))

        // Pre-pinning via keyId overload (as PromotionManager.takeHandover does) authorizes requestRepairLocked.
        val pinnedId = "dd02".padEnd(64, '0')
        val pinDecision = assertIs<CeremonyLeadership.Leader>(
            DeviceCeremonyLeadership.pinShareRepairTargetLeaderIfUnset(
                database = leader.db,
                userPublicKey = leader.owner,
                keyId = key.id,
                repairSessionId = pinnedId,
            ),
        )
        assertEquals(leader.slot(), pinDecision.leaderSlot)
        val created = ShareRepairManager.requestRepairLocked(
            database = leader.db,
            localChatRoom = leaderRoom,
            userPublicKey = leader.owner,
            nostrPrivateKey = leader.hostKeySeed,
            key = key,
            sessionId = pinnedId,
        )
        assertEquals(pinnedId, created.id)
        assertEquals(
            PinnedDkgLeader(leader.slot(), 0L),
            leader.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[pinnedId],
        )
    }

    @Test
    fun `unlink scrub fails running DKG, ShareRefresh, and ShareRepair sessions so unlinked device never resumes as SingleDevice`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val room = seedGovernedKeyRoom(leader.db, group, 0, holdsSecretShare = true)
        val completedKey = assertNotNull(leader.db.dkgSessionDao().getSessionById(group.ceremonyId, leader.owner))

        // Create one running DKG, one running ShareRefresh, and one running ShareRepair on leader.
        val runningDkgId = "ee01".padEnd(64, '0')
        leader.db.dkgSessionDao().upsert(
            DkgSession(
                id = runningDkgId,
                chatRoomId = room.chatRoom.id,
                coordinatorPublicKey = leader.owner,
                userPublicKey = leader.owner,
                threshold = 2,
                participantCount = 2,
                hostPublicKey = "2".repeat(66),
                round1Random = "3".repeat(64),
                round2AuxRandom = "4".repeat(64),
                stage = DkgRitualStage.COLLECTING_HOST_KEYS,
            ),
        )
        val runningRefresh = ShareRefreshManager.proposeRefresh(
            database = leader.db,
            localChatRoom = room,
            userPublicKey = leader.owner,
            nostrPrivateKey = leader.hostKeySeed,
            key = completedKey,
        )
        val runningRepairId = "ee02".padEnd(64, '0')
        leader.db.shareRepairDao().upsert(
            ShareRepairSession(
                id = runningRepairId,
                chatRoomId = room.chatRoom.id,
                dkgSessionId = completedKey.id,
                generation = 0,
                targetId = 1,
                targetPublicKey = bob.pubKey.toHexKey(),
                targetHostPublicKey = "2".repeat(66),
                helperIds = "0,2",
                userPublicKey = leader.owner,
                stage = ShareRepairStage.COLLECTING,
                sessionRandom = "5".repeat(64),
            ),
        )

        // Unlink scrub on leader MUST atomically fail all 3 in-flight sessions while preserving completedKey!
        leader.stores.clearWorkAndHistory()
        assertEquals(DkgRitualStage.COMPLETE, leader.db.dkgSessionDao().getSessionById(completedKey.id, leader.owner)?.stage)
        assertEquals(DkgRitualStage.FAILED, leader.db.dkgSessionDao().getSessionById(runningDkgId, leader.owner)?.stage)
        assertEquals(ShareRefreshStage.FAILED, leader.db.shareRefreshDao().getSessionById(runningRefresh.id, leader.owner)?.stage)
        assertEquals(ShareRepairStage.FAILED, leader.db.shareRepairDao().getSessionById(runningRepairId, leader.owner)?.stage)
        assertEquals(0, ShareRefreshManager.resumeRunning(leader.db, leader.owner, leader.hostKeySeed))
    }

    @Test
    fun `concurrent identical anchor writes and concurrent anchor clears converge without wedging either writer`() = runBlocking<Unit> {
        val alice = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)

        val lower = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val higher = if (dev1.slot() < dev2.slot()) dev2 else dev1

        // 1. Both devices concurrently write the EXACT SAME anchorSlot = lower.slot() at anchorVersion = 1.
        lower.router.setCeremonyAnchorSlot(lower.slot())
        higher.router.setCeremonyAnchorSlot(lower.slot())
        pumpDeviceGroup(lower, higher)

        val lowerCfg1 = lower.stores.loadCeremonyLeadership()
        val higherCfg1 = higher.stores.loadCeremonyLeadership()
        assertEquals(1L, lowerCfg1.anchorVersion)
        assertEquals(1L, higherCfg1.anchorVersion)
        assertEquals(lower.slot(), lowerCfg1.anchorSlot)
        assertEquals(lower.slot(), higherCfg1.anchorSlot)
        // Total order (version, anchorSlot, anchorSetBySlot) converges BOTH on higher.slot() as author,
        // and NEITHER device remains wedged in CUSTODY_SYNC_PENDING!
        assertEquals(higher.slot(), lowerCfg1.anchorSetBySlot)
        assertEquals(higher.slot(), higherCfg1.anchorSetBySlot)
        assertTrue(DeviceCeremonyLeadership.resolveForDkg(lower.db, lower.owner).isLeader)
        assertIs<CeremonyLeadership.Passive>(DeviceCeremonyLeadership.resolveForDkg(higher.db, higher.owner)).also {
            assertEquals(CeremonyLeadership.Passive.Reason.DELEGATED_TO_LEADER, it.reason)
            assertEquals(lower.slot(), it.leaderSlot)
        }

        // 2. Both devices concurrently clear anchorSlot = null at anchorVersion = 2.
        lower.router.setCeremonyAnchorSlot(null)
        higher.router.setCeremonyAnchorSlot(null)
        pumpDeviceGroup(lower, higher)

        val lowerCfg2 = lower.stores.loadCeremonyLeadership()
        val higherCfg2 = higher.stores.loadCeremonyLeadership()
        assertEquals(2L, lowerCfg2.anchorVersion)
        assertEquals(2L, higherCfg2.anchorVersion)
        assertNull(lowerCfg2.anchorSlot)
        assertNull(higherCfg2.anchorSlot)
        assertEquals(higher.slot(), lowerCfg2.anchorSetBySlot)
        assertEquals(higher.slot(), higherCfg2.anchorSetBySlot)
        assertTrue(DeviceCeremonyLeadership.resolveForDkg(lower.db, lower.owner).isLeader)
    }

    @Test
    fun `orphaned ShareRepair target and helper sessions can be abandoned by surviving leader after pinned-leader unlink`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val passive = if (dev1.slot() < dev2.slot()) dev2 else dev1

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2)
        val bobDb = newDb()
        val leaderRoom = seedGovernedKeyRoom(leader.db, group, 0, holdsSecretShare = true)
        val passiveRoom = seedGovernedKeyRoom(passive.db, group, 0, holdsSecretShare = true)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = true)
        leader.router.syncCeremonyLeadership()
        passive.router.syncCeremonyLeadership()
        pumpDeviceGroup(leader, passive)

        // 1. Target-side orphan recovery: seed a separate group at generation 1 with Alice STALE, leader requests repair, replicate pin + REQUEST to passive.
        val dave = KeyPair()
        val targetGroup = RefreshGroup(
            listOf(alice, bob, dave),
            t = 2,
            ceremonyId = "ff10".padEnd(64, '0'),
            secretSeed = "7e57ab1e".padEnd(64, '9'),
        )
        val targetLeaderRoom = seedGovernedKeyRoom(leader.db, targetGroup, 0, holdsSecretShare = false)
        val targetPassiveRoom = seedGovernedKeyRoom(passive.db, targetGroup, 0, holdsSecretShare = false)
        for (db in listOf(leader.db, passive.db)) {
            val k = assertNotNull(db.dkgSessionDao().getSessionById(targetGroup.ceremonyId, db.dkgSessionDao().getOwnersOf(targetGroup.ceremonyId).single()))
            val gen0 = ShareGenerations.active(db, k)
            db.keyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = k.id,
                    userPublicKey = k.userPublicKey,
                    generation = 1,
                    secretShare = null,
                    publicShares = gen0.publicShares!!.joinToString(",") { it.value.toHex() },
                    state = ShareGenerationState.ACTIVE,
                ),
            )
            db.keyShareDao().upsert(
                gen0.roster.map { entry ->
                    KeyShareMember(
                        dkgSessionId = k.id,
                        userPublicKey = k.userPublicKey,
                        generation = 1,
                        participantId = entry.participantId,
                        memberPublicKey = entry.memberPublicKey,
                        hostPublicKey = entry.hostPublicKey,
                        standing = if (entry.memberPublicKey.equals(alice.pubKey.toHexKey(), ignoreCase = true)) {
                            ShareStanding.STALE
                        } else {
                            ShareStanding.LIVE
                        },
                    )
                },
            )
        }
        val targetKeyLeader = assertNotNull(leader.db.dkgSessionDao().getSessionById(targetGroup.ceremonyId, leader.owner))
        val targetRepair = ShareRepairManager.requestRepair(
            database = leader.db,
            localChatRoom = targetLeaderRoom,
            userPublicKey = leader.owner,
            nostrPrivateKey = leader.hostKeySeed,
            key = targetKeyLeader,
        )
        pumpDeviceGroup(leader, passive)
        pumpMarmotCeremonies(
            listOf(
                WireNode("leader", leader.db, targetLeaderRoom, leader.owner, leader.hostKeySeed),
                WireNode("passive", passive.db, targetPassiveRoom, passive.owner, passive.hostKeySeed),
            ),
            targetGroup.roomId,
        )
        val targetKeyPassive = assertNotNull(passive.db.dkgSessionDao().getSessionById(targetGroup.ceremonyId, passive.owner))
        val passiveTargetRow = assertNotNull(passive.db.shareRepairDao().getSessionById(targetRepair.id, passive.owner))

        // 2. Helper-side orphan recovery: seed generation 1 with Bob STALE, Bob requests repair with Alice's leader as helper, replicate pin to passive.
        for ((db, holdsShare) in listOf(leader.db to true, passive.db to true, bobDb to false)) {
            val k = assertNotNull(db.dkgSessionDao().getSessionById(group.ceremonyId, db.dkgSessionDao().getOwnersOf(group.ceremonyId).single()))
            val gen0 = ShareGenerations.active(db, k)
            db.keyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = k.id,
                    userPublicKey = k.userPublicKey,
                    generation = 1,
                    secretShare = if (holdsShare) gen0.secretShare?.value?.toHex() else null,
                    publicShares = gen0.publicShares!!.joinToString(",") { it.value.toHex() },
                    state = ShareGenerationState.ACTIVE,
                ),
            )
            db.keyShareDao().upsert(
                gen0.roster.map { entry ->
                    KeyShareMember(
                        dkgSessionId = k.id,
                        userPublicKey = k.userPublicKey,
                        generation = 1,
                        participantId = entry.participantId,
                        memberPublicKey = entry.memberPublicKey,
                        hostPublicKey = entry.hostPublicKey,
                        standing = if (entry.memberPublicKey.equals(bob.pubKey.toHexKey(), ignoreCase = true)) {
                            ShareStanding.STALE
                        } else {
                            ShareStanding.LIVE
                        },
                    )
                },
            )
        }
        pumpDeviceGroup(leader, passive)
        val helperRepair = ShareRepairManager.requestRepair(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = assertNotNull(bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())),
        )
        pumpMarmotCeremonies(
            listOf(
                WireNode("leader", leader.db, leaderRoom, leader.owner, leader.hostKeySeed),
                WireNode("passive", passive.db, passiveRoom, passive.owner, passive.hostKeySeed),
                WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            ),
            group.roomId,
        )
        pumpDeviceGroup(leader, passive)
        val helperKeyPassive = assertNotNull(passive.db.dkgSessionDao().getSessionById(group.ceremonyId, passive.owner))
        val passiveHelperRow = assertNotNull(passive.db.shareRepairDao().getSessionById(helperRepair.id, passive.owner))

        // While leader is still in the roster, passive CANNOT abandon either orphaned session!
        assertFalse(DeviceCeremonyLeadership.canAbandonShareRepair(passive.db, passive.owner, targetKeyPassive, passiveTargetRow))
        assertFalse(DeviceCeremonyLeadership.canAbandonShareRepair(passive.db, passive.owner, helperKeyPassive, passiveHelperRow))
        assertFalse(ShareRepairManager.abandon(passive.db, targetRepair.id, passive.owner))
        assertFalse(ShareRepairManager.abandon(passive.db, helperRepair.id, passive.owner))

        // Remove/unlink leader from passive's roster: passive can now abandon BOTH orphaned target & helper sessions!
        assertTrue(passive.router.removeDevice(leader.slot()))
        pumpDeviceGroup(passive, leader)
        assertTrue(DeviceCeremonyLeadership.isOrphanedPinnedSession(passive.db, passive.owner, targetRepair.id))
        assertTrue(DeviceCeremonyLeadership.isOrphanedPinnedSession(passive.db, passive.owner, helperRepair.id))
        assertTrue(DeviceCeremonyLeadership.canAbandonShareRepair(passive.db, passive.owner, targetKeyPassive, passiveTargetRow))
        assertTrue(DeviceCeremonyLeadership.canAbandonShareRepair(passive.db, passive.owner, helperKeyPassive, passiveHelperRow))

        assertTrue(ShareRepairManager.abandon(passive.db, targetRepair.id, passive.owner))
        assertTrue(ShareRepairManager.abandon(passive.db, helperRepair.id, passive.owner))
        assertEquals(ShareRepairStage.FAILED, passive.db.shareRepairDao().getSessionById(targetRepair.id, passive.owner)?.stage)
        assertEquals(ShareRepairStage.FAILED, passive.db.shareRepairDao().getSessionById(helperRepair.id, passive.owner)?.stage)
    }

    @Test
    fun `roster-epoch barrier enforces exact equality both ways, excludes inactive siblings, bounds offline wait, and never blocks abandon`() = runBlocking<Unit> {
        val slotA = "1".repeat(64)
        val slotB = "2".repeat(64)
        val baseNow = 1_800_000_000L

        // 1. Exact epoch equality: a stale device at epoch 5 that already observed active sibling at
        //    epoch 6 stays gated WITHOUT timeout (never bypasses after 30s).
        val staleConfig = CeremonyLeadershipConfig(
            reportedRosterEpochBySlot = mapOf(slotB to 6L),
            observedRosterEpoch = 5L,
            observedRosterEpochSinceEpochSeconds = baseNow - 3600L,
        )
        assertTrue(
            staleConfig.hasUnackedRosterEpoch(
                ownSlot = slotA,
                activeSlots = setOf(slotA, slotB),
                currentRosterEpoch = 5L,
                nowEpochSeconds = baseNow,
            ),
            "stale device at epoch 5 must stay gated when active sibling already reported epoch 6",
        )

        // 2. INACTIVE-but-eligible sibling is excluded from activeSlots -> never blocks ceremonies!
        val laggingConfig = CeremonyLeadershipConfig(
            reportedRosterEpochBySlot = mapOf(slotB to 5L),
            observedRosterEpoch = 6L,
            observedRosterEpochSinceEpochSeconds = baseNow - 5L,
        )
        assertFalse(
            laggingConfig.hasUnackedRosterEpoch(
                ownSlot = slotA,
                activeSlots = setOf(slotA), // slotB is INACTIVE
                currentRosterEpoch = 6L,
                nowEpochSeconds = baseNow,
            ),
            "INACTIVE sibling must not stall ceremonies on active siblings",
        )

        // 3. Offline/pre-v6 ACTIVE sibling is gated during the bounded 30s wait and unblocks cleanly once elapsed!
        assertTrue(
            laggingConfig.hasUnackedRosterEpoch(
                ownSlot = slotA,
                activeSlots = setOf(slotA, slotB),
                currentRosterEpoch = 6L,
                nowEpochSeconds = baseNow,
            ),
            "lagging active sibling must gate within the 30s ack window",
        )
        assertFalse(
            laggingConfig.hasUnackedRosterEpoch(
                ownSlot = slotA,
                activeSlots = setOf(slotA, slotB),
                currentRosterEpoch = 6L,
                nowEpochSeconds = baseNow + DeviceCeremonyLeadership.ROSTER_EPOCH_ACK_TIMEOUT_SECONDS,
            ),
            "offline or pre-v6 active sibling must unblock once bounded timeout elapses",
        )

        // 4. Abandon paths (canAbandonDkg / canAbandonShareRefresh / canAbandonShareRepair) are never
        //    blocked behind a lagging active sibling's roster-epoch ack.
        val alice = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        val dev3 = LinkedDevice(alice, label = "Tablet")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val dkgId = "ab01".padEnd(64, '0')
        assertTrue(DeviceCeremonyLeadership.pinDkgLeaderIfUnset(leader.db, leader.owner, dkgId).isLeader)
        // Advance dev1 & dev3 to a new epoch while dev2 lags behind (rosterEpochPendingAck == true on dev1).
        pairDevices(dev1, dev3)
        pumpDeviceGroup(dev1, dev3)
        assertEquals(
            CeremonyLeadership.Passive.Reason.CUSTODY_SYNC_PENDING,
            assertIs<CeremonyLeadership.Passive>(DeviceCeremonyLeadership.resolveForDkg(dev1.db, dev1.owner, dkgId)).reason,
        )
        if (leader === dev1) {
            assertTrue(
                DeviceCeremonyLeadership.canAbandonDkg(dev1.db, dev1.owner, dkgId),
                "pinned leader must remain able to abandon even while a sibling lags on rosterEpoch",
            )
        }
    }

    @Test
    fun `helper-side orphaned ShareRepair hands over via production approve before contribution and auto-abandons after partial contribution`() = runBlocking<Unit> {
        val alice = KeyPair()
        val bob = KeyPair()
        val carol = KeyPair()
        val dev1 = LinkedDevice(alice, label = "Laptop")
        val dev2 = LinkedDevice(alice, label = "Phone")
        pairDevices(dev1, dev2)
        pumpDeviceGroup(dev1, dev2)
        val leader = if (dev1.slot() < dev2.slot()) dev1 else dev2
        val passive = if (dev1.slot() < dev2.slot()) dev2 else dev1

        val group = RefreshGroup(listOf(alice, bob, carol), t = 2, ceremonyId = "aa77".padEnd(64, '0'), secretSeed = "7e57ab1e".padEnd(64, '7'))
        val bobDb = newDb()
        val carolDb = newDb()
        val leaderRoom = seedGovernedKeyRoom(leader.db, group, 0, holdsSecretShare = true)
        val passiveRoom = seedGovernedKeyRoom(passive.db, group, 0, holdsSecretShare = true)
        val bobRoom = seedGovernedKeyRoom(bobDb, group, 1, holdsSecretShare = false)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)

        // Seed generation 1 where Bob is STALE and Alice (both devices) + Carol are LIVE holders.
        for ((db, holdsShare) in listOf(leader.db to true, passive.db to true, bobDb to false, carolDb to true)) {
            val k = assertNotNull(db.dkgSessionDao().getSessionById(group.ceremonyId, db.dkgSessionDao().getOwnersOf(group.ceremonyId).single()))
            val gen0 = ShareGenerations.active(db, k)
            db.keyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = k.id,
                    userPublicKey = k.userPublicKey,
                    generation = 1,
                    secretShare = if (holdsShare) gen0.secretShare?.value?.toHex() else null,
                    publicShares = gen0.publicShares!!.joinToString(",") { it.value.toHex() },
                    state = ShareGenerationState.ACTIVE,
                ),
            )
            db.keyShareDao().upsert(
                gen0.roster.map { entry ->
                    KeyShareMember(
                        dkgSessionId = k.id,
                        userPublicKey = k.userPublicKey,
                        generation = 1,
                        participantId = entry.participantId,
                        memberPublicKey = entry.memberPublicKey,
                        hostPublicKey = entry.hostPublicKey,
                        standing = if (entry.memberPublicKey.equals(bob.pubKey.toHexKey(), ignoreCase = true)) {
                            ShareStanding.STALE
                        } else {
                            ShareStanding.LIVE
                        },
                    )
                },
            )
        }
        pumpDeviceGroup(leader, passive)

        // Part A: Bob requests repair; leader pins helper role (no SHARE/SIGMA sent yet) and replicates pin to passive.
        val repairA = ShareRepairManager.requestRepair(
            database = bobDb,
            localChatRoom = bobRoom,
            userPublicKey = bob.pubKey.toHexKey(),
            nostrPrivateKey = bob.privKey!!,
            key = assertNotNull(bobDb.dkgSessionDao().getSessionById(group.ceremonyId, bob.pubKey.toHexKey())),
        )
        val nodesA = listOf(
            WireNode("leader", leader.db, leaderRoom, leader.owner, leader.hostKeySeed),
            WireNode("passive", passive.db, passiveRoom, passive.owner, passive.hostKeySeed),
            WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
        )
        pumpMarmotCeremonies(nodesA, group.roomId)
        pumpDeviceGroup(leader, passive)

        // Before unlink: passive is NOT awaiting approval; leader IS.
        val passiveRowBefore = assertNotNull(passive.db.shareRepairDao().getSessionById(repairA.id, passive.owner))
        assertFalse(ShareRepairManager.isAwaitingApproval(passive.db, passiveRowBefore))

        // Unlink leader before it contributed any SHARE/SIGMA:
        // Production isAwaitingApproval becomes true on passive -> approve() reclaims the pin and completes Bob's repair!
        assertTrue(passive.router.removeDevice(leader.slot()))
        pumpDeviceGroup(passive, leader)
        assertTrue(ShareRepairManager.isAwaitingApproval(passive.db, passiveRowBefore))
        ShareRepairManager.approve(passive.db, passiveRoom, repairA.id, passive.owner, passive.hostKeySeed)
        ShareRepairManager.approve(carolDb, carolRoom, repairA.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(
            listOf(
                WireNode("passive", passive.db, passiveRoom, passive.owner, passive.hostKeySeed),
                WireNode("bob", bobDb, bobRoom, bob.pubKey.toHexKey(), bob.privKey!!),
                WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
            ),
            group.roomId,
        )
        assertEquals(
            PinnedDkgLeader(passive.slot(), 0L),
            passive.stores.loadCeremonyLeadership().pinnedDkgLeaderBySession[repairA.id],
        )
        assertEquals(ShareRepairStage.COMPLETE, bobDb.shareRepairDao().getSessionById(repairA.id, bob.pubKey.toHexKey())?.stage)

        // Part B: If the unlinked helper ALREADY emitted a partial SHARE in the room log,
        // passive MUST NOT offer takeover approval and replayPending auto-abandons the wedged helper row to FAILED!
        val partialRepairId = "bb88".padEnd(64, '0')
        val departedSlot = leader.slot()
        passive.stores.pinDkgSessionLeader(partialRepairId, PinnedDkgLeader(departedSlot, 0L))
        passive.db.shareRepairDao().upsert(
            ShareRepairSession(
                id = partialRepairId,
                chatRoomId = passiveRoom.chatRoom.id,
                dkgSessionId = group.ceremonyId,
                generation = 1,
                targetId = group.idOf[1],
                targetPublicKey = bob.pubKey.toHexKey(),
                targetHostPublicKey = group.hostKeys[1],
                helperIds = listOf(group.idOf[0], group.idOf[2]).sorted().joinToString(","),
                userPublicKey = passive.owner,
                stage = ShareRepairStage.COLLECTING,
                sessionRandom = "9".repeat(64),
            ),
        )
        // Record a REQUEST + partial SHARE from Alice (as if the now-unlinked leader emitted SHARE before disappearing).
        passive.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = "req88".padEnd(64, '0'),
                publicKey = bob.pubKey.toHexKey(),
                kind = ShareRepairEvents.REQUEST,
                createdAt = Instant.fromEpochSeconds(1_700_000_010L),
                tags = arrayOf(arrayOf(ShareRepairEvents.SESSION_TAG, partialRepairId)),
                content = "",
                chatRoomId = passiveRoom.chatRoom.id,
            ),
        )
        passive.db.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = "shr88".padEnd(64, '0'),
                publicKey = passive.owner,
                kind = ShareRepairEvents.SHARE,
                createdAt = Instant.fromEpochSeconds(1_700_000_011L),
                tags = arrayOf(
                    arrayOf(ShareRepairEvents.SESSION_TAG, partialRepairId),
                    arrayOf(ShareRepairEvents.TO_TAG, carol.pubKey.toHexKey()),
                ),
                content = "ciphertext",
                chatRoomId = passiveRoom.chatRoom.id,
            ),
        )
        val partialRow = assertNotNull(passive.db.shareRepairDao().getSessionById(partialRepairId, passive.owner))
        assertFalse(
            ShareRepairManager.isAwaitingApproval(passive.db, partialRow),
            "partially contributed orphaned helper session must not offer takeover approval",
        )
        ShareRepairManager.replayPending(passive.db, passive.owner, passive.hostKeySeed)
        assertEquals(
            ShareRepairStage.FAILED,
            passive.db.shareRepairDao().getSessionById(partialRepairId, passive.owner)?.stage,
            "replayPending must auto-abandon a partially contributed orphaned helper session",
        )
    }

    @Test
    fun `target abandons stalled ShareRepair and completes retry via DatabaseChatRepository after helper partial SHARE and unlink`() = runBlocking<Unit> {
        // Sort keypairs by derived host key so participant IDs are deterministically:
        // dave=0, alice=1 (middle helper), carol=2 (higher helper), bob=3 (STALE target).
        val sortedKeys = List(4) { KeyPair() }
            .sortedBy { ChillDkgRitualManager.deriveHostPublicKey(it.privKey!!).value.toHex() }
        val dave = sortedKeys[0]
        val alice = sortedKeys[1]
        val carol = sortedKeys[2]
        val bob = sortedKeys[3]

        val aliceDev1 = LinkedDevice(alice, label = "Alice Laptop")
        val aliceDev2 = LinkedDevice(alice, label = "Alice Phone")
        pairDevices(aliceDev1, aliceDev2)
        pumpDeviceGroup(aliceDev1, aliceDev2)
        val aliceLeader = if (aliceDev1.slot() < aliceDev2.slot()) aliceDev1 else aliceDev2
        val aliceSurvivor = if (aliceDev1.slot() < aliceDev2.slot()) aliceDev2 else aliceDev1

        val bobDev1 = LinkedDevice(bob, label = "Bob Laptop")
        val bobDev2 = LinkedDevice(bob, label = "Bob Phone")
        pairDevices(bobDev1, bobDev2)
        pumpDeviceGroup(bobDev1, bobDev2)
        val bobLeader = if (bobDev1.slot() < bobDev2.slot()) bobDev1 else bobDev2
        val bobPassive = if (bobDev1.slot() < bobDev2.slot()) bobDev2 else bobDev1

        // 3-of-4 group: helpers [0=dave, 1=alice, 2=carol], STALE target [3=bob].
        // Because alice is the middle helper (id=1), approving before dave (id=0) emits SHARE to
        // carol (id=2) while still waiting for dave's SHARE before it can emit SIGMA!
        val group = RefreshGroup(
            keyPairs = listOf(dave, alice, carol, bob),
            t = 3,
            ceremonyId = "cc99".padEnd(64, '0'),
            secretSeed = "99aabbcc".padEnd(64, '9'),
        )
        val daveDb = newDb()
        val carolDb = newDb()
        val daveRoom = seedGovernedKeyRoom(daveDb, group, 0, holdsSecretShare = true)
        val aliceLeaderRoom = seedGovernedKeyRoom(aliceLeader.db, group, 1, holdsSecretShare = true)
        val aliceSurvivorRoom = seedGovernedKeyRoom(aliceSurvivor.db, group, 1, holdsSecretShare = true)
        val carolRoom = seedGovernedKeyRoom(carolDb, group, 2, holdsSecretShare = true)
        val bobLeaderRoom = seedGovernedKeyRoom(bobLeader.db, group, 3, holdsSecretShare = false)
        val bobPassiveRoom = seedGovernedKeyRoom(bobPassive.db, group, 3, holdsSecretShare = false)

        val dbsWithHolding = listOf(
            daveDb to true,
            aliceLeader.db to true,
            aliceSurvivor.db to true,
            carolDb to true,
            bobLeader.db to false,
            bobPassive.db to false,
        )
        for ((db, holdsShare) in dbsWithHolding) {
            val k = assertNotNull(db.dkgSessionDao().getSessionById(group.ceremonyId, db.dkgSessionDao().getOwnersOf(group.ceremonyId).single()))
            val gen0 = ShareGenerations.active(db, k)
            db.keyShareDao().upsert(
                KeyShareGeneration(
                    dkgSessionId = k.id,
                    userPublicKey = k.userPublicKey,
                    generation = 1,
                    secretShare = if (holdsShare) gen0.secretShare?.value?.toHex() else null,
                    publicShares = gen0.publicShares!!.joinToString(",") { it.value.toHex() },
                    state = ShareGenerationState.ACTIVE,
                ),
            )
            db.keyShareDao().upsert(
                gen0.roster.map { entry ->
                    KeyShareMember(
                        dkgSessionId = k.id,
                        userPublicKey = k.userPublicKey,
                        generation = 1,
                        participantId = entry.participantId,
                        memberPublicKey = entry.memberPublicKey,
                        hostPublicKey = entry.hostPublicKey,
                        standing = if (entry.memberPublicKey.equals(bob.pubKey.toHexKey(), ignoreCase = true)) {
                            ShareStanding.STALE
                        } else {
                            ShareStanding.LIVE
                        },
                    )
                },
            )
        }
        aliceLeader.router.syncCeremonyLeadership()
        aliceSurvivor.router.syncCeremonyLeadership()
        pumpDeviceGroup(aliceLeader, aliceSurvivor)
        bobLeader.router.syncCeremonyLeadership()
        bobPassive.router.syncCeremonyLeadership()
        pumpDeviceGroup(bobLeader, bobPassive)

        val bobLeaderRepo = DatabaseChatRepository(
            database = bobLeader.db,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            activeIdentity = MutableStateFlow(testSigningIdentity(bob, bobLeader.hostKeySeed)),
        )
        val bobPassiveRepo = DatabaseChatRepository(
            database = bobPassive.db,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            activeIdentity = MutableStateFlow(testSigningIdentity(bob, bobPassive.hostKeySeed)),
        )

        // 1. Target leader starts repair session1 via production DatabaseChatRepository.askToBeRepaired.
        assertNull(bobLeaderRepo.askToBeRepaired(bobLeaderRoom))
        val session1 = bobLeader.db.shareRepairDao().getSessionsForKey(group.ceremonyId, bobLeader.owner).single()
        assertEquals(ShareRepairStage.COLLECTING, session1.stage)

        val allNodes = listOf(
            WireNode("dave", daveDb, daveRoom, dave.pubKey.toHexKey(), dave.privKey!!),
            WireNode("aliceLeader", aliceLeader.db, aliceLeaderRoom, aliceLeader.owner, aliceLeader.hostKeySeed),
            WireNode("aliceSurvivor", aliceSurvivor.db, aliceSurvivorRoom, aliceSurvivor.owner, aliceSurvivor.hostKeySeed),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
            WireNode("bobLeader", bobLeader.db, bobLeaderRoom, bobLeader.owner, bobLeader.hostKeySeed),
            WireNode("bobPassive", bobPassive.db, bobPassiveRoom, bobPassive.owner, bobPassive.hostKeySeed),
        )
        pumpMarmotCeremonies(allNodes, group.roomId)
        pumpDeviceGroup(aliceLeader, aliceSurvivor)
        pumpDeviceGroup(bobLeader, bobPassive)

        // 2. aliceLeader (id=1) approves BEFORE dave (id=0): emits SHARE to carol (id=2), cannot emit SIGMA yet!
        ShareRepairManager.approve(aliceLeader.db, aliceLeaderRoom, session1.id, aliceLeader.owner, aliceLeader.hostKeySeed)
        pumpMarmotCeremonies(allNodes, group.roomId)
        pumpDeviceGroup(aliceLeader, aliceSurvivor)
        assertEquals(
            1,
            aliceLeader.db.shareRepairDao().getMessagesByKind(session1.id, aliceLeader.owner, ShareRepairEvents.SHARE).size,
            "middle helper must have emitted SHARE to higher-id helper carol",
        )
        assertEquals(
            0,
            aliceLeader.db.shareRepairDao().getMessagesByKind(session1.id, aliceLeader.owner, ShareRepairEvents.SIGMA).size,
            "middle helper must not have emitted SIGMA before receiving lower-id helper dave's SHARE",
        )

        // 3. Unlink aliceLeader after its partial SHARE!
        //    aliceSurvivor sees the partial SHARE in room history and auto-abandons session1 locally.
        assertTrue(aliceSurvivor.router.removeDevice(aliceLeader.slot()))
        pumpDeviceGroup(aliceSurvivor, aliceLeader)
        val survivorOutboxBefore = aliceSurvivor.db.marmotInnerEventDao().getByChatRoomAndKinds(group.roomId, ShareRepairEvents.ALL.toList()).size
        ShareRepairManager.replayPending(aliceSurvivor.db, aliceSurvivor.owner, aliceSurvivor.hostKeySeed)
        assertEquals(ShareRepairStage.FAILED, aliceSurvivor.db.shareRepairDao().getSessionById(session1.id, aliceSurvivor.owner)?.stage)
        assertEquals(
            survivorOutboxBefore,
            aliceSurvivor.db.marmotInnerEventDao().getByChatRoomAndKinds(group.roomId, ShareRepairEvents.ALL.toList()).size,
            "helper local auto-abandon must not emit conflicting wire messages",
        )

        // Even after dave and carol approve session1, bobLeader stays wedged in COLLECTING (missing alice's SIGMA).
        ShareRepairManager.approve(daveDb, daveRoom, session1.id, dave.pubKey.toHexKey(), dave.privKey!!)
        ShareRepairManager.approve(carolDb, carolRoom, session1.id, carol.pubKey.toHexKey(), carol.privKey!!)
        val survivingNodes = listOf(
            WireNode("dave", daveDb, daveRoom, dave.pubKey.toHexKey(), dave.privKey!!),
            WireNode("aliceSurvivor", aliceSurvivor.db, aliceSurvivorRoom, aliceSurvivor.owner, aliceSurvivor.hostKeySeed),
            WireNode("carol", carolDb, carolRoom, carol.pubKey.toHexKey(), carol.privKey!!),
            WireNode("bobLeader", bobLeader.db, bobLeaderRoom, bobLeader.owner, bobLeader.hostKeySeed),
            WireNode("bobPassive", bobPassive.db, bobPassiveRoom, bobPassive.owner, bobPassive.hostKeySeed),
        )
        pumpMarmotCeremonies(survivingNodes, group.roomId)
        assertEquals(ShareRepairStage.COLLECTING, bobLeader.db.shareRepairDao().getSessionById(session1.id, bobLeader.owner)?.stage)

        // 4. Passive sibling of target STILL cannot retry or abandon while bobLeader is eligible!
        val passiveSummary = assertNotNull(bobPassiveRepo.sharesSummary(bobPassiveRoom))
        assertFalse(passiveSummary.canAskToBeRepaired, "passive sibling must not offer retry while target leader is active")
        assertTrue(passiveSummary.isPassiveDevice)
        val passiveEventsBefore = bobPassive.db.marmotInnerEventDao().getByChatRoomAndKinds(group.roomId, ShareRepairEvents.ALL.toList()).size
        val passiveError = bobPassiveRepo.askToBeRepaired(bobPassiveRoom)
        assertNotNull(passiveError, "passive sibling must be refused by askToBeRepaired")
        assertEquals(ShareRepairStage.COLLECTING, bobPassive.db.shareRepairDao().getSessionById(session1.id, bobPassive.owner)?.stage)
        assertEquals(
            passiveEventsBefore,
            bobPassive.db.marmotInnerEventDao().getByChatRoomAndKinds(group.roomId, ShareRepairEvents.ALL.toList()).size,
            "passive sibling must not emit any repair wire event",
        )

        // 5. Target leader is NOT wedged by !repairing: sharesSummary exposes canAskToBeRepaired == true,
        //    and askToBeRepaired abandons stalled session1 locally before opening fresh session2!
        val leaderSummaryWhileStalled = assertNotNull(bobLeaderRepo.sharesSummary(bobLeaderRoom))
        assertTrue(leaderSummaryWhileStalled.canAskToBeRepaired, "target leader must be able to retry a stalled ShareRepair")
        assertFalse(leaderSummaryWhileStalled.isPassiveDevice)
        assertNull(bobLeaderRepo.askToBeRepaired(bobLeaderRoom))
        assertEquals(
            ShareRepairStage.FAILED,
            bobLeader.db.shareRepairDao().getSessionById(session1.id, bobLeader.owner)?.stage,
            "askToBeRepaired must abandon the target leader's stalled session before starting a retry",
        )
        val session2 = bobLeader.db.shareRepairDao().getSessionsForKey(group.ceremonyId, bobLeader.owner)
            .single { it.id != session1.id }
        assertEquals(ShareRepairStage.COLLECTING, session2.stage)

        // 6. Surviving helpers (dave, aliceSurvivor, carol) receive session2, approve, and complete the repair!
        pumpMarmotCeremonies(survivingNodes, group.roomId)
        val survivorSession2 = assertNotNull(aliceSurvivor.db.shareRepairDao().getSessionById(session2.id, aliceSurvivor.owner))
        assertTrue(
            ShareRepairManager.isAwaitingApproval(aliceSurvivor.db, survivorSession2),
            "surviving helper must be able to approve the fresh retry session",
        )
        ShareRepairManager.approve(daveDb, daveRoom, session2.id, dave.pubKey.toHexKey(), dave.privKey!!)
        ShareRepairManager.approve(aliceSurvivor.db, aliceSurvivorRoom, session2.id, aliceSurvivor.owner, aliceSurvivor.hostKeySeed)
        ShareRepairManager.approve(carolDb, carolRoom, session2.id, carol.pubKey.toHexKey(), carol.privKey!!)
        pumpMarmotCeremonies(survivingNodes, group.roomId)

        assertEquals(ShareRepairStage.COMPLETE, bobLeader.db.shareRepairDao().getSessionById(session2.id, bobLeader.owner)?.stage)
        assertNotNull(
            bobLeader.db.keyShareDao().getGeneration(group.ceremonyId, bobLeader.owner, 1)?.secretShare,
            "target leader must hold the repaired generation-1 secret share",
        )
        assertFalse(
            assertNotNull(bobLeaderRepo.sharesSummary(bobLeaderRoom)).canAskToBeRepaired,
            "canAskToBeRepaired must clear once the target share is LIVE and held",
        )
        // Verified DONE(session2) also cleanly retires superseded session1 on peers and passive target sibling.
        assertEquals(ShareRepairStage.FAILED, daveDb.shareRepairDao().getSessionById(session1.id, dave.pubKey.toHexKey())?.stage)
        assertEquals(ShareRepairStage.FAILED, carolDb.shareRepairDao().getSessionById(session1.id, carol.pubKey.toHexKey())?.stage)
        assertEquals(ShareRepairStage.FAILED, bobPassive.db.shareRepairDao().getSessionById(session1.id, bobPassive.owner)?.stage)
    }
}
