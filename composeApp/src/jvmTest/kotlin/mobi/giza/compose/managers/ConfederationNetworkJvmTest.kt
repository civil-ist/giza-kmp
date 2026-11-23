package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * Three groups agreeing, or not, to form a confederation, end to end, with nobody coordinating it
 * (docs/confederation-without-coordinator.md, Phases 3 to 5): each group's statement signed by its
 * quorum and sealed to every group's inbox, every device's own refusals, and the relays stood in
 * for by handing every wrap to every device. Afterwards every admin's device in every group holds
 * the same statements, computes the same state, and reads every group's admins.
 */
class ConfederationNetworkJvmTest {
    private val network = ConfederationTestGroups()
    private val agora = network.groups[0]
    private val polis = network.groups[1]
    private val ekklesia = network.groups[2]

    @BeforeTest
    fun setUp() = runBlocking { network.setUp() }

    @AfterTest
    fun close() = network.close()

    private suspend fun proposeAtlas(): HexKey {
        network.signed(agora) { device ->
            ConfederationManager.proposeConfederation(
                device.db, device.room(), device.publicKey,
                invitees = listOf(polis.roomId, ekklesia.roomId),
                threshold = 2, name = "Atlas",
                expiresAt = Clock.System.now().epochSeconds + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
            ).id
        }
        return network.everyDevice.first().db.confederationDao().getProposals().single().id
    }

    private suspend fun states(proposalId: HexKey) = network.everyDevice.map { ConfederationManager.status(it.db, proposalId)?.state }.toSet()

    @Test
    fun `the proposal reaches every admin of every group, and nothing is sent bare`() = runBlocking<Unit> {
        val proposalId = proposeAtlas()
        assertEquals(setOf(ConfederationProposalState.OPEN), states(proposalId))
        network.everyDevice.forEach { device ->
            val row = assertNotNull(device.db.confederationDao().getEvent(proposalId), "on ${device.name}")
            assertEquals("", com.vitorpamplona.quartz.nip01Core.core.Event.fromJson(row.eventJson).sig, "a rumor, never a public event")
            assertEquals(emptyList(), device.db.confederationDao().observeUnpublished().first(), "nothing owed to public relays")
        }
        // Nobody's inbox shows it as a conversation.
        network.everyDevice.forEach { assertEquals(emptyList(), it.db.groupInboxDao().getMessages(it.harness().roomId)) }
    }

    private fun GroupInboxHarness.Device.harness() = network.groups.first { g -> g.devices.contains(this) }.harness

    @Test
    fun `one group declining ends it for every device on every group`() = runBlocking {
        val proposalId = proposeAtlas()
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        network.signed(ekklesia) { ConfederationManager.proposeRejection(it.db, it.room(), it.publicKey, proposalId, "Not this year").id }

        assertEquals(setOf(ConfederationProposalState.REJECTED), states(proposalId))
    }

    @Test
    fun `every group accepting is seen by every device, and every admin reads every group's admins`() = runBlocking<Unit> {
        val proposalId = proposeAtlas()
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        network.signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }

