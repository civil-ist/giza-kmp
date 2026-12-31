package mobi.giza.compose.managers

import mobi.giza.compose.database.primarySuite
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.io.path.createTempDirectory
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import okio.Path.Companion.toPath
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.frost.OwnCommitEvent

@OptIn(ExperimentalEncodingApi::class)
class LeafCapabilityRefreshJvmTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = TestHost.keyPackageClientName)
    private val chatRepo = DatabaseChatRepository(db, scope)
    private val nostrRepo = DatabaseNostrRepository(db, scope)

    private val legacyComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS - AppComponentIds.ACCOUNT_DEVICES_V1

    @AfterTest
    fun tearDown() {
        runBlocking { db.marmotEngine.awaitDrained() }
        scope.cancel()
        db.close()
    }

    private suspend fun seedLegacyBundle(user: KeyPair): Pair<KeyPackageEvent, MarmotKeyPackageBundle> {
        val signer = NostrSignerInternal(user)
        val kpBundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = signer,
            supportedComponents = legacyComponents,
        )
        val dTag = KeyPackageUtils.generateRandomDTag()
        val kpEvent = signer.sign(
            KeyPackageEvent.buildCurrentProfileFrom(
                keyPackage = kpBundle.keyPackage,
                dTagSlot = dTag,
                clientName = "legacy-test",
                createdAt = TimeUtils.now() - 60,
            ),
        )
        val row = MarmotKeyPackageBundle(
            id = kpEvent.id,
            publicKey = user.pubKey.toHexKey(),
            tlsEncodedMarmotKeyPackage = kpBundle.keyPackage.toTlsBytes(),
            ncryptsecInitPrivateKey = kpBundle.initPrivateKey.toHex(),
            ncryptsecEncryptionPrivateKey = kpBundle.encryptionPrivateKey.toHex(),
            ncryptsecSignaturePrivateKey = kpBundle.signaturePrivateKey.toHex(),
            profile = MarmotProfile.CURRENT.wireName,
            dTag = dTag,
            createdAt = Instant.fromEpochSeconds(kpEvent.createdAt),
        )
        db.marmotKeyPackageBundleDao().upsert(row)
        return kpEvent to row
    }

    private suspend fun inviteWithLegacyBundle(
        peer: MarmotStandIn,
        user: KeyPair,
        routingId: String,
        roomId: String,
    ) {
        val userHex = user.pubKey.toHexKey()
        val (kpEvent, _) = seedLegacyBundle(user)
        val kp = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content))
        val commit = peer.commitLocally(routingId) { peer.manager.addMember(routingId, kp.toTlsBytes()) }
        val welcomeTemplate = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(assertNotNull(commit.welcomeBytes)),
            keyPackageEventId = kpEvent.id,
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = routingId,
        )
        val sync = NostrSignerSync(peer.keyPair)
        val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = peer.hex, ev = welcomeTemplate)
        val seal = sync.signNormal<SealEvent>(
            createdAt = rumor.createdAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = sync.nip44Encrypt(rumor.toJson(), userHex),
        )
        val wrap = GiftWrapEvent.create(seal, userHex)
        MarmotStandIn.storeInApp(db, user, wrap)
        assertNotNull(db.chatRoomDao().findChatRoomById(roomId))
    }

    @Test
    fun notaryEngineRotatesPre0x800dActiveCurrentKeyPackageOnce() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val (_, legacyRow) = seedLegacyBundle(user)
        assertFalse(NotaryEngine.hasRequiredOrdinaryComponents(legacyRow.tlsEncodedMarmotKeyPackage))

        val tempPrefsDir = createTempDirectory("giza-leaf-refresh-prefs").toFile().apply { deleteOnExit() }
        val userPrefs = UserPrefs(
            PreferenceDataStoreFactory.createWithPath {
                tempPrefsDir.resolve("user.preferences_pb").apply { deleteOnExit() }.path.toPath()
            },
        )
        val internalPrefs = InternalPrefs(
            PreferenceDataStoreFactory.createWithPath {
                tempPrefsDir.resolve("internal.preferences_pb").apply { deleteOnExit() }.path.toPath()
            },
        )
        val secret = PrivateKey(ByteVector32(user.privKey!!))
        val identity = Identity.signing(
            id = secret.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = secret,
            userPrefs = userPrefs,
            internalPrefs = internalPrefs,
        )
        val activeFlow = MutableStateFlow<Identity?>(identity)
        val notaryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            NotaryEngine(
                activeIdentityStateFlow = activeFlow,
                nostrRepository = nostrRepo,
                chatRepository = chatRepo,
                marmotRepository = marmotRepo,
                scope = notaryScope,
                initialKeyPackageDelay = 10.milliseconds,
            )

            val rotatedRow = withTimeout(10_000) {
                db.marmotKeyPackageBundleDao().observeActiveMarmotKeyPackageBundles(userHex)
                    .first { active ->
                        active.any {
                            it.id != legacyRow.id &&
                                it.profileOrLegacy == MarmotProfile.CURRENT &&
                                NotaryEngine.hasRequiredOrdinaryComponents(it.tlsEncodedMarmotKeyPackage)
                        }
                    }
                    .primarySuite()
                    .single {
                        it.id != legacyRow.id &&
                            it.profileOrLegacy == MarmotProfile.CURRENT
                    }
            }
            assertNotEquals(legacyRow.id, rotatedRow.id)
            assertEquals(legacyRow.dTag, rotatedRow.dTag)
            assertTrue(NotaryEngine.hasRequiredOrdinaryComponents(rotatedRow.tlsEncodedMarmotKeyPackage))

            // The primary slot; a `0x0020` package joins it in its own (docs/post-quantum-ciphersuites.md, Phase 3).
            val allAfter = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite()
            assertEquals(2, allAfter.size, "Must rotate exactly once without looping")
            assertTrue(allAfter.single { it.id == legacyRow.id }.rotated)
        } finally {
            notaryScope.cancel()
        }
    }

    @Test
    fun refreshOwnLeafCapabilitiesUpgradesGovernedAndUngovernedRoomsWithoutDeviceGroup() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")

        // 1. Governed room with legacy user leaf.
        val govRoomId = KeyPair().pubKey.toHexKey()
        val govDesc = GovernanceMarker.describe(
            MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Governed room."), govRoomId),
            minimumAdmins = 1,
        )
        val govRoutingId = peer.createGroup("Governed", govDesc)
        inviteWithLegacyBundle(peer, user, govRoutingId, govRoomId)
        val govGroupBefore = assertNotNull(db.marmotEngine.groupFor(govRoutingId))
        assertTrue(
            db.marmotEngine.groupManager.ownLeafMissingComponents(govRoutingId)
                .contains(AppComponentIds.ACCOUNT_DEVICES_V1),
        )
        assertEquals(
            MarmotGroupFactory.AccountDevicesBlocker.MEMBER_NOT_ADVERTISING,
            MarmotGroupFactory.accountDevicesActivationBlocker(govGroupBefore),
        )

        // 2. Ungoverned room with legacy user leaf.
        val ungovRoutingId = peer.createGroup("Ungoverned", "Plain room.")
        inviteWithLegacyBundle(peer, user, ungovRoutingId, ungovRoutingId)
        assertNotNull(db.marmotEngine.groupFor(ungovRoutingId))
        assertTrue(
            db.marmotEngine.groupManager.ownLeafMissingComponents(ungovRoutingId)
                .contains(AppComponentIds.ACCOUNT_DEVICES_V1),
        )

        // Confirm no device group is linked.
        assertNull(db.marmotEngine.deviceGroupRouter)

        val pass = db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex)
        assertEquals(2, pass.refreshedCount)
        assertFalse(pass.needsMoreWork)

        // Verify governed room staged an OwnCommitEvent (kind:30371) accepted by peer's GovernanceGate.
        val queuedIds = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            .map { it.nostrEventId }
            .distinct()
        val stagedRows = queuedIds.mapNotNull { db.marmotCommitResultDao().getMarmotCommitRequestById(it) }
        val govCommitRow = stagedRows.single { it.chatRoomId == govRoomId }
        val govCarrierRow = assertNotNull(db.nostrEventDao().getNostrEventById(govCommitRow.id))
        val govCarrier = GroupEvent(
            govCarrierRow.id,
            govCarrierRow.pubKey,
            govCarrierRow.createdAt.epochSeconds,
            govCarrierRow.tags,
            govCarrierRow.content,
            govCarrierRow.sig,
        )
        val peerGovGroup = assertNotNull(peer.manager.getGroup(govRoutingId))
        val govAppBytes = GroupEventEncryption.decrypt(govCarrier.encryptedContent(), peerGovGroup.exporterSecret())
        val govDecrypted = peerGovGroup.decrypt(govAppBytes)
        val govApp = assertNotNull(MarmotAppEvent.decodeOrNull(govDecrypted.content.decodeToString()))
        assertEquals(OwnCommitEvent.KIND, govApp.kind)
        val govEnvelope = Event(govApp.id, govApp.pubKey, govApp.createdAt, govApp.kind, govApp.tags, govApp.content, "")
        val innerCommit = GovernanceGate.admit(peerGovGroup, govRoomId, govEnvelope).getOrThrow()
        peerGovGroup.processFramedCommit(
            GroupEventEncryption.decrypt(innerCommit.encryptedContent(), peerGovGroup.exporterSecret()),
        )
        val govOutcome = db.marmotEngine.confirmPublished(assertNotNull(govCommitRow.obligationId), govCommitRow.id)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, govOutcome)
        assertNull(MarmotGroupFactory.accountDevicesActivationBlocker(db.marmotEngine.groupFor(govRoutingId)!!))

        // Verify ungoverned room staged a bare commit accepted by peer and clears blocker.
        val ungovCommitRow = stagedRows.single { it.chatRoomId == ungovRoutingId }
        val ungovEventRow = assertNotNull(db.nostrEventDao().getNostrEventById(ungovCommitRow.id))
        val ungovEvent = GroupEvent(
            ungovEventRow.id,
            ungovEventRow.pubKey,
            ungovEventRow.createdAt.epochSeconds,
            ungovEventRow.tags,
            ungovEventRow.content,
            ungovEventRow.sig,
        )
        val peerUngovGroup = assertNotNull(peer.manager.getGroup(ungovRoutingId))
        peerUngovGroup.processFramedCommit(
            GroupEventEncryption.decrypt(ungovEvent.encryptedContent(), peerUngovGroup.exporterSecret()),
        )
        val ungovOutcome = db.marmotEngine.confirmPublished(assertNotNull(ungovCommitRow.obligationId), ungovCommitRow.id)
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, ungovOutcome)
        assertNull(MarmotGroupFactory.accountDevicesActivationBlocker(db.marmotEngine.groupFor(ungovRoutingId)!!))

        // Idempotent: second pass is a clean no-op.
        val pass2 = db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex)
        assertEquals(0, pass2.refreshedCount)
        assertFalse(pass2.needsMoreWork)
    }

    @Test
    fun refreshOwnLeafCapabilitiesSkipsLegacyLeftAndDisbandedRooms() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")

        // 1. Legacy room row (skipped).
        val legacyRoomId = RandomInstance.bytes(32).toHexKey()
        db.chatRoomDao().upsert(
            ChatRoom(
                id = legacyRoomId,
                userPublicKey = userHex,
                subject = "Legacy",
                description = null,
                mlsGroupState = null,
                createdAt = Instant.fromEpochSeconds(TimeUtils.now()),
            ),
        )

        // 2. Left current-profile room with legacy leaf (skipped).
        val leftRoutingId = peer.createGroup("Left", "")
        inviteWithLegacyBundle(peer, user, leftRoutingId, leftRoutingId)
        val leftRoom = assertNotNull(db.chatRoomDao().findChatRoomById(leftRoutingId)).chatRoom
        db.chatRoomDao().upsert(leftRoom.copy(leftGroupAt = Instant.fromEpochSeconds(TimeUtils.now())))

        // 3. Disbanded current-profile room with legacy leaf and leftGroupAt == null (skipped).
        val disbandedRoutingId = peer.createGroup("Disbanded", "")
        inviteWithLegacyBundle(peer, user, disbandedRoutingId, disbandedRoutingId)
        assertNotNull(db.marmotEngine.groupFor(disbandedRoutingId))
        val promoteUser = peer.manager.stageAppDataUpdate(
            disbandedRoutingId,
            AdminPolicyV1.COMPONENT_ID,
            AdminPolicyV1.ofHex(setOf(peer.hex, userHex)).encode(),
        )
        peer.manager.installState(disbandedRoutingId, promoteUser.pendingState)
        val promoteEvent = NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(
                    promoteUser.result.framedCommitBytes,
                    promoteUser.result.preCommitExporterSecret,
                ),
                nostrGroupId = disbandedRoutingId,
            ),
        )
        assertIs<GroupEventResult.CommitProcessed>(db.marmotEngine.inbound.processGroupEvent(promoteEvent))
        val enableDisband = peer.manager.stageEnableDisbanding(disbandedRoutingId)
        peer.manager.installState(disbandedRoutingId, enableDisband.pendingState)
        val enableDisbandEvent = NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(
                    enableDisband.result.framedCommitBytes,
                    enableDisband.result.preCommitExporterSecret,
                ),
                nostrGroupId = disbandedRoutingId,
            ),
        )
        assertIs<GroupEventResult.CommitProcessed>(db.marmotEngine.inbound.processGroupEvent(enableDisbandEvent))
        val disbandStaged = db.marmotEngine.groupManager.stageDisband(disbandedRoutingId)
        db.marmotEngine.groupManager.installState(disbandedRoutingId, disbandStaged.pendingState)
        val disbandedGroup = assertNotNull(db.marmotEngine.groupFor(disbandedRoutingId))
        assertTrue(disbandedGroup.currentGroupState().isDisbanded)
        assertNull(assertNotNull(db.chatRoomDao().findChatRoomById(disbandedRoutingId)).chatRoom.leftGroupAt)
        assertTrue(
            db.marmotEngine.groupManager.ownLeafMissingComponents(disbandedRoutingId)
                .contains(AppComponentIds.ACCOUNT_DEVICES_V1),
        )

        // 4. Already-current room whose leaf already advertises 0x800d (skipped).
        val currentRoutingId = peer.createGroup("Current", "")
        peer.inviteApp(db, marmotRepo, user, currentRoutingId)
        assertTrue(db.marmotEngine.groupManager.ownLeafMissingComponents(currentRoutingId).isEmpty())

        val pass = db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex)
        assertEquals(0, pass.refreshedCount)
        assertFalse(pass.needsMoreWork)
    }

    @Test
    fun prepareExemptLeafRefreshCommitSkipsWhenProposalPoolNonEmpty() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        val bystander = KeyPair()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")

        val govRoomId = KeyPair().pubKey.toHexKey()
        val govDesc = GovernanceMarker.describe(
            MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Governed room."), govRoomId),
            minimumAdmins = 1,
        )
        val govRoutingId = peer.createGroup("Governed", govDesc)

        // Add non-admin bystander BEFORE inviting user so bystander's SelfRemove is policy-valid.
        val bystanderKp = CurrentProfileGroupFactory.createKeyPackage(signer = NostrSignerInternal(bystander))
        val addBystander = peer.commitLocally(govRoutingId) {
            peer.manager.addMember(govRoutingId, bystanderKp.keyPackage.toTlsBytes())
        }
        val bystanderGroup = MlsGroup.processWelcome(
            welcomeBytes = assertNotNull(addBystander.welcomeBytes),
            bundle = bystanderKp,
            policy = MarmotGroupPolicy,
        )

        // Invite user with a legacy bundle and advance bystanderGroup to the same epoch.
        val (kpEvent, _) = seedLegacyBundle(user)
        val kp = KeyPackageUtils.decodeKeyPackage(Base64.decode(kpEvent.content))
        val addUser = peer.commitLocally(govRoutingId) {
            peer.manager.addMember(govRoutingId, kp.toTlsBytes())
        }
        bystanderGroup.processFramedCommit(addUser.framedCommitBytes)
        val welcomeTemplate = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(assertNotNull(addUser.welcomeBytes)),
            keyPackageEventId = kpEvent.id,
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = govRoutingId,
        )
        val sync = NostrSignerSync(peer.keyPair)
        val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = peer.hex, ev = welcomeTemplate)
        val seal = sync.signNormal<SealEvent>(
            createdAt = rumor.createdAt,
            kind = SealEvent.KIND,
            tags = emptyArray(),
            content = sync.nip44Encrypt(rumor.toJson(), userHex),
        )
        MarmotStandIn.storeInApp(db, user, GiftWrapEvent.create(seal, userHex))

        val localRoom = assertNotNull(db.chatRoomDao().findChatRoomById(govRoomId))
        val userGroup = assertNotNull(db.marmotEngine.groupFor(govRoutingId))
        val epochBefore = userGroup.epoch
        assertTrue(
            db.marmotEngine.groupManager.ownLeafMissingComponents(govRoutingId)
                .contains(AppComponentIds.ACCOUNT_DEVICES_V1),
        )

        // Stage bystander's valid non-admin SelfRemove proposal into the app's pool.
        val (srBytes, srExporter) = bystanderGroup.buildSelfRemoveProposalMessage()
        val selfRemoveEvent = NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(srBytes, srExporter),
                nostrGroupId = govRoutingId,
            ),
        )
        assertIs<GroupEventResult.ProposalStaged>(db.marmotEngine.inbound.processGroupEvent(selfRemoveEvent))
        assertTrue(db.marmotEngine.groupFor(govRoutingId)!!.saveState().pendingProposals.isNotEmpty())

        val staged = GovernanceManager.prepareExemptLeafRefreshCommit(
            database = db,
            localChatRoom = localRoom,
            relays = Relays.DefaultDMRelayList.map { it.url },
        )
        assertNull(staged, "Must skip exempt leaf refresh while proposal pool is non-empty")
        assertEquals(epochBefore, db.marmotEngine.groupFor(govRoutingId)!!.epoch)
    }

    @Test
    fun leafCapabilityRefreshPumpRearmsOnConfirmAndRoomJoinAndCancelsCleanly() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")

        // Create 3 ungoverned rooms with legacy user leaves (exceeds MAX_LEAF_REFRESHES_PER_PASS = 2).
        val routingIds = (1..3).map { idx ->
            val rid = peer.createGroup("Legacy $idx", "Plain $idx")
            inviteWithLegacyBundle(peer, user, rid, rid)
            assertNotNull(db.marmotEngine.groupFor(rid))
            rid
        }

        db.marmotEngine.leafCapabilityRefreshBaseDelayMsForTest = 10L
        db.marmotEngine.scheduleLeafCapabilityRefreshPump(userHex)

        // Pass 1 stages at most 2 obligations.
        val firstWave = withTimeout(10_000) {
            while (true) {
                val rows = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
                    .map { it.nostrEventId }
                    .distinct()
                    .mapNotNull { db.marmotCommitResultDao().getMarmotCommitRequestById(it) }
                    .filter { it.chatRoomId in routingIds }
                if (rows.size == 2) return@withTimeout rows
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE")
            emptyList()
        }
        assertEquals(2, firstWave.size)

        // Confirm the first 2 obligations; pump must rearm and stage the 3rd room.
        firstWave.forEach { row ->
            val outcome = db.marmotEngine.confirmPublished(assertNotNull(row.obligationId), row.id)
            assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, outcome)
        }
        val thirdRow = withTimeout(10_000) {
            while (true) {
                val rows = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
                    .map { it.nostrEventId }
                    .distinct()
                    .mapNotNull { db.marmotCommitResultDao().getMarmotCommitRequestById(it) }
                    .filter { it.chatRoomId in routingIds && it.id !in firstWave.map { f -> f.id } }
                if (rows.size == 1) return@withTimeout rows.single()
                delay(20)
            }
            error("unreachable")
        }
        assertEquals(
            MarmotEngine.CommitApplyOutcome.APPLIED,
            db.marmotEngine.confirmPublished(assertNotNull(thirdRow.obligationId), thirdRow.id),
        )

        // Wait for the pump to drain and exit cleanly.
        withTimeout(10_000) {
            while (db.marmotEngine.isLeafCapabilityRefreshPumpActiveForTest()) {
                delay(20)
            }
        }
        assertFalse(db.marmotEngine.isLeafCapabilityRefreshPumpActiveForTest())

        // Join a 4th legacy room after pump exit; finishOrdinaryRoomSave must rearm the pump.
        val fourthRid = peer.createGroup("Legacy 4", "Plain 4")
        inviteWithLegacyBundle(peer, user, fourthRid, fourthRid)
        val fourthRow = withTimeout(10_000) {
            while (true) {
                val rows = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
                    .map { it.nostrEventId }
                    .distinct()
                    .mapNotNull { db.marmotCommitResultDao().getMarmotCommitRequestById(it) }
                    .filter { it.chatRoomId == fourthRid }
                if (rows.size == 1) return@withTimeout rows.single()
                delay(20)
            }
            error("unreachable")
        }
        assertEquals(fourthRid, fourthRow.chatRoomId)

        // Confirm cancelForWipe() / awaitDrained() terminates cleanly.
        db.marmotEngine.cancelForWipe()
        db.marmotEngine.awaitDrained()
        assertFalse(db.marmotEngine.isLeafCapabilityRefreshPumpActiveForTest())
    }

    @Test
    fun governedCompetingOwnCommitsConvergeDeterministicallyInAppRegardlessOfArrivalOrder() = runBlocking {
        val db2: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val user1 = KeyPair()
            val user1Hex = user1.pubKey.toHexKey()
            val user2 = KeyPair()
            val user2Hex = user2.pubKey.toHexKey()
            val peer1 = MarmotStandIn()
            val peer2Key = KeyPair()
            val peer2Signer = NostrSignerInternal(peer2Key)

            MarmotStandIn.seedProfile(db, user1Hex, "App1")
            MarmotStandIn.seedProfile(db, peer1.hex, "Peer1")
            MarmotStandIn.seedProfile(db2, user2Hex, "App2")
            MarmotStandIn.seedProfile(db2, peer1.hex, "Peer1")

            val roomId = KeyPair().pubKey.toHexKey()
            val desc = GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Converge."), roomId),
                minimumAdmins = 1,
            )
            val routingId = peer1.createGroup("Converge", desc)

            // Add peer2, user1 (app1), and user2 (app2) into the governed room.
            val kp2 = CurrentProfileGroupFactory.createKeyPackage(signer = peer2Signer)
            val addPeer2 = peer1.commitLocally(routingId) { peer1.manager.addMember(routingId, kp2.keyPackage.toTlsBytes()) }
            val peer2Group = MlsGroup.processWelcome(assertNotNull(addPeer2.welcomeBytes), kp2, MarmotGroupPolicy)

            val (kp1Ev, _) = seedLegacyBundle(user1)
            val addU1 = peer1.commitLocally(routingId) {
                peer1.manager.addMember(routingId, KeyPackageUtils.decodeKeyPackage(Base64.decode(kp1Ev.content)).toTlsBytes())
            }
            peer2Group.processFramedCommit(addU1.framedCommitBytes)

            val kpU2Bundle = CurrentProfileGroupFactory.createKeyPackage(signer = NostrSignerInternal(user2))
            val kpU2Ev = NostrSignerInternal(user2).sign(
                KeyPackageEvent.buildCurrentProfileFrom(kpU2Bundle.keyPackage, KeyPackageUtils.generateRandomDTag(), "u2", TimeUtils.now() - 60),
            )
            db2.marmotKeyPackageBundleDao().upsert(
                MarmotKeyPackageBundle(
                    id = kpU2Ev.id,
                    publicKey = user2Hex,
                    tlsEncodedMarmotKeyPackage = kpU2Bundle.keyPackage.toTlsBytes(),
                    ncryptsecInitPrivateKey = kpU2Bundle.initPrivateKey.toHex(),
                    ncryptsecEncryptionPrivateKey = kpU2Bundle.encryptionPrivateKey.toHex(),
                    ncryptsecSignaturePrivateKey = kpU2Bundle.signaturePrivateKey.toHex(),
                    profile = MarmotProfile.CURRENT.wireName,
                    dTag = kpU2Ev.tags.first { it[0] == "d" }[1],
                    createdAt = Instant.fromEpochSeconds(kpU2Ev.createdAt),
                ),
            )
            val addU2 = peer1.commitLocally(routingId) {
                peer1.manager.addMember(routingId, kpU2Bundle.keyPackage.toTlsBytes())
            }
            peer2Group.processFramedCommit(addU2.framedCommitBytes)

            suspend fun sendWelcome(targetDb: GizaDatabase, targetUser: KeyPair, welcomeBytes: ByteArray, kpId: String) {
                val sync = NostrSignerSync(peer1.keyPair)
                val tpl = WelcomeEvent.build(Base64.encode(welcomeBytes), kpId, Relays.DefaultDMRelayList, routingId)
                val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = peer1.hex, ev = tpl)
                val seal = sync.signNormal<SealEvent>(
                    rumor.createdAt, SealEvent.KIND, emptyArray(),
                    sync.nip44Encrypt(rumor.toJson(), targetUser.pubKey.toHexKey()),
                )
                MarmotStandIn.storeInApp(targetDb, targetUser, GiftWrapEvent.create(seal, targetUser.pubKey.toHexKey()))
            }
            sendWelcome(db, user1, assertNotNull(addU1.welcomeBytes), kp1Ev.id)
            sendWelcome(db2, user2, assertNotNull(addU2.welcomeBytes), kpU2Ev.id)

            // Bring app1 up to app2's exact epoch E.
            val addU2CommitEv = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(GroupEventEncryption.encrypt(addU2.framedCommitBytes, addU2.preCommitExporterSecret), routingId),
            )
            assertNotNull(db.marmotEngine.groupFor(routingId))
            assertNotNull(db2.marmotEngine.groupFor(routingId))
            assertIs<GroupEventResult.CommitProcessed>(db.marmotEngine.inbound.processGroupEvent(addU2CommitEv))

            val epochE = db.marmotEngine.groupFor(routingId)!!.epoch
            assertEquals(epochE, db2.marmotEngine.groupFor(routingId)!!.epoch)

            // Build two competing exempt OwnCommitEvents from the exact same parent epoch E.
            suspend fun wrapOwnCommit(sender: MlsGroup, senderSigner: NostrSignerInternal): GroupEvent {
                val prior = MlsGroup.restore(sender.saveState(), MarmotGroupPolicy)
                val priorExporter = prior.exporterSecret()
                val commitRes = sender.commit()
                val inner = NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(GroupEventEncryption.encrypt(commitRes.framedCommitBytes, commitRes.preCommitExporterSecret), routingId),
                )
                val app = MarmotAppEvent.build(
                    pubKey = senderSigner.pubKey,
                    kind = OwnCommitEvent.KIND,
                    content = inner.toJson(),
                    createdAt = TimeUtils.now(),
                    tags = OwnCommitEvent.assembleTags(roomId, epochE),
                )
                val encrypted = prior.encrypt(app.encodeToPayload())
                return NostrSignerInternal(KeyPair()).sign(
                    GroupEvent.build(GroupEventEncryption.encrypt(encrypted, priorExporter), routingId),
                )
            }
            val ev1 = wrapOwnCommit(assertNotNull(peer1.manager.getGroup(routingId)), NostrSignerInternal(peer1.keyPair))
            val ev2 = wrapOwnCommit(peer2Group, peer2Signer)

            // Deliver in opposite orders: (ev1, ev2) to app1 and (ev2, ev1) to app2.
            MarmotStandIn.storeInApp(db, user1, ev1)
            MarmotStandIn.storeInApp(db, user1, ev2)
            MarmotStandIn.storeInApp(db2, user2, ev2)
            MarmotStandIn.storeInApp(db2, user2, ev1)

            db.marmotEngine.resolveConvergenceNow(routingId)
            db2.marmotEngine.resolveConvergenceNow(routingId)

            val ctx1 = assertNotNull(db.marmotEngine.groupFor(routingId)).saveState().groupContext.toTlsBytes()
            val ctx2 = assertNotNull(db2.marmotEngine.groupFor(routingId)).saveState().groupContext.toTlsBytes()
            assertTrue(ctx1.contentEquals(ctx2), "Both apps must converge to identical GroupContext regardless of arrival order")
            assertEquals(epochE + 1L, db.marmotEngine.groupFor(routingId)!!.epoch)
            assertEquals(epochE + 1L, db2.marmotEngine.groupFor(routingId)!!.epoch)
            assertTrue(
                db.chatMessageDao().getChatMessagesByChatRoomId(roomId).none { it.chatMessage.messageType == mobi.giza.compose.database.model.ChatMessage.TYPE_CHANGE_NOT_APPLIED },
                "app1 must not emit TYPE_CHANGE_NOT_APPLIED for valid retained-parent competing OwnCommitEvent",
            )
            assertTrue(
                db2.chatMessageDao().getChatMessagesByChatRoomId(roomId).none { it.chatMessage.messageType == mobi.giza.compose.database.model.ChatMessage.TYPE_CHANGE_NOT_APPLIED },
                "app2 must not emit TYPE_CHANGE_NOT_APPLIED for valid retained-parent competing OwnCommitEvent",
            )
        } finally {
            runBlocking { db2.marmotEngine.awaitDrained() }
            scope2.cancel()
            db2.close()
        }
    }
}
