package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import mobi.giza.compose.extensions.toHex

/**
 * A proposal's state from the statements a device holds (docs/confederation.md, D8, as
 * docs/confederation-without-coordinator.md has the statements): the proposer has accepted by
 * proposing, and an answer counts only if it is addressed to every other group.
 */
class ConfederationStatusTest {
    private fun npub(n: Int): HexKey = PrivateKey(ByteArray(32).also { it[0] = 0x11; it[31] = n.toByte() }).publicKey().xOnly().value.toHex()

    private val agora = npub(1)
    private val polis = npub(2)
    private val ekklesia = npub(3)
    private val stranger = npub(4)
    private val admins = listOf(npub(21), npub(22), npub(23))
    private val createdAt = 1_790_000_000L
    private val expiresAt = createdAt + ConfederationKinds.DEFAULT_EXPIRY_SECONDS

    private val proposal = assertNotNull(
        ConfederationStatements.parseProposal(
            ConfederationStatements.proposal(
                agora, listOf(polis, ekklesia), 2, "Atlas", "ab".repeat(32), expiresAt,
                ConfederationAdminList.ofV2(null, agora, 2, admins)!!, createdAt,
            )
        )
    )

    private fun accept(group: HexKey, at: Long = createdAt + 10) =
        ConfederationStatements.acceptance(group, proposal, ConfederationAdminList.ofV2(proposal.id, group, 2, admins)!!, at)

    private fun reject(group: HexKey, at: Long = createdAt + 10) = ConfederationStatements.rejection(group, proposal, "", at)

    private fun status(vararg statements: Event, now: Long = createdAt + 100) = ConfederationStatus.of(proposal, statements.toList(), now)

    @Test
    fun `nobody has answered, and the proposer has accepted by proposing`() {
        val status = status()
        assertEquals(ConfederationProposalState.OPEN, status.state)
        assertEquals(ConfederationAnswer.ACCEPTED, status.answerOf(agora))
        assertEquals(listOf(polis, ekklesia), status.waitingOn)
        assertEquals(mapOf(agora to proposal.id), status.acceptanceIds)
    }

    @Test
    fun `every group accepted, each with its admins`() {
        val polisAccepts = accept(polis)
        val status = status(polisAccepts, accept(ekklesia))
        assertEquals(ConfederationProposalState.ACCEPTED, status.state)
        assertEquals(setOf(agora, polis, ekklesia), status.adminLists.keys)
        assertEquals(polisAccepts.id, status.acceptanceIds[polis])
        assertEquals(proposal.id, status.adminLists.getValue(agora).proposalId, "the proposer's list is bound to its proposal")
    }

    @Test
    fun `one rejection ends it`() {
        assertEquals(ConfederationProposalState.REJECTED, status(accept(polis), reject(ekklesia)).state)
    }

    @Test
    fun `a group that accepted and rejected has rejected`() {
        val status = status(accept(polis), reject(polis), accept(ekklesia))
        assertEquals(ConfederationProposalState.REJECTED, status.state)
        assertEquals(ConfederationAnswer.REJECTED, status.answerOf(polis))
        assertNull(status.acceptances[polis])
    }

    @Test
    fun `an answer from a group the proposal does not name counts for nothing`() {
        val outsider = ConfederationStatements.rejection(stranger, proposal, "", createdAt + 10)
        assertEquals(ConfederationProposalState.OPEN, status(outsider).state)
    }

    @Test
    fun `an answer that leaves a group out counts for nothing`() {
        val whispered = ConfederationStatements.parseAnswer(accept(polis))!!.let { answer ->
            val tags = arrayOf(arrayOf("p", agora), arrayOf("e", proposal.id))
            com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler.assembleRumor<Event>(
                polis,
                com.vitorpamplona.quartz.nip01Core.signers.EventTemplate(answer.createdAt, ConfederationKinds.ACCEPTANCE, tags, answer.admins!!.encode()),
            )
        }
        assertEquals(ConfederationAnswer.WAITING, status(whispered, accept(ekklesia)).answerOf(polis), "Ekklesia never heard it")
    }

    @Test
    fun `expired with nobody rejecting`() {
        assertEquals(ConfederationProposalState.EXPIRED, status(accept(polis), now = expiresAt).state)
        assertEquals(ConfederationProposalState.EXPIRED, status(accept(polis), now = expiresAt + 1).state)
    }

    @Test
    fun `accepted in time stays accepted after the expiry`() {
        assertEquals(ConfederationProposalState.ACCEPTED, status(accept(polis), accept(ekklesia), now = expiresAt + 1000).state)
    }

    @Test
    fun `an acceptance made after the expiry counts for nothing`() {
        assertEquals(ConfederationProposalState.EXPIRED, status(accept(polis), accept(ekklesia, at = expiresAt + 1), now = expiresAt + 10).state)
    }

    @Test
    fun `the proposing group withdraws, and nobody else can`() {
        assertEquals(ConfederationProposalState.WITHDRAWN, status(ConfederationStatements.withdrawal(agora, proposal, "", createdAt + 20)).state)
        val notTheirs = ConfederationStatements.withdrawal(polis, proposal, "", createdAt + 20)
        assertEquals(ConfederationProposalState.OPEN, status(notTheirs).state)
    }

    @Test
    fun `an admin list upstream would refuse is never made`() {
        assertNull(ConfederationAdminList.ofV2(null, agora, 1, admins), "a threshold of one")
        assertNull(ConfederationAdminList.ofV2(null, agora, 4, admins), "more than its admins")
        assertNull(ConfederationAdminList.ofV2(null, agora, 2, listOf("not a key", admins[0])))
    }
}
