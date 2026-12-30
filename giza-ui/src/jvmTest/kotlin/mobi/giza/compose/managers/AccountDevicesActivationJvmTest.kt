package mobi.giza.compose.managers

import androidx.lifecycle.ViewModelStore
import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.components.ComponentData
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.io.encoding.Base64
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.exceptions.MarmotKeyPackageProfileException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.model.ChatRoomDetailViewModel
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.ui.view.state.MultiDeviceRoomStatus

@OptIn(ExperimentalCoroutinesApi::class)
class AccountDevicesActivationJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
    private val chatRepository = DatabaseChatRepository(db, scope)
    private val nostrRepository = DatabaseNostrRepository(db, scope)

    @AfterTest
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    private val userKeyPair = KeyPair()
    private val userHex = userKeyPair.pubKey.toHexKey()
    private val peer = MarmotStandIn()

    private suspend fun seedProfile(publicKey: HexKey, name: String) {
        val eventId = publicKey.take(32).padEnd(64, 'f')
        db.nostrEventDao().upsert(
            NostrEvent(id = eventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
        )
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = name, nostrEventId = eventId))
    }

    private suspend fun keyPackageRow(
        owner: MarmotStandIn,
        supportedComponents: List<Int> = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        idSuffix: String = "kp",
    ): MarmotKeyPackage {
        owner.bundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = owner.signer,
            supportedComponents = supportedComponents,
        )
        return MarmotKeyPackage(
            id = "${owner.hex}-$idSuffix",
            publicKey = owner.hex,
            tlsEncodedMarmotKeyPackage = owner.bundle.keyPackage.toTlsBytes(),
            profile = MarmotProfile.CURRENT.wireName,
        )
    }

    private suspend fun okLatestCommit(routingId: HexKey): GroupEvent {
        val event = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 50)
            .filter { it.kind == GroupEvent.KIND }
            .filter { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
            .first { db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(it.id)?.status == "pending" }
        val request = db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(event.id)!!
        nostrRepository.broadcastProcessed(request, "published")
        return event.toGroupEvent(userHex)!!
    }

    private suspend fun createCurrentRoomWithPeer(
        roomId: HexKey = KeyPair().pubKey.toHexKey(),
        supportedComponents: List<Int> = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        governed: Boolean = false,
        roomSignerKeyPair: KeyPair = KeyPair(),
    ): Triple<HexKey, HexKey, MarmotKeyPackage> {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "Dana")
        val description = if (governed) {
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            )
        } else {
            null
        }
        val created = MarmotGroupFactory.create(
            creator = userKeyPair,
            roomId = roomId,
            name = "Activation Test",
            description = description,
            adminPublicKeys = listOf(userHex),
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        )
        val routingId = created.routingId
        assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = roomId,
                activeUserPublicKey = userHex,
                relayHint = null,
                defaultSubject = "Activation Test",
                description = description,
                mlsGroupState = created.group.saveState().encodeTls().toHex(),
            )
        )
        chatRepository.recordMarmotRouting(chatRoomId = roomId, routingId = routingId)
        databaseUpsertParticipants(roomId)
        chatRepository.reconcileAdmins(roomId)

        val kpRow = keyPackageRow(peer, supportedComponents = supportedComponents)
        assertNotNull(db.marmotEngine.groupFor(routingId))
        // Use MarmotGroupManager directly to control whether 0x800d starts active (for upgrade tests)
        val staged = db.marmotEngine.groupManager.stageFoundingAdd(
            nostrGroupId = routingId,
            keyPackagesBytes = listOf(kpRow.tlsEncodedMarmotKeyPackage),
            requireAccountDevices = false,
        )
        db.marmotEngine.groupManager.installState(routingId, staged.pendingState)
        val welcomeBytes = assertNotNull(staged.result.welcomeBytes)
        peer.manager.processWelcome(welcomeBytes, peer.bundle)
        peer.inbound.trackGroup(routingId)
        db.chatRoomDao().findChatRoomById(roomId)!! // ensure persisted
        return Triple(roomId, routingId, kpRow)
    }

    private suspend fun databaseUpsertParticipants(roomId: HexKey) {
        db.participantDao().upsert(
            listOf(
                Participant(
                    participantPublicKey = userHex,
                    chatRoomId = roomId,
                    relayHint = Relays.DefaultDMRelayList.first().url,
                    joinedEpoch = 0L,
                ),
                Participant(
                    participantPublicKey = peer.hex,
                    chatRoomId = roomId,
                    relayHint = Relays.DefaultDMRelayList.first().url,
                    joinedEpoch = 1L,
                ),
            )
        )
    }

    private suspend fun seedThresholdRoomKey(roomId: HexKey): KeyPair {
        val rootPrivateKey = fr.acinq.bitcoin.PrivateKey(fr.acinq.bitcoin.ByteVector32("ab".repeat(32)))
        val material = fr.acinq.bitcoin.crypto.frost.Frost.trustedDealerKeygen(rootPrivateKey, 2, 2)
        val thresholdPubHex = material.thresholdPublicKey.value.toHex()
        val derived = SharedKeyDerivation.derive(thresholdPubHex)
        assertEquals(roomId, derived.hex)

        var derivedPrivateKey = rootPrivateKey
        for (scalar in derived.tweaks) {
            if (!derivedPrivateKey.publicKey().isEven()) derivedPrivateKey = -derivedPrivateKey
            derivedPrivateKey += fr.acinq.bitcoin.PrivateKey(scalar)
        }
        if (!derivedPrivateKey.publicKey().isEven()) derivedPrivateKey = -derivedPrivateKey
        val roomKeyPair = KeyPair(privKey = derivedPrivateKey.value.toByteArray())
        assertEquals(roomId, roomKeyPair.pubKey.toHexKey())

        val holders = listOf(userHex, peer.hex)
        val hosts = holders.map { holder ->
            if (holder == userHex) ChillDkgRitualManager.deriveHostPublicKey(userKeyPair.privKey!!).value.toHex()
            else "02" + KeyPair().pubKey.toHexKey()
        }
        val ids = hosts.map { host -> hosts.sorted().indexOf(host) }
        val ceremonyId = "ceremony-${roomId.take(16)}"
        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = roomId,
                coordinatorPublicKey = holders.first(),
                userPublicKey = userHex,
                threshold = 2,
                participantCount = 2,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hosts[0],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPubHex,
                secretShare = material.secretShares[ids[0]].value.toHex(),
                publicShares = material.publicShares.joinToString(",") { it.value.toHex() },
            )
        )
        holders.forEachIndexed { index, holder ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    userPublicKey = userHex,
                    participantPublicKey = holder,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = hosts[index],
                )
            )
        }
        db.groupKeyStateDao().upsert(
            GroupKeyState(
                chatRoomId = roomId,
                dkgSessionId = ceremonyId,
                thresholdPublicKey = thresholdPubHex,
                derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
                announcedBy = roomId,
                announcedAt = Instant.fromEpochSeconds(1_700_000_000),
            )
        )
        return roomKeyPair
    }

    @Test
    fun `new 1 to 1 current-profile DM requires 0x800d at epoch 1 when both advertise it`() = runBlocking {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "Dana")
        val kpRow = keyPackageRow(peer, CurrentProfileGroupFactory.SUPPORTED_COMPONENTS)

        val roomId = db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "DM",
            creator = userKeyPair,
            peerPublicKey = peer.hex,
            peerKeyPackage = kpRow,
        )
        val routingId = db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        val appGroup = assertNotNull(db.marmotEngine.groupFor(routingId))
        assertEquals(1L, appGroup.epoch)
        assertTrue(AccountDevicesV1.isRequired(appGroup.extensions))

        val welcomeBytes = Base64.decode(db.giftWrapPayloadDao().getAllGiftWrapUnsigned().single().content)
        val (joinedGroup, _) = peer.manager.processWelcome(welcomeBytes, peer.bundle)
        assertTrue(AccountDevicesV1.isRequired(joinedGroup.extensions))
    }

    @Test
    fun `founding with data-bearing 0x800d key package fails closed instead of omitting 0x800d`(): Unit = runBlocking {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "Dana")
        val bundleWithData = CurrentProfileGroupFactory.createKeyPackage(
            signer = peer.signer,
            lastResort = true,
            ciphersuite = MlsCiphersuite.DEFAULT,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
        ) {
            listOf(ComponentData(AccountDevicesV1.COMPONENT_ID, byteArrayOf(1)))
        }
        val kpWithDataRow = MarmotKeyPackage(
            id = "${peer.hex}-kp-data",
            publicKey = peer.hex,
            tlsEncodedMarmotKeyPackage = bundleWithData.keyPackage.toTlsBytes(),
            profile = MarmotProfile.CURRENT.wireName,
        )
        val emptyCurrentGroup = MarmotGroupFactory.create(
            creator = userKeyPair,
            roomId = KeyPair().pubKey.toHexKey(),
            name = "Probe",
            description = null,
            adminPublicKeys = listOf(userHex),
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        ).group
        assertTrue(MarmotGroupFactory.foundingRequiresAccountDevices(emptyCurrentGroup, listOf(bundleWithData.keyPackage)))

        assertFailsWith<IllegalStateException> {
            db.marmotOutboundDao().createMlsDirectMessageChatRoom(
                name = "Bad Founding DM",
                creator = userKeyPair,
                peerPublicKey = peer.hex,
                peerKeyPackage = kpWithDataRow,
            )
        }
        assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(userHex).isEmpty())
    }

    @Test
    fun `founding addMembersToChatRoom exceeding MAX_LEAVES_PER_ACCOUNT fails closed`(): Unit = runBlocking {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "Dana")
        val roomId = KeyPair().pubKey.toHexKey()
        val created = MarmotGroupFactory.create(
            creator = userKeyPair,
            roomId = roomId,
            name = "TooManyDevices",
            description = null,
            adminPublicKeys = listOf(userHex),
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        )
        assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = roomId,
                activeUserPublicKey = userHex,
                relayHint = null,
                defaultSubject = "TooManyDevices",
                description = null,
                mlsGroupState = created.group.saveState().encodeTls().toHex(),
            )
        )
        chatRepository.recordMarmotRouting(chatRoomId = roomId, routingId = created.routingId)

        val tooManyCount = AccountDevicesV1.MAX_LEAVES_PER_ACCOUNT + 1
        val peers = (1..tooManyCount).map { idx ->
            peer.hex to keyPackageRow(peer, CurrentProfileGroupFactory.SUPPORTED_COMPONENTS, "kp-$idx")
        }
        val decoded = peers.map {
            com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils.decodeKeyPackage(it.second.tlsEncodedMarmotKeyPackage)
        }
        assertTrue(MarmotGroupFactory.foundingRequiresAccountDevices(created.group, decoded))

        assertFailsWith<IllegalStateException> {
            chatRepository.addMembers(db.chatRoomDao().findChatRoomById(roomId)!!, peers)
        }
        val appGroup = assertNotNull(db.marmotEngine.groupFor(created.routingId))
        assertEquals(0L, appGroup.epoch)
        assertFalse(AccountDevicesV1.isRequired(appGroup.extensions))
    }

    @Test
    fun `new 1 to 1 current-profile DM omits 0x800d when peer does not advertise it`() = runBlocking {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "LegacyCapPeer")
        val oldComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1
        val kpRow = keyPackageRow(peer, supportedComponents = oldComponents)

        val roomId = db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "DM old cap",
            creator = userKeyPair,
            peerPublicKey = peer.hex,
            peerKeyPackage = kpRow,
        )
        val routingId = db.chatRoomDao().findChatRoomById(roomId)!!.routingId
        val appGroup = assertNotNull(db.marmotEngine.groupFor(routingId))
        assertEquals(1L, appGroup.epoch)
        assertFalse(AccountDevicesV1.isRequired(appGroup.extensions))
    }

    @Test
    fun `founding addMembersToChatRoom requires 0x800d at epoch 1 when all founding key packages advertise it`() = runBlocking {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "Dana")
        val peer2 = MarmotStandIn()
        seedProfile(peer2.hex, "Erin")
        val roomId = KeyPair().pubKey.toHexKey()
        val created = MarmotGroupFactory.create(
            creator = userKeyPair,
            roomId = roomId,
            name = "Founders",
            description = null,
            adminPublicKeys = listOf(userHex),
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        )
        assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = roomId,
                activeUserPublicKey = userHex,
                relayHint = null,
                defaultSubject = "Founders",
                description = null,
                mlsGroupState = created.group.saveState().encodeTls().toHex(),
            )
        )
        chatRepository.recordMarmotRouting(chatRoomId = roomId, routingId = created.routingId)
        val kp1 = keyPackageRow(peer, CurrentProfileGroupFactory.SUPPORTED_COMPONENTS, "kp1")
        val kp2 = keyPackageRow(peer2, CurrentProfileGroupFactory.SUPPORTED_COMPONENTS, "kp2")

        val notAdded = chatRepository.addMembers(
            db.chatRoomDao().findChatRoomById(roomId)!!,
            listOf(peer.hex to kp1, peer2.hex to kp2),
        )
        assertTrue(notAdded.isEmpty())

        val appGroup = assertNotNull(db.marmotEngine.groupFor(created.routingId))
        assertEquals(1L, appGroup.epoch)
        assertTrue(AccountDevicesV1.isRequired(appGroup.extensions))
    }

    @Test
    fun `inviting a key package missing 0x800d into a 0x800d-required room is rejected`(): Unit = runBlocking {
        seedProfile(userHex, "Us")
        seedProfile(peer.hex, "Dana")
        val peer2 = MarmotStandIn()
        seedProfile(peer2.hex, "Erin")
        val kp1 = keyPackageRow(peer, CurrentProfileGroupFactory.SUPPORTED_COMPONENTS, "kp1")
        val roomId = db.marmotOutboundDao().createMlsDirectMessageChatRoom(
            name = "Strict Room",
            creator = userKeyPair,
            peerPublicKey = peer.hex,
            peerKeyPackage = kp1,
        )
        val room = db.chatRoomDao().findChatRoomById(roomId)!!
        val oldPeerKp = keyPackageRow(
            peer2,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1,
            idSuffix = "kp-old",
        )

        assertFailsWith<MarmotKeyPackageProfileException> {
            chatRepository.inviteMember(room, peer2.hex, oldPeerKp)
        }
    }

    @Test
    fun `activateAccountDevices activates ungoverned room and both devices converge to 0x800d required`() = runBlocking {
        val (roomId, routingId, _) = createCurrentRoomWithPeer()
        val room = db.chatRoomDao().findChatRoomById(roomId)!!
        assertFalse(AccountDevicesV1.isRequired(db.marmotEngine.groupFor(routingId)!!.extensions))

        val outcome = chatRepository.activateAccountDevices(room)
        assertEquals(AccountDevicesActivationResult.ACTIVATED, outcome)
        assertFalse(
            AccountDevicesV1.isRequired(db.marmotEngine.groupFor(routingId)!!.extensions),
            "must wait for relay OK before installing commit",
        )

        val commitEvent = okLatestCommit(routingId)
        assertTrue(AccountDevicesV1.isRequired(db.marmotEngine.groupFor(routingId)!!.extensions))

        assertIs<GroupEventResult.CommitProcessed>(peer.inbound.processGroupEvent(commitEvent))
        assertTrue(AccountDevicesV1.isRequired(peer.manager.getGroup(routingId)!!.extensions))
    }

    @Test
    fun `activateAccountDevices refuses legacy rooms, non-admins, and missing 0x800d members without naming them`(): Unit = runBlocking {
        // Legacy room refusal
        seedProfile(userHex, "Us")
        val legacyRoomId = KeyPair().pubKey.toHexKey()
        val legacyCreated = MarmotGroupFactory.create(
            creator = userKeyPair,
            roomId = legacyRoomId,
            name = "Legacy",
            description = null,
            adminPublicKeys = listOf(userHex),
            relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.LEGACY,
        )
        val legacyRoom = assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = legacyRoomId,
                activeUserPublicKey = userHex,
                relayHint = null,
                defaultSubject = "Legacy",
                description = null,
                mlsGroupState = legacyCreated.group.saveState().encodeTls().toHex(),
            )
        )
        assertFailsWith<IllegalArgumentException> { chatRepository.activateAccountDevices(legacyRoom) }

        // Member missing 0x800d refusal (does not leak member name or key)
        val (roomId, _, _) = createCurrentRoomWithPeer(
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1,
        )
        val ineligibleRoom = db.chatRoomDao().findChatRoomById(roomId)!!
        val missingError = assertFailsWith<IllegalStateException> {
            chatRepository.activateAccountDevices(ineligibleRoom)
        }
        assertFalse(missingError.message.orEmpty().contains("Dana"))
        assertFalse(missingError.message.orEmpty().contains(peer.hex))

        // Non-admin refusal
        val (nonAdminRoomId, nonAdminRoutingId, _) = createCurrentRoomWithPeer()
        val nonAdminGroup = db.marmotEngine.groupFor(nonAdminRoutingId)!!
        // Peer creates group, invites user (non-admin) and peer stays admin
        val peerCreatorRoomId = KeyPair().pubKey.toHexKey()
        val peerRoutingId = peer.createGroup("PeerAdmin", MarmotRoomIdentity.describe("Peer room", peerCreatorRoomId))
        peer.inviteApp(db, marmotRepository, userKeyPair, peerRoutingId, roomId = peerCreatorRoomId)
        val nonAdminRoom = db.chatRoomDao().findChatRoomById(peerCreatorRoomId)!!
        assertFalse(db.marmotEngine.groupFor(peerRoutingId)!!.isLocalAdmin())
        assertTrue(nonAdminGroup.isLocalAdmin())
        assertFailsWith<IllegalArgumentException> {
            chatRepository.activateAccountDevices(nonAdminRoom)
        }
    }

    @Test
    fun `activateAccountDevices on governed room proposes GovernanceStatementEvent and activates after quorum signs`() = runBlocking {
        val rootPriv = fr.acinq.bitcoin.PrivateKey(fr.acinq.bitcoin.ByteVector32("ab".repeat(32)))
        val thresholdPubHex = fr.acinq.bitcoin.crypto.frost.Frost.trustedDealerKeygen(rootPriv, 2, 2).thresholdPublicKey.value.toHex()
        val roomId = SharedKeyDerivation.marmotGroupId(thresholdPubHex)
        val (_, routingId, _) = createCurrentRoomWithPeer(roomId = roomId, governed = true)
        val roomKey = seedThresholdRoomKey(roomId)
        val room = db.chatRoomDao().findChatRoomById(roomId)!!
        assertTrue(GovernanceGate.isGoverned(db.marmotEngine.groupFor(routingId)!!))

        // Seed a pooled SelfRemove proposal in the room before activation to confirm sweepPool = false
        val peerCopy = com.vitorpamplona.mls.group.MlsGroup.restore(
            peer.manager.getGroup(routingId)!!.saveState(),
            com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
        )
        val (selfRemoveBytes, exporterSecret) = peerCopy.buildSelfRemoveProposalMessage()
        val selfRemoveEvent = NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(selfRemoveBytes, exporterSecret),
                nostrGroupId = routingId,
            )
        )
        assertIs<GroupEventResult.ProposalStaged>(db.marmotEngine.inbound.processGroupEvent(selfRemoveEvent))
        assertTrue(db.marmotEngine.groupFor(routingId)!!.saveState().pendingProposals.isNotEmpty())

        val outcome = chatRepository.activateAccountDevices(room)
        assertEquals(AccountDevicesActivationResult.PROPOSED_FOR_QUORUM, outcome)

        val proposal = db.governanceProposalDao().getAll().single()
        val sessionItem = db.frostSigningSessionDao().getItems(proposal.frostSigningSessionId, userHex).single()
        val unsignedStatement = assertNotNull(Event.fromJsonOrNull(sessionItem.unsignedEventJson))
        assertEquals(GovernanceStatementEvent.KIND, unsignedStatement.kind)
        val parsedStatement = assertNotNull(GovernanceStatementEvent.parse(unsignedStatement))
        assertTrue(parsedStatement.change.adds.isEmpty())
        assertTrue(parsedStatement.change.removes.isEmpty(), "sweepPool = false must not pull pooled SelfRemove into activation")
        assertNull(parsedStatement.change.admins)
        assertEquals(setOf(ComponentsList.APP_COMPONENTS_ID), parsedStatement.change.components.keys)

        // Second governed activation attempt at the same epoch must fail without creating a duplicate proposal
        assertFailsWith<IllegalStateException> {
            chatRepository.activateAccountDevices(room)
        }
        assertEquals(1, db.governanceProposalDao().getForRoom(roomId).size)
        // Verify statement authorizer sees a valid governance statement (pre-signature check)
        assertNull(
            GovernanceGate.check(
                peer.manager.getGroup(routingId)!!,
                roomId,
                unsignedStatement,
                requireSignature = false,
            ).exceptionOrNull()?.message,
        )
        assertNull(GovernanceManager.refusalOf(db, room, unsignedStatement))

        // Sign statement with room key and publish via GovernanceManager
        val signedStatement = NostrSignerSync(roomKey).signNormal<Event>(
            createdAt = unsignedStatement.createdAt,
            kind = unsignedStatement.kind,
            tags = unsignedStatement.tags,
            content = unsignedStatement.content,
        )
        assertTrue(GovernanceManager.publish(db, proposal, signedStatement))
        val carrier = okLatestCommit(routingId)
        assertTrue(AccountDevicesV1.isRequired(db.marmotEngine.groupFor(routingId)!!.extensions))

        val carried = assertIs<GroupEventResult.ApplicationMessage>(peer.inbound.processGroupEvent(carrier))
        val carriedStatement = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carried.innerEventJson)))
        peer.inbound.processGroupEvent(assertNotNull(GovernanceEvents.innerCommitOf(carriedStatement)))
        assertTrue(AccountDevicesV1.isRequired(peer.manager.getGroup(routingId)!!.extensions))
    }

    @Test
    fun `ChatRoomDetailViewModel maps multiDeviceStatus accurately across legacy, active, eligible, and unavailable`() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        seedProfile(userHex, "Us")

        suspend fun loadStatus(roomId: HexKey): MultiDeviceRoomStatus {
            val store = ViewModelStore()
            val vm = ChatRoomDetailViewModel(
                chatRoomId = roomId,
                activeUserPublicKey = userHex,
                relayHint = null,
                initialChatRoomDetailUIState = ChatRoomDetailUIState.Loading,
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                chatRepository = chatRepository,
            ).also { store.put("vm", it) }
            try {
                vm.initiateChatRoomDetail()
                return withTimeout(5_000) {
                    while (vm.chatRoomDetailUIState !is ChatRoomDetailUIState.Loaded) {
                        kotlinx.coroutines.delay(10)
                    }
                    (vm.chatRoomDetailUIState as ChatRoomDetailUIState.Loaded).multiDeviceStatus
                }
            } finally {
                store.clear()
            }
        }

        // 1. Legacy -> LegacyUnsynchronized
        val legacyRoomId = KeyPair().pubKey.toHexKey()
        val legacyGroup = MarmotGroupFactory.create(
            userKeyPair, legacyRoomId, "Legacy", null, emptyList(), Relays.DefaultDMRelayList.map { it.url }, MarmotProfile.LEGACY,
        )
        chatRepository.getOrCreateChatRoom(
            chatRoomId = legacyRoomId,
            activeUserPublicKey = userHex,
            relayHint = null,
            defaultSubject = "Legacy",
            description = null,
            mlsGroupState = legacyGroup.group.saveState().encodeTls().toHex(),
        )
        assertIs<MultiDeviceRoomStatus.LegacyUnsynchronized>(loadStatus(legacyRoomId))

        // 2. Eligible ungoverned current room -> EligibleForAdmin(governed = false)
        val (eligibleRoomId, _, _) = createCurrentRoomWithPeer()
        assertEquals(MultiDeviceRoomStatus.EligibleForAdmin(governed = false), loadStatus(eligibleRoomId))

        // 3. After activation -> Active
        chatRepository.activateAccountDevices(db.chatRoomDao().findChatRoomById(eligibleRoomId)!!)
        okLatestCommit(db.chatRoomDao().findChatRoomById(eligibleRoomId)!!.routingId)
        assertIs<MultiDeviceRoomStatus.Active>(loadStatus(eligibleRoomId))

        // 4. Eligible governed current room -> EligibleForAdmin(governed = true)
        val governedKey = KeyPair()
        val (governedRoomId, _, _) = createCurrentRoomWithPeer(roomId = governedKey.pubKey.toHexKey(), governed = true, roomSignerKeyPair = governedKey)
        assertEquals(MultiDeviceRoomStatus.EligibleForAdmin(governed = true), loadStatus(governedRoomId))

        // 5. Member missing 0x800d -> Unavailable(MEMBERS_NOT_READY)
        val (notReadyRoomId, _, _) = createCurrentRoomWithPeer(
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1,
        )
        assertEquals(
            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.MEMBERS_NOT_READY),
            loadStatus(notReadyRoomId),
        )

        // 6. Non-admin -> Unavailable(NOT_ADMIN)
        val nonAdminRoomId = KeyPair().pubKey.toHexKey()
        val peerRoutingId = peer.createGroup("PeerGroup", MarmotRoomIdentity.describe("Peer room", nonAdminRoomId))
        peer.inviteApp(db, marmotRepository, userKeyPair, peerRoutingId, roomId = nonAdminRoomId)
        assertEquals(
            MultiDeviceRoomStatus.Unavailable(MultiDeviceRoomStatus.Unavailable.Reason.NOT_ADMIN),
            loadStatus(nonAdminRoomId),
        )
    }
}
