package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import fr.acinq.bitcoin.PrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mobi.giza.compose.extensions.toHex

/** What a formed confederation's groups say about its profile, and where a change stands (docs/confederation-profile.md, Phase 1). */
class ConfederationChangeStatementsTest {
    private fun npub(n: Int): HexKey = PrivateKey(ByteArray(32).also { it[0] = 0x17; it[31] = n.toByte() }).publicKey().xOnly().value.toHex()

    private val agora = npub(1)
    private val polis = npub(2)
    private val ekklesia = npub(3)
    private val atlas = npub(9)
    private val now = 1_790_000_000L
    private val expiry = now + ConfederationKinds.DEFAULT_CHANGE_EXPIRY_SECONDS

    private fun changeRumor(
        by: HexKey = agora,
        others: List<HexKey> = listOf(polis, ekklesia),
        threshold: Int = 2,
        base: HexKey? = "ba".repeat(32),
        content: String = """{"name":"Atlas"}""",
        createdAt: Long = now,
    ): Event = ConfederationChangeStatements.change(by, others, atlas, threshold, base, emptyArray(), content, createdAt, expiry)

    private val change get() = ConfederationChangeStatements.parseChange(changeRumor())!!

    private fun rebuilt(rumor: Event, tags: Array<Array<String>> = rumor.tags, content: String = rumor.content): Event =
        Event(EventHasher.hashId(rumor.pubKey, rumor.createdAt, rumor.kind, tags, content), rumor.pubKey, rumor.createdAt, rumor.kind, tags, content, "")

    // ---- the wire -------------------------------------------------------------------------------

    @Test
    fun `a change carries the kind 0 the confederation would sign, dated and named before anyone answers`() {
        val rumor = changeRumor()
        val parsed = assertNotNull(ConfederationChangeStatements.parseChange(rumor))
        assertEquals(listOf(agora, polis, ekklesia), parsed.groups)
        assertEquals(atlas, parsed.confederation)
        assertEquals(2, parsed.threshold)
        assertEquals("ba".repeat(32), parsed.base)
        assertEquals(atlas, parsed.event.pubKey)
        assertEquals(0, parsed.event.kind)
        assertEquals(rumor.createdAt, parsed.event.createdAt)
        assertEquals("", rumor.sig, "a rumor")
        assertEquals("", parsed.event.sig, "and its kind:0 unsigned")
        assertEquals(EventHasher.hashId(atlas, now, 0, emptyArray(), """{"name":"Atlas"}"""), parsed.eventId)
    }

