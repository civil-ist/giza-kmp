package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.withWriteTransaction
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.WelcomeResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.deviceGroup.DeviceHeartbeat
import com.vitorpamplona.marmot.features.deviceGroup.GapFillClaim
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupKinds
import com.vitorpamplona.marmot.features.deviceGroup.SiblingWelcome
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.LocalOutboundGate
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.mls.crypto.MlsCryptoProvider
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.group.RetainedEpochSecrets
import com.vitorpamplona.mls.messages.KeyPackageBundleCodec
import com.vitorpamplona.mls.schedule.KeySchedule
import com.vitorpamplona.mls.schedule.SecretTree
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.dao.currentProfileKeyPackageEventFor
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.MarmotSenderRatchet
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.security.DatabaseSecretKeySource
import mobi.giza.compose.security.DatabaseStateRollbackException
import okio.Path.Companion.toPath

@OptIn(ExperimentalEncodingApi::class)
class SiblingRoomMaterializerAndAccountDevicesJvmTest {
    private val databases = mutableListOf<GizaDatabase>()

    /** The scopes of [Device] engines no test passed one for: joined before their databases close. */
    private val engineScopes = mutableListOf<CoroutineScope>()

    /**
     * Also called before a test deletes the directory a file-backed [Device] keeps its database in.
     * A database still open there runs Room's invalidation refresh after its next write, and the
     * file hardening on that refresh's commit puts the deleted directory back -- or, caught halfway
     * through `deleteRecursively`, throws into whichever `runTest` comes next. `close()` waits out a
     * refresh already running and cancels one still queued (RoomCloseBeforeDeleteJvmTest).
     */
    @AfterTest
    fun closeDatabases() {
        runBlocking { engineScopes.forEach { it.cancelAndJoin() } }
        engineScopes.clear()
        databases.forEach { it.close() }
        databases.clear()
    }

