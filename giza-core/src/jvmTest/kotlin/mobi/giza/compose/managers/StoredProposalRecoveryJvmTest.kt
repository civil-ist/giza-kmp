package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.identity.toWalletId
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/**
 * A proposal the room stored and never dispatched -- the app killed between the two -- is accepted
 * when the room is opened again, as an arriving one would be. Two things that acceptance needs:
 *
 * - The device's key. A message from the group is read before anybody is asked about it, and reading
 *   one opens its manifest with this device's host key (docs/group-threshold-ecdh.md, D13). Without
 *   it the proposal is held, and with the recipient's key already made nothing would ask again.
 * - One acceptance at a time. Recovery and the live copy of the same proposal could each find no
 *   session and each file one, the second over whatever the first had started.
 */
class StoredProposalRecoveryJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val net = GroupDmNetwork(n = 4, t = 2)
    private val a get() = net.devices[0]
    private val b get() = net.devices[1]

    private val recipient = KeyPair()
    private val r get() = recipient.pubKey.toHexKey()

    @BeforeTest
    fun setUp() = runBlocking {
        net.admins = net.members.take(3).toSet()
        net.install()
        net.all()
        net.openMessages()
        val profile = NostrSignerSync(recipient).sign<Event>(1_700_000_000, 0, emptyArray(), """{"name":"someone"}""")
        val inbox = NostrSignerSync(recipient).sign<Event>(1_700_000_000, 10050, arrayOf(arrayOf("relay", "wss://r.example")), "")
        listOf(profile, inbox).forEach { event -> net.devices.forEach { it.db.nostrEventDao().upsert(rowOf(event)) } }
    }

    @AfterTest
    fun tearDown() {
        FrostSigningManager.afterProposalUnknownForTest = null
        FrostSigningManager.beforeProposalLockForTest = null
        FrostSigningManager.insideProposalWriterForTest = null
        FrostSigningManager.beforeSessionWriterForTest = null
        FrostSigningManager.insideSessionLockForTest = null
        net.close()
    }

    private fun rowOf(e: Event) = NostrEvent(id = e.id, pubKey = e.pubKey, kind = e.kind, tags = e.tags, content = e.content, sig = e.sig, createdAt = Instant.fromEpochSeconds(e.createdAt))

    private fun eventOf(stored: MarmotInnerEvent) =
        Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")

    /**
     * A's message to R, its key already made on every admin's device, proposed and stored on B's
     * device and never dispatched there.
     */
    private suspend fun storedOnB(text: String): Pair<String, MarmotInnerEvent> {
        assertIs<GroupDmSender.Outcome.Preparing>(GroupDmSender.send(a.db, a.room, a.publicKey, a.privateKey, listOf(r), text))
        net.pump()
        assertNotNull(b.db.groupDmDao().getConversationKey(net.roomId, r), "R's key is made on B's device")
        val sessionId = assertIs<GroupDmSender.Outcome.Proposed>(
            GroupDmSender.send(a.db, a.room, a.publicKey, a.privateKey, listOf(r), text)
        ).sessionId
        val proposal = net.outbox(a, listOf(FrostSigningEvents.PROPOSAL))
            .single { FrostSigningEvents.parseSessionId(it.tags) == sessionId }
        b.db.marmotInnerEventDao().upsert(proposal.copy(chatRoomId = net.roomId))
        b.received += proposal.id
        assertNull(b.db.frostSigningSessionDao().getSessionById(sessionId, b.publicKey))
        return sessionId to proposal
    }

    private suspend fun assertPutToB(sessionId: String, text: String) {
        val session = assertNotNull(b.db.frostSigningSessionDao().getSessionById(sessionId, b.publicKey), "filed on B")
        assertNull(session.signDeclinedAt, "and not declined")
        assertTrue(FrostSigningManager.isAwaitingApproval(session, b.db.frostSigningSessionDao().getItems(sessionId, b.publicKey)))
        assertEquals(text, Event.fromJson(assertNotNull(b.db.groupDmDao().getMessageBySigningSession(sessionId)).rumorJson).content)
    }

    @Test
    fun `a stored message from the group is put to its signer when the room is opened again`(): Unit = runBlocking {
        val (sessionId, _) = storedOnB("hello from the group")

        FrostSigningManager.resumeAnswered(b.db, b.room, b.publicKey, nostrPrivateKey = b.privateKey)

        assertPutToB(sessionId, "hello from the group")
    }

    private fun identityOf(device: GroupDmNetwork.Device): Identity {
        val priv = PrivateKey(ByteVector32(device.privateKey))
        fun store(name: String) = PreferenceDataStoreFactory.createWithPath {
            temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
        }
        return Identity.signing(
            id = priv.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = priv,
            userPrefs = UserPrefs(store("user")),
            internalPrefs = InternalPrefs(store("internal")),
        )
    }

    @Test
    fun `opening the room reads a stored message from the group with the identity's key`(): Unit = runBlocking {
        val (sessionId, _) = storedOnB("from the screen")
        val repository = DatabaseFrostSigningRepository(b.db, CoroutineScope(Dispatchers.Default), MutableStateFlow(identityOf(b)))

        repository.resumeAnswered(b.room)

        assertPutToB(sessionId, "from the screen")
    }

    /**
     * The live copy arrives while recovery is filing the stored one. Recovery is let through the
     * check first and held there until the live copy has either reached the same point -- both
     * having found no session -- or is waiting on the session's lock.
     */
    @Test
    fun `a stored proposal and its live copy are accepted once between them`(): Unit = runBlocking {
        val (sessionId, proposal) = storedOnB("only once")
        val scope = CoroutineScope(Dispatchers.Default)
        val live = CompletableDeferred<Deferred<Unit>>()
        // Set before the live copy starts, which may reach its own hook before `live` is completed.
        val liveStarted = AtomicBoolean()
        val liveCaughtUp = CompletableDeferred<Unit>()
        val unknown = AtomicInteger()

        FrostSigningManager.beforeProposalLockForTest = { id ->
            if (id == sessionId && liveStarted.get()) liveCaughtUp.complete(Unit)
        }
        FrostSigningManager.afterProposalUnknownForTest = { id ->
            if (id == sessionId) {
                unknown.incrementAndGet()
                if (liveStarted.compareAndSet(false, true)) {
                    live.complete(
                        scope.async {
                            FrostSigningManager.processSigningPayload(b.db, b.room, eventOf(proposal), b.publicKey, b.privateKey)
                        }
                    )
                    liveCaughtUp.await()
                } else {
                    liveCaughtUp.complete(Unit)
                }
            }
        }

        // A bound, not a wait: the hooks hand off to each other, and a hung suite says less than a failure.
        withTimeout(30.seconds) {
            FrostSigningManager.resumeAnswered(b.db, b.room, b.publicKey, nostrPrivateKey = b.privateKey)
            live.await().await()
        }

        assertEquals(1, unknown.get(), "one of the two filed the session, and the other found it filed")
        assertPutToB(sessionId, "only once")
    }

    /**
     * A duplicate of a proposal arriving while the session's own work runs. An arriving message holds
     * the writer connection and then asks for the session's lock; the session's work -- here an
     * external abort, and the same for advancing or resuming one -- took the lock first and the writer
     * at its first read or write. Each held what the other was waiting for, and with the writer
     * pinned every write in the app stopped.
     *
     * The live copy is held inside the writer until the abort is either waiting for the writer or
     * holding the session's lock. In the old order the two never finish.
     */
    @Test
    fun `a duplicate proposal arriving during the session's own work does not wedge either`(): Unit = runBlocking {
        val (sessionId, proposal) = storedOnB("then stopped")
        FrostSigningManager.processSigningPayload(b.db, b.room, eventOf(proposal), b.publicKey, b.privateKey)
        assertNotNull(b.db.frostSigningSessionDao().getSessionById(sessionId, b.publicKey), "filed on B")

        val scope = CoroutineScope(Dispatchers.Default)
        val liveHoldsWriter = CompletableDeferred<Unit>()
        val abortUnderWay = CompletableDeferred<Unit>()
        FrostSigningManager.insideProposalWriterForTest = { id ->
            if (id == sessionId && liveHoldsWriter.complete(Unit)) abortUnderWay.await()
        }
        FrostSigningManager.beforeSessionWriterForTest = { id ->
            if (id == sessionId && liveHoldsWriter.isCompleted) abortUnderWay.complete(Unit)
        }
        FrostSigningManager.insideSessionLockForTest = { id ->
            if (id == sessionId && liveHoldsWriter.isCompleted) abortUnderWay.complete(Unit)
        }

        val live = scope.async {
            FrostSigningManager.processSigningPayload(b.db, b.room, eventOf(proposal), b.publicKey, b.privateKey)
        }
        // A bound, not a wait: in the old order neither returns. Awaited rather than run under the
        // bound, because the abort's cleanup asks for the writer again where it cannot be cancelled,
        // and a hung suite says less than a failure.
        val aborted = withTimeout(20.seconds) {
            liveHoldsWriter.await()
            val abort = scope.async { FrostSigningManager.abortExternal(b.db, b.room, sessionId, b.publicKey, "stopped") }
            live.await()
            abort.await()
        }

        assertTrue(aborted, "the abort went out")
        assertEquals(FrostSigningStage.FAILED, b.db.frostSigningSessionDao().getSessionById(sessionId, b.publicKey)?.stage)
    }
}
