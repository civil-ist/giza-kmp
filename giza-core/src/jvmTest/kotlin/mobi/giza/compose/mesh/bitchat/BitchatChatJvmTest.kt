package mobi.giza.compose.mesh.bitchat

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

    /** A database on the test's own scheduler, so runCurrent() takes a coroutine as far as it can go. */
    private fun TestScope.schedulerDb(): GizaDatabase {
        val holder = mobi.giza.compose.database.crypto.DatabaseSecretCipherHolder(mobi.giza.compose.security.DatabaseSecretKeySource.EphemeralForTest)
        return Room.inMemoryDatabaseBuilder<GizaDatabase>()
            .setDriver(mobi.giza.compose.database.builder.SecureDeleteDriver(androidx.sqlite.driver.bundled.BundledSQLiteDriver()))
            .addCallback(object : androidx.room3.RoomDatabase.Callback() {
                override suspend fun onOpen(connection: androidx.sqlite.SQLiteConnection) = holder.onDatabaseOpen(connection)
            })
            .setQueryCoroutineContext(StandardTestDispatcher(testScheduler))
            .build()
            .also { it.attachSecretCipherHolder(holder) }
    }

    private suspend fun seedProfile(into: GizaDatabase) {
        val id = me.take(63) + "e"
        into.nostrEventDao().upsert(NostrEvent(id = id, pubKey = me, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
        into.profileDao().upsert(Profile(publicKey = me, userName = "me", nostrEventId = id))
    }

    /** A NIP-17 link that holds each line, not a favourite notice, until [release] completes. */
    private class HeldNostr(val release: CompletableDeferred<Unit> = CompletableDeferred()) : BitchatNostrLink {
        val lines = ArrayList<String>()
        override suspend fun send(recipient: HexKey, content: String, expiresAt: Long?): Boolean {
            val body = BitchatPrivateMessage.decode(BitchatNostrEmbedding.decode(content)!!.body).content
            if (body.startsWith("[")) return true
            release.await()
            lines += body
            return true
        }
    }

    private fun chatOver(c: BitchatConversations, m: BitchatMeshLink, n: BitchatNostrLink?) = BitchatChat(
        c, me, ours.peerId, ours.noise.publicKey, ours.signing.publicKey, "peer-abcde", nearbySecret, m, n, nowMs = { now.toEpochMilliseconds() },
    )

    private fun MeshConversationMessage.leg() = transport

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
        // Over NIP-17 went bob's line and our pending favourite notice to him; nothing to carol.
        val lineTexts = nostr.sent.map { BitchatPrivateMessage.decode(BitchatNostrEmbedding.decode(it.second)!!.body).content }
        assertEquals(listOf("over the internet"), lineTexts.filterNot { it.startsWith("[FAVORITED]") })
        assertTrue(nostr.sent.all { it.first == bob.nearby.pubKey.toHexKey() })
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
        // Once bob unfavourites us, his nearby key opens nothing either.
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("U1", BitchatFavorites.unfavorited(bob.nearby.pubKey.toHexKey())), 0)
        val later = BitchatNostrEmbedding.encode(bob.peerId, ours.peerId, now.toEpochMilliseconds(), BitchatPrivateMessage("S2", "after").toPlaintext())
        assertFalse(chat.onNostrRumor(bob.nearby.pubKey.toHexKey(), later, now.epochSeconds))
        assertEquals(listOf("hello"), lines(bob.fingerprint).map { it.content })
    }

    @Test
    fun `split parts count once each, read in order however they come, and are acknowledged again when repeated`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        // The third part first, then the second, then the first, then all three again, as a sender
        // retrying from the first part would.
        for (id in listOf("B#3", "B#2", "B", "B#3", "B#2", "B")) {
            val text = when (id) { "B" -> "one "; "B#2" -> "two "; else -> "three" }
            chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm(id, text), now.toEpochMilliseconds())
        }
        val line = lines(bob.fingerprint).single()
        assertEquals("one two three", line.content)
        assertEquals("B", line.messageId)
        // Every arrival is acknowledged, repeats included: our first receipt may be the one that was lost.
        assertEquals(6, mesh.sentTypes(bob.peerId).count { it == NoisePayloadType.DELIVERED })
    }

    @Test
    fun `parts past the cap are refused rather than growing a line without end`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("C", "x"), 0)
        for (n in 2..BitchatConversations.MAX_PARTS + 10) {
            chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("C#$n", "x"), 0)
        }
        assertEquals(BitchatConversations.MAX_PARTS, lines(bob.fingerprint).single().content.length)
    }

    @Test
    fun `a block that lands while a line is being queued stays a block`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        val inQueue = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var gate = true
        // The disappearing policy is read inside queue(), after the conversation row: a latch there
        // holds queue() at the point where a stale row would later be written back.
        val gated = BitchatConversations(db, { now }, { if (gate) { gate = false; inQueue.complete(Unit); release.await() }; 86_400 })
        gated.ensure(me, bob.keys)
        val queuing = async { gated.queue(me, bob.fingerprint, "before the block") }
        inQueue.await()
        val blocking = async { gated.setBlocked(me, bob.keys, true) }
        yield()
        release.complete(Unit)
        queuing.await()
        blocking.await()
        assertTrue(assertNotNull(gated.conversation(me, bob.fingerprint)).blocked, "the queue wrote back an unblocked row")
        assertNull(gated.queue(me, bob.fingerprint, "after the block"))
    }

    @Test
    fun `a line on its way over NIP-17 is not also sent over a session that comes up meanwhile, even by the next day's chat`() = runTest {
        val tdb = schedulerDb()
        try {
            seedProfile(tdb)
            val tconversations = BitchatConversations(tdb, { now }, { 0 })
            val bob = Stock("bob")
            tconversations.ensure(me, bob.keys)
            val nostrA = HeldNostr()
            val tmesh = FakeMesh()
            val today = chatOver(tconversations, tmesh, nostrA)
            today.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F1", bob.favourite()), 0)
            tconversations.setFavourite(me, bob.fingerprint, true)
            tmesh.sent.clear()

            val sending = async { today.send(bob.fingerprint, "one leg only") }
            runCurrent() // as far as the relay, which has not answered
            // The day turns, and the next day's chat finds bob in session and flushes.
            tmesh.sessions += bob.peerId
            val tomorrowNostr = HeldNostr(CompletableDeferred(Unit))
            val tomorrow = chatOver(tconversations, tmesh, tomorrowNostr)
            val flushing = async { tomorrow.flush(bob.fingerprint) }
            runCurrent()
            nostrA.release.complete(Unit)
            assertEquals(BitchatChat.Sent.NOSTR, sending.await())
            flushing.await()
            assertEquals(listOf("one leg only"), nostrA.lines)
            assertTrue(tmesh.sentTypes(bob.peerId).none { it == NoisePayloadType.PRIVATE_MESSAGE }, "the same line went over the mesh as well")
            assertTrue(tomorrowNostr.lines.isEmpty(), "the next day's chat sent the line a second time")
        } finally {
            tdb.close()
        }
    }

    @Test
    fun `a NIP-17 send cut short keeps its leg, and is never finished over the mesh`() = runTest {
        val tdb = schedulerDb()
        try {
            seedProfile(tdb)
            val tconversations = BitchatConversations(tdb, { now }, { 0 })
            val bob = Stock("bob")
            tconversations.ensure(me, bob.keys)
            val tmesh = FakeMesh()
            val held = HeldNostr()
            val first = chatOver(tconversations, tmesh, held)
            first.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F1", bob.favourite()), 0)
            tconversations.setFavourite(me, bob.fingerprint, true)
            tmesh.sent.clear()

            // The relay may already have it when the send is cancelled (or the process dies).
            val sending = async { first.send(bob.fingerprint, "maybe already there") }
            runCurrent()
            sending.cancel()
            runCurrent()
            val line = tdb.meshConversationDao().observeMessages(me, bob.fingerprint).first().single()
            assertEquals(MeshConversationMessage.QUEUED, line.state)
            assertEquals(MeshConversationMessage.TRANSPORT_NOSTR, line.leg(), "committed before the send")

            // After a restart with no internet, bob comes into range: the line waits for NIP-17.
            tmesh.sessions += bob.peerId
            val restarted = chatOver(tconversations, tmesh, null)
            restarted.flush(bob.fingerprint)
            assertTrue(tmesh.sentTypes(bob.peerId).none { it == NoisePayloadType.PRIVATE_MESSAGE })
            // With the internet back, it goes the way it started.
            val again = HeldNostr(CompletableDeferred(Unit))
            chatOver(tconversations, tmesh, again).flush(bob.fingerprint)
            assertEquals(listOf("maybe already there"), again.lines)
            assertEquals(MeshConversationMessage.SENT, tdb.meshConversationDao().observeMessages(me, bob.fingerprint).first().single().state)
        } finally {
            tdb.close()
        }
    }

    @Test
    fun `a block that lands during a send stops every line after it`() = runTest {
        val tdb = schedulerDb()
        try {
            seedProfile(tdb)
            val tconversations = BitchatConversations(tdb, { now }, { 0 })
            val bob = Stock("bob")
            tconversations.ensure(me, bob.keys)
            val tmesh = FakeMesh()
            val held = HeldNostr()
            val chat = chatOver(tconversations, tmesh, held)
            chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("F1", bob.favourite()), 0)
            tconversations.setFavourite(me, bob.fingerprint, true)
            tconversations.queue(me, bob.fingerprint, "first")
            tconversations.queue(me, bob.fingerprint, "second")

            val flushing = async { chat.flush(bob.fingerprint) }
            runCurrent() // the first line is with the relay
            val blocking = async { tconversations.setBlocked(me, bob.keys, true) }
            runCurrent()
            held.release.complete(Unit)
            flushing.await()
            blocking.await()
            assertEquals(listOf("first"), held.lines, "a line went after the block")
            val states = tdb.meshConversationDao().observeMessages(me, bob.fingerprint).first().associate { it.content to it.state }
            assertEquals(MeshConversationMessage.QUEUED, states["second"])
        } finally {
            tdb.close()
        }
    }

    @Test
    fun `a line and its conversation's timestamp land together, so a failed write leaves nothing hidden`() = runBlocking<Unit> {
        seedProfile()
        val bob = Stock("bob")
        conversations.ensure(me, bob.keys)
        // The conversation's update fails once, after the line's insert.
        db.useWriterConnection { c ->
            c.usePrepared("CREATE TRIGGER fail_once BEFORE UPDATE ON MeshConversation BEGIN SELECT RAISE(ABORT, 'disk full'); END") { it.step() }
        }
        val failed = runCatching { chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("T1", "survives a failure"), 0) }
        assertTrue(failed.isFailure)
        db.useWriterConnection { c -> c.usePrepared("DROP TRIGGER fail_once") { it.step() } }
        // The sender tries again: the line is filed now, and the conversation shows it.
        chat.onMeshPayload(bob.keys, NoisePayloadType.PRIVATE_MESSAGE, pm("T1", "survives a failure"), 0)
        assertEquals(listOf("survives a failure"), lines(bob.fingerprint).map { it.content })
        assertNotNull(assertNotNull(conversations.conversation(me, bob.fingerprint)).lastMessageAt)
        assertEquals(listOf(bob.fingerprint), conversations.observeConversations(me).first().map { it.fingerprint })
    }

    @Test
    fun `fresh identities posting cannot grow the per-sender count without end`() = runBlocking<Unit> {
        seedProfile()
        repeat(2_000) { i ->
            val id = MeshId.fit(byteArrayOf((i shr 8).toByte(), i.toByte(), 7))
            chat.onPublicPost(id, null, "spam$i", "post".encodeToByteArray(), now.toEpochMilliseconds())
        }
        val tracked = BitchatChat::class.java.getDeclaredField("postsBySender").apply { isAccessible = true }.get(chat) as Map<*, *>
        assertTrue(tracked.size <= 513, "tracking ${tracked.size} senders")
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
