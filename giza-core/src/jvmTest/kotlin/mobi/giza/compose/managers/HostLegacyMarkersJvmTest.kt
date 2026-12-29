package mobi.giza.compose.managers

import androidx.room3.Room
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.HostLegacyNames
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.LinkPreviewRevokedException
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.cancelAndJoin
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.database.repository.LinkPreviewSettingsStore
import mobi.giza.compose.security.DatabaseSecretKeySource
import okio.Path.Companion.toPath

/**
 * The two marker rows an older release of a host may have written in `aux.db` under owners of its
 * own spelling ([HostLegacyNames]): a pending verified WAL scrub, and revoked link-preview
 * broadcasts. An install upgraded onto the library has to keep honouring both.
 */
class HostLegacyMarkersJvmTest {

    private val legacy = HostLegacyNames(
        walScrubMarkerOwners = listOf(LEGACY_WAL_OWNER),
        revokedLinkPreviewOwners = listOf(LEGACY_REVOKED_OWNER),
    )
    private val databases = mutableListOf<GizaDatabase>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Also called before a test deletes the directory a file-backed database lives in: one left open
     * runs Room's invalidation refresh after its last write, and the file hardening on that refresh's
     * commit puts the deleted directory back (RoomCloseBeforeDeleteJvmTest).
     */
    @AfterTest
    fun cleanUp() {
        runBlocking { scope.cancelAndJoin() }
        databases.forEach { runCatching { it.close() } }
        databases.clear()
    }

    // --- the pending WAL scrub ------------------------------------------------------------------

    @Test
    fun `a scrub an older release owed survives the upgrade and is run before its marker is cleared`() = runBlocking<Unit> {
        val dbDir = Files.createTempDirectory("giza-legacy-wal-").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("giza-legacy-wal-test".toCharArray(), dbDir)
        try {
            // The older release: an isolated leave committed its marker under its own owner, then
            // the process died before the scrub.
            val before = openFileBacked(dbDir)
            before.marmotDeviceGroupBlobDao().upsert(walMarker(LEGACY_WAL_OWNER))
            before.close()

            // The upgraded app, after a restart: the scrub is still owed.
            val after = openFileBacked(dbDir).also { it.hostLegacyNames = legacy }
            val engine = MarmotEngine(after, scope)
            var scrubs = 0

            // A scrub that does not verify leaves every marker where it is.
            engine.scrubIsolatedLeaveForTest = { scrubs++; false }
            assertFalse(engine.flushPendingDurableWalScrubIfNeeded())
            assertEquals(1, scrubs)
            assertNotNull(after.marmotDeviceGroupBlobDao().get(LEGACY_WAL_OWNER, MarmotEngine.PENDING_WAL_SCRUB_NAME))

            // ensureRestored, the path a real start takes, runs the verified scrub and only then clears it.
            engine.scrubIsolatedLeaveForTest = { scrubs++; true }
            engine.ensureRestored()
            assertEquals(2, scrubs)
            assertNull(after.marmotDeviceGroupBlobDao().get(LEGACY_WAL_OWNER, MarmotEngine.PENDING_WAL_SCRUB_NAME))
            assertNull(after.marmotDeviceGroupBlobDao().get(MarmotEngine.PENDING_WAL_SCRUB_OWNER, MarmotEngine.PENDING_WAL_SCRUB_NAME))

            // And nothing is owed afterwards.
            assertTrue(engine.flushPendingDurableWalScrubIfNeeded())
            assertEquals(2, scrubs)
        } finally {
            cleanUp()
            JvmKeyStore.lock()
            dbDir.deleteRecursively()
        }
    }

    @Test
    fun `both markers at once are both cleared by one verified scrub`() = runBlocking<Unit> {
        val db = inMemory().also { it.hostLegacyNames = legacy }
        db.marmotDeviceGroupBlobDao().upsert(walMarker(LEGACY_WAL_OWNER))
        db.marmotDeviceGroupBlobDao().upsert(walMarker(MarmotEngine.PENDING_WAL_SCRUB_OWNER))
        val engine = MarmotEngine(db, scope)
        var scrubs = 0
        engine.scrubIsolatedLeaveForTest = { scrubs++; true }

        assertTrue(engine.flushPendingDurableWalScrubIfNeeded())
        assertEquals(1, scrubs)
        assertNull(db.marmotDeviceGroupBlobDao().get(LEGACY_WAL_OWNER, MarmotEngine.PENDING_WAL_SCRUB_NAME))
        assertNull(db.marmotDeviceGroupBlobDao().get(MarmotEngine.PENDING_WAL_SCRUB_OWNER, MarmotEngine.PENDING_WAL_SCRUB_NAME))
    }

    @Test
    fun `without the host's legacy owner the owed scrub is skipped, which is the bug`() = runBlocking<Unit> {
        val db = inMemory()
        db.marmotDeviceGroupBlobDao().upsert(walMarker(LEGACY_WAL_OWNER))
        val engine = MarmotEngine(db, scope)
        var scrubs = 0
        engine.scrubIsolatedLeaveForTest = { scrubs++; true }

        assertTrue(engine.flushPendingDurableWalScrubIfNeeded())
        assertEquals(0, scrubs)
    }

    // --- revoked link-preview broadcasts --------------------------------------------------------

