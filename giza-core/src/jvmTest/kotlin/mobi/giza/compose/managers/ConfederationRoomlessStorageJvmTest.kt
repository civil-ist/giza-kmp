package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningHeard
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.database.repository.DatabaseConfederationRepository

/**
 * A confederation's storage with no room under its id (docs/confederation-room-removal.md, Phase 1):
 * its signing attempts hang off its record, what was heard for an attempt is kept while it runs and
 * forgotten after, and its posts are read from beside its charter and profile.
 */
class ConfederationRoomlessStorageJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() = db.close()

    private val key = KeyPair(ByteArray(32).also { it[0] = 0x5a; it[31] = 1 })
    private val confederation = key.pubKey.toHexKey()
    private val otherConfederation = KeyPair(ByteArray(32).also { it[0] = 0x5a; it[31] = 2 }).pubKey.toHexKey()
    private val person = "a".repeat(64)

    private suspend fun recorded(id: String = confederation) = db.confederationCeremonyDao().upsertConfederation(
        Confederation(
            id = id, publicKey = id, proposalId = "b".repeat(64), ceremonyId = "c".repeat(64), name = "Atlas",
            roster = "", keyState = "", genesis = "", configSeq = 0, rosterHash = "", keyStateHash = "", recoveryPackages = "",
        )
    )

    private fun attempt(id: Char, stage: ConfederationSigningStage, confederationId: String = confederation) = ConfederationSigningAttempt(
        id = id.toString().repeat(64), confederationId = confederationId, proposerPublicKey = person, userPublicKey = person,
        eventJson = "{}", stage = stage,
    )

    private fun heard(id: Char, session: Char?, at: Instant, confederationId: String = confederation) = ConfederationSigningHeard(
        id = id.toString().repeat(64), confederationId = confederationId, sessionId = session?.toString()?.repeat(64),
        kind = 30393, pubKey = person, eventJson = "{}", heardAt = at,
    )

    @Test
    fun `an attempt is filed under the confederation's record, with no room anywhere`() = runBlocking {
        recorded()
        assertNull(db.chatRoomDao().findChatRoomById(confederation))
        db.confederationCeremonyDao().upsertAttempt(attempt('1', ConfederationSigningStage.NONCES))
        assertEquals(ConfederationSigningStage.NONCES, db.confederationCeremonyDao().getAttempt("1".repeat(64))?.stage)
        assertEquals(1, db.confederationCeremonyDao().getAttempts(confederation, person).size)
    }

    @Test
    fun `what was heard stays while its attempt runs, and goes once it ends or is long unclaimed`() = runBlocking<Unit> {
        recorded()
        val dao = db.confederationCeremonyDao()
        dao.upsertAttempt(attempt('1', ConfederationSigningStage.NONCES))
        dao.upsertAttempt(attempt('2', ConfederationSigningStage.COMPLETE))
        val now = Instant.fromEpochSeconds(1_800_000_000)
        val old = now - 2.days
        dao.insertHeard(heard('a', '1', old))
        dao.insertHeard(heard('b', '2', now))
        dao.insertHeard(heard('c', '3', old))
        dao.insertHeard(heard('d', '4', now))
        assertEquals(-1L, dao.insertHeard(heard('a', '1', now)), "a repeat changes nothing")

        assertEquals(2, dao.sweepHeard(now - 1.days))
        assertNotNull(dao.getHeardForSession("1".repeat(64)).singleOrNull(), "its attempt is still running, however old")
        assertEquals(emptyList(), dao.getHeardForSession("2".repeat(64)), "its attempt has ended")
        assertEquals(emptyList(), dao.getHeardForSession("3".repeat(64)), "no attempt here claimed it in a day")
        assertNotNull(dao.getHeardForSession("4".repeat(64)).singleOrNull(), "no attempt yet, but recent: its proposal may still come")
    }

    @Test
    fun `attempt lookups heard replay discovery and retention are scoped by confederation`() = runBlocking {
        recorded()
        recorded(otherConfederation)
        val dao = db.confederationCeremonyDao()
        val session = '8'
        val now = Instant.fromEpochSeconds(1_800_000_000)
        dao.upsertAttempt(attempt(session, ConfederationSigningStage.NONCES))
        dao.insertHeard(heard('a', session, now).copy(kind = 30390))
        dao.insertHeard(heard('b', session, now, otherConfederation).copy(kind = 30390))

        assertEquals(confederation, dao.getHeardForSession(confederation, session.toString().repeat(64)).single().confederationId)
        assertEquals(otherConfederation, dao.getHeardForSession(otherConfederation, session.toString().repeat(64)).single().confederationId)
        assertEquals(listOf(otherConfederation), dao.getUnopenedHeardProposals(30390).map { it.confederationId })
        assertNull(dao.getAttempt(otherConfederation, session.toString().repeat(64)))

        dao.upsertAttempt(attempt(session, ConfederationSigningStage.FAILED))
        dao.sweepHeard(now - 1.days)
        assertEquals(emptyList(), dao.getHeardForSession(confederation, session.toString().repeat(64)))
        assertEquals(1, dao.getHeardForSession(otherConfederation, session.toString().repeat(64)).size)
    }

    @Test
    fun `the confederation's posts are read from its own events, newest first, and only its own`() = runBlocking {
        val signer = NostrSignerSync(key)
        val first = signer.sign<TextNoteEvent>(1_790_000_000, TextNoteEvent.KIND, emptyArray(), "The first words of a group of groups")
        val second = signer.sign<TextNoteEvent>(1_790_000_100, TextNoteEvent.KIND, emptyArray(), "And the second")
        val stranger = NostrSignerSync(KeyPair()).sign<TextNoteEvent>(1_790_000_200, TextNoteEvent.KIND, emptyArray(), "Not the confederation's")
        listOf(first, second, stranger).forEach { post ->
            db.confederationDao().record(
                ConfederationEvent(
                    id = post.id, kind = post.kind, pubKey = post.pubKey, proposalId = post.id, eventCreatedAt = post.createdAt,
                    eventJson = post.toJson(), confederationId = confederation,
                )
            )
        }
        val posts = DatabaseConfederationRepository(db, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).observePosts(confederation).first()
        assertEquals(listOf("And the second", "The first words of a group of groups"), posts.map { it.content })
    }
}
