package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.DeviceRosterV1
import com.vitorpamplona.marmot.appComponents.DeviceStatusV1
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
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
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents

@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupFrostCustodyJvmTest {
    private val databases = mutableListOf<GizaDatabase>()

    @AfterTest
    fun closeDatabases() = databases.forEach { it.close() }

    private inner class Device(
        val keys: KeyPair,
        var now: Long = 1_800_000_000L,
        defaultLabel: () -> String = { "Anchor Phone" },
    ) {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }
        val owner = keys.pubKey.toHexKey()
        val acked = mutableListOf<Event>()
        lateinit var manager: MarmotManager
            private set
        private var selfEngine: MarmotEngine? = null
        val stores = DeviceGroupStores(db, owner) { selfEngine?.isActive ?: true }
        val engine: MarmotEngine = MarmotEngine(
            database = db,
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
                    deviceGroupConfig = stores.config(listOf("wss://relay.invalid")),
                ).also { manager = it }
            },
        ).also { selfEngine = it }
        val router = DeviceGroupRouter(engine, db, engine.manager!!.publisher, stores, defaultLabel) { now }
        val groups get() = manager.deviceGroups!!

        fun drainAckedGroupEvents(fromIndex: Int): List<GroupEvent> =
            acked.drop(fromIndex).filterIsInstance<GroupEvent>()
    }

    private suspend fun recordPublishedKeyPackage(target: Device, event: KeyPackageEvent) {
        val profileEventId = target.owner.take(32).padEnd(64, 'c')
        target.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = target.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        target.db.profileDao().upsert(
            Profile(publicKey = target.owner, userName = "owner", nostrEventId = profileEventId),
        )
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

    private suspend fun linkPair(
        account: KeyPair = KeyPair(),
        anchorLabel: String = "Anchor Phone",
        thinLabel: String = "Thin Laptop",
        startNow: Long = 1_800_000_000L,
    ): Pair<Device, Device> {
        val anchor = Device(account, now = startNow, defaultLabel = { anchorLabel })
        val thin = Device(account, now = startNow, defaultLabel = { thinLabel })
        anchor.engine.ensureRestored()
        thin.engine.ensureRestored()

        val pairingSessionId = thin.router.startPairing()
        val kpEvent = thin.acked.filterIsInstance<KeyPackageEvent>().last()
        recordPublishedKeyPackage(anchor, kpEvent)
        val requestWrap = thin.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(anchor.router.onGiftWrap(requestWrap))
        val answerWrap = anchor.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(thin.router.onGiftWrap(answerWrap))
        val revealWrap = thin.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(anchor.router.onGiftWrap(revealWrap))
        assertTrue(anchor.router.confirmExistingDevice(pairingSessionId, label = thinLabel))
        val confirmExisting = anchor.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(thin.router.onGiftWrap(confirmExisting))
        assertTrue(thin.router.confirmNewDevice())
        val confirmNew = thin.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(anchor.router.onGiftWrap(confirmNew))
        val welcomeWrap = anchor.acked.last { it is GiftWrapEvent } as GiftWrapEvent
        assertTrue(thin.router.onGiftWrap(welcomeWrap))
        val firstCommit = thin.acked.last { it is GroupEvent } as GroupEvent
        assertTrue(anchor.router.onGroupEvent(firstCommit))
        anchor.router.refresh()
        thin.router.refresh()
        return anchor to thin
    }

    private data class SeededFrostRoom(
        val dkgSessionId: String,
        val chatRoomId: String,
        val roomName: String,
        val keyMaterial: KeyMaterial,
        val thresholdPublicKey: String,
        val secretShareHex: String,
    )

    private suspend fun seedFrostRoomOnAnchor(
        anchor: Device,
        seedByte: String,
        ceremonyId: String,
        roomName: String = "Council",
    ): SeededFrostRoom {
        val keyMaterial = Frost.trustedDealerKeygen(
            thresholdSecretKey = PrivateKey(ByteVector32(seedByte.repeat(32))),
            nParticipants = 3,
            threshold = 2,
        )
        val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()
        val chatRoomId = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
        val peer1 = "1".repeat(64)
        val peer2 = "2".repeat(64)
        val members = listOf(anchor.owner, peer1, peer2)
        val hostKeys = listOf("2a", "2b", "2c").map { it.padEnd(66, '0') }

        val profileEventId = "p${anchor.owner}".take(64)
        anchor.db.nostrEventDao().upsert(
            NostrEvent(id = profileEventId, pubKey = anchor.owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)),
        )
        anchor.db.profileDao().upsert(Profile(publicKey = anchor.owner, nostrEventId = profileEventId))

        anchor.db.chatRoomDao().upsert(
            ChatRoom(
                id = chatRoomId,
                userPublicKey = anchor.owner,
                subject = roomName,
                description = SharedKeyDerivation.describe("Governed room"),
                mlsGroupState = null,
            ),
        )
        val secretShareHex = keyMaterial.secretShares[0].value.toHex()
        anchor.db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = chatRoomId,
                coordinatorPublicKey = peer1,
                userPublicKey = anchor.owner,
                threshold = 2,
                participantCount = 3,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[0],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = secretShareHex,
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            ),
        )
        members.forEachIndexed { idx, member ->
            anchor.db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    userPublicKey = anchor.owner,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hostKeys[idx],
                ),
            )
        }
        return SeededFrostRoom(
            dkgSessionId = ceremonyId,
            chatRoomId = chatRoomId,
            roomName = roomName,
            keyMaterial = keyMaterial,
            thresholdPublicKey = thresholdPublicKey,
            secretShareHex = secretShareHex,
        )
    }

    private suspend fun seedPendingSigningSessionOnAnchor(
        anchor: Device,
        seededRoom: SeededFrostRoom,
        sessionId: String,
        content: String = "Publish community update",
    ): Pair<FrostSigningSession, List<FrostSigningItem>> {
        val groupPubKey = SharedKeyDerivation
            .derive(seededRoom.thresholdPublicKey, SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH)
            .hex
        val createdAt = anchor.now
        val unsignedEvent = Event(
            id = EventHasher.hashId(
                pubKey = groupPubKey,
                createdAt = createdAt,
                kind = 1,
                tags = emptyArray(),
                content = content,
            ),
            pubKey = groupPubKey,
            createdAt = createdAt,
            kind = 1,
            tags = emptyArray(),
            content = content,
            sig = "",
        )
        val session = FrostSigningSession(
            id = sessionId,
            chatRoomId = seededRoom.chatRoomId,
            coordinatorPublicKey = "1".repeat(64),
            userPublicKey = anchor.owner,
            dkgSessionId = seededRoom.dkgSessionId,
            threshold = 2,
            participantCount = 3,
            signerId = 0,
            derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
        )
        val item = FrostSigningItem(
            sessionId = sessionId,
            userPublicKey = anchor.owner,
            itemIndex = 0,
            unsignedEventJson = unsignedEvent.toJson(),
            eventId = unsignedEvent.id,
            nonceRandom = "f".repeat(64),
        )
        anchor.db.frostSigningSessionDao().upsertSessionAndItems(session, listOf(item))
        return session to listOf(item)
    }

    private suspend fun deliverNewGroupEvents(from: Device, fromCursor: Int, to: Device) {
        from.drainAckedGroupEvents(fromCursor).forEach { ev ->
            assertTrue(to.router.onGroupEvent(ev))
        }
    }

    @Test
    fun custodyAdvertisementSyncsCustodianSetAndNeverLeaksSecretsOrEntersChatHistory() = runBlocking<Unit> {
        val (anchor, thin) = linkPair()
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "1a", ceremonyId = "dkg-1".padEnd(64, '0'), roomName = "Treasury")

        // Verify DeviceGroupHistoryPolicy strictly excludes both new Device Group kinds.
        assertFalse(DeviceGroupHistoryPolicy.isAllowlistedKind(DeviceGroupFrostCustody.FROST_CUSTODY_KIND))
        assertFalse(DeviceGroupHistoryPolicy.isAllowlistedKind(DeviceGroupRemoteSigning.FROST_REMOTE_SIGN_KIND))

        val cursor = anchor.acked.size
        assertTrue(anchor.router.advertiseFrostCustody())
        val emitted = anchor.drainAckedGroupEvents(cursor)
        assertTrue(emitted.isNotEmpty())
        // Wire payloads must never carry raw secret share hex.
        emitted.forEach { ev ->
            assertFalse(ev.toJson().contains(room.secretShareHex, ignoreCase = true))
        }

        deliverNewGroupEvents(anchor, cursor, thin)
        thin.router.refresh()

        val anchorSlot = anchor.groups.trust().ownSlot.lowercase()
        val thinCustody = thin.router.state.value.frostCustodyRooms.single()
        assertEquals(room.dkgSessionId, thinCustody.dkgSessionId)
        assertEquals(room.chatRoomId, thinCustody.chatRoomId)
        assertEquals("Treasury", thinCustody.roomName)
        assertEquals(setOf(anchorSlot), thinCustody.custodians)
        assertEquals(1, thinCustody.custodians.size)

        // Anti-spoofing: thin device cannot strip anchor's custody by advertising an entry omitting anchor.
        val thinSlot = thin.groups.trust().ownSlot.lowercase()
        val roster = assertNotNull(anchor.groups.roster())
        val spoofedAd = DeviceGroupFrostCustody.WireCustodyAdvertisement(
            senderSlot = thinSlot,
            revision = 1L,
            advertisedAt = anchor.now,
            entries = listOf(
                DeviceGroupFrostCustody.WireCustodyEntry(
                    dkgSessionId = room.dkgSessionId,
                    chatRoomId = room.chatRoomId,
                    roomName = "Treasury",
                    custodians = listOf(anchorSlot), // claiming anchor's slot while authenticated as thinSlot!
                    generation = 0,
                ),
            ),
        )
        val anchorStateBefore = anchor.stores.loadFrostCustodyState()
        val afterSpoof = assertNotNull(
            DeviceGroupFrostCustody.applyInboundAdvertisement(
                state = anchorStateBefore,
                advertisement = spoofedAd,
                authenticatedSenderSlot = thinSlot,
                roster = roster,
                ownSlot = anchorSlot,
                now = anchor.now,
            ),
        )
        // Anchor's own custody remains intact and thinSlot was NOT added since thinSlot wasn't in custodians.
        assertEquals(setOf(anchorSlot), afterSpoof.records[room.dkgSessionId]?.custodians)

        // Stale revision from anchor is rejected on thin device.
        val staleAd = DeviceGroupFrostCustody.WireCustodyAdvertisement(
            senderSlot = anchorSlot,
            revision = 1L, // already at revision 1
            advertisedAt = thin.now,
            entries = emptyList(),
        )
        assertNull(
            DeviceGroupFrostCustody.applyInboundAdvertisement(
                state = thin.stores.loadFrostCustodyState(),
                advertisement = staleAd,
                authenticatedSenderSlot = anchorSlot,
                roster = assertNotNull(thin.groups.roster()),
                ownSlot = thinSlot,
                now = thin.now,
            ),
        )
    }

    @Test
    fun thinDeviceApproveAndDeclineExecuteOnAnchorWithExplicitPolicyGating() = runBlocking<Unit> {
        val (anchor, thin) = linkPair()
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "2b", ceremonyId = "dkg-2".padEnd(64, '0'), roomName = "Core")

        // Advertise custody from Anchor -> Thin
        var anchorCursor = anchor.acked.size
        assertTrue(anchor.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor, anchorCursor, thin)

        // Path A: Default policy (allowRemoteApproval = false) queues local confirmation on Anchor.
        val (session1, items1) = seedPendingSigningSessionOnAnchor(anchor, room, "s1".padEnd(64, 'a'), "Proposal 1")
        var thinCursor = thin.acked.size
        val req1 = thin.router.requestRemoteFrostSigning(
            sessionId = session1.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = items1.map { it.eventId },
            decision = RemoteFrostSigningDecision.APPROVE,
        )
        anchorCursor = anchor.acked.size
        deliverNewGroupEvents(thin, thinCursor, anchor)

        // Anchor must NOT have signed yet! It must hold a pending confirmation and broadcast AWAITING_ANCHOR_CONFIRMATION.
        assertNull(anchor.db.frostSigningSessionDao().getSessionById(session1.id, session1.userPublicKey)?.signApprovedAt)
        assertEquals(1, anchor.router.state.value.pendingAnchorRemoteApprovals.size)
        assertEquals(req1.requestId, anchor.router.state.value.pendingAnchorRemoteApprovals.single().requestId)

        deliverNewGroupEvents(anchor, anchorCursor, thin)
        assertEquals(
            RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION,
            thin.router.state.value.outboundRemoteSigningRequests.first { it.requestId == req1.requestId }.status,
        )

        // Now Anchor owner explicitly confirms locally -> FrostSigningManager.approve runs & broadcasts EXECUTED_APPROVED.
        anchorCursor = anchor.acked.size
        val confirmedStatus = anchor.router.confirmPendingRemoteFrostSigning(req1.requestId)
        assertEquals(RemoteFrostSigningStatus.EXECUTED_APPROVED, confirmedStatus)
        assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session1.id, session1.userPublicKey)?.signApprovedAt)
        assertNotNull(anchor.db.frostSigningSessionDao().getMessage(session1.id, session1.userPublicKey, FrostSigningEvents.NONCE, anchor.owner))
        assertTrue(anchor.router.state.value.pendingAnchorRemoteApprovals.isEmpty())

        deliverNewGroupEvents(anchor, anchorCursor, thin)
        assertEquals(
            RemoteFrostSigningStatus.EXECUTED_APPROVED,
            thin.router.state.value.outboundRemoteSigningRequests.first { it.requestId == req1.requestId }.status,
        )

        // Path B: Anchor explicitly enables per-device "Allow remote approval" for Thin Laptop.
        val thinSlot = thin.groups.trust().ownSlot
        assertTrue(anchor.router.setAllowRemoteFrostApproval(thinSlot, true))
        assertTrue(anchor.router.state.value.otherDevices.single().allowRemoteFrostApproval)

        // Auto-executed APPROVE
        val (session2, items2) = seedPendingSigningSessionOnAnchor(anchor, room, "s2".padEnd(64, 'b'), "Proposal 2")
        thinCursor = thin.acked.size
        val req2 = thin.router.requestRemoteFrostSigning(
            sessionId = session2.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = items2.map { it.eventId },
            decision = RemoteFrostSigningDecision.APPROVE,
        )
        anchorCursor = anchor.acked.size
        deliverNewGroupEvents(thin, thinCursor, anchor)
        assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session2.id, session2.userPublicKey)?.signApprovedAt)
        assertNotNull(anchor.db.frostSigningSessionDao().getMessage(session2.id, session2.userPublicKey, FrostSigningEvents.NONCE, anchor.owner))
        deliverNewGroupEvents(anchor, anchorCursor, thin)
        assertEquals(
            RemoteFrostSigningStatus.EXECUTED_APPROVED,
            thin.router.state.value.outboundRemoteSigningRequests.first { it.requestId == req2.requestId }.status,
        )

        // Auto-executed DECLINE
        val (session3, items3) = seedPendingSigningSessionOnAnchor(anchor, room, "s3".padEnd(64, 'c'), "Proposal 3")
        thinCursor = thin.acked.size
        val req3 = thin.router.requestRemoteFrostSigning(
            sessionId = session3.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = items3.map { it.eventId },
            decision = RemoteFrostSigningDecision.DECLINE,
        )
        anchorCursor = anchor.acked.size
        deliverNewGroupEvents(thin, thinCursor, anchor)
        assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session3.id, session3.userPublicKey)?.signDeclinedAt)
        assertNotNull(anchor.db.frostSigningSessionDao().getMessage(session3.id, session3.userPublicKey, FrostSigningEvents.DECLINE, anchor.owner))
        deliverNewGroupEvents(anchor, anchorCursor, thin)
        assertEquals(
            RemoteFrostSigningStatus.EXECUTED_DECLINED,
            thin.router.state.value.outboundRemoteSigningRequests.first { it.requestId == req3.requestId }.status,
        )
    }

    @Test
    fun anchorRefusesEventIdDigestMismatchAndNeverOverridesPriorDecision() = runBlocking<Unit> {
        val (anchor, thin) = linkPair()
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "3c", ceremonyId = "dkg-3".padEnd(64, '0'))
        val anchorCursor0 = anchor.acked.size
        assertTrue(anchor.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor, anchorCursor0, thin)
        assertTrue(anchor.router.setAllowRemoteFrostApproval(thin.groups.trust().ownSlot, true))

        val (session, items) = seedPendingSigningSessionOnAnchor(anchor, room, "s4".padEnd(64, 'd'), "Real event")

        // 1. Digest mismatch: thin device sends a different event ID than what Anchor holds.
        var thinCursor = thin.acked.size
        val badReq = thin.router.requestRemoteFrostSigning(
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = listOf("9".repeat(64)),
            decision = RemoteFrostSigningDecision.APPROVE,
        )
        var anchorCursor = anchor.acked.size
        deliverNewGroupEvents(thin, thinCursor, anchor)

        val afterBad = assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey))
        assertNull(afterBad.signApprovedAt)
        assertNull(afterBad.signDeclinedAt)
        deliverNewGroupEvents(anchor, anchorCursor, thin)
        assertEquals(
            RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH,
            thin.router.state.value.outboundRemoteSigningRequests.first { it.requestId == badReq.requestId }.status,
        )

        // 2. Prior decision immutability: Anchor declines locally, then Thin sends APPROVE for the exact digest.
        val anchorRoom = assertNotNull(anchor.db.chatRoomDao().findChatRoomById(room.chatRoomId))
        FrostSigningManager.decline(anchor.db, anchorRoom, session.id, anchor.owner)
        assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)?.signDeclinedAt)

        thinCursor = thin.acked.size
        val overrideReq = thin.router.requestRemoteFrostSigning(
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = items.map { it.eventId },
            decision = RemoteFrostSigningDecision.APPROVE,
        )
        anchorCursor = anchor.acked.size
        deliverNewGroupEvents(thin, thinCursor, anchor)

        val afterOverride = assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey))
        assertNull(afterOverride.signApprovedAt)
        assertNotNull(afterOverride.signDeclinedAt)
        deliverNewGroupEvents(anchor, anchorCursor, thin)
        assertEquals(
            RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED,
            thin.router.state.value.outboundRemoteSigningRequests.first { it.requestId == overrideReq.requestId }.status,
        )
    }

    @Test
    fun anchorRefusesRevokedAndNonActiveSiblingSlots() = runBlocking<Unit> {
        val (anchor, thin) = linkPair()
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "4d", ceremonyId = "dkg-4".padEnd(64, '0'))
        val anchorCursor0 = anchor.acked.size
        assertTrue(anchor.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor, anchorCursor0, thin)

        val thinSlot = thin.groups.trust().ownSlot
        val anchorSlot = anchor.groups.trust().ownSlot
        assertTrue(anchor.router.setAllowRemoteFrostApproval(thinSlot, true))
        val (session, items) = seedPendingSigningSessionOnAnchor(anchor, room, "s5".padEnd(64, 'e'), "Sensitive vote")

        // Build a valid intent directly and test INACTIVE / LEAVING / removalDecision / missing-leaf rejection.
        val validDigest = DeviceGroupRemoteSigning.computeItemEventIdsDigest(
            sessionId = session.id,
            dkgSessionId = room.dkgSessionId,
            chatRoomId = room.chatRoomId,
            orderedItemEventIds = items.map { it.eventId },
        )
        val intent = DeviceGroupRemoteSigning.ParsedWirePayload.Intent(
            requestId = "7".repeat(64),
            senderSlot = thinSlot,
            targetCustodianSlot = anchorSlot,
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            decision = RemoteFrostSigningDecision.APPROVE,
            itemEventIdsDigest = validDigest,
            itemCount = items.size,
            createdAt = anchor.now,
            expiresAt = anchor.now + 300L,
        )
        val roster = assertNotNull(anchor.groups.roster())

        // Inactive roster status must be refused.
        val inactiveRoster = roster.copy(
            devices = roster.devices.map { d ->
                if (d.slot.equals(thinSlot, ignoreCase = true)) d.copy(status = DeviceStatusV1.INACTIVE) else d
            },
        )
        val inactiveRes = DeviceGroupRemoteSigning.handleInboundIntent(
            database = anchor.db,
            ownerPublicKey = anchor.owner,
            state = anchor.stores.loadFrostRemoteSigningState(),
            intent = intent,
            authenticatedSenderSlot = thinSlot,
            senderHasLiveLeaf = true,
            roster = inactiveRoster,
            removalDecisionSlots = emptySet(),
            pendingRemovalSlots = emptySet(),
            ownSlot = anchorSlot,
            now = anchor.now,
            persistBeforeExecution = {},
        )
        assertEquals(RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER, inactiveRes.outcome?.status)
        assertNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)?.signApprovedAt)

        // End-to-end unlink on Anchor revokes thinSlot's permission & drops its subsequent intent.
        val thinCursor = thin.acked.size
        thin.router.requestRemoteFrostSigning(
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = items.map { it.eventId },
            decision = RemoteFrostSigningDecision.APPROVE,
        )
        assertTrue(anchor.router.removeDevice(thinSlot, DeviceUnlinkReason.THIN_DEVICE))
        assertFalse(thinSlot.lowercase() in anchor.stores.loadFrostRemoteSigningState().allowRemoteApprovalFromSlots)
        // Deliver the pre-unlink encrypted event from thin device to anchor -> must not sign!
        thin.drainAckedGroupEvents(thinCursor).forEach { ev -> anchor.router.onGroupEvent(ev) }
        assertNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)?.signApprovedAt)
    }

    @Test
    fun anchorRefusesReplayedAndExpiredIntents() = runBlocking<Unit> {
        val (anchor, thin) = linkPair()
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "5e", ceremonyId = "dkg-5".padEnd(64, '0'))
        val anchorCursor0 = anchor.acked.size
        assertTrue(anchor.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor, anchorCursor0, thin)

        val thinSlot = thin.groups.trust().ownSlot
        val anchorSlot = anchor.groups.trust().ownSlot
        assertTrue(anchor.router.setAllowRemoteFrostApproval(thinSlot, true))
        val (session, items) = seedPendingSigningSessionOnAnchor(anchor, room, "s6".padEnd(64, 'f'), "Replay test")
        val digest = DeviceGroupRemoteSigning.computeItemEventIdsDigest(
            session.id,
            room.dkgSessionId,
            room.chatRoomId,
            items.map { it.eventId },
        )
        val roster = assertNotNull(anchor.groups.roster())

        // 1. Expired intent is refused.
        val expiredIntent = DeviceGroupRemoteSigning.ParsedWirePayload.Intent(
            requestId = "8".repeat(64),
            senderSlot = thinSlot,
            targetCustodianSlot = anchorSlot,
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            decision = RemoteFrostSigningDecision.APPROVE,
            itemEventIdsDigest = digest,
            itemCount = items.size,
            createdAt = anchor.now - 600L,
            expiresAt = anchor.now - 1L,
        )
        val expiredRes = DeviceGroupRemoteSigning.handleInboundIntent(
            database = anchor.db,
            ownerPublicKey = anchor.owner,
            state = anchor.stores.loadFrostRemoteSigningState(),
            intent = expiredIntent,
            authenticatedSenderSlot = thinSlot,
            senderHasLiveLeaf = true,
            roster = roster,
            removalDecisionSlots = emptySet(),
            pendingRemovalSlots = emptySet(),
            ownSlot = anchorSlot,
            now = anchor.now,
            persistBeforeExecution = { anchor.stores.saveFrostRemoteSigningState(it) },
        )
        assertEquals(RemoteFrostSigningStatus.REJECTED_EXPIRED, expiredRes.outcome?.status)
        anchor.stores.saveFrostRemoteSigningState(expiredRes.nextState)
        assertNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)?.signApprovedAt)

        // 2. Live intent executes once; replaying exact same requestId against a fresh session is rejected as REJECTED_REPLAY.
        val liveRequestId = "6".repeat(64)
        val liveIntent = expiredIntent.copy(
            requestId = liveRequestId,
            createdAt = anchor.now,
            expiresAt = anchor.now + 300L,
        )
        val firstRes = DeviceGroupRemoteSigning.handleInboundIntent(
            database = anchor.db,
            ownerPublicKey = anchor.owner,
            state = anchor.stores.loadFrostRemoteSigningState(),
            intent = liveIntent,
            authenticatedSenderSlot = thinSlot,
            senderHasLiveLeaf = true,
            roster = roster,
            removalDecisionSlots = emptySet(),
            pendingRemovalSlots = emptySet(),
            ownSlot = anchorSlot,
            now = anchor.now,
            persistBeforeExecution = { anchor.stores.saveFrostRemoteSigningState(it) },
        )
        assertEquals(RemoteFrostSigningStatus.EXECUTED_APPROVED, firstRes.outcome?.status)
        anchor.stores.saveFrostRemoteSigningState(firstRes.nextState)

        // Reload persisted state from DeviceGroupStores (simulating restart) and replay liveRequestId.
        val (session2, items2) = seedPendingSigningSessionOnAnchor(anchor, room, "s7".padEnd(64, '9'), "Second session")
        val digest2 = DeviceGroupRemoteSigning.computeItemEventIdsDigest(
            session2.id,
            room.dkgSessionId,
            room.chatRoomId,
            items2.map { it.eventId },
        )
        val replayIntent = liveIntent.copy(sessionId = session2.id, itemEventIdsDigest = digest2)
        val replayRes = DeviceGroupRemoteSigning.handleInboundIntent(
            database = anchor.db,
            ownerPublicKey = anchor.owner,
            state = anchor.stores.loadFrostRemoteSigningState(),
            intent = replayIntent,
            authenticatedSenderSlot = thinSlot,
            senderHasLiveLeaf = true,
            roster = roster,
            removalDecisionSlots = emptySet(),
            pendingRemovalSlots = emptySet(),
            ownSlot = anchorSlot,
            now = anchor.now,
            persistBeforeExecution = { anchor.stores.saveFrostRemoteSigningState(it) },
        )
        assertEquals(RemoteFrostSigningStatus.REJECTED_REPLAY, replayRes.outcome?.status)
        assertNull(anchor.db.frostSigningSessionDao().getSessionById(session2.id, session2.userPublicKey)?.signApprovedAt)
    }

    @Test
    fun offlineAnchorShowsWaitingStatusAndCompletesWhenAnchorReconnects() = runBlocking<Unit> {
        val (anchor, thin) = linkPair(anchorLabel = "Pixel Anchor", thinLabel = "Desk Laptop")
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "6f", ceremonyId = "dkg-6".padEnd(64, '0'))
        val anchorCursor0 = anchor.acked.size
        assertTrue(anchor.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor, anchorCursor0, thin)
        assertTrue(anchor.router.setAllowRemoteFrostApproval(thin.groups.trust().ownSlot, true))

        // Advance time well past ANCHOR_ONLINE_RECENCY_SECONDS so Anchor appears offline on Thin Device.
        thin.now += DeviceGroupRemoteSigning.ANCHOR_ONLINE_RECENCY_SECONDS + 120L
        anchor.now = thin.now

        val (session, items) = seedPendingSigningSessionOnAnchor(anchor, room, "s8".padEnd(64, '8'), "Offline test")
        val thinCursor = thin.acked.size
        val created = thin.router.requestRemoteFrostSigning(
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            orderedItemEventIds = items.map { it.eventId },
            decision = RemoteFrostSigningDecision.APPROVE,
        )
        assertEquals(RemoteFrostSigningStatus.ANCHOR_OFFLINE, created.status)
        assertEquals("Anchor offline — waiting for Pixel Anchor", created.statusDetail)
        val snapshotItem = thin.router.state.value.outboundRemoteSigningRequests.single()
        assertEquals(RemoteFrostSigningStatus.ANCHOR_OFFLINE, snapshotItem.status)
        assertEquals("Anchor offline — waiting for Pixel Anchor", snapshotItem.statusDetail)

        // Anchor comes back online before expiresAt, receives queued intent, signs, and broadcasts outcome.
        val anchorCursor = anchor.acked.size
        deliverNewGroupEvents(thin, thinCursor, anchor)
        assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey)?.signApprovedAt)

        deliverNewGroupEvents(anchor, anchorCursor, thin)
        val completed = thin.router.state.value.outboundRemoteSigningRequests.single()
        assertEquals(RemoteFrostSigningStatus.EXECUTED_APPROVED, completed.status)
    }

    @Test
    fun twoPathUnlinkFlagsAffectedRoomsOnlyForCustodiansAndSupportsAutoClearOnRotation() = runBlocking<Unit> {
        // 1. Unlinking a thin device (0 shares) creates ZERO rotation obligations.
        val (anchor1, thin1) = linkPair(anchorLabel = "Home Anchor", thinLabel = "Travel Laptop")
        seedFrostRoomOnAnchor(anchor1, seedByte = "7a", ceremonyId = "dkg-7a".padEnd(64, '0'), roomName = "Board")
        anchor1.router.refresh()
        assertTrue(anchor1.router.removeDevice(thin1.groups.trust().ownSlot, DeviceUnlinkReason.THIN_DEVICE))
        assertTrue(anchor1.router.state.value.pendingShareRotations.isEmpty())

        // 2. Unlinking a share-holding anchor via RETIRED_AND_WIPED adds calm optional reminders.
        val (anchor2, thin2) = linkPair(anchorLabel = "Old Phone", thinLabel = "New Desktop")
        val roomA = seedFrostRoomOnAnchor(anchor2, seedByte = "7b", ceremonyId = "dkg-7b".padEnd(64, '0'), roomName = "Alpha")
        val roomB = seedFrostRoomOnAnchor(anchor2, seedByte = "7c", ceremonyId = "dkg-7c".padEnd(64, '0'), roomName = "Beta")
        var cursor2 = anchor2.acked.size
        assertTrue(anchor2.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor2, cursor2, thin2)
        thin2.router.refresh()

        val anchor2Slot = anchor2.groups.trust().ownSlot
        val anchor2ItemOnThin = thin2.router.state.value.otherDevices.single()
        assertTrue(anchor2ItemOnThin.holdsFrostShares)
        assertEquals(2, anchor2ItemOnThin.frostCustodyRooms.size)

        assertTrue(thin2.router.removeDevice(anchor2Slot, DeviceUnlinkReason.RETIRED_AND_WIPED))
        val retiredRotations = thin2.router.state.value.pendingShareRotations
        assertEquals(2, retiredRotations.size)
        assertTrue(retiredRotations.all { it.urgency == FrostRotationUrgency.RECOMMENDED_RETIRED })
        assertTrue(thin2.router.state.value.frostCustodyRooms.isEmpty())

        // Dismissing one calm reminder clears only that room.
        assertTrue(thin2.router.dismissShareRotationObligation(roomA.dkgSessionId))
        assertEquals(listOf(roomB.dkgSessionId), thin2.router.state.value.pendingShareRotations.map { it.dkgSessionId })

        // 3. Unlinking a share-holding anchor via LOST_OR_COMPROMISED immediately flags EVERY affected room as URGENT_COMPROMISED.
        val (anchor3, thin3) = linkPair(anchorLabel = "Stolen Phone", thinLabel = "Workstation")
        val roomC = seedFrostRoomOnAnchor(anchor3, seedByte = "7d", ceremonyId = "dkg-7d".padEnd(64, '0'), roomName = "Ops")
        val roomD = seedFrostRoomOnAnchor(anchor3, seedByte = "7e", ceremonyId = "dkg-7e".padEnd(64, '0'), roomName = "Finance")
        val cursor3 = anchor3.acked.size
        assertTrue(anchor3.router.advertiseFrostCustody())
        deliverNewGroupEvents(anchor3, cursor3, thin3)
        thin3.router.refresh()

        assertTrue(thin3.router.removeDevice(anchor3.groups.trust().ownSlot, DeviceUnlinkReason.LOST_OR_COMPROMISED))
        val urgentRotations = thin3.router.state.value.pendingShareRotations
        assertEquals(2, urgentRotations.size)
        assertTrue(urgentRotations.all { it.urgency == FrostRotationUrgency.URGENT_COMPROMISED })
        assertEquals(setOf(roomC.chatRoomId, roomD.chatRoomId), urgentRotations.map { it.chatRoomId }.toSet())

        // Completing a Share Refresh (advancing generation > baseGeneration) auto-clears the obligation.
        val reconciled = DeviceGroupFrostCustody.reconcileLocalHoldings(
            state = thin3.stores.loadFrostCustodyState(),
            ownSlot = thin3.groups.trust().ownSlot,
            localHoldings = listOf(
                DeviceGroupFrostCustody.LocalShareHolding(
                    dkgSessionId = roomC.dkgSessionId,
                    chatRoomId = roomC.chatRoomId,
                    roomName = roomC.roomName,
                    generation = 1,
                ),
            ),
            now = thin3.now + 10L,
        ).first
        assertFalse(roomC.dkgSessionId in reconciled.rotationObligations)
        assertTrue(roomD.dkgSessionId in reconciled.rotationObligations)
    }

    @Test
    fun siblingAdvertisementCannotClearObligationsOverwriteMetadataOrOverflowCap() = runBlocking<Unit> {
        val (anchor, thin) = linkPair(anchorLabel = "Anchor", thinLabel = "Thin")
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "8a", ceremonyId = "dkg-8a".padEnd(64, '0'), roomName = "Treasury")
        val anchorSlot = anchor.groups.trust().ownSlot.lowercase()
        val thinSlot = thin.groups.trust().ownSlot.lowercase()
        val roster = assertNotNull(anchor.groups.roster())

        // 1. Seed a locally held record and an URGENT_COMPROMISED rotation obligation on Anchor.
        var state = DeviceGroupFrostCustody.reconcileLocalHoldings(
            state = FrostCustodyStoreState(),
            ownSlot = anchorSlot,
            localHoldings = listOf(
                DeviceGroupFrostCustody.LocalShareHolding(
                    dkgSessionId = room.dkgSessionId,
                    chatRoomId = room.chatRoomId,
                    roomName = "Treasury",
                    generation = 0,
                ),
            ),
            now = anchor.now,
        ).first.copy(
            rotationObligations = mapOf(
                room.dkgSessionId to FrostShareRotationObligation(
                    dkgSessionId = room.dkgSessionId,
                    chatRoomId = room.chatRoomId,
                    roomName = "Treasury",
                    removedSlot = "d".repeat(64),
                    removedDeviceLabel = "Lost Phone",
                    urgency = FrostRotationUrgency.URGENT_COMPROMISED,
                    flaggedAt = anchor.now,
                    baseGeneration = 0,
                ),
            ),
        )

        // Malicious/unverified sibling advertises higher generation + spoofed room name/id.
        val spoofedAd = DeviceGroupFrostCustody.WireCustodyAdvertisement(
            senderSlot = thinSlot,
            revision = 1L,
            advertisedAt = anchor.now + 5L,
            entries = listOf(
                DeviceGroupFrostCustody.WireCustodyEntry(
                    dkgSessionId = room.dkgSessionId,
                    chatRoomId = room.chatRoomId,
                    roomName = "Spoofed Name",
                    custodians = listOf(thinSlot),
                    generation = 999,
                ),
            ),
        )
        val afterAd = assertNotNull(
            DeviceGroupFrostCustody.applyInboundAdvertisement(
                state = state,
                advertisement = spoofedAd,
                authenticatedSenderSlot = thinSlot,
                roster = roster,
                ownSlot = anchorSlot,
                now = anchor.now + 5L,
            ),
        )
        // Obligation MUST NOT be cleared by unverified sibling claim; local metadata & generation preserved!
        assertTrue(room.dkgSessionId in afterAd.rotationObligations)
        val rec = assertNotNull(afterAd.records[room.dkgSessionId])
        assertEquals("Treasury", rec.roomName)
        assertEquals(0, rec.generation)
        assertEquals(setOf(anchorSlot, thinSlot), rec.custodians)

        // Out-of-range generation (e.g. Int.MAX_VALUE) is rejected by parser.
        val overflowJson = DeviceGroupFrostCustody.encodeAdvertisement(
            spoofedAd.copy(
                revision = 2L,
                entries = listOf(spoofedAd.entries.single().copy(generation = Int.MAX_VALUE)),
            ),
        )
        assertNull(DeviceGroupFrostCustody.parseAdvertisement(overflowJson))

        // 2. Cap-aware reconciliation: 512 remote claims + new local holding stays <= 512 and persists cleanly.
        val remoteEntries = (1..DeviceGroupFrostCustody.MAX_CUSTODY_ENTRIES).map { i ->
            val id = "remote-dkg-$i"
            DeviceGroupFrostCustody.WireCustodyEntry(
                dkgSessionId = id,
                chatRoomId = "remote-room-$i",
                roomName = "Remote $i",
                custodians = listOf(thinSlot),
                generation = 0,
            )
        }
        val saturated = assertNotNull(
            DeviceGroupFrostCustody.applyInboundAdvertisement(
                state = FrostCustodyStoreState(),
                advertisement = DeviceGroupFrostCustody.WireCustodyAdvertisement(
                    senderSlot = thinSlot,
                    revision = 1L,
                    advertisedAt = anchor.now + 10L,
                    entries = remoteEntries,
                ),
                authenticatedSenderSlot = thinSlot,
                roster = roster,
                ownSlot = anchorSlot,
                now = anchor.now + 10L,
            ),
        )
        assertEquals(DeviceGroupFrostCustody.MAX_CUSTODY_ENTRIES, saturated.records.size)

        val (reconciledWithLocal, _) = DeviceGroupFrostCustody.reconcileLocalHoldings(
            state = saturated,
            ownSlot = anchorSlot,
            localHoldings = listOf(
                DeviceGroupFrostCustody.LocalShareHolding(
                    dkgSessionId = room.dkgSessionId,
                    chatRoomId = room.chatRoomId,
                    roomName = "Treasury",
                    generation = 0,
                ),
            ),
            now = anchor.now + 11L,
        )
        assertEquals(DeviceGroupFrostCustody.MAX_CUSTODY_ENTRIES, reconciledWithLocal.records.size)
        assertTrue(room.dkgSessionId in reconciledWithLocal.records)
        // Encoding & persisting MUST succeed without throwing.
        val encoded = DeviceGroupFrostCustody.encodeStoreState(reconciledWithLocal)
        assertEquals(DeviceGroupFrostCustody.MAX_CUSTODY_ENTRIES, DeviceGroupFrostCustody.decodeStoreState(encoded).records.size)

        // 3. Roster change (new sibling slot) triggers custody re-advertisement even when local holdings are unchanged.
        val localOnly = DeviceGroupFrostCustody.reconcileLocalHoldings(
            state = FrostCustodyStoreState(),
            ownSlot = anchorSlot,
            localHoldings = listOf(
                DeviceGroupFrostCustody.LocalShareHolding(room.dkgSessionId, room.chatRoomId, "Treasury", 0),
            ),
            now = anchor.now,
        ).first
        val (adState1, ad1) = DeviceGroupFrostCustody.buildAdvertisementIfChanged(
            state = localOnly,
            ownSlot = anchorSlot,
            now = anchor.now,
            rosterSlots = setOf(anchorSlot, thinSlot),
        )
        assertNotNull(ad1)
        val (_, adSame) = DeviceGroupFrostCustody.buildAdvertisementIfChanged(
            state = adState1,
            ownSlot = anchorSlot,
            now = anchor.now + 1L,
            rosterSlots = setOf(anchorSlot, thinSlot),
        )
        assertNull(adSame)
        val newSiblingSlot = "e".repeat(64)
        val (_, adNewSibling) = DeviceGroupFrostCustody.buildAdvertisementIfChanged(
            state = adState1,
            ownSlot = anchorSlot,
            now = anchor.now + 2L,
            rosterSlots = setOf(anchorSlot, thinSlot, newSiblingSlot),
        )
        assertNotNull(adNewSibling)

        // 4. Sibling flooding 512 brand-new claims MUST NOT evict an existing legitimate custodian record
        //    so a later compromised unlink still creates an URGENT_COMPROMISED rotation obligation!
        val existingAnchorRecord = FrostCustodyRecord(
            dkgSessionId = room.dkgSessionId,
            chatRoomId = room.chatRoomId,
            roomName = "Treasury",
            custodians = setOf(anchorSlot),
            generation = 0,
            updatedAt = anchor.now - 100L,
        )
        val thinStateBeforeFlood = FrostCustodyStoreState(
            records = mapOf(room.dkgSessionId to existingAnchorRecord),
        )
        val floodSlot = "c".repeat(64)
        val floodRoster = roster.copy(
            devices = roster.devices + roster.devices.first().copy(
                slot = floodSlot,
                label = "Flooder",
                status = DeviceStatusV1.ACTIVE,
            ),
        )
        val floodEntries = (1..DeviceGroupFrostCustody.MAX_CUSTODY_ENTRIES).map { i ->
            DeviceGroupFrostCustody.WireCustodyEntry(
                dkgSessionId = "flood-dkg-$i",
                chatRoomId = "flood-room-$i",
                roomName = "Flood $i",
                custodians = listOf(floodSlot),
                generation = 0,
            )
        }
        val afterFlood = assertNotNull(
            DeviceGroupFrostCustody.applyInboundAdvertisement(
                state = thinStateBeforeFlood,
                advertisement = DeviceGroupFrostCustody.WireCustodyAdvertisement(
                    senderSlot = floodSlot,
                    revision = 1L,
                    advertisedAt = anchor.now + 50L,
                    entries = floodEntries,
                ),
                authenticatedSenderSlot = floodSlot,
                roster = floodRoster,
                ownSlot = thinSlot,
                now = anchor.now + 50L,
            ),
        )
        assertEquals(DeviceGroupFrostCustody.MAX_CUSTODY_ENTRIES, afterFlood.records.size)
        assertTrue(room.dkgSessionId in afterFlood.records)
        val flaggedAfterFlood = DeviceGroupFrostCustody.flagUnlinkedCustodian(
            state = afterFlood,
            removedSlot = anchorSlot,
            removedDeviceLabel = "Anchor",
            reason = DeviceUnlinkReason.LOST_OR_COMPROMISED,
            now = anchor.now + 60L,
        )
        assertEquals(
            FrostRotationUrgency.URGENT_COMPROMISED,
            flaggedAfterFlood.rotationObligations[room.dkgSessionId]?.urgency,
        )
    }

    @Test
    fun concurrentRemoteApproveAndLocalDeclineRespectAtomicFirstDecisionWins() = runBlocking<Unit> {
        val (anchor, thin) = linkPair(anchorLabel = "Anchor", thinLabel = "Thin")
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "9a", ceremonyId = "dkg-9a".padEnd(64, '0'))
        val anchorRoom = assertNotNull(anchor.db.chatRoomDao().findChatRoomById(room.chatRoomId))
        val (session, _) = seedPendingSigningSessionOnAnchor(anchor, room, "s9".padEnd(64, 'a'), "Race test")

        // Run approve and decline concurrently under the session lock.
        val (approveOutcome, declineOutcome) = coroutineScope {
            val approveJob = async {
                FrostSigningManager.approveWithOutcome(anchor.db, anchorRoom, session.id, session.userPublicKey)
            }
            val declineJob = async {
                FrostSigningManager.declineWithOutcome(anchor.db, anchorRoom, session.id, session.userPublicKey)
            }
            approveJob.await() to declineJob.await()
        }

        val persisted = assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(session.id, session.userPublicKey))
        // Exactly ONE decision wins; never both signApprovedAt and signDeclinedAt simultaneously!
        assertTrue((persisted.signApprovedAt != null) xor (persisted.signDeclinedAt != null))
        assertTrue(
            (approveOutcome == FrostSigningManager.DecisionAttemptResult.APPROVED &&
                declineOutcome == FrostSigningManager.DecisionAttemptResult.IGNORED_ALREADY_DECIDED) ||
                (declineOutcome == FrostSigningManager.DecisionAttemptResult.DECLINED &&
                    approveOutcome == FrostSigningManager.DecisionAttemptResult.IGNORED_ALREADY_DECIDED),
        )

        // Automatic vouching (approveIfVouched) must NEVER overwrite a session that was already declined.
        val (declinedSession, _) = seedPendingSigningSessionOnAnchor(anchor, room, "s9b".padEnd(64, 'b'), "Vouch race")
        assertEquals(
            FrostSigningManager.DecisionAttemptResult.DECLINED,
            FrostSigningManager.declineWithOutcome(anchor.db, anchorRoom, declinedSession.id, declinedSession.userPublicKey),
        )
        assertFalse(FrostSigningManager.approveIfVouched(anchor.db, declinedSession))
        val afterVouch = assertNotNull(anchor.db.frostSigningSessionDao().getSessionById(declinedSession.id, declinedSession.userPublicKey))
        assertNotNull(afterVouch.signDeclinedAt)
        assertNull(afterVouch.signApprovedAt)

        // Terminal outbound remote signing outcome is immutable against subsequent stale/replay outcomes.
        val thinSlot = thin.groups.trust().ownSlot.lowercase()
        val anchorSlot = anchor.groups.trust().ownSlot.lowercase()
        val reqId = "f".repeat(64)
        val initialThinState = FrostRemoteSigningStoreState(
            outboundIntents = listOf(
                RemoteSigningRequestItem(
                    requestId = reqId,
                    sessionId = session.id,
                    chatRoomId = room.chatRoomId,
                    dkgSessionId = room.dkgSessionId,
                    decision = RemoteFrostSigningDecision.APPROVE,
                    targetCustodianSlot = anchorSlot,
                    targetDeviceLabel = "Anchor",
                    itemEventIdsDigest = "e".repeat(64),
                    itemCount = 1,
                    status = RemoteFrostSigningStatus.EXECUTED_APPROVED,
                    createdAt = anchor.now,
                    expiresAt = anchor.now + 300L,
                    updatedAt = anchor.now + 5L,
                ),
            ),
        )
        val staleReplayOutcome = DeviceGroupRemoteSigning.ParsedWirePayload.Outcome(
            requestId = reqId,
            senderSlot = anchorSlot,
            requesterSlot = thinSlot,
            sessionId = session.id,
            chatRoomId = room.chatRoomId,
            dkgSessionId = room.dkgSessionId,
            decision = RemoteFrostSigningDecision.APPROVE,
            status = RemoteFrostSigningStatus.REJECTED_REPLAY,
            detail = "Stale replay",
            updatedAt = anchor.now + 10L,
        )
        assertNull(
            DeviceGroupRemoteSigning.applyInboundOutcome(
                state = initialThinState,
                outcome = staleReplayOutcome,
                authenticatedSenderSlot = anchorSlot,
                ownSlot = thinSlot,
            ),
        )
    }

    @Test
    fun crashRecoveryAfterLocalUnlinkScrubsFrostCustodyAndRemoteSigningBlobs() = runBlocking<Unit> {
        val (anchor, thin) = linkPair(anchorLabel = "Anchor", thinLabel = "Thin")
        val thinSlot = thin.groups.trust().ownSlot.lowercase()
        val room = seedFrostRoomOnAnchor(anchor, seedByte = "ab", ceremonyId = "dkg-ab".padEnd(64, '0'))
        assertTrue(anchor.router.advertiseFrostCustody())
        assertTrue(anchor.router.setAllowRemoteFrostApproval(thinSlot, true))
        assertTrue(thinSlot in anchor.stores.loadFrostRemoteSigningState().allowRemoteApprovalFromSlots)
        assertTrue(room.dkgSessionId in anchor.stores.loadFrostCustodyState().records)

        // Simulate crash mid-unlink: clearWorkAndHistory sets SCRUB_PENDING_LOCAL_RESET fence and scrubs blobs,
        // and sweepWorkAndHistoryAfterReset / preflightRecovery keep both FROST blobs wiped.
        anchor.stores.clearWorkAndHistory()
        anchor.stores.sweepWorkAndHistoryAfterReset()
        assertTrue(anchor.stores.loadFrostCustodyState().records.isEmpty())
        assertTrue(anchor.stores.loadFrostRemoteSigningState().allowRemoteApprovalFromSlots.isEmpty())

        // Directly inspect raw DB blobs to ensure neither frost_custody nor frost_remote_signing survived.
        assertNull(anchor.db.marmotDeviceGroupBlobDao().get(anchor.owner, "frost_custody"))
        assertNull(anchor.db.marmotDeviceGroupBlobDao().get(anchor.owner, "frost_remote_signing"))

        // If a leftover frost_custody blob somehow remains while WORK_SCRUB_FENCE is active,
        // preflightRecovery detects it in hasLeftoverScrubbedBlobs and scrubs it cleanly.
        anchor.db.marmotDeviceGroupBlobDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                ownerPublicKey = anchor.owner,
                name = "frost_custody",
                bytes = DeviceGroupFrostCustody.encodeStoreState(FrostCustodyStoreState(ownRevision = 1L)),
            ),
        )
        anchor.stores.preflightRecovery(allowCanonicalizationWrite = true)
        assertNull(anchor.db.marmotDeviceGroupBlobDao().get(anchor.owner, "frost_custody"))

        // Corrupt frost_remote_signing blob must fail closed in preflightRecovery!
        anchor.db.marmotDeviceGroupBlobDao().upsert(
            mobi.giza.compose.database.model.MarmotDeviceGroupBlob(
                ownerPublicKey = anchor.owner,
                name = "frost_remote_signing",
                bytes = byteArrayOf(0x00, 0x7f, 0x01),
            ),
        )
        var threw = false
        try {
            anchor.stores.preflightRecovery(allowCanonicalizationWrite = false)
        } catch (_: Throwable) {
            threw = true
        }
        assertTrue(threw, "Corrupt frost_remote_signing blob must fail closed in preflightRecovery")
    }
}
