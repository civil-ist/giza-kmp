package mobi.giza.compose.managers

import mobi.giza.compose.database.primarySuite
import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountIdentityProofs
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * The `0x8011` hybrid account identity proof on this app's own KeyPackages and leaves
 * (docs/post-quantum-ciphersuites.md, Phase 1).
 */
@OptIn(ExperimentalEncodingApi::class)
class PqIdentityProofsJvmTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = TestHost.keyPackageClientName)

    @AfterTest
    fun tearDown() {
        runBlocking { db.marmotEngine.awaitDrained() }
        scope.cancel()
        db.close()
    }

    @Test
    fun `an account's seed is kept encrypted and gives the same key after a restart`() = runBlocking {
        val account = KeyPair().pubKey.toHexKey()
        val first = PqIdentityProofs(db).identityFor(account).keyPair()

        val raw = assertNotNull(db.rawAccountPqSeedDao().get(account), "the seed was saved")
        val plain = assertNotNull(db.accountPqSeedDao().get(account)).seed
        assertEquals(32, plain.size)
        assertFalse(raw.seed.contentEquals(plain), "the seed is encrypted at rest")

        val again = PqIdentityProofs(db).identityFor(account).keyPair()
        assertTrue(first.publicKey.contentEquals(again.publicKey), "a second instance loads the stored seed rather than drawing one")
    }

    @Test
    fun `a published KeyPackage carries a valid 0x8011 proof under the account's key`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val signer = NostrSignerInternal(user)

        marmotRepo.publishMarmotKeyPackageBundle(signer, setOf(MarmotProfile.CURRENT))

        val bundle = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite().single()
        val keyPackage = KeyPackageUtils.decodeKeyPackage(bundle.tlsEncodedMarmotKeyPackage)
        val expected = db.marmotEngine.pqProofs.identityFor(userHex).keyPair().publicKey
        val proven = assertNotNull(AccountIdentityProofs.verifiedPqPubKey(keyPackage.leafNode, MlsCiphersuite.DEFAULT), "the leaf's 0x8011 does not verify")
        assertTrue(proven.contentEquals(expected))
        assertTrue(NotaryEngine.hasRequiredOrdinaryComponents(bundle.tlsEncodedMarmotKeyPackage, PqIdentityProofs.advertisedComponents(signer)))
    }

    @Test
    fun `a KeyPackage from before 0x8011 is replaced, and one that cannot sign on this device keeps 0x8009 alone`() {
        val legacy = runBlocking {
            CurrentProfileGroupFactory.createKeyPackage(signer = NostrSignerInternal(KeyPair()), supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS)
        }
        val local = NostrSignerInternal(KeyPair())
        assertTrue(NotaryEngine.hasRequiredOrdinaryComponents(legacy.keyPackage.toTlsBytes()))
        assertFalse(
            NotaryEngine.hasRequiredOrdinaryComponents(legacy.keyPackage.toTlsBytes(), PqIdentityProofs.advertisedComponents(local)),
            "the notary republishes it",
        )
        assertFalse(AppComponentIds.ACCOUNT_IDENTITY_PROOF_V3 in PqIdentityProofs.advertisedComponents(null))
    }

    @Test
    fun `a leaf without 0x8011 gains it, and a peer accepts the refresh`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")
        val routingId = peer.createGroup("Plain", "Plain room.")
        inviteWithClassicBundle(peer, user, routingId)

        assertTrue(AppComponentIds.ACCOUNT_IDENTITY_PROOF_V3 in db.marmotEngine.groupManager.ownLeafMissingComponents(routingId))
        assertEquals(0, db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex).refreshedCount, "without a signer there is no proof to add, and no refresh")

        db.marmotEngine.accountSigner = NostrSignerInternal(user)
        val pass = db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex)
        assertEquals(1, pass.refreshedCount)

        val row = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests()
            .mapNotNull { db.marmotCommitResultDao().getMarmotCommitRequestById(it.nostrEventId) }
            .single { it.chatRoomId == routingId }
        val eventRow = assertNotNull(db.nostrEventDao().getNostrEventById(row.id))
        val event = GroupEvent(eventRow.id, eventRow.pubKey, eventRow.createdAt.epochSeconds, eventRow.tags, eventRow.content, eventRow.sig)
        val peerGroup = assertNotNull(peer.manager.getGroup(routingId))
        peerGroup.processFramedCommit(GroupEventEncryption.decrypt(event.encryptedContent(), peerGroup.exporterSecret()))
        assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, db.marmotEngine.confirmPublished(assertNotNull(row.obligationId), row.id))

        val expected = db.marmotEngine.pqProofs.identityFor(userHex).keyPair().publicKey
        val ownLeaf = assertNotNull(db.marmotEngine.groupManager.ownLeaf(routingId))
        val proven = assertNotNull(AccountIdentityProofs.verifiedPqPubKey(ownLeaf, MlsCiphersuite.DEFAULT))
        assertTrue(proven.contentEquals(expected))
        val peersView = peerGroup.members().single { it.second.signatureKey.contentEquals(ownLeaf.signatureKey) }.second
        assertNotNull(AccountIdentityProofs.verifiedPqPubKey(peersView, MlsCiphersuite.DEFAULT), "the peer holds the proven leaf")

        assertEquals(0, db.marmotEngine.refreshOwnLeafCapabilitiesOnce(userHex).refreshedCount, "a second pass has nothing to add")
    }

    /** [user] joins [routingId] from a package of every ordinary component but `0x8011`. */
    private suspend fun inviteWithClassicBundle(peer: MarmotStandIn, user: KeyPair, routingId: String) {
        val userHex = user.pubKey.toHexKey()
        val signer = NostrSignerInternal(user)
        // With a wrap key, as every package has since Phase 5, so `0x8011` is the only thing the leaf lacks.
        val kpBundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = signer,
            lastResort = true,
            ciphersuite = MlsCiphersuite.DEFAULT,
            supportedComponents = PqIdentityProofs.ORDINARY_COMPONENTS,
            joinsFromTreeReference = false,
            welcomeWrapKey = com.vitorpamplona.crypto.xwing.XWing.generateKeyPair(),
        ) { emptyList() }
        val dTag = KeyPackageUtils.generateRandomDTag()
        val kpEvent = signer.sign(
            KeyPackageEvent.buildCurrentProfileFrom(keyPackage = kpBundle.keyPackage, dTagSlot = dTag, clientName = "test", createdAt = TimeUtils.now() - 60),
        )
        db.marmotKeyPackageBundleDao().upsert(
            MarmotKeyPackageBundle(
                id = kpEvent.id,
                publicKey = userHex,
                tlsEncodedMarmotKeyPackage = kpBundle.keyPackage.toTlsBytes(),
                ncryptsecInitPrivateKey = kpBundle.initPrivateKey.toHex(),
                ncryptsecEncryptionPrivateKey = kpBundle.encryptionPrivateKey.toHex(),
                ncryptsecSignaturePrivateKey = kpBundle.signaturePrivateKey.toHex(),
                profile = MarmotProfile.CURRENT.wireName,
                dTag = dTag,
                createdAt = Instant.fromEpochSeconds(kpEvent.createdAt),
            ),
        )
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
        val seal = sync.signNormal<SealEvent>(createdAt = rumor.createdAt, kind = SealEvent.KIND, tags = emptyArray(), content = sync.nip44Encrypt(rumor.toJson(), userHex))
        MarmotStandIn.storeInApp(db, user, GiftWrapEvent.create(seal, userHex))
        assertNotNull(db.chatRoomDao().findChatRoomById(routingId))
        assertNotNull(db.marmotEngine.groupFor(routingId))
        assertNull(AccountIdentityProofs.verifiedPqPubKey(assertNotNull(db.marmotEngine.groupManager.ownLeaf(routingId)), MlsCiphersuite.DEFAULT))
    }
}
