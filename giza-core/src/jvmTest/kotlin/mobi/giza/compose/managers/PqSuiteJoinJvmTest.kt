package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountIdentityProofs
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageSlots
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.keyPackageSuite
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays

/**
 * A `0x0020` KeyPackage in the slot derived from the primary one, and joining a `0x0020` group an
 * MDK-shaped inviter founds with it (docs/post-quantum-ciphersuites.md, Phase 3).
 */
@OptIn(ExperimentalEncodingApi::class)
class PqSuiteJoinJvmTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepo = DatabaseMarmotRepository(db, scope, keyPackageClientName = TestHost.keyPackageClientName)
    private val pq = MlsCiphersuite.MLS_128_MLKEM768X25519_CHACHA20POLY1305_SHA384_MLDSA44

    @AfterTest
    fun tearDown() {
        runBlocking { db.marmotEngine.awaitDrained() }
        scope.cancel()
        db.close()
    }

    @Test
    fun `an account publishes a 0x0020 package in the slot derived from its primary, which lists it`(): Unit = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val signer = NostrSignerInternal(user)

        marmotRepo.publishMarmotKeyPackageBundle(signer, setOf(MarmotProfile.CURRENT))

        val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex)
        assertEquals(2, bundles.size)
        val primary = bundles.single { PqIdentityProofs.suiteOf(it) == MlsCiphersuite.DEFAULT.id }
        val secondary = bundles.single { PqIdentityProofs.suiteOf(it) == pq.id }
        assertEquals(KeyPackageSlots.deriveSuiteSlotHex(assertNotNull(primary.dTag), pq.id), secondary.dTag)

        val primaryKp = KeyPackageUtils.decodeKeyPackage(primary.tlsEncodedMarmotKeyPackage)
        assertTrue(pq.id in primaryKp.leafNode.capabilities.ciphersuites, "the primary lists the suite whose slot it pairs with")
        val secondaryKp = KeyPackageUtils.decodeKeyPackage(secondary.tlsEncodedMarmotKeyPackage)
        val proven = assertNotNull(AccountIdentityProofs.verifiedPqPubKey(secondaryKp.leafNode, pq), "the 0x0020 leaf's 0x8011 does not verify")
        assertTrue(proven.contentEquals(db.marmotEngine.pqProofs.identityFor(userHex).keyPair().publicKey))
        assertTrue(PqIdentityProofs.coversCurrentProfile(bundles, signer))

        // Sizes on the wire, which the plan estimated (Risks, "Size on relays").
        val unsigned = db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents().filter { it.kind == KeyPackageEvent.KIND && it.pubKey == userHex }
        val sizes = unsigned.associate { (it.keyPackageSuite() ?: 0) to it.content.length }
        println("kind:30443 content bytes by suite: $sizes")
        assertTrue(sizes.getValue(pq.id) < 25_000, "a 0x0020 package is about 19 KB as base64")
        assertTrue(sizes.getValue(MlsCiphersuite.DEFAULT.id) < 9_000)

        marmotRepo.refillMarmotKeyPackageSlots(signer, setOf(MarmotProfile.CURRENT))
        assertEquals(2, db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).size, "both slots are current, so a refill mints nothing")

        db.marmotKeyPackageBundleDao().upsert(secondary.copy(consumed = true))
        val active = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex)
        assertFalse(PqIdentityProofs.coversCurrentProfile(active, signer), "a consumed 0x0020 package leaves its slot to refill")
        marmotRepo.refillMarmotKeyPackageSlots(signer, setOf(MarmotProfile.CURRENT))
        val after = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex)
        assertEquals(3, after.size, "only the 0x0020 slot is refilled")
        assertEquals(primary.id, after.single { PqIdentityProofs.suiteOf(it) == MlsCiphersuite.DEFAULT.id }.id)
    }

    @Test
    fun `an account joins a 0x0020 group from its 0x0020 package and shares its keys`(): Unit = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val peer = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "User")
        MarmotStandIn.seedProfile(db, peer.hex, "Peer")
        val routingId = peer.createGroup("Quantum", "Plain room.", pq)

        marmotRepo.publishMarmotKeyPackageBundle(NostrSignerInternal(user), setOf(MarmotProfile.CURRENT))
        val unsigned = db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
            .single { it.kind == KeyPackageEvent.KIND && it.pubKey == userHex && it.keyPackageSuite() == pq.id }
        val ourEvent = NostrSignerSync(user).signNormal<KeyPackageEvent>(
            createdAt = unsigned.createdAt.epochSeconds, kind = unsigned.kind, tags = unsigned.tags, content = unsigned.content,
        )
        val ourKeyPackage = KeyPackageUtils.decodeKeyPackage(Base64.decode(ourEvent.content))

        val commit = peer.commitLocally(routingId) { peer.manager.addMember(routingId, ourKeyPackage.toTlsBytes()) }
        val welcome = WelcomeEvent.build(
            welcomeBase64 = Base64.encode(assertNotNull(commit.welcomeBytes)),
            keyPackageEventId = ourEvent.id,
            relays = Relays.DefaultDMRelayList,
            nostrGroupId = routingId,
        )
        val sync = NostrSignerSync(peer.keyPair)
        val rumor = RumorAssembler.assembleRumor<WelcomeEvent>(pubKey = peer.hex, ev = welcome)
        val seal = sync.signNormal<SealEvent>(createdAt = rumor.createdAt, kind = SealEvent.KIND, tags = emptyArray(), content = sync.nip44Encrypt(rumor.toJson(), userHex))
        MarmotStandIn.storeInApp(db, user, GiftWrapEvent.create(event = seal, recipientPubKey = userHex, createdAt = rumor.createdAt))

        assertNotNull(db.chatRoomDao().findChatRoomById(routingId), "the app did not join the 0x0020 group")
        val ours = assertNotNull(db.marmotEngine.groupFor(routingId))
        val theirs = assertNotNull(peer.manager.getGroup(routingId))
        assertEquals(pq.id, ours.cipherSuite.id)
        assertEquals(theirs.epoch, ours.epoch)
        assertTrue(ours.exporterSecret().contentEquals(theirs.exporterSecret()), "both hold the same epoch secrets")
        val ownLeaf = assertNotNull(db.marmotEngine.groupManager.ownLeaf(routingId))
        assertNotNull(AccountIdentityProofs.verifiedPqPubKey(ownLeaf, pq), "the joined leaf carries 0x8011 under 0x0020")
    }

    /**
     * The founder adds each invitee's `0x0020` package from the slot paired with the `0x0001` one it
     * chose, and founds on `0x0001` when any invitee has none (Phase 4).
     */
    @Test
    fun `a founder finds each invitee's paired 0x0020 package, or falls back to 0x0001`(): Unit = runBlocking {
        val founder = KeyPair()
        val quantum = KeyPair()
        val classic = KeyPair()
        listOf(founder, quantum, classic).forEach { MarmotStandIn.seedProfile(db, it.pubKey.toHexKey()) }

        suspend fun ingest(author: KeyPair, publish: suspend (GizaDatabase) -> Unit) {
            val theirs = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
            try {
                publish(theirs)
                theirs.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
                    .filter { it.kind == KeyPackageEvent.KIND && it.pubKey == author.pubKey.toHexKey() }
                    .forEach { unsigned ->
                        val event = NostrSignerSync(author).signNormal<KeyPackageEvent>(
                            createdAt = unsigned.createdAt.epochSeconds, kind = unsigned.kind, tags = unsigned.tags, content = unsigned.content,
                        )
                        MarmotStandIn.storeInApp(db, founder, event)
                    }
            } finally {
                theirs.close()
            }
        }
        ingest(quantum) { DatabaseMarmotRepository(it, scope, keyPackageClientName = TestHost.keyPackageClientName).publishMarmotKeyPackageBundle(NostrSignerInternal(quantum), setOf(MarmotProfile.CURRENT)) }
        val classicEvent: KeyPackageEvent = NostrSignerSync(classic).sign(
            KeyPackageEvent.buildCurrentProfileFrom(
                keyPackage = com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory.createKeyPackage(signer = NostrSignerInternal(classic), supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS).keyPackage,
                dTagSlot = KeyPackageUtils.generateRandomDTag(),
                clientName = "classic",
            ),
        )
        MarmotStandIn.storeInApp(db, founder, classicEvent)

        val quantumHex = quantum.pubKey.toHexKey()
        val classicHex = classic.pubKey.toHexKey()
        val quantumPrimary = assertNotNull(db.marmotKeyPackageDao().getRecentMarmotKeyPackagesForPublicKey(quantumHex, 10).single { it.ciphersuite == MlsCiphersuite.DEFAULT.id })
        val classicPrimary = assertNotNull(db.marmotKeyPackageDao().getMarmotKeyPackageById(classicEvent.id))

        val paired = assertNotNull(MarmotGroupCreation.pairedPostQuantumPackages(db, listOf(quantumHex to quantumPrimary)))
        val partner = paired.single().second
        assertEquals(pq.id, partner.ciphersuite)
        assertEquals(KeyPackageSlots.deriveSuiteSlotHex(assertNotNull(quantumPrimary.dTag), pq.id), partner.dTag)

        assertEquals(null, MarmotGroupCreation.pairedPostQuantumPackages(db, listOf(quantumHex to quantumPrimary, classicHex to classicPrimary)), "one classical invitee founds the room on 0x0001")
        assertEquals(null, MarmotGroupCreation.pairedPostQuantumPackages(db, emptyList()), "a one-member room is founded on 0x0001")
    }
}

