package mobi.giza.compose.text

import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.ByteVector32
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How the events a group signs are said to the member signing them.
 *
 * These are read on the signing screen and in the room's list of proposals, and
 * the same words in both is the point of there being one mapping. What is
 * pinned is that a kind the app has no words for is said by its number rather
 * than described wrongly.
 */
class ProposedEventTest {

    @Test
    fun `a kind with no words of its own keeps its number`() {
        // Refusing to describe an event is better than describing it wrongly.
        val summary = ProposedEvent.summarize(event(30023, content = "An article"))

        assertEquals("Event of kind 30023", summary.label)
        assertEquals("An article", summary.detail)
    }

    /**
     * `#Translation` on purpose: a certificate proposed before docs/group-name-prefix.md. The
     * summary is of what the signer approves, so it shows the name as signed, `#` and all,
     * where the rest of the app would show `&Translation` (D5).
     */
    @Test
    fun `a birth certificate says who and what, and nothing of a wallet`() {
        val parent = "1".repeat(64)
        val child = "2".repeat(64)
        val key = PrivateKey(ByteVector32("01".repeat(32))).publicKey().toHex()
        val tags = SubgroupBirthCertificateEvent.assembleTags(
            subgroupChatRoomId = child,
            parentChatRoomId = parent,
            thresholdPublicKey = key,
            adminPublicKeys = listOf("a".repeat(64)),
            name = "#Translation",
        )
        val expected = "#Translation · run by 1 members"
        assertEquals(expected, ProposedEvent.summarize(event(SubgroupBirthCertificateEvent.KIND, tags = tags)).detail)
        // A Bennu parent's wallet tags change nothing it says: a certificate that
        // carries them is declined before it is ever shown.
        assertEquals(
            expected,
            ProposedEvent.summarize(event(SubgroupBirthCertificateEvent.KIND, tags = tags + arrayOf(arrayOf("wallet", "guarded")))).detail,
        )
    }

    /** docs/member-admin-promotion.md, Phase 3: a member approves names, not a hash. */
    @Test
    fun `a change to the group says who, in names`() {
        val bob = "b".repeat(64)
        val carol = "c".repeat(64)
        val tags = GovernanceStatementEvent.assembleTags(
            chatRoomId = "1".repeat(64),
            epoch = 4,
            change = GovernanceChange(removes = setOf(carol), admins = setOf(bob)),
            proposer = bob,
        )
        val names = mapOf(bob to "Bob", carol to "Carol")

        val summary = ProposedEvent.summarize(event(GovernanceStatementEvent.KIND, tags = tags), nameOf = names::get)

        assertEquals("A change to who is in this group", summary.label)
        assertEquals("Removes Carol · Admins afterwards: Bob", summary.detail)
    }

    @Test
    fun `a wallet's kind is said as one, not as a number`() {
        listOf(30331, 30334, 30337, 30355, 30363).forEach { kind ->
            assertEquals(ProposedEvent.WALLET, ProposedEvent.summarize(event(kind, tags = arrayOf())))
        }
    }

    @Test
    fun `a profile is said by its name and what it says about itself`() {
        val summary = ProposedEvent.summarize(
            event(MetadataEvent.KIND, content = """{"name":"Translation collective","about":"Hard books"}""")
        )

        assertEquals("Nostr profile", summary.label)
        assertEquals("Translation collective · Hard books", summary.detail)

        assertEquals("An empty profile", ProposedEvent.summarize(event(MetadataEvent.KIND, content = "{}")).detail)
        assertEquals("Unreadable profile", ProposedEvent.summarize(event(MetadataEvent.KIND, content = "not json")).detail)
    }

    @Test
    fun `a post is said by its words`() {
        val summary = ProposedEvent.summarize(event(TextNoteEvent.KIND, content = "We meet on Thursday"))

        assertEquals("Post", summary.label)
        assertEquals("We meet on Thursday", summary.detail)
    }

    @Test
    fun `a relay list is still said by its number`() {
        // The group's relay lists were not brought back with its profile and posts
        // (docs/group-nostr-profile-and-posts.md, D1), so a proposal for one from a
        // Curare member is said like any other kind the app does not know.
        assertEquals(
            "Event of kind ${AdvertisedRelayListEvent.KIND}",
            ProposedEvent.summarize(event(AdvertisedRelayListEvent.KIND)).label,
        )
    }

    /**
     * docs/group-inbox.md: the group's inbox key and its relays are said by what they are
     * (Phase 5), and a seal as the sealed reply it is (Phase 8).
     */
    @Test
    fun `an inbox key, its relays and a sealed reply are named`() {
        val key = "e".repeat(64)
        val announcement = ProposedEvent.summarize(event(10044, tags = arrayOf(arrayOf("n", key))))
        assertEquals("The group's inbox key", announcement.label)
        assertEquals("Key eeeeeeee…eeeeeeee", announcement.detail)
        val relays = ProposedEvent.summarize(event(10050, tags = arrayOf(arrayOf("relay", "wss://inbox.example.com/"))))
        assertEquals("Where the group receives private messages", relays.label)
        assertEquals("inbox.example.com", relays.detail)
        // A reply names the inbox key it is sealed from; a seal without that `n` tag is the
        // group writing by threshold ECDH instead (docs/group-threshold-ecdh.md, D12).
        assertEquals("A private reply from the group's inbox", ProposedEvent.summarize(event(13, tags = arrayOf(arrayOf("n", "c".repeat(64))))).label)
        assertEquals("A private message from the group", ProposedEvent.summarize(event(13)).label)
    }

    private fun event(
        kind: Int,
        tags: Array<Array<String>> = emptyArray(),
        content: String = "",
    ) = Event(
        id = "a".repeat(64),
        pubKey = "b".repeat(64),
        createdAt = 1_700_000_000,
        kind = kind,
        tags = tags,
        content = content,
        sig = "c".repeat(128),
    )
}
