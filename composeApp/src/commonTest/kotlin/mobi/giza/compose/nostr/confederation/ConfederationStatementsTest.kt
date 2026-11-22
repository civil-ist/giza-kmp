package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mobi.giza.compose.extensions.toHex

/** The statements groups send each other, and what every device derives from them (docs/confederation-without-coordinator.md, Phase 2). */
class ConfederationStatementsTest {
    private fun npub(n: Int): HexKey = PrivateKey(ByteArray(32).also { it[0] = 0x13; it[31] = n.toByte() }).publicKey().xOnly().value.toHex()

    private val agora = npub(1)
    private val polis = npub(2)
    private val ekklesia = npub(3)
    private val admins = listOf(npub(21), npub(22), npub(23))
    private val createdAt = 1_790_000_000L
    private val expiresAt = createdAt + ConfederationKinds.DEFAULT_EXPIRY_SECONDS

    private fun own(group: HexKey = agora, threshold: Int = 2) = ConfederationAdminList.ofV2(null, group, threshold, admins)!!

    private fun proposalRumor(
        others: List<HexKey> = listOf(polis, ekklesia),
        threshold: Int = 2,
        admins: ConfederationAdminList = own(),
    ) = ConfederationStatements.proposal(agora, others, threshold, "Atlas", "ab".repeat(32), expiresAt, admins, createdAt)

    private fun proposal() = assertNotNull(ConfederationStatements.parseProposal(proposalRumor()))

    /** [rumor] with its tags or content changed, and its id made to match, as a sender would. */
    private fun rewritten(rumor: Event, tags: Array<Array<String>> = rumor.tags, content: String = rumor.content): Event {
        val id = EventHasher.hashId(rumor.pubKey, rumor.createdAt, rumor.kind, tags, content)
        return Event(id, rumor.pubKey, rumor.createdAt, rumor.kind, tags, content, "")
    }

    @Test
    fun `a proposal round-trips, its proposer first and its own admins bound to it`() {
        val rumor = proposalRumor()
        assertEquals("", rumor.sig, "a rumor is unsigned")
        val parsed = assertNotNull(ConfederationStatements.parseProposal(rumor))
        assertEquals(listOf(agora, polis, ekklesia), parsed.groups)
        assertEquals(2, parsed.threshold)
        assertEquals("Atlas", parsed.name)
        assertEquals(rumor.id, parsed.proposerAdmins.proposalId)
        assertEquals(admins.sorted(), parsed.proposerAdmins.admins)
        assertEquals(listOf(polis, ekklesia), parsed.othersThan(agora))
        assertTrue(rumor.tags.none { it[0] == "coordinator" }, "no person is named")
    }

