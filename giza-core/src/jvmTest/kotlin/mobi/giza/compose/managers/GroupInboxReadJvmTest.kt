package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import fr.acinq.bitcoin.Crypto
import java.math.BigInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.dao.GroupInboxWrapLimits
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.GroupInboxWrap
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.nostr.inbox.InboxAnnouncement
import mobi.giza.compose.nostr.inbox.InboxConversation
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.nostr.inbox.InboxWire
import mobi.giza.compose.nostr.inbox.InboxWrap

/**
 * Reading the group's inbox (docs/group-inbox.md, Phase 6): mail a stranger writes to the group
 * opens on every admin's device and on no other, whatever the stranger's app does with the
 * announced key, and what nobody can open is counted rather than lost.
 */
class GroupInboxReadJvmTest {
    private val harness = GroupInboxHarness(watchers = listOf("dineo"))
    private val zola = KeyPair(Crypto.sha256("zola, who writes to the group".encodeToByteArray()))
    private val zolaKey = zola.pubKey.toHexKey()

    @AfterTest
    fun close() = harness.close()

    private suspend fun group() = listOf("alice", "bob", "carol", "dineo").map { harness.device(it) }

    private suspend fun keyed(): List<GroupInboxHarness.Device> {
        val devices = group()
        val alice = devices[0]
        InboxKeyRitualManager.propose(alice.db, alice.room(), alice.publicKey, alice.secret)
        harness.pump()
        return devices
    }

    private fun rumor(text: String, createdAt: Long = 1_700_000_000L, extraTags: Array<Array<String>> = emptyArray()): Event = RumorAssembler.assembleRumor(
        pubKey = zolaKey,
        ev = EventTemplate<Event>(createdAt, 14, arrayOf(arrayOf("p", harness.roomId)) + extraTags, text),
    )

    /** A stock NIP-17 seal from Zola's identity, to [toKey]. */
    private fun seal(message: Event, toKey: HexKey): Event = NostrSignerSync(zola).sign<SealEvent>(
        1_700_000_000L, 13, emptyArray(),
        InboxWire.encrypt(InboxSeal.rumorJson(message), InboxWire.conversationKey(zola.privKey!!, toKey)),
    )

    private suspend fun GroupInboxHarness.Device.inboxKey(): HexKey = keys().first().publicKey

    private suspend fun GroupInboxHarness.Device.receive(wrap: Event) = GroupInboxManager.receive(db, wrap, publicKey)

    private fun Event.withSignature(signature: String) = Event(id, pubKey, createdAt, kind, tags, content, signature)

    @Test
    fun `mail written to the group opens on every admin's device and on nobody else's`() = runBlocking<Unit> {
        val (alice, bob, carol, dineo) = keyed()
        val e = alice.inboxKey()
        val message = rumor("Can I join the reading group?")
        val wrap = InboxWrap.wrap(seal(message, e), harness.roomId, e)

        listOf(alice, bob, carol).forEach { admin ->
            val filed = assertNotNull(admin.receive(wrap), "${admin.name} opens it")
            assertEquals(message.id, filed.rumorId)
            assertEquals(zolaKey, filed.senderPublicKey)
            assertFalse(filed.outgoing)
            assertEquals(listOf(zolaKey), filed.participantList())
            assertEquals(InboxConversation.idOf(listOf(zolaKey)), filed.conversationId)
            assertEquals("Can I join the reading group?", Event.fromJson(filed.rumorJson).content)
        }
        assertNull(dineo.receive(wrap), "a member who is not an admin holds nothing to open it with")
        assertEquals(emptyList(), dineo.db.groupInboxDao().getMessages(harness.roomId))
    }