    @Test
    fun `an older release's revocation still blocks rescheduling, registration and the socket send`() = runBlocking<Unit> {
        val db = inMemory().also { it.hostLegacyNames = legacy }
        val revokedId = "ab".repeat(32)
        seedEvent(db, revokedId)
        db.marmotDeviceGroupBlobDao().upsert(revokedTombstone(LEGACY_REVOKED_OWNER, revokedId))
        val store = LinkPreviewSettingsStore(db)
        val nostrRepo = DatabaseNostrRepository(database = db, scope = scope)

        assertTrue(store.isBroadcastEventRevoked(revokedId))
        assertTrue(store.isBroadcastEventRevoked(revokedId.uppercase()))

        // Negentropy reconciliation does not bring the request back.
        nostrRepo.rescheduleBroadcastNostrEventRequests(
            listOf(BroadcastNostrEventRequest(nostrEventId = revokedId, relayURL = "wss://relay.example")),
        )
        assertTrue(db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().isEmpty())

        // A request row that got in some other way is refused at registration and at the socket.
        val requestId = db.broadcastNostrEventRequestDao().upsert(
            BroadcastNostrEventRequest(nostrEventId = revokedId, relayURL = "wss://relay.example", status = BroadcastStatus.PROCESSING),
        )
        assertFalse(nostrRepo.registerLinkPreviewPublish(revokedId, Job(), requestId = requestId))
        assertIs<LinkPreviewRevokedException>(
            runCatching {
                nostrRepo.guardLinkPreviewSocketSend(revokedId, requestId = requestId) {
                    error("a revoked preview must never reach the socket")
                }
            }.exceptionOrNull(),
        )

        // The old fence is read where it lies and never taken down.
        assertNotNull(
            db.marmotDeviceGroupBlobDao().get(LEGACY_REVOKED_OWNER, LinkPreviewSettingsStore.revokedBroadcastBlobName(revokedId)),
        )
    }

    @Test
    fun `an unrevoked broadcast is not caught by the legacy owner`() = runBlocking<Unit> {
        val db = inMemory().also { it.hostLegacyNames = legacy }
        db.marmotDeviceGroupBlobDao().upsert(revokedTombstone(LEGACY_REVOKED_OWNER, "ab".repeat(32)))
        val nostrRepo = DatabaseNostrRepository(database = db, scope = scope)
        val otherId = "cd".repeat(32)
        seedEvent(db, otherId)

        assertFalse(LinkPreviewSettingsStore(db).isBroadcastEventRevoked(otherId))
        nostrRepo.rescheduleBroadcastNostrEventRequests(
            listOf(BroadcastNostrEventRequest(nostrEventId = otherId, relayURL = "wss://relay.example")),
        )
        assertEquals(1, db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size)
    }

    @Test
    fun `without the host's legacy owner the revoked broadcast is rescheduled, which is the bug`() = runBlocking<Unit> {
        val db = inMemory()
        val revokedId = "ab".repeat(32)
        seedEvent(db, revokedId)
        db.marmotDeviceGroupBlobDao().upsert(revokedTombstone(LEGACY_REVOKED_OWNER, revokedId))

        assertFalse(LinkPreviewSettingsStore(db).isBroadcastEventRevoked(revokedId))
        DatabaseNostrRepository(database = db, scope = scope).rescheduleBroadcastNostrEventRequests(
            listOf(BroadcastNostrEventRequest(nostrEventId = revokedId, relayURL = "wss://relay.example")),
        )
        assertEquals(1, db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size)
    }

    // --- the names themselves -------------------------------------------------------------------

    @Test
    fun `a legacy owner may not be blank or look like a profile key`() {
        assertFailsWith<IllegalArgumentException> { HostLegacyNames(walScrubMarkerOwners = listOf(" ")) }
        assertFailsWith<IllegalArgumentException> { HostLegacyNames(revokedLinkPreviewOwners = listOf("a".repeat(64))) }
    }

    private fun inMemory(): GizaDatabase =
        getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()).also { databases += it }

    private fun openFileBacked(dbDir: File): GizaDatabase =
        getRoomDatabase(
            builder = Room.databaseBuilder<GizaDatabase>(name = File(dbDir, "aux.db").absolutePath),
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(dbDir.absolutePath.toPath()),
        ).also { databases += it }

    /** The event a broadcast request names; the request table holds it by foreign key. */
    private suspend fun seedEvent(db: GizaDatabase, id: String) {
        db.nostrEventDao().upsert(
            NostrEvent(id = id, pubKey = "e".repeat(64), kind = 1, tags = emptyArray(), content = "", sig = "0".repeat(128)),
        )
    }

    private fun walMarker(owner: String) =
        MarmotDeviceGroupBlob(ownerPublicKey = owner, name = MarmotEngine.PENDING_WAL_SCRUB_NAME, bytes = byteArrayOf(1))

    private fun revokedTombstone(owner: String, eventId: String) =
        MarmotDeviceGroupBlob(
            ownerPublicKey = owner,
            name = LinkPreviewSettingsStore.revokedBroadcastBlobName(eventId),
            bytes = byteArrayOf(1),
        )

    private companion object {
        // An older release's spellings; the library never spells a host's name, so the test makes them up.
        const val LEGACY_WAL_OWNER = "__oldapp_wal_scrub__"
        const val LEGACY_REVOKED_OWNER = "__oldapp_revoked_link_preview__"
    }
}