    @Test
    fun `a proposer's own list has no proposal in it, and one that does is refused`() {
        val rumor = proposalRumor()
        assertTrue(!rumor.content.contains("\"proposal\""), rumor.content)
        val bound = ConfederationAdminList.ofV2("cd".repeat(32), agora, 2, admins)!!.encode()
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, content = bound)))
    }

    @Test
    fun `a proposal that is malformed in any one way is no proposal`() {
        val rumor = proposalRumor()
        val tags = rumor.tags
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, tags = tags.filter { it[0] != "p" }.toTypedArray())), "one group is a group")
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, tags = tags + arrayOf(arrayOf("p", polis)))), "a group named twice")
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, tags = tags + arrayOf(arrayOf("p", agora)))), "the proposer names itself")
        assertNull(ConfederationStatements.parseProposal(proposalRumor(threshold = 4)), "T above N")
        assertNull(ConfederationStatements.parseProposal(proposalRumor(threshold = 1)), "T below two")
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, tags = tags.filter { it[0] != "nonce" }.toTypedArray())), "no nonce")
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, tags = tags + arrayOf(arrayOf("e", "ab".repeat(32))))), "a proposal answers nothing")
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, content = own(group = polis).encode())), "another group's admins")
        assertNull(ConfederationStatements.parseProposal(rewritten(rumor, content = "{\"v\":2}")), "no admins at all")
    }

    @Test
    fun `an acceptance names its proposal and every other group, and carries its group's admins`() {
        val proposal = proposal()
        val list = ConfederationAdminList.ofV2(proposal.id, polis, 2, admins)!!
        val rumor = ConfederationStatements.acceptance(polis, proposal, list, createdAt + 10)
        val answer = assertNotNull(ConfederationStatements.parseAnswer(rumor))
        assertTrue(answer.isAcceptance)
        assertEquals(proposal.id, answer.proposalId)
        assertEquals(setOf(agora, ekklesia), answer.addressees.toSet())
        assertEquals(list, answer.admins)
        assertTrue(answer.answers(proposal))
        assertEquals(proposal.id, ConfederationStatements.proposalIdOf(rumor))
    }

    @Test
    fun `an acceptance whose list is not its own, or not for this proposal, is no acceptance`() {
        val proposal = proposal()
        val rumor = ConfederationStatements.acceptance(polis, proposal, ConfederationAdminList.ofV2(proposal.id, polis, 2, admins)!!, createdAt + 10)
        assertNull(ConfederationStatements.parseAnswer(rewritten(rumor, content = ConfederationAdminList.ofV2(proposal.id, ekklesia, 2, admins)!!.encode())))
        assertNull(ConfederationStatements.parseAnswer(rewritten(rumor, content = ConfederationAdminList.ofV2("cd".repeat(32), polis, 2, admins)!!.encode())))
        assertNull(ConfederationStatements.parseAnswer(rewritten(rumor, content = ConfederationAdminList.of(proposal.id, polis, 2, admins)!!.encode())), "a version 1 list was a coordinator's")
    }

    @Test
    fun `an answer to only some of the groups does not answer the proposal`() {
        val proposal = proposal()
        val rumor = ConfederationStatements.rejection(polis, proposal, "Not this year", createdAt + 10)
        val answer = assertNotNull(ConfederationStatements.parseAnswer(rumor))
        assertEquals("Not this year", answer.reason)
        assertTrue(answer.answers(proposal))
        val toAgoraOnly = assertNotNull(ConfederationStatements.parseAnswer(rewritten(rumor, tags = arrayOf(arrayOf("p", agora), arrayOf("e", proposal.id)))))
        assertTrue(!toAgoraOnly.answers(proposal), "Ekklesia would never hear it")
    }

    @Test
    fun `a withdrawal is the proposer's, to everybody`() {
        val proposal = proposal()
        val answer = assertNotNull(ConfederationStatements.parseAnswer(ConfederationStatements.withdrawal(proposal, "", createdAt + 20)))
        assertEquals(agora, answer.group)
        assertEquals(setOf(polis, ekklesia), answer.addressees.toSet())
    }

    @Test
    fun `an admin list's bytes do not depend on the order it was given in`() {
        assertEquals(
            ConfederationAdminList.ofV2(null, agora, 2, admins)!!.encode(),
            ConfederationAdminList.ofV2(null, agora, 2, admins.reversed())!!.encode(),
        )
        val text = ConfederationAdminList.ofV2(null, agora, 2, admins)!!.encode()
        assertEquals(text, ConfederationAdminList.decode(text)!!.encode())
        assertNull(ConfederationAdminList.decode(text.replace("\"v\":2", "\"v\":3")))
    }

    @Test
    fun `the attestation is the same for the same statements and different for any one changed`() {
        val ids = listOf("11".repeat(32), "22".repeat(32))
        val ref = ConfederationAttestation.attestationRef("aa".repeat(32), ids)
        assertEquals(ref, ConfederationAttestation.attestationRef("aa".repeat(32), ids))
        assertNotEquals(ref, ConfederationAttestation.attestationRef("aa".repeat(32), listOf("11".repeat(32), "23".repeat(32))))
        assertNotEquals(ref, ConfederationAttestation.attestationRef("aa".repeat(32), ids.reversed()), "groupId order matters")
        assertNotEquals(ref, ConfederationRosterBuilder.attestationRef("aa".repeat(32), ids), "version 1 hashed public event ids")
    }

    @Test
    fun `the ceremony's id and seed change with the attempt, and the seed with any contribution`() {
        val ref = ConfederationAttestation.attestationRef("aa".repeat(32), listOf("11".repeat(32)))
        assertNotEquals(ConfederationAttestation.ceremonyId(ref, 1), ConfederationAttestation.ceremonyId(ref, 2))
        assertEquals(ConfederationAttestation.ceremonyId(ref, 1), ConfederationAttestation.ceremonyId(ref, 1))
        val seeds = listOf("01".repeat(32), "02".repeat(32))
        val seed = ConfederationAttestation.sessionSeed(ref, 1, seeds)
        assertEquals(seed, ConfederationAttestation.sessionSeed(ref, 1, seeds))
        assertNotEquals(seed, ConfederationAttestation.sessionSeed(ref, 2, seeds))
        assertNotEquals(seed, ConfederationAttestation.sessionSeed(ref, 1, listOf("01".repeat(32), "03".repeat(32))))
        assertNotEquals(seed, ConfederationAttestation.sessionSeed(ref, 1, seeds.reversed()))
        assertNotEquals(seed, ConfederationAttestation.sessionSeed(ref, 1, emptyList()))
    }
}
