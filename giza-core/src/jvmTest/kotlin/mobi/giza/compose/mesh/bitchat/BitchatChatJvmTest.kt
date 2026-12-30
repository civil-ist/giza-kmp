package mobi.giza.compose.mesh.bitchat

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.MeshConversationMessage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.mesh.engine.MeshEvent
import mobi.giza.compose.mesh.engine.MeshIdentity
import mobi.giza.compose.mesh.engine.MeshSimulator
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.NoisePayloadType
import kotlinx.coroutines.flow.first
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Phase 8a: talking with bitchat users (D14, D15). The transport rule and the store run against a
 * real in-memory database; the mesh and the internet are recorded fakes, except in the first two
 * tests, where a stock-shaped phone (no Giza marker, no Giza payloads) talks to Giza through
 * [MeshSimulator]'s real engines.
 */
class BitchatChatJvmTest {
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val me: HexKey = KeyPair().pubKey.toHexKey()
    private var now: Instant = Instant.fromEpochSeconds(1_800_000_000)
    private val conversations = BitchatConversations(db, { now }, { 86_400 })

    @AfterTest
    fun close() = db.close()

    private suspend fun seedProfile() {
        val id = me.take(63) + "e"
        db.nostrEventDao().upsert(NostrEvent(id = id, pubKey = me, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        db.profileDao().upsert(Profile(publicKey = me, userName = "me", nostrEventId = id))
    }

    /** A bitchat phone: its mesh keys and the nearby key it favourites with. */
    private class Stock(name: String) {
        val identity = MeshIdentity.generate(name, giza = false)
        val nearby = KeyPair()
        val keys = BitchatPeerKeys(identity.noise.publicKey, identity.signing.publicKey, name)
        val peerId: MeshId = identity.peerId
        val fingerprint = keys.fingerprint
        fun favourite(): String = BitchatFavorites.favorited(nearby.privKey!!, identity.noise.publicKey, identity.signing.publicKey)
    }

    private class FakeMesh : BitchatMeshLink {
        val sessions = HashSet<MeshId>()
        val inRange = HashSet<MeshId>()
        val sent = ArrayList<Pair<MeshId, ByteArray>>()
        val posts = ArrayList<ByteArray>()
        var linksUp = true
        override suspend fun hasSession(peerId: MeshId) = peerId in sessions
        override suspend fun inRange(peerId: MeshId) = peerId in inRange || peerId in sessions
        override suspend fun openSession(peerId: MeshId) = Unit
        override suspend fun send(peerId: MeshId, plaintext: ByteArray): Boolean {
            sent += peerId to plaintext
            return true
        }
        override suspend fun broadcast(payload: ByteArray): Boolean {
            if (!linksUp) return false
            posts += payload
            return true
        }

        fun sentTypes(to: MeshId) = sent.filter { it.first == to }.map { it.second[0].toInt() }
    }

    private class FakeNostr : BitchatNostrLink {
        val sent = ArrayList<Pair<HexKey, String>>()
        override suspend fun send(recipient: HexKey, content: String, expiresAt: Long?): Boolean {
            sent += recipient to content
            return true
        }
    }

    private val ours = MeshIdentity.generate("giza")
    private val nearbySecret = KeyPair().privKey!!
    private val mesh = FakeMesh()
    private val nostr = FakeNostr()
    private val chat = BitchatChat(
        conversations, me, ours.peerId, ours.noise.publicKey, ours.signing.publicKey, "peer-abcde",
        nearbySecret, mesh, nostr, nowMs = { now.toEpochMilliseconds() },
    )

    private suspend fun lines(fingerprint: String) = db.meshConversationDao().observeMessages(me, fingerprint).first()

    private fun pm(id: String, content: String) = BitchatPrivateMessage(id, content).encode()

    // ── A stock-shaped peer through real engines ──

    @Test
    fun `a stock phone's message arrives through the engines and is answered with a delivered receipt`() = runBlocking<Unit> {
        seedProfile()
        val sim = MeshSimulator()
        val giza = sim.node("giza", ours)
        val stock = Stock("bob")
        sim.node("bob", stock.identity)
        sim.connect("giza", "bob")
        sim.run(2_000)
        val simMesh = object : BitchatMeshLink {
            override suspend fun hasSession(peerId: MeshId) = giza.engine.hasSession(peerId)
            override suspend fun inRange(peerId: MeshId) = giza.engine.peer(peerId) != null
            override suspend fun openSession(peerId: MeshId) = giza.apply(giza.engine.openSession(peerId, sim.nowMs))
            override suspend fun send(peerId: MeshId, plaintext: ByteArray) = sim.sendPrivate("giza", "bob", plaintext)
            override suspend fun broadcast(payload: ByteArray) = giza.engine.broadcast(payload).also { giza.apply(it.second) }.first
        }
        val simChat = BitchatChat(conversations, me, ours.peerId, ours.noise.publicKey, ours.signing.publicKey, "peer-abcde", nearbySecret, simMesh, null, { sim.nowMs })

        sim.sendPrivate("bob", "giza", BitchatPrivateMessage("M1", "hi from stock").toPlaintext())
        sim.run(2_000)
        val payload = giza.received<MeshEvent.PrivatePayload>().single { it.type == NoisePayloadType.PRIVATE_MESSAGE }
        val peer = assertNotNull(giza.engine.peer(payload.peerId))
        simChat.onMeshPayload(BitchatPeerKeys(peer.noisePublicKey, peer.signingPublicKey, peer.nickname), payload.type, payload.body, sim.nowMs)
        sim.run(2_000)

        assertEquals(listOf("hi from stock"), lines(stock.fingerprint).map { it.content })
        val receipt = sim["bob"].received<MeshEvent.PrivatePayload>().single { it.type == NoisePayloadType.DELIVERED }
        assertEquals("M1", BitchatReceipts.messageIdOf(receipt.body))
    }

    @Test
    fun `a 600-byte message reaches a stock phone in three parts and the first part's receipt delivers it`() = runBlocking<Unit> {
        seedProfile()
        val sim = MeshSimulator()
        val giza = sim.node("giza", ours)
        val stock = Stock("bob")
        sim.node("bob", stock.identity)
        sim.connect("giza", "bob")
        sim.run(2_000)
        giza.apply(giza.engine.openSession(stock.peerId, sim.nowMs))
        sim.run(2_000)
        assertTrue(giza.engine.hasSession(stock.peerId))
        val simMesh = object : BitchatMeshLink {
            override suspend fun hasSession(peerId: MeshId) = giza.engine.hasSession(peerId)
            override suspend fun inRange(peerId: MeshId) = giza.engine.peer(peerId) != null
            override suspend fun openSession(peerId: MeshId) = Unit
            override suspend fun send(peerId: MeshId, plaintext: ByteArray) = sim.sendPrivate("giza", "bob", plaintext)
            override suspend fun broadcast(payload: ByteArray) = false
        }
        val simChat = BitchatChat(conversations, me, ours.peerId, ours.noise.publicKey, ours.signing.publicKey, "peer-abcde", nearbySecret, simMesh, null, { sim.nowMs })
        conversations.ensure(me, stock.keys)

        val text = "x".repeat(600)
        assertEquals(BitchatChat.Sent.MESH, simChat.send(stock.fingerprint, text))
        sim.run(2_000)

        val parts = sim["bob"].received<MeshEvent.PrivatePayload>().filter { it.type == NoisePayloadType.PRIVATE_MESSAGE }
            .map { BitchatPrivateMessage.decode(it.body) }
        val id = lines(stock.fingerprint).single().messageId
        assertEquals(listOf(id, "$id#2", "$id#3"), parts.map { it.messageId })
        assertEquals(text, parts.joinToString("") { it.content })
        assertTrue(parts.all { it.content.encodeToByteArray().size <= 255 })

        // bob's stock client acknowledges the first id; the line the person wrote is delivered.
        simChat.onMeshPayload(stock.keys, NoisePayloadType.DELIVERED, id.encodeToByteArray(), sim.nowMs)
        assertEquals(MeshConversationMessage.DELIVERED, lines(stock.fingerprint).single().state)
    }

    // ── The store and the transport rule ──

    @Test
    fun `parts that arrive grow the first part's line, and a duplicate is one line`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("A", "one "), now.toEpochMilliseconds())
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("A#2", "two "), now.toEpochMilliseconds())
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("A#3", "three"), now.toEpochMilliseconds())
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("A", "one "), now.toEpochMilliseconds())
        assertEquals(listOf("one two three"), lines(bob.fingerprint).map { it.content })
        // Giza's copy follows the person's policy (a day here); the other phone's is theirs.
        assertEquals(now + 24.hours, lines(bob.fingerprint).single().expiresAt)
    }

    @Test
    fun `receipts move a line forward and never back`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        conversations.ensure(me, bob.keys)
        mesh.sessions += bob.peerId
        chat.send(bob.fingerprint, "hello")
        val id = lines(bob.fingerprint).single().messageId
        chat.onMeshPayload(bob.keys, NoisePayloadType.READ_RECEIPT, id.encodeToByteArray(), 0)
        chat.onMeshPayload(bob.keys, NoisePayloadType.DELIVERED, id.encodeToByteArray(), 0)
        assertEquals(MeshConversationMessage.READ, lines(bob.fingerprint).single().state)
    }

    @Test
    fun `favouriting both ways binds their nearby key, and only a notice for their own session counts`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        val mallory = Stock("mallory")
        mesh.sessions += bob.peerId

        // mallory's signed notice relayed as if from bob: it names other mesh keys, so it binds nothing.
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F0", mallory.favourite()), 0)
        assertNull(conversations.conversation(me, bob.fingerprint)?.theirNostrPublicKey)

        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F1", bob.favourite()), 0)
        val theirs = assertNotNull(conversations.conversation(me, bob.fingerprint))
        assertTrue(theirs.favouritedMe)
        assertEquals(bob.nearby.pubKey.toHexKey(), theirs.theirNostrPublicKey)
        assertTrue(lines(bob.fingerprint).isEmpty(), "a favourite is not a line")

        chat.setFavourite(bob.fingerprint, true)
        val notice = mesh.sent.last { it.first == bob.peerId }.second
        val claim = assertNotNull(BitchatFavorites.parse(BitchatPrivateMessage.decode(notice.copyOfRange(1, notice.size)).content, ours.noise.publicKey))
        assertEquals(BitchatNostr.publicKeyOf(nearbySecret), claim.npubHex)
        assertTrue(assertNotNull(conversations.conversation(me, bob.fingerprint)).mutualFavourite)

        // Sent once: a later flush does not repeat it.
        val count = mesh.sent.size
        chat.flush(bob.fingerprint)
        assertEquals(count, mesh.sent.size)
    }

    @Test
    fun `out of range a mutual favourite goes over NIP-17 and anyone else waits in the outbox`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        val carol = Stock("carol")
        conversations.ensure(me, bob.keys)
        conversations.ensure(me, carol.keys)
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F1", bob.favourite()), 0)
        conversations.setFavourite(me, bob.fingerprint, true)

        assertEquals(BitchatChat.Sent.NOSTR, chat.send(bob.fingerprint, "over the internet"))
        val (recipient, content) = nostr.sent.last()
        assertEquals(bob.nearby.pubKey.toHexKey(), recipient)
        val embedded = assertNotNull(BitchatNostrEmbedding.decode(content))
        assertEquals(NoisePayloadType.PRIVATE_MESSAGE, embedded.type)
        assertEquals("over the internet", BitchatPrivateMessage.decode(embedded.body).content)
        assertEquals(MeshConversationMessage.TRANSPORT_NOSTR, lines(bob.fingerprint).single().transport)

        assertEquals(BitchatChat.Sent.QUEUED, chat.send(carol.fingerprint, "when we meet"))
        assertTrue(mesh.sent.none { it.first == carol.peerId })
        assertEquals(MeshConversationMessage.QUEUED, lines(carol.fingerprint).single().state)

        // One leg only: the queued line goes over the mesh once carol is linked, never also by Nostr.
        mesh.sessions += carol.peerId
        chat.flushAll()
        assertEquals(listOf(NoisePayloadType.PRIVATE_MESSAGE), mesh.sentTypes(carol.peerId))
        assertEquals(MeshConversationMessage.SENT, lines(carol.fingerprint).single().state)
        assertEquals(1, nostr.sent.size)
    }

    @Test
    fun `the outbox holds a hundred lines a peer and fails what waits past a day`() = runBlocking<Unit> {
        seedProfile()
        val carol = Stock("carol")
        conversations.ensure(me, carol.keys)
        repeat(BitchatConversations.OUTBOX_LIMIT) { assertEquals(BitchatChat.Sent.QUEUED, chat.send(carol.fingerprint, "line $it")) }
        assertEquals(BitchatChat.Sent.OUTBOX_FULL, chat.send(carol.fingerprint, "one too many"))
        now += 25.hours
        conversations.sweep()
        assertTrue(conversations.outbox(me, carol.fingerprint).isEmpty())
    }

    @Test
    fun `a bitchat1 rumor from anyone but a favourite is dropped and opens no room`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        val stranger = KeyPair()
        val content = BitchatNostrEmbedding.encode(bob.peerId, ours.peerId, now.toEpochMilliseconds(), BitchatPrivateMessage("S1", "hello").toPlaintext())
        assertFalse(chat.onNostrRumor(stranger.pubKey.toHexKey(), content, now.epochSeconds))
        // bob favourited us, but we have not favourited bob: still dropped.
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F1", bob.favourite()), 0)
        assertFalse(chat.onNostrRumor(bob.nearby.pubKey.toHexKey(), content, now.epochSeconds))
        assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(me).isEmpty())
        assertTrue(lines(bob.fingerprint).isEmpty())

        conversations.setFavourite(me, bob.fingerprint, true)
        assertTrue(chat.onNostrRumor(bob.nearby.pubKey.toHexKey(), content, now.epochSeconds))
        assertEquals(listOf("hello"), lines(bob.fingerprint).map { it.content })
        assertEquals(MeshConversationMessage.TRANSPORT_NOSTR, lines(bob.fingerprint).single().transport)
        // Not a NIP-17 rumor of any other kind either.
        assertFalse(chat.onNostrRumor(bob.nearby.pubKey.toHexKey(), "plain text", now.epochSeconds))
        assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(me).isEmpty())
    }

    @Test
    fun `a 0x53 claim is shown and never folds the conversation into a Giza room`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        conversations.ensure(me, bob.keys)
        val claimed = KeyPair().pubKey.toHexKey()
        conversations.noteClaim(me, bob.fingerprint, claimed)
        val conversation = assertNotNull(conversations.conversation(me, bob.fingerprint))
        assertEquals(claimed, conversation.claimedNpub)
        assertNull(conversation.theirNostrPublicKey, "a claim is not a favourite")
        assertTrue(db.chatRoomDao().getChatRoomListByUserPublicKey(me).isEmpty())
    }

    @Test
    fun `a blocked fingerprint is silent`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        mesh.sessions += bob.peerId
        chat.onPublicPost(bob.peerId, bob.identity.noise.publicKey, "bob", "before".encodeToByteArray(), 1)
        conversations.setBlocked(me, bob.keys, true)
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("B1", "let me in"), 0)
        assertFalse(chat.onPublicPost(bob.peerId, bob.identity.noise.publicKey, "bob", "after".encodeToByteArray(), 2))
        assertTrue(lines(bob.fingerprint).isEmpty())
        assertTrue(mesh.sent.isEmpty(), "no receipt goes to a blocked peer")
        assertTrue(db.meshConversationDao().observeBroadcasts(me).first().isEmpty(), "their earlier posts are forgotten")
        assertTrue(db.meshConversationDao().observeAll(me).first().isEmpty())
    }

    @Test
    fun `public posts are rate limited per sender, kept a day, and ours stay under the compression threshold`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        val accepted = (1..30).count { chat.onPublicPost(bob.peerId, bob.identity.noise.publicKey, "bob", "post $it".encodeToByteArray(), it.toLong()) }
        assertEquals(BitchatChat.POSTS_PER_MINUTE, accepted)
        now += 2.minutes
        assertTrue(chat.onPublicPost(bob.peerId, bob.identity.noise.publicKey, "bob", "later".encodeToByteArray(), 100))

        assertTrue(chat.post("hello everyone"))
        assertFalse(chat.post("y".repeat(BitchatChat.MAX_POST_BYTES + 1)))
        assertEquals("hello everyone", mesh.posts.single().decodeToString())
        val posts = db.meshConversationDao().observeBroadcasts(me).first()
        assertEquals("peer-abcde", posts.last { it.isMine }.nickname)

        now += 25.hours
        conversations.sweep()
        assertTrue(db.meshConversationDao().observeBroadcasts(me).first().isEmpty())
    }

    @Test
    fun `read receipts go where a leg is open and are never queued`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("R1", "read me"), 0)
        val line = lines(bob.fingerprint).single()
        mesh.sent.clear()
        chat.markRead(bob.fingerprint, line.id)
        assertTrue(mesh.sent.isEmpty(), "no session, no favourite: nothing is sent")
        assertEquals(MeshConversationMessage.READ, lines(bob.fingerprint).single().state)
        assertEquals(line.id, conversations.conversation(me, bob.fingerprint)?.lastReadMessageId)
    }
}