    @Test
    fun `a wrap tagged with the inbox key rather than the group still arrives`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        // quartz's own builder tags the key it encrypts to: what an app that knows only the
        // announcement, and not #2361, sends.
        val wrap = GiftWrapEvent.create(event = seal(rumor("Tagged to the key"), e), recipientPubKey = e)
        assertEquals("Tagged to the key", Event.fromJson(assertNotNull(alice.receive(wrap)).rumorJson).content)
    }

    @Test
    fun `a wrap with an invalid outer signature is not stored`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val valid = InboxWrap.wrap(seal(rumor("Forged wrap"), e), harness.roomId, e)
        val invalid = valid.withSignature("0".repeat(128))

        assertNull(alice.receive(invalid))
        assertNull(alice.db.groupInboxDao().getWrap(invalid.id))
        assertEquals(emptyList(), alice.db.groupInboxDao().getMessages(harness.roomId))
    }

    @Test
    fun `mail to the group's npub, which nobody can open, is counted and kept`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val legacy = InboxWrap.wrap(seal(rumor("From an app with no NIP-4E"), harness.roomId), harness.roomId, harness.roomId)

        assertNull(alice.receive(legacy))
        assertEquals(1, alice.db.groupInboxDao().observeUnopenedCount(harness.roomId).first())
        assertNotNull(alice.db.groupInboxDao().getWrap(legacy.id), "kept in the ledger")
        assertEquals(emptyList(), alice.db.groupInboxDao().getMessages(harness.roomId))
    }

    @Test
    fun `one rumor in two wraps is one message, and a repeat changes nothing`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val message = rumor("Sent twice")
        val first = InboxWrap.wrap(seal(message, e), harness.roomId, e)
        val second = InboxWrap.wrap(seal(message, e), harness.roomId, e)

        assertNotNull(alice.receive(first))
        assertNull(alice.receive(first), "the same wrap again is not news")
        alice.receive(second)
        assertEquals(listOf(message.id), alice.db.groupInboxDao().getMessages(harness.roomId).map { it.rumorId })
        assertEquals(1, alice.db.groupInboxDao().observeUnreadCount(harness.roomId).first())
    }

    @Test
    fun `a duplicate wrap is blanked at opening and both wraps are blank at expiry`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val dao = alice.db.groupInboxDao()
        val now = Clock.System.now().epochSeconds
        val expiresAt = now + 60
        val message = rumor(
            "Sent twice before expiring",
            createdAt = now - 1,
            extraTags = arrayOf(arrayOf("expiration", expiresAt.toString())),
        )
        val first = InboxWrap.wrap(seal(message, e), harness.roomId, e)
        val second = InboxWrap.wrap(seal(message, e), harness.roomId, e)

        assertNotNull(alice.receive(first))
        alice.receive(second)
        assertTrue(dao.getWrap(first.id)!!.wrapJson.isNotEmpty(), "the live message's first wrap awaits expiry")
        assertEquals("", dao.getWrap(second.id)?.wrapJson, "the duplicate is erased as soon as it opens")
        assertEquals(0, dao.getWrap(second.id)?.openedGeneration)

        alice.db.disappearingDao().sweepGroupInboxMessages(Instant.fromEpochSeconds(expiresAt))
        assertEquals(emptyList(), dao.getMessages(harness.roomId))
        assertEquals("", dao.getWrap(first.id)?.wrapJson)
        assertEquals("", dao.getWrap(second.id)?.wrapJson)
    }

    @Test
    fun `mail to a retired key still opens`() = runBlocking<Unit> {
        val (alice, bob, _, _) = keyed()
        val old = alice.inboxKey()
        InboxKeyRitualManager.propose(bob.db, bob.room(), bob.publicKey, bob.secret)
        harness.pump()
        assertEquals(2, alice.keys().size)

        val late = InboxWrap.wrap(seal(rumor("Written from an old 10044"), old), harness.roomId, old)
        assertEquals(0, assertNotNull(alice.receive(late)).generation)
    }

    @Test
    fun `mail filed while this device lacked the key opens once it has it`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val held = alice.keys().single()
        val wrap = InboxWrap.wrap(seal(rumor("Written before the key reached this device"), held.publicKey), harness.roomId, held.publicKey)

        // As though the key were still on its way here, with an older one held: the newer
        // generation's secret is missing, so the wrap goes into the ledger unopened.
        alice.db.inboxKeyDao().upsertKey(held.copy(generation = 7, publicKey = "f".repeat(64), secretKey = "11".repeat(32)))
        alice.db.inboxKeyDao().upsertKey(held.copy(secretKey = null))
        assertNull(alice.receive(wrap))
        assertEquals(1, alice.db.groupInboxDao().observeUnopenedCount(harness.roomId).first())
        val pending = assertNotNull(alice.db.groupInboxDao().getWrap(wrap.id))
        assertNull(alice.receive(wrap), "pending redelivery does not retry or replace the row")
        assertEquals(pending, alice.db.groupInboxDao().getWrap(wrap.id))

        // The key arrives -- a ceremony finishing runs exactly this. Redelivery is still a no-op.
        alice.db.inboxKeyDao().upsertKey(held)
        assertNull(alice.receive(wrap))
        assertEquals(1, alice.db.groupInboxDao().observeUnopenedCount(harness.roomId).first())
        assertEquals(1, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey))
        assertEquals(0, alice.db.groupInboxDao().observeUnopenedCount(harness.roomId).first())
        assertEquals(listOf("Written before the key reached this device"), alice.db.groupInboxDao().getMessages(harness.roomId).map { Event.fromJson(it.rumorJson).content })
    }

    @Test
    fun `bad seals and authors are terminal but an unknown sender key remains recoverable`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val dao = alice.db.groupInboxDao()

        suspend fun assertTerminal(wrap: Event) {
            assertNull(alice.receive(wrap))
            val row = assertNotNull(dao.getWrap(wrap.id))
            assertEquals(GroupInboxWrap.TERMINAL_INVALID, row.openedGeneration)
            assertEquals("", row.wrapJson)
        }

        val badSignature = seal(rumor("Bad seal signature"), e).withSignature("0".repeat(128))
        assertTerminal(InboxWrap.wrap(badSignature, harness.roomId, e))

        val other = KeyPair(Crypto.sha256("not Zola".encodeToByteArray()))
        val forged = RumorAssembler.assembleRumor<Event>(
            pubKey = other.pubKey.toHexKey(),
            ev = EventTemplate(1_700_000_000L, 14, arrayOf(arrayOf("p", harness.roomId)), "Wrong author"),
        )
        val badAuthor = NostrSignerSync(zola).sign<SealEvent>(
            1_700_000_000L, 13, emptyArray(),
            InboxWire.encrypt(InboxSeal.rumorJson(forged), InboxWire.conversationKey(zola.privKey!!, e)),
        )
        assertTerminal(InboxWrap.wrap(badAuthor, harness.roomId, e))
        assertEquals(0, dao.observeUnopenedCount(harness.roomId).first())
        assertEquals(0, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey))

        val senderEncryption = KeyPair(Crypto.sha256("Zola's separate encryption key".encodeToByteArray()))
        val senderEncryptionKey = senderEncryption.pubKey.toHexKey()
        val waitingMessage = rumor("Readable after the announcement")
        val waitingSeal = NostrSignerSync(zola).sign<SealEvent>(
            1_700_000_001L, 13, emptyArray(),
            InboxWire.encrypt(
                InboxSeal.rumorJson(waitingMessage),
                InboxWire.conversationKey(senderEncryption.privKey!!, e),
            ),
        )
        val waitingWrap = InboxWrap.wrap(waitingSeal, harness.roomId, e)
        assertNull(alice.receive(waitingWrap))
        assertNull(assertNotNull(dao.getWrap(waitingWrap.id)).openedGeneration)
        assertEquals(1, dao.observeUnopenedCount(harness.roomId).first())

        val announcement = NostrSignerSync(zola).sign(
            InboxAnnouncement.keyTemplate(senderEncryptionKey, 1_700_000_002L),
        )
        alice.db.nostrEventDao().upsert(assertNotNull(NostrEvent.fromEvent(announcement)))
        assertEquals(1, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey))
        assertEquals(0, dao.observeUnopenedCount(harness.roomId).first())
        assertEquals(
            listOf("Readable after the announcement"),
            dao.getMessages(harness.roomId).map { Event.fromJson(it.rumorJson).content },
        )
    }

    @Test
    fun `an authenticated non-seal is terminal but undecryptable mail remains recoverable`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val dao = alice.db.groupInboxDao()
        val notSeal = NostrSignerSync(zola).sign<Event>(
            1_700_000_000L, 14, emptyArray(), "authenticated, but not a seal",
        )
        val invalid = InboxWrap.wrap(notSeal, harness.roomId, e)

        assertNull(alice.receive(invalid))
        val terminal = assertNotNull(dao.getWrap(invalid.id))
        assertEquals(GroupInboxWrap.TERMINAL_INVALID, terminal.openedGeneration)
        assertEquals("", terminal.wrapJson)

        val waiting = InboxWrap.wrap(seal(rumor("Still waiting for a key"), e), harness.roomId, harness.roomId)
        assertNull(alice.receive(waiting))
        assertNull(assertNotNull(dao.getWrap(waiting.id)).openedGeneration)
        assertEquals(0, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey))
        assertNull(assertNotNull(dao.getWrap(waiting.id)).openedGeneration)
        assertEquals(1, dao.observeUnopenedCount(harness.roomId).first())
    }

    @Test
    fun `reopen crosses batches and retires a malformed legacy row`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val dao = alice.db.groupInboxDao()
        val now = Clock.System.now()
        val unknown = (0..GroupInboxManager.REOPEN_BATCH_SIZE).map { index ->
            InboxWrap.wrap(
                seal(rumor("Unknown key $index"), harness.roomId),
                harness.roomId,
                harness.roomId,
            )
        }
        val known = InboxWrap.wrap(seal(rumor("Known key"), e), harness.roomId, e)
        // The greatest of 33 ids is beyond the first 32-row batch regardless of random id values.
        val malformedId = unknown.maxBy { it.id }.id

        (unknown + known).forEach { wrap ->
            assertTrue(
                dao.insertWrapRow(
                    GroupInboxWrap(
                        id = wrap.id,
                        chatRoomId = harness.roomId,
                        wrapJson = if (wrap.id == malformedId) "not json" else wrap.toJson(),
                        wrapCreatedAt = wrap.createdAt,
                        receivedAt = now,
                    ),
                ) > 0,
            )
        }

        assertEquals(1, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey, now = now))
        val malformed = assertNotNull(dao.getWrap(malformedId))
        assertEquals(GroupInboxWrap.TERMINAL_INVALID, malformed.openedGeneration)
        assertEquals("", malformed.wrapJson)
        assertEquals(unknown.size - 1, dao.observeUnopenedCount(harness.roomId).first())
        assertTrue(unknown.filterNot { it.id == malformedId }.all { dao.getWrap(it.id)?.openedGeneration == null })
        assertEquals(listOf("Known key"), dao.getMessages(harness.roomId).map { Event.fromJson(it.rumorJson).content })
    }

    @Test
    fun `reopen reads every 32 row batch beyond 512 and opens the recoverable wrap`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val dao = alice.db.groupInboxDao()
        val now = Clock.System.now()
        val known = InboxWrap.wrap(seal(rumor("Recoverable after 512", 1_700_000_099L), e), harness.roomId, e)
        val knownNumber = BigInteger(known.id, 16)
        assertTrue(knownNumber > BigInteger.valueOf(512))
        val first = knownNumber.subtract(BigInteger.valueOf(512))
        val malformedIds = (0 until 512).map { offset ->
            first.add(BigInteger.valueOf(offset.toLong())).toString(16).padStart(64, '0')
        }

        malformedIds.forEach { id ->
            assertTrue(
                dao.insertWrapRow(
                    GroupInboxWrap(id, harness.roomId, "not json", now.epochSeconds, receivedAt = now),
                ) > 0,
            )
        }
        assertTrue(
            dao.insertWrapRow(
                GroupInboxWrap(known.id, harness.roomId, known.toJson(), known.createdAt, receivedAt = now),
            ) > 0,
        )

        assertEquals(1, GroupInboxManager.reopen(alice.db, harness.roomId, alice.publicKey, now = now))
        assertEquals(0, dao.getUnopenedWraps(harness.roomId).size)
        assertEquals("", dao.getWrap(malformedIds.first())?.wrapJson)
        assertEquals("", dao.getWrap(malformedIds.last())?.wrapJson)
        assertEquals(0, dao.getWrap(known.id)?.openedGeneration)
        assertEquals(listOf("Recoverable after 512"), dao.getMessages(harness.roomId).map { Event.fromJson(it.rumorJson).content })
    }

    @Test
    fun `a nonexpiring flood evicts the oldest wraps and messages deterministically`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        val dao = alice.db.groupInboxDao()
        val limits = GroupInboxWrapLimits(
            roomRows = 2,
            roomBytes = 1024 * 1024L,
            globalRows = 2,
            globalBytes = 2 * 1024 * 1024L,
        )
        val now = Clock.System.now()
        val wraps = (0 until 4).map { index ->
            InboxWrap.wrap(seal(rumor("Flood $index", 1_700_000_000L + index), e), harness.roomId, e)
        }

        wraps.forEachIndexed { index, wrap ->
            GroupInboxManager.receive(alice.db, wrap, alice.publicKey, limits = limits, now = now + index.seconds)
            assertTrue(dao.roomWrapCount(harness.roomId) <= 2)
            assertTrue(dao.globalWrapCount() <= 2)
            assertTrue(dao.roomMessageCount(harness.roomId) <= 2)
            assertTrue(dao.globalMessageCount() <= 2)
        }

        assertNull(dao.getWrap(wraps[0].id))
        assertNull(dao.getWrap(wraps[1].id))
        assertNotNull(dao.getWrap(wraps[2].id))
        assertNotNull(dao.getWrap(wraps[3].id))
        assertEquals(listOf("Flood 3", "Flood 2"), dao.getMessages(harness.roomId).map { Event.fromJson(it.rumorJson).content })
    }

    @Test
    fun `an admin no longer forgets the inbox, and says so`() = runBlocking<Unit> {
        val (alice, _, _, _) = keyed()
        val e = alice.inboxKey()
        alice.receive(InboxWrap.wrap(seal(rumor("Before"), e), harness.roomId, e))

        GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = true)
        assertEquals(1, alice.db.groupInboxDao().getMessages(harness.roomId).size, "an admin keeps it")

        GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)
        assertEquals(emptyList(), alice.db.groupInboxDao().getMessages(harness.roomId))
        assertTrue(alice.keys().all { it.secretKey == null && it.state == InboxKeyState.WIPED })
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_FORGOTTEN)).size)
        assertNull(alice.receive(InboxWrap.wrap(seal(rumor("After"), e), harness.roomId, e)), "and opens nothing after")

        GroupInboxManager.forgetIfNotAdmin(alice.db, harness.roomId, alice.publicKey, stillAdmin = false)
        assertEquals(1, alice.lines(setOf(ChatMessage.TYPE_INBOX_FORGOTTEN)).size, "said once")
    }

    @Test
    fun `the subscription asks for mail to the group and to each key it holds`() {
        val filters = LiveSubscriptionManager.groupInboxFilters(listOf(harness.roomId, "e".repeat(64), harness.roomId))
        assertEquals(listOf(1059), filters.single().kinds)
        assertEquals(mapOf("p" to listOf(harness.roomId, "e".repeat(64)).sorted()), filters.single().tags)
    }
}
