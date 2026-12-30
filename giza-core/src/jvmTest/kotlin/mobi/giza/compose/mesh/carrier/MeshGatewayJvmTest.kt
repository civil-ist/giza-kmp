package mobi.giza.compose.mesh.carrier

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.mesh.identity.BoundPeer
import mobi.giza.compose.mesh.identity.MeshPeerDirectory
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.network.dto.RelayDTO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/** Phase 9: a nearby contact's internet, both halves. */
class MeshGatewayJvmTest {
    private val aliceKeys = KeyPair()
    private val alice = aliceKeys.pubKey.toHexKey()
    private val bob = KeyPair().pubKey.toHexKey()
    private val carol = KeyPair().pubKey.toHexKey()
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @AfterTest
    fun close() = db.close()

    /** Alice writes to bob; returns the wrap owed to bob. */
    private suspend fun aliceWrites(): NostrEvent {
        listOf(alice, bob).forEach { p ->
            val id = p.take(63) + "e"
            db.nostrEventDao().upsert(NostrEvent(id = id, pubKey = p, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128)))
            db.profileDao().upsert(Profile(publicKey = p, userName = p.take(4), nostrEventId = id))
        }
        db.meshPreferencesDao().upsert(mobi.giza.compose.database.model.MeshPreferences(alice, enabled = true))
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(alice, listOf(bob)))
        val chat = DatabaseChatRepository(database = db, scope = scope)
        chat.sendChatMessage(text = "via a friend's internet", localChatRoom = room)
        chat.sealGiftWrapPayload(db.giftWrapPayloadDao().getByChatRoomAndKinds(room.chatRoom.id, listOf(14)).single(), NostrSignerSync(aliceKeys))
        val owed = Clock.System.now().let { db.meshHandoffDao().owedTo(bob, it, it) }.single()
        return assertNotNull(db.nostrEventDao().getNostrEventById(owed.nostrEventId))
    }

    @Test
    fun `the gateway publishes a bound peer's event once, to allowed relays only`() = runBlocking<Unit> {
        val wrap = aliceWrites().toEvent().toJson()
        val calls = ArrayList<Set<RelayDTO>>()
        var on = true
        val gateway = MeshGateway(enabled = { on }, publish = { _, relays -> calls += relays; true }, nowSeconds = { Clock.System.now().epochSeconds })
        val relays = listOf("wss://relay.example", "http://cleartext.example", "ws://downgrade.example", "wss://user@creds.example")

        assertIs<MeshGateway.Outcome.Published>(gateway.onUplink("p", true, wrap, relays))
        assertEquals(listOf("wss://relay.example/"), calls.single().map { it.url })
        assertEquals("already published", (gateway.onUplink("p", true, wrap, relays) as MeshGateway.Outcome.Refused).reason)
        assertEquals("not a bound peer", (MeshGateway({ true }, { _, _ -> true }, { 0 }).onUplink("p", false, wrap, relays) as MeshGateway.Outcome.Refused).reason)
        on = false
        assertEquals("gateway off", (gateway.onUplink("p", true, wrap, relays) as MeshGateway.Outcome.Refused).reason)
        val forged = wrap.replace("\"content\":\"", "\"content\":\"x")
        assertEquals("does not verify", (MeshGateway({ true }, { _, _ -> true }, { 0 }).onUplink("p", true, forged, relays) as MeshGateway.Outcome.Refused).reason)
        assertEquals("no allowed relay", (MeshGateway({ true }, { _, _ -> true }, { 0 }).onUplink("p", true, wrap, listOf("http://x")) as MeshGateway.Outcome.Refused).reason)
    }

    @Test
    fun `a failed publish can be handed over again, after a minute`() = runBlocking<Unit> {
        val wrap = aliceWrites().toEvent().toJson()
        var ok = false
        var now = 1_000L
        val gateway = MeshGateway({ true }, { _, _ -> ok }, { now })
        assertEquals("publish failed", (gateway.onUplink("p", true, wrap, listOf("wss://relay.example")) as MeshGateway.Outcome.Refused).reason)
        ok = true
        assertEquals("failed recently", (gateway.onUplink("p", true, wrap, listOf("wss://relay.example")) as MeshGateway.Outcome.Refused).reason)
        now += MeshGateway.RETRY_AFTER_SECONDS
        assertIs<MeshGateway.Outcome.Published>(gateway.onUplink("p", true, wrap, listOf("wss://relay.example")))
    }

    @Test
    fun `a bound peer cannot flood the gateway, nor can everyone together`() = runBlocking<Unit> {
        var now = 1_000L
        var publishes = 0
        val gateway = MeshGateway({ true }, { _, _ -> publishes++; true }, { now })
        // Refused before any parsing, so a flood costs nothing but the count.
        repeat(MeshGateway.PER_PEER_PER_MINUTE) { gateway.onUplink("mallory", true, "{}", listOf("wss://relay.example")) }
        assertEquals("rate limited", (gateway.onUplink("mallory", true, "{}", listOf("wss://relay.example")) as MeshGateway.Outcome.Refused).reason)
        assertEquals("not an event", (gateway.onUplink("alice", true, "{}", listOf("wss://relay.example")) as MeshGateway.Outcome.Refused).reason)
        repeat(MeshGateway.ALL_PER_MINUTE) { i -> gateway.onUplink("peer$i", true, "{}", listOf("wss://relay.example")) }
        assertEquals("rate limited", (gateway.onUplink("someone new", true, "{}", listOf("wss://relay.example")) as MeshGateway.Outcome.Refused).reason)
        now += 60
        assertEquals("not an event", (gateway.onUplink("mallory", true, "{}", listOf("wss://relay.example")) as MeshGateway.Outcome.Refused).reason)
        assertEquals(0, publishes)
    }

    @Test
    fun `the sender hands a stuck event to an offering contact once, and nothing that already reached a relay`() = runBlocking<Unit> {
        val wrap = aliceWrites()
        val directory = MeshPeerDirectory()
        val carolPeer = MeshId.fit(byteArrayOf(0xC0.toByte()))
        val bobPeer = MeshId.fit(byteArrayOf(0xB0.toByte()))
        val sent = ArrayList<Pair<MeshId, GizaPayload?>>()
        var clock = Clock.System.now()
        val carrier = MeshCarrier(
            db, DatabaseNostrRepository(db, scope), directory,
            sender = { peer, plaintext -> sent += peer to GizaPayload.decode(plaintext.copyOfRange(1, plaintext.size)); true },
            activeKeyPair = { aliceKeys }, now = { clock },
        )
        directory.bind(BoundPeer(carol, carolPeer, clock.epochSeconds + 3_600))
        directory.bind(BoundPeer(bob, bobPeer, clock.epochSeconds + 3_600))
        carrier.onPayload(carolPeer, GizaPayload.GatewayOffer)
        carrier.onPayload(bobPeer, GizaPayload.GatewayOffer)

        // The relay rows are fresh: not stuck yet.
        carrier.uplinkStuck()
        assertTrue(sent.isEmpty())
        // A minute and more of relays failing: carol is asked, bob (the addressee) is not.
        clock += 2.minutes
        carrier.uplinkStuck()
        val uplink = assertIs<GizaPayload.Uplink>(sent.single().second)
        assertEquals(carolPeer, sent.single().first)
        assertTrue(uplink.relays.isNotEmpty())
        carrier.uplinkStuck()
        assertEquals(1, sent.size, "asked twice")

        // Once a relay has it, nobody is asked.
        sent.clear()
        db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(wrap.id).first().let { row ->
            db.broadcastNostrEventRequestDao().upsert(row.copy(status = BroadcastStatus.PUBLISHED))
        }
        val dave = MeshId.fit(byteArrayOf(0xD0.toByte()))
        directory.bind(BoundPeer(KeyPair().pubKey.toHexKey(), dave, clock.epochSeconds + 3_600))
        carrier.onPayload(dave, GizaPayload.GatewayOffer)
        carrier.uplinkStuck()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `gateway payloads round-trip`() {
        assertIs<GizaPayload.GatewayOffer>(GizaPayload.decode(GizaPayload.GatewayOffer.encode()))
        val up = assertIs<GizaPayload.Uplink>(GizaPayload.decode(GizaPayload.Uplink("{}", listOf("wss://a", "wss://b")).encode()))
        assertEquals(listOf("wss://a", "wss://b"), up.relays)
    }

    @Test
    fun `a handover that could not be sent is tried again, and one that went is not`() = runBlocking<Unit> {
        aliceWrites()
        val directory = MeshPeerDirectory()
        val carolPeer = MeshId.fit(byteArrayOf(0xC0.toByte()))
        var linkUp = false
        var attempts = 0
        val clock = Clock.System.now() + 2.minutes // the relay rows are a minute and more old
        val carrier = MeshCarrier(
            db, DatabaseNostrRepository(db, scope), directory,
            sender = { _, _ -> attempts++; linkUp },
            activeKeyPair = { aliceKeys }, now = { clock },
        )
        directory.bind(BoundPeer(carol, carolPeer, clock.epochSeconds + 3_600))
        carrier.onPayload(carolPeer, GizaPayload.GatewayOffer)
        carrier.uplinkStuck()
        assertEquals(1, attempts)
        carrier.uplinkStuck() // no link the first time: asked again
        assertEquals(2, attempts)
        linkUp = true
        carrier.uplinkStuck()
        carrier.uplinkStuck() // it went: not again
        assertEquals(3, attempts)
    }
}
