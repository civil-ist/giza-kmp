package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.dkg.chill.ChillDKG
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.InboxKeyCeremonyStage
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.repository.GroupInboxRepository
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxKeyRitualEvents
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire
import mobi.giza.compose.nostr.inbox.InboxWrap

class InboxRecoveryHardeningJvmTest {
    private val harness = GroupInboxHarness()
    private val zola = KeyPair(Crypto.sha256("inbox recovery hardening writer".encodeToByteArray()))

    @AfterTest
    fun close() {
        RoomAdmins.override = null
        InboxKeyRitualManager.beforeCompletionCommitForTest = null
        InboxKeyRitualManager.beforePublishOwnForTest = null
        InboxKeyRitualManager.afterCompletionForTest = null
        InboxFollowThrough.beforeAnnouncementProposalForTest = null
        InboxReplies.nowSecondsForTest = null
        harness.close()
    }

    private suspend fun group(): List<GroupInboxHarness.Device> =
        listOf("alice", "bob", "carol").map { harness.device(it) }

    private suspend fun singleSession(device: GroupInboxHarness.Device): FrostSigningSession =
        device.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, device.publicKey).single()

    private suspend fun announceFirstKey(alice: GroupInboxHarness.Device, bob: GroupInboxHarness.Device) {
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        FrostSigningManager.approve(bob.db, bob.room(), singleSession(alice).id, bob.publicKey)
        harness.pump()
        assertEquals(FrostSigningStage.COMPLETE, singleSession(alice).stage)
        assertEquals(InboxKeyState.ANNOUNCED, alice.keys().single().state)
    }

    private fun mailTo(key: HexKey, text: String): Event {
        val now = Clock.System.now().epochSeconds
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = zola.pubKey.toHexKey(),
            ev = EventTemplate(now, 14, arrayOf(arrayOf("p", harness.roomId)), text),
        )
        val seal = NostrSignerSync(zola).sign<SealEvent>(
            now,
            13,
            emptyArray(),
            InboxWire.encrypt(InboxSeal.rumorJson(rumor), InboxWire.conversationKey(zola.privKey!!, key)),
        )
        return InboxWrap.wrap(seal, harness.roomId, key)
    }

    @Test
    fun `continuously collected routes emit after a signed relays-only update`() = runBlocking {
        val (alice, bob, _) = group()
        announceFirstKey(alice, bob)
        val repository = DatabaseGroupInboxRepository(alice.db, this)
        val latest = MutableStateFlow<GroupInboxRepository.Route?>(null)
        val collector = launch {
            repository.observeRoutes(alice.publicKey).collect { routes ->
                latest.value = routes.singleOrNull()
            }
        }

        try {
            val initial = withTimeout(5_000) { latest.filterNotNull().first() }
            val newRelay = RelayUrlNormalizer.normalize("wss://recovered-inbox-relay.example.com")
            assertFalse(initial.relays.map { it.url }.contains(newRelay.url))
            val previous = alice.db.groupSignedEventDao()
                .getByChatRoomIdAndKind(harness.roomId, InboxAnnouncement.RELAYS_KIND)
                .single()
            val update = FrostSigningManager.proposeSigningBatch(
                alice.db,
                alice.room(),
                alice.publicKey,
                events = listOf(InboxAnnouncement.relaysTemplate(listOf(newRelay), previous.createdAt.epochSeconds + 1)),
            )
            val unsigned = alice.db.frostSigningSessionDao().getItems(update.id, alice.publicKey).single()
            assertEquals(InboxAnnouncement.RELAYS_KIND, Event.fromJson(unsigned.unsignedEventJson).kind)

            harness.pump()
            FrostSigningManager.approve(bob.db, bob.room(), update.id, bob.publicKey)
            harness.pump()

            assertEquals(FrostSigningStage.COMPLETE, alice.db.frostSigningSessionDao().getSessionById(update.id, alice.publicKey)?.stage)
            val emitted = withTimeout(5_000) {
                latest.filterNotNull().first { route -> newRelay.url in route.relays.map { it.url } }
            }
            assertEquals(listOf(newRelay.url), emitted.relays.map { it.url })
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun `crash after key complete and transcript commit recovers one announcement without failing the ceremony`() = runBlocking {
        val (alice, bob, _) = group()
        val originalCarried = harness.carried
        harness.carried = originalCarried - InboxKeyRitualEvents.CERTIFICATE
        InboxKeyRitualManager.afterCompletionForTest = {
            throw IllegalStateException("simulated death after the key, COMPLETE and transcript commit")
        }
        try {
            val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
            runCatching { harness.pump() }
            assertNotNull(alice.keys().singleOrNull())
            assertEquals(InboxKeyCeremonyStage.COMPLETE, alice.ceremony(ceremony.id)?.stage)
            val completedLines = alice.lines(setOf(ChatMessage.TYPE_INBOX_KEY_COMPLETE))
            assertEquals(1, completedLines.size)
            assertEquals(ceremony.id, completedLines.single().dkgSessionId)
            assertTrue(alice.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, alice.publicKey).isEmpty())
        } finally {
            InboxKeyRitualManager.afterCompletionForTest = null
            harness.carried = originalCarried
        }

        val ceremony = alice.db.inboxKeyDao().getLatestCeremony(harness.roomId, alice.publicKey)!!
        repeat(2) {
            InboxRotation.pass(alice.db, alice.publicKey, alice.secret)
            InboxFollowThrough.resumeCompleted(alice.db, alice.publicKey)
        }
        harness.pump()

        val announcement = singleSession(alice)
        assertEquals(
            listOf(InboxAnnouncement.KEY_KIND, InboxAnnouncement.RELAYS_KIND),
            alice.db.frostSigningSessionDao().getItems(announcement.id, alice.publicKey).map {
                Event.fromJson(it.unsignedEventJson).kind
            },
        )
        FrostSigningManager.approve(bob.db, bob.room(), announcement.id, bob.publicKey)
        harness.pump()
        InboxFollowThrough.resumeCompleted(alice.db, alice.publicKey)

        assertEquals(announcement.id, singleSession(alice).id)
        assertEquals(FrostSigningStage.COMPLETE, singleSession(alice).stage)
        assertEquals(InboxKeyCeremonyStage.COMPLETE, alice.ceremony(ceremony.id)?.stage)
        assertEquals(InboxKeyState.ANNOUNCED, alice.keys().single().state)
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_KEY_COMPLETE)).size)
    }

    @Test
    fun `forget finishes partial erasure and late protocol replay cannot restore the old secret`() = runBlocking {
        val (alice, _, _) = group()
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val originalKey = alice.keys().single()
        val originalCeremony = assertNotNull(alice.ceremony(ceremony.id))
        assertNotNull(originalKey.secretKey)
        assertNotNull(originalKey.recoveryData)
        assertNotNull(originalCeremony.round1Random)
        assertNotNull(originalCeremony.round2AuxRandom)
        assertTrue(alice.db.inboxKeyDao().getMessages(ceremony.id, alice.publicKey).any { it.kind == InboxKeyRitualEvents.ROUND_1 })
        assertTrue(alice.db.inboxKeyDao().getMessages(ceremony.id, alice.publicKey).any { it.kind == InboxKeyRitualEvents.ROUND_2 })
        val replay = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList())
        assertTrue(replay.isNotEmpty())
        val wrap = mailTo(originalKey.publicKey, "erase this plaintext")
        assertNotNull(GroupInboxManager.receive(alice.db, wrap, alice.publicKey))
        assertEquals(1, alice.db.groupInboxDao().getMessages(harness.roomId).size)
        assertNotNull(alice.db.groupInboxDao().getWrap(wrap.id))

        alice.db.inboxKeyDao().wipeKeyRows(harness.roomId, alice.publicKey, Clock.System.now())
        assertNull(alice.keys().single().secretKey)
        assertNotNull(alice.ceremony(ceremony.id)?.round1Random)
        assertEquals(1, alice.db.groupInboxDao().getMessages(harness.roomId).size)

        GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)

        val wipedKey = alice.keys().single()
        val wipedCeremony = assertNotNull(alice.ceremony(ceremony.id))
        assertEquals(InboxKeyState.WIPED, wipedKey.state)
        assertNull(wipedKey.secretKey)
        assertNull(wipedKey.recoveryData)
        assertEquals(originalKey.publicKey, wipedKey.publicKey)
        assertNull(wipedCeremony.round1Random)
        assertNull(wipedCeremony.round2AuxRandom)
        assertEquals(InboxKeyCeremonyStage.COMPLETE, wipedCeremony.stage)
        assertTrue(alice.db.groupInboxDao().getMessages(harness.roomId).isEmpty())
        assertNull(alice.db.groupInboxDao().getWrap(wrap.id))
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_FORGOTTEN)).size)

        GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_FORGOTTEN)).size)
        assertTrue(alice.db.inboxKeyDao().getMessages(ceremony.id, alice.publicKey).isEmpty())
        assertTrue(
            alice.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList()).isEmpty()
        )
        replay.forEach { row ->
            InboxKeyRitualManager.process(
                alice.db,
                alice.room(),
                Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, ""),
                alice.publicKey,
                alice.secret,
            )
        }
        assertEquals(0, InboxKeyRitualManager.resumeRunning(alice.db, alice.publicKey, alice.secret))
        InboxFollowThrough.resumeCompleted(alice.db, alice.publicKey)
        assertEquals(0, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey))
        assertNull(GroupInboxManager.receive(alice.db, wrap, alice.publicKey))

        val afterReplay = alice.keys().single()
        assertEquals(originalKey.publicKey, afterReplay.publicKey)
        assertNull(afterReplay.secretKey)
        assertNull(afterReplay.recoveryData)
        assertEquals(InboxKeyState.WIPED, afterReplay.state)
        assertTrue(alice.db.inboxKeyDao().getMessages(ceremony.id, alice.publicKey).isEmpty())
        assertTrue(
            alice.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList()).isEmpty()
        )
        assertTrue(alice.db.groupInboxDao().getMessages(harness.roomId).isEmpty())
        assertTrue(alice.db.groupInboxDao().getUnopenedWraps(harness.roomId).isEmpty())
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_FORGOTTEN)).size)
    }

    @Test
    fun `forget finds a first in-flight ceremony and replay cannot derive its key`() = runBlocking {
        val (alice, _, _) = group()
        val ceremony = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        val running = assertNotNull(alice.ceremony(ceremony.id))
        assertTrue(running.isRunning)
        assertNotNull(running.round1Random)
        assertNotNull(running.round2AuxRandom)
        assertTrue(alice.keys().isEmpty())
        assertTrue(alice.db.groupInboxDao().getMessages(harness.roomId).isEmpty())
        assertTrue(alice.db.groupInboxDao().getUnopenedWraps(harness.roomId).isEmpty())
        val replay = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList())
        assertTrue(replay.isNotEmpty())

        GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)

        val wiped = assertNotNull(alice.ceremony(ceremony.id))
        assertEquals(InboxKeyCeremonyStage.FAILED, wiped.stage)
        assertNull(wiped.round1Random)
        assertNull(wiped.round2AuxRandom)
        assertTrue(alice.keys().isEmpty())
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_FORGOTTEN)).size)
        assertTrue(alice.db.inboxKeyDao().getMessages(ceremony.id, alice.publicKey).isEmpty())
        assertTrue(
            alice.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList()).isEmpty()
        )
        replay.forEach { row ->
            InboxKeyRitualManager.process(
                alice.db,
                alice.room(),
                Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, ""),
                alice.publicKey,
                alice.secret,
            )
        }
        assertEquals(0, InboxKeyRitualManager.resumeRunning(alice.db, alice.publicKey, alice.secret))
        assertTrue(alice.keys().isEmpty())
        assertTrue(alice.db.groupInboxDao().getMessages(harness.roomId).isEmpty())
        assertTrue(alice.db.groupInboxDao().getUnopenedWraps(harness.roomId).isEmpty())
    }

    @Test
    fun `an in-flight completion cannot restore a key after forget commits`() = runBlocking {
        val (alice, _, _) = group()
        val proposed = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        InboxKeyRitualManager.beforeCompletionCommitForTest = { ceremony ->
            if (ceremony.id == proposed.id && ceremony.userPublicKey == alice.publicKey) {
                entered.complete(Unit)
                release.await()
            }
        }
        val pumping = async { harness.pump() }
        try {
            withTimeout(5_000) { entered.await() }
            GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)
            release.complete(Unit)
            withTimeout(5_000) { pumping.join() }
        } finally {
            release.complete(Unit)
            InboxKeyRitualManager.beforeCompletionCommitForTest = null
        }

        assertTrue(alice.keys().isEmpty())
        assertEquals(InboxKeyCeremonyStage.FAILED, alice.ceremony(proposed.id)?.stage)
        assertTrue(alice.db.inboxKeyDao().getMessages(proposed.id, alice.publicKey).isEmpty())
    }

    @Test
    fun `an in-flight round publish cannot queue a replay copy after forget commits`() = runBlocking {
        val (alice, _, _) = group()
        val proposed = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        InboxKeyRitualManager.beforePublishOwnForTest = { ceremony, kind ->
            if (ceremony.id == proposed.id &&
                ceremony.userPublicKey == alice.publicKey &&
                kind == InboxKeyRitualEvents.ROUND_1
            ) {
                entered.complete(Unit)
                release.await()
            }
        }
        val pumping = async { harness.pump() }
        try {
            withTimeout(5_000) { entered.await() }
            GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)
            release.complete(Unit)
            withTimeout(10_000) { pumping.await() }
        } finally {
            release.complete(Unit)
            InboxKeyRitualManager.beforePublishOwnForTest = null
        }

        // Peer rows may still be handed into alice.db by harness.pump() after forget; Alice itself
        // must not have queued any outbound ritual replay copy from the resumed publishOwn.
        assertTrue(
            alice.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList())
                .none { it.publicKey == alice.publicKey }
        )
        assertTrue(alice.db.inboxKeyDao().getMessages(proposed.id, alice.publicKey).isEmpty())
        val wiped = assertNotNull(alice.ceremony(proposed.id))
        assertEquals(InboxKeyCeremonyStage.FAILED, wiped.stage)
        assertNull(wiped.round1Random)
        assertNull(wiped.round2AuxRandom)
        assertTrue(alice.keys().isEmpty())
    }

    @Test
    fun `concurrent follow through rechecks under the room and inbox key lock`() = runBlocking {
        val (alice, _, _) = group()
        val originalCarried = harness.carried
        harness.carried = originalCarried - InboxKeyRitualEvents.CERTIFICATE
        InboxKeyRitualManager.afterCompletionForTest = {
            throw IllegalStateException("simulated death before announcement follow-through")
        }
        val proposed = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        try {
            harness.pump()
        } finally {
            InboxKeyRitualManager.afterCompletionForTest = null
            harness.carried = originalCarried
        }
        val ceremony = assertNotNull(alice.ceremony(proposed.id))
        assertEquals(InboxKeyCeremonyStage.COMPLETE, ceremony.stage)
        assertTrue(alice.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, alice.publicKey).isEmpty())

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        InboxFollowThrough.beforeAnnouncementProposalForTest = {
            entered.complete(Unit)
            release.await()
        }
        val first = async { InboxFollowThrough.onKeyMade(alice.db, alice.room(), ceremony) }
        withTimeout(5_000) { entered.await() }
        val second = async { InboxFollowThrough.onKeyMade(alice.db, alice.room(), ceremony) }
        yield()
        assertTrue(alice.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, alice.publicKey).isEmpty())
        release.complete(Unit)
        first.join()
        second.join()
        InboxFollowThrough.beforeAnnouncementProposalForTest = null

        assertEquals(1, alice.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, alice.publicKey).size)
        InboxFollowThrough.resumeCompleted(alice.db, alice.publicKey)
        assertEquals(1, alice.db.frostSigningSessionDao().getSessionsForChatRoom(harness.roomId, alice.publicKey).size)
    }

    @Test
    fun `a recovered local group signed key announcement reopens pending mail without a relay event`() = runBlocking {
        val (alice, _, _) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val inboxKey = alice.keys().single()
        val senderEncryption = KeyPair(Crypto.sha256("local recovered sender encryption key".encodeToByteArray()))
        val senderEncryptionKey = senderEncryption.pubKey.toHexKey()
        val now = Clock.System.now().epochSeconds
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = harness.roomId,
            ev = EventTemplate(now - 60, 14, arrayOf(arrayOf("p", harness.roomId)), "Opened by a local group signature"),
        )
        val seal = GroupFixtures.signedAsRoom(
            harness.keyMaterial,
            13,
            emptyArray(),
            InboxWire.encrypt(
                InboxSeal.rumorJson(rumor),
                InboxWire.conversationKey(senderEncryption.privKey!!, inboxKey.publicKey),
            ),
            now - 30,
        )
        val wrap = InboxWrap.wrap(seal, harness.roomId, inboxKey.publicKey)
        val dao = alice.db.groupInboxDao()
        assertNull(GroupInboxManager.receive(alice.db, wrap, alice.publicKey))
        assertNull(assertNotNull(dao.getWrap(wrap.id)).openedGeneration)

        val repository = DatabaseGroupInboxRepository(alice.db, this)
        val routes = MutableStateFlow<List<GroupInboxRepository.Route>?>(null)
        val messages = MutableStateFlow<List<GroupInboxMessage>?>(null)
        val routeCollector = launch { repository.observeRoutes(alice.publicKey).collect { routes.value = it } }
        val messageCollector = launch { dao.observeMessages(harness.roomId).collect { messages.value = it } }
        try {
            withTimeout(5_000) { routes.filterNotNull().first { it.singleOrNull() != null } }
            withTimeout(5_000) { messages.filterNotNull().first { it.isEmpty() } }
            val template = InboxAnnouncement.keyTemplate(senderEncryptionKey, now)
            val recovered = GroupFixtures.signedAsRoom(
                harness.keyMaterial,
                template.kind,
                template.tags,
                template.content,
                template.createdAt,
            )
            alice.db.groupSignedEventDao().upsert(GroupSignedEvent.fromEvent(recovered, harness.roomId))

            val opened = withTimeout(5_000) {
                messages.filterNotNull().first { rows ->
                    rows.any { Event.fromJson(it.rumorJson).content == "Opened by a local group signature" }
                }
            }.single()
            assertEquals(rumor.id, opened.rumorId)
            assertEquals(inboxKey.generation, dao.getWrap(wrap.id)?.openedGeneration)
        } finally {
            messageCollector.cancelAndJoin()
            routeCollector.cancelAndJoin()
        }
    }

    @Test
    fun `file backed forget defeats real finalization and recovery and scrubs every aux db canary`() = runBlocking {
        val (alice, _, _) = group()
        val proposed = InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val sourceCeremony = assertNotNull(alice.ceremony(proposed.id))
        val sourceKey = alice.keys().single()
        val sourceMessages = alice.db.inboxKeyDao().getMessages(proposed.id, alice.publicKey)
        val sourceReplay = alice.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList())
        val directory = Files.createTempDirectory("inbox-recovery-scrub").toFile()
        val fileDb = getRoomDatabase(
            Room.databaseBuilder<GizaDatabase>(name = File(directory, "aux.db").absolutePath)
        )
        try {
            GroupFixtures.seedProfile(fileDb, alice.publicKey)
            fileDb.chatRoomDao().upsert(alice.room().chatRoom)
            fileDb.inboxKeyDao().upsertCeremony(sourceCeremony)
            sourceMessages.forEach { fileDb.inboxKeyDao().insertMessage(it) }
            fileDb.inboxKeyDao().upsertKey(sourceKey)
            sourceReplay.forEach { fileDb.marmotInnerEventDao().upsert(it) }

            val storedMessages = fileDb.inboxKeyDao().getMessages(proposed.id, alice.publicKey)
            val hostRows = storedMessages.filter { it.kind == InboxKeyRitualEvents.HOST_KEY }.sortedBy { it.payload.lowercase() }
            val hostPublicKeys = hostRows.map { PublicKey(ByteVector(it.payload.hexToByteArray())) }
            val round1 = hostRows.map { host ->
                ByteVector(storedMessages.single { it.senderPublicKey == host.senderPublicKey && it.kind == InboxKeyRitualEvents.ROUND_1 }.payload)
            }
            val round2 = hostRows.map { host ->
                ByteVector64(storedMessages.single { it.senderPublicKey == host.senderPublicKey && it.kind == InboxKeyRitualEvents.ROUND_2 }.payload)
            }
            val coordinatorState = ChillDKG.coordinatorStep1(round1, hostPublicKeys, InboxKeyRitualEvents.THRESHOLD)
                .also { assertTrue(it.fault.isOk) }.state
            assertTrue(ChillDKG.coordinatorFinalize(coordinatorState, round2, InboxKeyRitualEvents.THRESHOLD).fault.isOk)
            val hostSecret = InboxKeyRitualManager.deriveHostSecretKey(alice.secret, harness.roomId)
            val storedKey = assertNotNull(fileDb.inboxKeyDao().getKey(harness.roomId, alice.publicKey, sourceKey.generation))
            val recovered = ChillDKG.participantRecover(hostSecret, ByteVector(assertNotNull(storedKey.recoveryData).hexToByteArray()))
            assertTrue(recovered.fault.isOk)
            assertEquals(storedKey.secretKey, recovered.secretShare?.value?.toByteArray()?.toHexKey())

            val rawKey = assertNotNull(fileDb.rawInboxKeyDao().getKey(harness.roomId, alice.publicKey, sourceKey.generation))
            val rawCeremony = assertNotNull(fileDb.rawInboxKeyDao().getCeremony(proposed.id, alice.publicKey))
            val canaries = (
                listOfNotNull(rawKey.secretKey, rawKey.recoveryData, rawCeremony.round1Random, rawCeremony.round2AuxRandom) +
                    storedMessages.filter { it.kind == InboxKeyRitualEvents.ROUND_1 || it.kind == InboxKeyRitualEvents.ROUND_2 }.map { it.payload }
                ).distinct()
            fun bytesOnDisk(): String = directory.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("aux.db") }
                .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
            canaries.forEach { canary -> assertTrue(canary in bytesOnDisk(), "missing pre-wipe file control") }

            GroupInboxManager.forgetIfNotAdmin(fileDb, harness.roomId, alice.publicKey, stillAdmin = false)
            assertTrue(fileDb.scrubFreedPagesVerified())

            val wiped = assertNotNull(fileDb.inboxKeyDao().getKey(harness.roomId, alice.publicKey, sourceKey.generation))
            assertNull(wiped.secretKey)
            assertNull(wiped.recoveryData)
            assertTrue(fileDb.inboxKeyDao().getMessages(proposed.id, alice.publicKey).isEmpty())
            assertTrue(
                fileDb.marmotInnerEventDao()
                    .getByChatRoomAndKinds(harness.roomId, InboxKeyRitualEvents.ALL.toList()).isEmpty()
            )
            val remainingMessages = fileDb.inboxKeyDao().getMessages(proposed.id, alice.publicKey)
            val remainingRound2 = hostRows.mapNotNull { host ->
                remainingMessages.singleOrNull { it.senderPublicKey == host.senderPublicKey && it.kind == InboxKeyRitualEvents.ROUND_2 }
                    ?.let { ByteVector64(it.payload) }
            }
            val finalizedAfterWipe = runCatching {
                ChillDKG.coordinatorFinalize(coordinatorState, remainingRound2, InboxKeyRitualEvents.THRESHOLD)
            }.getOrNull()
            assertTrue(finalizedAfterWipe == null || !finalizedAfterWipe.fault.isOk)
            val recoveredAfterWipe = runCatching {
                ChillDKG.participantRecover(hostSecret, ByteVector(wiped.recoveryData.orEmpty().hexToByteArray()))
            }.getOrNull()
            assertTrue(recoveredAfterWipe == null || !recoveredAfterWipe.fault.isOk)
            assertNull(recoveredAfterWipe?.secretShare)

            val room = assertNotNull(fileDb.chatRoomDao().findChatRoomById(harness.roomId))
            sourceReplay.forEach { row ->
                InboxKeyRitualManager.process(
                    fileDb,
                    room,
                    Event(row.id, row.publicKey, row.createdAt.epochSeconds, row.kind, row.tags, row.content, ""),
                    alice.publicKey,
                    alice.secret,
                )
            }
            assertNull(fileDb.inboxKeyDao().getKey(harness.roomId, alice.publicKey, sourceKey.generation)?.secretKey)
            val remainingBytes = bytesOnDisk()
            canaries.forEach { canary -> assertFalse(canary in remainingBytes, "recovery canary survived in aux.db*") }
        } finally {
            fileDb.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun `collecting routes reopens pending mail when the sender announcement arrives`() = runBlocking {
        val (alice, _, _) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val inboxKey = alice.keys().single()
        val senderEncryption = KeyPair(Crypto.sha256("pending sender encryption key".encodeToByteArray()))
        val senderEncryptionKey = senderEncryption.pubKey.toHexKey()
        val now = Clock.System.now().epochSeconds
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = zola.pubKey.toHexKey(),
            ev = EventTemplate(now - 60, 14, arrayOf(arrayOf("p", harness.roomId)), "Opened by the arriving announcement"),
        )
        val seal = NostrSignerSync(zola).sign<SealEvent>(
            now - 30,
            13,
            emptyArray(),
            InboxWire.encrypt(
                InboxSeal.rumorJson(rumor),
                InboxWire.conversationKey(senderEncryption.privKey!!, inboxKey.publicKey),
            ),
        )
        val wrap = InboxWrap.wrap(seal, harness.roomId, inboxKey.publicKey)
        val dao = alice.db.groupInboxDao()
        assertNull(GroupInboxManager.receive(alice.db, wrap, alice.publicKey))
        assertNull(assertNotNull(dao.getWrap(wrap.id)).openedGeneration)
        assertTrue(dao.getMessages(harness.roomId).isEmpty())

        val repository = DatabaseGroupInboxRepository(alice.db, this)
        val routes = MutableStateFlow<List<GroupInboxRepository.Route>?>(null)
        val messages = MutableStateFlow<List<GroupInboxMessage>?>(null)
        val routeCollector = launch { repository.observeRoutes(alice.publicKey).collect { routes.value = it } }
        val messageCollector = launch { dao.observeMessages(harness.roomId).collect { messages.value = it } }
        try {
            withTimeout(5_000) { routes.filterNotNull().first { it.singleOrNull() != null } }
            withTimeout(5_000) { messages.filterNotNull().first { it.isEmpty() } }
            val announcement = NostrSignerSync(zola).sign(
                InboxAnnouncement.keyTemplate(senderEncryptionKey, now),
            )

            alice.db.nostrEventDao().upsert(assertNotNull(NostrEvent.fromEvent(announcement)))

            val opened = withTimeout(5_000) {
                messages.filterNotNull().first { rows ->
                    rows.any { Event.fromJson(it.rumorJson).content == "Opened by the arriving announcement" }
                }
            }.single()
            assertEquals(rumor.id, opened.rumorId)
            assertEquals(inboxKey.generation, dao.getWrap(wrap.id)?.openedGeneration)
            assertEquals(0, dao.observeUnopenedCount(harness.roomId).first())
        } finally {
            messageCollector.cancelAndJoin()
            routeCollector.cancelAndJoin()
        }
    }

    @Test
    fun `completed announcement replay preserves publication metadata`() = runBlocking {
        val (alice, bob, _) = group()
        announceFirstKey(alice, bob)
        val session = singleSession(alice)
        val dao = alice.db.groupInboxDao()
        val first = dao.getPublicationsFor(session.id).minBy { it.eventId }
        dao.markAttempted(first.eventId, Clock.System.now())
        dao.markPublished(first.eventId, Clock.System.now())
        val before = dao.getPublicationsFor(session.id).sortedBy { it.eventId }

        repeat(2) { FrostSigningManager.resumeCompleted(alice.db, alice.publicKey) }

        assertEquals(before, dao.getPublicationsFor(session.id).sortedBy { it.eventId })
    }

    @Test
    fun `completed reply replay reuses wraps and repairs only a missing publication`() = runBlocking {
        val (alice, bob, _) = group()
        announceFirstKey(alice, bob)
        val inboxKey = alice.keys().single()
        assertNotNull(GroupInboxManager.receive(alice.db, mailTo(inboxKey.publicKey, "Reply to this"), alice.publicKey))
        val conversation = alice.db.groupInboxDao().getMessages(harness.roomId).single().conversationId
        val reply = InboxReplies.propose(alice.db, alice.room(), alice.publicKey, conversation, "Recovered reply")
        harness.pump()
        FrostSigningManager.approve(bob.db, bob.room(), reply.id, bob.publicKey)
        harness.pump()
        assertEquals(FrostSigningStage.COMPLETE, alice.db.frostSigningSessionDao().getSessionById(reply.id, alice.publicKey)?.stage)

        val dao = alice.db.groupInboxDao()
        val before = dao.getPublicationsFor(reply.id).sortedBy { it.eventId }
        assertEquals(2, before.size)
        repeat(2) { FrostSigningManager.resumeCompleted(alice.db, alice.publicKey) }
        assertEquals(before, dao.getPublicationsFor(reply.id).sortedBy { it.eventId })

        val surviving = before[0]
        val missing = before[1]
        alice.db.useWriterConnection { conn ->
            conn.usePrepared("DELETE FROM GroupInboxPublication WHERE eventId = '${missing.eventId}'") { it.step() }
        }
        FrostSigningManager.resumeCompleted(alice.db, alice.publicKey)
        val after = dao.getPublicationsFor(reply.id).sortedBy { it.eventId }
        assertEquals(2, after.size)
        assertEquals(surviving, after.single { it.eventId == surviving.eventId })
        assertEquals(before.map { it.recipientPublicKey }.toSet(), after.map { it.recipientPublicKey }.toSet())
        assertEquals(1, alice.db.groupInboxDao().getMessages(harness.roomId).count { it.signingSessionId == reply.id && it.outgoing })
    }

    @Test
    fun `an unapproved coordinator with pending inbox refusal still aggregates a peer quorum`() = runBlocking<Unit> {
        val (alice, bob, carol) = group()
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        val key = alice.keys().single().publicKey
        val template = InboxAnnouncement.keyTemplate(key, Clock.System.now().epochSeconds)

        val session = FrostSigningManager.proposeSigning(
            alice.db,
            alice.room(),
            alice.publicKey,
            kind = template.kind,
            tags = template.tags,
            content = template.content,
            autoApproveCoordinator = false,
        )
        assertNull(assertNotNull(alice.db.frostSigningSessionDao().getSessionById(session.id, alice.publicKey)).signApprovedAt)

        // Deliver PROPOSAL so Bob and Carol approve while admin policy is available, then make Alice's verdict Pending
        // by clearing admin policy before pumping Bob and Carol's commitments & partials to Alice.
        harness.pump(alice, bob, carol)
        FrostSigningManager.approve(bob.db, bob.room(), session.id, bob.publicKey)
        FrostSigningManager.approve(carol.db, carol.room(), session.id, carol.publicKey)

        RoomAdmins.override = { null }
        harness.pump(alice, bob, carol)

        val finished = assertNotNull(alice.db.frostSigningSessionDao().getSessionById(session.id, alice.publicKey))
        assertEquals(FrostSigningStage.COMPLETE, finished.stage)
        assertNull(finished.signApprovedAt)
        assertTrue(
            alice.db.frostSigningSessionDao().getMessagesByKind(session.id, alice.publicKey, FrostSigningEvents.NONCE)
                .none { it.signerPublicKey == alice.publicKey },
        )
        assertTrue(
            alice.db.frostSigningSessionDao().getMessagesByKind(session.id, alice.publicKey, FrostSigningEvents.PARTIAL_SIGNATURE)
                .none { it.signerPublicKey == alice.publicKey },
        )
        assertEquals(key, alice.keys().single().publicKey)
    }

    @Test
    fun `expired disappearing inbox reply is not resurrected by resume or sendAgain`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announceFirstKey(alice, bob)
        val inboxKey = alice.keys().single()
        assertNotNull(GroupInboxManager.receive(alice.db, mailTo(inboxKey.publicKey, "Ephemeral thread"), alice.publicKey))
        val conversation = alice.db.groupInboxDao().getMessages(harness.roomId).single().conversationId

        DisappearingSettingsStore(alice.db).saveOverride(harness.roomId, DisappearingMessages.HOUR)
        val reply = InboxReplies.propose(alice.db, alice.room(), alice.publicKey, conversation, "Self-destructing reply")
        harness.pump()
        FrostSigningManager.approve(bob.db, bob.room(), reply.id, bob.publicKey)
        harness.pump()
        assertEquals(FrostSigningStage.COMPLETE, alice.db.frostSigningSessionDao().getSessionById(reply.id, alice.publicKey)?.stage)

        val dao = alice.db.groupInboxDao()
        assertTrue(dao.getPublicationsFor(reply.id).isNotEmpty())
        val storedReply = dao.getMessages(harness.roomId).single { it.signingSessionId == reply.id && it.outgoing }
        val rumor = Event.fromJson(storedReply.rumorJson)
        val expiry = assertNotNull(DisappearingMessages.expirationOf(rumor.tags, rumor.createdAt))

        try {
            InboxReplies.nowSecondsForTest = { expiry + 1 }
            DisappearingMessageSweeper.sweep(alice.db, ProtocolRetention, now = Instant.fromEpochSeconds(expiry + 1))

            assertTrue(dao.getPublicationsFor(reply.id).isEmpty())
            assertTrue(dao.getMessages(harness.roomId).none { it.signingSessionId == reply.id })

            FrostSigningManager.resumeCompleted(alice.db, alice.publicKey)
            FrostSigningManager.resumeAnswered(alice.db, alice.room(), alice.publicKey)
            assertFalse(InboxReplies.sendAgain(alice.db, reply.id, alice.publicKey))

            assertTrue(dao.getPublicationsFor(reply.id).isEmpty())
            assertTrue(dao.getMessages(harness.roomId).none { it.signingSessionId == reply.id })
        } finally {
            InboxReplies.nowSecondsForTest = null
        }
    }

    @Test
    fun `GovernanceFollowThrough observe settles without looping on an announced inbox key with completed sessions`() = runBlocking<Unit> {
        val (alice, bob, _) = group()
        announceFirstKey(alice, bob)
        val inboxKey = alice.keys().single()
        assertEquals(InboxKeyState.ANNOUNCED, inboxKey.state)

        // Add a completed reply session under the same group as another completed session present on disk.
        assertNotNull(GroupInboxManager.receive(alice.db, mailTo(inboxKey.publicKey, "Trigger check"), alice.publicKey))
        val conversation = alice.db.groupInboxDao().getMessages(harness.roomId).single().conversationId
        val reply = InboxReplies.propose(alice.db, alice.room(), alice.publicKey, conversation, "Ack")
        harness.pump()
        FrostSigningManager.approve(bob.db, bob.room(), reply.id, bob.publicKey)
        harness.pump()
        assertEquals(FrostSigningStage.COMPLETE, alice.db.frostSigningSessionDao().getSessionById(reply.id, alice.publicKey)?.stage)

        val beforeUpdatedAt = alice.db.groupSignedEventDao().getByKind(InboxAnnouncement.KEY_KIND).associate { it.id to it.updatedAt }
        assertTrue(beforeUpdatedAt.isNotEmpty())

        val emissions = Channel<List<GroupSignedEvent>>(Channel.UNLIMITED)
        val watcher = launch {
            alice.db.groupSignedEventDao().observeByKind(InboxAnnouncement.KEY_KIND).collect { emissions.send(it) }
        }
        val observerJob = launch(Dispatchers.Default) {
            GovernanceFollowThrough.observe(alice.db, KeyPair(alice.secret), alice.secret)
        }

        try {
            // Wait for the initial Room emission and initial GovernanceFollowThrough.observe pass.
            withTimeout(2_000) { emissions.receive() }
            delay(300)
            while (emissions.tryReceive().isSuccess) {
                // drain any startup emission before asserting steadiness
            }

            // Drive InboxRotation.pass and InboxFollowThrough.resumeCompleted directly while observe() runs.
            InboxRotation.pass(alice.db, alice.publicKey, alice.secret)
            InboxFollowThrough.resumeCompleted(alice.db, alice.publicKey)

            assertNull(
                withTimeoutOrNull(500) { emissions.receive() },
                "GovernanceFollowThrough.observe + InboxFollowThrough must not re-emit GroupSignedEvent rows in a loop"
            )
            val afterUpdatedAt = alice.db.groupSignedEventDao().getByKind(InboxAnnouncement.KEY_KIND).associate { it.id to it.updatedAt }
            assertEquals(beforeUpdatedAt, afterUpdatedAt)
        } finally {
            observerJob.cancelAndJoin()
            watcher.cancelAndJoin()
        }
    }
}