    private inner class Device(
        val keys: KeyPair = KeyPair(),
        var now: Long = 1_800_000_000L,
        dbDir: File? = null,
        engineScope: CoroutineScope? = null,
    ) {
        val db: GizaDatabase = if (dbDir != null) {
            getRoomDatabase(
                builder = Room.databaseBuilder<GizaDatabase>(name = File(dbDir, "aux.db").absolutePath),
                secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(dbDir.absolutePath.toPath()),
            )
        } else {
            getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        }.also { databases += it }
        private val ownEngineScope: CoroutineScope? =
            if (engineScope == null) CoroutineScope(SupervisorJob() + Dispatchers.Default).also { engineScopes += it } else null
        val owner: HexKey = keys.pubKey.toHexKey()
        val acked = mutableListOf<Event>()
        lateinit var manager: MarmotManager
            private set
        private var activeCheck: () -> Boolean = { true }
        val stores: DeviceGroupStores = DeviceGroupStores(db, owner) { activeCheck() }
        val engine: MarmotEngine = run {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = stores,
                factory = { dbInstance ->
                    var selfEngine: MarmotEngine? = null
                    activeCheck = { selfEngine?.isActive ?: true }
                    val constructorScope = engineScope ?: checkNotNull(ownEngineScope)
                    MarmotEngine(
                        database = dbInstance,
                        scope = constructorScope,
                        deviceStores = stores,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = NostrSignerInternal(keys),
                                store = store,
                                messageStore = null,
                                keyPackageStore = stores.keyPackageRotation,
                                publisher = MarmotPublisher { event, _ ->
                                    acked += event
                                    true
                                },
                                publishObligationStore = obligations,
                                scope = null,
                                deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                            ).also { manager = it }
                        },
                    ).also { selfEngine = it }
                },
            )
            db.marmotEngine
        }
        val router = DeviceGroupRouter(engine, db, manager.publisher, stores) { now }
        val chatRepository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Default))
        val marmotRepository = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

        /** Joins this device's own engine scope, then closes its database: `db.close()` alone races the engine. */
        suspend fun close() {
            ownEngineScope?.cancelAndJoin()
            db.close()
        }

        suspend fun boot(name: String = "Device") {
            val profileEventId = owner.take(32).padEnd(64, 'c')
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = profileEventId,
                    pubKey = owner,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                ),
            )
            db.profileDao().upsert(
                Profile(publicKey = owner, userName = name, nostrEventId = profileEventId),
            )
            engine.ensureRestored()
            router.refresh()
        }
    }

    private suspend fun seedPeerKeyPackage(
        targetDb: GizaDatabase,
        peerKeyPair: KeyPair,
        supportedComponents: List<Int> = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        name: String = "Peer",
    ): MarmotKeyPackage {
        val peerHex = peerKeyPair.pubKey.toHexKey()
        val profileEventId = peerHex.take(32).padEnd(64, 'd')
        targetDb.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = peerHex,
                kind = 0,
                tags = emptyArray(),
                content = """{"name":"$name"}""",
                sig = "0".repeat(128),
            ),
        )
        targetDb.profileDao().upsert(
            Profile(publicKey = peerHex, displayName = name, userName = name, nostrEventId = profileEventId),
        )
        val kpEvent = if (supportedComponents == GIZA_ORDINARY_SUPPORTED_COMPONENTS) {
            currentProfileKeyPackageEventFor(peerKeyPair).first
        } else {
            val signer = NostrSignerInternal(peerKeyPair)
            val bundle = CurrentProfileGroupFactory.createKeyPackage(
                signer = signer,
                supportedComponents = supportedComponents,
            )
            val template = KeyPackageEvent.buildCurrentProfileFrom(
                keyPackage = bundle.keyPackage,
                dTagSlot = KeyPackageUtils.generateRandomDTag(),
                clientName = "test",
            )
            NostrSignerSync(peerKeyPair).sign(template)
        }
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
        val raw = Base64.decode(kpEvent.content)
        val tlsBytes = KeyPackageUtils.decodeKeyPackage(raw).toTlsBytes()
        return MarmotKeyPackage(
            id = kpEvent.id,
            publicKey = peerHex,
            tlsEncodedMarmotKeyPackage = tlsBytes,
            profile = MarmotProfile.CURRENT.wireName,
        ).also { targetDb.marmotKeyPackageDao().upsert(it) }
    }

    private suspend fun recordDeviceKp(target: Device, event: KeyPackageEvent) {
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
        val raw = Base64.decode(event.content)
        val tls = KeyPackageUtils.decodeKeyPackage(raw).toTlsBytes()
        target.db.marmotKeyPackageDao().upsert(
            MarmotKeyPackage(
                id = event.id,
                publicKey = target.owner,
                tlsEncodedMarmotKeyPackage = tls,
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
    }

    private suspend fun pairDevicesOverSas(a: Device, b: Device, label: String = "Desktop") {
        val sessionId = b.router.startPairing()
        recordDeviceKp(a, b.acked.filterIsInstance<KeyPackageEvent>().last())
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
        assertTrue(b.router.refresh())
        b.router.completePendingFirstCommit()
        val firstCommit = b.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(a.router.onGroupEvent(firstCommit))
        assertTrue(b.router.state.value.isLinked)
        assertTrue(a.router.state.value.isLinked)
    }

    @Test
    fun siblingRoomMaterializerCreatesReanchorsDeduplicatesIsIdempotentAndFailsClosed() = runBlocking<Unit> {
        val creator = KeyPair()
        val ownerHex = creator.pubKey.toHexKey()
        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }

        // Seed a stale genesis placeholder profile for peer to verify reanchoring.
        val oldAnchorId = "a".repeat(64)
        db.nostrEventDao().insert(
            NostrEvent(
                id = oldAnchorId,
                pubKey = "0".repeat(64),
                kind = -1,
                tags = emptyArray(),
                content = "{}",
                sig = "",
                createdAt = GENESIS_AT,
            ),
        )
        db.profileDao().insertPlaceholderProfile(
            Profile(
                displayName = "OLD",
                publicKey = peerHex,
                createdAt = GENESIS_AT,
                nostrEventId = oldAnchorId,
            ),
        )

        val roomId = "7".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = creator,
            roomId = roomId,
            name = "Sibling Room",
            description = "Ordinary room for sibling materialization",
            adminPublicKeys = listOf(ownerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val peerKp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer))
        created.group.addMember(peerKp.keyPackage.toTlsBytes())
        val stateBytes = created.group.saveState().encodeTls()

        assertTrue(
            SiblingRoomMaterializer.materialize(
                database = db,
                ownerPublicKey = ownerHex,
                routingId = created.routingId,
                stateBytes = stateBytes,
            ),
        )

        val room = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(ownerHex, room.chatRoom.userPublicKey)
        assertEquals("Sibling Room", room.chatRoom.subject)
        assertEquals(created.routingId, room.routingId)
        assertEquals(setOf(ownerHex, peerHex), room.localParticipants.map { it.participant.participantPublicKey }.toSet())
        assertTrue(room.localParticipants.single { it.participant.participantPublicKey == ownerHex }.participant.adminAt != null)

        val reanchoredPeer = assertNotNull(db.profileDao().getProfileByPublicKey(peerHex))
        assertEquals(GENESIS_AT, reanchoredPeer.createdAt)
        assertNotEquals(oldAnchorId, reanchoredPeer.nostrEventId)
        val anchorEvent = assertNotNull(db.nostrEventDao().getNostrEventById(reanchoredPeer.nostrEventId!!))
        assertEquals(
            anchorEvent.id,
            EventHasher.hashId(
                pubKey = anchorEvent.pubKey,
                createdAt = anchorEvent.createdAt.epochSeconds,
                kind = anchorEvent.kind,
                tags = anchorEvent.tags,
                content = anchorEvent.content,
            ),
        )
        assertTrue(db.negentropySynchronizeRequestDao().getAll().isNotEmpty())
        assertTrue(db.synchronizeNostrEventRequestDao().getAll().isNotEmpty())

        // Idempotent re-materialization on the same branch/epoch succeeds without duplicating rows,
        // while unverified higher-epoch replacement against an already-active room is refused.
        assertTrue(
            SiblingRoomMaterializer.materialize(
                database = db,
                ownerPublicKey = ownerHex,
                routingId = created.routingId,
                stateBytes = stateBytes,
            ),
        )
        created.group.commit()
        val updatedStateBytes = created.group.saveState().encodeTls()
        assertFalse(
            SiblingRoomMaterializer.materialize(
                database = db,
                ownerPublicKey = ownerHex,
                routingId = created.routingId,
                stateBytes = updatedStateBytes,
            ),
        )
        val reloaded = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(2, reloaded.localParticipants.size)
        assertEquals(stateBytes.toHex(), reloaded.chatRoom.mlsGroupState)

        // Fail-closed 1: hidden device group MLS state (0x800e) is refused.
        val devNode = Device(creator).also { it.boot() }
        val devB = Device(creator).also { it.boot() }
        pairDevicesOverSas(devNode, devB)
        val deviceGroupId = devNode.stores.mls.listGroups().single()
        val deviceState = assertNotNull(devNode.stores.mls.load(deviceGroupId))
        assertTrue(SiblingRoomMaterializer.isDeviceGroupMlsState(deviceState))
        assertFalse(SiblingRoomMaterializer.materialize(db, ownerHex, deviceGroupId, deviceState))

        // Fail-closed 2: legacy MLS group is refused.
        val legacyRoomId = "6".repeat(64)
        val legacy = MarmotGroupFactory.create(
            creator = creator,
            roomId = legacyRoomId,
            name = "Legacy",
            description = null,
            adminPublicKeys = listOf(ownerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.LEGACY,
        )
        assertFalse(
            SiblingRoomMaterializer.materialize(
                db,
                ownerHex,
                legacy.routingId,
                legacy.group.saveState().encodeTls(),
            ),
        )
        assertNull(db.chatRoomDao().findChatRoomById(legacyRoomId))

        // Fail-closed 3: routing id mismatch is refused.
        assertFalse(
            SiblingRoomMaterializer.materialize(
                db,
                ownerHex,
                routingId = "0".repeat(64),
                stateBytes = updatedStateBytes,
            ),
        )

        // Fail-closed 4: confederation group id is refused.
        val confId = "9".repeat(64)
        val confGroup = MarmotGroupFactory.create(
            creator = creator,
            roomId = confId,
            name = "Confederation",
            description = null,
            adminPublicKeys = listOf(ownerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        db.confederationCeremonyDao().upsertConfederation(
            Confederation(
                id = confId,
                publicKey = confId,
                proposalId = "1".repeat(64),
                ceremonyId = "cer-1",
                name = "Confederation",
                roster = "{}",
                keyState = "00",
                genesis = "00",
                configSeq = 0L,
                rosterHash = "2".repeat(64),
                keyStateHash = "3".repeat(64),
                recoveryPackages = "{}",
            ),
        )
        assertFalse(
            SiblingRoomMaterializer.materialize(
                db,
                ownerHex,
                confGroup.routingId,
                confGroup.group.saveState().encodeTls(),
            ),
        )
        assertNull(db.chatRoomDao().findChatRoomById(confId))

        // Fail-closed 5: room owned by a different profile is refused.
        assertFalse(
            SiblingRoomMaterializer.materialize(
                db,
                ownerPublicKey = peerHex,
                routingId = created.routingId,
                stateBytes = updatedStateBytes,
            ),
        )
    }

    @Test
    fun routedMlsGroupStateStoreRoutesDevicesAndEnforcesFailClosedRoomMaterialization() = runBlocking<Unit> {
        val account = KeyPair()
        val devA = Device(account).also { it.boot() }
        val devB = Device(account).also { it.boot() }
        pairDevicesOverSas(devA, devB)

        val deviceGroupId = devA.stores.mls.listGroups().single()
        val deviceState = assertNotNull(devA.stores.mls.load(deviceGroupId))
        val target = Device(account).also { it.boot() }

        var materializerCalls = 0
        val routedWithSuccess = RoutedMlsGroupStateStore(
            database = target.db,
            ownerPublicKey = target.owner,
            rooms = RoomMlsGroupStateStore(target.db) { true },
            devices = target.stores.mls,
            active = { true },
            onMaterializeJoinedRoom = { routingId, stateBytes ->
                materializerCalls += 1
                SiblingRoomMaterializer.materialize(target.db, target.owner, routingId, stateBytes)
            },
        )

        // Device group routes to devices without invoking materializer.
        routedWithSuccess.save(deviceGroupId, deviceState)
        assertEquals(0, materializerCalls)
        assertEquals(listOf(deviceGroupId), target.stores.mls.listGroups())

        // Ordinary joined room triggers materializer and lands in ChatRoom without touching hidden store.
        val peer = KeyPair()
        val ordinaryRoomId = "5".repeat(64)
        val ordinary = MarmotGroupFactory.create(
            creator = peer,
            roomId = ordinaryRoomId,
            name = "Joined via Welcome",
            description = null,
            adminPublicKeys = listOf(peer.pubKey.toHexKey()),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val joinerKp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(account))
        ordinary.group.addMember(joinerKp.keyPackage.toTlsBytes())
        val ordinaryState = ordinary.group.saveState().encodeTls()

        routedWithSuccess.save(ordinary.routingId, ordinaryState)
        assertEquals(1, materializerCalls)
        assertNotNull(target.db.chatRoomDao().findChatRoomById(ordinaryRoomId))
        assertNull(target.db.marmotDeviceGroupStateDao().get(target.owner, ordinary.routingId))
        assertNotNull(routedWithSuccess.load(ordinary.routingId))

        // Fail-closed 1: materializer returns false -> throws IllegalStateException.
        val unmaterializedId = "4".repeat(64)
        val routedReturningFalse = RoutedMlsGroupStateStore(
            database = target.db,
            ownerPublicKey = target.owner,
            rooms = RoomMlsGroupStateStore(target.db) { true },
            devices = target.stores.mls,
            active = { true },
            onMaterializeJoinedRoom = { _, _ -> false },
        )
        assertFailsWith<IllegalStateException> {
            routedReturningFalse.save(unmaterializedId, ordinaryState)
        }
        assertNull(target.db.marmotDeviceGroupStateDao().get(target.owner, unmaterializedId))

        // Fail-closed 2: callback returns true without persisting a ChatRoom row -> still throws.
        val routedLying = RoutedMlsGroupStateStore(
            database = target.db,
            ownerPublicKey = target.owner,
            rooms = RoomMlsGroupStateStore(target.db) { true },
            devices = target.stores.mls,
            active = { true },
            onMaterializeJoinedRoom = { _, _ -> true },
        )
        assertFailsWith<IllegalStateException> {
            routedLying.save(unmaterializedId, ordinaryState)
        }
        assertNull(target.db.marmotDeviceGroupStateDao().get(target.owner, unmaterializedId))
    }

    @Test
    fun ordinaryRoomsKeep0x800dAndDeviceTagsCarry0x8014AndAutoRequire0x800dOnCompatibleFoundingAdd() =
        runBlocking<Unit> {
            val account = KeyPair()
            val devA = Device(account).also { it.boot() }
            val devB = Device(account).also { it.boot() }
            pairDevicesOverSas(devA, devB)

            // Confirm active MarmotManager includes 0x8014 in its raw list (from CurrentProfileGroupFactory),
            // proving ordinary creation must filter 0x8014 back out!
            assertTrue(AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1 in devA.manager.supportedComponents)

            // 1. DM creation with a 0x800d-capable peer excludes 0x8014, keeps 0x800f device tag, and requires 0x800d.
            val carol = KeyPair()
            val carolHex = carol.pubKey.toHexKey()
            val carolKp = seedPeerKeyPackage(devA.db, carol)
            val dmRoomId = devA.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "DM Sync Room",
                creator = account,
                peerPublicKey = carolHex,
                peerKeyPackage = carolKp,
            )
            val dmRoom = assertNotNull(devA.db.chatRoomDao().findChatRoomById(dmRoomId))
            val dmGroup = assertNotNull(devA.engine.groupFor(dmRoom.routingId))
            val dmLeafDict = assertNotNull(
                AppDataDictionary.fromExtensions(dmGroup.view().leafNode(dmGroup.view().myLeafIndex)!!.extensions),
            )
            val dmLeafComponents = ComponentsList.supportedOrRequired(dmLeafDict)
            // Ordinary rooms take kind 442 Welcomes (docs/post-quantum-ciphersuites.md, Phase 5).
            assertTrue(AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1 in dmLeafComponents)
            assertTrue(AccountDevicesV1.COMPONENT_ID in dmLeafComponents)
            assertTrue(dmLeafDict.contains(AppComponentIds.DEVICE_TAG_V1))
            assertTrue(AccountDevicesV1.isRequired(dmGroup.view().extensions))

            // 2. Multi-member MarmotGroupCreation with compatible peer excludes 0x8014, keeps 0x800f, requires 0x800d.
            val groupId = RandomInstance.bytes(32).toHexKey()
            val outcome = MarmotGroupCreation.create(
                database = devA.db,
                chatRepository = devA.chatRepository,
                groupId = groupId,
                name = "Keyed Sync Group",
                purpose = "Sync test",
                adminPublicKeys = setOf(devA.owner, carolHex),
                minimumAdmins = 1,
                userPublicKey = devA.owner,
                keyPair = account,
                profile = MarmotProfile.CURRENT,
            )
            assertTrue(outcome is MarmotGroupCreation.Outcome.Created)
            val createdRoom = outcome.room
            val createdGroup = assertNotNull(devA.engine.groupFor(createdRoom.routingId))
            val groupLeafDict = assertNotNull(
                AppDataDictionary.fromExtensions(
                    createdGroup.view().leafNode(createdGroup.view().myLeafIndex)!!.extensions,
                ),
            )
            val groupLeafComponents = ComponentsList.supportedOrRequired(groupLeafDict)
            // Ordinary rooms take kind 442 Welcomes (docs/post-quantum-ciphersuites.md, Phase 5).
            assertTrue(AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1 in groupLeafComponents)
            assertTrue(AccountDevicesV1.COMPONENT_ID in groupLeafComponents)
            assertTrue(groupLeafDict.contains(AppComponentIds.DEVICE_TAG_V1))
            assertTrue(AccountDevicesV1.isRequired(createdGroup.view().extensions))

            // 3. Founding DM with a peer whose KeyPackage omits 0x800d does NOT require 0x800d.
            val dave = KeyPair()
            val daveHex = dave.pubKey.toHexKey()
            val noAccountDevicesComponents =
                GIZA_ORDINARY_SUPPORTED_COMPONENTS - AccountDevicesV1.COMPONENT_ID
            val daveKp = seedPeerKeyPackage(devA.db, dave, supportedComponents = noAccountDevicesComponents)
            val nonSyncRoomId = devA.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "No 0x800d Peer Room",
                creator = account,
                peerPublicKey = daveHex,
                peerKeyPackage = daveKp,
            )
            val nonSyncRoom = assertNotNull(devA.db.chatRoomDao().findChatRoomById(nonSyncRoomId))
            val nonSyncGroup = assertNotNull(devA.engine.groupFor(nonSyncRoom.routingId))
            assertFalse(AccountDevicesV1.isRequired(nonSyncGroup.view().extensions))
            // Peer lacks 0x800d -> activation blocker is reported cleanly.
            assertEquals(
                MarmotGroupFactory.AccountDevicesBlocker.MEMBER_NOT_ADVERTISING,
                MarmotGroupFactory.accountDevicesActivationBlocker(nonSyncGroup),
            )
        }

    @Test
    fun welcomeRecoveryEvictsFailedMaterializationSoRedeliverySucceedsAndHonorsJoinTimestamp() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        var attempts = 0
        var isActive: () -> Boolean = { true }
        val stores = DeviceGroupStores(db, owner) { isActive() }
        lateinit var manager: MarmotManager
        db.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner,
            identityToken = stores,
            factory = { dbInstance ->
                var self: MarmotEngine? = null
                isActive = { self?.isActive ?: true }
                MarmotEngine(
                    database = dbInstance,
                    deviceStores = stores,
                    managerFactory = { store, obligations ->
                        (store as RoutedMlsGroupStateStore).beforeMaterializeForTest = {
                            attempts += 1
                            if (attempts == 1) {
                                throw IllegalStateException("transient materialization outage")
                            }
                        }
                        MarmotManager(
                            signer = NostrSignerInternal(account),
                            store = store,
                            messageStore = null,
                            keyPackageStore = stores.keyPackageRotation,
                            publisher = MarmotPublisher { _, _ -> true },
                            publishObligationStore = obligations,
                            deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                        ).also { manager = it }
                    },
                ).also { self = it }
            },
        )
        val engine = db.marmotEngine
        engine.ensureRestored()

        val peer = KeyPair()
        val roomId = "8".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = peer,
            roomId = roomId,
            name = "Retry Welcome Room",
            description = null,
            adminPublicKeys = listOf(peer.pubKey.toHexKey()),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val slot = KeyPackageUtils.generateRandomDTag()
        val kpBundle = manager.keyPackageRotationManager.generateCurrentProfileKeyPackage(
            signer = NostrSignerInternal(account),
            dTagSlot = slot,
        )
        val kpTemplate = KeyPackageEvent.buildCurrentProfileFrom(
            keyPackage = kpBundle.keyPackage,
            dTagSlot = slot,
            clientName = "test",
        )
        val kpEvent = NostrSignerSync(account).sign(kpTemplate)
        val commitResult = created.group.addMember(kpBundle.keyPackage.toTlsBytes())
        val welcomeBytes = assertNotNull(commitResult.welcomeBytes)
        val delayedWelcomeAt = Clock.System.now().epochSeconds - 600L
        val welcomeTemplate = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(welcomeBytes),
            keyPackageEventId = kpEvent.id,
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = created.routingId,
            createdAt = delayedWelcomeAt,
        )
        val welcomeEvent = NostrSignerSync(peer).sign(welcomeTemplate)

        // First delivery throws inside materialization -> must fail and evict from memory.
        val firstResult = engine.ingestWelcomeWithMaterializationRecovery(welcomeEvent)
        assertIs<MarmotIngestResult.Failure>(firstResult)
        assertFalse(created.routingId in engine.groupManager.activeGroupIds())
        assertNull(db.chatRoomDao().findChatRoomById(roomId))
        assertNull(db.marmotDeviceGroupStateDao().get(owner, created.routingId))
        assertTrue(db.negentropySynchronizeRequestDao().getAll().isEmpty())

        // Redelivery succeeds cleanly (no AlreadyInGroup/AlreadyJoined trap) and honors delayed Welcome timestamp.
        val secondResult = engine.ingestWelcomeWithMaterializationRecovery(welcomeEvent)
        assertIs<MarmotIngestResult.JoinedGroup>(secondResult)
        assertTrue(created.routingId in engine.groupManager.activeGroupIds())
        val materialized = assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(Instant.fromEpochSeconds(delayedWelcomeAt), materialized.chatRoom.joinedGroupAt)
        assertFalse(materialized.chatRoom.predatesMembership(Instant.fromEpochSeconds(delayedWelcomeAt + 30L)))
        assertTrue(db.negentropySynchronizeRequestDao().getAll().isNotEmpty())

        // Future-skewed Welcome timestamp clamps to now.
        val futurePeer = KeyPair()
        val futureRoomId = "f".repeat(64)
        val futureCreated = MarmotGroupFactory.create(
            creator = futurePeer,
            roomId = futureRoomId,
            name = "Future Skew",
            description = null,
            adminPublicKeys = listOf(futurePeer.pubKey.toHexKey()),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val joinerKp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(account))
        futureCreated.group.addMember(joinerKp.keyPackage.toTlsBytes())
        val beforeClamp = Clock.System.now()
        withContext(SiblingRoomMaterializer.JoinTimestampContext(Instant.fromEpochSeconds(beforeClamp.epochSeconds + 86_400L))) {
            assertTrue(
                SiblingRoomMaterializer.materialize(
                    database = db,
                    ownerPublicKey = owner,
                    routingId = futureCreated.routingId,
                    stateBytes = futureCreated.group.saveState().encodeTls(),
                ),
            )
        }
        val futureRoom = assertNotNull(db.chatRoomDao().findChatRoomById(futureRoomId))
        assertTrue(futureRoom.chatRoom.joinedGroupAt!! <= Clock.System.now())
    }

    @Test
    fun misfiledOrdinaryRoomsMigrateAtomicallyOnRestoreAndLiveSave() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val ratchet = OwnSenderRatchet(
            epoch = 2L,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x05 },
            handshakeSecret = ByteArray(32) { 0x11 },
            handshakeGeneration = 0,
            applicationSecret = ByteArray(32) { 0x22 },
            applicationGeneration = 4,
        ).encodeTls()
        val retained = TlsWriter().apply {
            putUint64(1L)
            putOpaqueVarInt(ByteArray(32) { 0x31 })
            putOpaqueVarInt(ByteArray(32) { 0x32 })
            putUint32(2L)
            putOpaqueVarInt(ByteArray(32) { 0x33 })
        }.toByteArray()
        assertNotNull(RetainedEpochSecrets.decodeTls(com.vitorpamplona.mls.codec.TlsReader(retained)))

        fun encodeRetainedBlob(entries: List<ByteArray>): ByteArray = TlsWriter().apply {
            putUint16(1)
            putUint32(entries.size.toLong())
            entries.forEach { putOpaque4(it) }
        }.toByteArray()

        // (a) Restore-time migration during ensureRestored() / preflightRecovery()
        val devA = Device(account)
        val roomIdA = "a".repeat(64)
        val createdA = MarmotGroupFactory.create(
            creator = account,
            roomId = roomIdA,
            name = "Misfiled Restore",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val stateA = createdA.group.saveState().encodeTls()
        devA.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = createdA.routingId,
                state = stateA,
                senderRatchet = ratchet,
            ),
        )
        devA.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = "retained_epochs:${createdA.routingId}",
                bytes = encodeRetainedBlob(listOf(retained)),
            ),
        )

        devA.boot()

        assertNull(devA.db.marmotDeviceGroupStateDao().get(owner, createdA.routingId))
        assertNull(devA.db.marmotDeviceGroupBlobDao().get(owner, "retained_epochs:${createdA.routingId}"))
        val migratedRoomA = assertNotNull(devA.db.chatRoomDao().findChatRoomById(roomIdA))
        assertEquals(GENESIS_AT, migratedRoomA.chatRoom.joinedGroupAt)
        assertEquals(stateA.toHex(), migratedRoomA.chatRoom.mlsGroupState)
        assertContentEquals(ratchet, devA.db.marmotSenderRatchetDao().forChatRoomId(roomIdA)?.record)
        assertEquals(1, devA.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomIdA).size)
        assertNotNull(devA.engine.groupFor(createdA.routingId))

        // (b) Live RoutedMlsGroupStateStore.save migration
        val devB = Device(account).also { it.boot() }
        val roomIdB = "b".repeat(64)
        val createdB = MarmotGroupFactory.create(
            creator = account,
            roomId = roomIdB,
            name = "Misfiled Live Save",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val stateB = createdB.group.saveState().encodeTls()
        devB.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = createdB.routingId,
                state = stateB,
                senderRatchet = ratchet,
            ),
        )
        devB.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = "retained_epochs:${createdB.routingId}",
                bytes = encodeRetainedBlob(listOf(retained)),
            ),
        )

        createdB.group.commit()
        val updatedStateB = createdB.group.saveState().encodeTls()
        devB.engine.store.save(createdB.routingId, updatedStateB)

        assertNull(devB.db.marmotDeviceGroupStateDao().get(owner, createdB.routingId))
        assertNull(devB.db.marmotDeviceGroupBlobDao().get(owner, "retained_epochs:${createdB.routingId}"))
        val migratedRoomB = assertNotNull(devB.db.chatRoomDao().findChatRoomById(roomIdB))
        assertEquals(GENESIS_AT, migratedRoomB.chatRoom.joinedGroupAt)
        assertEquals(updatedStateB.toHex(), migratedRoomB.chatRoom.mlsGroupState)
        assertContentEquals(ratchet, devB.db.marmotSenderRatchetDao().forChatRoomId(roomIdB)?.record)
        assertEquals(1, devB.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomIdB).size)
    }

    @Test
    fun siblingReinviteReopensLeftRoomAndRefreshesParticipantsAtomically() = runBlocking<Unit> {
        val creator = KeyPair()
        val owner = creator.pubKey.toHexKey()
        val returningPeer = KeyPair()
        val returningHex = returningPeer.pubKey.toHexKey()
        val departedPeer = KeyPair()
        val departedHex = departedPeer.pubKey.toHexKey()
        val dev = Device(creator).also { it.boot() }

        val roomId = "c".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = creator,
            roomId = roomId,
            name = "Reopen Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val returningKp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(returningPeer))
        created.group.addMember(returningKp.keyPackage.toTlsBytes())
        val updatedState = created.group.saveState().encodeTls()

        // Seed room as previously left/soft-deleted with a stale departed member and soft-deleted returning member.
        val nowEpoch = Clock.System.now().epochSeconds
        val pastTime = Instant.fromEpochSeconds(nowEpoch - 3600)
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Old Name",
                description = null,
                mlsGroupState = null,
                leftGroupAt = pastTime,
                deletedAt = pastTime,
                joinedGroupAt = pastTime,
                createdAt = pastTime,
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(created.routingId, roomId))
        val anchorId = "d".repeat(64)
        dev.db.nostrEventDao().insert(
            NostrEvent(
                id = anchorId,
                pubKey = "0".repeat(64),
                kind = -1,
                tags = emptyArray(),
                content = "{}",
                sig = "",
                createdAt = GENESIS_AT,
            ),
        )
        dev.db.profileDao().insertPlaceholderProfile(Profile(returningHex, displayName = "R", createdAt = GENESIS_AT, nostrEventId = anchorId))
        dev.db.profileDao().insertPlaceholderProfile(Profile(departedHex, displayName = "D", createdAt = GENESIS_AT, nostrEventId = anchorId))
        dev.db.participantDao().upsert(
            listOf(
                Participant(participantPublicKey = owner, chatRoomId = roomId, relayHint = null, adminAt = pastTime),
                Participant(participantPublicKey = returningHex, chatRoomId = roomId, relayHint = null, deletedAt = pastTime),
                Participant(participantPublicKey = departedHex, chatRoomId = roomId, relayHint = null),
            ),
        )

        val reopenAt = Instant.fromEpochSeconds(nowEpoch - 60)
        withContext(SiblingRoomMaterializer.JoinTimestampContext(reopenAt)) {
            dev.engine.store.save(created.routingId, updatedState)
        }

        val reopened = assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId))
        assertNull(reopened.chatRoom.leftGroupAt)
        assertNull(reopened.chatRoom.deletedAt)
        assertEquals(reopenAt, reopened.chatRoom.joinedGroupAt)
        assertEquals("Reopen Room", reopened.chatRoom.subject)
        assertTrue(dev.db.chatRoomDao().getChatRoomIdsWithMlsState().contains(roomId))
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, created.routingId))

        val participants = dev.db.participantDao().findParticipantsByChatRoomId(roomId)
        val returningRow = participants.single { it.participantPublicKey == returningHex }
        val departedRow = participants.single { it.participantPublicKey == departedHex }
        assertNull(returningRow.deletedAt)
        assertNotNull(departedRow.deletedAt)
    }

    @Test
    fun compatibleFoundingAddRejectsForbidden0x800dEntryAndColdUnrestoredEngineStamps0x800f() = runBlocking<Unit> {
        val account = KeyPair()
        val dir = Files.createTempDirectory("room-prep-cold").toFile()
        val coldDir = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), coldDir)
        try {
            val a = Device(account, dbDir = coldDir).also { it.boot() }
            val b = Device(account).also { it.boot() }
            pairDevicesOverSas(a, b)

            // 1. Peer KeyPackage advertising 0x800d PLUS a forbidden 0x800d AppDataDictionary entry fails closed.
            val mallory = KeyPair()
            val malloryHex = mallory.pubKey.toHexKey()
            val badKpBundle = CurrentProfileGroupFactory.createKeyPackage(
                signer = NostrSignerInternal(mallory),
                lastResort = true,
                ciphersuite = MlsCiphersuite.DEFAULT,
                supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
                joinsFromTreeReference = false,
                welcomeWrapKey = null,
            ) { _ ->
                listOf(ComponentData(AccountDevicesV1.COMPONENT_ID, byteArrayOf(0x01)))
            }
            val badTemplate = KeyPackageEvent.buildCurrentProfileFrom(
                keyPackage = badKpBundle.keyPackage,
                dTagSlot = KeyPackageUtils.generateRandomDTag(),
                clientName = "test",
            )
            val badKpEvent = NostrSignerSync(mallory).sign(badTemplate)
            a.db.nostrEventDao().upsert(
                NostrEvent(
                    id = badKpEvent.id,
                    pubKey = malloryHex,
                    kind = badKpEvent.kind,
                    tags = badKpEvent.tags,
                    content = badKpEvent.content,
                    sig = badKpEvent.sig,
                    createdAt = Instant.fromEpochSeconds(badKpEvent.createdAt),
                ),
            )
            a.db.profileDao().upsert(
                Profile(publicKey = malloryHex, userName = "Mallory", nostrEventId = badKpEvent.id),
            )
            val badKpRow = MarmotKeyPackage(
                id = badKpEvent.id,
                publicKey = malloryHex,
                tlsEncodedMarmotKeyPackage = badKpBundle.keyPackage.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            )
            a.db.marmotKeyPackageDao().upsert(badKpRow)

            assertFailsWith<IllegalStateException> {
                a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                    name = "Forbidden 0x800d Data",
                    creator = account,
                    peerPublicKey = malloryHex,
                    peerKeyPackage = badKpRow,
                )
            }

            // 2. Cold reopened engine that has NOT called ensureRestored() yet still stamps 0x800f device tag!
            val carol = KeyPair()
            val carolHex = carol.pubKey.toHexKey()
            a.close()
            databases.remove(a.db)

            val coldReopened = Device(account, dbDir = coldDir)
            // Note: coldReopened.boot() / ensureRestored() NOT called explicitly before DM creation!
            val carolKp = seedPeerKeyPackage(coldReopened.db, carol)
            val dmRoomId = coldReopened.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Cold Unrestored DM",
                creator = account,
                peerPublicKey = carolHex,
                peerKeyPackage = carolKp,
            )
            val dmRoom = assertNotNull(coldReopened.db.chatRoomDao().findChatRoomById(dmRoomId))
            val dmGroup = assertNotNull(coldReopened.engine.groupFor(dmRoom.routingId))
            val leafDict = assertNotNull(
                AppDataDictionary.fromExtensions(dmGroup.view().leafNode(dmGroup.view().myLeafIndex)!!.extensions),
            )
            assertTrue(leafDict.contains(AppComponentIds.DEVICE_TAG_V1))
            // Ordinary rooms take kind 442 Welcomes (docs/post-quantum-ciphersuites.md, Phase 5).
            assertTrue(AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1 in ComponentsList.supportedOrRequired(leafDict))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    private suspend fun seedOwnerProfile(db: GizaDatabase, owner: HexKey, name: String) {
        val profileEventId = owner.take(32).padEnd(64, 'c')
        db.nostrEventDao().upsert(
            NostrEvent(
                id = profileEventId,
                pubKey = owner,
                kind = 0,
                tags = emptyArray(),
                content = "{}",
                sig = "0".repeat(128),
            ),
        )
        db.profileDao().upsert(Profile(publicKey = owner, userName = name, nostrEventId = profileEventId))
    }

    @Test
    fun crossProfileCollisionEvictsFailedJoinWithoutTouchingOtherProfileAndSoftDeletedReopenPreservesMetadata() =
        runBlocking<Unit> {
            val sharedDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
            val profileA = KeyPair()
            val ownerA = profileA.pubKey.toHexKey()
            val profileB = KeyPair()
            val ownerB = profileB.pubKey.toHexKey()
            val peer = KeyPair()
            val peerHex = peer.pubKey.toHexKey()
            seedOwnerProfile(sharedDb, ownerA, "Profile A")
            seedOwnerProfile(sharedDb, ownerB, "Profile B")

            // Boot Profile B on sharedDb first, then seed Profile A's active room claiming the same roomId/routingId.
            val storesB = DeviceGroupStores(sharedDb, ownerB) { true }
            lateinit var managerB: MarmotManager
            sharedDb.prepareMarmotEngineForIdentity(
                deviceGroupOwner = ownerB,
                identityToken = storesB,
                factory = { dbInstance ->
                    MarmotEngine(
                        database = dbInstance,
                        deviceStores = storesB,
                        managerFactory = { store, obligations ->
                            MarmotManager(
                                signer = NostrSignerInternal(profileB),
                                store = store,
                                messageStore = null,
                                keyPackageStore = storesB.keyPackageRotation,
                                publisher = MarmotPublisher { _, _ -> true },
                                publishObligationStore = obligations,
                                deviceGroupConfig = storesB.config(listOf("wss://relay.invalid")),
                            ).also { managerB = it }
                        },
                    )
                },
            )
            val engineB = sharedDb.marmotEngine
            engineB.ensureRestored()

            val activeRoomId = "2".repeat(64)
            val createdA = MarmotGroupFactory.create(
                creator = peer,
                roomId = activeRoomId,
                name = "Profile A Active",
                description = null,
                adminPublicKeys = listOf(peerHex),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val kpA = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(profileA))
            createdA.group.addMember(kpA.keyPackage.toTlsBytes())
            val stateHexA = createdA.group.saveState().encodeTls().toHex()
            sharedDb.chatRoomDao().upsert(
                ChatRoom(
                    id = activeRoomId,
                    userPublicKey = ownerA,
                    subject = "Profile A Active",
                    description = null,
                    mlsGroupState = stateHexA,
                    joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
                    createdAt = Instant.fromEpochSeconds(1_700_000_000L),
                ),
            )
            sharedDb.marmotRoutingDao().upsert(MarmotRouting(createdA.routingId, activeRoomId))

            val slotB = KeyPackageUtils.generateRandomDTag()
            val kpB = managerB.keyPackageRotationManager.generateCurrentProfileKeyPackage(
                signer = NostrSignerInternal(profileB),
                dTagSlot = slotB,
            )
            val kpEventB = NostrSignerSync(profileB).sign(
                KeyPackageEvent.buildCurrentProfileFrom(kpB.keyPackage, slotB, "test"),
            )
            val welcomeBytesB = assertNotNull(createdA.group.addMember(kpB.keyPackage.toTlsBytes()).welcomeBytes)
            val welcomeB = NostrSignerSync(peer).sign(
                WelcomeEvent.build(
                    welcomeBase64 = Base64.encode(welcomeBytesB),
                    keyPackageEventId = kpEventB.id,
                    relays = Relays.DefaultDMRelayList,
                    nostrGroupId = createdA.routingId,
                    createdAt = Clock.System.now().epochSeconds - 120L,
                ),
            )

            val collisionResult = engineB.ingestWelcomeWithMaterializationRecovery(welcomeB)
            assertIs<MarmotIngestResult.Failure>(collisionResult)
            assertNull(engineB.groupManager.getGroup(createdA.routingId))
            assertFalse(createdA.routingId in engineB.groupManager.activeGroupIds())
            val preservedA = assertNotNull(sharedDb.chatRoomDao().findChatRoomById(activeRoomId))
            assertEquals(ownerA, preservedA.chatRoom.userPublicKey)
            assertEquals(stateHexA, preservedA.chatRoom.mlsGroupState)

            // Cross-profile refusal also holds when Profile A's colliding room is soft-deleted.
            val softDeletedOtherRoomId = "1".repeat(64)
            val createdOtherDeleted = MarmotGroupFactory.create(
                creator = peer,
                roomId = softDeletedOtherRoomId,
                name = "Profile A Soft Deleted",
                description = null,
                adminPublicKeys = listOf(peerHex),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val otherDeletedAt = Instant.fromEpochSeconds(1_650_002_000L)
            sharedDb.chatRoomDao().upsert(
                ChatRoom(
                    id = softDeletedOtherRoomId,
                    userPublicKey = ownerA,
                    subject = "Profile A Soft Deleted",
                    description = null,
                    mlsGroupState = null,
                    deletedAt = otherDeletedAt,
                    joinedGroupAt = Instant.fromEpochSeconds(1_650_000_000L),
                    createdAt = Instant.fromEpochSeconds(1_650_000_000L),
                ),
            )
            val slotBDeleted = KeyPackageUtils.generateRandomDTag()
            val kpBDeleted = managerB.keyPackageRotationManager.generateCurrentProfileKeyPackage(
                signer = NostrSignerInternal(profileB),
                dTagSlot = slotBDeleted,
            )
            val kpEventBDeleted = NostrSignerSync(profileB).sign(
                KeyPackageEvent.buildCurrentProfileFrom(kpBDeleted.keyPackage, slotBDeleted, "test"),
            )
            val welcomeOtherDeleted = NostrSignerSync(peer).sign(
                WelcomeEvent.build(
                    welcomeBase64 = Base64.encode(
                        assertNotNull(createdOtherDeleted.group.addMember(kpBDeleted.keyPackage.toTlsBytes()).welcomeBytes),
                    ),
                    keyPackageEventId = kpEventBDeleted.id,
                    relays = Relays.DefaultDMRelayList,
                    nostrGroupId = createdOtherDeleted.routingId,
                    createdAt = Clock.System.now().epochSeconds - 100L,
                ),
            )
            val deletedCollisionResult = engineB.ingestWelcomeWithMaterializationRecovery(welcomeOtherDeleted)
            assertIs<MarmotIngestResult.Failure>(deletedCollisionResult)
            assertNull(engineB.groupManager.getGroup(createdOtherDeleted.routingId))
            val untouchedSoftDeletedA = assertNotNull(sharedDb.chatRoomDao().getChatRoomByIdIncludingDeleted(softDeletedOtherRoomId))
            assertEquals(ownerA, untouchedSoftDeletedA.userPublicKey)
            assertEquals(otherDeletedAt, untouchedSoftDeletedA.deletedAt)

            // Same-profile reopen of a soft-deleted room preserves metadata (createdAt, notifications).
            val softDeletedRoomId = "3".repeat(64)
            val createdB2 = MarmotGroupFactory.create(
                creator = peer,
                roomId = softDeletedRoomId,
                name = "Soft Deleted Reopen",
                description = null,
                adminPublicKeys = listOf(peerHex),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val slotB2 = KeyPackageUtils.generateRandomDTag()
            val kpB2 = managerB.keyPackageRotationManager.generateCurrentProfileKeyPackage(
                signer = NostrSignerInternal(profileB),
                dTagSlot = slotB2,
            )
            val kpEventB2 = NostrSignerSync(profileB).sign(
                KeyPackageEvent.buildCurrentProfileFrom(kpB2.keyPackage, slotB2, "test"),
            )
            val originalCreatedAt = Instant.fromEpochSeconds(1_650_000_000L)
            val reopenJoinAt = Instant.fromEpochSeconds(Clock.System.now().epochSeconds - 90L)
            sharedDb.chatRoomDao().upsert(
                ChatRoom(
                    id = softDeletedRoomId,
                    userPublicKey = ownerB,
                    subject = "Old Subject",
                    description = null,
                    notifications = ChatRoom.NOTIFICATIONS_MUTED,
                    createdAt = originalCreatedAt,
                    joinedGroupAt = originalCreatedAt,
                    deletedAt = Instant.fromEpochSeconds(1_650_001_000L),
                    mlsGroupState = null,
                ),
            )
            val welcomeBytesB2 = assertNotNull(createdB2.group.addMember(kpB2.keyPackage.toTlsBytes()).welcomeBytes)
            val welcomeB2 = NostrSignerSync(peer).sign(
                WelcomeEvent.build(
                    welcomeBase64 = Base64.encode(welcomeBytesB2),
                    keyPackageEventId = kpEventB2.id,
                    relays = Relays.DefaultDMRelayList,
                    nostrGroupId = createdB2.routingId,
                    createdAt = reopenJoinAt.epochSeconds,
                ),
            )
            val reopenResult = engineB.ingestWelcomeWithMaterializationRecovery(welcomeB2)
            assertIs<MarmotIngestResult.JoinedGroup>(reopenResult)
            val reopened = assertNotNull(sharedDb.chatRoomDao().findChatRoomById(softDeletedRoomId))
            assertNull(reopened.chatRoom.deletedAt)
            assertEquals(originalCreatedAt, reopened.chatRoom.createdAt)
            assertEquals(ChatRoom.NOTIFICATIONS_MUTED, reopened.chatRoom.notifications)
            assertEquals(reopenJoinAt, reopened.chatRoom.joinedGroupAt)
            assertEquals("Soft Deleted Reopen", reopened.chatRoom.subject)
        }

    @Test
    fun siblingWelcomeKind461ThrowOnceReplaysOnDuplicateAndPreservesCarrierTimestamp() = runBlocking<Unit> {
        val account = KeyPair()
        val liveNow = Clock.System.now().epochSeconds
        val devA = Device(account, now = liveNow).also { it.boot("A") }
        val devB = Device(account, now = liveNow).also { it.boot("B") }
        pairDevicesOverSas(devA, devB)

        // devB tops up private KeyPackages for devA and devA ingests the hand-off over real kind:445.
        val handOffs = devB.manager.deviceGroups!!.topUpSiblings(liveNow - 1_200L)
        assertTrue(handOffs.isNotEmpty())
        handOffs.forEach { outbound ->
            assertTrue(devA.router.onGroupEvent(outbound.signedEvent))
        }

        // devA creates a multi-device-enabled room with an external peer, which auto-adds devB via sibling Welcome.
        val peer = KeyPair()
        val peerKp = seedPeerKeyPackage(devA.db, peer, name = "ExternalPeer")
        val roomId = devA.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Sibling Kind 461",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = peerKp,
        )
        val roomA = assertNotNull(devA.db.chatRoomDao().findChatRoomById(roomId))
        val slotB = devB.stores.trust.load()!!.ownSlot
        val historicalCarrierAt = liveNow - 600L
        val siblingAdd = assertNotNull(
            devA.manager.deviceGroups!!.addSiblingToChat(roomA.routingId, slotB, historicalCarrierAt),
        )
        val siblingWelcomeGroupEvent = siblingAdd.deviceGroupEvents.single().signedEvent

        // Inject a one-shot materialization failure on devB when receiving the real kind:461 inside kind:445.
        var materializationAttempts = 0
        (devB.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { routingId ->
            if (routingId.equals(roomA.routingId, ignoreCase = true)) {
                materializationAttempts += 1
                if (materializationAttempts == 1) {
                    throw IllegalStateException("simulated transient sibling materialization failure")
                }
            }
        }

        assertTrue(devB.router.onGroupEvent(siblingWelcomeGroupEvent))
        assertEquals(1, materializationAttempts)
        assertNull(devB.db.chatRoomDao().findChatRoomById(roomId))
        assertFalse(roomA.routingId in devB.engine.groupManager.activeGroupIds())

        // Identical kind:445 replay (hitting Duplicate in MarmotInboundProcessor) must retry sibling Welcome,
        // materialize ChatRoom with joinedGroupAt bound to the inner kind:461 created_at, and retain messages after it.
        assertTrue(devB.router.onGroupEvent(siblingWelcomeGroupEvent))
        assertEquals(2, materializationAttempts)
        assertTrue(roomA.routingId in devB.engine.groupManager.activeGroupIds())
        val materializedB = assertNotNull(devB.db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(Instant.fromEpochSeconds(historicalCarrierAt), materializedB.chatRoom.joinedGroupAt)
        assertFalse(materializedB.chatRoom.predatesMembership(Instant.fromEpochSeconds(historicalCarrierAt + 60L)))
    }

    @Test
    fun failedMisfiledMigrationStillEvictsAndPreflightPreservesNewerActiveRoom() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()

        // 1. Failed misfiled-ordinary-room migration still evicts from MlsGroupManager even while hidden row remains.
        val dev = Device(account).also { it.boot() }
        val roomId = "e".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Misfiled Evict",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val lowerState = created.group.saveState().encodeTls()
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = created.routingId,
                state = lowerState,
            ),
        )
        var attempts = 0
        (dev.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { routingId ->
            if (routingId.equals(created.routingId, ignoreCase = true)) {
                attempts += 1
                if (attempts == 1) {
                    throw IllegalStateException("transient misfiled migration failure")
                }
            }
        }
        val peer = KeyPair()
        val peerKp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer))
        created.group.addMember(peerKp.keyPackage.toTlsBytes())
        val higherState = created.group.saveState().encodeTls()

        assertFailsWith<IllegalStateException> {
            dev.engine.store.save(created.routingId, higherState)
        }
        // Even before migration succeeds (hidden row is still in MarmotDeviceGroupState), eviction must run!
        assertNotNull(dev.db.marmotDeviceGroupStateDao().get(owner, created.routingId))
        val evicted = dev.engine.evictRejectedMaterializations()
        assertTrue(created.routingId.lowercase() in evicted)
        assertNull(dev.engine.groupManager.getGroup(created.routingId))

        // 2. Preflight migration preserves a higher-epoch active ChatRoom instead of downgrading it.
        val devPreflight = Device(account)
        seedOwnerProfile(devPreflight.db, owner, "PreflightOwner")
        devPreflight.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Newer Active Room",
                description = null,
                mlsGroupState = higherState.toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devPreflight.db.marmotRoutingDao().upsert(MarmotRouting(created.routingId, roomId))
        devPreflight.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = created.routingId,
                state = lowerState,
            ),
        )
        devPreflight.boot()
        val preserved = assertNotNull(devPreflight.db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(higherState.toHex(), preserved.chatRoom.mlsGroupState)
        assertNull(devPreflight.db.marmotDeviceGroupStateDao().get(owner, created.routingId))
        assertEquals(1L, devPreflight.engine.groupFor(created.routingId)?.epoch)
    }

    @Test
    fun auxiliaryWriteFailureDuringReinviteRevertsHalfJoinAndRetriesWithoutAlreadyJoined() = runBlocking<Unit> {
        val account = KeyPair()
        val peer = KeyPair()
        val owner = account.pubKey.toHexKey()
        val peerHex = peer.pubKey.toHexKey()

        var auxHookFired = 0
        var failNextAux = false
        // Install auxiliary write throw-once hook on joiner's routed store.
        val hookDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        lateinit var joinerManager: MarmotManager
        hookDb.prepareMarmotEngineForIdentity(
            deviceGroupOwner = owner,
            identityToken = DeviceGroupStores(hookDb, owner) { hookDb.marmotEngine.isActive },
            factory = { dbInstance ->
                val ds = DeviceGroupStores(dbInstance, owner) { dbInstance.marmotEngine.isActive }
                MarmotEngine(
                    database = dbInstance,
                    deviceStores = ds,
                    managerFactory = { store, obligations ->
                        (store as RoutedMlsGroupStateStore).beforeAuxiliaryWriteForTest = {
                            auxHookFired += 1
                            if (failNextAux) {
                                failNextAux = false
                                throw IllegalStateException("transient retained/ratchet persistence failure")
                            }
                        }
                        MarmotManager(
                            signer = NostrSignerInternal(account),
                            store = store,
                            messageStore = null,
                            keyPackageStore = ds.keyPackageRotation,
                            publisher = MarmotPublisher { _, _ -> true },
                            publishObligationStore = obligations,
                            deviceGroupConfig = ds.config(listOf("wss://relay.invalid")),
                        ).also { joinerManager = it }
                    },
                )
            },
        )
        val engine = hookDb.marmotEngine
        engine.ensureRestored()

        // Admin creates group and invites joiner once.
        val roomId = "9".repeat(64)
        val created = MarmotGroupFactory.create(
            creator = peer,
            roomId = roomId,
            name = "Reinvite Aux Fail",
            description = null,
            adminPublicKeys = listOf(peerHex),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val slot1 = KeyPackageUtils.generateRandomDTag()
        val kp1 = joinerManager.keyPackageRotationManager.generateCurrentProfileKeyPackage(
            signer = NostrSignerInternal(account),
            dTagSlot = slot1,
        )
        val kpEvent1 = NostrSignerSync(account).sign(KeyPackageEvent.buildCurrentProfileFrom(kp1.keyPackage, slot1, "test"))
        val add1 = created.group.addMember(kp1.keyPackage.toTlsBytes())
        val welcome1 = NostrSignerSync(peer).sign(
            WelcomeEvent.build(
                welcomeBase64 = Base64.encode(assertNotNull(add1.welcomeBytes)),
                keyPackageEventId = kpEvent1.id,
                relays = Relays.DefaultDMRelayList,
                nostrGroupId = created.routingId,
                createdAt = Clock.System.now().epochSeconds - 300L,
            ),
        )
        assertIs<MarmotIngestResult.JoinedGroup>(engine.ingestWelcomeWithMaterializationRecovery(welcome1))

        // Admin commits a removal of joiner; fail auxiliary write on that commit so retainedEpochPersisted != revision!
        val joinerLeafIndex = (0 until created.group.view().leafCount).first { idx ->
            created.group.memberIdentityHex(idx).equals(owner, ignoreCase = true)
        }
        created.group.proposeRemove(joinerLeafIndex)
        val removeCommit = created.group.commit()
        val removeGroupEvent = NostrSignerSync(peer).sign(
            GroupEvent.build(
                encryptedContentBase64 = com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption.encrypt(
                    removeCommit.framedCommitBytes,
                    removeCommit.preCommitExporterSecret,
                ),
                nostrGroupId = created.routingId,
            ),
        )
        failNextAux = true
        engine.processGroupEvent(removeGroupEvent)
        // Even if commit failed during saveRetainedEpochs or succeeded, ensure LEAVING gate & leftGroupAt simulate departure:
        val priorLeftAt = Instant.fromEpochSeconds(Clock.System.now().epochSeconds - 100L)
        val existingAfterRemove = assertNotNull(hookDb.chatRoomDao().findChatRoomById(roomId))
        hookDb.chatRoomDao().upsert(existingAfterRemove.chatRoom.copy(leftGroupAt = priorLeftAt))
        joinerManager.publishGate.raiseGate(created.routingId, LocalOutboundGate.LEAVING)
        assertEquals(LocalOutboundGate.LEAVING, joinerManager.publishGate.outboundGate(created.routingId))

        // Re-invite joiner; now fail auxiliary persistence AFTER save() has reopened ChatRoom!
        val slot2 = KeyPackageUtils.generateRandomDTag()
        val kp2 = joinerManager.keyPackageRotationManager.generateCurrentProfileKeyPackage(
            signer = NostrSignerInternal(account),
            dTagSlot = slot2,
        )
        val kpEvent2 = NostrSignerSync(account).sign(KeyPackageEvent.buildCurrentProfileFrom(kp2.keyPackage, slot2, "test"))
        val add2 = created.group.addMember(kp2.keyPackage.toTlsBytes())
        val welcome2 = NostrSignerSync(peer).sign(
            WelcomeEvent.build(
                welcomeBase64 = Base64.encode(assertNotNull(add2.welcomeBytes)),
                keyPackageEventId = kpEvent2.id,
                relays = Relays.DefaultDMRelayList,
                nostrGroupId = created.routingId,
                createdAt = Clock.System.now().epochSeconds - 10L,
            ),
        )

        val prevHooks = auxHookFired
        failNextAux = true
        val reinviteAttempt1 = engine.ingestWelcomeWithMaterializationRecovery(welcome2)
        assertTrue(auxHookFired > prevHooks, "Expected beforeAuxiliaryWriteForTest hook to fire during re-invite")
        assertIs<MarmotIngestResult.Failure>(reinviteAttempt1)
        // Reverting half-join must keep ChatRoom left, evict from MlsGroupManager, and NOT clear LEAVING yet.
        assertFalse(created.routingId in engine.groupManager.activeGroupIds())
        val revertedRoom = assertNotNull(hookDb.chatRoomDao().findChatRoomById(roomId))
        assertEquals(priorLeftAt, revertedRoom.chatRoom.leftGroupAt)
        assertEquals(LocalOutboundGate.LEAVING, joinerManager.publishGate.outboundGate(created.routingId))

        // Redelivery succeeds as JoinedGroup (never AlreadyJoined), reopens room, and clears LEAVING gate.
        val reinviteAttempt2 = engine.ingestWelcomeWithMaterializationRecovery(welcome2)
        assertIs<MarmotIngestResult.JoinedGroup>(reinviteAttempt2)
        assertTrue(created.routingId in engine.groupManager.activeGroupIds())
        val reopened = assertNotNull(hookDb.chatRoomDao().findChatRoomById(roomId))
        assertNull(reopened.chatRoom.leftGroupAt)
        assertNotNull(reopened.chatRoom.mlsGroupState)
        assertNull(joinerManager.publishGate.outboundGate(created.routingId))
    }

    @Test
    fun divergentEqualEpochMisfiledMigrationPreservesActiveStateRatchetAndRetainedSecrets() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "EqualEpochOwner")

        val roomId = "7a".repeat(32)
        // Fork two independent branches at equal epoch 1 with the exact same roomId & routingId.
        val baseCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Active Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val baseStateBytes = baseCreated.group.saveState().encodeTls()
        val activeBranch = MlsGroup.restore(MlsGroupState.decodeTls(baseStateBytes), MarmotGroupPolicy)
        val staleBranch = MlsGroup.restore(MlsGroupState.decodeTls(baseStateBytes), MarmotGroupPolicy)
        activeBranch.commit()
        staleBranch.commit()
        val routingId = baseCreated.routingId

        val activeStateBytes = activeBranch.saveState().encodeTls()
        val activeRatchetBytes = OwnSenderRatchet(
            epoch = 1L,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x10 },
            handshakeSecret = ByteArray(32) { 0x12 },
            handshakeGeneration = 7,
            applicationSecret = ByteArray(32) { 0x11 },
            applicationGeneration = 42,
        ).encodeTls()
        val activeExporter = ByteArray(32) { 0x23 }

        val staleStateBytes = staleBranch.saveState().encodeTls()
        assertNotEquals(activeStateBytes.toHex(), staleStateBytes.toHex())
        val staleRatchetBytes = OwnSenderRatchet(
            epoch = 1L,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x70 },
            handshakeSecret = ByteArray(32) { 0x72 },
            handshakeGeneration = 0,
            applicationSecret = ByteArray(32) { 0x71 },
            applicationGeneration = 1,
        ).encodeTls()
        val staleRetainedBytes = TlsWriter().apply {
            RetainedEpochSecrets(
                epoch = 1L,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 2,
                exporterSecret = ByteArray(32) { 0x83.toByte() },
            ).encodeTls(this)
        }.toByteArray()

        // Active room holds epoch 1 state, ratchet (gen 42), and retained epoch 1 secrets.
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Active Room",
                description = null,
                mlsGroupState = activeStateBytes.toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(routingId, roomId))
        dev.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = roomId,
                epoch = 1L,
                leafIndex = 0,
                applicationGeneration = 42,
                record = activeRatchetBytes,
            ),
        )
        dev.db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = roomId,
                epoch = 1L,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = activeExporter,
            ),
        )

        // Misfiled hidden copy carries the exact same routingId & epoch 1 with divergent state/ratchet/retained secrets.
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = staleStateBytes,
                senderRatchet = staleRatchetBytes,
            ),
        )
        dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                epoch = 1L,
                record = staleRetainedBytes,
            ),
        )

        dev.boot()

        // Active room state, ratchet, routing, and retained secrets MUST remain intact while hidden copy is cleaned up.
        val preserved = assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(activeStateBytes.toHex(), preserved.chatRoom.mlsGroupState)
        assertEquals(routingId.lowercase(), dev.db.marmotRoutingDao().activeRoutingIdFor(roomId).lowercase())
        assertContentEquals(activeRatchetBytes, assertNotNull(dev.db.marmotSenderRatchetDao().forChatRoomId(roomId)).record)
        val retainedAfter = dev.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).single()
        assertEquals(1, retainedAfter.leafCount)
        assertContentEquals(activeExporter, retainedAfter.exporterSecret)
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertTrue(dev.db.marmotDeviceGroupRetainedEpochDao().get(owner, routingId).isEmpty())
        val quarantinedEqualFork = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingId))
        assertContentEquals(staleStateBytes, quarantinedEqualFork.state)
    }

    @Test
    fun routedStoreReadsAndRestoreEnumerationAreStrictlyOwnerScoped() = runBlocking<Unit> {
        val accountA = KeyPair()
        val accountB = KeyPair()
        val ownerA = accountA.pubKey.toHexKey()
        val ownerB = accountB.pubKey.toHexKey()

        val sharedDb = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        seedOwnerProfile(sharedDb, ownerA, "OwnerA")
        seedOwnerProfile(sharedDb, ownerB, "OwnerB")

        val storesA = DeviceGroupStores(sharedDb, ownerA) { true }
        val storesB = DeviceGroupStores(sharedDb, ownerB) { true }
        val routedA = RoutedMlsGroupStateStore(sharedDb, ownerA, RoomMlsGroupStateStore(sharedDb) { true }, storesA.mls, { true })
        val routedB = RoutedMlsGroupStateStore(sharedDb, ownerB, RoomMlsGroupStateStore(sharedDb) { true }, storesB.mls, { true })

        val roomAId = "8b".repeat(32)
        val createdA = MarmotGroupFactory.create(
            creator = accountA,
            roomId = roomAId,
            name = "Profile A Only",
            description = null,
            adminPublicKeys = listOf(ownerA),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val stateHexA = createdA.group.saveState().encodeTls().toHex()
        sharedDb.chatRoomDao().upsert(
            ChatRoom(
                id = roomAId,
                userPublicKey = ownerA,
                subject = "Profile A Only",
                description = null,
                mlsGroupState = stateHexA,
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        sharedDb.marmotRoutingDao().upsert(MarmotRouting(createdA.routingId, roomAId))
        sharedDb.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = roomAId,
                epoch = 0L,
                leafIndex = 0,
                applicationGeneration = 5,
                record = OwnSenderRatchet(0L, 0, ByteArray(32) { 1 }, ByteArray(32) { 2 }, 0, ByteArray(32) { 3 }, 5).encodeTls(),
            ),
        )
        sharedDb.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = roomAId,
                epoch = 0L,
                senderDataSecret = ByteArray(32) { 3 },
                encryptionSecret = ByteArray(32) { 4 },
                leafCount = 1,
                exporterSecret = ByteArray(32) { 5 },
            ),
        )

        // Profile A sees its room and secrets.
        assertEquals(listOf(createdA.routingId), routedA.listGroups())
        assertNotNull(routedA.load(createdA.routingId))
        assertNotNull(routedA.loadSenderRatchet(createdA.routingId))
        assertTrue(routedA.loadRetainedEpochs(createdA.routingId).isNotEmpty())
        assertNull(routedA.loadConvergenceWindow(createdA.routingId))

        // Profile B must NOT enumerate or read ANY of Profile A's room data or secrets.
        assertTrue(routedB.listGroups().isEmpty())
        assertNull(routedB.load(createdA.routingId))
        assertNull(routedB.loadSenderRatchet(createdA.routingId))
        assertTrue(routedB.loadRetainedEpochs(createdA.routingId).isEmpty())
        assertNull(routedB.loadConvergenceWindow(createdA.routingId))

        // Cold startup of Profile B's MarmotEngine over shared DB must not restore Profile A's room.
        sharedDb.prepareMarmotEngineForIdentity(
            deviceGroupOwner = ownerB,
            identityToken = storesB,
            factory = { MarmotEngine(it, deviceStores = storesB) },
        )
        sharedDb.marmotEngine.ensureRestored()
        assertFalse(createdA.routingId in sharedDb.marmotEngine.groupManager.activeGroupIds())

        // Cold startup of Profile A's MarmotEngine over the same shared DB restores Profile A's room.
        sharedDb.prepareMarmotEngineForIdentity(
            deviceGroupOwner = ownerA,
            identityToken = storesA,
            factory = { MarmotEngine(it, deviceStores = storesA) },
        )
        sharedDb.marmotEngine.ensureRestored()
        assertTrue(createdA.routingId in sharedDb.marmotEngine.groupManager.activeGroupIds())
    }

    @Test
    fun durableSiblingWelcomeContinuationSurvivesRestartPastRetryCapAndMoreThan32Entries() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dir = Files.createTempDirectory("room-prep-durable-461").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            val handOffs = a.manager.deviceGroups!!.topUpSiblings(b.now)
            assertTrue(handOffs.isNotEmpty())
            handOffs.forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }

            val peer = KeyPair()
            val peerKp = seedPeerKeyPackage(b.db, peer)
            val createdRoomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Durable 461 Room",
                creator = account,
                peerPublicKey = peer.pubKey.toHexKey(),
                peerKeyPackage = peerKp,
            )
            val roomB = assertNotNull(b.db.chatRoomDao().findChatRoomById(createdRoomId))
            val slotA = a.stores.trust.load()!!.ownSlot
            val siblingAdd = assertNotNull(
                b.manager.deviceGroups!!.addSiblingToChat(roomB.routingId, slotA, b.now + 20),
            )
            val carrier = siblingAdd.deviceGroupEvents.single().signedEvent

            // 1. DeviceGroupStores persists > 32 PendingSiblingWelcome entries without silent eviction.
            val dummyInnerJson = Event(
                id = "11".repeat(32),
                pubKey = owner,
                createdAt = b.now,
                kind = 461,
                tags = emptyArray(),
                content = "stub",
                sig = "00".repeat(64),
            ).toJson()
            val dgId = assertNotNull(a.engine.manager?.deviceGroups?.deviceGroupNostrId())
            val slotB = b.stores.trust.load()!!.ownSlot
            repeat(40) { i ->
                a.stores.savePendingSiblingWelcome(
                    PendingSiblingWelcome(
                        key = "bulk-$i",
                        groupId = dgId,
                        senderSlot = slotB,
                        innerEventJson = dummyInnerJson,
                        senderLeafIndex = 0,
                        epoch = 1L,
                        createdAt = b.now + i,
                    ),
                )
            }
            assertEquals(40, a.stores.loadPendingSiblingWelcomes().size)
            a.stores.clearPendingSiblingWelcomes()

            // 2. Fail sibling Welcome materialization > 8 ticks across a cold restart: carrier is NOT abandoned!
            var failMaterialize = true
            (a.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { routingId ->
                if (routingId.equals(roomB.routingId, ignoreCase = true) && failMaterialize) {
                    throw IllegalStateException("transient room materialization failure")
                }
            }
            // Ingest kind:461 carrier on A -> processedMessageIds marks carrier consumed, continuation persists.
            assertTrue(a.router.onGroupEvent(carrier))
            assertEquals(1, a.stores.loadPendingSiblingWelcomes().size)
            assertNull(a.db.chatRoomDao().findChatRoomById(createdRoomId))

            // Simulate 10 failed ticks (> old cap 8): continuation stays queued.
            repeat(10) {
                a.router.tick()
            }
            assertEquals(1, a.stores.loadPendingSiblingWelcomes().size)

            // Cold restart A and clear the transient failure: ensureRestored().flushPendingSiblingWelcomes() recovers & clears!
            a.close()
            databases.remove(a.db)
            val aRestarted = Device(account, dbDir = dbDirA)
            failMaterialize = false
            aRestarted.boot("Laptop")
            assertTrue(aRestarted.stores.loadPendingSiblingWelcomes().isEmpty())
            assertNotNull(aRestarted.db.chatRoomDao().findChatRoomById(createdRoomId))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectionCleanupIsGenerationFencedAgainstConcurrentValidSave() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account).also { it.boot() }
        val routedStore = dev.engine.store as RoutedMlsGroupStateStore

        val roomId = "ad".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Fence Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val stateBytes = created.group.saveState().encodeTls()

        // Step 1: Fail materialization once to record generation G1 rejection.
        var failOnce = true
        routedStore.beforeMaterializeForTest = { routingId ->
            if (routingId.equals(created.routingId, ignoreCase = true) && failOnce) {
                failOnce = false
                throw IllegalStateException("initial transient materialization failure")
            }
        }
        assertFailsWith<IllegalStateException> {
            routedStore.save(created.routingId, stateBytes)
        }
        assertTrue(created.routingId.lowercase() in routedStore.snapshotRejectedMaterializations())

        // Step 2: Pause evictRejectedMaterializations() just before acquiring stateMutationMutex,
        // execute a valid concurrent save() + groupManager.adoptGroup() that clears G1, then resume eviction.
        val reachedHook = CompletableDeferred<Unit>()
        val allowResume = CompletableDeferred<Unit>()
        dev.engine.beforeEvictRejectedForTest = { routingId ->
            if (routingId.equals(created.routingId, ignoreCase = true)) {
                reachedHook.complete(Unit)
                allowResume.await()
            }
        }

        val evictionJob = async { dev.engine.evictRejectedMaterializations() }
        reachedHook.await()

        // Concurrent valid materialization + adoptGroup succeeds and clears generation G1.
        routedStore.save(created.routingId, stateBytes)
        val restoredGroup = MlsGroup.restore(MlsGroupState.decodeTls(stateBytes), MarmotGroupPolicy)
        dev.engine.groupManager.adoptGroup(created.routingId, restoredGroup)
        assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId))

        allowResume.complete(Unit)
        val evicted = evictionJob.await()

        // Stale eviction MUST see cleared generation and MUST NOT revert DB or evict newer group!
        assertFalse(created.routingId.lowercase() in evicted)
        assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId))
        assertTrue(created.routingId in dev.engine.groupManager.activeGroupIds())
        assertNotNull(dev.engine.groupManager.getGroup(created.routingId))
    }

    @Test
    fun hiddenGroupEventsPassThroughEngineGuardAndPersistApplicationState() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }

        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
        val slotA = a.stores.trust.load()!!.ownSlot
        val slotB = b.stores.trust.load()!!.ownSlot
        val preState = assertNotNull(a.stores.mls.load(dgId))

        // Valid device-group ApplicationMessage passes engine guard AND persists updated MLS state.
        val heartbeat = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(b.now + 7_200L))
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(heartbeat.signedEvent))
        val postState = assertNotNull(a.stores.mls.load(dgId))
        assertFalse(preState.contentEquals(postState))
        assertNotNull(a.manager.deviceGroups!!.lastActivity(slotB))

        // Snapshot retained secrets at epoch E, then advance to E + 1 via Commit.
        val preCommitGroup = assertNotNull(a.engine.groupManager.getGroup(dgId))
        val priorRetained = preCommitGroup.retainedSecrets()
        val mlsGroupId = preCommitGroup.groupId
        val roster = assertNotNull(a.manager.deviceGroups!!.roster())
        val bLeafIndex = (0 until preCommitGroup.view().leafCount).first { idx ->
            val leaf = preCommitGroup.view().leafNode(idx) ?: return@first false
            val claim = com.vitorpamplona.marmot.appComponents.DeviceTagV1.read(
                leaf,
                roster,
                preCommitGroup.cipherSuite,
            ) as? com.vitorpamplona.marmot.appComponents.DeviceTagV1.Claim.Device
            claim?.slot.equals(slotB, ignoreCase = true)
        }

        b.acked.clear()
        assertTrue(b.router.renameDevice(slotA, "Renamed Laptop"))
        val commitEvent = b.acked.filterIsInstance<GroupEvent>().last()
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(commitEvent))

        // Forged prior-epoch APPLICATION message with valid AEAD and bogus MLS signature MUST be rejected closed.
        val innerPayload = MarmotAppEvent.build(
            pubKey = owner,
            kind = 460,
            content = """{"forged":true}""",
            createdAt = b.now + 8_000L,
        ).encodeToPayload()
        val pmcBytes = TlsWriter().apply {
            putOpaqueVarInt(innerPayload)
            putOpaqueVarInt(ByteArray(64) { 0x42 })
        }.toByteArray()
        val secretTree = SecretTree(priorRetained.encryptionSecret, priorRetained.leafCount)
        val kng = secretTree.applicationKeyNonceForGeneration(bLeafIndex, 7)
        val reuseGuard = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val guardedNonce = kng.nonce.copyOf().also { n ->
            for (i in 0 until 4) n[i] = (n[i].toInt() xor reuseGuard[i].toInt()).toByte()
        }
        val contentAad = TlsWriter().apply {
            putOpaqueVarInt(mlsGroupId)
            putUint64(priorRetained.epoch)
            putUint8(ContentType.APPLICATION.value)
            putOpaqueVarInt(ByteArray(0))
        }.toByteArray()
        val ciphertext = MlsCryptoProvider.aeadEncrypt(kng.key, guardedNonce, contentAad, pmcBytes)
        val sample = ciphertext.copyOfRange(0, minOf(ciphertext.size, MlsCryptoProvider.HASH_OUTPUT_LENGTH))
        val senderDataKey = MlsCryptoProvider.expandWithLabel(priorRetained.senderDataSecret, "key", sample, MlsCryptoProvider.AEAD_KEY_LENGTH)
        val senderDataNonce = MlsCryptoProvider.expandWithLabel(priorRetained.senderDataSecret, "nonce", sample, MlsCryptoProvider.AEAD_NONCE_LENGTH)
        val senderDataAad = TlsWriter().apply {
            putOpaqueVarInt(mlsGroupId)
            putUint64(priorRetained.epoch)
            putUint8(ContentType.APPLICATION.value)
        }.toByteArray()
        val senderDataPlain = TlsWriter().apply {
            putUint32(bLeafIndex.toLong())
            putUint32(7L)
            putBytes(reuseGuard)
        }.toByteArray()
        val encryptedSenderData = MlsCryptoProvider.aeadEncrypt(senderDataKey, senderDataNonce, senderDataAad, senderDataPlain)
        val privMsg = PrivateMessage(
            groupId = mlsGroupId,
            epoch = priorRetained.epoch,
            contentType = ContentType.APPLICATION,
            authenticatedData = ByteArray(0),
            encryptedSenderData = encryptedSenderData,
            ciphertext = ciphertext,
        )
        val mlsBytes = MlsMessage(
            version = MlsMessage.MLS_VERSION_10,
            wireFormat = WireFormat.PRIVATE_MESSAGE,
            payload = privMsg.toTlsBytes(),
        ).toTlsBytes()
        val outerExporter = KeySchedule.mlsExporter(priorRetained.exporterSecret, "marmot", "group-event".encodeToByteArray(), 32)
        val forgedEvent = NostrSignerInternal(KeyPair()).sign(GroupEvent.build(GroupEventEncryption.encrypt(mlsBytes, outerExporter), dgId))

        assertIs<GroupEventResult.Error>(a.engine.processDeviceGroupEvent(forgedEvent))
    }

    @Test
    fun siblingWelcomePersistenceFailureAndCapacityPreflightPreserveRecovery() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }

        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
        val slotA = a.stores.trust.load()!!.ownSlot
        val slotB = b.stores.trust.load()!!.ownSlot

        val peer1 = KeyPair()
        val room1Id = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Atomic Rollback Room",
            creator = account,
            peerPublicKey = peer1.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer1),
        )
        val room1 = assertNotNull(b.db.chatRoomDao().findChatRoomById(room1Id))
        val carrier1 = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room1.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent

        // 1. Persisting PendingSiblingWelcome fails inside saveAtomicWith -> MLS state rolls back atomically & outcome is DEFER_RETRY.
        val preDecryptState = assertNotNull(a.stores.mls.load(dgId))
        var failSave = true
        a.stores.beforePendingSiblingWelcomeSaveForTest = {
            if (failSave) throw IllegalStateException("simulated disk full")
        }
        assertEquals(DeviceGroupRouteOutcome.DEFER_RETRY, a.router.onGroupEventOutcome(carrier1))
        assertContentEquals(preDecryptState, assertNotNull(a.stores.mls.load(dgId)))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertNull(a.db.chatRoomDao().findChatRoomById(room1Id))

        // Clearing the transient write failure and ticking/retrying persists + materializes cleanly.
        failSave = false
        a.router.tick()
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertNotNull(a.db.chatRoomDao().findChatRoomById(room1Id))

        // 1b. Post-callback / pre-MLS-write fault inside saveAtomicWith rolls back PendingSiblingWelcome + MLS state;
        // live Duplicate replay still recovers via unconditional in-memory fallback!
        val peer1b = KeyPair()
        val room1bId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Post-Callback Rollback Room",
            creator = account,
            peerPublicKey = peer1b.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer1b),
        )
        val room1b = assertNotNull(b.db.chatRoomDao().findChatRoomById(room1bId))
        val carrier1b = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room1b.routingId, slotA, b.now + 25),
        ).deviceGroupEvents.single().signedEvent
        val preState1b = assertNotNull(a.stores.mls.load(dgId))
        var failAfterSidecar = true
        (a.engine.store as RoutedMlsGroupStateStore).afterSidecarBeforeMlsSaveForTest = { groupId ->
            if (groupId.equals(dgId, ignoreCase = true) && failAfterSidecar) {
                throw IllegalStateException("simulated failure after sidecar save")
            }
        }
        assertEquals(DeviceGroupRouteOutcome.DEFER_RETRY, a.router.onGroupEventOutcome(carrier1b))
        assertContentEquals(preState1b, assertNotNull(a.stores.mls.load(dgId)))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertNull(a.db.chatRoomDao().findChatRoomById(room1bId))

        // Clear fault and redeliver the exact same carrier (hits GroupEventResult.Duplicate) -> recovers cleanly!
        failAfterSidecar = false
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier1b))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertNotNull(a.db.chatRoomDao().findChatRoomById(room1bId))

        // 2. Capacity preflight rejects sibling Welcomes BEFORE processGroupEvent runs so redelivery never hits Duplicate,
        // without head-of-line blocking commits!
        val peer2 = KeyPair()
        val room2Id = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Capacity Preflight Room",
            creator = account,
            peerPublicKey = peer2.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer2),
        )
        val room2 = assertNotNull(b.db.chatRoomDao().findChatRoomById(room2Id))
        val carrier2 = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room2.routingId, slotA, b.now + 30),
        ).deviceGroupEvents.single().signedEvent

        val peerPad = KeyPair()
        val roomPadId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Pad Deferred Room",
            creator = account,
            peerPublicKey = peerPad.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peerPad),
        )
        val roomPad = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomPadId))
        val carrierPad = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(roomPad.routingId, slotA, b.now + 40),
        ).deviceGroupEvents.single().signedEvent
        var deferPad = true
        (a.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { routingId ->
            if (routingId.equals(roomPad.routingId, ignoreCase = true) && deferPad) {
                throw IllegalStateException("defer pad entry")
            }
        }
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrierPad))
        val capturedPad = a.stores.loadPendingSiblingWelcomes().single()
        val validPadContent = Event.fromJson(capturedPad.innerEventJson).content
        assertNotNull(SiblingWelcome.parse(validPadContent))
        val basePadEvent = Event(
            id = "22".repeat(32),
            pubKey = owner,
            createdAt = b.now,
            kind = 461,
            tags = arrayOf(arrayOf("pad", "")),
            content = validPadContent,
            sig = "00".repeat(64),
        )
        val padLen = (DeviceGroupStores.MAX_SNAPSHOT_BYTES - basePadEvent.toJson().encodeToByteArray().size - 2_048).coerceAtLeast(1)
        val bigInner = Event(
            id = "22".repeat(32),
            pubKey = owner,
            createdAt = b.now,
            kind = 461,
            tags = arrayOf(arrayOf("pad", "p".repeat(padLen))),
            content = validPadContent,
            sig = "00".repeat(64),
        ).toJson()
        a.stores.removePendingSiblingWelcome(capturedPad.key)
        a.stores.savePendingSiblingWelcome(
            PendingSiblingWelcome(
                key = "pad-full",
                groupId = dgId,
                senderSlot = slotB,
                innerEventJson = bigInner,
                senderLeafIndex = capturedPad.senderLeafIndex,
                epoch = capturedPad.epoch,
                createdAt = capturedPad.createdAt,
            ),
        )
        assertFalse(a.stores.hasPendingSiblingWelcomeCapacityFor(carrier2.content.encodeToByteArray().size))

        // While the pending sibling-Welcome blob is full with a retryable entry, Commits still pass unblocked!
        b.acked.clear()
        assertTrue(b.router.renameDevice(slotA, "Queue Unblocked Commit"))
        val commitWhileFull = b.acked.filterIsInstance<GroupEvent>().last()
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(commitWhileFull))

        // Meanwhile carrier2 defers BEFORE ingestion (not marked Duplicate).
        assertEquals(DeviceGroupRouteOutcome.DEFER_RETRY, a.router.onGroupEventOutcome(carrier2))
        assertNull(a.db.chatRoomDao().findChatRoomById(room2Id))

        // Once headroom is restored, redelivering carrier2 decrypts and joins cleanly.
        deferPad = false
        a.stores.removePendingSiblingWelcome("pad-full")
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier2))
        assertNotNull(a.db.chatRoomDao().findChatRoomById(room2Id))
    }

    @Test
    fun siblingWelcomeColdRestartAcrossEpochAdvanceAndAlreadyJoinedFollowThrough() = runBlocking<Unit> {
        val account = KeyPair()
        val dir = Files.createTempDirectory("room-prep-epoch-already-joined").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val slotA = a.stores.trust.load()!!.ownSlot

            val peer1 = KeyPair()
            val room1Id = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "AlreadyJoined Followthrough",
                creator = account,
                peerPublicKey = peer1.pubKey.toHexKey(),
                peerKeyPackage = seedPeerKeyPackage(b.db, peer1),
            )
            val room1 = assertNotNull(b.db.chatRoomDao().findChatRoomById(room1Id))
            b.manager.deviceGroups!!.onChatAdmitted(room1.routingId, founded = true)
            val carrier1 = assertNotNull(
                b.manager.deviceGroups!!.addSiblingToChat(room1.routingId, slotA, b.now + 20),
            ).deviceGroupEvents.single().signedEvent

            val peer2 = KeyPair()
            val room2Id = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Epoch Advance Cold Restart",
                creator = account,
                peerPublicKey = peer2.pubKey.toHexKey(),
                peerKeyPackage = seedPeerKeyPackage(b.db, peer2),
            )
            val room2 = assertNotNull(b.db.chatRoomDao().findChatRoomById(room2Id))
            val carrier2 = assertNotNull(
                b.manager.deviceGroups!!.addSiblingToChat(room2.routingId, slotA, b.now + 30),
            ).deviceGroupEvents.single().signedEvent

            // Persist both sibling Welcomes while materialization transiently fails.
            var failMaterialize = true
            (a.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { _ ->
                if (failMaterialize) throw IllegalStateException("transient room materialization failure")
            }
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier1))
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier2))
            assertEquals(2, a.stores.loadPendingSiblingWelcomes().size)

            // Simulate joinSiblingWelcome succeeding for Room 1 right before onChatAdmitted / issued KP deletion ran.
            failMaterialize = false
            val entry1 = a.stores.loadPendingSiblingWelcomes().first()
            val sw1 = assertNotNull(SiblingWelcome.parse(Event.fromJson(entry1.innerEventJson).content))
            val expectedGen = assertNotNull(sw1.invitationGeneration)
            val issued1 = a.stores.privateKeyPackages.load()!!.issued.first { it.ref == sw1.keyPackageRef }
            assertIs<WelcomeResult.Joined>(
                a.manager.joinSiblingWelcome(sw1.welcome, KeyPackageBundleCodec.decode(issued1.bundle)),
            )
            val room1MlsGroupId = assertNotNull(a.engine.groupManager.getGroup(room1.routingId)).groupId.toHexKey()
            assertFalse(room1MlsGroupId in a.manager.deviceGroups!!.smallState().generations)
            // Simulate interruption immediately before publishGate.clearGate(room1.routingId) ran.
            a.engine.gate.raiseGate(room1.routingId, LocalOutboundGate.LEAVING)
            assertEquals(LocalOutboundGate.LEAVING, a.engine.gate.outboundGate(room1.routingId))

            // Advance the device group epoch (E -> E + 1) so epochClaims at E cannot survive a cold restart.
            b.acked.clear()
            assertTrue(b.router.renameDevice(slotA, "Renamed Laptop"))
            val commitEvent = b.acked.filterIsInstance<GroupEvent>().last()
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(commitEvent))

            // Cold restart A onto dbDirA -> epochClaims is empty; both continuations MUST complete!
            a.close()
            databases.remove(a.db)
            val aRestarted = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }

            // Room 1: AlreadyJoined cleared outbound gate, resumed onChatAdmitted, and deleted issued1.ref.
            assertNull(aRestarted.engine.gate.outboundGate(room1.routingId))
            assertEquals(expectedGen, aRestarted.manager.deviceGroups!!.smallState().generations[room1MlsGroupId])
            assertTrue(aRestarted.stores.privateKeyPackages.load()!!.issued.none { it.ref == issued1.ref })
            // Room 2: Joined cleanly from epoch E despite empty epochClaims after cold restart.
            assertNotNull(aRestarted.db.chatRoomDao().findChatRoomById(room2Id))
            assertTrue(aRestarted.stores.loadPendingSiblingWelcomes().isEmpty())
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun siblingWelcomeQuarantinesPermanentErrorAndRetainsTransientError() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val slotB = b.stores.trust.load()!!.ownSlot
        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())

        val peer = KeyPair()
        val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Error Quarantine Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer),
        )
        val room = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
        val carrier = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent

        // 1. Transient store/materialization failure retains BOTH PendingSiblingWelcome and issued KP across retries.
        var failMaterialize = true
        (a.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = {
            if (failMaterialize) throw IllegalStateException("transient store failure")
        }
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier))
        assertEquals(1, a.stores.loadPendingSiblingWelcomes().size)
        a.router.flushPendingSiblingWelcomes()
        assertEquals(1, a.stores.loadPendingSiblingWelcomes().size)

        val captured = a.stores.loadPendingSiblingWelcomes().single()
        val sw = assertNotNull(SiblingWelcome.parse(Event.fromJson(captured.innerEventJson).content))
        assertTrue(a.stores.privateKeyPackages.load()!!.issued.any { it.ref == sw.keyPackageRef })
        assertNull(a.db.chatRoomDao().findChatRoomById(roomId))

        // 2. Permanently invalid MLS Welcome (bad AEAD tag before store persistence) is quarantined/dropped cleanly.
        failMaterialize = false
        val corruptedWelcome = sw.welcome.copyOf().also { bytes ->
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        }
        val badSwContent = SiblingWelcome(
            version = sw.version,
            from = sw.from,
            to = sw.to,
            invitationGeneration = sw.invitationGeneration,
            inviter = sw.inviter,
            confirmed = sw.confirmed,
            keyPackageRef = sw.keyPackageRef,
            welcome = corruptedWelcome,
            relays = sw.relays,
        ).content()
        assertNotNull(SiblingWelcome.parse(badSwContent))
        val badInnerJson = Event(
            id = "33".repeat(32),
            pubKey = b.owner,
            createdAt = captured.createdAt,
            kind = 461,
            tags = emptyArray(),
            content = badSwContent,
            sig = "00".repeat(64),
        ).toJson()
        a.stores.savePendingSiblingWelcome(
            PendingSiblingWelcome(
                key = captured.key,
                groupId = dgId,
                senderSlot = slotB,
                innerEventJson = badInnerJson,
                senderLeafIndex = captured.senderLeafIndex,
                epoch = captured.epoch,
                createdAt = captured.createdAt,
            ),
        )

        a.router.flushPendingSiblingWelcomes()
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertTrue(a.stores.privateKeyPackages.load()!!.issued.any { it.ref == sw.keyPackageRef })
        assertNull(a.db.chatRoomDao().findChatRoomById(roomId))
    }

    @Test
    fun delayedEpochESiblingWelcomeDeliveredAfterEpochAdvanceAndColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val dir = Files.createTempDirectory("room-prep-delayed-epoch-e").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val slotA = a.stores.trust.load()!!.ownSlot

            // B emits sibling Welcome in epoch E — NOT delivered to A yet.
            val peer = KeyPair()
            val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Delayed Epoch E Room",
                creator = account,
                peerPublicKey = peer.pubKey.toHexKey(),
                peerKeyPackage = seedPeerKeyPackage(b.db, peer),
            )
            val room = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
            b.manager.deviceGroups!!.onChatAdmitted(room.routingId, founded = true)
            val delayedCarrier = assertNotNull(
                b.manager.deviceGroups!!.addSiblingToChat(room.routingId, slotA, b.now + 20),
            ).deviceGroupEvents.single().signedEvent

            // B advances device group epoch E -> E + 1 and ONLY the Commit is delivered to A.
            b.acked.clear()
            assertTrue(b.router.renameDevice(slotA, "Post-Commit Laptop"))
            val commitEvent = b.acked.filterIsInstance<GroupEvent>().last()
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(commitEvent))

            // Cold restart A onto dbDirA -> volatile epochClaims is empty, group is at E + 1.
            a.close()
            databases.remove(a.db)
            val aRestarted = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }

            // First-ever delivery of the epoch-E sibling Welcome MUST authenticate via persisted epochLeafSlots and join!
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, aRestarted.router.onGroupEventOutcome(delayedCarrier))
            assertNotNull(aRestarted.db.chatRoomDao().findChatRoomById(roomId))
            assertTrue(aRestarted.stores.loadPendingSiblingWelcomes().isEmpty())
            val joinedMlsId = assertNotNull(aRestarted.engine.groupManager.getGroup(room.routingId)).groupId.toHexKey()
            assertTrue(joinedMlsId in aRestarted.manager.deviceGroups!!.smallState().generations)
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun pendingSiblingWelcomesAcceptsV1BlobAndRewritesAsV2() = runBlocking<Unit> {
        val account = KeyPair()
        val dev = Device(account).also { it.boot("Laptop") }
        val innerJson = Event(
            id = "44".repeat(32),
            pubKey = dev.owner,
            createdAt = dev.now,
            kind = 461,
            tags = emptyArray(),
            content = "v1-compat-stub",
            sig = "00".repeat(64),
        ).toJson()
        val expected = PendingSiblingWelcome(
            key = "compat-v1-key",
            groupId = "aa".repeat(32),
            senderSlot = "bb".repeat(32),
            innerEventJson = innerJson,
            senderLeafIndex = 2,
            epoch = 7L,
            createdAt = dev.now,
        )
        val v1Bytes = TlsWriter().apply {
            putUint16(1)
            putUint32(1L)
            putOpaque2(expected.key.encodeToByteArray())
            putOpaque2(expected.groupId.encodeToByteArray())
            putOpaque2(expected.senderSlot.encodeToByteArray())
            putOpaque4(expected.innerEventJson.encodeToByteArray())
            putUint32(expected.senderLeafIndex.toLong())
            putUint64(expected.epoch)
            putUint64(expected.createdAt)
        }.toByteArray()

        dev.db.withMonotonicStateAdvance {
            dev.db.marmotDeviceGroupBlobDao().upsert(
                MarmotDeviceGroupBlob(dev.owner, "pending_sibling_welcomes", v1Bytes),
            )
        }

        dev.stores.preflightRecovery()
        assertEquals(listOf(expected), dev.stores.loadPendingSiblingWelcomes())

        val second = expected.copy(key = "compat-v2-key")
        dev.stores.savePendingSiblingWelcome(second)
        val loaded = dev.stores.loadPendingSiblingWelcomes()
        assertEquals(listOf(expected, second), loaded)
        val persistedRaw = assertNotNull(
            dev.db.marmotDeviceGroupBlobDao().get(dev.owner, "pending_sibling_welcomes"),
        ).bytes
        assertEquals(2, TlsReader(persistedRaw).readUint16())
    }

    @Test
    fun nonSiblingAppEventSurvivesPostCommitFailureAndColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val dir = Files.createTempDirectory("room-prep-app-event").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val slotB = b.stores.trust.load()!!.ownSlot
            val heartbeat = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(b.now + 7_200L))

            var failDispatch = true
            a.router.beforeAppEventDispatchForTest = {
                if (failDispatch) throw IllegalStateException("simulated non-sibling dispatch failure")
            }

            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(heartbeat.signedEvent))
            assertEquals(1, a.stores.loadPendingAppEvents().size)
            assertNull(a.manager.deviceGroups!!.lastActivity(slotB))

            // Cold restart A onto dbDirA with failure cleared; ensureRestored() drains PENDING_APP_EVENTS without tick().
            a.engine.cancelForWipe()
            a.close()
            databases.remove(a.db)
            failDispatch = false
            val aRestarted = Device(account, dbDir = dbDirA)
            aRestarted.engine.ensureRestored()
            assertNotNull(aRestarted.manager.deviceGroups!!.lastActivity(slotB))
            assertTrue(aRestarted.stores.loadPendingAppEvents().isEmpty())
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun postCallbackCancellationAndRollbackPreserveCapturedContinuations() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val slotB = b.stores.trust.load()!!.ownSlot
        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
        val routedStore = a.engine.store as RoutedMlsGroupStateStore

        // 1. CancellationException after sidecar write preserves captured sibling Welcome for Duplicate replay.
        val peer1 = KeyPair()
        val room1Id = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Cancel Post-Callback Room",
            creator = account,
            peerPublicKey = peer1.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer1),
        )
        val room1 = assertNotNull(b.db.chatRoomDao().findChatRoomById(room1Id))
        val carrier1 = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room1.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent
        val preCancelState = assertNotNull(a.stores.mls.load(dgId))
        var cancelOnce = true
        routedStore.afterSidecarBeforeMlsSaveForTest = { groupId ->
            if (groupId.equals(dgId, ignoreCase = true) && cancelOnce) {
                cancelOnce = false
                throw CancellationException("simulated cancellation after sidecar save")
            }
        }
        assertFailsWith<CancellationException> {
            a.router.onGroupEventOutcome(carrier1)
        }
        assertContentEquals(preCancelState, assertNotNull(a.stores.mls.load(dgId)))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier1))
        assertNotNull(a.db.chatRoomDao().findChatRoomById(room1Id))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())

        // 2. DatabaseStateRollbackException after sidecar write preserves captured non-sibling app event for Duplicate replay.
        val heartbeat = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(b.now + 7_200L))
        var rollbackOnce = true
        routedStore.afterSidecarBeforeMlsSaveForTest = { groupId ->
            if (groupId.equals(dgId, ignoreCase = true) && rollbackOnce) {
                rollbackOnce = false
                throw DatabaseStateRollbackException("simulated rollback after app-event sidecar save")
            }
        }
        assertFailsWith<DatabaseStateRollbackException> {
            a.router.onGroupEventOutcome(heartbeat.signedEvent)
        }
        assertTrue(a.stores.loadPendingAppEvents().isEmpty())
        assertNull(a.manager.deviceGroups!!.lastActivity(slotB))
        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(heartbeat.signedEvent))
        assertNotNull(a.manager.deviceGroups!!.lastActivity(slotB))
        assertTrue(a.stores.loadPendingAppEvents().isEmpty())
    }

    @Test
    fun cancellationDuringJoinSiblingWelcomeRethrowsAndPreservesContinuation() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val peer = KeyPair()
        val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Join Cancel Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer),
        )
        val room = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
        val carrier = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent

        val routedStore = a.engine.store as RoutedMlsGroupStateStore
        var cancelJoinOnce = true
        routedStore.beforeEnterStorePersistForTest = { routingId ->
            if (routingId.equals(room.routingId, ignoreCase = true) && cancelJoinOnce) {
                cancelJoinOnce = false
                throw CancellationException("simulated cancellation inside joinWithBundle")
            }
        }
        assertFailsWith<CancellationException> {
            a.router.onGroupEventOutcome(carrier)
        }
        assertEquals(1, a.stores.loadPendingSiblingWelcomes().size)
        assertNull(a.db.chatRoomDao().findChatRoomById(roomId))

        a.router.flushPendingSiblingWelcomes()
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
    }

    @Test
    fun permanentlyRefusedSiblingWelcomeIsQuarantined() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val peer = KeyPair()
        val confRoomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Confederation Refused Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer),
        )
        val confRoom = assertNotNull(b.db.chatRoomDao().findChatRoomById(confRoomId))
        a.db.confederationCeremonyDao().upsertConfederation(
            Confederation(
                id = confRoomId,
                publicKey = confRoomId,
                proposalId = "1".repeat(64),
                ceremonyId = "cer-refuse",
                name = "Confederation",
                roster = "{}",
                keyState = "00",
                genesis = "00",
                configSeq = 0L,
                rosterHash = "2".repeat(64),
                keyStateHash = "3".repeat(64),
                recoveryPackages = "{}",
            ),
        )
        val carrier = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(confRoom.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent

        assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(carrier))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        assertNull(a.db.chatRoomDao().findChatRoomById(confRoomId))
    }

    @Test
    fun delayedHistoricalNonSiblingAppEventSurvivesEpochAdvanceAndColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val baseNow = TimeUtils.now()
        val dir = Files.createTempDirectory("room-prep-hist-app-event").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, now = baseNow, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account, now = baseNow).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            val slotA = a.stores.trust.load()!!.ownSlot
            val slotB = b.stores.trust.load()!!.ownSlot

            // B emits PRIVATE_KEY_PACKAGE_HAND_OFF in epoch E (NOT delivered to A yet).
            val delayedHandoffs = b.manager.deviceGroups!!.topUpSiblings(b.now)
            assertTrue(delayedHandoffs.isNotEmpty())
            assertEquals(0, a.manager.deviceGroups!!.heldFrom(slotB, TimeUtils.now()))

            // Advance epoch E -> E + 1 via Commit and deliver ONLY the Commit to A.
            b.acked.clear()
            assertTrue(b.router.renameDevice(slotA, "Post-Commit Laptop"))
            val commitEvent = b.acked.filterIsInstance<GroupEvent>().last()
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(commitEvent))

            // First cold restart of A onto dbDirA -> MarmotDeviceGroupManager.epochClaims is empty.
            a.engine.cancelForWipe()
            a.close()
            databases.remove(a.db)
            val aRestarted1 = Device(account, now = baseNow, dbDir = dbDirA).also { it.boot("Laptop") }

            // Deliver the delayed epoch-E handoff while dispatch fails -> persisted with senderSlot == slotB!
            aRestarted1.router.beforeAppEventDispatchForTest = {
                throw IllegalStateException("simulated handoff dispatch failure")
            }
            delayedHandoffs.forEach { outbound ->
                assertEquals(DeviceGroupRouteOutcome.CONSUMED, aRestarted1.router.onGroupEventOutcome(outbound.signedEvent))
            }
            val pending = aRestarted1.stores.loadPendingAppEvents()
            assertEquals(delayedHandoffs.size, pending.size)
            assertTrue(pending.all { it.senderSlot.equals(slotB, ignoreCase = true) })
            assertEquals(0, aRestarted1.manager.deviceGroups!!.heldFrom(slotB, TimeUtils.now()))

            // Second cold restart of A -> ensureRestored() ALONE (without tick()) remaps to live leaf and applies handoff!
            aRestarted1.engine.cancelForWipe()
            aRestarted1.close()
            databases.remove(aRestarted1.db)
            val aRestarted2 = Device(account, now = TimeUtils.now(), dbDir = dbDirA)
            aRestarted2.engine.ensureRestored()
            assertTrue(aRestarted2.manager.deviceGroups!!.heldFrom(slotB, TimeUtils.now()) > 0)
            assertTrue(aRestarted2.stores.loadPendingAppEvents().isEmpty())
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun engineOwnedBackgroundDrainRecoversRetainedAppEventWithoutUiTick() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotB = b.stores.trust.load()!!.ownSlot
        val heartbeat = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(b.now + 7_200L))

        val engineRouter = assertNotNull(a.engine.deviceGroupRouter)
        a.engine.deviceGroupContinuationRetryMsForTest = 25L
        var failDispatch = true
        engineRouter.beforeAppEventDispatchForTest = {
            if (failDispatch) throw IllegalStateException("simulated transient dispatch failure")
        }

        assertEquals(DeviceGroupRouteOutcome.CONSUMED, engineRouter.onGroupEventOutcome(heartbeat.signedEvent))
        assertEquals(1, a.stores.loadPendingAppEvents().size)
        assertNull(a.manager.deviceGroups!!.lastActivity(slotB))

        // Clear fault without calling tick() or refresh(); MarmotEngine's background drain recovers autonomously.
        failDispatch = false
        val drained = withTimeoutOrNull(2_000L) {
            while (a.stores.loadPendingAppEvents().isNotEmpty()) {
                delay(25L)
            }
            true
        }
        assertTrue(drained == true)
        assertNotNull(a.manager.deviceGroups!!.lastActivity(slotB))
        a.engine.awaitDrained()
    }

    @Test
    fun epochLeafSlotsHydrationFailureDefersWithoutOverwritingHistory() = runBlocking<Unit> {
        val account = KeyPair()
        val dir = Files.createTempDirectory("room-prep-hydrate-fail").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val slotA = a.stores.trust.load()!!.ownSlot

            // B emits sibling Welcome in epoch E before epoch advance E -> E + 1.
            val peer = KeyPair()
            val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Hydration Deferred Room",
                creator = account,
                peerPublicKey = peer.pubKey.toHexKey(),
                peerKeyPackage = seedPeerKeyPackage(b.db, peer),
            )
            val room = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
            b.manager.deviceGroups!!.onChatAdmitted(room.routingId, founded = true)
            val delayedCarrier = assertNotNull(
                b.manager.deviceGroups!!.addSiblingToChat(room.routingId, slotA, b.now + 20),
            ).deviceGroupEvents.single().signedEvent

            val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
            val epochE = assertNotNull(a.engine.groupManager.getGroup(dgId)).epoch

            b.acked.clear()
            assertTrue(b.router.renameDevice(slotA, "Renamed Laptop"))
            val commitEvent = b.acked.filterIsInstance<GroupEvent>().last()
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(commitEvent))

            // Cold restart A and inject a loadEpochLeafSlots failure BEFORE hydration occurs.
            a.engine.cancelForWipe()
            a.close()
            databases.remove(a.db)
            val aRestarted = Device(account, dbDir = dbDirA)
            aRestarted.engine.ensureRestored()
            var failLoad = true
            aRestarted.stores.beforeLoadEpochLeafSlotsForTest = {
                if (failLoad) throw IllegalStateException("simulated transient blob load error")
            }

            // refresh() and delayed event delivery MUST defer closed and MUST NOT overwrite epoch E in DB.
            aRestarted.router.refresh()
            assertEquals(
                DeviceGroupRouteOutcome.DEFER_RETRY,
                aRestarted.router.onGroupEventOutcome(delayedCarrier),
            )
            assertNull(aRestarted.db.chatRoomDao().findChatRoomById(roomId))

            failLoad = false
            val persistedSlots = assertNotNull(aRestarted.stores.loadEpochLeafSlots())
            assertTrue(epochE in persistedSlots.second)

            // Redelivering delayedCarrier now hydrates epoch E and joins cleanly!
            assertEquals(
                DeviceGroupRouteOutcome.CONSUMED,
                aRestarted.router.onGroupEventOutcome(delayedCarrier),
            )
            assertNotNull(aRestarted.db.chatRoomDao().findChatRoomById(roomId))
            assertTrue(aRestarted.stores.loadPendingSiblingWelcomes().isEmpty())
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun legacyV1PendingAppEventsCoexistAndDrainWithV2Writes() = runBlocking<Unit> {
        val account = KeyPair()
        val dev = Device(account).also { it.boot("Laptop") }
        val innerJson = Event(
            id = "51".repeat(32),
            pubKey = dev.owner,
            createdAt = dev.now,
            kind = DeviceHeartbeat.KIND,
            tags = emptyArray(),
            content = DeviceHeartbeat.CONTENT,
            sig = "00".repeat(64),
        ).toJson()
        val entry1 = PendingDeviceGroupAppEvent(
            key = "v1-app-1",
            groupId = "aa".repeat(32),
            senderSlot = "",
            innerEventJson = innerJson,
            senderLeafIndex = 1,
            epoch = 2L,
            createdAt = dev.now,
        )
        val entry2 = entry1.copy(key = "v1-app-2", epoch = 3L)
        val v1Bytes = TlsWriter().apply {
            putUint16(1)
            putUint32(2L)
            listOf(entry1, entry2).forEach { entry ->
                putOpaque2(entry.key.encodeToByteArray())
                putOpaque2(entry.groupId.encodeToByteArray())
                putOpaque4(entry.innerEventJson.encodeToByteArray())
                putUint32(entry.senderLeafIndex.toLong())
                putUint64(entry.epoch)
                putUint64(entry.createdAt)
            }
        }.toByteArray()

        dev.db.withMonotonicStateAdvance {
            dev.db.marmotDeviceGroupBlobDao().upsert(
                MarmotDeviceGroupBlob(dev.owner, "pending_app_events", v1Bytes),
            )
        }

        dev.stores.preflightRecovery()
        assertEquals(listOf(entry1, entry2), dev.stores.loadPendingAppEvents())

        val v2Entry = entry1.copy(key = "v2-app-3", senderSlot = "bb".repeat(32), epoch = 4L)
        dev.stores.savePendingAppEvent(v2Entry)
        assertEquals(listOf(entry1, entry2, v2Entry), dev.stores.loadPendingAppEvents())

        dev.stores.removePendingAppEvent(entry1.key)
        assertEquals(listOf(entry2, v2Entry), dev.stores.loadPendingAppEvents())

        dev.stores.removePendingAppEvent(entry2.key)
        assertEquals(listOf(v2Entry), dev.stores.loadPendingAppEvents())
    }

    @Test
    fun postCallbackCancellationArmsEngineDrainWithoutRedelivery() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
        val peer = KeyPair()
        val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Cancel Drain Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer),
        )
        val room = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
        val carrier = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent

        val engineRouter = assertNotNull(a.engine.deviceGroupRouter)
        val routedStore = a.engine.store as RoutedMlsGroupStateStore
        a.engine.deviceGroupContinuationRetryMsForTest = 25L
        var cancelOnce = true
        routedStore.afterSidecarBeforeMlsSaveForTest = { groupId ->
            if (groupId.equals(dgId, ignoreCase = true) && cancelOnce) {
                cancelOnce = false
                throw CancellationException("simulated post-callback cancellation")
            }
        }

        assertFailsWith<CancellationException> {
            engineRouter.onGroupEventOutcome(carrier)
        }
        assertNull(a.db.chatRoomDao().findChatRoomById(roomId))

        // Without redelivering carrier and without calling tick()/refresh(), the armed engine drain recovers it!
        val recovered = withTimeoutOrNull(2_000L) {
            while (a.db.chatRoomDao().findChatRoomById(roomId) == null || a.stores.loadPendingSiblingWelcomes().isNotEmpty()) {
                delay(25L)
            }
            true
        }
        assertTrue(recovered == true)
        assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        a.engine.awaitDrained()
    }

    @Test
    fun backgroundDrainExitRearmRaceDoesNotStrandNewWork() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotB = b.stores.trust.load()!!.ownSlot
        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
        val currentEpoch = assertNotNull(a.engine.groupManager.getGroup(dgId)).epoch
        val hb1Ts = TimeUtils.now() - 100L
        val hb1 = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(hb1Ts))

        val engineRouter = assertNotNull(a.engine.deviceGroupRouter)
        a.engine.deviceGroupContinuationRetryMsForTest = 25L
        var failFirst = true
        engineRouter.beforeAppEventDispatchForTest = {
            if (failFirst) {
                failFirst = false
                throw IllegalStateException("fail once to arm drain")
            }
        }
        val reachedExitCheck = CompletableDeferred<Unit>()
        val allowExitCheck = CompletableDeferred<Unit>()
        a.engine.beforeDrainExitCheckForTest = {
            reachedExitCheck.complete(Unit)
            allowExitCheck.await()
        }

        assertEquals(DeviceGroupRouteOutcome.CONSUMED, engineRouter.onGroupEventOutcome(hb1.signedEvent))
        reachedExitCheck.await()

        // While the drain job returned remaining=false and paused right before exiting, enqueue new work & schedule!
        val hb2Ts = TimeUtils.now() - 50L
        val hb2InnerJson = Event(
            id = "52".repeat(32),
            pubKey = b.owner,
            createdAt = hb2Ts,
            kind = DeviceHeartbeat.KIND,
            tags = emptyArray(),
            content = DeviceHeartbeat.CONTENT,
            sig = "00".repeat(64),
        ).toJson()
        a.stores.savePendingAppEvent(
            PendingDeviceGroupAppEvent(
                key = "rearm-hb2",
                groupId = dgId,
                senderSlot = slotB,
                innerEventJson = hb2InnerJson,
                senderLeafIndex = 0,
                epoch = currentEpoch,
                createdAt = hb2Ts,
            ),
        )
        a.engine.schedulePendingDeviceGroupContinuationDrain()
        a.engine.beforeDrainExitCheckForTest = null
        allowExitCheck.complete(Unit)

        val drainedAll = withTimeoutOrNull(2_000L) {
            while (
                a.stores.loadPendingAppEvents().isNotEmpty() ||
                (a.manager.deviceGroups!!.lastActivity(slotB) ?: 0L) < hb2Ts
            ) {
                delay(25L)
            }
            true
        }
        assertTrue(drainedAll == true)
        assertEquals(hb2Ts, a.manager.deviceGroups!!.lastActivity(slotB))
        assertTrue(a.stores.loadPendingAppEvents().isEmpty())
        a.engine.awaitDrained()
    }

    @Test
    fun noCurrentLeafHistoricalAppEventRetainedAcrossRestartUntilLeafTagged() = runBlocking<Unit> {
        val account = KeyPair()
        val testNow = TimeUtils.now()
        val dir = Files.createTempDirectory("room-prep-no-leaf").toFile()
        val dbDirA = File(dir, "a").apply { mkdirs() }
        JvmKeyStore.lock()
        JvmKeyStore.unlock("room-prep-test".toCharArray(), dbDirA)
        try {
            val a = Device(account, now = testNow, dbDir = dbDirA).also { it.boot("Laptop") }
            val b = Device(account, now = testNow).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
            val epochBeforeC = assertNotNull(a.engine.groupManager.getGroup(dgId)).epoch

            // Pair 3rd device C on A, stopping right BEFORE C publishes its first Commit (so C has a roster entry, no tagged leaf).
            val c = Device(account, now = testNow).also { it.boot("Phone") }
            val sessionId = c.router.startPairing()
            recordDeviceKp(a, c.acked.filterIsInstance<KeyPackageEvent>().last())
            assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(c.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(a.router.confirmExistingDevice(sessionId, "Phone"))
            assertTrue(c.router.onGiftWrap(a.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
            assertTrue(c.router.confirmNewDevice())
            assertTrue(a.router.onGiftWrap(c.acked.last { it is GiftWrapEvent } as GiftWrapEvent))
            val welcomeWrapC = a.acked.last { it is GiftWrapEvent } as GiftWrapEvent
            val decodedWelcomeC = assertNotNull(DeviceGroupDelivery.unwrapWelcome(welcomeWrapC, c.manager.signer))
            c.manager.ingestWelcome(decodedWelcomeC)
            assertTrue(c.router.refresh())

            val slotA = a.stores.trust.load()!!.ownSlot
            val slotC = c.stores.trust.load()!!.ownSlot
            assertNotNull(a.manager.deviceGroups!!.roster()!!.device(slotC))

            val innerJson = Event(
                id = "53".repeat(32),
                pubKey = account.pubKey.toHexKey(),
                createdAt = TimeUtils.now(),
                kind = MarmotDeviceGroupKinds.GAP_FILL_CLAIM,
                tags = emptyArray(),
                content = GapFillClaim(slotC, slotA, "ab".repeat(32)).content(),
                sig = "00".repeat(64),
            ).toJson()
            a.stores.savePendingAppEvent(
                PendingDeviceGroupAppEvent(
                    key = "hist-c-untagged",
                    groupId = dgId,
                    senderSlot = slotC,
                    innerEventJson = innerJson,
                    senderLeafIndex = 2,
                    epoch = epochBeforeC,
                    createdAt = TimeUtils.now(),
                ),
            )

            // Cold restart A: C still has no live tagged leaf -> continuation MUST be retained, NOT silently dropped!
            a.engine.cancelForWipe()
            a.close()
            databases.remove(a.db)
            val aRestarted = Device(account, dbDir = dbDirA)
            aRestarted.engine.ensureRestored()
            assertEquals(1, aRestarted.stores.loadPendingAppEvents().size)

            // Now C completes its first Commit (tagging C's leaf) and A ingests it -> historical event dispatches & clears!
            c.router.completePendingFirstCommit()
            val cFirstCommit = c.acked.last { it is GroupEvent } as GroupEvent
            assertEquals(
                DeviceGroupRouteOutcome.CONSUMED,
                assertNotNull(aRestarted.engine.deviceGroupRouter).onGroupEventOutcome(cFirstCommit),
            )
            assertTrue(aRestarted.stores.loadPendingAppEvents().isEmpty())
            aRestarted.engine.cancelForWipe()
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dir.deleteRecursively()
        }
    }

    @Test
    fun postJoinFollowThroughCancellationDuringFlushArmsDrainWithoutRedelivery() = runBlocking<Unit> {
        val account = KeyPair()
        val testNow = TimeUtils.now()
        val rootDir = Files.createTempDirectory("room-prep-post-join-cancel").toFile()
        val dirJoined = File(rootDir, "joined").apply { mkdirs() }
        val dirAlreadyJoined = File(rootDir, "already-joined").apply { mkdirs() }
        try {
            // (a) WelcomeResult.Joined follow-through CancellationException during flushPendingSiblingWelcomes
            JvmKeyStore.lock()
            JvmKeyStore.unlock("room-prep-test".toCharArray(), dirJoined)
            val a1 = Device(account, now = testNow, dbDir = dirJoined).also { it.boot("Laptop1") }
            val b1 = Device(account, now = testNow).also { it.boot("Desktop1") }
            pairDevicesOverSas(a1, b1, label = "Desktop1")
            a1.manager.deviceGroups!!.topUpSiblings(b1.now).forEach { outbound ->
                assertTrue(b1.router.onGroupEvent(outbound.signedEvent))
            }
            val slotA1 = a1.stores.trust.load()!!.ownSlot
            val peer1 = KeyPair()
            val roomId1 = b1.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Joined Cancel Room",
                creator = account,
                peerPublicKey = peer1.pubKey.toHexKey(),
                peerKeyPackage = seedPeerKeyPackage(b1.db, peer1),
            )
            val room1 = assertNotNull(b1.db.chatRoomDao().findChatRoomById(roomId1))
            val carrier1 = assertNotNull(
                b1.manager.deviceGroups!!.addSiblingToChat(room1.routingId, slotA1, b1.now + 20),
            ).deviceGroupEvents.single().signedEvent
            val router1 = assertNotNull(a1.engine.deviceGroupRouter)
            (a1.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { groupId ->
                if (groupId.equals(room1.routingId, ignoreCase = true)) {
                    throw IllegalStateException("persist pending sibling welcome for Joined cancel test")
                }
            }
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, router1.onGroupEventOutcome(carrier1))
            assertEquals(1, a1.stores.loadPendingSiblingWelcomes().size)
            val issuedBefore1 = a1.stores.privateKeyPackages.load()!!.issued.size
            a1.engine.awaitDrained()
            a1.close()
            databases.remove(a1.db)

            val a2 = Device(account, now = testNow, dbDir = dirJoined)
            a2.engine.deviceGroupContinuationRetryMsForTest = 25L
            val a2Router = assertNotNull(a2.engine.deviceGroupRouter)
            var cancelJoinedOnce = true
            a2Router.beforeSiblingWelcomeFollowThroughForTest = { _, alreadyJoined ->
                if (!alreadyJoined && cancelJoinedOnce) {
                    cancelJoinedOnce = false
                    throw CancellationException("simulated Joined follow-through cancellation")
                }
            }
            assertFailsWith<CancellationException> {
                a2.engine.ensureRestored()
            }
            assertNotNull(a2.db.chatRoomDao().findChatRoomById(roomId1))
            assertEquals(1, a2.stores.loadPendingSiblingWelcomes().size)

            val recoveredJoined = withTimeoutOrNull(2_000L) {
                while (a2.stores.loadPendingSiblingWelcomes().isNotEmpty()) {
                    delay(25L)
                }
                true
            }
            assertTrue(recoveredJoined == true)
            assertEquals(issuedBefore1 - 1, a2.stores.privateKeyPackages.load()!!.issued.size)
            a2.engine.awaitDrained()

            // (b) WelcomeResult.AlreadyJoined follow-through CancellationException during flushPendingSiblingWelcomes
            JvmKeyStore.lock()
            JvmKeyStore.unlock("room-prep-test".toCharArray(), dirAlreadyJoined)
            val b2 = Device(account, now = testNow, dbDir = dirAlreadyJoined).also { it.boot("Laptop2") }
            val c2 = Device(account, now = testNow).also { it.boot("Desktop2") }
            pairDevicesOverSas(b2, c2, label = "Desktop2")
            b2.manager.deviceGroups!!.topUpSiblings(c2.now).forEach { outbound ->
                assertTrue(c2.router.onGroupEvent(outbound.signedEvent))
            }
            val slotB2 = b2.stores.trust.load()!!.ownSlot
            val peer2 = KeyPair()
            val roomId2 = c2.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "AlreadyJoined Cancel Room",
                creator = account,
                peerPublicKey = peer2.pubKey.toHexKey(),
                peerKeyPackage = seedPeerKeyPackage(c2.db, peer2),
            )
            val room2 = assertNotNull(c2.db.chatRoomDao().findChatRoomById(roomId2))
            val carrier2 = assertNotNull(
                c2.manager.deviceGroups!!.addSiblingToChat(room2.routingId, slotB2, c2.now + 20),
            ).deviceGroupEvents.single().signedEvent
            val router2 = assertNotNull(b2.engine.deviceGroupRouter)
            (b2.engine.store as RoutedMlsGroupStateStore).beforeMaterializeForTest = { groupId ->
                if (groupId.equals(room2.routingId, ignoreCase = true)) {
                    throw IllegalStateException("persist pending sibling welcome for AlreadyJoined cancel test")
                }
            }
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, router2.onGroupEventOutcome(carrier2))
            assertEquals(1, b2.stores.loadPendingSiblingWelcomes().size)
            val issuedBefore2 = b2.stores.privateKeyPackages.load()!!.issued.size
            b2.engine.awaitDrained()
            b2.close()
            databases.remove(b2.db)

            val b2Joined = Device(account, now = testNow, dbDir = dirAlreadyJoined)
            b2Joined.engine.deviceGroupContinuationRetryMsForTest = 60_000L
            assertNotNull(b2Joined.engine.deviceGroupRouter).beforeSiblingWelcomeFollowThroughForTest = { _, alreadyJoined ->
                if (!alreadyJoined) {
                    throw CancellationException("materialize room2 while keeping PendingSiblingWelcome")
                }
            }
            assertFailsWith<CancellationException> {
                b2Joined.engine.ensureRestored()
            }
            assertNotNull(b2Joined.db.chatRoomDao().findChatRoomById(roomId2))
            assertEquals(1, b2Joined.stores.loadPendingSiblingWelcomes().size)
            assertEquals(issuedBefore2, b2Joined.stores.privateKeyPackages.load()!!.issued.size)
            b2Joined.engine.awaitDrained()
            b2Joined.close()
            databases.remove(b2Joined.db)

            val b3 = Device(account, now = testNow, dbDir = dirAlreadyJoined)
            b3.engine.deviceGroupContinuationRetryMsForTest = 25L
            var cancelAlreadyJoinedOnce = true
            assertNotNull(b3.engine.deviceGroupRouter).beforeSiblingWelcomeFollowThroughForTest = { _, alreadyJoined ->
                if (alreadyJoined && cancelAlreadyJoinedOnce) {
                    cancelAlreadyJoinedOnce = false
                    throw CancellationException("simulated AlreadyJoined follow-through cancellation")
                }
            }
            assertFailsWith<CancellationException> {
                b3.engine.ensureRestored()
            }
            assertEquals(1, b3.stores.loadPendingSiblingWelcomes().size)

            val recoveredAlreadyJoined = withTimeoutOrNull(2_000L) {
                while (b3.stores.loadPendingSiblingWelcomes().isNotEmpty()) {
                    delay(25L)
                }
                true
            }
            assertTrue(recoveredAlreadyJoined == true)
            assertEquals(issuedBefore2 - 1, b3.stores.privateKeyPackages.load()!!.issued.size)
            assertNotNull(b3.db.chatRoomDao().findChatRoomById(roomId2))
            b3.engine.awaitDrained()
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun backgroundDrainDependencyCancellationWithRearmDoesNotStrandWork() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val peer = KeyPair()
        val roomId = b.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Drain Dep Cancel Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(b.db, peer),
        )
        val room = assertNotNull(b.db.chatRoomDao().findChatRoomById(roomId))
        val carrier = assertNotNull(
            b.manager.deviceGroups!!.addSiblingToChat(room.routingId, slotA, b.now + 20),
        ).deviceGroupEvents.single().signedEvent

        val engineRouter = assertNotNull(a.engine.deviceGroupRouter)
        val routedStore = a.engine.store as RoutedMlsGroupStateStore
        a.engine.deviceGroupContinuationRetryMsForTest = 25L
        var phase = 0
        routedStore.beforeMaterializeForTest = { groupId ->
            if (groupId.equals(room.routingId, ignoreCase = true)) {
                phase += 1
                when (phase) {
                    1 -> throw IllegalStateException("fail initial ingress to arm background drain")
                    2 -> throw CancellationException("simulated dependency cancellation inside active drain")
                }
            }
        }

        assertEquals(DeviceGroupRouteOutcome.CONSUMED, engineRouter.onGroupEventOutcome(carrier))
        assertNull(a.db.chatRoomDao().findChatRoomById(roomId))

        val recovered = withTimeoutOrNull(2_000L) {
            while (a.db.chatRoomDao().findChatRoomById(roomId) == null || a.stores.loadPendingSiblingWelcomes().isNotEmpty()) {
                delay(25L)
            }
            true
        }
        assertTrue(recovered == true)
        assertTrue(phase >= 3)
        assertTrue(a.stores.loadPendingSiblingWelcomes().isEmpty())
        a.engine.awaitDrained()
    }

    @Test
    fun misfiledOrdinaryMigrationRefusesToReopenLeftOrDeletedRoom() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()

        // (a) Left room must not be reopened during restore canonicalization, and unrelated rooms must still restore.
        val devLeft = Device(account)
        seedOwnerProfile(devLeft.db, owner, "LeftOwner")
        val unrelatedLeftRoomId = "80".repeat(32)
        val unrelatedLeftCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = unrelatedLeftRoomId,
            name = "Unrelated Left",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        devLeft.db.chatRoomDao().upsert(
            ChatRoom(
                id = unrelatedLeftRoomId,
                userPublicKey = owner,
                subject = "Unrelated Left",
                description = null,
                mlsGroupState = unrelatedLeftCreated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devLeft.db.marmotRoutingDao().upsert(MarmotRouting(unrelatedLeftCreated.routingId, unrelatedLeftRoomId))

        val leftRoomId = "81".repeat(32)
        val leftCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = leftRoomId,
            name = "Left Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val leftStateBytes = leftCreated.group.saveState().encodeTls()
        val leftAt = Instant.fromEpochSeconds(1_700_000_123L)
        devLeft.db.chatRoomDao().upsert(
            ChatRoom(
                id = leftRoomId,
                userPublicKey = owner,
                subject = "Left Room",
                description = null,
                mlsGroupState = null,
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
                leftGroupAt = leftAt,
            ),
        )
        devLeft.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = leftCreated.routingId,
                state = leftStateBytes,
            ),
        )

        devLeft.boot("LeftOwner")
        assertNotNull(devLeft.engine.groupFor(unrelatedLeftCreated.routingId))
        assertNull(devLeft.engine.groupFor(leftCreated.routingId))
        val leftRoomAfter = assertNotNull(devLeft.db.chatRoomDao().getChatRoomByIdIncludingDeleted(leftRoomId))
        assertEquals(leftAt, leftRoomAfter.leftGroupAt)
        assertNull(leftRoomAfter.mlsGroupState)
        assertNull(devLeft.db.marmotDeviceGroupStateDao().get(owner, leftCreated.routingId))
        val quarantinedLeft = assertNotNull(devLeft.stores.loadQuarantinedMisfiledRoom(leftCreated.routingId))
        assertContentEquals(leftStateBytes, quarantinedLeft.state)
        devLeft.stores.preflightRecovery()

        // (b) Deleted room must not be reopened during restore (quarantined) or live migration (fail-closed false).
        val devDeleted = Device(account)
        seedOwnerProfile(devDeleted.db, owner, "DeletedOwner")
        val unrelatedDeletedRoomId = "84".repeat(32)
        val unrelatedDeletedCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = unrelatedDeletedRoomId,
            name = "Unrelated Deleted",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        devDeleted.db.chatRoomDao().upsert(
            ChatRoom(
                id = unrelatedDeletedRoomId,
                userPublicKey = owner,
                subject = "Unrelated Deleted",
                description = null,
                mlsGroupState = unrelatedDeletedCreated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devDeleted.db.marmotRoutingDao().upsert(MarmotRouting(unrelatedDeletedCreated.routingId, unrelatedDeletedRoomId))

        val deletedRoomId = "82".repeat(32)
        val deletedCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = deletedRoomId,
            name = "Deleted Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val deletedStateBytes = deletedCreated.group.saveState().encodeTls()
        val deletedAt = Instant.fromEpochSeconds(1_700_000_456L)
        devDeleted.db.chatRoomDao().upsert(
            ChatRoom(
                id = deletedRoomId,
                userPublicKey = owner,
                subject = "Deleted Room",
                description = null,
                mlsGroupState = null,
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
                deletedAt = deletedAt,
            ),
        )
        devDeleted.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = deletedCreated.routingId,
                state = deletedStateBytes,
            ),
        )

        devDeleted.boot("DeletedOwner")
        assertNotNull(devDeleted.engine.groupFor(unrelatedDeletedCreated.routingId))
        assertNull(devDeleted.engine.groupFor(deletedCreated.routingId))
        val deletedRoomAfterBoot = assertNotNull(devDeleted.db.chatRoomDao().getChatRoomByIdIncludingDeleted(deletedRoomId))
        assertEquals(deletedAt, deletedRoomAfterBoot.deletedAt)
        assertNull(deletedRoomAfterBoot.mlsGroupState)
        assertNull(devDeleted.db.marmotDeviceGroupStateDao().get(owner, deletedCreated.routingId))
        val quarantinedDeleted = assertNotNull(devDeleted.stores.loadQuarantinedMisfiledRoom(deletedCreated.routingId))
        assertContentEquals(deletedStateBytes, quarantinedDeleted.state)
        devDeleted.stores.preflightRecovery()

        // Live migrateMisfiledOrdinaryGroup still refuses to reopen a deleted room when freshly present.
        devDeleted.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = deletedCreated.routingId,
                state = deletedStateBytes,
            ),
        )
        assertFalse(devDeleted.stores.migrateMisfiledOrdinaryGroup(deletedCreated.routingId, deletedStateBytes))
        val deletedRoomAfterLive = assertNotNull(devDeleted.db.chatRoomDao().getChatRoomByIdIncludingDeleted(deletedRoomId))
        assertEquals(deletedAt, deletedRoomAfterLive.deletedAt)
        assertNull(deletedRoomAfterLive.mlsGroupState)
        assertNotNull(devDeleted.db.marmotDeviceGroupStateDao().get(owner, deletedCreated.routingId))
    }

    @Test
    fun misfiledOrdinaryMigrationFailsClosedOnRoutingIdConflictAcrossEpochs() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val roomId = "83".repeat(32)

        fun ratchet(gen: Int, fill: Byte) = OwnSenderRatchet(
            epoch = 0L,
            leafIndex = 0,
            treeBinder = ByteArray(32) { fill },
            handshakeSecret = ByteArray(32) { fill },
            handshakeGeneration = 0,
            applicationSecret = ByteArray(32) { fill },
            applicationGeneration = gen,
        ).encodeTls()

        fun retained(epoch: Long, fill: Byte) = TlsWriter().apply {
            RetainedEpochSecrets(
                epoch = epoch,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = ByteArray(32) { fill },
            ).encodeTls(this)
        }.toByteArray()

        // (a) existing.epoch (0) < incoming.epoch (1) with distinct routingIds: quarantine misfiled copy without overwriting active or blocking restore.
        val devA = Device(account)
        seedOwnerProfile(devA.db, owner, "ConflictA")
        val unrelatedRoomIdA = "85".repeat(32)
        val unrelatedA = MarmotGroupFactory.create(
            creator = account,
            roomId = unrelatedRoomIdA,
            name = "Unrelated A",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        devA.db.chatRoomDao().upsert(
            ChatRoom(
                id = unrelatedRoomIdA,
                userPublicKey = owner,
                subject = "Unrelated A",
                description = null,
                mlsGroupState = unrelatedA.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devA.db.marmotRoutingDao().upsert(MarmotRouting(unrelatedA.routingId, unrelatedRoomIdA))

        val groupActiveA = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Active A",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val groupOtherA = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Other A",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        assertNotEquals(groupActiveA.routingId.lowercase(), groupOtherA.routingId.lowercase())
        groupOtherA.group.commit()

        val activeStateA = groupActiveA.group.saveState().encodeTls()
        val activeRatchetA = ratchet(gen = 11, fill = 0x11)
        val activeExporterA = ByteArray(32) { 0x1A }
        val misfiledStateA = groupOtherA.group.saveState().encodeTls()
        val misfiledRetainedA = retained(epoch = 1L, fill = 0x2B)

        devA.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Active A",
                description = null,
                mlsGroupState = activeStateA.toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devA.db.marmotRoutingDao().upsert(MarmotRouting(groupActiveA.routingId, roomId))
        devA.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(roomId, epoch = 0L, leafIndex = 0, applicationGeneration = 11, record = activeRatchetA),
        )
        devA.db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(roomId, epoch = 0L, senderDataSecret = ByteArray(0), encryptionSecret = ByteArray(0), leafCount = 1, exporterSecret = activeExporterA),
        )
        devA.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(ownerPublicKey = owner, nostrGroupId = groupOtherA.routingId, state = misfiledStateA),
        )
        devA.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(ownerPublicKey = owner, nostrGroupId = groupOtherA.routingId, epoch = 1L, record = misfiledRetainedA),
        )

        devA.boot("ConflictA")
        assertNotNull(devA.engine.groupFor(groupActiveA.routingId))
        assertNotNull(devA.engine.groupFor(unrelatedA.routingId))
        assertNull(devA.engine.groupFor(groupOtherA.routingId))
        assertEquals(activeStateA.toHex(), assertNotNull(devA.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)
        assertEquals(groupActiveA.routingId.lowercase(), devA.db.marmotRoutingDao().activeRoutingIdFor(roomId).lowercase())
        assertContentEquals(activeRatchetA, assertNotNull(devA.db.marmotSenderRatchetDao().forChatRoomId(roomId)).record)
        assertContentEquals(activeExporterA, devA.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).single().exporterSecret)
        assertNull(devA.db.marmotDeviceGroupStateDao().get(owner, groupOtherA.routingId))
        assertTrue(devA.db.marmotDeviceGroupRetainedEpochDao().get(owner, groupOtherA.routingId).isEmpty())
        val quarantinedA = assertNotNull(devA.stores.loadQuarantinedMisfiledRoom(groupOtherA.routingId))
        assertContentEquals(misfiledStateA, quarantinedA.state)
        assertContentEquals(misfiledRetainedA, quarantinedA.retainedEpochs.single())
        devA.stores.preflightRecovery()

        // (b) existing.epoch (1) >= incoming.epoch (0) with distinct routingIds: quarantine misfiled copy, preserve active, restore unrelated rooms.
        val devB = Device(account)
        seedOwnerProfile(devB.db, owner, "ConflictB")
        val unrelatedRoomIdB = "86".repeat(32)
        val unrelatedB = MarmotGroupFactory.create(
            creator = account,
            roomId = unrelatedRoomIdB,
            name = "Unrelated B",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        devB.db.chatRoomDao().upsert(
            ChatRoom(
                id = unrelatedRoomIdB,
                userPublicKey = owner,
                subject = "Unrelated B",
                description = null,
                mlsGroupState = unrelatedB.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devB.db.marmotRoutingDao().upsert(MarmotRouting(unrelatedB.routingId, unrelatedRoomIdB))

        val groupActiveB = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Active B",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        groupActiveB.group.commit()
        val groupOtherB = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Other B",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        assertNotEquals(groupActiveB.routingId.lowercase(), groupOtherB.routingId.lowercase())

        val activeStateB = groupActiveB.group.saveState().encodeTls()
        val activeRatchetB = ratchet(gen = 22, fill = 0x31)
        val activeExporterB = ByteArray(32) { 0x3A }
        val misfiledStateB = groupOtherB.group.saveState().encodeTls()
        val misfiledRetainedB = retained(epoch = 0L, fill = 0x4B)

        devB.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Active B",
                description = null,
                mlsGroupState = activeStateB.toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        devB.db.marmotRoutingDao().upsert(MarmotRouting(groupActiveB.routingId, roomId))
        devB.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(roomId, epoch = 1L, leafIndex = 0, applicationGeneration = 22, record = activeRatchetB),
        )
        devB.db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(roomId, epoch = 1L, senderDataSecret = ByteArray(0), encryptionSecret = ByteArray(0), leafCount = 1, exporterSecret = activeExporterB),
        )
        devB.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(ownerPublicKey = owner, nostrGroupId = groupOtherB.routingId, state = misfiledStateB),
        )
        devB.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(ownerPublicKey = owner, nostrGroupId = groupOtherB.routingId, epoch = 0L, record = misfiledRetainedB),
        )

        devB.boot("ConflictB")
        assertNotNull(devB.engine.groupFor(groupActiveB.routingId))
        assertNotNull(devB.engine.groupFor(unrelatedB.routingId))
        assertNull(devB.engine.groupFor(groupOtherB.routingId))
        assertEquals(activeStateB.toHex(), assertNotNull(devB.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)
        assertEquals(groupActiveB.routingId.lowercase(), devB.db.marmotRoutingDao().activeRoutingIdFor(roomId).lowercase())
        assertContentEquals(activeRatchetB, assertNotNull(devB.db.marmotSenderRatchetDao().forChatRoomId(roomId)).record)
        assertContentEquals(activeExporterB, devB.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).single().exporterSecret)
        assertNull(devB.db.marmotDeviceGroupStateDao().get(owner, groupOtherB.routingId))
        assertTrue(devB.db.marmotDeviceGroupRetainedEpochDao().get(owner, groupOtherB.routingId).isEmpty())
        val quarantinedB = assertNotNull(devB.stores.loadQuarantinedMisfiledRoom(groupOtherB.routingId))
        assertContentEquals(misfiledStateB, quarantinedB.state)
        assertContentEquals(misfiledRetainedB, quarantinedB.retainedEpochs.single())
        devB.stores.preflightRecovery()
    }

    @Test
    fun repeatedQuarantinePreservesPriorSnapshotsAndAuxiliaryMaterial() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "RepeatQuarantine")

        val roomId = "87".repeat(32)
        val unrelatedRoomId = "88".repeat(32)
        val unrelated = MarmotGroupFactory.create(
            creator = account,
            roomId = unrelatedRoomId,
            name = "Unrelated RQ",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = unrelatedRoomId,
                userPublicKey = owner,
                subject = "Unrelated RQ",
                description = null,
                mlsGroupState = unrelated.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(unrelated.routingId, unrelatedRoomId))

        // Active room claims roomId under its own routingId; misfiled group shares roomId with a distinct routingId.
        val groupActive = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Active RQ",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val activeStateBytes = groupActive.group.saveState().encodeTls()
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Active RQ",
                description = null,
                mlsGroupState = activeStateBytes.toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(groupActive.routingId, roomId))

        val misfiledGroup = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Misfiled RQ",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        assertNotEquals(groupActive.routingId.lowercase(), misfiledGroup.routingId.lowercase())

        val stateEpoch0 = misfiledGroup.group.saveState().encodeTls()
        misfiledGroup.group.commit()
        misfiledGroup.group.commit()
        val stateEpoch2 = misfiledGroup.group.saveState().encodeTls()
        misfiledGroup.group.commit()
        val stateEpoch3 = misfiledGroup.group.saveState().encodeTls()

        val ratchetEpoch2 = OwnSenderRatchet(
            epoch = 2L,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x11 },
            handshakeSecret = ByteArray(32) { 0x12 },
            handshakeGeneration = 1,
            applicationSecret = ByteArray(32) { 0x13 },
            applicationGeneration = 9,
        ).encodeTls()
        val convEpoch2 = TlsWriter().apply {
            putUint8(1)
            putUint16(0)
            putUint16(0)
        }.toByteArray()

        fun retainedFor(epoch: Long, fill: Byte) = TlsWriter().apply {
            RetainedEpochSecrets(
                epoch = epoch,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = ByteArray(32) { fill },
            ).encodeTls(this)
        }.toByteArray()

        val retained1 = retainedFor(epoch = 1L, fill = 0x21)
        val retained0 = retainedFor(epoch = 0L, fill = 0x20)
        val retained2 = retainedFor(epoch = 2L, fill = 0x22)

        // 1st preflight: quarantine epoch 2 with ratchet, convergenceWindow, and retained epoch 1.
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = misfiledGroup.routingId,
                state = stateEpoch2,
                senderRatchet = ratchetEpoch2,
                convergenceWindow = convEpoch2,
            ),
        )
        dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                ownerPublicKey = owner,
                nostrGroupId = misfiledGroup.routingId,
                epoch = 1L,
                record = retained1,
            ),
        )
        dev.boot("RepeatQuarantine")
        val afterFirst = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(misfiledGroup.routingId))
        assertEquals(1, afterFirst.snapshots.size)
        assertContentEquals(stateEpoch2, afterFirst.state)

        // 2nd preflight: an OLDER state-only row (epoch 0, null ratchet/conv, distinct retained0) appears for the same routingId.
        // Prior epoch-2 state, ratchetEpoch2, convEpoch2, and retained1 MUST NOT be erased!
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = misfiledGroup.routingId,
                state = stateEpoch0,
                senderRatchet = null,
                convergenceWindow = null,
            ),
        )
        dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                ownerPublicKey = owner,
                nostrGroupId = misfiledGroup.routingId,
                epoch = 0L,
                record = retained0,
            ),
        )
        dev.stores.preflightRecovery()
        val afterSecond = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(misfiledGroup.routingId))
        assertEquals(2, afterSecond.snapshots.size)
        assertEquals(listOf(2L, 0L), afterSecond.snapshots.map { it.epoch })
        assertContentEquals(stateEpoch2, afterSecond.state)
        assertContentEquals(ratchetEpoch2, assertNotNull(afterSecond.senderRatchet))
        assertContentEquals(convEpoch2, assertNotNull(afterSecond.convergenceWindow))
        assertEquals(2, afterSecond.retainedEpochs.size)
        assertTrue(afterSecond.retainedEpochs.any { it.contentEquals(retained1) })
        assertTrue(afterSecond.retainedEpochs.any { it.contentEquals(retained0) })
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, misfiledGroup.routingId))
        assertTrue(dev.db.marmotDeviceGroupRetainedEpochDao().get(owner, misfiledGroup.routingId).isEmpty())

        // 3rd preflight: a NEWER state-only row (epoch 3, null ratchet/conv, rewind-ordered retained sequence) preserves ALL snapshots, exact retained order (including A -> B -> A duplicates), and auxiliary fallbacks.
        val retained1b = retainedFor(epoch = 1L, fill = 0x29)
        val rewindSequence = listOf(retained1, retained1b, retained1, retained2)
        val rewindBlob = TlsWriter().apply {
            putUint16(1)
            putUint32(rewindSequence.size.toLong())
            rewindSequence.forEach { putOpaque4(it) }
        }.toByteArray()
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = misfiledGroup.routingId,
                state = stateEpoch3,
                senderRatchet = null,
                convergenceWindow = null,
            ),
        )
        dev.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = "retained_epochs:${misfiledGroup.routingId.lowercase()}",
                bytes = rewindBlob,
            ),
        )
        dev.stores.preflightRecovery()
        val afterThird = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(misfiledGroup.routingId))
        assertEquals(3, afterThird.snapshots.size)
        assertEquals(listOf(3L, 2L, 0L), afterThird.snapshots.map { it.epoch })
        assertContentEquals(stateEpoch3, afterThird.state)
        assertContentEquals(ratchetEpoch2, assertNotNull(afterThird.senderRatchet))
        assertContentEquals(convEpoch2, assertNotNull(afterThird.convergenceWindow))
        val epoch3Retained = afterThird.snapshots.first().retainedEpochs
        assertEquals(rewindSequence.size, epoch3Retained.size)
        rewindSequence.indices.forEach { idx ->
            assertContentEquals(rewindSequence[idx], epoch3Retained[idx])
        }
        assertEquals(6, afterThird.retainedEpochs.size)

        // Suffix binding check: quarantined blob stored under another routingId fails closed.
        val digest3 = afterThird.snapshots.first().digest
        val existingBlob = assertNotNull(
            dev.db.marmotDeviceGroupBlobDao().get(owner, "quarantined_misfiled_room:${misfiledGroup.routingId.lowercase()}:$digest3"),
        )
        val wrongRoutingId = "ff".repeat(32)
        dev.db.marmotDeviceGroupBlobDao().upsert(
            existingBlob.copy(name = "quarantined_misfiled_room:$wrongRoutingId:$digest3"),
        )
        assertFailsWith<IllegalArgumentException> { dev.stores.loadQuarantinedMisfiledRoom(wrongRoutingId) }
        assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }
        dev.db.marmotDeviceGroupBlobDao().delete(owner, "quarantined_misfiled_room:$wrongRoutingId:$digest3")

        // Digest binding check: mismatched content-address digest fails closed.
        val wrongDigest = "00".repeat(32)
        dev.db.marmotDeviceGroupBlobDao().upsert(
            existingBlob.copy(name = "quarantined_misfiled_room:${misfiledGroup.routingId.lowercase()}:$wrongDigest"),
        )
        assertFailsWith<IllegalArgumentException> { dev.stores.loadQuarantinedMisfiledRoom(misfiledGroup.routingId) }
        assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }
        dev.db.marmotDeviceGroupBlobDao().delete(owner, "quarantined_misfiled_room:${misfiledGroup.routingId.lowercase()}:$wrongDigest")
        dev.stores.preflightRecovery()
    }

    @Test
    fun repeatedQuarantinePreservesSeventeenSnapshotsAndOverSixteenMiBAggregate() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "LargeQuarantine")

        // (a) 17 distinct snapshots for the same refused routingId all survive without eviction.
        val roomIdA = "89".repeat(32)
        val activeA = MarmotGroupFactory.create(
            creator = account,
            roomId = roomIdA,
            name = "Active 17",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomIdA,
                userPublicKey = owner,
                subject = "Active 17",
                description = null,
                mlsGroupState = activeA.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(activeA.routingId, roomIdA))

        val misfiledA = MarmotGroupFactory.create(
            creator = account,
            roomId = roomIdA,
            name = "Misfiled 17",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        assertNotEquals(activeA.routingId.lowercase(), misfiledA.routingId.lowercase())
        val expectedStates = mutableListOf<ByteArray>()
        repeat(17) { step ->
            if (step > 0) misfiledA.group.commit()
            val bytes = misfiledA.group.saveState().encodeTls()
            expectedStates += bytes
            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = misfiledA.routingId,
                    state = bytes,
                ),
            )
            dev.stores.preflightRecovery()
        }
        val loaded17 = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(misfiledA.routingId))
        assertEquals(17, loaded17.snapshots.size)
        assertEquals((16L downTo 0L).toList(), loaded17.snapshots.map { it.epoch })
        for (epoch in 0..16) {
            val snap = loaded17.snapshots.single { it.epoch == epoch.toLong() }
            assertContentEquals(expectedStates[epoch], snap.state)
        }

        // (b) Aggregate > 16 MiB across 5 independent content-addressed blobs survives intact.
        val roomIdB = "8a".repeat(32)
        val activeB = MarmotGroupFactory.create(
            creator = account,
            roomId = roomIdB,
            name = "Active >16MiB",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomIdB,
                userPublicKey = owner,
                subject = "Active >16MiB",
                description = null,
                mlsGroupState = activeB.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(activeB.routingId, roomIdB))

        val misfiledB = MarmotGroupFactory.create(
            creator = account,
            roomId = roomIdB,
            name = "Misfiled >16MiB",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        assertNotEquals(activeB.routingId.lowercase(), misfiledB.routingId.lowercase())
        val expectedLarge = mutableListOf<Pair<ByteArray, ByteArray>>()
        var totalWindowBytes = 0L
        repeat(5) { idx ->
            if (idx > 0) misfiledB.group.commit()
            val stateBytes = misfiledB.group.saveState().encodeTls()
            val windowBytes = TlsWriter().apply {
                putUint8(1)
                putUint16(0)
                putUint16(1)
                putUint64(idx.toLong())
                putOpaqueVarInt(ByteArray(3_500_000) { (idx + 1).toByte() })
            }.toByteArray()
            totalWindowBytes += windowBytes.size
            expectedLarge += stateBytes to windowBytes
            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = misfiledB.routingId,
                    state = stateBytes,
                    convergenceWindow = windowBytes,
                ),
            )
            dev.stores.preflightRecovery()
        }
        assertTrue(totalWindowBytes > 16L * 1024L * 1024L)
        val loadedLarge = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(misfiledB.routingId))
        assertEquals(5, loadedLarge.snapshots.size)
        for (idx in 0 until 5) {
            val snap = loadedLarge.snapshots.single { it.epoch == idx.toLong() }
            assertContentEquals(expectedLarge[idx].first, snap.state)
            assertContentEquals(expectedLarge[idx].second, assertNotNull(snap.convergenceWindow))
        }
        dev.stores.preflightRecovery()
    }

    @Test
    fun legacyQuarantinedMisfiledBlobsMigrateTransactionallyToContentAddressedRecords() = runBlocking<Unit> {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "LegacyQuarantine")

        val activeRoomId = "a1".repeat(32)
        val activeRoomGroup = MarmotGroupFactory.create(
            creator = account,
            roomId = activeRoomId,
            name = "Active Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = activeRoomId,
                userPublicKey = owner,
                subject = "Active Room",
                description = null,
                mlsGroupState = activeRoomGroup.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(activeRoomGroup.routingId, activeRoomId))

        // Unrelated ordinary room that must survive boot alongside legacy migration.
        val unrelatedRoomId = "a2".repeat(32)
        val unrelatedGroup = MarmotGroupFactory.create(
            creator = account,
            roomId = unrelatedRoomId,
            name = "Unrelated Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = unrelatedRoomId,
                userPublicKey = owner,
                subject = "Unrelated Room",
                description = null,
                mlsGroupState = unrelatedGroup.group.saveState().encodeTls().toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(unrelatedGroup.routingId, unrelatedRoomId))

        fun writeSnapshotBody(
            writer: TlsWriter,
            stateBytes: ByteArray,
            ratchet: ByteArray?,
            convWindow: ByteArray?,
            retained: List<ByteArray>,
        ) {
            writer.putOpaque4(stateBytes)
            if (ratchet != null) {
                writer.putUint16(1)
                writer.putOpaque4(ratchet)
            } else {
                writer.putUint16(0)
            }
            if (convWindow != null) {
                writer.putUint16(1)
                writer.putOpaque4(convWindow)
            } else {
                writer.putUint16(0)
            }
            writer.putUint32(retained.size.toLong())
            retained.forEach { writer.putOpaque4(it) }
        }

        fun retainedFor(epoch: Long, fill: Byte) = TlsWriter().apply {
            RetainedEpochSecrets(
                epoch = epoch,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = ByteArray(32) { fill },
            ).encodeTls(this)
        }.toByteArray()

        // (a) Round-9 bare v1 blob with ratchet, convergenceWindow, and 4-entry A -> B -> A retainedEpochs.
        val misfiledA = MarmotGroupFactory.create(
            creator = account,
            roomId = "a3".repeat(32),
            name = "Misfiled Legacy A",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val routingIdA = misfiledA.routingId.lowercase()
        val stateA0 = misfiledA.group.saveState().encodeTls()
        val ratchetA = OwnSenderRatchet(
            epoch = 0L,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x31 },
            handshakeSecret = ByteArray(32) { 0x32 },
            handshakeGeneration = 1,
            applicationSecret = ByteArray(32) { 0x33 },
            applicationGeneration = 4,
        ).encodeTls()
        val convA = TlsWriter().apply {
            putUint8(1)
            putUint16(0)
            putUint16(0)
        }.toByteArray()
        val ret1a = retainedFor(1L, 0x41)
        val ret1b = retainedFor(1L, 0x42)
        val ret2 = retainedFor(2L, 0x43)
        val rewindA = listOf(ret1a, ret1b, ret1a, ret2)
        val legacyV1Bytes = TlsWriter().apply {
            putUint16(1)
            putOpaque2(routingIdA.encodeToByteArray())
            writeSnapshotBody(this, stateA0, ratchetA, convA, rewindA)
        }.toByteArray()
        dev.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = "quarantined_misfiled_room:$routingIdA",
                bytes = legacyV1Bytes,
            ),
        )

        // (b) Round-10 bare v2 blob (epochs 2 and 0) coexisting with an existing epoch-3 content-addressed blob.
        val misfiledB = MarmotGroupFactory.create(
            creator = account,
            roomId = "a4".repeat(32),
            name = "Misfiled Legacy B",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val routingIdB = misfiledB.routingId.lowercase()
        val stateB0 = misfiledB.group.saveState().encodeTls()
        misfiledB.group.commit()
        misfiledB.group.commit()
        val stateB2 = misfiledB.group.saveState().encodeTls()
        misfiledB.group.commit()
        val stateB3 = misfiledB.group.saveState().encodeTls()

        val epoch3BlobBytes = TlsWriter().apply {
            putUint16(1)
            putOpaque2(routingIdB.encodeToByteArray())
            writeSnapshotBody(this, stateB3, null, null, emptyList())
        }.toByteArray()
        val digestB3 = sha256(epoch3BlobBytes).toHex().lowercase()
        dev.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = "quarantined_misfiled_room:$routingIdB:$digestB3",
                bytes = epoch3BlobBytes,
            ),
        )

        val legacyV2Bytes = TlsWriter().apply {
            putUint16(2)
            putOpaque2(routingIdB.encodeToByteArray())
            putUint32(2L)
            writeSnapshotBody(this, stateB2, null, null, listOf(ret2))
            writeSnapshotBody(this, stateB0, null, null, emptyList())
        }.toByteArray()
        dev.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = "quarantined_misfiled_room:$routingIdB",
                bytes = legacyV2Bytes,
            ),
        )

        // (c) Boot succeeds, preserves active + unrelated rooms, deletes bare legacy blobs, and migrates to content-addressed records.
        dev.boot("LegacyQuarantineBoot")
        assertNotNull(dev.db.chatRoomDao().findChatRoomById(activeRoomId))
        assertNotNull(dev.db.chatRoomDao().findChatRoomById(unrelatedRoomId))
        assertNotNull(dev.engine.groupFor(activeRoomGroup.routingId))
        assertNotNull(dev.engine.groupFor(unrelatedGroup.routingId))
        assertNull(dev.db.marmotDeviceGroupBlobDao().get(owner, "quarantined_misfiled_room:$routingIdA"))
        assertNull(dev.db.marmotDeviceGroupBlobDao().get(owner, "quarantined_misfiled_room:$routingIdB"))

        val loadedA = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingIdA))
        assertEquals(1, loadedA.snapshots.size)
        val snapA = loadedA.snapshots.single()
        assertContentEquals(stateA0, snapA.state)
        assertContentEquals(ratchetA, assertNotNull(snapA.senderRatchet))
        assertContentEquals(convA, assertNotNull(snapA.convergenceWindow))
        assertEquals(rewindA.size, snapA.retainedEpochs.size)
        rewindA.indices.forEach { idx ->
            assertContentEquals(rewindA[idx], snapA.retainedEpochs[idx])
        }
        val blobsA = dev.db.marmotDeviceGroupBlobDao().getByNameRange(
            owner,
            "quarantined_misfiled_room:$routingIdA:",
            "quarantined_misfiled_room:$routingIdA;",
        )
        assertEquals(1, blobsA.size)
        assertEquals("quarantined_misfiled_room:$routingIdA:${snapA.digest}", blobsA.single().name)
        assertEquals(snapA.digest, sha256(blobsA.single().bytes).toHex().lowercase())

        val loadedB = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingIdB))
        assertEquals(listOf(3L, 2L, 0L), loadedB.snapshots.map { it.epoch })
        val blobsB = dev.db.marmotDeviceGroupBlobDao().getByNameRange(
            owner,
            "quarantined_misfiled_room:$routingIdB:",
            "quarantined_misfiled_room:$routingIdB;",
        )
        assertEquals(3, blobsB.size)
        assertEquals(
            loadedB.snapshots.map { "quarantined_misfiled_room:$routingIdB:${it.digest}" }.toSet(),
            blobsB.map { it.name }.toSet(),
        )
        blobsB.forEach { blob ->
            val digestFromName = blob.name.substringAfterLast(':')
            assertEquals(digestFromName, sha256(blob.bytes).toHex().lowercase())
        }

        // (d) Bare legacy blob whose internal routingId mismatches its name suffix fails closed without deletion.
        val wrongSuffix = "ff".repeat(32)
        val mismatchName = "quarantined_misfiled_room:$wrongSuffix"
        dev.db.marmotDeviceGroupBlobDao().upsert(
            MarmotDeviceGroupBlob(
                ownerPublicKey = owner,
                name = mismatchName,
                bytes = legacyV1Bytes,
            ),
        )
        assertFailsWith<IllegalArgumentException> { dev.stores.preflightRecovery() }
        assertNotNull(dev.db.marmotDeviceGroupBlobDao().get(owner, mismatchName))
        dev.db.marmotDeviceGroupBlobDao().delete(owner, mismatchName)
        dev.stores.preflightRecovery()
    }

    @Test
    fun concurrentOrdinaryIngressDeviceGroupCommitAndSettlementDoNotDeadlock() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())

        val peer = KeyPair()
        val roomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Ordinary Lock Order Room",
            creator = account,
            peerPublicKey = peer.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(a.db, peer),
        )
        val room = assertNotNull(a.db.chatRoomDao().findChatRoomById(roomId))
        val ordinaryEvent = a.engine.groupManager.encryptForSend(room.routingId, """{"kind":9,"content":"hello"}""".encodeToByteArray())
        val wrappedOrdinary = NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(
                    ordinaryEvent.mlsCiphertext,
                    ordinaryEvent.groupEventKey,
                ),
                nostrGroupId = room.routingId,
            ),
        )
        val ordinaryWire = NostrEvent(
            id = wrappedOrdinary.id,
            pubKey = wrappedOrdinary.pubKey,
            kind = wrappedOrdinary.kind,
            tags = wrappedOrdinary.tags,
            content = wrappedOrdinary.content,
            sig = wrappedOrdinary.sig,
            createdAt = Instant.fromEpochSeconds(wrappedOrdinary.createdAt),
        )

        val routedStore = a.engine.store as RoutedMlsGroupStateStore
        // (a) Latch device-group commit (renameDevice -> applyStaged) right before store persist while ordinary NostrDao.storeNostrEvent runs concurrently.
        val renameHitPersist = CompletableDeferred<Unit>()
        val releaseRenamePersist = CompletableDeferred<Unit>()
        val latchedOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        routedStore.beforeEnterStorePersistForTest = { id ->
            if (id.equals(dgId, ignoreCase = true) && latchedOnce.compareAndSet(true, false)) {
                renameHitPersist.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseRenamePersist.await() }
            }
        }

        val renameJob = launch(Dispatchers.IO) {
            assertTrue(a.router.renameDevice(slotA, "Renamed Laptop"))
        }
        try {
            withTimeout(10_000L) { renameHitPersist.await() }
            val ordinaryJob = launch(Dispatchers.IO) {
                a.db.nostrDao().storeNostrEvent(
                    nostrEvent = ordinaryWire,
                    relayURL = "wss://relay.invalid",
                    synchronizationRelayURLs = listOf("wss://relay.invalid"),
                    level = 0,
                    activeKeyPair = account,
                )
            }
            // Give ordinary ingress a chance to hit stateTransitionMutex while renameDevice holds MlsGroupManager -> writer.
            delay(100L)
            releaseRenamePersist.complete(Unit)
            withTimeout(10_000L) {
                renameJob.join()
                ordinaryJob.join()
            }
        } finally {
            releaseRenamePersist.complete(Unit)
            routedStore.beforeEnterStorePersistForTest = null
        }

        // (b) Latch hidden processDeviceGroupEvent right before store persist while ordinary processGroupEvent and settleLater run concurrently.
        val hb = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(TimeUtils.now() + 10L))
        val hiddenHitPersist = CompletableDeferred<Unit>()
        val releaseHiddenPersist = CompletableDeferred<Unit>()
        val hiddenLatchOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        routedStore.beforeEnterStorePersistForTest = { id ->
            if (id.equals(dgId, ignoreCase = true) && hiddenLatchOnce.compareAndSet(true, false)) {
                hiddenHitPersist.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseHiddenPersist.await() }
            }
        }

        val hiddenJob = launch(Dispatchers.IO) {
            a.engine.processDeviceGroupEvent(hb.signedEvent)
        }
        try {
            withTimeout(10_000L) { hiddenHitPersist.await() }
            val ordinaryProcessJob = launch(Dispatchers.IO) {
                a.engine.processGroupEvent(wrappedOrdinary)
            }
            val settleJob = launch(Dispatchers.IO) {
                a.engine.withStateTransition { a.engine.inbound.settleDueConvergence() }
            }
            delay(100L)
            releaseHiddenPersist.complete(Unit)
            withTimeout(10_000L) {
                hiddenJob.join()
                ordinaryProcessJob.join()
                settleJob.join()
            }
        } finally {
            releaseHiddenPersist.complete(Unit)
            routedStore.beforeEnterStorePersistForTest = null
        }
        assertEquals("Renamed Laptop", a.stores.trust.load()?.let { a.manager.deviceGroups!!.roster()?.device(slotA)?.label })
    }

    private suspend fun openForkConvergencePassOn(device: Device): String {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        val roomId = alice.createGroup("Real Settler Room")
        val bobBundle = bob.makeBundle()
        val aliceJoinBob = alice.commitLocally(roomId) { alice.manager.addMember(roomId, bobBundle.keyPackage.toTlsBytes()) }
        val (_, joinedBobRoomId) = bob.manager.processWelcome(assertNotNull(aliceJoinBob.welcomeBytes), bobBundle)
        bob.inbound.trackGroup(joinedBobRoomId)
        alice.commitLocally(roomId) {
            val staged = alice.manager.stageAppDataUpdate(
                roomId,
                com.vitorpamplona.marmot.appComponents.AdminPolicyV1.COMPONENT_ID,
                com.vitorpamplona.marmot.appComponents.AdminPolicyV1.of(
                    listOf(alice.keyPair.pubKey, bob.keyPair.pubKey),
                ).encode(),
            )
            alice.manager.installState(roomId, staged.pendingState)
            staged.result
        }
        assertIs<GroupEventResult.CommitProcessed>(bob.inbound.processGroupEvent(alice.lastCommitEvent(roomId)))
        alice.inviteApp(device.db, device.marmotRepository, device.keys, roomId)
        assertIs<GroupEventResult.CommitProcessed>(bob.inbound.processGroupEvent(alice.lastCommitEvent(roomId)))

        val peerX = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val peerY = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        alice.commitLocally(roomId) { alice.manager.addMember(roomId, peerX.toTlsBytes()) }
        bob.commitLocally(roomId) { bob.manager.addMember(roomId, peerY.toTlsBytes()) }
        MarmotStandIn.storeInApp(device.db, device.keys, alice.lastCommitEvent(roomId))
        MarmotStandIn.storeInApp(device.db, device.keys, bob.lastCommitEvent(roomId))
        assertTrue(device.engine.inbound.openConvergencePasses().containsKey(roomId))
        return roomId
    }

    @Test
    fun hiddenApplicationEventSaveSerializesAgainstSettlementWithoutStaleOverwrite() = runBlocking<Unit> {
        val account = KeyPair()
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val a = Device(account, engineScope = engineScope).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        val releaseSave = CompletableDeferred<Unit>()
        try {
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
            val hb = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(TimeUtils.now() + 20L))

            a.engine.convergenceSettleTickMsForTest = 20L
            val settlementEntered = java.util.concurrent.atomic.AtomicBoolean(false)
            a.engine.beforeSettleDueConvergenceForTest = {
                settlementEntered.set(true)
            }

            val roomId = openForkConvergencePassOn(a)

            val enteredBetweenSnapshotAndSave = CompletableDeferred<Unit>()
            a.engine.beforeSaveHiddenApplicationMessageForTest = { groupId ->
                if (groupId.equals(dgId, ignoreCase = true)) {
                    enteredBetweenSnapshotAndSave.complete(Unit)
                    releaseSave.await()
                }
            }
            val hiddenJob = launch(Dispatchers.IO) {
                a.engine.processDeviceGroupEvent(hb.signedEvent)
            }
            withTimeout(10_000L) { enteredBetweenSnapshotAndSave.await() }
            // Reset flag after entering the latch in case a 20ms tick fired before `hiddenJob` entered,
            // then prove the real background settler on `engineScope` stays blocked across multiple 20ms ticks.
            settlementEntered.set(false)
            delay(150L)
            assertFalse(
                settlementEntered.get(),
                "Real background convergence settler must not enter between hidden snapshot capture and store save",
            )
            a.engine.beforeSaveHiddenApplicationMessageForTest = null
            releaseSave.complete(Unit)
            hiddenJob.join()

            val settled = withTimeoutOrNull(10_000L) {
                while (a.engine.inbound.openConvergencePasses().isNotEmpty()) {
                    delay(20L)
                }
                true
            }
            assertTrue(settled == true, "Real background convergence settler must settle open pass after save releases")
            assertTrue(settlementEntered.get())
            val liveRoomBytes = assertNotNull(a.engine.groupManager.getGroup(roomId)).saveState().encodeTls()
            assertContentEquals(liveRoomBytes, assertNotNull(a.engine.store.load(roomId)))
            val liveDgBytes = assertNotNull(a.engine.groupManager.getGroup(dgId)).saveState().encodeTls()
            assertContentEquals(liveDgBytes, assertNotNull(a.stores.mls.load(dgId)))
        } finally {
            releaseSave.complete(Unit)
            a.engine.beforeSaveHiddenApplicationMessageForTest = null
            a.engine.beforeSettleDueConvergenceForTest = null
            a.engine.awaitDrained()
            engineScope.cancelAndJoin()
        }
    }

    @Test
    fun ordinaryIngressSerializesAgainstRemainingDeviceGroupManagerMutations() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        b.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(a.router.onGroupEvent(outbound.signedEvent))
        }
        a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(b.router.onGroupEvent(outbound.signedEvent))
        }
        val slotB = b.stores.trust.load()!!.ownSlot

        val peer1 = KeyPair()
        val siblingRoomId = a.db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Sibling Race Room",
            creator = account,
            peerPublicKey = peer1.pubKey.toHexKey(),
            peerKeyPackage = seedPeerKeyPackage(a.db, peer1),
        )
        val siblingRoom = assertNotNull(a.db.chatRoomDao().findChatRoomById(siblingRoomId))
        val siblingCarrier = assertNotNull(
            a.manager.deviceGroups!!.addSiblingToChat(siblingRoom.routingId, slotB, a.now + 10L),
        ).deviceGroupEvents.single().signedEvent

        val peerStandIn = MarmotStandIn()
        val ordinaryRoomId = peerStandIn.createGroup("Ordinary Ingress Room")
        peerStandIn.inviteApp(b.db, b.marmotRepository, account, ordinaryRoomId)
        val ordinaryRoom = assertNotNull(b.db.chatRoomDao().findChatRoomById(ordinaryRoomId))
        suspend fun makeOrdinaryWire(text: String): NostrEvent {
            val payload = com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent.build(
                pubKey = peerStandIn.keyPair.pubKey.toHexKey(),
                kind = 9,
                content = text,
                createdAt = b.now + 10L,
            ).encodeToPayload()
            val signed = peerStandIn.outbound.buildGroupEventFromBytes(ordinaryRoom.routingId, payload).signedEvent
            return NostrEvent(
                id = signed.id,
                pubKey = signed.pubKey,
                kind = signed.kind,
                tags = signed.tags,
                content = signed.content,
                sig = signed.sig,
                createdAt = Instant.fromEpochSeconds(signed.createdAt),
            )
        }
        val ordinaryWire1 = makeOrdinaryWire("msg-1")
        val ordinaryWire2 = makeOrdinaryWire("msg-2")

        val routedStore = b.engine.store as RoutedMlsGroupStateStore
        // (a) Latch sibling Welcome join/materialization (holding MlsGroupManager mutex) before Room persist
        // while ordinary NostrDao.storeNostrEvent enters outer @Transaction under withStateTransition.
        val siblingHitPersist = CompletableDeferred<Unit>()
        val releaseSiblingPersist = CompletableDeferred<Unit>()
        val siblingOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        routedStore.beforeEnterStorePersistForTest = { id ->
            if (id.equals(siblingRoom.routingId, ignoreCase = true) && siblingOnce.compareAndSet(true, false)) {
                siblingHitPersist.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseSiblingPersist.await() }
            }
        }
        val siblingJob = launch(Dispatchers.IO) {
            assertEquals(DeviceGroupRouteOutcome.CONSUMED, b.router.onGroupEventOutcome(siblingCarrier))
        }
        try {
            withTimeout(10_000L) { siblingHitPersist.await() }
            val ordinaryJob1 = launch(Dispatchers.IO) {
                b.db.nostrDao().storeNostrEvent(
                    nostrEvent = ordinaryWire1,
                    relayURL = "wss://relay.invalid",
                    synchronizationRelayURLs = listOf("wss://relay.invalid"),
                    level = 0,
                    activeKeyPair = account,
                )
            }
            delay(100L)
            releaseSiblingPersist.complete(Unit)
            withTimeout(10_000L) {
                siblingJob.join()
                ordinaryJob1.join()
            }
        } finally {
            releaseSiblingPersist.complete(Unit)
            routedStore.beforeEnterStorePersistForTest = null
        }
        assertNotNull(b.db.chatRoomDao().findChatRoomById(siblingRoomId))

        // (b) Latch ordinary outer-tx NostrDao.storeNostrEvent inside store.save while tick() and
        // completeLocalUnlink() run concurrently; neither deadlocks and unlink clears cleanly.
        val ordinaryHitPersist = CompletableDeferred<Unit>()
        val releaseOrdinaryPersist = CompletableDeferred<Unit>()
        val ordinaryOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        routedStore.beforeEnterStorePersistForTest = { id ->
            if (id.equals(ordinaryRoom.routingId, ignoreCase = true) && ordinaryOnce.compareAndSet(true, false)) {
                ordinaryHitPersist.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseOrdinaryPersist.await() }
            }
        }
        val ordinaryJob2 = launch(Dispatchers.IO) {
            b.db.nostrDao().storeNostrEvent(
                nostrEvent = ordinaryWire2,
                relayURL = "wss://relay.invalid",
                synchronizationRelayURLs = listOf("wss://relay.invalid"),
                level = 0,
                activeKeyPair = account,
            )
        }
        try {
            withTimeout(10_000L) { ordinaryHitPersist.await() }
            val tickJob = launch(Dispatchers.IO) { b.router.tick() }
            val unlinkJob = launch(Dispatchers.IO) { assertTrue(b.router.completeLocalUnlink()) }
            delay(100L)
            releaseOrdinaryPersist.complete(Unit)
            withTimeout(10_000L) {
                ordinaryJob2.join()
                tickJob.join()
                unlinkJob.join()
            }
        } finally {
            releaseOrdinaryPersist.complete(Unit)
            routedStore.beforeEnterStorePersistForTest = null
        }
        assertNull(b.stores.trust.load()?.trustedNostrGroupId)
        assertFalse(b.router.state.value.isLinked)
    }

    @Test
    fun dispatchPendingAppEventSerializesSenderResolutionAndDispatchAgainstSettlement() = runBlocking<Unit> {
        val account = KeyPair()
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val a = Device(account, engineScope = engineScope).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        val releaseDispatch = CompletableDeferred<Unit>()
        try {
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val slotB = b.stores.trust.load()!!.ownSlot
            val hb = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(b.now + 7_200L))

            a.engine.convergenceSettleTickMsForTest = 20L
            val settlementEntered = java.util.concurrent.atomic.AtomicBoolean(false)
            a.engine.beforeSettleDueConvergenceForTest = {
                settlementEntered.set(true)
            }
            openForkConvergencePassOn(a)

            val reachedDispatch = CompletableDeferred<Unit>()
            a.router.beforeAppEventDispatchForTest = {
                reachedDispatch.complete(Unit)
                releaseDispatch.await()
            }
            val hiddenJob = launch(Dispatchers.IO) {
                assertEquals(DeviceGroupRouteOutcome.CONSUMED, a.router.onGroupEventOutcome(hb.signedEvent))
            }
            withTimeout(10_000L) { reachedDispatch.await() }
            settlementEntered.set(false)
            delay(150L)
            assertFalse(
                settlementEntered.get(),
                "Background convergence settler must not run between sender resolution and groups.onAppEvent",
            )
            a.router.beforeAppEventDispatchForTest = null
            releaseDispatch.complete(Unit)
            hiddenJob.join()

            val settled = withTimeoutOrNull(10_000L) {
                while (a.engine.inbound.openConvergencePasses().isNotEmpty()) {
                    delay(20L)
                }
                true
            }
            assertTrue(settled == true)
            assertTrue(settlementEntered.get())
            assertNotNull(a.manager.deviceGroups!!.lastActivity(slotB))
        } finally {
            releaseDispatch.complete(Unit)
            a.router.beforeAppEventDispatchForTest = null
            a.engine.beforeSettleDueConvergenceForTest = null
            a.engine.awaitDrained()
            engineScope.cancelAndJoin()
        }
    }

    @Test
    fun capacityRecoveryRefreshSerializesAgainstOrdinaryOuterTxIngress() = runBlocking<Unit> {
        val account = KeyPair()
        val a = Device(account).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        pairDevicesOverSas(a, b, label = "Desktop")
        b.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
            assertTrue(a.router.onGroupEvent(outbound.signedEvent))
        }
        val slotA = a.stores.trust.load()!!.ownSlot
        val dgId = assertNotNull(b.manager.deviceGroups!!.deviceGroupNostrId())
        val dgEpoch = assertNotNull(b.engine.groupManager.getGroup(dgId)).epoch

        val peerStandIn = MarmotStandIn()
        val ordinaryRoomId = peerStandIn.createGroup("Capacity Race Room")
        peerStandIn.inviteApp(b.db, b.marmotRepository, account, ordinaryRoomId)
        val ordinaryRoom = assertNotNull(b.db.chatRoomDao().findChatRoomById(ordinaryRoomId))
        val payload = com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent.build(
            pubKey = peerStandIn.keyPair.pubKey.toHexKey(),
            kind = 9,
            content = "capacity-ordinary",
            createdAt = b.now + 10L,
        ).encodeToPayload()
        val ordinarySigned = peerStandIn.outbound.buildGroupEventFromBytes(ordinaryRoom.routingId, payload).signedEvent
        val ordinaryWire = NostrEvent(
            id = ordinarySigned.id,
            pubKey = ordinarySigned.pubKey,
            kind = ordinarySigned.kind,
            tags = ordinarySigned.tags,
            content = ordinarySigned.content,
            sig = ordinarySigned.sig,
            createdAt = Instant.fromEpochSeconds(ordinarySigned.createdAt),
        )

        val paddedTag = "x".repeat(1_047_950)
        repeat(4) { idx ->
            val paddedEvent = NostrSignerInternal(account).sign<Event>(
                createdAt = b.now,
                kind = MarmotDeviceGroupKinds.HEARTBEAT,
                tags = arrayOf(arrayOf("pad", paddedTag)),
                content = "",
            )
            b.stores.savePendingAppEvent(
                PendingDeviceGroupAppEvent(
                    key = "${dgId.lowercase()}:pad-$idx",
                    groupId = dgId,
                    senderSlot = slotA,
                    innerEventJson = paddedEvent.toJson(),
                    senderLeafIndex = 0,
                    epoch = dgEpoch,
                    createdAt = b.now,
                ),
            )
        }
        val hb = assertNotNull(a.manager.deviceGroups!!.heartbeatDue(a.now + 7_200L))
        assertFalse(
            b.stores.hasPendingAppEventCapacityFor(hb.signedEvent.content.encodeToByteArray().size),
            "Pre-seeded pending app events must trigger capacity-recovery refresh",
        )

        val routedStore = b.engine.store as RoutedMlsGroupStateStore
        val ordinaryHitPersist = CompletableDeferred<Unit>()
        val releaseOrdinaryPersist = CompletableDeferred<Unit>()
        val ordinaryOnce = java.util.concurrent.atomic.AtomicBoolean(true)
        routedStore.beforeEnterStorePersistForTest = { id ->
            if (id.equals(ordinaryRoom.routingId, ignoreCase = true) && ordinaryOnce.compareAndSet(true, false)) {
                ordinaryHitPersist.complete(Unit)
                kotlinx.coroutines.runBlocking { releaseOrdinaryPersist.await() }
            }
        }
        val ordinaryJob = launch(Dispatchers.IO) {
            b.db.nostrDao().storeNostrEvent(
                nostrEvent = ordinaryWire,
                relayURL = "wss://relay.invalid",
                synchronizationRelayURLs = listOf("wss://relay.invalid"),
                level = 0,
                activeKeyPair = account,
            )
        }
        try {
            withTimeout(10_000L) { ordinaryHitPersist.await() }
            val hiddenJob = async(Dispatchers.IO) { b.router.onGroupEventOutcome(hb.signedEvent) }
            delay(100L)
            releaseOrdinaryPersist.complete(Unit)
            withTimeout(10_000L) {
                ordinaryJob.join()
                assertEquals(DeviceGroupRouteOutcome.CONSUMED, hiddenJob.await())
            }
        } finally {
            releaseOrdinaryPersist.complete(Unit)
            routedStore.beforeEnterStorePersistForTest = null
        }
        assertTrue(b.stores.loadPendingAppEvents().isEmpty())
    }

    @Test
    fun manualReindexConvergenceSerializesAgainstHiddenSnapshotAndSave() = runBlocking<Unit> {
        val account = KeyPair()
        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val a = Device(account, engineScope = engineScope).also { it.boot("Laptop") }
        val b = Device(account).also { it.boot("Desktop") }
        val releaseSave = CompletableDeferred<Unit>()
        try {
            pairDevicesOverSas(a, b, label = "Desktop")
            a.manager.deviceGroups!!.topUpSiblings(b.now).forEach { outbound ->
                assertTrue(b.router.onGroupEvent(outbound.signedEvent))
            }
            val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
            val hb = assertNotNull(b.manager.deviceGroups!!.heartbeatDue(TimeUtils.now() + 30L))

            a.engine.convergenceSettleTickMsForTest = 60_000L
            val resolveEntered = java.util.concurrent.atomic.AtomicBoolean(false)
            a.engine.beforeSettleDueConvergenceForTest = {
                resolveEntered.set(true)
            }
            val roomId = openForkConvergencePassOn(a)

            val enteredBetweenSnapshotAndSave = CompletableDeferred<Unit>()
            a.engine.beforeSaveHiddenApplicationMessageForTest = { groupId ->
                if (groupId.equals(dgId, ignoreCase = true)) {
                    enteredBetweenSnapshotAndSave.complete(Unit)
                    releaseSave.await()
                }
            }
            val hiddenJob = launch(Dispatchers.IO) {
                a.engine.processDeviceGroupEvent(hb.signedEvent)
            }
            withTimeout(10_000L) { enteredBetweenSnapshotAndSave.await() }
            resolveEntered.set(false)
            val reindexJob = launch(Dispatchers.IO) {
                a.db.nostrDao().reindexMarmotGroupEvents(roomId, account)
            }
            delay(150L)
            assertFalse(
                resolveEntered.get(),
                "Manual reindex convergence resolution must not enter between hidden snapshot capture and store save",
            )
            a.engine.beforeSaveHiddenApplicationMessageForTest = null
            releaseSave.complete(Unit)
            withTimeout(10_000L) {
                hiddenJob.join()
                reindexJob.join()
            }
            assertTrue(resolveEntered.get())
            assertTrue(a.engine.inbound.openConvergencePasses().isEmpty())
            val liveRoomBytes = assertNotNull(a.engine.groupManager.getGroup(roomId)).saveState().encodeTls()
            assertContentEquals(liveRoomBytes, assertNotNull(a.engine.store.load(roomId)))
            val liveDgBytes = assertNotNull(a.engine.groupManager.getGroup(dgId)).saveState().encodeTls()
            assertContentEquals(liveDgBytes, assertNotNull(a.stores.mls.load(dgId)))
        } finally {
            releaseSave.complete(Unit)
            a.engine.beforeSaveHiddenApplicationMessageForTest = null
            a.engine.beforeSettleDueConvergenceForTest = null
            a.engine.awaitDrained()
            engineScope.cancelAndJoin()
        }
    }

    @Test
    fun `misfiled same-epoch migration preserves furthest compatible sender ratchet on cold restore`() = runBlocking {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "SameEpochRatchetOwner")

        val roomId = "8b".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Same Epoch Ratchet Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val routingId = created.routingId
        val baseEpoch0Bytes = created.group.saveState().encodeTls()

        // Advance active copy to generation 1, and a same-branch misfiled copy to generation 3.
        val activeGroup = MlsGroup.restore(MlsGroupState.decodeTls(baseEpoch0Bytes), MarmotGroupPolicy)
        activeGroup.encrypt("msg-0".encodeToByteArray())
        val activeRatchetGen1 = assertNotNull(activeGroup.exportOwnSenderRatchet())
        assertEquals(1, activeRatchetGen1.applicationGeneration)

        val misfiledGroup = MlsGroup.restore(MlsGroupState.decodeTls(baseEpoch0Bytes), MarmotGroupPolicy)
        repeat(3) { idx ->
            misfiledGroup.encrypt("misfiled-$idx".encodeToByteArray())
        }
        val misfiledRatchetGen3 = assertNotNull(misfiledGroup.exportOwnSenderRatchet())
        assertEquals(3, misfiledRatchetGen3.applicationGeneration)

        dev.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = owner,
                subject = "Same Epoch Ratchet Room",
                description = null,
                mlsGroupState = baseEpoch0Bytes.toHex(),
                joinedGroupAt = Instant.fromEpochSeconds(1_700_000_000L),
            ),
        )
        dev.db.marmotRoutingDao().upsert(MarmotRouting(routingId, roomId))
        dev.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = roomId,
                epoch = activeRatchetGen1.epoch,
                leafIndex = activeRatchetGen1.leafIndex,
                applicationGeneration = activeRatchetGen1.applicationGeneration,
                record = activeRatchetGen1.encodeTls(),
            ),
        )
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = baseEpoch0Bytes,
                senderRatchet = misfiledRatchetGen3.encodeTls(),
            ),
        )

        dev.boot("AdvanceSameEpochRatchet")

        val migratedRatchetRow = assertNotNull(dev.db.marmotSenderRatchetDao().forChatRoomId(roomId))
        assertEquals(3, migratedRatchetRow.applicationGeneration)
        val decodedMigrated = assertNotNull(OwnSenderRatchet.decodeTlsOrNull(migratedRatchetRow.record))
        assertEquals(3, decodedMigrated.applicationGeneration)

        // Cold restore must resume at generation 3 rather than rolling back to 0 or 1.
        val coldRestored = MlsGroup.restore(
            MlsGroupState.decodeTls(assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState!!.hexToByteArray()),
            MarmotGroupPolicy,
        )
        assertTrue(coldRestored.restoreOwnSenderRatchet(decodedMigrated))
        assertEquals(3, assertNotNull(coldRestored.exportOwnSenderRatchet()).applicationGeneration)
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))

        // Reverse direction: a stale compatible misfiled ratchet (gen 2) must not overwrite gen 5.
        val aheadGroup = MlsGroup.restore(MlsGroupState.decodeTls(baseEpoch0Bytes), MarmotGroupPolicy)
        repeat(5) { idx ->
            aheadGroup.encrypt("ahead-$idx".encodeToByteArray())
        }
        val aheadRatchetGen5 = assertNotNull(aheadGroup.exportOwnSenderRatchet())
        assertEquals(5, aheadRatchetGen5.applicationGeneration)
        dev.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = roomId,
                epoch = aheadRatchetGen5.epoch,
                leafIndex = aheadRatchetGen5.leafIndex,
                applicationGeneration = aheadRatchetGen5.applicationGeneration,
                record = aheadRatchetGen5.encodeTls(),
            ),
        )

        val staleGroup = MlsGroup.restore(MlsGroupState.decodeTls(baseEpoch0Bytes), MarmotGroupPolicy)
        repeat(2) { idx ->
            staleGroup.encrypt("stale-$idx".encodeToByteArray())
        }
        val staleRatchetGen2 = assertNotNull(staleGroup.exportOwnSenderRatchet())
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = baseEpoch0Bytes,
                senderRatchet = staleRatchetGen2.encodeTls(),
            ),
        )

        dev.stores.preflightRecovery()

        val preservedRow = assertNotNull(dev.db.marmotSenderRatchetDao().forChatRoomId(roomId))
        assertEquals(5, preservedRow.applicationGeneration)
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
    }

    @Test
    fun `misfiled migration preserves convergence window via quarantine and refuses live drop`() = runBlocking {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "ConvergenceOwner")

        val roomId = "9c".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Convergence Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val routingId = created.routingId
        val stateBytes = created.group.saveState().encodeTls()
        val windowBytes = TlsWriter().apply {
            putUint8(1)
            putUint16(0)
            putUint16(0)
        }.toByteArray()

        // Live migration must refuse to delete a misfiled row that carries a non-null convergenceWindow.
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = stateBytes,
                convergenceWindow = windowBytes,
            ),
        )
        assertFalse(dev.stores.migrateMisfiledOrdinaryGroup(routingId, stateBytes))
        assertNotNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertNull(dev.db.chatRoomDao().findChatRoomById(roomId))

        // Startup preflight must quarantine the row with its convergenceWindow intact rather than dropping it.
        dev.boot("QuarantineConvergence")
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertNull(dev.db.chatRoomDao().findChatRoomById(roomId))
        val quarantined = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingId))
        assertContentEquals(windowBytes, assertNotNull(quarantined.convergenceWindow))
        assertContentEquals(stateBytes, quarantined.state)
    }

    @Test
    fun `normal materialization enforces routing ownership and epoch monotonic guards`() = runBlocking {
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        val dev = Device(account)
        seedOwnerProfile(dev.db, owner, "NormalMatGuardOwner")

        val roomId = "ac".repeat(32)
        val epoch0Created = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Active Guarded Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val routingId = epoch0Created.routingId
        val epoch0Bytes = epoch0Created.group.saveState().encodeTls()

        val advancedGroup = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
        advancedGroup.commit()
        val epoch1Bytes = advancedGroup.saveState().encodeTls()

        assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch1Bytes))
        assertEquals(epoch1Bytes.toHex(), assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)

        // Delayed Welcome at older epoch 0 must NOT overwrite active epoch-1 state.
        assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch0Bytes))
        assertEquals(epoch1Bytes.toHex(), assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)

        // Conflicting routing id targeting the same active roomId must be refused.
        val otherCreated = MarmotGroupFactory.create(
            creator = account,
            roomId = roomId,
            name = "Active Guarded Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        assertNotEquals(routingId.lowercase(), otherCreated.routingId.lowercase())
        assertFalse(SiblingRoomMaterializer.materialize(dev.db, owner, otherCreated.routingId, otherCreated.group.saveState().encodeTls()))
        assertEquals(routingId.lowercase(), dev.db.marmotRoutingDao().activeRoutingIdFor(roomId).lowercase())
        assertEquals(epoch1Bytes.toHex(), assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)
    }

    @Test
    fun `divergent higher-epoch misfiled state omitting removal is refused and quarantined`() = runBlocking {
        val creator = KeyPair()
        val removedMember = KeyPair()
        val owner = creator.pubKey.toHexKey()
        val removedHex = removedMember.pubKey.toHexKey()
        val dev = Device(creator)
        seedOwnerProfile(dev.db, owner, "RemovalGuardOwner")

        val roomId = "bc".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = creator,
            roomId = roomId,
            name = "Removal Protected Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val removedKp = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(removedMember))
        created.group.addMember(removedKp.keyPackage.toTlsBytes())
        val sharedWithRemovedBytes = created.group.saveState().encodeTls()
        val routingId = created.routingId

        // Active branch removes the member at epoch 2.
        val activeBranch = MlsGroup.restore(MlsGroupState.decodeTls(sharedWithRemovedBytes), MarmotGroupPolicy)
        activeBranch.removeMember(1)
        val activeEpoch2Bytes = activeBranch.saveState().encodeTls()
        val activeRatchetBytes = OwnSenderRatchet(
            epoch = activeBranch.epoch,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x10 },
            handshakeSecret = ByteArray(32) { 0x11 },
            handshakeGeneration = 1,
            applicationSecret = ByteArray(32) { 0x12 },
            applicationGeneration = 9,
        ).encodeTls()
        val activeExporter = ByteArray(32) { 0x13 }

        // Forked branch advances to higher epoch 3 WITHOUT removing the member.
        val forkBranch = MlsGroup.restore(MlsGroupState.decodeTls(sharedWithRemovedBytes), MarmotGroupPolicy)
        forkBranch.commit()
        forkBranch.commit()
        assertTrue(forkBranch.epoch > activeBranch.epoch)
        val forkHigherEpochBytes = forkBranch.saveState().encodeTls()
        val forkRatchetBytes = OwnSenderRatchet(
            epoch = forkBranch.epoch,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x40 },
            handshakeSecret = ByteArray(32) { 0x41 },
            handshakeGeneration = 0,
            applicationSecret = ByteArray(32) { 0x42 },
            applicationGeneration = 1,
        ).encodeTls()
        val forkRetainedBytes = TlsWriter().apply {
            RetainedEpochSecrets(
                epoch = forkBranch.epoch - 1,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 2,
                exporterSecret = ByteArray(32) { 0x44 },
            ).encodeTls(this)
        }.toByteArray()

        assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, activeEpoch2Bytes))
        dev.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = roomId,
                epoch = activeBranch.epoch,
                leafIndex = 0,
                applicationGeneration = 9,
                record = activeRatchetBytes,
            ),
        )
        dev.db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = roomId,
                epoch = activeBranch.epoch,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = activeExporter,
            ),
        )

        // Direct higher-epoch materialization against active room MUST be refused without re-admitting removed member.
        assertFalse(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, forkHigherEpochBytes))
        val afterDirectRefusal = assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(activeEpoch2Bytes.toHex(), afterDirectRefusal.chatRoom.mlsGroupState)
        assertTrue(afterDirectRefusal.localParticipants.none { it.participant.participantPublicKey.equals(removedHex, ignoreCase = true) })

        // Live misfiled migration MUST refuse without overwriting or deleting source state.
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = forkHigherEpochBytes,
                senderRatchet = forkRatchetBytes,
            ),
        )
        dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                epoch = forkBranch.epoch - 1,
                record = forkRetainedBytes,
            ),
        )
        assertFalse(dev.stores.migrateMisfiledOrdinaryGroup(routingId, forkHigherEpochBytes))
        assertNotNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertEquals(activeEpoch2Bytes.toHex(), assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)

        // Startup preflight MUST preserve active room, ratchet, and retained secrets while quarantining the fork.
        dev.boot("QuarantineHigherFork")
        val preserved = assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId))
        assertEquals(activeEpoch2Bytes.toHex(), preserved.chatRoom.mlsGroupState)
        assertTrue(preserved.localParticipants.none { it.participant.participantPublicKey.equals(removedHex, ignoreCase = true) })
        assertContentEquals(activeRatchetBytes, assertNotNull(dev.db.marmotSenderRatchetDao().forChatRoomId(roomId)).record)
        val retainedAfter = dev.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).single()
        assertContentEquals(activeExporter, retainedAfter.exporterSecret)

        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertTrue(dev.db.marmotDeviceGroupRetainedEpochDao().get(owner, routingId).isEmpty())
        val quarantined = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingId))
        assertContentEquals(forkHigherEpochBytes, quarantined.state)
        assertContentEquals(forkRatchetBytes, assertNotNull(quarantined.senderRatchet))
        assertEquals(1, quarantined.retainedEpochs.size)
        assertContentEquals(forkRetainedBytes, quarantined.retainedEpochs.single())
    }

    @Test
    fun `lower-epoch divergent misfiled state is refused live and quarantined on startup`() = runBlocking {
        val creator = KeyPair()
        val owner = creator.pubKey.toHexKey()
        val dev = Device(creator)
        seedOwnerProfile(dev.db, owner, "LowerForkOwner")

        val roomId = "cd".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = creator,
            roomId = roomId,
            name = "Lower Fork Protected Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val sharedEpoch0Bytes = created.group.saveState().encodeTls()
        val routingId = created.routingId

        // Active branch advances to epoch 2.
        val activeBranch = MlsGroup.restore(MlsGroupState.decodeTls(sharedEpoch0Bytes), MarmotGroupPolicy)
        activeBranch.commit()
        activeBranch.commit()
        val activeEpoch2Bytes = activeBranch.saveState().encodeTls()
        val activeRatchetBytes = OwnSenderRatchet(
            epoch = activeBranch.epoch,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x20 },
            handshakeSecret = ByteArray(32) { 0x21 },
            handshakeGeneration = 2,
            applicationSecret = ByteArray(32) { 0x22 },
            applicationGeneration = 7,
        ).encodeTls()
        val activeExporter = ByteArray(32) { 0x23 }

        // Lower-epoch divergent branch advances once to epoch 1 on a separate fork.
        val lowerForkBranch = MlsGroup.restore(MlsGroupState.decodeTls(sharedEpoch0Bytes), MarmotGroupPolicy)
        lowerForkBranch.commit()
        assertTrue(lowerForkBranch.epoch < activeBranch.epoch)
        val lowerForkBytes = lowerForkBranch.saveState().encodeTls()
        val lowerForkRatchetBytes = OwnSenderRatchet(
            epoch = lowerForkBranch.epoch,
            leafIndex = 0,
            treeBinder = ByteArray(32) { 0x50 },
            handshakeSecret = ByteArray(32) { 0x51 },
            handshakeGeneration = 0,
            applicationSecret = ByteArray(32) { 0x52 },
            applicationGeneration = 3,
        ).encodeTls()
        val lowerForkRetainedBytes = TlsWriter().apply {
            RetainedEpochSecrets(
                epoch = lowerForkBranch.epoch,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = ByteArray(32) { 0x54 },
            ).encodeTls(this)
        }.toByteArray()

        assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, activeEpoch2Bytes))
        dev.db.marmotSenderRatchetDao().upsert(
            MarmotSenderRatchet(
                chatRoomId = roomId,
                epoch = activeBranch.epoch,
                leafIndex = 0,
                applicationGeneration = 7,
                record = activeRatchetBytes,
            ),
        )
        dev.db.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = roomId,
                epoch = activeBranch.epoch,
                senderDataSecret = ByteArray(0),
                encryptionSecret = ByteArray(0),
                leafCount = 1,
                exporterSecret = activeExporter,
            ),
        )
        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = lowerForkBytes,
                senderRatchet = lowerForkRatchetBytes,
            ),
        )
        dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                epoch = lowerForkBranch.epoch,
                record = lowerForkRetainedBytes,
            ),
        )

        // Live migration must refuse to discard an unverified lower-epoch misfiled state.
        assertFalse(dev.stores.migrateMisfiledOrdinaryGroup(routingId, lowerForkBytes))
        assertNotNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertEquals(activeEpoch2Bytes.toHex(), assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)

        // Startup preflight must quarantine the lower-epoch snapshot rather than dropping it.
        dev.boot("QuarantineLowerFork")
        assertEquals(activeEpoch2Bytes.toHex(), assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.mlsGroupState)
        assertContentEquals(activeRatchetBytes, assertNotNull(dev.db.marmotSenderRatchetDao().forChatRoomId(roomId)).record)
        assertContentEquals(activeExporter, dev.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).single().exporterSecret)
        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertTrue(dev.db.marmotDeviceGroupRetainedEpochDao().get(owner, routingId).isEmpty())
        val quarantined = assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingId))
        assertContentEquals(lowerForkBytes, quarantined.state)
        assertContentEquals(lowerForkRatchetBytes, assertNotNull(quarantined.senderRatchet))
        assertEquals(1, quarantined.retainedEpochs.size)
        assertContentEquals(lowerForkRetainedBytes, quarantined.retainedEpochs.single())
    }

    @Test
    fun `outer-transaction restore excludes misfiled rows and post-restore quarantine evicts cached groups`() = runBlocking {
        val creator = KeyPair()
        val owner = creator.pubKey.toHexKey()
        val dev = Device(creator)
        seedOwnerProfile(dev.db, owner, "OuterTxOwner")

        val roomId = "de".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = creator,
            roomId = roomId,
            name = "Quarantined Cached Room",
            description = null,
            adminPublicKeys = listOf(owner),
            relays = listOf("wss://relay.invalid"),
            profile = MarmotProfile.CURRENT,
        )
        val routingId = created.routingId
        val misfiledStateBytes = created.group.saveState().encodeTls()
        val windowBytes = TlsWriter().apply {
            putUint8(1)
            putUint16(0)
            putUint16(0)
        }.toByteArray()

        dev.db.marmotDeviceGroupStateDao().upsert(
            MarmotDeviceGroupState(
                ownerPublicKey = owner,
                nostrGroupId = routingId,
                state = misfiledStateBytes,
                convergenceWindow = windowBytes,
            ),
        )

        // First restore inside an outer Room TX runs read-only preflight and MUST NOT load or expose misfiled state.
        dev.db.withWriteTransaction {
            dev.engine.ensureRestored()
            assertNull(dev.engine.groupManager.getGroup(routingId))
            assertNull(dev.engine.groupFor(routingId))
        }
        assertNull(dev.engine.groupManager.getGroup(routingId))
        assertNotNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))

        // Even if a misfiled group ended up cached in memory (e.g. failed adoptGroup leaves it in map),
        // post-restore quarantine MUST evict it.
        val cachedMisfiled = MlsGroup.restore(MlsGroupState.decodeTls(misfiledStateBytes), MarmotGroupPolicy)
        assertTrue(runCatching { dev.engine.groupManager.adoptGroup(routingId, cachedMisfiled) }.isFailure)
        assertNotNull(dev.engine.groupManager.getGroup(routingId))

        // Run post-restore outside any outer transaction.
        dev.engine.ensureRestored()

        assertNull(dev.db.marmotDeviceGroupStateDao().get(owner, routingId))
        assertNotNull(dev.stores.loadQuarantinedMisfiledRoom(routingId))
        assertNull(dev.engine.groupManager.getGroup(routingId))
        assertNull(dev.engine.groupFor(routingId))
    }

    @Test
    fun `quarantined active room post-restore preserves retained epochs decrypts prior epoch and retains window on commit`() = runBlocking {
        val dbDir = Files.createTempDirectory("retained-quarantine").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("retained-quarantine-test".toCharArray(), dbDir)
        try {
            val creator = KeyPair()
            val owner = creator.pubKey.toHexKey()
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "RetainedQuarantineOwner")

            val roomId = "df".repeat(32)
            val created = MarmotGroupFactory.create(
                creator = creator,
                roomId = roomId,
                name = "Quarantined Active Retained",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val routingId = created.routingId
            val epoch0Bytes = created.group.saveState().encodeTls()
            assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch0Bytes))

            // Build an encrypted delayed epoch-0 application message from a separate clone of epoch 0.
            val epoch0Sender = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
            val delayedPlaintext = "delayed-epoch-0-quarantined".encodeToByteArray()
            val delayedCiphertext = epoch0Sender.encrypt(delayedPlaintext)

            // Advance active room from epoch 0 -> epoch 1 via real engine commit so epoch 0 is retained durably.
            dev.boot("SeedRetainedQuarantine")
            val epoch0Exporter = dev.engine.groupManager.exporterSecret(routingId)
            dev.engine.groupManager.commit(routingId)
            val retainedAfterCommit1 = dev.engine.store.loadRetainedEpochs(routingId)
            assertEquals(1, retainedAfterCommit1.size)

            // Seed a divergent misfiled copy at epoch 0 so startup preflight quarantines it while active room stays at epoch 1.
            val fork = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
            fork.encrypt("divergent-branch".encodeToByteArray())
            val misfiledForkBytes = fork.saveState().encodeTls()
            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    state = misfiledForkBytes,
                ),
            )

            // Reboot onto a fresh engine sharing the persisted DB; outer-TX restore runs read-only preflight,
            // then post-restore quarantines & reloads active room via full per-group restore.
            dev.close()
            databases.remove(dev.db)
            val dev2 = Device(creator, dbDir = dbDir)
            dev2.db.withWriteTransaction {
                dev2.engine.ensureRestored()
            }
            dev2.engine.ensureRestored()

            assertNull(dev2.db.marmotDeviceGroupStateDao().get(owner, routingId))
            assertNotNull(dev2.stores.loadQuarantinedMisfiledRoom(routingId))
            val retainedExportersBefore = dev2.engine.groupManager.retainedExporterSecrets(routingId)
            assertTrue(
                retainedExportersBefore.any { it.contentEquals(epoch0Exporter) },
                "post-restore full reload must preserve epoch-0 exporter secret",
            )
            val decrypted = assertNotNull(dev2.engine.groupManager.decryptOrNull(routingId, delayedCiphertext))
            assertContentEquals(delayedPlaintext, decrypted.content)

            // A subsequent commit (epoch 1 -> epoch 2) must keep epoch 0 in the retained window alongside epoch 1.
            dev2.engine.groupManager.commit(routingId)
            val retainedExportersAfter = dev2.engine.groupManager.retainedExporterSecrets(routingId)
            assertTrue(retainedExportersAfter.size >= 2, "expected epoch-0 and epoch-1 retained exporters after commit")
            assertTrue(retainedExportersAfter.any { it.contentEquals(epoch0Exporter) })
            assertTrue(dev2.engine.store.loadRetainedEpochs(routingId).size >= 2)
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun `migrated misfiled room post-restore preserves retained epochs and retries transient reload failure`() = runBlocking {
        val dbDir = Files.createTempDirectory("retained-migrate").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("retained-migrate-test".toCharArray(), dbDir)
        try {
            val creator = KeyPair()
            val owner = creator.pubKey.toHexKey()
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "RetainedMigrateOwner")

            val roomId = "e0".repeat(32)
            val created = MarmotGroupFactory.create(
                creator = creator,
                roomId = roomId,
                name = "Migrated Retained Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val routingId = created.routingId
            val epoch0Bytes = created.group.saveState().encodeTls()
            assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch0Bytes))

            val epoch0Sender = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
            val delayedPlaintext = "delayed-epoch-0-migrated".encodeToByteArray()
            val delayedCiphertext = epoch0Sender.encrypt(delayedPlaintext)

            dev.boot("SeedRetainedMigrate")
            val epoch0Exporter = dev.engine.groupManager.exporterSecret(routingId)
            dev.engine.groupManager.commit(routingId)
            val epoch1Bytes = assertNotNull(dev.engine.store.load(routingId))
            val epoch1Ratchet = dev.engine.store.loadSenderRatchet(routingId)
            val retainedEpoch0 = dev.engine.store.loadRetainedEpochs(routingId).single()

            // Move the ordinary room's state, ratchet, and retained epoch into misfiled device storage.
            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    state = epoch1Bytes,
                    senderRatchet = epoch1Ratchet,
                ),
            )
            dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
                mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    epoch = 0L,
                    record = retainedEpoch0,
                ),
            )
            val chatRoomRow = assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom
            dev.db.chatRoomDao().delete(chatRoomRow)

            // Reboot onto fresh engine sharing the persisted DB; outer-TX restore skips migration, then first
            // non-outer-TX post-restore hits a transient reload failure after migration commits.
            dev.close()
            databases.remove(dev.db)
            val dev2 = Device(creator, dbDir = dbDir)
            dev2.db.withWriteTransaction {
                dev2.engine.ensureRestored()
                assertNull(dev2.engine.groupManager.getGroup(routingId))
            }
            var failOnce = true
            dev2.engine.beforePostRestoreGroupReloadForTest = { id ->
                if (failOnce && id.equals(routingId, ignoreCase = true)) {
                    failOnce = false
                    throw IllegalStateException("transient post-restore reload failure")
                }
            }
            assertTrue(runCatching { dev2.engine.ensureRestored() }.isFailure)
            assertNull(dev2.engine.groupManager.getGroup(routingId))

            // Retry ensureRestored(): pending migrated group must still be restored with retained epochs and synced.
            dev2.engine.ensureRestored()
            assertNotNull(dev2.engine.groupManager.getGroup(routingId))
            assertTrue(dev2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(routingId))
            val retainedExportersBefore = dev2.engine.groupManager.retainedExporterSecrets(routingId)
            assertTrue(retainedExportersBefore.any { it.contentEquals(epoch0Exporter) })

            val decrypted = assertNotNull(dev2.engine.groupManager.decryptOrNull(routingId, delayedCiphertext))
            assertContentEquals(delayedPlaintext, decrypted.content)

            dev2.engine.groupManager.commit(routingId)
            val retainedExportersAfter = dev2.engine.groupManager.retainedExporterSecrets(routingId)
            assertTrue(retainedExportersAfter.size >= 2)
            assertTrue(retainedExportersAfter.any { it.contentEquals(epoch0Exporter) })
            assertTrue(dev2.engine.store.loadRetainedEpochs(routingId).size >= 2)
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun `scoped post-restore evicts partial group on transient sender-ratchet read failure and retries cleanly`() = runBlocking {
        val dbDir = Files.createTempDirectory("partial-ratchet-retry").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("partial-ratchet-retry-test".toCharArray(), dbDir)
        try {
            val creator = KeyPair()
            val owner = creator.pubKey.toHexKey()
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "RatchetRetryOwner")

            val roomId = "e1".repeat(32)
            val created = MarmotGroupFactory.create(
                creator = creator,
                roomId = roomId,
                name = "Ratchet Retry Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val routingId = created.routingId
            val epoch0Bytes = created.group.saveState().encodeTls()
            assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch0Bytes))

            val epoch0Sender = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
            val delayedPlaintext = "delayed-epoch-0-ratchet-retry".encodeToByteArray()
            val delayedCiphertext = epoch0Sender.encrypt(delayedPlaintext)

            dev.boot("SeedRatchetRetry")
            val epoch0Exporter = dev.engine.groupManager.exporterSecret(routingId)
            dev.engine.groupManager.commit(routingId)
            // Encrypt once at epoch 1 so sender ratchet generation advances past 0.
            dev.engine.groupManager.encryptForSend(routingId, """{"kind":9,"content":"advance-ratchet"}""".encodeToByteArray())
            val epoch1Bytes = assertNotNull(dev.engine.store.load(routingId))
            val epoch1Ratchet = assertNotNull(dev.engine.store.loadSenderRatchet(routingId))
            val retainedEpoch0 = dev.engine.store.loadRetainedEpochs(routingId).single()
            val expectedGen = assertNotNull(OwnSenderRatchet.decodeTlsOrNull(epoch1Ratchet)).applicationGeneration

            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    state = epoch1Bytes,
                    senderRatchet = epoch1Ratchet,
                ),
            )
            dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
                mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    epoch = 0L,
                    record = retainedEpoch0,
                ),
            )
            dev.db.chatRoomDao().delete(assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom)

            dev.close()
            databases.remove(dev.db)
            val dev2 = Device(creator, dbDir = dbDir)
            dev2.db.withWriteTransaction {
                dev2.engine.ensureRestored()
                assertNull(dev2.engine.groupManager.getGroup(routingId))
            }
            val routedStore = dev2.engine.store as RoutedMlsGroupStateStore
            var failRatchetOnce = true
            routedStore.beforeLoadSenderRatchetForTest = { id ->
                if (failRatchetOnce && id.equals(routingId, ignoreCase = true)) {
                    failRatchetOnce = false
                    throw IllegalStateException("transient sender-ratchet read failure")
                }
            }
            assertTrue(runCatching { dev2.engine.ensureRestored() }.isFailure)
            assertNull(dev2.engine.groupManager.getGroup(routingId), "partial group MUST be evicted after sender-ratchet read failure")

            // Retry must restore complete group with sender ratchet generation and retained epochs intact.
            dev2.engine.ensureRestored()
            assertNotNull(dev2.engine.groupManager.getGroup(routingId))
            val restoredRatchet = assertNotNull(OwnSenderRatchet.decodeTlsOrNull(assertNotNull(dev2.engine.store.loadSenderRatchet(routingId))))
            assertEquals(expectedGen, restoredRatchet.applicationGeneration)
            assertEquals(
                expectedGen,
                assertNotNull(dev2.engine.groupManager.getGroup(routingId)!!.exportOwnSenderRatchet()).applicationGeneration,
                "live restored group must carry the persisted sender-ratchet generation",
            )
            assertTrue(dev2.engine.groupManager.retainedExporterSecrets(routingId).any { it.contentEquals(epoch0Exporter) })
            assertContentEquals(delayedPlaintext, assertNotNull(dev2.engine.groupManager.decryptOrNull(routingId, delayedCiphertext)).content)
            assertTrue(dev2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(routingId))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun `scoped post-restore evicts partial group on transient retained-epoch read failure and retries cleanly`() = runBlocking {
        val dbDir = Files.createTempDirectory("partial-retained-retry").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("partial-retained-retry-test".toCharArray(), dbDir)
        try {
            val creator = KeyPair()
            val owner = creator.pubKey.toHexKey()
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "RetainedReadRetryOwner")

            val roomId = "e2".repeat(32)
            val created = MarmotGroupFactory.create(
                creator = creator,
                roomId = roomId,
                name = "Retained Read Retry Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val routingId = created.routingId
            val epoch0Bytes = created.group.saveState().encodeTls()
            assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch0Bytes))

            val epoch0Sender = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
            val delayedPlaintext = "delayed-epoch-0-retained-retry".encodeToByteArray()
            val delayedCiphertext = epoch0Sender.encrypt(delayedPlaintext)

            dev.boot("SeedRetainedReadRetry")
            val epoch0Exporter = dev.engine.groupManager.exporterSecret(routingId)
            dev.engine.groupManager.commit(routingId)
            val epoch1Bytes = assertNotNull(dev.engine.store.load(routingId))
            val epoch1Ratchet = dev.engine.store.loadSenderRatchet(routingId)
            val retainedEpoch0 = dev.engine.store.loadRetainedEpochs(routingId).single()

            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    state = epoch1Bytes,
                    senderRatchet = epoch1Ratchet,
                ),
            )
            dev.db.marmotDeviceGroupRetainedEpochDao().upsert(
                mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    epoch = 0L,
                    record = retainedEpoch0,
                ),
            )
            dev.db.chatRoomDao().delete(assertNotNull(dev.db.chatRoomDao().findChatRoomById(roomId)).chatRoom)

            dev.close()
            databases.remove(dev.db)
            val dev2 = Device(creator, dbDir = dbDir)
            dev2.db.withWriteTransaction {
                dev2.engine.ensureRestored()
            }
            val routedStore = dev2.engine.store as RoutedMlsGroupStateStore
            var failRetainedOnce = true
            routedStore.beforeLoadRetainedEpochsForTest = { id ->
                if (failRetainedOnce && id.equals(routingId, ignoreCase = true)) {
                    failRetainedOnce = false
                    throw IllegalStateException("transient retained-epoch read failure")
                }
            }
            assertTrue(runCatching { dev2.engine.ensureRestored() }.isFailure)
            assertNull(dev2.engine.groupManager.getGroup(routingId), "partial group MUST be evicted after retained-epoch read failure")

            // Retry must restore complete group, decrypt delayed epoch-0 traffic, and keep window on commit.
            dev2.engine.ensureRestored()
            assertNotNull(dev2.engine.groupManager.getGroup(routingId))
            assertTrue(dev2.engine.groupManager.retainedExporterSecrets(routingId).any { it.contentEquals(epoch0Exporter) })
            assertContentEquals(delayedPlaintext, assertNotNull(dev2.engine.groupManager.decryptOrNull(routingId, delayedCiphertext)).content)
            dev2.engine.groupManager.commit(routingId)
            assertTrue(dev2.engine.groupManager.retainedExporterSecrets(routingId).size >= 2)
            assertTrue(dev2.engine.groupManager.retainedExporterSecrets(routingId).any { it.contentEquals(epoch0Exporter) })
            assertTrue(dev2.engine.store.loadRetainedEpochs(routingId).size >= 2)
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun `post-restore retries subscription reconciliation after transient syncWithGroupManager failure`() = runBlocking {
        val dbDir = Files.createTempDirectory("sub-sync-retry").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("sub-sync-retry-test".toCharArray(), dbDir)
        try {
            val creator = KeyPair()
            val owner = creator.pubKey.toHexKey()
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "SubSyncRetryOwner")

            val roomId = "e3".repeat(32)
            val created = MarmotGroupFactory.create(
                creator = creator,
                roomId = roomId,
                name = "Sub Sync Retry Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val routingId = created.routingId
            val stateBytes = created.group.saveState().encodeTls()
            dev.db.marmotDeviceGroupStateDao().upsert(
                MarmotDeviceGroupState(
                    ownerPublicKey = owner,
                    nostrGroupId = routingId,
                    state = stateBytes,
                ),
            )

            dev.close()
            databases.remove(dev.db)
            val dev2 = Device(creator, dbDir = dbDir)
            dev2.db.withWriteTransaction {
                dev2.engine.ensureRestored()
            }
            var failSyncOnce = true
            dev2.engine.beforePostRestoreSubscriptionSyncForTest = {
                if (failSyncOnce) {
                    failSyncOnce = false
                    throw IllegalStateException("transient subscription sync failure")
                }
            }
            assertTrue(runCatching { dev2.engine.ensureRestored() }.isFailure)
            assertNotNull(dev2.engine.groupManager.getGroup(routingId))
            assertFalse(
                dev2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(routingId),
                "subscription sync threw before completing",
            )

            // Retry must still reconcile subscriptions even though pending reload IDs are already empty.
            dev2.engine.ensureRestored()
            assertTrue(dev2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(routingId))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun `cold-start ensureRestored evicts partial groups on ratchet read failure and malformed ratchet bytes`(): Unit = runBlocking {
        val dbDir = Files.createTempDirectory("cold-start-ratchet-gate").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("cold-start-ratchet-gate-test".toCharArray(), dbDir)
        try {
            val creator = KeyPair()
            val owner = creator.pubKey.toHexKey()
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "ColdStartRatchetOwner")

            val roomId = "e4".repeat(32)
            val created = MarmotGroupFactory.create(
                creator = creator,
                roomId = roomId,
                name = "Cold Start Ratchet Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val routingId = created.routingId
            val epoch0Bytes = created.group.saveState().encodeTls()
            assertTrue(SiblingRoomMaterializer.materialize(dev.db, owner, routingId, epoch0Bytes))

            val epoch0Sender = MlsGroup.restore(MlsGroupState.decodeTls(epoch0Bytes), MarmotGroupPolicy)
            val delayedPlaintext = "delayed-epoch-0-cold-start".encodeToByteArray()
            val delayedCiphertext = epoch0Sender.encrypt(delayedPlaintext)

            dev.boot("SeedColdStartRatchet")
            val epoch0Exporter = dev.engine.groupManager.exporterSecret(routingId)
            dev.engine.groupManager.commit(routingId)
            dev.engine.groupManager.encryptForSend(routingId, """{"kind":9,"content":"advance-cold-ratchet"}""".encodeToByteArray())
            val validRatchetBytes = assertNotNull(dev.engine.store.loadSenderRatchet(routingId))
            val expectedGen = assertNotNull(OwnSenderRatchet.decodeTlsOrNull(validRatchetBytes)).applicationGeneration
            val validRatchetRow = assertNotNull(dev.db.marmotSenderRatchetDao().forChatRoomId(roomId))

            // (a) Transient sender-ratchet read failure during PRIMARY cold-start ensureRestored()
            // must throw, evict the partial group, and leave retry ready to restore completely.
            dev.close()
            databases.remove(dev.db)
            val dev2 = Device(creator, dbDir = dbDir)
            val routedStore2 = dev2.engine.store as RoutedMlsGroupStateStore
            var failColdRatchetOnce = true
            routedStore2.beforeLoadSenderRatchetForTest = { id ->
                if (failColdRatchetOnce && id.equals(routingId, ignoreCase = true)) {
                    failColdRatchetOnce = false
                    throw IllegalStateException("cold-start transient ratchet read failure")
                }
            }
            assertTrue(runCatching { dev2.engine.ensureRestored() }.isFailure)
            assertNull(dev2.engine.groupManager.getGroup(routingId), "cold-start partial group MUST be evicted on ratchet read failure")

            dev2.engine.ensureRestored()
            assertNotNull(dev2.engine.groupManager.getGroup(routingId))
            assertEquals(
                expectedGen,
                assertNotNull(dev2.engine.groupManager.getGroup(routingId)!!.exportOwnSenderRatchet()).applicationGeneration,
            )
            assertTrue(dev2.engine.groupManager.retainedExporterSecrets(routingId).any { it.contentEquals(epoch0Exporter) })
            assertContentEquals(delayedPlaintext, assertNotNull(dev2.engine.groupManager.decryptOrNull(routingId, delayedCiphertext)).content)

            // (b) Malformed sender-ratchet bytes on ONE room must isolate only that room while
            // healthy rooms restore, decrypt, and subscribe cleanly on BOTH routed and non-routed
            // engines, and in-app leaveChatRoom() must clean up the isolated room without bricking.
            val healthyRoomId = "e5".repeat(32)
            val healthyCreated = MarmotGroupFactory.create(
                creator = creator,
                roomId = healthyRoomId,
                name = "Healthy Room Alongside Malformed",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val healthyRoutingId = healthyCreated.routingId
            val healthyEpoch0Bytes = healthyCreated.group.saveState().encodeTls()
            assertTrue(SiblingRoomMaterializer.materialize(dev2.db, owner, healthyRoutingId, healthyEpoch0Bytes))
            val healthyEpoch0Sender = MlsGroup.restore(MlsGroupState.decodeTls(healthyEpoch0Bytes), MarmotGroupPolicy)
            val healthyDelayedPlaintext = "delayed-epoch-0-healthy-sibling".encodeToByteArray()
            val healthyDelayedCiphertext = healthyEpoch0Sender.encrypt(healthyDelayedPlaintext)

            assertNotNull(dev2.engine.groupFor(healthyRoutingId))
            val healthyEpoch0Exporter = dev2.engine.groupManager.exporterSecret(healthyRoutingId)
            dev2.engine.groupManager.commit(healthyRoutingId)
            dev2.engine.groupManager.encryptForSend(healthyRoutingId, """{"kind":9,"content":"advance-healthy-ratchet"}""".encodeToByteArray())
            val healthyExpectedGen = assertNotNull(dev2.engine.groupManager.getGroup(healthyRoutingId)!!.exportOwnSenderRatchet()).applicationGeneration

            // Corrupt ONLY the first room's sender-ratchet row.
            dev2.db.marmotSenderRatchetDao().upsert(validRatchetRow.copy(record = byteArrayOf(0x01, 0x02, 0x03)))
            dev2.close()
            databases.remove(dev2.db)

            val dev3 = Device(creator, dbDir = dbDir)
            dev3.engine.ensureRestored()
            assertNotNull(dev3.engine.groupManager.getGroup(healthyRoutingId))
            assertEquals(
                healthyExpectedGen,
                assertNotNull(dev3.engine.groupManager.getGroup(healthyRoutingId)!!.exportOwnSenderRatchet()).applicationGeneration,
            )
            assertTrue(dev3.engine.groupManager.retainedExporterSecrets(healthyRoutingId).any { it.contentEquals(healthyEpoch0Exporter) })
            assertContentEquals(healthyDelayedPlaintext, assertNotNull(dev3.engine.groupManager.decryptOrNull(healthyRoutingId, healthyDelayedCiphertext)).content)
            assertTrue(dev3.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))

            assertTrue(dev3.engine.isIsolatedMalformedGroup(routingId), "routed cold-start must isolate malformed room")
            assertNull(dev3.engine.groupManager.getGroup(routingId), "routed cold-start must evict malformed room")
            assertNull(dev3.engine.groupFor(routingId), "groupFor must stay null for isolated malformed room")
            assertFalse(dev3.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(routingId))

            val nonRoutedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val nonRoutedEngine = MarmotEngine(database = dev3.db, scope = nonRoutedScope)
                nonRoutedEngine.ensureRestored()
                assertNotNull(nonRoutedEngine.groupManager.getGroup(healthyRoutingId))
                assertEquals(
                    healthyExpectedGen,
                    assertNotNull(nonRoutedEngine.groupManager.getGroup(healthyRoutingId)!!.exportOwnSenderRatchet()).applicationGeneration,
                )
                assertTrue(nonRoutedEngine.isIsolatedMalformedGroup(routingId), "non-routed cold-start must isolate malformed room")
                assertNull(nonRoutedEngine.groupManager.getGroup(routingId), "non-routed cold-start must evict malformed room")
                assertNull(nonRoutedEngine.groupFor(routingId))

                // Non-routed atomic leave rollback preserves state and isolation marker.
                nonRoutedEngine.beforeLeaveIsolatedMalformedCommitForTest = { id ->
                    if (id.equals(routingId, ignoreCase = true)) {
                        throw IllegalStateException("injected non-routed mid-leave failure")
                    }
                }
                assertTrue(
                    runCatching {
                        nonRoutedEngine.leaveIsolatedOrUnreadableRoom(roomId, routingId, kotlin.time.Clock.System.now())
                    }.isFailure
                )
                nonRoutedEngine.beforeLeaveIsolatedMalformedCommitForTest = null
                assertTrue(nonRoutedEngine.isIsolatedMalformedGroup(routingId))
                assertNull(assertNotNull(dev3.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.leftGroupAt)
                assertNotNull(dev3.db.chatRoomDao().getMlsGroupState(roomId))
                assertNotNull(dev3.db.marmotSenderRatchetDao().forChatRoomId(roomId))
                assertTrue(dev3.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).isNotEmpty())

                // Non-routed unreadable room atomic leave succeeds and clears broken state.
                val nonRoutedBadRoomId = "e8".repeat(32)
                dev3.db.chatRoomDao().upsert(
                    ChatRoom(
                        id = nonRoutedBadRoomId,
                        userPublicKey = owner,
                        subject = "Non-Routed Unreadable Room",
                        description = null,
                        mlsGroupState = "state",
                    )
                )
                assertTrue(
                    nonRoutedEngine.leaveIsolatedOrUnreadableRoom(
                        nonRoutedBadRoomId,
                        nonRoutedBadRoomId,
                        kotlin.time.Clock.System.now(),
                    )
                )
                assertNotNull(assertNotNull(dev3.db.chatRoomDao().findChatRoomById(nonRoutedBadRoomId)).chatRoom.leftGroupAt)
                assertNull(dev3.db.chatRoomDao().getMlsGroupState(nonRoutedBadRoomId))
            } finally {
                nonRoutedScope.cancel()
            }

            // In-app leaveChatRoom() on the isolated malformed room must be atomic: a failure before
            // commit rolls back mlsGroupState, leftGroupAt, retained epochs, sender ratchet, and keeps
            // the isolation marker; a subsequent call drops local broken state, sets leftGroupAt
            // (unlocking deletion), clears isolation, and leaves healthy room + subscriptions intact
            // across restart (alongside an unreadable/legacy mlsGroupState room).
            val badLocalRoom = assertNotNull(dev3.db.chatRoomDao().findChatRoomById(roomId))
            val chatRepoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val chatRepo = mobi.giza.compose.database.repository.DatabaseChatRepository(
                    database = dev3.db,
                    scope = chatRepoScope,
                )
                assertTrue(dev3.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).isNotEmpty())
                var leftCompleted = false
                dev3.engine.beforeLeaveIsolatedMalformedCommitForTest = { id ->
                    if (id.equals(routingId, ignoreCase = true)) {
                        throw IllegalStateException("injected mid-leave commit failure")
                    }
                }
                assertTrue(
                    runCatching { chatRepo.leaveChatRoom(badLocalRoom) { leftCompleted = true } }.isFailure,
                    "mid-leave commit failure must propagate so caller knows room was not left",
                )
                assertFalse(leftCompleted)
                assertTrue(dev3.engine.isIsolatedMalformedGroup(routingId))
                assertNull(assertNotNull(dev3.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.leftGroupAt)
                assertNotNull(dev3.db.chatRoomDao().getMlsGroupState(roomId))
                assertNotNull(dev3.db.marmotSenderRatchetDao().forChatRoomId(roomId))
                assertTrue(dev3.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).isNotEmpty())

                dev3.engine.beforeLeaveIsolatedMalformedCommitForTest = null
                chatRepo.leaveChatRoom(badLocalRoom) { leftCompleted = true }
                assertTrue(leftCompleted)
                assertFalse(dev3.engine.isIsolatedMalformedGroup(routingId))
                assertNotNull(assertNotNull(dev3.db.chatRoomDao().findChatRoomById(roomId)).chatRoom.leftGroupAt)
                assertNull(dev3.db.marmotSenderRatchetDao().forChatRoomId(roomId))
                assertNull(dev3.db.chatRoomDao().getMlsGroupState(roomId))
                assertTrue(dev3.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(roomId).isEmpty())
            } finally {
                chatRepoScope.cancel()
            }

            // Seed an unreadable/legacy mlsGroupState room AND a repairable unreadable room
            // alongside the healthy sibling room.
            val legacyRoomId = "e6".repeat(32)
            dev3.db.chatRoomDao().upsert(
                ChatRoom(
                    id = legacyRoomId,
                    userPublicKey = owner,
                    subject = "Legacy Unreadable Room",
                    description = null,
                    mlsGroupState = "00",
                )
            )
            val repairCreated = MarmotGroupFactory.create(
                creator = creator,
                roomId = "e7".repeat(32),
                name = "Repairable Unreadable Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val repairRoutingId = repairCreated.routingId
            dev3.db.chatRoomDao().upsert(
                ChatRoom(
                    id = repairRoutingId,
                    userPublicKey = owner,
                    subject = "Repairable Unreadable Room",
                    description = null,
                    mlsGroupState = "00",
                )
            )

            dev3.close()
            databases.remove(dev3.db)
            val dev4 = Device(creator, dbDir = dbDir)
            dev4.engine.ensureRestored()
            assertFalse(dev4.engine.store.listGroups().contains(routingId))
            assertNull(dev4.engine.groupFor(legacyRoomId))
            assertNull(dev4.engine.groupFor(repairRoutingId))
            assertNotNull(dev4.engine.groupManager.getGroup(healthyRoutingId))
            assertEquals(
                healthyExpectedGen,
                assertNotNull(dev4.engine.groupManager.getGroup(healthyRoutingId)!!.exportOwnSenderRatchet()).applicationGeneration,
            )
            assertTrue(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))
            assertFalse(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(routingId))

            // In-app leaveChatRoom() on an unreadable/legacy room must take the atomic cleanup
            // path before CURRENT/LEGACY dispatch (no sendChatMessage -> toMlsGroup() throw),
            // be idempotent on retry with the original stale LocalChatRoom after a post-commit
            // failure, clear state, set leftGroupAt, and preserve the healthy sibling and its subscription.
            val legacyLocalRoom = assertNotNull(dev4.db.chatRoomDao().findChatRoomById(legacyRoomId))
            val chatRepo4Scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val chatRepo4 = mobi.giza.compose.database.repository.DatabaseChatRepository(
                    database = dev4.db,
                    scope = chatRepo4Scope,
                )
                assertTrue(dev4.engine.isUnreadableStateGroup(legacyRoomId))
                var legacyLeftCompleted = false
                // Attempt 1: busy WAL truncate checkpoint returns false -> fail, keep marker.
                dev4.engine.scrubIsolatedLeaveForTest = { id -> !id.equals(legacyRoomId, ignoreCase = true) }
                assertTrue(
                    runCatching { chatRepo4.leaveChatRoom(legacyLocalRoom) { legacyLeftCompleted = true } }.isFailure,
                    "busy WAL scrub must fail leave so caller retries",
                )
                assertFalse(legacyLeftCompleted)
                assertNotNull(assertNotNull(dev4.db.chatRoomDao().findChatRoomById(legacyRoomId)).chatRoom.leftGroupAt)
                assertNull(dev4.db.chatRoomDao().getMlsGroupState(legacyRoomId))
                assertTrue(dev4.engine.isUnreadableStateGroup(legacyRoomId))
                assertNotNull(
                    dev4.db.marmotDeviceGroupBlobDao().get(
                        MarmotEngine.PENDING_WAL_SCRUB_OWNER,
                        MarmotEngine.PENDING_WAL_SCRUB_NAME,
                    ),
                    "durable WAL scrub obligation must persist after busy checkpoint",
                )

                // Attempt 2: scrub succeeds, subscription sync throws -> retry with stale room still keeps marker.
                dev4.engine.scrubIsolatedLeaveForTest = null
                dev4.engine.beforeLeaveIsolatedSubscriptionSyncForTest = { id ->
                    if (id.equals(legacyRoomId, ignoreCase = true)) {
                        throw IllegalStateException("injected leave subscription sync failure")
                    }
                }
                assertTrue(
                    runCatching { chatRepo4.leaveChatRoom(legacyLocalRoom) { legacyLeftCompleted = true } }.isFailure,
                    "leave subscription sync failure must propagate",
                )
                assertFalse(legacyLeftCompleted)
                assertNull(dev4.db.chatRoomDao().getMlsGroupState(legacyRoomId))
                assertNull(
                    dev4.db.marmotDeviceGroupBlobDao().get(
                        MarmotEngine.PENDING_WAL_SCRUB_OWNER,
                        MarmotEngine.PENDING_WAL_SCRUB_NAME,
                    ),
                    "durable WAL scrub obligation must clear once verified truncate succeeds",
                )
                assertTrue(dev4.engine.isUnreadableStateGroup(legacyRoomId))

                // Attempt 3: Retry with the EXACT original stale LocalChatRoom (still carrying mlsGroupState = "00").
                dev4.engine.beforeLeaveIsolatedSubscriptionSyncForTest = null
                chatRepo4.leaveChatRoom(legacyLocalRoom) { legacyLeftCompleted = true }
                assertTrue(legacyLeftCompleted)
                assertFalse(dev4.engine.isUnreadableStateGroup(legacyRoomId))
                assertNotNull(assertNotNull(dev4.db.chatRoomDao().findChatRoomById(legacyRoomId)).chatRoom.leftGroupAt)
                assertNull(dev4.db.chatRoomDao().getMlsGroupState(legacyRoomId))
                assertNull(dev4.db.marmotSenderRatchetDao().forChatRoomId(legacyRoomId))
                assertTrue(dev4.db.marmotRetainedEpochSecretDao().getMarmotRetainedEpochSecretForChatRoomId(legacyRoomId).isEmpty())
                assertTrue(dev4.db.chatMessageDao().getChatMessagesByChatRoomId(legacyRoomId).isEmpty())

                // Corruption after caching: a group already loaded in groupManager whose persisted
                // mlsGroupState is later corrupted must still take atomic leave without throwing.
                val cachedCorruptCreated = MarmotGroupFactory.create(
                    creator = creator,
                    roomId = "e9".repeat(32),
                    name = "Cached Then Corrupted Room",
                    description = null,
                    adminPublicKeys = listOf(owner),
                    relays = listOf("wss://relay.invalid"),
                    profile = MarmotProfile.CURRENT,
                )
                val cachedCorruptRoutingId = cachedCorruptCreated.routingId
                assertTrue(
                    SiblingRoomMaterializer.materialize(
                        dev4.db,
                        owner,
                        cachedCorruptRoutingId,
                        cachedCorruptCreated.group.saveState().encodeTls(),
                    )
                )
                val cachedCorruptRoomId = dev4.db.marmotRoutingDao().chatRoomIdFor(cachedCorruptRoutingId)
                assertNotNull(dev4.engine.groupFor(cachedCorruptRoutingId))
                assertTrue(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(cachedCorruptRoutingId))
                dev4.db.chatRoomDao().updateMlsGroupState(cachedCorruptRoomId, "00")
                val corruptedLocalRoom = assertNotNull(dev4.db.chatRoomDao().findChatRoomById(cachedCorruptRoomId))
                var cachedCorruptLeft = false
                chatRepo4.leaveChatRoom(corruptedLocalRoom) { cachedCorruptLeft = true }
                assertTrue(cachedCorruptLeft)
                assertNull(dev4.engine.groupManager.getGroup(cachedCorruptRoutingId))
                assertNotNull(assertNotNull(dev4.db.chatRoomDao().findChatRoomById(cachedCorruptRoomId)).chatRoom.leftGroupAt)
                assertNull(dev4.db.chatRoomDao().getMlsGroupState(cachedCorruptRoomId))
                assertTrue(dev4.db.chatMessageDao().getChatMessagesByChatRoomId(cachedCorruptRoomId).isEmpty())
                assertFalse(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(cachedCorruptRoutingId))
            } finally {
                chatRepo4Scope.cancel()
            }
            assertNotNull(dev4.engine.groupManager.getGroup(healthyRoutingId))
            assertEquals(
                healthyExpectedGen,
                assertNotNull(dev4.engine.groupManager.getGroup(healthyRoutingId)!!.exportOwnSenderRatchet()).applicationGeneration,
            )
            assertTrue(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))

            // Externally repairing an unreadable room's mlsGroupState clears the unreadable marker
            // both when checked directly via leaveIsolatedOrUnreadableRoom() and when loaded via
            // groupFor(), and lazy repair syncs subscriptions immediately.
            dev4.db.chatRoomDao().updateMlsGroupState(repairRoutingId, repairCreated.group.saveState().encodeTls().toHex())
            assertFalse(
                dev4.engine.leaveIsolatedOrUnreadableRoom(
                    repairRoutingId,
                    repairRoutingId,
                    kotlin.time.Clock.System.now(),
                )
            )
            assertNull(assertNotNull(dev4.db.chatRoomDao().findChatRoomById(repairRoutingId)).chatRoom.leftGroupAt)
            assertNotNull(dev4.db.chatRoomDao().getMlsGroupState(repairRoutingId))
            var failLazySyncOnce = true
            dev4.engine.beforeLazySubscriptionSyncForTest = { id ->
                if (failLazySyncOnce && id.equals(repairRoutingId, ignoreCase = true)) {
                    failLazySyncOnce = false
                    throw IllegalStateException("injected lazy subscription sync failure")
                }
            }
            assertTrue(
                runCatching { dev4.engine.groupFor(repairRoutingId) }.isFailure,
                "first lazy repair subscription sync failure must propagate",
            )
            assertNotNull(dev4.engine.groupManager.getGroup(repairRoutingId))
            assertFalse(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(repairRoutingId))
            // Outer-TX ensureRestored() must defer pending lazy sync safely.
            dev4.db.withWriteTransaction {
                dev4.engine.ensureRestored()
            }
            assertFalse(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(repairRoutingId))
            // Calling ensureRestored() alone (outside TX) must retry pending lazy sync and subscribe.
            dev4.engine.ensureRestored()
            assertTrue(dev4.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(repairRoutingId))
            dev4.engine.beforeLazySubscriptionSyncForTest = null

            // Post-restore reload loop catches UnreadableMlsGroupStateException cleanly without
            // failing ensureRestored(), keeping the healthy sibling active and subscribed.
            dev4.close()
            databases.remove(dev4.db)
            val dev5 = Device(creator, dbDir = dbDir)
            dev5.db.withWriteTransaction {
                dev5.engine.ensureRestored()
            }
            val postRestoreUnreadableRoomId = "ea".repeat(32)
            dev5.db.chatRoomDao().upsert(
                ChatRoom(
                    id = postRestoreUnreadableRoomId,
                    userPublicKey = owner,
                    subject = "Post-Restore Unreadable Room",
                    description = null,
                    mlsGroupState = "00",
                )
            )
            dev5.engine.ensureRestored()
            assertNull(dev5.engine.groupFor(postRestoreUnreadableRoomId))
            assertNotNull(dev5.engine.groupManager.getGroup(healthyRoutingId))
            assertTrue(dev5.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))
            assertFalse(dev5.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(postRestoreUnreadableRoomId))

            // Crash-after-busy-scrub replay: leave commits with durable scrub obligation while
            // scrub returns false; restart (dev6) replays and clears the durable scrub obligation.
            dev5.engine.scrubIsolatedLeaveForTest = { false }
            assertTrue(
                runCatching {
                    dev5.engine.leaveIsolatedOrUnreadableRoom(
                        postRestoreUnreadableRoomId,
                        postRestoreUnreadableRoomId,
                        kotlin.time.Clock.System.now(),
                    )
                }.isFailure
            )
            assertNotNull(assertNotNull(dev5.db.chatRoomDao().findChatRoomById(postRestoreUnreadableRoomId)).chatRoom.leftGroupAt)
            assertNull(dev5.db.chatRoomDao().getMlsGroupState(postRestoreUnreadableRoomId))
            assertNotNull(
                dev5.db.marmotDeviceGroupBlobDao().get(
                    MarmotEngine.PENDING_WAL_SCRUB_OWNER,
                    MarmotEngine.PENDING_WAL_SCRUB_NAME,
                )
            )
            dev5.close()
            databases.remove(dev5.db)

            val dev6 = Device(creator, dbDir = dbDir)
            assertNotNull(
                dev6.db.marmotDeviceGroupBlobDao().get(
                    MarmotEngine.PENDING_WAL_SCRUB_OWNER,
                    MarmotEngine.PENDING_WAL_SCRUB_NAME,
                ),
                "durable WAL scrub obligation must survive restart before ensureRestored()",
            )
            dev6.engine.ensureRestored()
            assertNull(
                dev6.db.marmotDeviceGroupBlobDao().get(
                    MarmotEngine.PENDING_WAL_SCRUB_OWNER,
                    MarmotEngine.PENDING_WAL_SCRUB_NAME,
                ),
                "ensureRestored() must replay and clear durable WAL scrub obligation on restart",
            )
            assertNotNull(dev6.engine.groupManager.getGroup(healthyRoutingId))
            assertTrue(dev6.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun coldStartIsolatesCorruptNestedTreeBytesAndRecoversViaAtomicLeave() = runBlocking {
        val dbDir = Files.createTempDirectory("giza-corrupt-treebytes-").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("giza-corrupt-treebytes-test".toCharArray(), dbDir)
        val creator = KeyPair()
        val owner = creator.pubKey.toHexKey()
        try {
            val dev = Device(creator, dbDir = dbDir)
            seedOwnerProfile(dev.db, owner, "CorruptTreeOwner")
            val healthyCreated = MarmotGroupFactory.create(
                creator = creator,
                roomId = "f1".repeat(32),
                name = "Healthy Sibling Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val corruptCreated = MarmotGroupFactory.create(
                creator = creator,
                roomId = "f2".repeat(32),
                name = "Corrupt Nested Tree Room",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val healthyRoutingId = healthyCreated.routingId
            val corruptRoutingId = corruptCreated.routingId
            assertTrue(
                SiblingRoomMaterializer.materialize(
                    dev.db,
                    owner,
                    healthyRoutingId,
                    healthyCreated.group.saveState().encodeTls(),
                )
            )
            assertTrue(
                SiblingRoomMaterializer.materialize(
                    dev.db,
                    owner,
                    corruptRoutingId,
                    corruptCreated.group.saveState().encodeTls(),
                )
            )
            // Corrupt only nested treeBytes while preserving a valid outer MlsGroupState TLS envelope.
            val corruptRoomId = dev.db.marmotRoutingDao().chatRoomIdFor(corruptRoutingId)
            val corruptEnvelope = corruptCreated.group.saveState()
                .copy(treeBytes = byteArrayOf(0xFF.toByte(), 0x00))
                .encodeTls()
            MlsGroupState.decodeTls(corruptEnvelope)
            assertTrue(
                runCatching { MlsGroup.restore(MlsGroupState.decodeTls(corruptEnvelope), MarmotGroupPolicy) }.isFailure,
                "corrupt nested treeBytes must fail MlsGroup.restore",
            )
            dev.db.chatRoomDao().updateMlsGroupState(corruptRoomId, corruptEnvelope.toHex())
            dev.close()
            databases.remove(dev.db)

            val dev2 = Device(creator, dbDir = dbDir)
            dev2.engine.ensureRestored()
            assertTrue(dev2.engine.isUnreadableStateGroup(corruptRoutingId))
            assertNull(dev2.engine.groupFor(corruptRoutingId))
            assertNotNull(dev2.engine.groupManager.getGroup(healthyRoutingId))
            assertTrue(dev2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))
            assertFalse(dev2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(corruptRoutingId))

            val corruptLocalRoom = assertNotNull(dev2.db.chatRoomDao().findChatRoomById(corruptRoomId))
            val chatRepoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val chatRepo = mobi.giza.compose.database.repository.DatabaseChatRepository(
                    database = dev2.db,
                    scope = chatRepoScope,
                )
                var completed = false
                chatRepo.leaveChatRoom(corruptLocalRoom) { completed = true }
                assertTrue(completed)
                assertFalse(dev2.engine.isUnreadableStateGroup(corruptRoutingId))
                assertNotNull(assertNotNull(dev2.db.chatRoomDao().findChatRoomById(corruptRoomId)).chatRoom.leftGroupAt)
                assertNull(dev2.db.chatRoomDao().getMlsGroupState(corruptRoomId))
            } finally {
                chatRepoScope.cancel()
            }

            dev2.close()
            databases.remove(dev2.db)
            val dev3 = Device(creator, dbDir = dbDir)
            dev3.engine.ensureRestored()
            assertNotNull(dev3.engine.groupManager.getGroup(healthyRoutingId))
            assertTrue(dev3.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun coldStartIsolatesCorruptNestedTreeBytesInHiddenDeviceGroupAlongsideHealthyRoom() = runBlocking {
        val dbDir = Files.createTempDirectory("giza-corrupt-dg-treebytes-").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("giza-corrupt-dg-treebytes-test".toCharArray(), dbDir)
        val account = KeyPair()
        val owner = account.pubKey.toHexKey()
        try {
            val a = Device(account, dbDir = dbDir).also { it.boot("Laptop") }
            val b = Device(account).also { it.boot("Desktop") }
            pairDevicesOverSas(a, b, label = "Desktop")
            val dgId = assertNotNull(a.manager.deviceGroups!!.deviceGroupNostrId())
            val validDgStateBytes = assertNotNull(a.stores.mls.load(dgId))

            val healthyCreated = MarmotGroupFactory.create(
                creator = account,
                roomId = "f3".repeat(32),
                name = "Healthy Room Alongside Corrupt DG",
                description = null,
                adminPublicKeys = listOf(owner),
                relays = listOf("wss://relay.invalid"),
                profile = MarmotProfile.CURRENT,
            )
            val healthyRoutingId = healthyCreated.routingId
            assertTrue(
                SiblingRoomMaterializer.materialize(
                    a.db,
                    owner,
                    healthyRoutingId,
                    healthyCreated.group.saveState().encodeTls(),
                )
            )

            // Corrupt only nested treeBytes of the hidden device-group row while preserving valid outer TLS + device roster extension.
            val corruptDgEnvelope = MlsGroupState.decodeTls(validDgStateBytes)
                .copy(treeBytes = byteArrayOf(0xFF.toByte(), 0x00))
                .encodeTls()
            assertTrue(SiblingRoomMaterializer.isDeviceGroupMlsState(corruptDgEnvelope))
            assertTrue(
                runCatching { MlsGroup.restore(MlsGroupState.decodeTls(corruptDgEnvelope), MarmotGroupPolicy) }.isFailure,
                "corrupt nested treeBytes on hidden device group must fail MlsGroup.restore",
            )
            a.db.marmotDeviceGroupStateDao().updateState(owner, dgId, corruptDgEnvelope)
            a.close()
            databases.remove(a.db)

            val a2 = Device(account, dbDir = dbDir)
            a2.engine.ensureRestored()
            assertTrue(a2.engine.isUnreadableStateGroup(dgId))
            assertNull(a2.engine.groupFor(dgId))
            assertNotNull(a2.engine.groupManager.getGroup(healthyRoutingId))
            assertTrue(a2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(healthyRoutingId))
            assertFalse(a2.engine.manager!!.subscriptionManager.activeGroupIdsSnapshot().contains(dgId))
        } finally {
            closeDatabases()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }
}
