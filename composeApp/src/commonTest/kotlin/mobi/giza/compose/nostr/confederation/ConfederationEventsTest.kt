package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent.Invitee

/** The confederation's wire format, read and written (docs/confederation.md, Phase 2). */
class ConfederationEventsTest {
    private fun key(n: Int): PrivateKey = PrivateKey(ByteArray(32).also { it[31] = n.toByte(); it[0] = 0x11 })
    private fun npub(n: Int): HexKey = key(n).publicKey().xOnly().value.toHex()

    private val agora = npub(1)
    private val polis = npub(2)
    private val ekklesia = npub(3)
    private val coordinator = key(9)
    private val coordinatorPub = npub(9)
    private val admins = listOf(npub(21), npub(22), npub(23))

    private val createdAt = 1_790_000_000L
    private val expiresAt = createdAt + ConfederationKinds.DEFAULT_EXPIRY_SECONDS

    private fun event(kind: Kind, author: HexKey, tags: Array<Array<String>>, content: String = "", id: String = "1".repeat(64), at: Long = createdAt) =
        Event(id, author, at, kind, tags, content, "")

    private fun proposalTags(
        groups: List<HexKey> = listOf(agora, polis, ekklesia),
        threshold: Int = 2,
        nonce: String = "ab".repeat(32),
    ) = ConfederationProposalEvent.assembleTags(
        groups = groups.map { Invitee(it, "wss://relay.example") },
        coordinator = coordinatorPub,
        threshold = threshold,
        name = "Atlas",
        nonce = nonce,
        expiresAt = expiresAt,
    )

    private val proposalEvent = event(ConfederationKinds.PROPOSAL, agora, proposalTags(), id = "a".repeat(64))
    private val proposal = assertNotNull(ConfederationProposalEvent.parse(proposalEvent))

    // --- proposals

    @Test
    fun `a proposal reads back what was written`() {
        assertEquals(agora, proposal.proposingGroup)
        assertEquals(listOf(agora, polis, ekklesia), proposal.groupPublicKeys)
        assertEquals("wss://relay.example", proposal.relayHintFor(polis))
        assertEquals(coordinatorPub, proposal.coordinator)
        assertEquals(2, proposal.threshold)
        assertEquals("Atlas", proposal.name)
        assertEquals(expiresAt, proposal.expiresAt)
    }