    @Test
    fun `a post or a charter goes the same way, with no base, and nothing else does`() {
        val post = ConfederationChangeStatements.change(agora, listOf(polis, ekklesia), atlas, 2, null, emptyArray(), "Three groups, one voice", now, now + 1000, kind = 1)
        assertEquals(1, ConfederationChangeStatements.parseChange(post)?.kind)
        assertEquals("Three groups, one voice", ConfederationChangeStatements.parseChange(post)?.event?.content)
        val charter = ConfederationChangeStatements.change(
            agora, listOf(polis, ekklesia), atlas, 2, null,
            ConfederationCharterEvent.assembleTags("Atlas", listOf(agora, polis, ekklesia), 2), ConfederationCharterEvent.content("Atlas", 3), now, now + 1000,
            kind = ConfederationKinds.CHARTER,
        )
        assertEquals(ConfederationKinds.CHARTER, ConfederationChangeStatements.parseChange(charter)?.kind)
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            ConfederationChangeStatements.change(agora, listOf(polis, ekklesia), atlas, 2, null, emptyArray(), "long form", now, now + 1000, kind = 30023)
        }
        kotlin.test.assertFailsWith<IllegalArgumentException>("only a profile has a base") {
            ConfederationChangeStatements.change(agora, listOf(polis, ekklesia), atlas, 2, "ba".repeat(32), emptyArray(), "a post", now, now + 1000, kind = 1)
        }
    }

    @Test
    fun `a first profile has no base`() {
        assertNull(ConfederationChangeStatements.parseChange(changeRumor(base = null))!!.base)
    }

    @Test
    fun `a change is refused whole when any part of it is wrong`() {
        val rumor = changeRumor()
        fun without(name: String) = rebuilt(rumor, rumor.tags.filter { it[0] != name }.toTypedArray())
        assertNull(ConfederationChangeStatements.parseChange(without("confederation")))
        assertNull(ConfederationChangeStatements.parseChange(without("threshold")))
        assertNull(ConfederationChangeStatements.parseChange(without("expiration")))
        assertNull(ConfederationChangeStatements.parseChange(without("p")), "a change to nobody")

        // The kind:0 is the confederation's, dated as the rumor, unsigned, with its own id.
        val profile = ConfederationChangeStatements.parseChange(rumor)!!.event
        fun withProfile(p: Event) = rebuilt(rumor, content = p.toJson())
        assertNull(ConfederationChangeStatements.parseChange(withProfile(ConfederationChangeStatements.unsigned(polis, now, 0, emptyArray(), "{}"))), "someone else's profile")
        assertNull(ConfederationChangeStatements.parseChange(withProfile(ConfederationChangeStatements.unsigned(atlas, now + 1, 0, emptyArray(), "{}"))), "dated otherwise")
        assertNull(ConfederationChangeStatements.parseChange(withProfile(Event("00".repeat(32), atlas, now, 0, emptyArray(), "{}", ""))), "an id that is not its hash")
        assertNull(ConfederationChangeStatements.parseChange(withProfile(Event(profile.id, atlas, now, 0, profile.tags, profile.content, "ab".repeat(64)))), "already signed")
        assertNull(ConfederationChangeStatements.parseChange(withProfile(ConfederationChangeStatements.unsigned(atlas, now, 0, emptyArray(), "{}").let { Event(EventHasher.hashId(atlas, now, 1, emptyArray(), "{}"), atlas, now, 1, emptyArray(), "{}", "") })), "a post that claims to edit a profile")

        assertNull(ConfederationChangeStatements.parseChange(changeRumor(threshold = 4)), "more groups than it names")
        assertNull(ConfederationChangeStatements.parseChange(changeRumor(threshold = 1)), "a threshold of one")
        assertEquals(listOf(polis), ConfederationChangeStatements.parseChange(changeRumor(others = listOf(polis, agora)))!!.addressees, "naming itself is tidied away")
        val selfNamed = rebuilt(rumor, rumor.tags + arrayOf(arrayOf("p", agora)))
        assertNull(ConfederationChangeStatements.parseChange(selfNamed), "and refused when it arrives that way")
    }

    @Test
    fun `answers name the change and its kind 0, and go to every other group`() {
        val endorsement = ConfederationChangeStatements.endorsement(polis, change, now + 5)
        val parsed = assertNotNull(ConfederationChangeStatements.parseAnswer(endorsement))
        assertTrue(parsed.isEndorsement)
        assertEquals(change.id, parsed.changeId)
        assertEquals(change.eventId, parsed.eventId)
        assertEquals(setOf(agora, ekklesia), parsed.addressees.toSet())
        assertTrue(parsed.answers(change))

        val objection = assertNotNull(ConfederationChangeStatements.parseAnswer(ConfederationChangeStatements.objection(ekklesia, change, "Too long", now + 5)))
        assertFalse(objection.isEndorsement)
        assertEquals("Too long", objection.reason)

        // An endorsement says nothing but that it endorses.
        assertNull(ConfederationChangeStatements.parseAnswer(rebuilt(endorsement, content = "and also")))
        // To fewer groups than the change names, it does not answer it.
        val partial = rebuilt(endorsement, endorsement.tags.filter { !(it[0] == "p" && it[1] == ekklesia) }.toTypedArray())
        assertFalse(ConfederationChangeStatements.parseAnswer(partial)!!.answers(change))
    }

    @Test
    fun `a voucher names the change, its kind 0 and its expiry, and nothing else`() {
        val template = ConfederationChangeStatements.voucherTemplate(change, now + 5)
        val voucher = Event(EventHasher.hashId(polis, template.createdAt, template.kind, template.tags, template.content), polis, template.createdAt, template.kind, template.tags, template.content, "")
        val parsed = assertNotNull(ConfederationChangeStatements.parseVoucher(voucher))
        assertTrue(parsed.vouchesFor(change))
        assertEquals(ConfederationKinds.VOUCHER, voucher.kind)

        val other = ConfederationChangeStatements.parseChange(changeRumor(content = """{"name":"Other"}"""))!!
        assertFalse(parsed.vouchesFor(other), "a voucher is for one kind:0")
        assertNull(ConfederationChangeStatements.parseVoucher(Event(voucher.id, polis, voucher.createdAt, voucher.kind, voucher.tags + arrayOf(arrayOf("x", "y")), "", "")))
    }

    @Test
    fun `none of the new kinds is public`() {
        (ConfederationKinds.CHANGE_KINDS + ConfederationKinds.VOUCHER).forEach {
            assertFalse(it in ConfederationKinds.ALL, "$it would be subscribed to and broadcast")
            assertTrue(it in 1000..9999)
        }
    }

    // ---- the state ------------------------------------------------------------------------------

    private fun statusOf(
        vararg answers: Event,
        newest: Pair<Long, HexKey>? = null,
        published: Boolean = false,
        at: Long = now + 60,
        change: ConfederationChangeStatements.Change = this.change,
    ) = ConfederationChangeStatus.of(change, answers.mapNotNull(ConfederationChangeStatements::parseAnswer), emptyList(), newest, published, at)

    private fun endorse(by: HexKey, at: Long = now + 5) = ConfederationChangeStatements.endorsement(by, change, at)
    private fun objectTo(by: HexKey, at: Long = now + 5) = ConfederationChangeStatements.objection(by, change, "", at)

    @Test
    fun `the proposer is the first endorsement, and the threshold's worth of groups endorses it`() {
        assertEquals(ConfederationChangeState.OPEN, statusOf().state)
        val endorsed = statusOf(endorse(polis))
        assertEquals(ConfederationChangeState.ENDORSED, endorsed.state)
        assertEquals(listOf(agora, polis), endorsed.endorsers)
        assertEquals(ConfederationChangeAnswer.WAITING, endorsed.answerOf(ekklesia))
    }

    @Test
    fun `an objection is counted, but blocks only when the threshold is out of reach`() {
        assertEquals(ConfederationChangeState.OPEN, statusOf(objectTo(polis)).state, "Ekklesia can still make it two")
        assertEquals(ConfederationChangeState.ENDORSED, statusOf(objectTo(polis), endorse(ekklesia)).state, "two of three is the rule")
        assertEquals(ConfederationChangeState.DECLINED, statusOf(objectTo(polis), objectTo(ekklesia)).state)
    }

    @Test
    fun `a group's first answer is its answer, and only one dated by the expiry counts`() {
        val status = statusOf(objectTo(polis, now + 5), endorse(polis, now + 9))
        assertEquals(ConfederationChangeAnswer.OBJECTED, status.answerOf(polis))
        assertEquals(ConfederationChangeState.OPEN, statusOf(endorse(polis, expiry + 1), at = now + 60).state, "too late to count")
    }

    @Test
    fun `withdrawn, published, superseded and expired`() {
        assertEquals(ConfederationChangeState.WITHDRAWN, statusOf(objectTo(agora)).state)
        assertEquals(ConfederationChangeState.PUBLISHED, statusOf(endorse(polis), published = true).state)
        assertEquals(ConfederationChangeState.SUPERSEDED, statusOf(endorse(polis), newest = (now + 1) to "ff".repeat(32)).state)
        assertEquals(ConfederationChangeState.ENDORSED, statusOf(endorse(polis), newest = (now - 1) to "ff".repeat(32)).state, "an older profile is what it replaces")
        assertEquals(ConfederationChangeState.EXPIRED, statusOf(at = expiry + 1).state)
        assertEquals(ConfederationChangeState.EXPIRED, statusOf(endorse(polis), at = expiry + 1).state, "nothing signs past the expiry")
        // R14: exact expiry second is expired (matches ConfederationChangeRefusal <= now)
        assertFalse(change.isExpiredAt(expiry - 1))
        assertTrue(change.isExpiredAt(expiry))
        assertEquals(ConfederationChangeState.EXPIRED, statusOf(at = expiry).state)
        assertEquals(ConfederationChangeState.EXPIRED, statusOf(endorse(polis), at = expiry).state, "nothing signs at exact expiry second")
        assertEquals(ConfederationChangeState.OPEN, statusOf(endorse(polis, expiry), at = now + 60).state, "answer at exact expiry second does not count")
    }
}
