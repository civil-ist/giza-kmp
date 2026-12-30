package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.repository.DatabaseGroupDmRepository
import mobi.giza.compose.network.dto.RelayDTO
import mobi.giza.compose.network.relays.EventPublishTransport
import mobi.giza.compose.network.relays.NostrPublishResult
import mobi.giza.compose.network.sockets.NostrIncomingMessage
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.groupdm.AdminSeal
import mobi.giza.compose.nostr.groupdm.EcdhPurpose
import mobi.giza.compose.nostr.groupdm.GroupDmManifest
import mobi.giza.compose.nostr.groupdm.GroupDmSeal
import mobi.giza.compose.repository.GroupDmRepository
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.repository.model.GroupDmOutgoingState

/**
 * Phase 9 of docs/group-threshold-ecdh.md: the group writing to someone. A proposed by A and
 * signed by B reaches the recipient as stock NIP-17, every admin sees it as outgoing, and every
 * way a proposal could say something other than what the signers read is declined.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupDmSendJvmTest {
    private val net = GroupDmNetwork(n = 4, t = 2)
    private val a get() = net.devices[0]
    private val b get() = net.devices[1]
    private val c get() = net.devices[2]
    private val d get() = net.devices[3]

    private val recipient = KeyPair()
    private val other = KeyPair()
    private val r get() = recipient.pubKey.toHexKey()
    private val r2 get() = other.pubKey.toHexKey()

    @BeforeTest
    fun setUp() = runBlocking {
        net.admins = net.members.take(3).toSet()
        net.install()
        net.all()
        net.openMessages()
        // What every admin's device holds of the people it writes to: their profile, and R's 10050.
        listOf(recipient, other).forEach { person ->
            val profile = NostrSignerSync(person).sign<Event>(1_700_000_000, 0, emptyArray(), """{"name":"someone"}""")
            net.devices.forEach { it.db.nostrEventDao().upsert(rowOf(profile)) }
        }
        val inbox = NostrSignerSync(recipient).sign<Event>(1_700_000_000, 10050, arrayOf(arrayOf("relay", "wss://r.example")), "")
        net.devices.forEach { it.db.nostrEventDao().upsert(rowOf(inbox)) }
    }

    @AfterTest
    fun tearDown() {
        net.close()
    }

    private fun rowOf(e: Event) = NostrEvent(id = e.id, pubKey = e.pubKey, kind = e.kind, tags = e.tags, content = e.content, sig = e.sig, createdAt = Instant.fromEpochSeconds(e.createdAt))

    private suspend fun send(to: List<HexKey>, text: String) = GroupDmSender.send(a.db, a.room, a.publicKey, a.privateKey, to, text)

    /** Sends, letting the admins compute any key it waits on first. */
    private suspend fun sendWhenReady(to: List<HexKey>, text: String): String {
        var outcome = send(to, text)
        if (outcome is GroupDmSender.Outcome.Preparing) {
            net.pump()
            outcome = send(to, text)
        }
        return assertIs<GroupDmSender.Outcome.Proposed>(outcome).sessionId
    }

    private class Transport(private val accepted: Boolean = true) : EventPublishTransport {
        val sent = CopyOnWriteArrayList<Pair<NostrEvent, Set<String>>>()
        override suspend fun publishEvent(nostrEvent: NostrEvent, relays: Set<RelayDTO>): Flow<NostrPublishResult> {
            sent += nostrEvent to relays.map { it.url }.toSet()
            return flowOf(*relays.map { NostrPublishResult(result = NostrIncomingMessage.OkMessage(eventId = nostrEvent.id, success = accepted), relayUrl = it.url) }.toTypedArray())
        }
    }

    private suspend fun publisherRow(nextAttemptAt: Instant? = null): GroupDmOutbound {
        val wrap = NostrSignerSync(KeyPair()).sign<Event>(1_700_000_000, 1059, emptyArray(), "refused")
        return GroupDmOutbound(
            signingSessionId = "publisher-retry",
            sealId = "1".repeat(64),
            chatRoomId = net.roomId,
            recipient = r,
            relays = "wss://refusal.example",
            wrapJson = wrap.toJson(),
            nextAttemptAt = nextAttemptAt,
        ).also { a.db.groupDmDao().insertOutbound(it) }
    }

    private class PublisherRepository(
        initial: GroupDmOutbound,
        delegate: GroupDmRepository,
    ) : GroupDmRepository by delegate {
        val rows = MutableStateFlow(listOf(initial))
        override fun observeOwed(): Flow<List<GroupDmOutbound>> = rows
        override suspend fun markAttempt(outbound: GroupDmOutbound, next: Instant) {
            rows.value = rows.value.map {
                if (it.sealId == outbound.sealId) it.copy(attempts = it.attempts + 1, nextAttemptAt = next) else it
            }
        }
        override suspend fun markPublished(outbound: GroupDmOutbound, at: Instant) {
            rows.value = rows.value.filterNot { it.sealId == outbound.sealId }
        }
    }

    @Test
    fun `publisher refusals back off for one two and four minutes`() = runTest {
        val row = publisherRow()
        val transport = Transport(accepted = false)
        val repository = PublisherRepository(row, DatabaseGroupDmRepository(a.db))
        var current = Clock.System.now()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            GroupDmPublisher(repository, transport, now = { current }).run()
        }
        runCurrent()
        assertEquals(1, transport.sent.size, "the first refusal is immediate")
        assertEquals(1, repository.rows.value.single().attempts)
        assertEquals(current + 1.minutes, repository.rows.value.single().nextAttemptAt)

        current += 59.seconds
        advanceTimeBy(59.seconds)
        runCurrent()
        assertEquals(1, transport.sent.size)
        current += 1.seconds
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(2, transport.sent.size)
        assertEquals(current + 2.minutes, repository.rows.value.single().nextAttemptAt)

        current += 119.seconds
        advanceTimeBy(119.seconds)
        runCurrent()
        assertEquals(2, transport.sent.size)
        current += 1.seconds
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(3, transport.sent.size)
        assertEquals(current + 4.minutes, repository.rows.value.single().nextAttemptAt)

        current += 239.seconds
        advanceTimeBy(239.seconds)
        runCurrent()
        assertEquals(3, transport.sent.size)
        current += 1.seconds
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(4, transport.sent.size)
    }

    @Test
    fun `publisher waits for a persisted future retry after restart`() = runTest {
        var current = Clock.System.now()
        val row = publisherRow(nextAttemptAt = current + 1.minutes)
        val transport = Transport(accepted = false)
        val repository = PublisherRepository(row, DatabaseGroupDmRepository(a.db))
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            GroupDmPublisher(repository, transport, now = { current }).run()
        }
        runCurrent()
        assertTrue(transport.sent.isEmpty())

        current += 59.seconds
        advanceTimeBy(59.seconds)
        runCurrent()
        assertTrue(transport.sent.isEmpty())
        current += 1.seconds
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(1, transport.sent.size)
        assertEquals(1, repository.rows.value.single().attempts)
    }

    @Test
    fun `publisher interrupts a thirty-minute backoff to send a newly queued five-minute message immediately`() = runTest {
        var current = Clock.System.now()
        val slow = publisherRow(nextAttemptAt = current + 30.minutes).copy(attempts = 5)
        a.db.groupDmDao().upsertOutbound(slow)
        val transport = Transport(accepted = true)
        val repository = PublisherRepository(slow, DatabaseGroupDmRepository(a.db))
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            GroupDmPublisher(repository, transport, now = { current }).run()
        }
        runCurrent()
        assertTrue(transport.sent.isEmpty(), "slow row is in 30-minute backoff")

        current += 1.minutes
        advanceTimeBy(1.minutes)
        runCurrent()
        assertTrue(transport.sent.isEmpty())

        val urgentWrap = NostrSignerSync(KeyPair()).sign<Event>(
            current.epochSeconds,
            1059,
            arrayOf(arrayOf("expiration", (current + 5.minutes).epochSeconds.toString())),
            "urgent five minute dm",
        )
        val urgent = GroupDmOutbound(
            signingSessionId = "publisher-urgent",
            sealId = "2".repeat(64),
            chatRoomId = net.roomId,
            recipient = r,
            relays = "wss://urgent.example",
            wrapJson = urgentWrap.toJson(),
            nextAttemptAt = null,
        ).also { a.db.groupDmDao().insertOutbound(it) }
        repository.rows.value = repository.rows.value + urgent
        runCurrent()

        assertEquals(1, transport.sent.size, "urgent message must not wait for 30-minute backoff")
        assertEquals(urgentWrap.id, transport.sent.single().first.id)
        val remainingSlow = repository.rows.value.single()
        assertEquals(slow.sealId, remainingSlow.sealId)
        assertEquals(5, remainingSlow.attempts)
        assertEquals(slow.nextAttemptAt, remainingSlow.nextAttemptAt)
    }

    @Test
    fun `a message proposed by A and signed by B reaches the recipient as stock NIP-17`(): Unit = runBlocking {
        assertIs<GroupDmSender.Outcome.Preparing>(send(listOf(r), "hello from the group"), "the admins compute R's key first")
        net.pump()
        val sessionId = sendWhenReady(listOf(r), "hello from the group")
        net.pump()
        FrostSigningManager.approve(b.db, b.room, sessionId, b.publicKey)
        net.pump()
        assertEquals(FrostSigningStage.COMPLETE, a.db.frostSigningSessionDao().getSessionById(sessionId, a.publicKey)?.stage)

        // The proposer wrapped it, ordinary NIP-59, and owes it to R's relays.
        val owed = a.db.groupDmDao().getOutbound(sessionId).single()
        val wrap = Event.fromJson(assertNotNull(owed.wrapJson)) as GiftWrapEvent
        val opened = assertNotNull(wrap.unwrapAndUnsealOrNull(NostrSignerInternal(recipient)), "a stock client opens it")
        assertEquals("hello from the group", opened.content)
        assertEquals(net.roomId, opened.pubKey)

        val transport = Transport()
        assertTrue(GroupDmPublisher(DatabaseGroupDmRepository(a.db), transport).publish(owed))
        assertTrue("wss://r.example/" in transport.sent.single().second)

        // C did not sign, and sees it as outgoing.
        val onC = assertNotNull(c.db.groupDmDao().getMessageBySigningSession(sessionId))
        assertTrue(onC.outgoing)
        assertEquals("hello from the group", Event.fromJson(onC.rumorJson).content)
        val lineOnA = DatabaseGroupDmRepository(a.db).observeConversation(net.roomId, onC.conversationId).first().single()
        assertEquals(GroupDmOutgoingState.SENT, lineOnA.outgoingState)

        // A recipient written to before needs no round: the next message is proposed at once.
        val roundsBefore = a.db.groupDmDao().getAllOpenRounds().size
        assertIs<GroupDmSender.Outcome.Proposed>(send(listOf(r), "and again"))
        assertEquals(roundsBefore, a.db.groupDmDao().getAllOpenRounds().size)

        // R can answer: the reply opens on the admins' devices like any message to the group.
        val reply = GiftWrapEvent.create(
            com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent.create(
                Event("", r, 1_700_000_100, 14, arrayOf(arrayOf("p", net.roomId)), "thanks", ""), net.roomId, NostrSignerInternal(recipient)
            ),
            net.roomId,
        )
        net.receive(reply, a, b)
        net.pump(between = listOf(a, b))
        assertTrue(a.db.groupDmDao().getMessages(net.roomId).any { Event.fromJson(it.rumorJson).content == "thanks" })
    }

    @Test
    fun `send again wraps from any signer's device`(): Unit = runBlocking {
        send(listOf(r), "x"); net.pump()
        val sessionId = sendWhenReady(listOf(r), "x")
        net.pump()
        FrostSigningManager.approve(b.db, b.room, sessionId, b.publicKey)
        net.pump()
        val onB = b.db.groupDmDao().getOutbound(sessionId).single()
        assertNull(onB.wrapJson, "only the proposer wraps on its own")
        assertTrue(GroupDmSender.sendAgain(b.db, sessionId))
        val wrap = Event.fromJson(assertNotNull(b.db.groupDmDao().getOutbound(sessionId).single().wrapJson)) as GiftWrapEvent
        assertEquals("x", wrap.unwrapAndUnsealOrNull(NostrSignerInternal(recipient))?.content)
    }

    // --- every refusal on its own

    /** The keys for R and R2, computed honestly first, so a dishonest seal is the only thing wrong. */
    private suspend fun keysReady() {
        send(listOf(r, r2), "warm up"); net.pump()
        listOf(a, b).forEach { device ->
            assertNotNull(device.db.groupDmDao().getConversationKey(net.roomId, r))
            assertNotNull(device.db.groupDmDao().getConversationKey(net.roomId, r2))
        }
    }

    private suspend fun keyOf(recipient: HexKey) = a.db.groupDmDao().getConversationKey(net.roomId, recipient)!!.conversationKey.hexToByteArray()

    private suspend fun evidenceOf(person: KeyPair): Event = NostrSignerSync(person).sign(1_700_000_000, 0, emptyArray(), "{}")

    private val now get() = Clock.System.now().epochSeconds

    private fun rumorTo(vararg to: HexKey, text: String = "the words") =
        GroupDmSeal.rumor(net.roomId, now, 14, to.map { arrayOf("p", it) }.toTypedArray(), text)

    /** A proposal from A, built by hand, sealed to the other admins as A's device would. */
    private suspend fun proposeRaw(seals: List<EventTemplate<Event>>, manifest: GroupDmManifest, slotsFor: List<GroupDmNetwork.Device> = listOf(b, c)): String {
        val sealed = AdminSeal.seal(manifest.encode(), ChillDkgRitualManager.deriveHostSecretKey(a.privateKey), slotsFor.map { net.hostKeys[it.index] })
        return FrostSigningManager.proposeSigningBatch(a.db, a.room, a.publicKey, seals, proposalTags = manifest.toTags(sealed)).id
    }

    private suspend fun assertDeclinedBy(device: GroupDmNetwork.Device, sessionId: String, reason: String = GroupDmRefusal.REASON) {
        net.pump(between = listOf(a, device))
        val session = assertNotNull(device.db.frostSigningSessionDao().getSessionById(sessionId, device.publicKey), "filed on $device")
        assertNotNull(session.signDeclinedAt, "declined on $device")
        assertNull(device.db.groupDmDao().getMessageBySigningSession(sessionId), "and not filed as the group's")
        val declines = a.db.frostSigningSessionDao().getMessagesByKind(sessionId, a.publicKey, FrostSigningEvents.DECLINE)
        assertTrue(declines.any { it.signerPublicKey == device.publicKey }, "the proposer's device shows the decline")
        val sent = net.outbox(device, listOf(FrostSigningEvents.DECLINE)).map { it.content }
        assertTrue(reason in sent, "said with its reason: $sent")
    }

    private fun manifestOf(vararg people: Pair<HexKey, Event>) = GroupDmManifest(people.map { GroupDmManifest.Seal(it.first, it.second) }, null)

    @Test
    fun `seals that say different things to different people are declined`(): Unit = runBlocking {
        keysReady()
        val one = rumorTo(r, r2, text = "the truth")
        val two = rumorTo(r, r2, text = "something else")
        val id = proposeRaw(
            listOf(GroupDmSeal.build(one, keyOf(r), now - 60), GroupDmSeal.build(two, keyOf(r2), now - 60)),
            manifestOf(r to evidenceOf(recipient), r2 to evidenceOf(other)),
        )
        assertDeclinedBy(b, id)
    }

    @Test
    fun `a seal to the wrong key is declined`(): Unit = runBlocking {
        keysReady()
        val rumor = rumorTo(r)
        val id = proposeRaw(listOf(GroupDmSeal.build(rumor, keyOf(r2), now - 60)), manifestOf(r to evidenceOf(recipient)))
        assertDeclinedBy(b, id)
    }

    @Test
    fun `a message naming a recipient the manifest does not is declined`(): Unit = runBlocking {
        keysReady()
        val rumor = rumorTo(r, r2)
        val id = proposeRaw(listOf(GroupDmSeal.build(rumor, keyOf(r), now - 60)), manifestOf(r to evidenceOf(recipient)))
        assertDeclinedBy(b, id)
    }

    @Test
    fun `forged evidence is declined`(): Unit = runBlocking {
        keysReady()
        val rumor = rumorTo(r)
        val id = proposeRaw(listOf(GroupDmSeal.build(rumor, keyOf(r), now - 60)), manifestOf(r to evidenceOf(KeyPair())))
        assertDeclinedBy(b, id)
    }

    @Test
    fun `a blank message is declined`(): Unit = runBlocking {
        keysReady()
        val rumor = rumorTo(r, text = "   ")
        val id = proposeRaw(listOf(GroupDmSeal.build(rumor, keyOf(r), now - 60)), manifestOf(r to evidenceOf(recipient)))
        assertDeclinedBy(b, id)
    }

    @Test
    fun `a seal with tags is declined`(): Unit = runBlocking {
        keysReady()
        val honest = GroupDmSeal.build(rumorTo(r), keyOf(r), now - 60)
        val tagged = EventTemplate<Event>(honest.createdAt, honest.kind, arrayOf(arrayOf("expiration", "${now + 99}")), honest.content)
        val id = proposeRaw(listOf(tagged), manifestOf(r to evidenceOf(recipient)))
        assertDeclinedBy(b, id)
    }

    @Test
    fun `a signer outside the current admins declines, and reads it only as a private message from the group`(): Unit = runBlocking {
        keysReady()
        val id = proposeRaw(listOf(GroupDmSeal.build(rumorTo(r), keyOf(r), now - 60)), manifestOf(r to evidenceOf(recipient)))
        assertDeclinedBy(d, id, GroupDmRefusal.CANNOT_READ)
        val item = d.db.frostSigningSessionDao().getItems(id, d.publicKey).single()
        assertEquals("A private message from the group", ProposedEvent.summarize(Event.fromJson(item.unsignedEventJson)).label)
        assertEquals(emptyList(), d.db.groupDmDao().getMessages(net.roomId), "and learns nothing more")
    }

    @Test
    fun `a manifest reply must exactly match the rumor reply tag`(): Unit = runBlocking {
        keysReady()
        val expected = "8".repeat(64)
        val other = "9".repeat(64)
        val mismatched = GroupDmSeal.rumor(
            net.roomId, now, 14,
            arrayOf(arrayOf("p", r), arrayOf("e", other, "", "reply")),
            "reply mismatch",
        )
        val manifest = GroupDmManifest(listOf(GroupDmManifest.Seal(r, evidenceOf(recipient))), expected)
        val declined = proposeRaw(listOf(GroupDmSeal.build(mismatched, keyOf(r), now - 60)), manifest)
        assertDeclinedBy(b, declined)

        val matching = GroupDmSeal.rumor(
            net.roomId, now, 14,
            arrayOf(arrayOf("p", r), arrayOf("e", expected, "", "reply")),
            "reply match",
        )
        val accepted = proposeRaw(listOf(GroupDmSeal.build(matching, keyOf(r), now - 60)), manifest)
        net.pump(between = listOf(a, b))
        assertNull(b.db.frostSigningSessionDao().getSessionById(accepted, b.publicKey)!!.signDeclinedAt)
    }

    @Test
    fun `a far future rumor timestamp is declined even when its seal time is valid`(): Unit = runBlocking {
        keysReady()
        val future = GroupDmSeal.rumor(net.roomId, now + 3_600, 14, arrayOf(arrayOf("p", r)), "future")
        val id = proposeRaw(listOf(GroupDmSeal.build(future, keyOf(r), now - 60)), manifestOf(r to evidenceOf(recipient)))
        assertDeclinedBy(b, id)
    }

    @Test
    fun `an honest message is put to the signer, who sees its words`(): Unit = runBlocking {
        keysReady()
        val id = proposeRaw(listOf(GroupDmSeal.build(rumorTo(r, text = "fine"), keyOf(r), now - 60)), manifestOf(r to evidenceOf(recipient)))
        net.pump(between = listOf(a, b))
        val session = assertNotNull(b.db.frostSigningSessionDao().getSessionById(id, b.publicKey))
        assertNull(session.signDeclinedAt)
        assertTrue(FrostSigningManager.isAwaitingApproval(session, b.db.frostSigningSessionDao().getItems(id, b.publicKey)))
        assertEquals("fine", Event.fromJson(assertNotNull(b.db.groupDmDao().getMessageBySigningSession(id)).rumorJson).content)
    }

    @Test
    fun `completed recovery keeps the original group DM wrap and publish state`(): Unit = runBlocking {
        send(listOf(r), "stable wrap"); net.pump()
        val sessionId = sendWhenReady(listOf(r), "stable wrap")
        net.pump()
        FrostSigningManager.approve(b.db, b.room, sessionId, b.publicKey)
        net.pump()
        a.db.groupDmDao().markPublished(sessionId, a.db.groupDmDao().getOutbound(sessionId).single().sealId, Clock.System.now())
        val before = a.db.groupDmDao().getOutbound(sessionId).single()
        assertNotNull(before.wrapJson)

        repeat(2) { FrostSigningManager.resumeCompleted(a.db, a.publicKey) }

        assertEquals(before, a.db.groupDmDao().getOutbound(sessionId).single())
    }
}