    @Test
    fun `a proposal its author is not on is not one`() {
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, npub(4), proposalTags())))
    }

    @Test
    fun `one group is not a confederation`() {
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, proposalTags(listOf(agora)))))
    }

    @Test
    fun `a group listed twice is refused`() {
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, proposalTags(listOf(agora, polis, polis)))))
    }

    @Test
    fun `the outer threshold is between two and the number of groups`() {
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, proposalTags(threshold = 1))))
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, proposalTags(threshold = 4))))
        assertNotNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, proposalTags(threshold = 3))))
    }

    @Test
    fun `a threshold written oddly is refused rather than read`() {
        val tags = proposalTags().map { if (it[0] == "threshold") arrayOf("threshold", "02") else it }.toTypedArray()
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, tags)))
    }

    @Test
    fun `a group that is not a key is refused`() {
        val tags = proposalTags(listOf(agora, polis, "f".repeat(64)))
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, tags)))
    }

    @Test
    fun `a proposal that has expired before it was made is refused`() {
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, proposalTags(), at = expiresAt)))
    }

    @Test
    fun `two names is no name`() {
        val tags = proposalTags() + arrayOf(arrayOf("name", "Other"))
        assertNull(ConfederationProposalEvent.parse(event(ConfederationKinds.PROPOSAL, agora, tags)))
    }

    // --- the admin list

    @Test
    fun `an admin list is the same bytes in any order`() {
        val one = ConfederationAdminList.of(proposal.id, polis, 2, admins)!!
        val other = ConfederationAdminList.of(proposal.id, polis, 2, admins.reversed() + admins[0])!!
        assertEquals(one.encode(), other.encode())
        assertEquals(one, ConfederationAdminList.decode(one.encode()))
    }

    @Test
    fun `an admin list decodes only from its own encoding`() {
        val text = ConfederationAdminList.of(proposal.id, polis, 2, admins)!!.encode()
        assertNull(ConfederationAdminList.decode(text.replace(",", ", ")))
        assertNull(ConfederationAdminList.decode(text.replace("\"v\":1", "\"v\":3")))
        val unsorted = text.replace("${admins.sorted()[0]}\",\"${admins.sorted()[1]}", "${admins.sorted()[1]}\",\"${admins.sorted()[0]}")
        assertNull(ConfederationAdminList.decode(unsorted))
    }

    @Test
    fun `an admin list upstream would refuse is never made`() {
        assertNull(ConfederationAdminList.of(proposal.id, polis, 1, admins), "t_g is at least two")
        assertNull(ConfederationAdminList.of(proposal.id, polis, 4, admins), "and at most the admins there are")
    }

    // --- the seal

    private val e = ByteArray(32) { 7 }
    private val list = ConfederationAdminList.of(proposal.id, polis, 2, admins)!!

    @Test
    fun `a seal reproduces from the same list and the same secret`() {
        val sealed = ConfederationSeal.seal(e, coordinatorPub, list)
        assertTrue(ConfederationSeal.reproduces(e, coordinatorPub, list, sealed.content, sealed.ephemeralPublicKey))
    }

    @Test
    fun `a seal does not reproduce from any other list`() {
        val sealed = ConfederationSeal.seal(e, coordinatorPub, list)
        val others = listOf(
            ConfederationAdminList.of(proposal.id, polis, 2, admins + npub(24)),
            ConfederationAdminList.of(proposal.id, polis, 2, admins.drop(1)),
            ConfederationAdminList.of(proposal.id, polis, 3, admins),
            ConfederationAdminList.of("b".repeat(64), polis, 2, admins),
        )
        others.forEach { other ->
            assertFalse(ConfederationSeal.reproduces(e, coordinatorPub, other!!, sealed.content, sealed.ephemeralPublicKey), "$other")
        }
        assertFalse(ConfederationSeal.reproduces(e, npub(8), list, sealed.content, sealed.ephemeralPublicKey), "another coordinator")
        assertFalse(ConfederationSeal.reproduces(ByteArray(32) { 8 }, coordinatorPub, list, sealed.content, sealed.ephemeralPublicKey), "another secret")
    }

    @Test
    fun `the coordinator opens it, and the conversation key opens it for anyone it is given to`() {
        val sealed = ConfederationSeal.seal(e, coordinatorPub, list)
        val conversationKey = ConfederationSeal.conversationKey(coordinator.value.toByteArray(), sealed.ephemeralPublicKey)
        assertEquals(list, ConfederationSeal.open(conversationKey, sealed.content))
        // and quartz's own decrypt agrees, from the other side
        assertEquals(
            list.encode(),
            Nip44v2().decrypt(sealed.content, coordinator.value.toByteArray(), sealed.ephemeralPublicKey.hexToByteArray()),
        )
    }

    @Test
    fun `nobody else opens it`() {
        val sealed = ConfederationSeal.seal(e, coordinatorPub, list)
        val wrong = ConfederationSeal.conversationKey(key(8).value.toByteArray(), sealed.ephemeralPublicKey)
        assertNull(ConfederationSeal.open(wrong, sealed.content))
    }

    // --- answers and the state they add up to

    private var nextId = 0
    private fun accept(group: HexKey, at: Long = createdAt + 10): Event {
        val sealed = ConfederationSeal.seal(e, coordinatorPub, ConfederationAdminList.of(proposal.id, group, 2, admins)!!)
        return event(
            ConfederationKinds.ACCEPTANCE, group,
            ConfederationProposalAcceptanceEvent.assembleTags(proposal.id, null, agora, coordinatorPub, sealed.ephemeralPublicKey),
            sealed.content, id = (++nextId).toString().padStart(64, '0'), at = at,
        )
    }

    private fun reject(group: HexKey, at: Long = createdAt + 10) = event(
        ConfederationKinds.REJECTION, group,
        ConfederationProposalRejectionEvent.assembleTags(proposal.id, null, agora), "Not for us",
        id = (++nextId).toString().padStart(64, '0'), at = at,
    )

    private fun withdraw(group: HexKey = agora) = event(
        ConfederationKinds.WITHDRAWAL, group,
        ConfederationProposalWithdrawalEvent.assembleTags(proposal.id, null, proposal.groupPublicKeys), "",
        id = (++nextId).toString().padStart(64, '0'), at = createdAt + 20,
    )

    private fun status(vararg events: Event, now: Long = createdAt + 100) =
        ConfederationStatus.of(proposal, events.toList(), now)

    @Test
    fun `an acceptance reads back and answers its proposal`() {
        val acceptance = assertNotNull(ConfederationProposalAcceptanceEvent.parse(accept(polis)))
        assertEquals(polis, acceptance.group)
        assertEquals(proposal.id, acceptance.proposalId)
        assertTrue(ConfederationProposalAcceptanceEvent.answers(acceptance, proposal))
    }

    @Test
    fun `nobody has answered`() {
        val status = status()
        assertEquals(ConfederationProposalState.OPEN, status.state)
        assertEquals(listOf(agora, polis, ekklesia), status.waitingOn)
    }

    @Test
    fun `every group accepted`() {
        val status = status(accept(agora), accept(polis), accept(ekklesia))
        assertEquals(ConfederationProposalState.ACCEPTED, status.state)
        assertEquals(setOf(agora, polis, ekklesia), status.acceptances.keys)
    }

    @Test
    fun `one rejection ends it`() {
        assertEquals(ConfederationProposalState.REJECTED, status(accept(agora), accept(polis), reject(ekklesia)).state)
    }

    @Test
    fun `a group that accepted and rejected has rejected`() {
        val status = status(accept(agora), accept(polis), accept(ekklesia), reject(polis))
        assertEquals(ConfederationProposalState.REJECTED, status.state)
        assertEquals(ConfederationAnswer.REJECTED, status.answerOf(polis))
    }

    @Test
    fun `an answer from a group not on the proposal counts for nothing`() {
        assertEquals(ConfederationProposalState.OPEN, status(accept(agora), reject(npub(4))).state)
    }

    @Test
    fun `an acceptance not addressed to the coordinator counts for nothing`() {
        val stray = accept(polis).let { it.copy(tags = it.tags.filterNot { t -> t[0] == "p" && t[1] == coordinatorPub }.toTypedArray()) }
        assertEquals(ConfederationAnswer.WAITING, status(stray).answerOf(polis))
    }

    @Test
    fun `expired with nobody rejecting`() {
        assertEquals(ConfederationProposalState.EXPIRED, status(accept(agora), now = expiresAt + 1).state)
    }

    @Test
    fun `accepted in time stays accepted after the expiry`() {
        assertEquals(
            ConfederationProposalState.ACCEPTED,
            status(accept(agora), accept(polis), accept(ekklesia), now = expiresAt + 1).state,
        )
    }

    @Test
    fun `an acceptance made after the expiry counts for nothing`() {
        val status = status(accept(agora), accept(polis), accept(ekklesia, at = expiresAt + 1), now = expiresAt + 2)
        assertEquals(ConfederationProposalState.EXPIRED, status.state)
    }

    @Test
    fun `the proposing group withdraws, and nobody else can`() {
        assertEquals(ConfederationProposalState.WITHDRAWN, status(accept(agora), withdraw()).state)
        assertEquals(ConfederationProposalState.OPEN, status(accept(agora), withdraw(polis)).state)
    }

    private fun Event.copy(tags: Array<Array<String>>) = Event(id, pubKey, createdAt, kind, tags, content, sig)
}
