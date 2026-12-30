package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.eventTemplate
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.network.serialization.CommonJson
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.GroupPost
import mobi.giza.compose.nostr.GroupRelay
import mobi.giza.compose.nostr.GroupRelayList
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.nostr.GroupSignedEventFixture
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import mobi.giza.compose.nostr.subgroup.SubgroupLineage
import mobi.giza.compose.nostr.subgroup.SubgroupParentage
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupSignedStateSyncJvmTest {
    private val databases = mutableListOf<GizaDatabase>()
    private val devices = mutableListOf<Device>()
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        for (d in devices) {
            try {
                d.engine.awaitDrained()
            } catch (_: Throwable) {
            }
        }
        devices.clear()
        for (db in databases) {
            try {
                db.close()
            } catch (_: Throwable) {
            }
        }
        databases.clear()
        JvmKeyStore.lock()
        for (dir in tempDirs) {
            try {
                dir.deleteRecursively()
            } catch (_: Throwable) {
            }
        }
        tempDirs.clear()
    }

    private fun openFileDb(appDir: File): GizaDatabase {
        appDir.mkdirs()
        JvmKeyStore.unlock("dg-signed-state-test".toCharArray(), appDir)
        val dbFile = File(appDir, "aux.db")
        return getRoomDatabase(
            builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath),
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(appDir.absolutePath.toPath()),
        ).also { databases += it }
    }

    private inner class Device(
        val keys: KeyPair,
        var now: Long = TimeUtils.now(),
        database: GizaDatabase? = null,
        defaultLabel: () -> String = { "Desktop" },
    ) {
        val db = (database ?: getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())).also {
            if (it !in databases) databases += it
        }
        val owner = keys.pubKey.toHexKey()
        val publicKey: String get() = owner
        private val eventsLock = Any()
        val acked = mutableListOf<Event>()
        @Volatile
        var publishEnabled: Boolean = true
        @Volatile
        var publishFilter: ((Event) -> Boolean)? = null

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
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            deviceStores = stores,
            managerFactory = { store, obligations ->
                MarmotManager(
                    signer = NostrSignerInternal(keys),
                    store = store,
                    messageStore = messageStore,
                    keyPackageStore = stores.keyPackageRotation,
                    publisher = MarmotPublisher { event, _ ->
                        if (!publishEnabled) return@MarmotPublisher false
                        if (publishFilter?.invoke(event) == false) return@MarmotPublisher false
                        synchronized(eventsLock) { acked += event }
                        true
                    },
                    publishObligationStore = obligations,
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also { selfEngine = it }

        val engine: MarmotEngine = run {
            db.prepareMarmotEngineForIdentity(
                deviceGroupOwner = owner,
                identityToken = stores,
                factory = { dbInstance -> buildEngine(dbInstance) },
            )
            db.marmotEngine
        }

        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores, defaultLabel) { now }
        val groups get() = manager.deviceGroups!!
        val marmotRepo = DatabaseMarmotRepository(
            db,
            CoroutineScope(Dispatchers.Default),
            keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName,
        )

        init {
            engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
            devices += this
        }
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

    private suspend fun pairDevicesOverSas(a: Device, b: Device, label: String = "Second Device") {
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
        roomId: HexKey,
    ): HexKey {
        MarmotStandIn.seedProfile(device.db, device.owner, "Owner")
        MarmotStandIn.seedProfile(device.db, dana.hex, "Dana")
        val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
        val routingId = dana.createGroup("keyed", GovernanceMarker.describe(keyed, minimumAdmins = 1))
        dana.commitLocally(routingId) {
            val activation = dana.manager.stageRequireAccountDevices(routingId)
            dana.manager.installState(routingId, activation.pendingState)
            activation.result
        }
        dana.inviteApp(device.db, device.marmotRepo, device.keys, routingId, roomId = roomId)
        assertTrue(GovernanceGate.isGoverned(device.engine.groupFor(routingId)!!))
        assertTrue(AccountDevicesV1.isRequired(device.engine.groupFor(routingId)!!.view().extensions))
        return routingId
    }

    private fun buildKeyStateEvent(
        fixture: GroupSignedEventFixture,
        dkgSessionId: String,
        createdAt: Long,
        parent: SubgroupParentage? = null,
        generation: GroupKeyStateEvent.ShareGenerationTags? = null,
    ): GroupSignedEvent {
        val thresholdPubKey = fixture.material.thresholdPublicKey.value.toHex()
        val template = EventTemplate<Event>(
            createdAt = createdAt,
            kind = GroupKeyStateEvent.KIND,
            tags = GroupKeyStateEvent.assembleTags(
                chatRoomId = fixture.chatRoomId,
                dkgSessionId = dkgSessionId,
                path = SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH,
                lineage = parent?.let(SubgroupLineage::of),
                generation = generation,
            ),
            content = thresholdPubKey,
        )
        return fixture.signed(template, createdAt = createdAt)
    }

    private suspend fun seedRoomSignedStateOnDeviceA(
        deviceA: Device,
        fixture: GroupSignedEventFixture,
        parentFixture: GroupSignedEventFixture,
        childFixture: GroupSignedEventFixture,
        confederationFixture: GroupSignedEventFixture,
        now: Long,
    ): SeededRoomState {
        val roomId = fixture.chatRoomId
        val dkgSessionId = "d".repeat(64)
        val thresholdPubKey = fixture.material.thresholdPublicKey.value.toHex()

        // Seed a local DkgSession with a secret share on Device A to prove secrets NEVER cross over.
        val ceremonyRoomId = "c".repeat(64)
        deviceA.db.chatRoomDao().upsert(
            ChatRoom(
                id = ceremonyRoomId,
                userPublicKey = deviceA.owner,
                subject = "Ceremony NIP-17",
                description = null,
                mlsGroupState = null,
            ),
        )
        val secretShareHex = fixture.material.secretShares[0].value.toHex()
        deviceA.db.dkgSessionDao().upsert(
            DkgSession(
                id = dkgSessionId,
                chatRoomId = ceremonyRoomId,
                userPublicKey = deviceA.owner,
                hostPublicKey = "02" + "3".repeat(64),
                coordinatorPublicKey = deviceA.owner,
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                thresholdPublicKey = thresholdPubKey,
                secretShare = secretShareHex,
                publicShares = fixture.material.publicShares.joinToString(",") { it.value.toHex() },
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                parentChatRoomId = parentFixture.chatRoomId,
            ),
        )

        // Parent certifies this room as a subgroup.
        val parentBirthCert = parentFixture.signed(
            EventTemplate<Event>(
                createdAt = now - 200,
                kind = SubgroupBirthCertificateEvent.KIND,
                tags = SubgroupBirthCertificateEvent.assembleTags(
                    subgroupChatRoomId = roomId,
                    parentChatRoomId = parentFixture.chatRoomId,
                    thresholdPublicKey = thresholdPubKey,
                    adminPublicKeys = listOf(deviceA.owner, "a".repeat(64)),
                    name = "Engineering",
                ),
                content = roomId,
            ),
            createdAt = now - 200,
        ).toEvent()

        val binding = GroupKeyStateEvent.MemberBinding(
            participantId = 0,
            memberPublicKey = deviceA.owner.lowercase(),
            hostPublicKey = "02" + "3".repeat(64),
        )
        val genTags = GroupKeyStateEvent.ShareGenerationTags(
            generation = 1,
            publicSharesHash = ShareGenerations.publicSharesHash(fixture.material.publicShares),
            refreshId = "e".repeat(64),
            retiredIds = emptyList(),
            bindings = listOf(binding),
        )

        // Store the GroupKeyStateEvent under the ceremony room (matching real founding behavior!).
        val keyStateRow = buildKeyStateEvent(
            fixture = fixture,
            dkgSessionId = dkgSessionId,
            createdAt = now - 150,
            parent = SubgroupParentage(parentFixture.chatRoomId, parentBirthCert),
            generation = genTags,
        ).copy(chatRoomId = ceremonyRoomId)
        deviceA.db.groupSignedEventDao().record(keyStateRow)
        assertNotNull(GroupKeyStateManager.adopt(deviceA.db, roomId))

        // GroupNostrProfile (kind:0)
        val profileRow = fixture.signed(
            GroupNostrProfile.template(
                latest = null,
                name = "Civilist Core",
                about = "Governed coordination room",
                picture = "",
                website = "https://civil.ist",
                nip05 = "",
            ),
            createdAt = now - 100,
        )
        // GroupPost (kind:1)
        val postRow = fixture.signed(
            GroupPost.template("Hello from the governed group!"),
            createdAt = now - 90,
        )
        // Relay lists (kind:10002 General and kind:10050 Messages)
        val generalRelayRow = fixture.signed(
            GroupRelaySet.General.template(
                relays = listOf(GroupRelay(NormalizedRelayUrl("wss://relay.example.com/"))),
                createdAt = now - 80,
            ),
            createdAt = now - 80,
        )
        val dmRelayRow = fixture.signed(
            GroupRelaySet.Messages.template(
                relays = listOf(GroupRelay(NormalizedRelayUrl("wss://inbox.example.com/"))),
                createdAt = now - 70,
            ),
            createdAt = now - 70,
        )
        // Inbox public encryption key announcement (kind:10044)
        val inboxKeyHex = KeyPair().pubKey.toHexKey()
        val inboxKeyRow = fixture.signed(
            InboxAnnouncement.keyTemplate(inboxKeyHex, createdAt = now - 60),
            createdAt = now - 60,
        )
        // Child subgroup birth certificate (kind:30329) signed by this room
        val childCertRow = fixture.signed(
            EventTemplate<Event>(
                createdAt = now - 50,
                kind = SubgroupBirthCertificateEvent.KIND,
                tags = SubgroupBirthCertificateEvent.assembleTags(
                    subgroupChatRoomId = childFixture.chatRoomId,
                    parentChatRoomId = roomId,
                    thresholdPublicKey = childFixture.material.thresholdPublicKey.value.toHex(),
                    adminPublicKeys = listOf(deviceA.owner, "b".repeat(64)),
                    name = "Security WG",
                ),
                content = childFixture.chatRoomId,
            ),
            createdAt = now - 50,
        )

        deviceA.db.groupSignedEventDao().recordAll(
            listOf(profileRow, postRow, generalRelayRow, dmRelayRow, inboxKeyRow, childCertRow),
        )

        // Confederation charter (kind:9434) signed by the confederation naming this room
        val otherGroup = KeyPair().pubKey.toHexKey()
        val charterGroups = listOf(roomId, otherGroup).sorted()
        val charterEvent = confederationFixture.signed(
            EventTemplate<Event>(
                createdAt = now - 40,
                kind = ConfederationCharterEvent.KIND,
                tags = ConfederationCharterEvent.assembleTags(
                    name = "Atlas Confederation",
                    groups = charterGroups,
                    threshold = 2,
                ),
                content = ConfederationCharterEvent.content("Atlas Confederation", charterGroups.size),
            ),
            createdAt = now - 40,
        ).toEvent()
        val parsedCharter = assertNotNull(ConfederationCharterEvent.parse(charterEvent))
        deviceA.db.confederationDao().record(
            ConfederationEvent(
                id = charterEvent.id,
                kind = charterEvent.kind,
                pubKey = charterEvent.pubKey,
                proposalId = parsedCharter.id,
                eventCreatedAt = charterEvent.createdAt,
                eventJson = charterEvent.toJson(),
            ),
            invitees = parsedCharter.groups,
        )

        return SeededRoomState(
            dkgSessionId = dkgSessionId,
            thresholdPubKey = thresholdPubKey,
            secretShareHex = secretShareHex,
            inboxKeyHex = inboxKeyHex,
            keyStateEvent = keyStateRow.toEvent(),
            profileEvent = profileRow.toEvent(),
            postEvent = postRow.toEvent(),
            charterEvent = charterEvent,
        )
    }

    private data class SeededRoomState(
        val dkgSessionId: String,
        val thresholdPubKey: HexKey,
        val secretShareHex: HexKey,
        val inboxKeyHex: HexKey,
        val keyStateEvent: Event,
        val profileEvent: Event,
        val postEvent: Event,
        val charterEvent: Event,
    )

    @Test
    fun siblingJoinBackfillsKeyStateAndGroupSignedMetadataOverDeviceGroup() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = Device(account, now = now)
        val b = Device(account, now = now)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Laptop")
        var aCursor = a.acked.size
        var bCursor = b.acked.size

        // Let Device B top up private KeyPackages to Device A first.
        b.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)

        val fixture = GroupSignedEventFixture("1c0ffee0000000000000000000000000000000000000000000000000000000b1")
        val parentFixture = GroupSignedEventFixture("2c0ffee0000000000000000000000000000000000000000000000000000000b2")
        val childFixture = GroupSignedEventFixture("3c0ffee0000000000000000000000000000000000000000000000000000000b3")
        val confedFixture = GroupSignedEventFixture("4c0ffee0000000000000000000000000000000000000000000000000000000b4")

        val dana = MarmotStandIn()
        val routingId = createGovernedRoomForDevice(a, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a, fixture, parentFixture, childFixture, confedFixture, now)

        // Ensure wire snapshot carries no secret share bytes.
        val builtSnapshot = assertNotNull(
            DeviceGroupSignedStateBridge.buildSnapshot(
                database = a.db,
                ownerPublicKey = a.owner,
                fromSlot = a.groups.trust().ownSlot,
                toSlot = b.groups.trust().ownSlot,
                chatRoomId = fixture.chatRoomId,
                nowSeconds = now,
            ),
        )
        assertFalse(builtSnapshot.encode().contains(seeded.secretShareHex, ignoreCase = true))

        // Device A adds Device B to the governed room and pushes SiblingWelcome + signed-state snapshot.
        a.router.syncRooms()
        aCursor = drainDeviceGroupEventsBetween(a, aCursor, b)
        // Drain any follow-up request/response roundtrip if needed.
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)
        aCursor = drainDeviceGroupEventsBetween(a, aCursor, b)

        // Verify Device B materialized the room and adopted GroupKeyState.
        val bRoom = assertNotNull(b.db.chatRoomDao().findChatRoomById(fixture.chatRoomId))
        assertEquals(routingId, bRoom.routingId)

        val adopted = assertNotNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        assertEquals(seeded.dkgSessionId, adopted.dkgSessionId)
        assertEquals(seeded.thresholdPubKey, adopted.thresholdPublicKey)
        assertEquals(SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH), adopted.derivationPath)
        val adoptedParents = b.db.groupKeyStateDao().getParentsByChatRoomId(fixture.chatRoomId)
        assertEquals(listOf(parentFixture.chatRoomId), adoptedParents.map { it.parentChatRoomId })
        assertEquals(1, adopted.generation)
        assertEquals(1, GroupKeyStateEvent.MemberBinding.decodeAll(adopted.memberBindings).size)
        assertNotNull(GroupKeyStateManager.signedEventFor(b.db, fixture.chatRoomId))

        // Verify group-signed metadata populated on Device B.
        val bProfile = assertNotNull(
            GroupNostrProfile.newestAmong(
                b.db.groupSignedEventDao().getByChatRoomIdAndKind(fixture.chatRoomId, 0),
                fixture.chatRoomId,
            ),
        )
        assertEquals("Civilist Core", bProfile.name())
        assertEquals("Governed coordination room", bProfile.about())

        val bPosts = GroupPost.newestFirstAmong(
            b.db.groupSignedEventDao().getByChatRoomIdAndKind(fixture.chatRoomId, 1),
            fixture.chatRoomId,
        )
        assertEquals(listOf("Hello from the governed group!"), bPosts.map { it.content })

        val bRelayLists = GroupRelayList.allAmong(
            b.db.groupSignedEventDao().getByChatRoomId(fixture.chatRoomId),
            fixture.chatRoomId,
        )
        assertEquals(
            listOf("wss://relay.example.com/"),
            bRelayLists.first { it.set == GroupRelaySet.General }.relays.map { it.url.url },
        )
        assertEquals(
            listOf("wss://inbox.example.com/"),
            bRelayLists.first { it.set == GroupRelaySet.Messages }.relays.map { it.url.url },
        )
        assertEquals(seeded.inboxKeyHex, InboxAnnouncements.announcedKey(b.db, fixture.chatRoomId))

        val bSubgroups = SubgroupManager.subgroupsOf(b.db, fixture.chatRoomId)
        assertEquals(listOf(childFixture.chatRoomId), bSubgroups.map { it.chatRoomId })
        assertEquals(listOf(parentFixture.chatRoomId), SubgroupManager.parentsOf(b.db, fixture.chatRoomId))

        val bConfederations = ConfederationProfileManager.confederationsOf(b.db, fixture.chatRoomId)
        assertEquals(listOf(confedFixture.chatRoomId), bConfederations)
        assertEquals("Atlas Confederation", ConfederationProfileManager.membership(b.db, confedFixture.chatRoomId)?.name)

        // Strictly read-only: Device B holds ZERO DkgSession rows and cannot sign.
        assertTrue(b.db.dkgSessionDao().getOwnersOf(seeded.dkgSessionId).isEmpty())
        assertFalse(FrostSigningManager.canSign(b.db, fixture.chatRoomId, b.publicKey))
    }

    @Test
    fun siblingPullRequestBackfillsKeyStateWhenPushSnapshotWasDropped() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = Device(account, now = now)
        val b = Device(account, now = now)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Phone")
        var aCursor = a.acked.size
        var bCursor = b.acked.size

        b.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)

        val fixture = GroupSignedEventFixture("5c0ffee0000000000000000000000000000000000000000000000000000000b5")
        val parentFixture = GroupSignedEventFixture("6c0ffee0000000000000000000000000000000000000000000000000000000b6")
        val childFixture = GroupSignedEventFixture("7c0ffee0000000000000000000000000000000000000000000000000000000b7")
        val confedFixture = GroupSignedEventFixture("8c0ffee0000000000000000000000000000000000000000000000000000000b8")

        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, roomId = fixture.chatRoomId)
        seedRoomSignedStateOnDeviceA(a, fixture, parentFixture, childFixture, confedFixture, now)

        a.router.syncRooms()

        // Deliver everything except the final pushed SNAPSHOT_KIND event (so SiblingWelcome arrives without the push).
        val dgId = b.groups.deviceGroupNostrId()!!
        val dgEvents = a.ackedSlice(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(dgId, ignoreCase = true) == true }
        assertTrue(dgEvents.size >= 2, "Expected both SiblingWelcome and signed-state snapshot events")
        aCursor = a.acked.size

        // Feed SiblingWelcome (and any preceding inventory/heartbeat) to Device B, dropping the pushed snapshot.
        for (ev in dgEvents.dropLast(1)) {
            assertTrue(b.router.onGroupEvent(ev))
        }
        assertNotNull(b.db.chatRoomDao().findChatRoomById(fixture.chatRoomId))
        assertNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))

        // Device B automatically enqueued and flushed a REQUEST_KIND app event; deliver it to Device A.
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)
        // Deliver Device A's response snapshot back to Device B.
        aCursor = drainDeviceGroupEventsBetween(a, aCursor, b)

        assertNotNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        assertFalse(FrostSigningManager.canSign(b.db, fixture.chatRoomId, b.publicKey))
    }

    @Test
    fun forgedAndMismatchedSignaturesAreRejectedFailClosed() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val b = Device(account, now = now)
        b.engine.ensureRestored()

        val roomFixture = GroupSignedEventFixture("9c0ffee0000000000000000000000000000000000000000000000000000000b9")
        val otherRoomFixture = GroupSignedEventFixture("ac0ffee0000000000000000000000000000000000000000000000000000000ba")
        val roomId = roomFixture.chatRoomId
        MarmotStandIn.seedProfile(b.db, b.owner, "Owner")
        b.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = b.owner,
                subject = "Governed Room",
                description = null,
                mlsGroupState = "00",
            ),
        )

        val senderSlot = "1".repeat(64)
        val ownSlot = "2".repeat(64)

        val validKeyState = buildKeyStateEvent(roomFixture, "d".repeat(64), now - 50).toEvent()
        val forgedKeyStateSig = Event(
            id = validKeyState.id,
            pubKey = validKeyState.pubKey,
            createdAt = validKeyState.createdAt,
            kind = validKeyState.kind,
            tags = validKeyState.tags,
            content = validKeyState.content,
            sig = "f".repeat(128),
        )
        val tamperedKeyStateContent = Event(
            id = validKeyState.id,
            pubKey = validKeyState.pubKey,
            createdAt = validKeyState.createdAt,
            kind = validKeyState.kind,
            tags = validKeyState.tags,
            content = otherRoomFixture.material.thresholdPublicKey.value.toHex(),
            sig = validKeyState.sig,
        )
        val wrongRoomKeyState = buildKeyStateEvent(otherRoomFixture, "e".repeat(64), now - 40).toEvent()

        // 1. Forged signature on GroupKeyStateEvent -> rejected, nothing persisted.
        val forgedOutcome = DeviceGroupSignedStateBridge.applySnapshot(
            database = b.db,
            ownerPublicKey = b.owner,
            expectedFromSlot = senderSlot,
            ownSlot = ownSlot,
            snapshot = DeviceGroupSignedStateBridge.Snapshot(
                fromSlot = senderSlot,
                toSlot = ownSlot,
                roomId = roomId,
                keyState = forgedKeyStateSig,
            ),
            nowSeconds = now,
        )
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Rejected>(forgedOutcome)
        assertNull(GroupKeyStateManager.keyStateFor(b.db, roomId))
        assertEquals(0, b.db.groupSignedEventDao().countByChatRoomId(roomId))

        // 2. Tampered content / cross-room key state -> rejected.
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Rejected>(
            DeviceGroupSignedStateBridge.applySnapshot(
                database = b.db,
                ownerPublicKey = b.owner,
                expectedFromSlot = senderSlot,
                ownSlot = ownSlot,
                snapshot = DeviceGroupSignedStateBridge.Snapshot(
                    fromSlot = senderSlot,
                    toSlot = ownSlot,
                    roomId = roomId,
                    keyState = tamperedKeyStateContent,
                ),
                nowSeconds = now,
            ),
        )
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Rejected>(
            DeviceGroupSignedStateBridge.applySnapshot(
                database = b.db,
                ownerPublicKey = b.owner,
                expectedFromSlot = senderSlot,
                ownSlot = ownSlot,
                snapshot = DeviceGroupSignedStateBridge.Snapshot(
                    fromSlot = senderSlot,
                    toSlot = ownSlot,
                    roomId = roomId,
                    keyState = wrongRoomKeyState,
                ),
                nowSeconds = now,
            ),
        )

        // 3. Disallowed kind (even validly signed by the room!) + cross-room post + unrelated charter -> rejected.
        val disallowedGovEvent = roomFixture.signed(
            EventTemplate<Event>(
                createdAt = now - 30,
                kind = GovernanceStatementEvent.KIND,
                tags = emptyArray(),
                content = "{}",
            ),
            createdAt = now - 30,
        ).toEvent()
        val disallowedChatEvent = roomFixture.signed(
            EventTemplate<Event>(
                createdAt = now - 25,
                kind = ChatEvent.KIND,
                tags = emptyArray(),
                content = "chat does not belong here",
            ),
            createdAt = now - 25,
        ).toEvent()
        val crossRoomPost = otherRoomFixture.signed(GroupPost.template("Wrong room"), createdAt = now - 20).toEvent()
        val unrelatedCharter = otherRoomFixture.signed(
            EventTemplate<Event>(
                createdAt = now - 15,
                kind = ConfederationCharterEvent.KIND,
                tags = ConfederationCharterEvent.assembleTags(
                    name = "Unrelated",
                    groups = listOf(KeyPair().pubKey.toHexKey(), KeyPair().pubKey.toHexKey()),
                    threshold = 2,
                ),
                content = ConfederationCharterEvent.content("Unrelated", 2),
            ),
            createdAt = now - 15,
        ).toEvent()

        val disallowedOutcome = DeviceGroupSignedStateBridge.applySnapshot(
            database = b.db,
            ownerPublicKey = b.owner,
            expectedFromSlot = senderSlot,
            ownSlot = ownSlot,
            snapshot = DeviceGroupSignedStateBridge.Snapshot(
                fromSlot = senderSlot,
                toSlot = ownSlot,
                roomId = roomId,
                events = listOf(disallowedGovEvent, disallowedChatEvent, crossRoomPost),
                charters = listOf(unrelatedCharter),
            ),
            nowSeconds = now,
        )
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Rejected>(disallowedOutcome)
        assertEquals(4, disallowedOutcome.rejectedEvents)
        assertEquals(0, b.db.groupSignedEventDao().countByChatRoomId(roomId))
        assertTrue(ConfederationProfileManager.confederationsOf(b.db, roomId).isEmpty())

        // 4. Sender/recipient slot mismatch -> rejected wholesale even with valid key state.
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Rejected>(
            DeviceGroupSignedStateBridge.applySnapshot(
                database = b.db,
                ownerPublicKey = b.owner,
                expectedFromSlot = "9".repeat(64),
                ownSlot = ownSlot,
                snapshot = DeviceGroupSignedStateBridge.Snapshot(
                    fromSlot = senderSlot,
                    toSlot = ownSlot,
                    roomId = roomId,
                    keyState = validKeyState,
                ),
                nowSeconds = now,
            ),
        )
        assertNull(GroupKeyStateManager.keyStateFor(b.db, roomId))

        // 5. Mixed snapshot: valid key state + forged post -> valid key state adopted, forged post dropped.
        val realPost = roomFixture.signed(GroupPost.template("Real text"), createdAt = now - 10).toEvent()
        val forgedPost = Event(
            id = realPost.id,
            pubKey = realPost.pubKey,
            createdAt = realPost.createdAt,
            kind = realPost.kind,
            tags = realPost.tags,
            content = "Tampered text",
            sig = realPost.sig,
        )
        val mixedOutcome = DeviceGroupSignedStateBridge.applySnapshot(
            database = b.db,
            ownerPublicKey = b.owner,
            expectedFromSlot = senderSlot,
            ownSlot = ownSlot,
            snapshot = DeviceGroupSignedStateBridge.Snapshot(
                fromSlot = senderSlot,
                toSlot = ownSlot,
                roomId = roomId,
                keyState = validKeyState,
                events = listOf(forgedPost),
            ),
            nowSeconds = now,
        )
        val applied = assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Applied>(mixedOutcome)
        assertTrue(applied.adoptedKeyState)
        assertEquals(1, applied.recordedRoomEvents)
        assertEquals(1, applied.rejectedEvents)
        assertNotNull(GroupKeyStateManager.keyStateFor(b.db, roomId))
        assertTrue(b.db.groupSignedEventDao().getByChatRoomIdAndKind(roomId, 1).isEmpty())
    }

    @Test
    fun idempotentReplayDoesNotDuplicateOrRegressKeyState() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val b = Device(account, now = now)
        b.engine.ensureRestored()

        val fixture = GroupSignedEventFixture("bc0ffee0000000000000000000000000000000000000000000000000000000bb")
        val roomId = fixture.chatRoomId
        MarmotStandIn.seedProfile(b.db, b.owner, "Owner")
        b.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = b.owner,
                subject = "Idempotent Room",
                description = null,
                mlsGroupState = "00",
            ),
        )

        val senderSlot = "1".repeat(64)
        val ownSlot = "2".repeat(64)
        val gen0KeyState = buildKeyStateEvent(fixture, "d".repeat(64), now - 100, generation = null).toEvent()
        val gen1KeyState = buildKeyStateEvent(
            fixture = fixture,
            dkgSessionId = "d".repeat(64),
            createdAt = now - 50,
            generation = GroupKeyStateEvent.ShareGenerationTags(
                generation = 1,
                publicSharesHash = ShareGenerations.publicSharesHash(fixture.material.publicShares),
                refreshId = "e".repeat(64),
                retiredIds = emptyList(),
            ),
        ).toEvent()
        val post = fixture.signed(GroupPost.template("Signed post"), createdAt = now - 40).toEvent()

        val snap1 = DeviceGroupSignedStateBridge.Snapshot(
            fromSlot = senderSlot,
            toSlot = ownSlot,
            roomId = roomId,
            keyState = gen1KeyState,
            events = listOf(post),
        )
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Applied>(
            DeviceGroupSignedStateBridge.applySnapshot(b.db, b.owner, senderSlot, ownSlot, snap1, now),
        )
        val firstSavedAt = assertNotNull(b.db.groupSignedEventDao().getById(post.id)).savedAt
        assertEquals(2, b.db.groupSignedEventDao().countByChatRoomId(roomId))
        assertEquals(1, assertNotNull(GroupKeyStateManager.keyStateFor(b.db, roomId)).generation)

        // Replay exact same snapshot -> idempotent, no duplicates, savedAt preserved.
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Applied>(
            DeviceGroupSignedStateBridge.applySnapshot(b.db, b.owner, senderSlot, ownSlot, snap1, now + 10),
        )
        assertEquals(2, b.db.groupSignedEventDao().countByChatRoomId(roomId))
        assertEquals(firstSavedAt, assertNotNull(b.db.groupSignedEventDao().getById(post.id)).savedAt)
        assertEquals(1, assertNotNull(GroupKeyStateManager.keyStateFor(b.db, roomId)).generation)

        // Replay older generation-0 snapshot -> must NOT regress GroupKeyState below generation 1.
        val olderSnap = DeviceGroupSignedStateBridge.Snapshot(
            fromSlot = senderSlot,
            toSlot = ownSlot,
            roomId = roomId,
            keyState = gen0KeyState,
        )
        assertIs<DeviceGroupSignedStateBridge.ApplyOutcome.Applied>(
            DeviceGroupSignedStateBridge.applySnapshot(b.db, b.owner, senderSlot, ownSlot, olderSnap, now + 20),
        )
        assertEquals(1, assertNotNull(GroupKeyStateManager.keyStateFor(b.db, roomId)).generation)
    }

    @Test
    fun restartPersistencePreservesDeferredSnapshotAndAdoptedState() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val dirB = Files.createTempDirectory("dg-signed-state-b").toFile().also { tempDirs += it }

        val a = Device(account, now = now)
        val b1 = Device(account, now = now, database = openFileDb(dirB))
        a.engine.ensureRestored()
        b1.engine.ensureRestored()

        pairDevicesOverSas(a, b1, label = "Persistent Phone")
        var aCursor = a.acked.size
        var bCursor = b1.acked.size

        b1.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b1, bCursor, a)

        val fixture = GroupSignedEventFixture("cc0ffee0000000000000000000000000000000000000000000000000000000bc")
        val parentFixture = GroupSignedEventFixture("dc0ffee0000000000000000000000000000000000000000000000000000000bd")
        val childFixture = GroupSignedEventFixture("ec0ffee0000000000000000000000000000000000000000000000000000000be")
        val confedFixture = GroupSignedEventFixture("fc0ffee0000000000000000000000000000000000000000000000000000000bf")

        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a, fixture, parentFixture, childFixture, confedFixture, now)

        a.router.syncRooms()
        val dgId = b1.groups.deviceGroupNostrId()!!
        val dgEvents = a.ackedSlice(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(dgId, ignoreCase = true) == true }
        assertTrue(dgEvents.size >= 2)
        val precedingEvents = dgEvents.dropLast(1)
        val snapshotEvent = dgEvents.last()

        // Deliver SNAPSHOT BEFORE SiblingWelcome (out-of-order relay delivery!).
        assertTrue(b1.router.onGroupEvent(snapshotEvent))
        // Room doesn't exist yet, so snapshot MUST be durably deferred in DeviceGroupStores.
        assertNull(b1.db.chatRoomDao().findChatRoomById(fixture.chatRoomId))
        assertTrue(b1.stores.loadPendingAppEvents().isNotEmpty())

        // Simulate full process restart of Device B before SiblingWelcome arrives.
        b1.engine.awaitDrained()
        b1.db.close()
        devices.remove(b1)
        databases.remove(b1.db)

        val b2 = Device(account, now = now + 5, database = openFileDb(dirB))
        b2.engine.ensureRestored()
        assertTrue(b2.stores.loadPendingAppEvents().isNotEmpty())

        // Now deliver SiblingWelcome after restart -> deferred snapshot applies automatically!
        for (ev in precedingEvents) {
            assertTrue(b2.router.onGroupEvent(ev))
        }
        assertNotNull(b2.db.chatRoomDao().findChatRoomById(fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, GroupKeyStateManager.keyStateFor(b2.db, fixture.chatRoomId)?.thresholdPublicKey)
        assertTrue(b2.stores.loadPendingAppEvents().isEmpty())

        // Simulate a SECOND full process restart and verify all adopted state persists on disk.
        b2.engine.awaitDrained()
        b2.db.close()
        devices.remove(b2)
        databases.remove(b2.db)

        val b3 = Device(account, now = now + 10, database = openFileDb(dirB))
        b3.engine.ensureRestored()
        val persistedKeyState = assertNotNull(GroupKeyStateManager.keyStateFor(b3.db, fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, persistedKeyState.thresholdPublicKey)
        assertEquals(listOf(parentFixture.chatRoomId), SubgroupManager.parentsOf(b3.db, fixture.chatRoomId))
        assertEquals(
            "Civilist Core",
            GroupNostrProfile.newestAmong(
                b3.db.groupSignedEventDao().getByChatRoomIdAndKind(fixture.chatRoomId, 0),
                fixture.chatRoomId,
            )?.name(),
        )
        assertEquals(seeded.inboxKeyHex, InboxAnnouncements.announcedKey(b3.db, fixture.chatRoomId))
        assertEquals(listOf(confedFixture.chatRoomId), ConfederationProfileManager.confederationsOf(b3.db, fixture.chatRoomId))
        assertFalse(FrostSigningManager.canSign(b3.db, fixture.chatRoomId, b3.publicKey))
    }

    @Test
    fun sizeAndItemCapsAreEnforcedOnBuildAndDecode() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = Device(account, now = now)
        a.engine.ensureRestored()

        val fixture = GroupSignedEventFixture("0d0ffee0000000000000000000000000000000000000000000000000000000c1")
        val roomId = fixture.chatRoomId
        MarmotStandIn.seedProfile(a.db, a.owner, "Owner")
        a.db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = a.owner,
                subject = "Large Room",
                description = null,
                mlsGroupState = "00",
            ),
        )

        val keyStateRow = buildKeyStateEvent(fixture, "d".repeat(64), now - 500)
        val profileRow = fixture.signed(
            GroupNostrProfile.template(null, "Big Group", "Lots of posts", "", "", ""),
            createdAt = now - 400,
        )
        val manyPosts = (1..80).map { i ->
            fixture.signed(
                GroupPost.template("Post #$i: " + "x".repeat(400)),
                createdAt = now - 300 + i,
            )
        }
        a.db.groupSignedEventDao().recordAll(listOf(keyStateRow, profileRow) + manyPosts)

        val fromSlot = "1".repeat(64)
        val toSlot = "2".repeat(64)
        val built = assertNotNull(
            DeviceGroupSignedStateBridge.buildSnapshot(
                database = a.db,
                ownerPublicKey = a.owner,
                fromSlot = fromSlot,
                toSlot = toSlot,
                chatRoomId = roomId,
                nowSeconds = now,
            ),
        )
        val encoded = built.encode()
        assertTrue(built.totalEventCount <= DeviceGroupSignedStateBridge.MAX_SNAPSHOT_EVENTS)
        assertTrue(DeviceGroupSignedStateBridge.fitsWithinSnapshotByteCap(encoded))
        // Priority 1 & 2 (key state + profile) are always preserved ahead of older posts.
        assertEquals(keyStateRow.id, built.keyState?.id)
        assertTrue(built.events.any { it.id == profileRow.id })
        assertTrue(built.events.size < manyPosts.size)

        // Decode rejects oversized raw bytes.
        val oversizedRaw = buildJsonObject {
            put("version", DeviceGroupSignedStateBridge.SCHEMA_VERSION)
            put("from", fromSlot)
            put("to", toSlot)
            put("room_id", roomId)
            put("padding", "a".repeat(DeviceGroupSignedStateBridge.MAX_SNAPSHOT_BYTES + 100))
        }.toString()
        assertNull(DeviceGroupSignedStateBridge.decodeSnapshot(oversizedRaw))

        // Decode rejects payloads exceeding MAX_SNAPSHOT_EVENTS.
        val tooManyEventsJson = buildJsonObject {
            put("version", DeviceGroupSignedStateBridge.SCHEMA_VERSION)
            put("from", fromSlot)
            put("to", toSlot)
            put("room_id", roomId)
            put(
                "events",
                buildJsonArray {
                    repeat(DeviceGroupSignedStateBridge.MAX_SNAPSHOT_EVENTS + 1) { idx ->
                        val tiny = Event(
                            id = idx.toString().padStart(64, '0'),
                            pubKey = roomId,
                            createdAt = now,
                            kind = 1,
                            tags = emptyArray(),
                            content = "a",
                            sig = "0".repeat(128),
                        )
                        add(CommonJson.parseToJsonElement(tiny.toJson()))
                    }
                },
            )
        }.toString()
        assertNull(DeviceGroupSignedStateBridge.decodeSnapshot(tooManyEventsJson))

        // Decode rejects empty snapshot (zero events).
        val emptySnapshotJson = buildJsonObject {
            put("version", DeviceGroupSignedStateBridge.SCHEMA_VERSION)
            put("from", fromSlot)
            put("to", toSlot)
            put("room_id", roomId)
            put("events", buildJsonArray {})
            put("charters", buildJsonArray {})
        }.toString()
        assertNull(DeviceGroupSignedStateBridge.decodeSnapshot(emptySnapshotJson))

        // Decode rejects unsupported schema version.
        val wrongVersionJson = encoded.replace(DeviceGroupSignedStateBridge.SCHEMA_VERSION, "group-signed-state-v2")
        assertNull(DeviceGroupSignedStateBridge.decodeSnapshot(wrongVersionJson))

        // Decode rejects oversized request.
        assertNull(DeviceGroupSignedStateBridge.decodeRequest("x".repeat(DeviceGroupSignedStateBridge.MAX_REQUEST_BYTES + 1)))

        // Pin registered kind numbers inside KindRegistry.LIBRARY_BANDS (30370..30439).
        assertEquals(30433, DeviceGroupSignedStateBridge.SNAPSHOT_KIND)
        assertEquals(30434, DeviceGroupSignedStateBridge.REQUEST_KIND)
    }

    private suspend fun makeOutboundAppEventFillers(device: Device, count: Int, now: Long): List<PersistedOutboundAppEvent> {
        val dgId = requireNotNull(device.groups.deviceGroupNostrId())
        val signer = NostrSignerInternal(KeyPair())
        val sampleEvent = signer.sign(
            GroupEvent.build(
                encryptedContentBase64 = Base64.encode(byteArrayOf(1, 2, 3, 4)),
                nostrGroupId = dgId,
                createdAt = now,
            ),
        )
        val json = sampleEvent.toJson()
        return (0 until count).map { idx ->
            PersistedOutboundAppEvent(
                logicalKey = "filler:$idx",
                eventJson = json,
            )
        }
    }

    @Test
    fun fullOutboxBackpressureOnAddFinalizationRecoversAcrossColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val dirA = Files.createTempDirectory("dg-signed-state-full-add-a").toFile().also { tempDirs += it }

        val a1 = Device(account, now = now, database = openFileDb(dirA))
        val b = Device(account, now = now)
        a1.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a1, b, label = "Laptop")
        var bCursor = b.acked.size
        b.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a1)

        val fixture = GroupSignedEventFixture("1e0ffee0000000000000000000000000000000000000000000000000000000d1")
        val parentFixture = GroupSignedEventFixture("2e0ffee0000000000000000000000000000000000000000000000000000000d2")
        val childFixture = GroupSignedEventFixture("3e0ffee0000000000000000000000000000000000000000000000000000000d3")
        val confedFixture = GroupSignedEventFixture("4e0ffee0000000000000000000000000000000000000000000000000000000d4")

        val dana = MarmotStandIn()
        val routingId = createGovernedRoomForDevice(a1, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a1, fixture, parentFixture, childFixture, confedFixture, now)

        // Stage and confirm PendingSiblingAdd on a1 without finalizing yet (blocking finalization once),
        // so inventory/heartbeat are already settled and reconciliation on a2 hits exact 255 -> 256 saturation.
        a1.publishFilter = { ev -> (ev as? GroupEvent)?.groupId()?.equals(routingId, ignoreCase = true) != true }
        a1.router.syncRooms()
        val pendingAdd = a1.stores.loadPendingSiblingAdds().single()
        var finalizeBlocked = false
        a1.router.beforeFinalizePendingSiblingAddTransitionForTest = {
            a1.router.beforeFinalizePendingSiblingAddTransitionForTest = null
            finalizeBlocked = true
            throw IllegalStateException("defer finalize until restarted with 255 fillers")
        }
        assertEquals(
            MarmotEngine.CommitApplyOutcome.APPLIED,
            a1.engine.confirmPublished(pendingAdd.obligationId, pendingAdd.carrierId),
        )
        withTimeout(5_000L) {
            while (!finalizeBlocked) {
                delay(10L)
            }
        }
        val fillers255 = makeOutboundAppEventFillers(a1, 255, now)
        a1.engine.awaitDrained()
        a1.db.close()
        devices.remove(a1)
        databases.remove(a1.db)

        // Restart Device A with 255 outbound app events already persisted so kind:461 takes slot #256
        // and the signed-state snapshot push hits full-outbox backpressure (256/256).
        val a2 = Device(account, now = now + 2, database = openFileDb(dirA))
        a2.router.outboxRetryInitialDelayMs = 600_000L
        a2.engine.ensureRestored()
        a2.publishEnabled = false
        a2.stores.savePendingOutboundAppEvents(fillers255)
        a2.router.syncRooms()

        // The durable PUSH obligation MUST be persisted on disk while outbox was full (256/256 with kind:461).
        val pendingWork = a2.stores.loadPendingSignedStateWork()
        assertEquals(1, pendingWork.size)
        assertEquals(DeviceGroupStores.SIGNED_STATE_WORK_PUSH, pendingWork.single().kind)
        assertEquals(fixture.chatRoomId.lowercase(), pendingWork.single().chatRoomId)
        assertTrue(a2.stores.loadPendingSiblingAdds().isEmpty())

        // Deliver only the SiblingWelcome (no snapshot was sent yet because outbox was full).
        val a2Outbound = a2.stores.loadPendingOutboundAppEvents()
        val swEntry = assertNotNull(a2Outbound.firstOrNull { it.logicalKey.startsWith("sw:") })
        val swEvent = Event.fromJson(swEntry.eventJson) as GroupEvent
        // Keep Device B quiet so we isolate Device A's cold-restart PUSH recovery.
        b.router.outboxRetryInitialDelayMs = 600_000L
        b.publishEnabled = false
        assertTrue(b.router.onGroupEvent(swEvent))
        assertNotNull(b.db.chatRoomDao().findChatRoomById(fixture.chatRoomId))
        assertNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))

        // Cold restart Device A, clear filler saturation, and let syncRooms drain the persisted PUSH.
        a2.engine.awaitDrained()
        a2.db.close()
        devices.remove(a2)
        databases.remove(a2.db)

        val a3 = Device(account, now = now + 10, database = openFileDb(dirA))
        a3.engine.ensureRestored()
        a3.stores.savePendingOutboundAppEvents(emptyList())
        assertEquals(1, a3.stores.loadPendingSignedStateWork().size)
        val a3Cursor = a3.acked.size
        a3.router.syncRooms()
        assertTrue(a3.stores.loadPendingSignedStateWork().isEmpty())

        drainDeviceGroupEventsBetween(a3, a3Cursor, b)
        val adopted = assertNotNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, adopted.thresholdPublicKey)
        assertFalse(FrostSigningManager.canSign(b.db, fixture.chatRoomId, b.publicKey))
    }

    @Test
    fun fullOutboxBackpressureOnSiblingWelcomeJoinRecoversAcrossColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val dirB = Files.createTempDirectory("dg-signed-state-full-join-b").toFile().also { tempDirs += it }

        val a = Device(account, now = now)
        val b1 = Device(account, now = now, database = openFileDb(dirB))
        a.engine.ensureRestored()
        b1.engine.ensureRestored()

        pairDevicesOverSas(a, b1, label = "Phone")
        var aCursor = a.acked.size
        var bCursor = b1.acked.size
        b1.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b1, bCursor, a)

        val fixture = GroupSignedEventFixture("5e0ffee0000000000000000000000000000000000000000000000000000000d5")
        val parentFixture = GroupSignedEventFixture("6e0ffee0000000000000000000000000000000000000000000000000000000d6")
        val childFixture = GroupSignedEventFixture("7e0ffee0000000000000000000000000000000000000000000000000000000d7")
        val confedFixture = GroupSignedEventFixture("8e0ffee0000000000000000000000000000000000000000000000000000000d8")

        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a, fixture, parentFixture, childFixture, confedFixture, now)

        a.router.syncRooms()
        val dgId = b1.groups.deviceGroupNostrId()!!
        val dgEvents = a.ackedSlice(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(dgId, ignoreCase = true) == true }
        assertTrue(dgEvents.size >= 2)
        aCursor = a.acked.size

        // Restart Device B with a FULL 256-event outbox and publishing disabled so REQUEST_KIND cannot enqueue.
        val fillers256 = makeOutboundAppEventFillers(b1, 256, now)
        b1.engine.awaitDrained()
        b1.db.close()
        devices.remove(b1)
        databases.remove(b1.db)

        val b2 = Device(account, now = now + 2, database = openFileDb(dirB))
        b2.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        b2.router.outboxRetryInitialDelayMs = 600_000L
        b2.engine.ensureRestored()
        b2.publishEnabled = false
        b2.stores.savePendingOutboundAppEvents(fillers256)

        // Deliver SiblingWelcome without the pushed snapshot.
        for (ev in dgEvents.dropLast(1)) {
            assertTrue(b2.router.onGroupEvent(ev))
        }
        assertNotNull(b2.db.chatRoomDao().findChatRoomById(fixture.chatRoomId))
        assertNull(GroupKeyStateManager.keyStateFor(b2.db, fixture.chatRoomId))
        // Durable REQUEST obligation MUST be persisted on disk despite full outbox.
        val pendingWork = b2.stores.loadPendingSignedStateWork()
        assertEquals(1, pendingWork.size)
        assertEquals(DeviceGroupStores.SIGNED_STATE_WORK_REQUEST, pendingWork.single().kind)
        assertEquals(fixture.chatRoomId.lowercase(), pendingWork.single().chatRoomId)

        // Cold restart Device B, free outbox space, and let syncRooms emit the persisted REQUEST_KIND.
        b2.engine.awaitDrained()
        b2.db.close()
        devices.remove(b2)
        databases.remove(b2.db)

        val b3 = Device(account, now = now + 10, database = openFileDb(dirB))
        b3.engine.ensureRestored()
        b3.stores.savePendingOutboundAppEvents(emptyList())
        assertEquals(1, b3.stores.loadPendingSignedStateWork().size)
        val b3Cursor = b3.acked.size
        b3.router.syncRooms()
        assertTrue(b3.stores.loadPendingSignedStateWork().isEmpty())

        drainDeviceGroupEventsBetween(b3, b3Cursor, a)
        drainDeviceGroupEventsBetween(a, aCursor, b3)

        val adopted = assertNotNull(GroupKeyStateManager.keyStateFor(b3.db, fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, adopted.thresholdPublicKey)
        assertFalse(FrostSigningManager.canSign(b3.db, fixture.chatRoomId, b3.publicKey))
    }

    @Test
    fun fullOutboxBackpressureOnRequestResponderKeepsAppEventAndRecoversAcrossColdRestart() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val dirA = Files.createTempDirectory("dg-signed-state-full-resp-a").toFile().also { tempDirs += it }

        val a1 = Device(account, now = now, database = openFileDb(dirA))
        val b = Device(account, now = now)
        a1.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a1, b, label = "Tablet")
        var aCursor = a1.acked.size
        var bCursor = b.acked.size
        b.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a1)

        val fixture = GroupSignedEventFixture("9e0ffee0000000000000000000000000000000000000000000000000000000d9")
        val parentFixture = GroupSignedEventFixture("ae0ffee0000000000000000000000000000000000000000000000000000000da")
        val childFixture = GroupSignedEventFixture("be0ffee0000000000000000000000000000000000000000000000000000000db")
        val confedFixture = GroupSignedEventFixture("ce0ffee0000000000000000000000000000000000000000000000000000000dc")

        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a1, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a1, fixture, parentFixture, childFixture, confedFixture, now)

        a1.router.syncRooms()
        val dgId = b.groups.deviceGroupNostrId()!!
        val dgEvents = a1.ackedSlice(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(dgId, ignoreCase = true) == true }
        assertTrue(dgEvents.size >= 2)

        // Deliver only SiblingWelcome to B so B emits REQUEST_KIND.
        for (ev in dgEvents.dropLast(1)) {
            assertTrue(b.router.onGroupEvent(ev))
        }
        assertNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        val requestEvents = b.ackedSlice(bCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(dgId, ignoreCase = true) == true }
        assertTrue(requestEvents.isNotEmpty(), "Expected Device B to emit REQUEST_KIND")

        // Restart Device A with a FULL 256-event outbox and publishing paused so responder hits OUTBOX_FULL.
        val fillers256 = makeOutboundAppEventFillers(a1, 256, now)
        a1.engine.awaitDrained()
        a1.db.close()
        devices.remove(a1)
        databases.remove(a1.db)

        val a2 = Device(account, now = now + 2, database = openFileDb(dirA))
        a2.engine.deviceGroupRoomSyncBaseDelayMsForTest = 600_000L
        a2.router.outboxRetryInitialDelayMs = 600_000L
        a2.engine.ensureRestored()
        a2.publishEnabled = false
        a2.stores.savePendingOutboundAppEvents(fillers256)

        for (reqEv in requestEvents) {
            assertTrue(a2.router.onGroupEvent(reqEv))
        }
        // Responder MUST return KEEP (retaining PendingDeviceGroupAppEvent on disk), NOT DROP.
        assertTrue(a2.stores.loadPendingAppEvents().isNotEmpty(), "Expected REQUEST_KIND to be retained when outbox is full")

        // Cold restart Device A, clear fillers, let syncRooms retry the retained REQUEST_KIND and flush the snapshot.
        a2.engine.awaitDrained()
        a2.db.close()
        devices.remove(a2)
        databases.remove(a2.db)

        val a3 = Device(account, now = now + 10, database = openFileDb(dirA))
        a3.engine.ensureRestored()
        a3.stores.savePendingOutboundAppEvents(emptyList())
        assertTrue(a3.stores.loadPendingAppEvents().isNotEmpty())
        val a3Cursor = a3.acked.size
        a3.router.syncRooms()
        assertTrue(a3.stores.loadPendingAppEvents().isEmpty())

        drainDeviceGroupEventsBetween(a3, a3Cursor, b)
        val adopted = assertNotNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, adopted.thresholdPublicKey)
    }

    @Test
    fun throwOnceAndCancellationRecoverThroughSiblingWelcomeAndRequestResponder() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = Device(account, now = now)
        val b = Device(account, now = now)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Workstation")
        var aCursor = a.acked.size
        var bCursor = b.acked.size
        b.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)

        val fixture = GroupSignedEventFixture("de0ffee0000000000000000000000000000000000000000000000000000000dd")
        val parentFixture = GroupSignedEventFixture("ee0ffee0000000000000000000000000000000000000000000000000000000de")
        val childFixture = GroupSignedEventFixture("fe0ffee0000000000000000000000000000000000000000000000000000000df")
        val confedFixture = GroupSignedEventFixture("0f0ffee0000000000000000000000000000000000000000000000000000000e0")

        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a, fixture, parentFixture, childFixture, confedFixture, now)

        a.router.syncRooms()
        val dgId = b.groups.deviceGroupNostrId()!!
        val dgEvents = a.ackedSlice(aCursor).filterIsInstance<GroupEvent>()
            .filter { it.groupId()?.equals(dgId, ignoreCase = true) == true }
        assertTrue(dgEvents.size >= 2)
        aCursor = a.acked.size

        // 1. First SiblingWelcome attempt (WelcomeResult.Joined path) hits a transient throw-once on persisting REQUEST.
        var saveAttempts = 0
        b.stores.beforePendingSignedStateWorkSaveForTest = {
            saveAttempts++
            when (saveAttempts) {
                1 -> throw IllegalStateException("Injected transient DB failure on Joined path")
                2 -> throw CancellationException("Injected cancellation on AlreadyJoined path")
            }
        }
        val kpCountBefore = b.stores.privateKeyPackages.load()?.issued?.size ?: 0
        for (ev in dgEvents.dropLast(1)) {
            assertTrue(b.router.onGroupEvent(ev))
        }
        // PendingSiblingWelcome MUST be retained and issued KeyPackage MUST NOT be consumed!
        assertEquals(1, saveAttempts)
        assertTrue(b.stores.loadPendingSiblingWelcomes().isNotEmpty())
        assertEquals(kpCountBefore, b.stores.privateKeyPackages.load()?.issued?.size)

        // 2. Second attempt (WelcomeResult.AlreadyJoined path) hits CancellationException -> still retains continuation & KP.
        var cancelled = false
        try {
            b.router.flushPendingSiblingWelcomes()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(2, saveAttempts)
        assertTrue(b.stores.loadPendingSiblingWelcomes().isNotEmpty())
        assertEquals(kpCountBefore, b.stores.privateKeyPackages.load()?.issued?.size)

        // 3. Third attempt (WelcomeResult.AlreadyJoined path) succeeds -> consumes KP, drops PendingSiblingWelcome, sends REQUEST.
        b.stores.beforePendingSignedStateWorkSaveForTest = null
        b.router.flushPendingSiblingWelcomes()
        b.router.flushDeviceGroupOutbox()
        assertTrue(b.stores.loadPendingSiblingWelcomes().isEmpty())
        assertTrue(b.stores.loadPendingSignedStateWork().isEmpty())
        assertEquals(kpCountBefore - 1, b.stores.privateKeyPackages.load()?.issued?.size)

        // 4. On Device A responder, inject throw-once on persisting outbound app events -> REQUEST_KIND MUST stay retained.
        var persistAttempts = 0
        a.stores.beforePendingOutboundAppEventsSaveForTest = {
            persistAttempts++
            if (persistAttempts == 1) {
                throw IllegalStateException("Injected transient persist failure on REQUEST responder")
            }
        }
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)
        assertEquals(1, persistAttempts)
        assertTrue(a.stores.loadPendingAppEvents().isNotEmpty(), "Responder failure must retain PendingDeviceGroupAppEvent")

        // 5. Retry on Device A succeeds without losing the response snapshot.
        a.stores.beforePendingOutboundAppEventsSaveForTest = null
        a.router.flushPendingAppEvents()
        a.router.flushDeviceGroupOutbox()
        assertTrue(a.stores.loadPendingAppEvents().isEmpty())

        aCursor = drainDeviceGroupEventsBetween(a, aCursor, b)
        val adopted = assertNotNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, adopted.thresholdPublicKey)
    }

    @Test
    fun throwOnceAndCancellationDuringAddFinalizationRetainsPendingSiblingAddAndUnlinkClearsWork() = runBlocking<Unit> {
        val account = KeyPair()
        val now = TimeUtils.now()
        val a = Device(account, now = now)
        val b = Device(account, now = now)
        a.engine.ensureRestored()
        b.engine.ensureRestored()

        pairDevicesOverSas(a, b, label = "Mini")
        var aCursor = a.acked.size
        var bCursor = b.acked.size
        b.router.syncRooms()
        bCursor = drainDeviceGroupEventsBetween(b, bCursor, a)

        val fixture = GroupSignedEventFixture("1f0ffee0000000000000000000000000000000000000000000000000000000e1")
        val parentFixture = GroupSignedEventFixture("2f0ffee0000000000000000000000000000000000000000000000000000000e2")
        val childFixture = GroupSignedEventFixture("3f0ffee0000000000000000000000000000000000000000000000000000000e3")
        val confedFixture = GroupSignedEventFixture("4f0ffee0000000000000000000000000000000000000000000000000000000e4")

        val dana = MarmotStandIn()
        createGovernedRoomForDevice(a, dana, roomId = fixture.chatRoomId)
        val seeded = seedRoomSignedStateOnDeviceA(a, fixture, parentFixture, childFixture, confedFixture, now)

        // Inject throw-once AND CancellationException on savePendingSignedStateWork during add finalization
        // -> PendingSiblingAdd MUST be retained across both failures!
        var failMode = "throw"
        var finalizeSaveAttempts = 0
        a.stores.beforePendingSignedStateWorkSaveForTest = {
            finalizeSaveAttempts++
            when (failMode) {
                "throw" -> throw IllegalStateException("Injected transient failure saving PUSH obligation")
                "cancel" -> throw CancellationException("Injected cancellation saving PUSH obligation")
            }
        }
        a.router.syncRooms()
        withTimeout(5_000L) {
            while (finalizeSaveAttempts < 1) {
                delay(15L)
            }
        }
        a.router.awaitIdle()
        assertTrue(finalizeSaveAttempts >= 1)
        assertTrue(a.stores.loadPendingSiblingAdds().isNotEmpty(), "PendingSiblingAdd must stay durable on save failure")

        // Second attempt hits CancellationException during reconciliation -> PendingSiblingAdd still retained!
        val attemptsBeforeCancel = finalizeSaveAttempts
        failMode = "cancel"
        var cancelled = false
        try {
            a.router.syncRooms()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(finalizeSaveAttempts > attemptsBeforeCancel)
        assertTrue(a.stores.loadPendingSiblingAdds().isNotEmpty(), "PendingSiblingAdd must stay durable on cancellation")

        // Third attempt reconciles PendingSiblingAdd, saves PUSH, removes PendingSiblingAdd, and flushes snapshot.
        failMode = "pass"
        a.stores.beforePendingSignedStateWorkSaveForTest = null
        a.router.syncRooms()
        assertTrue(a.stores.loadPendingSiblingAdds().isEmpty())
        assertTrue(a.stores.loadPendingSignedStateWork().isEmpty())

        aCursor = drainDeviceGroupEventsBetween(a, aCursor, b)
        val adopted = assertNotNull(GroupKeyStateManager.keyStateFor(b.db, fixture.chatRoomId))
        assertEquals(seeded.thresholdPubKey, adopted.thresholdPublicKey)

        // Unlink scrubs any persisted PendingSignedStateWork cleanly.
        b.stores.savePendingSignedStateWork(
            PendingSignedStateWork(
                kind = DeviceGroupStores.SIGNED_STATE_WORK_REQUEST,
                chatRoomId = fixture.chatRoomId,
                targetSlot = a.groups.trust().ownSlot,
                createdAt = now,
            ),
        )
        assertEquals(1, b.stores.loadPendingSignedStateWork().size)
        b.router.completeLocalUnlink()
        assertTrue(b.stores.loadPendingSignedStateWork().isEmpty())
    }
}
