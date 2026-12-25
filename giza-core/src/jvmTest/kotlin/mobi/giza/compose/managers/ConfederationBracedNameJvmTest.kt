package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent

/**
 * A confederation whose name, as proposed, has braces in it: the guard on docs/group-name-braces.md,
 * D10.
 *
 * The app draws a confederation as `{{name}}` and never stores the braces, so `ConfederationName.bare`
 * runs in one place only -- where a name is typed, before it is signed. A name another device
 * proposed as `{Atlas}` therefore stays `{Atlas}` in the proposal, in every device's
 * `Confederation`, in the charter, and in the membership both are checked against.
 * `ConfederationSigningManager` and `ConfederationChangeRefusal` compare those copies byte for byte,
 * and a change that "tidied" any one of them with `bare` would make this group of groups unable to
 * sign its own charter. These tests fail if it does.
 *
 * `{Atlas}` on purpose: a name with braces is what a device that typed them, or a client that draws
 * nothing, can put in a proposal.
 */
class ConfederationBracedNameJvmTest {
    private val admins = listOf(listOf(11, 12, 13), listOf(21, 22, 23), listOf(31, 32, 33))
    private val network = ConfederationPeople(admins, tag = 0x72, confederationName = BRACED)
    private val groups get() = network.groups
    private val devices get() = network.devices.values

    private lateinit var confederation: Confederation
    private lateinit var proposer: ConfederationPeople.Device

    @BeforeTest
    fun formed() = runBlocking {
        network.setUp()
        proposer = network.device(11)
        network.joinAll()
        network.pumpGroups()
        confederation = assertNotNull(proposer.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId))
        network.withGroupRooms()
    }

    @AfterTest
    fun close() {
        ConfederationSigningManager.lockedForTest = null
        ConfederationSigningManager.forgetSignersForTest()
        network.close()
    }

    private val now get() = Clock.System.now().epochSeconds

    /** The charter as this device would propose it: its membership's name, groups and threshold, unchanged. */
    private fun charter() = runBlocking { assertNotNull(ConfederationProfileManager.charterTemplate(proposer.db, confederation.id)) }

    /** Agora proposes the charter, and every group endorses it, every device holding all of it. */
    private fun endorsedCharter(tags: Array<Array<String>>, content: String): ConfederationChangeStatements.Change = runBlocking {
        val rumor = ConfederationChangeStatements.change(
            groups[0], groups.drop(1), confederation.id, 2, null, tags, content, now - 5, now + 1000, ConfederationCharterEvent.KIND,
        )
        val change = ConfederationChangeStatements.parseChange(rumor)!!
        val answers = listOf(1, 2).map { i -> network.groupKeys[i] to ConfederationChangeStatements.endorsement(groups[i], change, now - 4) }
        devices.forEach { d ->
            ConfederationProfileManager.recordStatement(d.db, rumor, ConfederationStatementFixture.seal(network.groupKeys[0], rumor), null)
            answers.forEach { (key, answer) -> ConfederationProfileManager.recordStatement(d.db, answer, ConfederationStatementFixture.seal(key, answer), null) }
        }
        change
    }

    /** [group]'s voucher for [change], as its quorum signs it. */
    private fun voucher(change: ConfederationChangeStatements.Change, group: Int): Event {
        val template = ConfederationChangeStatements.voucherTemplate(change, now - 3)
        val id = EventHasher.hashId(groups[group], template.createdAt, template.kind, template.tags, template.content)
        val sig = Nip01Crypto.sign(id.hexToByteArray(), network.groupKeys[group].value.toByteArray()).toHex()
        return Event(id, groups[group], template.createdAt, template.kind, template.tags, template.content, sig)
    }

    @Test
    fun `the name is kept exactly as proposed, and drawn in doubled braces`() = runBlocking {
        devices.forEach { d ->
            val held = assertNotNull(d.db.confederationCeremonyDao().getConfederationForProposal(network.proposalId), d.person.take(6))
            assertEquals(BRACED, held.name, "${d.person.take(6)} stored the name it was proposed under")
            assertEquals(BRACED, ConfederationProfileManager.membership(d.db, confederation.id)?.name, d.person.take(6))
        }
        assertEquals("{{Atlas}}", ConfederationName.display(confederation.name))
    }

    @Test
    fun `its charter names it exactly as proposed, and every device signs it`() {
        val (tags, content) = charter()
        assertEquals(BRACED, ConfederationCharterEvent.parse(Event("0".repeat(64), confederation.id, now, ConfederationCharterEvent.KIND, tags, content, "0".repeat(128)))?.name)

        val change = endorsedCharter(tags, content)
        val vouchers = listOf(0, 1, 2).map { voucher(change, it) }
        runBlocking { devices.forEach { d -> vouchers.forEach { ConfederationProfileManager.recordVoucher(d.db, it) } } }
        val attempt = runBlocking {
            ConfederationSigningManager.propose(
                proposer.db, confederation.id, proposer.person, ConfederationCharterEvent.KIND, tags, content, proposer.nsec, change.event.createdAt, vouchers,
            )
        }
        runBlocking { network.pumpGroups() }

        devices.forEach { d ->
            val signed = runBlocking { d.db.confederationCeremonyDao().getAttempt(attempt.id) }
            assertEquals(ConfederationSigningStage.COMPLETE, signed?.stage, "${d.person.take(6)}: ${signed?.failureReason}")
        }
    }

    @Test
    fun `a group is not asked to decline its charter over the braces, but is over a tidied name`() = runBlocking {
        val (tags, content) = charter()
        val asProposed = ConfederationChangeStatements.change(
            groups[0], groups.drop(1), confederation.id, 2, null, tags, content, now - 5, now + 1000, ConfederationCharterEvent.KIND,
        )
        assertNotEquals(
            ConfederationChangeRefusal.UNTRUE_CHARTER,
            ConfederationChangeRefusal.of(proposer.db, groups[0], proposer.person, asProposed, emptyList(), ConfederationRefusal.Carried(null, null)),
        )

        // The same charter with only the braces taken off its name, as `bare` would: it no longer
        // names the confederation under its name, and is declined. Declining this one also shows
        // the first got as far as the charter's check rather than stopping before it.
        val tidied = tags.map { tag -> if (tag.size >= 2 && tag[0] == ConfederationCharterEvent.NAME_TAG) arrayOf(tag[0], ConfederationName.bare(tag[1])) else tag }.toTypedArray()
        assertEquals(listOf("Atlas"), tidied.filter { it[0] == ConfederationCharterEvent.NAME_TAG }.map { it[1] })
        val asTidied = ConfederationChangeStatements.change(
            groups[0], groups.drop(1), confederation.id, 2, null, tidied, content, now - 5, now + 1000, ConfederationCharterEvent.KIND,
        )
        assertEquals(
            ConfederationChangeRefusal.UNTRUE_CHARTER,
            ConfederationChangeRefusal.of(proposer.db, groups[0], proposer.person, asTidied, emptyList(), ConfederationRefusal.Carried(null, null)),
        )
    }

    private companion object {
        const val BRACED = "{Atlas}"
    }
}
