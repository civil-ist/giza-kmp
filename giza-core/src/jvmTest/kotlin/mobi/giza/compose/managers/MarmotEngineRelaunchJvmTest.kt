package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.vectors.scenario.GizaScenarioClient
import mobi.giza.compose.nostr.vectors.scenario.ScenarioRelayBus

/**
 * `GizaDatabase.relaunchMarmotEngine`: the engine ends as the process ending would end it, and the
 * next one restores itself from the rows, as the app's first Marmot call after a launch does.
 *
 * Each client is a whole app over its own in-memory database ([GizaScenarioClient]), so what a
 * relaunch keeps is only what is stored: if the engine held anything the rows do not, these fail.
 */
class MarmotEngineRelaunchJvmTest {

    private val clients = linkedMapOf<String, GizaScenarioClient>()
    private val bus = ScenarioRelayBus { clients.keys }
    private val labels = mutableMapOf<HexKey, String>()

    private val alice = client("alice")
    private val bob = client("bob")
    private val carol = client("carol")

    private fun client(label: String) =
        GizaScenarioClient(label, bus, labelOf = { labels[it] ?: it.take(8) }).also { clients[label] = it; labels[it.hex] = label }

    @AfterTest
    fun close() = clients.values.forEach { it.close() }

    /** A current-profile room [creator] founds with [members], every member in it at epoch 1. */
    private suspend fun found(creator: GizaScenarioClient, vararg members: GizaScenarioClient): String {
        clients.values.forEach { it.start(clients.values.toList()) }
        val roomId = KeyPair().pubKey.toHexKey()
        val created = MarmotGroupFactory.create(
            creator = creator.keyPair, roomId = roomId, name = "relaunch", description = null,
            adminPublicKeys = listOf(creator.hex), relays = Relays.DefaultDMRelayList.map { it.url },
            profile = MarmotProfile.CURRENT,
        )
        assertNotNull(
            creator.chat.getOrCreateChatRoom(
                chatRoomId = roomId, activeUserPublicKey = creator.hex, relayHint = null, defaultSubject = "relaunch",
                description = null, mlsGroupState = created.group.saveState().encodeTls().toHexKey(),
            )
        )
        creator.chat.recordMarmotRouting(chatRoomId = roomId, routingId = created.routingId)
        creator.chat.reconcileAdmins(roomId)
        val packages = members.map { it.hex to creator.fetchKeyPackage(it) }
        creator.publishing("create", roomId) { creator.chat.addMembers(creator.requireRoom(roomId), packages) }
        creator.publications.toList().forEach { creator.acknowledge(it, accepted = true) }
        deliver(roomId, *members)
        (listOf(creator) + members).forEach { assertEquals(1L, epoch(it, roomId), "${it.label} did not reach epoch 1") }
        return roomId
    }

    private suspend fun send(sender: GizaScenarioClient, roomId: String, text: String) {
        sender.chat.sendChatMessage(text, sender.requireRoom(roomId))
        sender.flushUntagged()
    }

    private suspend fun deliver(roomId: String, vararg to: GizaScenarioClient) {
        bus.deliverAll()
        to.forEach { it.tick(listOf(roomId)) }
    }

    private suspend fun epoch(client: GizaScenarioClient, roomId: String): Long? = client.liveGroup(roomId)?.epoch

    private suspend fun received(client: GizaScenarioClient, roomId: String): List<String> =
        client.db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }
            .filter { it.messageType == ChatMessage.TYPE_MESSAGE }
            .sortedBy { it.id }
            .map { it.content }

    @Test
    fun `messages and the epoch survive a relaunch mid-conversation, and the room keeps working`() = runBlocking {
        val roomId = found(alice, bob)
        send(bob, roomId, "before")
        deliver(roomId, alice)
        val before = alice.db.marmotEngine

        alice.restart()

        assertNotSame(before, alice.db.marmotEngine, "the relaunch kept the old engine")
        assertFalse(before.isActive, "the old engine still runs")
        assertEquals(1L, epoch(alice, roomId))
        assertEquals(listOf("before"), received(alice, roomId))

        // Both directions still decrypt: the sender ratchets came back from the rows.
        send(bob, roomId, "after")
        deliver(roomId, alice)
        send(alice, roomId, "reply")
        deliver(roomId, bob)
        assertEquals(listOf("before", "after"), received(alice, roomId).filter { it != "reply" })
        assertTrue("reply" in received(bob, roomId), "bob could not read what alice sent after relaunching")
    }

    @Test
    fun `a commit pending at the relaunch is restored, and a late OK installs it`() = runBlocking {
        val roomId = found(alice, bob)
        alice.publishing("add", roomId) { alice.chat.inviteMember(alice.requireRoom(roomId), carol.hex, alice.fetchKeyPackage(carol)) }
        val pending = alice.publications.single { it.label == "add" }
        assertNotNull(pending.commitEventId, "the invite made no commit")
        assertEquals(1L, epoch(alice, roomId), "the commit was applied before any relay took it")

        alice.restart()

        val routingId = alice.requireRoom(roomId).routingId
        val gate = alice.db.marmotEngine.gate
        assertTrue(gate.pendingFor(routingId).isNotEmpty(), "the obligation was not restored")
        assertFalse(gate.canPrepareLocalCommit(routingId), "a second commit could fork the pending one")
        assertEquals(1L, epoch(alice, roomId))

        // The relay's OK, reaching the relaunched app: installed, and carol's Welcome follows.
        alice.acknowledge(pending, accepted = true)
        deliver(roomId, bob, carol)
        listOf(alice, bob, carol).forEach { assertEquals(2L, epoch(it, roomId), "${it.label} is not at epoch 2") }
        assertTrue(gate.canPrepareLocalCommit(routingId))

        send(carol, roomId, "carol is in")
        deliver(roomId, alice, bob)
        assertTrue("carol is in" in received(alice, roomId))
        assertTrue("carol is in" in received(bob, roomId))
    }

    @Test
    fun `inbound delivered before the relaunch is read after it, once`() = runBlocking {
        val roomId = found(alice, bob)
        send(bob, roomId, "waiting")
        bus.deliverAll()
        // Delivered to alice's inbox and not yet read when the process ends.
        assertEquals(1, bus.inbox("alice").size)

        alice.restart()
        alice.tick(listOf(roomId))

        assertEquals(listOf("waiting"), received(alice, roomId))
        assertEquals(1L, epoch(alice, roomId))
        assertTrue(alice.refusals.isEmpty(), "alice refused: ${alice.refusals}")
    }
}
