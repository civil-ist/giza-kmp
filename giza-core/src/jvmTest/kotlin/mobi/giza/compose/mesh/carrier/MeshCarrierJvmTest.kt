package mobi.giza.compose.mesh.carrier

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MeshHandoff
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.NostrEventArrival
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.mesh.identity.BoundPeer
import mobi.giza.compose.mesh.identity.MeshPeerDirectory
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.NoisePayloadType
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Phase 4, end to end over two real databases: alice writes to bob through the ordinary send path,
 * the wrap is owed to bob over the mesh, bob's Giza stores it through the relay funnel and acks, and
 * alice's line becomes delivered. The radio is a pair of lists: the engine has its own tests.
 */
class MeshCarrierJvmTest {
    private val aliceKeys = KeyPair()
    private val bobKeys = KeyPair()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val bob = bobKeys.pubKey.toHexKey()
    private val alicePeer = MeshId.fit(byteArrayOf(0xA1.toByte()))
    private val bobPeer = MeshId.fit(byteArrayOf(0xB0.toByte()))
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private val aliceDb: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val bobDb: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun close() {
        aliceDb.close()
        bobDb.close()
    }

    private val now = Clock.System.now()

    private class Wire(val to: MeshId, val payload: GizaPayload)

    private inner class Side(val db: GizaDatabase, val keys: KeyPair) {
        val directory = MeshPeerDirectory()
        val outbox = ArrayList<Wire>()
        val repository = DatabaseNostrRepository(db, scope)
        val carrier = MeshCarrier(
            database = db,
            repository = repository,
            directory = directory,
            sender = { peer, plaintext ->
                assertEquals(NoisePayloadType.GIZA, plaintext[0].toInt())
                outbox += Wire(peer, assertNotNull(GizaPayload.decode(plaintext.copyOfRange(1, plaintext.size))))
                true
            },
            activeKeyPair = { keys },
            now = { now },
        )
    }

    private suspend fun seed(db: GizaDatabase, vararg people: HexKey) = people.forEach { p ->
        val id = p.take(63) + "e"
        db.nostrEventDao().upsert(NostrEvent(id = id, pubKey = p, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = p, userName = p.take(4), nostrEventId = id))
    }

    private var roomId: String = ""

