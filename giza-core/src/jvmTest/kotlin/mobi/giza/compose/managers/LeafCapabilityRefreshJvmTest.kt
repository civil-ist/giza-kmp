package mobi.giza.compose.managers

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
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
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
                    .single {
                        it.id != legacyRow.id &&
                            it.profileOrLegacy == MarmotProfile.CURRENT
                    }
            }
            assertNotEquals(legacyRow.id, rotatedRow.id)
            assertEquals(legacyRow.dTag, rotatedRow.dTag)
            assertTrue(NotaryEngine.hasRequiredOrdinaryComponents(rotatedRow.tlsEncodedMarmotKeyPackage))

            val allAfter = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex)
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

        // 3. Already-current room whose leaf already advertises 0x800d (skipped).
        val currentRoutingId = peer.createGroup("Current", "")
        peer.inviteApp(db, marmotRepo, user, currentRoutingId)
        assertTrue(db.marmotEngine.groupManager.ownLeafMissingComponents(currentRoutingId).isEmpty())

        val pass = db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex)
        assertEquals(0, pass.refreshedCount)
        assertFalse(pass.needsMoreWork)
    }
}