        assertEquals(setOf(ConfederationProposalState.ACCEPTED), states(proposalId))
        network.everyDevice.forEach { device ->
            val lists = assertNotNull(ConfederationManager.status(device.db, proposalId)).adminLists
            network.groups.forEach { group ->
                val list = assertNotNull(lists[group.roomId], "${device.name} reads ${group.name}'s")
                assertEquals(group.members.sorted(), list.admins)
                assertEquals(2, list.threshold)
            }
        }
    }

    @Test
    fun `each group's room has a line for the proposal and for every answer`() = runBlocking {
        val proposalId = proposeAtlas()
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }

        val lines = ekklesia.devices[2].db.chatMessageDao().getChatMessagesByChatRoomId(ekklesia.roomId)
            .map { it.chatMessage.messageType }
            .filter { it in ChatMessage.CONFEDERATION_TYPES }
        // Agora's proposal, which is its acceptance too, and Polis's acceptance.
        assertEquals(listOf(ChatMessage.TYPE_CONFEDERATION_ACCEPTED, ChatMessage.TYPE_CONFEDERATION_PROPOSED).sorted(), lines.sorted())
    }

    @Test
    fun `every admin's device says what forming it would take, not one coordinator's`() = runBlocking<Unit> {
        val proposalId = proposeAtlas()
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        network.signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }

        network.everyDevice.forEach { device ->
            val outcome = assertNotNull(ConfederationManager.outcome(device.db, proposalId), "on ${device.name}")
            assertTrue(outcome.ready, "${outcome.problems}")
            assertEquals(9, outcome.roleCount)
            assertEquals(emptyMap(), outcome.overlaps)
        }
    }

    @Test
    fun `a device that missed the proposal answers from the invitation its signing proposal carries`() = runBlocking<Unit> {
        // Polis's second admin never hears the proposal.
        val forgetful = polis.devices[1]
        network.signed(agora, except = setOf(forgetful)) { device ->
            ConfederationManager.proposeConfederation(
                device.db, device.room(), device.publicKey,
                invitees = listOf(polis.roomId, ekklesia.roomId), threshold = 2, name = "Atlas",
                expiresAt = Clock.System.now().epochSeconds + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
            ).id
        }
        val proposalId = agora.devices[0].db.confederationDao().getProposals().single().id
        assertEquals(null, ConfederationManager.proposal(forgetful.db, proposalId))

        // It is Polis's approver all the same: the acceptance's signing proposal carries the invitation.
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        assertNotNull(ConfederationManager.proposal(forgetful.db, proposalId), "filed from the carried invitation")
    }

    @Test
    fun `a group that has announced no inbox cannot be invited`() = runBlocking<Unit> {
        val withoutInbox = ConfederationTestGroups(names = listOf("Stoa", "Lyceum"), keySeries = 1)
        try {
            withoutInbox.setUp(withoutInbox = setOf("Lyceum"))
            val stoa = withoutInbox.groups[0]
            val device = stoa.devices[0]
            val failure = assertFailsWith<IllegalStateException> {
                ConfederationManager.proposeConfederation(
                    device.db, device.room(), device.publicKey,
                    invitees = listOf(withoutInbox.groups[1].roomId), threshold = 2, name = "Atlas",
                    expiresAt = Clock.System.now().epochSeconds + ConfederationKinds.DEFAULT_EXPIRY_SECONDS,
                )
            }
            assertTrue(failure.message!!.contains("has announced no inbox"), failure.message)
        } finally {
            withoutInbox.close()
        }
    }

    // ---- docs/confederation-dkg-inboxes.md, Phase 8: forming it with no NIP-17 room ----------------

    @Test
    fun `the groups form the confederation over their own rooms and inboxes, with one group's first admin never carrying`() = runBlocking<Unit> {
        val proposalId = proposeAtlas()
        network.signed(polis) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        network.signed(ekklesia) { ConfederationManager.proposeAcceptance(it.db, it.room(), it.publicKey, proposalId).id }
        assertEquals(setOf(ConfederationProposalState.ACCEPTED), states(proposalId))

        val idle = polis.devices.minBy { it.publicKey }
        val owedBefore = idle.db.groupInboxDao().getPublicationsForRoom(polis.roomId).size
        network.everyDevice.forEach { ConfederationRitualManager.join(it.db, proposalId, it.publicKey, it.secret) }
        network.pumpConfederation(at = Clock.System.now() + 10.minutes, noCarry = setOf(idle))

        val ceremonies = network.everyDevice.associateWith { it.db.confederationCeremonyDao().getLatestForProposal(proposalId) }
        ceremonies.forEach { (device, ceremony) ->
            assertEquals(mobi.giza.compose.database.model.ConfederationCeremonyStage.COMPLETE, ceremony?.stage, "${device.name}: ${ceremony?.failureReason}")
        }
        assertEquals(1, ceremonies.values.map { it!!.confederationPublicKey }.toSet().size, "one key on all nine devices")
        network.everyDevice.forEach { device ->
            val formed = assertNotNull(device.db.confederationCeremonyDao().getConfederationForProposal(proposalId), "${device.name} holds the record")
            assertTrue(ConfederationFormation.verifies(formed))
        }

        // No NIP-17 room, and nothing as a gift wrap: the rounds went through the groups.
        val people = network.everyDevice.map { it.publicKey }.toSet()
        network.everyDevice.forEach { device ->
            kotlin.test.assertNull(device.db.chatRoomDao().findChatRoomById(mobi.giza.compose.database.model.ChatRoom.deriveChatRoomId(people)), "${device.name}")
            assertEquals(emptyList(), device.db.giftWrapPayloadDao().getByKinds(mobi.giza.compose.nostr.confederation.ConfederationRitualEvents.ALL.toList()))
        }
        assertEquals(owedBefore, idle.db.groupInboxDao().getPublicationsForRoom(polis.roomId).size, "Polis's first admin carried nothing; its next admins did")
    }
}
