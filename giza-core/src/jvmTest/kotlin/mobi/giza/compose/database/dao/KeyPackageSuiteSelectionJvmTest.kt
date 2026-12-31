package mobi.giza.compose.database.dao

import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageSlots
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.mls.crypto.MlsCipherSuite
import com.vitorpamplona.mls.schedule.KeySchedule
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.media.MediaSecrets

/**
 * A peer on MDK publishes a `0x0001` KeyPackage in its primary slot and a `0x0020` one in a slot
 * derived from it, and either can be the newer. A room picks the one of its own suite
 * (docs/post-quantum-ciphersuites.md, Phase 0, problem 1). Before this the newest won, and an
 * invite to a `0x0001` room was refused whenever that was the `0x0020` one.
 */
class KeyPackageSuiteSelectionJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair()
    private val peer = KeyPair()
    private val peerHex = peer.pubKey.toHexKey()
    private val relay = "wss://relay.example"
    private val pq = MlsCiphersuite.MLS_128_MLKEM768X25519_CHACHA20POLY1305_SHA384_MLDSA44

    private suspend fun store(event: KeyPackageEvent) = db.nostrDao().storeNostrEvent(
        nostrEvent = event.asStoredNostrEvent(),
        relayURL = relay,
        synchronizationRelayURLs = listOf(relay),
        level = 0,
        activeKeyPair = user,
    )

    private suspend fun seedProfile(publicKey: String) {
        val eventId = publicKey.take(32).padEnd(64, 'f')
        db.nostrEventDao().upsert(NostrEvent(id = eventId, pubKey = publicKey, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = publicKey, userName = "peer", nostrEventId = eventId))
    }

    /** The peer's package of [suite] in [slot], published at [createdAt], as MDK lists both suites in every leaf. */
    private suspend fun published(suite: MlsCiphersuite, slot: String, createdAt: Long): KeyPackageEvent {
        val bundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = NostrSignerInternal(peer),
            lastResort = true,
            ciphersuite = suite,
            supportedComponents = CurrentProfileGroupFactory.SUPPORTED_COMPONENTS,
            joinsFromTreeReference = false,
            welcomeWrapKey = null,
            supportedCiphersuites = listOf(MlsCiphersuite.DEFAULT.id, pq.id),
        ) { emptyList() }
        val template = KeyPackageEvent.buildCurrentProfileFrom(
            keyPackage = bundle.keyPackage,
            dTagSlot = slot,
            clientName = "test",
            createdAt = createdAt,
        )
        return NostrSignerSync(peer).sign(template)
    }

    @Test
    fun `a room is offered the peer's package of its own suite, whichever slot is newer`() = runBlocking {
        seedProfile(peerHex)
        val primary = KeyPackageUtils.generateRandomDTag()
        val secondary = KeyPackageSlots.deriveSuiteSlotHex(primary, pq.id)
        val classic = published(MlsCiphersuite.DEFAULT, primary, createdAt = 1_800_000_000L)
        val quantum = published(pq, secondary, createdAt = 1_800_000_060L)
        store(classic)
        store(quantum)

        val storedQuantum = assertNotNull(db.marmotKeyPackageDao().getMarmotKeyPackageById(quantum.id), "a 0x0020 package is valid and is stored")
        assertEquals(pq.id, storedQuantum.ciphersuite)
        assertEquals(secondary, storedQuantum.dTag)
        assertEquals(MlsCiphersuite.DEFAULT.id, db.marmotKeyPackageDao().getMarmotKeyPackageById(classic.id)?.ciphersuite)

        val repository = DatabaseChatRepository(db, this)
        assertEquals(classic.id, repository.getMarmotKeyPackageForPublicKey(peerHex, MarmotProfile.CURRENT)?.id, "a 0x0001 room takes the older 0x0001 package")
        assertEquals(classic.id, repository.observeMarmotKeyPackageForPublicKey(peerHex, MarmotProfile.CURRENT).first()?.id)
        assertEquals(quantum.id, repository.getMarmotKeyPackageForPublicKey(peerHex, MarmotProfile.CURRENT, pq.id)?.id)
    }

    @Test
    fun `a row from before the suite column is read by decoding it, never assumed 0x0001`() = runBlocking {
        seedProfile(peerHex)
        val quantum = published(pq, KeyPackageUtils.generateRandomDTag(), createdAt = 1_800_000_060L)
        store(quantum)
        val row = assertNotNull(db.marmotKeyPackageDao().getMarmotKeyPackageById(quantum.id))
        db.marmotKeyPackageDao().upsert(row.copy(ciphersuite = null, dTag = null))

        val repository = DatabaseChatRepository(db, this)
        assertEquals(null, repository.getMarmotKeyPackageForPublicKey(peerHex, MarmotProfile.CURRENT), "no 0x0001 package to offer")
        assertEquals(quantum.id, repository.getMarmotKeyPackageForPublicKey(peerHex, MarmotProfile.CURRENT, pq.id)?.id)
    }

    /**
     * MLS-Exporter runs the group's KDF. A retained epoch's media and group-event keys were
     * derived with SHA-256 whatever the group; in a `0x0020` group that opens nothing.
     */
    @Test
    fun `a retained epoch's media secret follows the group's suite`() {
        val exporterSecret = ByteArray(48) { it.toByte() }
        val classic = MediaSecrets.fromExporterSecret(exporterSecret, MlsCipherSuite.DEFAULT)
        val quantum = MediaSecrets.fromExporterSecret(exporterSecret, MlsCipherSuite.MLS_128_MLKEM768X25519_CHACHA20POLY1305_SHA384_MLDSA44)
        assertTrue(classic.contentEquals(KeySchedule.mlsExporter(exporterSecret, "marmot", "encrypted-media".encodeToByteArray(), 32)), "0x0001 is unchanged")
        assertEquals(32, quantum.size)
        assertFalse(classic.contentEquals(quantum))
    }
}
