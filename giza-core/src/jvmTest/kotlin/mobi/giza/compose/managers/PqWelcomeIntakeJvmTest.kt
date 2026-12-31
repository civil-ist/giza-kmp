package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.NostrWelcomeWrapKeyV1
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip02Welcome.WelcomeGiftWrap
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

/**
 * Kind 442 post-quantum Welcomes to an ordinary room: every KeyPackage carries an `0x8014` wrap
 * key kept encrypted, and a Welcome sealed to it joins as a kind 444 would
 * (docs/post-quantum-ciphersuites.md, Phase 5).
 */
class PqWelcomeIntakeJvmTest {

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
    fun `every KeyPackage carries a wrap key, and its private half is stored encrypted`(): Unit = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()
        marmotRepo.publishMarmotKeyPackageBundle(NostrSignerInternal(user), setOf(MarmotProfile.CURRENT))

        val bundles = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex)
        assertEquals(2, bundles.size)
        for (bundle in bundles) {
            val keyPackage = KeyPackageUtils.decodeKeyPackage(bundle.tlsEncodedMarmotKeyPackage)
            assertTrue(NostrWelcomeWrapKeyV1.presenceIn(keyPackage) is NostrWelcomeWrapKeyV1.Presence.Present)
            assertTrue(AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1 in AccountDevicesV1.advertised(keyPackage.leafNode.extensions))
            val plain = assertNotNull(bundle.ncryptsecWrapPrivateKey)
            val raw = assertNotNull(db.rawMarmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(bundle.id)?.ncryptsecWrapPrivateKey)
            assertFalse(raw == plain, "the wrap key is encrypted at rest")
        }
    }

    @Test
    fun `a kind 442 Welcome to a 0x0020 package joins the group, and one for another account joins nothing`(): Unit = runBlocking {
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
        val wrapKey = (NostrWelcomeWrapKeyV1.presenceIn(ourKeyPackage) as NostrWelcomeWrapKeyV1.Presence.Present).key

        val commit = peer.commitLocally(routingId) { peer.manager.addMember(routingId, ourKeyPackage.toTlsBytes()) }
        val welcomeBytes = assertNotNull(commit.welcomeBytes)

        // The same envelope addressed to someone else does not open here, and joins nothing.
        val stranger = KeyPair().pubKey.toHexKey()
        MarmotStandIn.storeInApp(db, user, WelcomeGiftWrap.wrapPqForRecipient(welcomeBytes, wrapKey, ourKeyPackage.reference(), stranger))
        assertNull(db.chatRoomDao().findChatRoomById(routingId))

        MarmotStandIn.storeInApp(db, user, WelcomeGiftWrap.wrapPqForRecipient(welcomeBytes, wrapKey, ourKeyPackage.reference(), userHex))
        assertNotNull(db.chatRoomDao().findChatRoomById(routingId), "the app did not join from the kind 442")
        val ours = assertNotNull(db.marmotEngine.groupFor(routingId))
        val theirs = assertNotNull(peer.manager.getGroup(routingId))
        assertEquals(pq.id, ours.cipherSuite.id)
        assertTrue(ours.exporterSecret().contentEquals(theirs.exporterSecret()))
    }
}