    /** The lines [db] holds in the one room, which has the same id on both phones. */
    private suspend fun lines(db: GizaDatabase): List<String> =
        db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage.content }

    /** Alice writes [text] to bob and seals it, as the notary would. */
    private suspend fun aliceWrites(text: String, meshOn: Boolean = true): Long {
        seed(aliceDb, alice, bob)
        aliceDb.meshPreferencesDao().upsert(mobi.giza.compose.database.model.MeshPreferences(alice, enabled = meshOn))
        val room = assertNotNull(aliceDb.nostrNip17Dao().createNip17ChatRoom(alice, listOf(bob)))
        roomId = room.chatRoom.id
        val chat = DatabaseChatRepository(database = aliceDb, scope = scope)
        chat.sendChatMessage(text = text, localChatRoom = room)
        val payload = aliceDb.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).single()
        chat.sealGiftWrapPayload(payload, NostrSignerSync(aliceKeys))
        return assertNotNull(aliceDb.chatMessageDao().getChatMessagesByGiftWrapPayloadId(payload.id)).id
    }

    private fun Side.drainTo(other: Side, from: MeshId) = runBlocking {
        val wires = outbox.toList().also { outbox.clear() }
        for (w in wires) other.carrier.onPayload(from, w.payload)
    }

    @Test
    fun `a message owed to bob over the mesh arrives, is acked, and reads as delivered`() = runBlocking {
        val lineId = aliceWrites("hello over bluetooth")

        // The send path owes bob the wrap, and only bob: alice's own copy is not handed off.
        val owed = aliceDb.meshHandoffDao().owedTo(bob, now, now)
        assertEquals(1, owed.size)
        assertEquals(lineId, owed.single().chatMessageId)
        assertTrue(aliceDb.meshHandoffDao().owedTo(alice, now, now).isEmpty())
        // The relay rows are untouched by it.
        assertTrue(aliceDb.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(owed.single().nostrEventId).isNotEmpty())

        val a = Side(aliceDb, aliceKeys)
        val b = Side(bobDb, bobKeys)
        seed(bobDb, alice, bob)
        a.directory.bind(BoundPeer(bob, bobPeer, now.epochSeconds + 3_600))
        b.directory.bind(BoundPeer(alice, alicePeer, now.epochSeconds + 3_600))

        a.carrier.deliverOwed(bob, setOf(bobPeer))
        assertEquals(MeshHandoff.SENT, aliceDb.meshHandoffDao().get(owed.single().nostrEventId, bob)?.state)
        assertIs<GizaPayload.CarriedEvent>(a.outbox.single().payload)
        a.drainTo(b, alicePeer)

        // Bob holds the line, recorded as arriving over the mesh and not as on any relay.
        val wrapId = owed.single().nostrEventId
        assertNotNull(bobDb.nostrEventDao().getNostrEventById(wrapId))
        assertEquals(NostrEventArrival.MESH, bobDb.nostrEventArrivalDao().getByEventIds(listOf(wrapId)).single().transport)
        assertTrue(bobDb.nostrEventRelayDao().getRelayUrls(wrapId).isEmpty())
        assertTrue("hello over bluetooth" in lines(bobDb), "bob's lines: ${lines(bobDb)}")

        // Bob acked; alice's line is delivered to bob, by the mesh.
        assertIs<GizaPayload.StoredAck>(b.outbox.single().payload)
        b.drainTo(a, bobPeer)
        assertEquals(MeshHandoff.DELIVERED, aliceDb.meshHandoffDao().get(wrapId, bob)?.state)
        val recipient = aliceDb.chatMessageRecipientDao().getByChatMessageId(lineId).single()
        assertNotNull(recipient.confirmedAt)
        assertEquals(MeshCarrier.ACK_EVIDENCE_KIND, recipient.confirmedByKind)

        // Later the relay copy reaches bob: the duplicate is dropped, the arrival stays.
        val wrap = assertNotNull(aliceDb.nostrEventDao().getNostrEventById(wrapId))
        b.repository.saveNostrEvent(wrap, "wss://relay.example", listOf("wss://relay.example"), 0, bobKeys)
        assertEquals(1, lines(bobDb).count { it == "hello over bluetooth" })
        assertEquals(1, bobDb.nostrEventArrivalDao().getByEventIds(listOf(wrapId)).size)
    }

    @Test
    fun `nothing is resent inside the window, and an ack from anyone but bob counts for nothing`() = runBlocking {
        aliceWrites("once")
        val a = Side(aliceDb, aliceKeys)
        a.directory.bind(BoundPeer(bob, bobPeer, now.epochSeconds + 3_600))
        a.carrier.deliverOwed(bob, setOf(bobPeer))
        a.carrier.deliverOwed(bob, setOf(bobPeer))
        assertEquals(1, a.outbox.size, "resent inside the window")

        val wrapId = aliceDb.meshHandoffDao().owedTo(bob, now, now).single().nostrEventId
        val stranger = MeshId.fit(byteArrayOf(0x55))
        a.carrier.onPayload(stranger, GizaPayload.StoredAck(wrapId.hexBytes()))
        assertEquals(MeshHandoff.SENT, aliceDb.meshHandoffDao().get(wrapId, bob)?.state)
        // Even a bound peer cannot ack for someone the event was not owed to.
        a.directory.bind(BoundPeer("c".repeat(64), stranger, now.epochSeconds + 3_600))
        a.carrier.onPayload(stranger, GizaPayload.StoredAck(wrapId.hexBytes()))
        assertEquals(MeshHandoff.SENT, aliceDb.meshHandoffDao().get(wrapId, bob)?.state)
    }

    @Test
    fun `revoked handoffs are retired, so they never crowd out one that can go`() = runBlocking {
        aliceWrites("seed")
        val valid = aliceDb.meshHandoffDao().owedTo(bob, now, now).single().nostrEventId
        val a = Side(aliceDb, aliceKeys)
        // A full window of older handoffs that can never go: previews revoked by an opt-out.
        val earlier = now - kotlin.time.Duration.parse("1h")
        val dead = (0 until 64).map { i ->
            val id = i.toString(16).padStart(64, '0')
            aliceDb.nostrEventDao().upsert(NostrEvent(id = id, pubKey = alice, kind = 1059, tags = emptyArray(), content = "x", sig = "0".repeat(128)))
            mobi.giza.compose.database.repository.LinkPreviewSettingsStore(aliceDb).recordRevokedBroadcastEventInTx(id)
            MeshHandoff(nostrEventId = id, recipientPublicKey = bob, expiresAt = now + kotlin.time.Duration.parse("1h"), createdAt = earlier)
        }
        aliceDb.meshHandoffDao().insertAll(dead)
        assertTrue(valid !in aliceDb.meshHandoffDao().owedTo(bob, now, now).map { it.nostrEventId }, "the window is full of dead rows")

        a.carrier.deliverOwed(bob, setOf(bobPeer))
        a.carrier.deliverOwed(bob, setOf(bobPeer))
        val carried = a.outbox.map { assertIs<GizaPayload.CarriedEvent>(it.payload) }
        assertEquals(listOf(valid), carried.map { com.vitorpamplona.quartz.nip01Core.core.Event.fromJson(it.json).id })
        assertEquals(MeshHandoff.SENT, aliceDb.meshHandoffDao().get(valid, bob)?.state)
        assertTrue(dead.all { aliceDb.meshHandoffDao().get(it.nostrEventId, bob) == null }, "a revoked handoff was kept")
    }

    @Test
    fun `a wrap for someone else is refused, unacked and unstored`() = runBlocking {
        aliceWrites("not yours")
        val wrapId = aliceDb.meshHandoffDao().owedTo(bob, now, now).single().nostrEventId
        val wrap = assertNotNull(aliceDb.nostrEventDao().getNostrEventById(wrapId))
        val carol = Side(getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>()), KeyPair())
        try {
            carol.carrier.onPayload(alicePeer, GizaPayload.CarriedEvent(wrap.toEvent().toJson()))
            assertNull(carol.db.nostrEventDao().getNostrEventById(wrapId))
            assertTrue(carol.outbox.isEmpty())
        } finally {
            carol.db.close()
        }
    }

    @Test
    fun `the inbound policy refuses the expired, the forged, the oversized and the uncarried`() = runBlocking {
        aliceWrites("policy")
        val wrapId = aliceDb.meshHandoffDao().owedTo(bob, now, now).single().nostrEventId
        val wrap = assertNotNull(aliceDb.nostrEventDao().getNostrEventById(wrapId)).toEvent()
        val none: suspend (HexKey) -> Boolean = { false }
        assertIs<MeshInboundPolicy.Verdict.Accepted>(MeshInboundPolicy.judge(wrap.toJson(), bob, now.epochSeconds, none))
        val expiry = wrap.tags.first { it[0] == "expiration" }[1].toLong()
        assertEquals("expired", (MeshInboundPolicy.judge(wrap.toJson(), bob, expiry, none) as MeshInboundPolicy.Verdict.Refused).reason)
        val forged = wrap.toJson().replace(wrap.content, wrap.content.reversed())
        assertEquals("does not verify", (MeshInboundPolicy.judge(forged, bob, now.epochSeconds, none) as MeshInboundPolicy.Verdict.Refused).reason)
        assertEquals("oversized", (MeshInboundPolicy.judge("x".repeat(GizaPayload.MAX_EVENT_JSON_BYTES + 1), bob, 0, none) as MeshInboundPolicy.Verdict.Refused).reason)
        val profile = aliceDb.nostrEventDao().getNostrEventById(alice.take(63) + "e")!!.toEvent()
        assertEquals("kind not carried", (MeshInboundPolicy.judge(profile.toJson(), bob, 0, none) as MeshInboundPolicy.Verdict.Refused).reason)
    }

    @Test
    fun `the planner hands off only what a person wrote, never to its sender, never past its expiry`() {
        val tags = arrayOf(arrayOf("expiration", "2000"))
        assertTrue(MeshHandoffPlanner.plan("e", listOf(bob), alice, 1, isUserMessage = false, tags, 1000, meshOn = true, eventJsonBytes = 100).isEmpty(), "protocol traffic")
        assertEquals(listOf(bob), MeshHandoffPlanner.plan("e", listOf(bob, alice, bob.uppercase()), alice, 1, true, tags, 1000, meshOn = true, eventJsonBytes = 100).map { it.recipientPublicKey })
        assertEquals(Instant.fromEpochSeconds(2000), MeshHandoffPlanner.plan("e", listOf(bob), alice, 1, true, tags, 1000, meshOn = true, eventJsonBytes = 100).single().expiresAt)
        assertEquals(Instant.fromEpochSeconds(1000 + 86_400), MeshHandoffPlanner.plan("e", listOf(bob), alice, 1, true, emptyArray(), 1000, meshOn = true, eventJsonBytes = 100).single().expiresAt)
        assertTrue(MeshHandoffPlanner.plan("e", listOf(bob), alice, 1, true, tags, 2000, meshOn = true, eventJsonBytes = 100).isEmpty(), "already expired")
        assertEquals("ab", MeshSource.peerOf(MeshSource.relayUrlFor(MeshId.fit(byteArrayOf(0xAB.toByte()))))?.take(2))
        assertNull(MeshSource.peerOf("wss://relay.example"))
    }

    private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
