package mobi.giza.compose.nostr

import mobi.giza.compose.nostr.chronicle.ChronicleEvent
import mobi.giza.compose.nostr.chronicle.ChronicleRequestEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The wallet's kinds stay Bennu's (docs/giza-wallet-removal.md, constraint 4): nothing Giza
 * sends, signs or files may sit on one of them.
 */
class RetiredKindsTest {
    private val live: Map<String, Set<Int>> = mapOf(
        "the key ceremony" to DkgRitualEvents.ALL,
        // Less the transaction proposal, which FROST routes only so that it can decline it out loud.
        "event signing" to FrostSigningEvents.ALL - RetiredKinds.TRANSACTION_PROPOSAL,
        "the chronicle" to setOf(ChronicleEvent.KIND, ChronicleRequestEvent.KIND),
        "a key state" to setOf(GroupKeyStateEvent.KIND),
        "a birth certificate" to setOf(SubgroupBirthCertificateEvent.KIND),
        "a direct message's envelope" to setOf(MarmotDirectMessage.ENVELOPE_KIND),
        "a confederation" to ConfederationKinds.ALL,
        "a stored secret" to mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.ALL,
    )

    @Test
    fun `the confederation's kinds are nobody else's`() {
        live.filterKeys { it != "a confederation" }.forEach { (what, kinds) ->
            val overlap = kinds.intersect(ConfederationKinds.ALL)
            assertTrue(overlap.isEmpty(), "$what shares $overlap with the confederation")
        }
        // Regular, not addressable: a relay keeps every one (docs/confederation.md, D1).
        assertTrue(ConfederationKinds.ALL.all { it in 1000..9999 })
    }

    @Test
    fun `no live kind is a retired one`() {
        live.forEach { (what, kinds) ->
            val overlap = kinds.filter(RetiredKinds::isRetired)
            assertTrue(overlap.isEmpty(), "$what uses retired kinds $overlap")
        }
    }

    @Test
    fun `the ranges are the ones the wallets used`() {
        assertEquals(30331, RetiredKinds.WALLET.first)
        assertEquals(30337, RetiredKinds.WALLET.last)
        assertEquals(30350, RetiredKinds.GROUP_LIGHTNING.first)
        assertEquals(30366, RetiredKinds.GROUP_LIGHTNING.last)
        assertTrue(RetiredKinds.isRetired(RetiredKinds.TRANSACTION_PROPOSAL))
        assertTrue(RetiredKinds.ANNOUNCEMENTS.all(RetiredKinds::isRetired))
    }

    @Test
    fun `the kinds either side are not retired`() {
        assertFalse(RetiredKinds.isRetired(30330))
        assertFalse(RetiredKinds.isRetired(30338))
        assertFalse(RetiredKinds.isRetired(30349))
        assertFalse(RetiredKinds.isRetired(30367))
    }
}
