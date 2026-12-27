package mobi.giza.compose.extension

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.managers.UnclaimedProposalRefusal
import mobi.giza.compose.managers.WalletRefusal
import mobi.giza.compose.nostr.DisappearingMessages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a host may claim, and what claiming does (docs/giza-library.md, D5, D7 and D8). */
class GizaExtensionsTest {

    private fun event(kind: Int, content: String = "{}") = Event(
        id = "0".repeat(64), pubKey = "1".repeat(64), createdAt = 0, kind = kind,
        tags = emptyArray(), content = content, sig = "",
    )

    @Test
    fun `a host claims kinds outside the library's bands`() {
        val curare = GizaExtensions(listOf(HostKind(31888), HostKind(31889), HostKind(31890)))
        assertTrue(curare.claims(31889))
    }

    @Test
    fun `a host cannot claim one of the library's kinds`() {
        // 30330 is FROST's decline, and Mantra's ProjectEvent today (docs/kind-registry.md).
        assertFailsWith<IllegalArgumentException> { GizaExtensions(listOf(HostKind(30330))) }
        assertFailsWith<IllegalArgumentException> { GizaExtensions(listOf(HostKind(30310))) }
    }

    @Test
    fun `a host with a wallet may claim a retired wallet kind`() {
        assertTrue(GizaExtensions(listOf(HostKind(30332))).claims(30332))
    }

    @Test
    fun `a kind claimed twice is refused`() {
        assertFailsWith<IllegalArgumentException> { GizaExtensions(listOf(HostKind(31888), HostKind(31888))) }
    }

    @Test
    fun `without a claim a wallet's kind is declined with the wallet's reason`() {
        assertEquals(WalletRefusal.REASON, UnclaimedProposalRefusal.of(event(30331), GizaExtensions.NONE)?.reason)
    }

    @Test
    fun `a claim without a check signs what the library would have declined`() {
        assertNull(UnclaimedProposalRefusal.of(event(30331), GizaExtensions(listOf(HostKind(30331)))))
    }

    @Test
    fun `a host's check speaks for the host`() {
        val extensions = GizaExtensions(listOf(HostKind(31888, check = { if (it.content.isEmpty()) "Empty suggestion" else null })))
        assertEquals("Empty suggestion", UnclaimedProposalRefusal.of(event(31888, content = ""), extensions)?.reason)
        assertNull(UnclaimedProposalRefusal.of(event(31888, content = "{}"), extensions))
    }

    @Test
    fun `a kind nobody claims and no rule names is left alone`() {
        assertNull(UnclaimedProposalRefusal.of(event(31888), GizaExtensions.NONE))
    }

    @Test
    fun `a host kind wraps with the host's expiry`() {
        val week = DisappearingMessages.classOf(31888, GizaExtensions.NONE)
        assertEquals(DisappearingMessages.ExpiryClass.Protocol(DisappearingMessages.UNCLASSIFIED_FLOOR, classified = false), week)
        val extensions = GizaExtensions(listOf(HostKind(31888, expiry = DisappearingMessages.ExpiryClass.Written)))
        assertEquals(DisappearingMessages.ExpiryClass.Written, DisappearingMessages.classOf(31888, extensions))
    }

    @Test
    fun `a localOnly host kind is always declined on inbound proposals`() {
        val noCheck = GizaExtensions(listOf(HostKind(31888, localOnly = true)))
        val allowingCheck = GizaExtensions(listOf(HostKind(31888, check = { null }, localOnly = true)))
        val refusal = UnclaimedProposalRefusal.of(event(31888), noCheck)
        assertTrue(refusal != null && refusal.reason.contains("31888"))
        assertTrue(UnclaimedProposalRefusal.of(event(31888), allowingCheck) != null)
        assertTrue(UnclaimedProposalRefusal.of(listOf(event(31889), event(31888)), noCheck) != null)
    }
}
