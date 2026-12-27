package mobi.giza.compose.text

import com.vitorpamplona.quartz.nip01Core.core.toHexKey

import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2

import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.ByteVector32
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    fun `a birth certificate says who and what and nothing of a wallet`() {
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
    fun `a change to the group says who in names`() {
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

    /** docs/p2p-media-webtorrent.md, D6: the file setting is named, not lumped with the rest. */
    @Test
    fun `a change to the media policy says it is about files`() {
        val bob = "b".repeat(64)
        fun summary(components: Map<Int, String>) = ProposedEvent.summarize(
            event(
                GovernanceStatementEvent.KIND,
                tags = GovernanceStatementEvent.assembleTags("1".repeat(64), 4, GovernanceChange(components = components), bob),
            )
        )

        val media = summary(mapOf(0x800b to "d".repeat(64)))
        assertEquals("A change to this group's settings", media.label)
        assertEquals("Changes how files are shared", media.detail)

        assertEquals(
            "Changes how files are shared · Changes its settings",
            summary(mapOf(0x800b to "d".repeat(64), 0x800c to "e".repeat(64))).detail,
        )
    }

    @Test
    fun `a wallet's kind is said as one not as a number`() {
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
    fun `a relay list is said by which list it is and the hosts it names`() {
        // The group's relay lists, ported from Curare (docs/group-nostr-profile-and-posts.md,
        // D1). Hosts rather than URLs: every entry starts wss://, so the scheme is the part
        // that never tells two apart.
        val general = ProposedEvent.summarize(
            event(
                AdvertisedRelayListEvent.KIND,
                tags = arrayOf(arrayOf("r", "wss://relay.one.example"), arrayOf("r", "wss://relay.two.example", "read")),
            )
        )
        assertEquals("General relay list", general.label)
        // NIP-65's markers are part of what is decided, so they are said.
        assertEquals("relay.one.example, relay.two.example (read)", general.detail)

        assertEquals("Search relay list", ProposedEvent.summarize(event(10007)).label)
        assertEquals("Blocked relay list", ProposedEvent.summarize(event(10006)).label)

        // An empty one is a list the group is withdrawing, and says so.
        assertEquals("No relays", ProposedEvent.summarize(event(10006)).detail)

        // The Messages list is the inbox's 10050 and keeps the inbox's words.
        assertEquals(
            "Where the group receives private messages",
            ProposedEvent.summarize(event(10050)).label,
        )
    }

    @Test
    fun `a relay list naming a relay the summary leaves out shows its details`() {
        // The summary lists the relays a stranger could dial. One that names a LAN
        // address, or carries content, has more in it than the summary says.
        val clean = event(10002, tags = arrayOf(arrayOf("r", "wss://relay.one.example")))
        val lan = event(10002, tags = arrayOf(arrayOf("r", "wss://relay.one.example"), arrayOf("r", "wss://192.168.1.4")))
        val withContent = event(10007, content = "ciphertext")

        assertEquals(false, ProposedEvent.hasHiddenDetails(clean))
        assertEquals(true, ProposedEvent.hasHiddenDetails(lan))
        assertEquals(true, ProposedEvent.hasHiddenDetails(withContent))
    }

    @Test
    fun `a relay tag in any shape this app does not write shows its details`() {
        // Review of #189: these kinds reach the signing screen from an external
        // NIP-46 client too, and anything the summary leaves out must force the raw
        // view. A General marker is said in the summary, so it alone does not.
        val shown = listOf(
            event(10002, tags = arrayOf(arrayOf("r", "wss://relay.one.example", "write"))),
            event(10007, tags = arrayOf(arrayOf("relay", "wss://relay.one.example"))),
        )
        val hidden = listOf(
            event(10007, tags = arrayOf(arrayOf("relay", "wss://relay.one.example", "hidden"))),
            event(10002, tags = arrayOf(arrayOf("r", "wss://relay.one.example", "read", "hidden"))),
            event(10002, tags = arrayOf(arrayOf("r", "wss://relay.one.example", "sometimes"))),
            event(10006, tags = arrayOf(arrayOf("relay", "wss://relay.one.example"), arrayOf("alt", "x"))),
            event(10006, tags = arrayOf(arrayOf("relay", "wss://relay.one.example"), arrayOf("relay", "wss://relay.one.example"))),
            event(10007, tags = arrayOf(arrayOf("relay", "wss://relay.one.example/\u202Eexe"))),
        )

        shown.forEach { assertFalse(ProposedEvent.hasHiddenDetails(it), it.tags.contentDeepToString()) }
        hidden.forEach { assertTrue(ProposedEvent.hasHiddenDetails(it), it.tags.contentDeepToString()) }
    }

    /**
     * docs/group-inbox.md: the group's inbox key and its relays are said by what they are
     * (Phase 5), and a seal as the sealed reply it is (Phase 8).
     */
    @Test
    fun `an inbox key its relays and a sealed reply are named`() {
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

    @Test
    fun `inspect exposes full escaped 64 KiB content and all tags without truncation or stripping`() {
        val largeContent = "a".repeat(65_536) + "\u0007\u202E"
        val hiddenTagEvent = event(
            kind = 30617,
            tags = arrayOf(
                arrayOf("d", "civilist-desktop "),
                arrayOf("name", "Civilist"),
                arrayOf("clone", "https://example.com/\u202Eevil.git"),
            ),
            content = largeContent,
        )

        val inspection = ProposedEvent.inspect(hiddenTagEvent)
        assertEquals(30617, inspection.kind)
        assertEquals(65_536 + 12, inspection.sanitizedContent.length)
        assertFalse(inspection.sanitizedContent.contains('\u0007'))
        assertFalse(inspection.sanitizedContent.contains('\u202E'))
        assertTrue(inspection.sanitizedContent.endsWith("\\u0007\\u202E"))
        assertEquals(
            listOf(
                listOf("d", "civilist-desktop "),
                listOf("name", "Civilist"),
                listOf("clone", "https://example.com/\\u202Eevil.git"),
            ),
            inspection.sanitizedTags,
        )

        assertTrue(ProposedEvent.hasHiddenDetails(hiddenTagEvent))
        assertTrue(ProposedEvent.hasHiddenDetails(event(MetadataEvent.KIND, content = """{"name":"Org","nip05":"x@y"}""")))
        assertTrue(ProposedEvent.hasHiddenDetails(event(TextNoteEvent.KIND, tags = arrayOf(arrayOf("p", "1".repeat(64))), content = "hi")))
        assertTrue(ProposedEvent.hasHiddenDetails(event(1617, content = "Subject\n+patch line")))
        assertFalse(ProposedEvent.hasHiddenDetails(event(TextNoteEvent.KIND, content = "Short clean post")))
        assertFalse(ProposedEvent.hasHiddenDetails(event(GovernanceStatementEvent.KIND)))
    }

    @Test
    fun `a charter forces full escaped content and every tag without changing its bytes`() {
        val first = PrivateKey(ByteVector32("02".repeat(32))).publicKey().xOnly().value.toHex()
        val second = PrivateKey(ByteVector32("03".repeat(32))).publicKey().xOnly().value.toHex()
        val victim = PrivateKey(ByteVector32("04".repeat(32))).publicKey().xOnly().value.toHex()
        val content = "misleading\u0007 content\u202E"
        val personTag = arrayOf("p", victim, "", "person")
        val charter = Event(
            id = "a".repeat(64),
            pubKey = first,
            createdAt = 1_700_000_000,
            kind = ConfederationKinds.CHARTER,
            tags = ConfederationCharterEvent.assembleTags("Atlas\u202E", listOf(first, second), 2) + personTag,
            content = content,
            sig = "c".repeat(128),
        )

        assertTrue(ProposedEvent.hasHiddenDetails(charter))
        val inspection = ProposedEvent.inspect(charter)
        assertEquals("misleading\\u0007 content\\u202E", inspection.sanitizedContent)
        assertEquals(personTag.toList(), inspection.sanitizedTags.last())
        assertFalse(ProposedEvent.summarize(charter).detail.contains('\u202E'))
        assertEquals(content, charter.content)
        assertEquals(victim, charter.tags.last()[1])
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

    /** Found in review: on and off read the same, though the signer's device can tell them apart. */
    @Test
    fun `a peer-to-peer files change says whether it turns them on or off`() {
        val bob = "b".repeat(64)
        val now = mobi.giza.compose.nostr.media.GroupMediaPolicy.NEW_GROUP
        fun summary(allowed: Boolean, current: com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2?) = ProposedEvent.summarize(
            event(
                GovernanceStatementEvent.KIND,
                tags = GovernanceStatementEvent.assembleTags(
                    "1".repeat(64), 4,
                    GovernanceChange(
                        components = mapOf(
                            EncryptedMediaPolicyV2.COMPONENT_ID to com.vitorpamplona.crypto.sha2.sha256(
                                mobi.giza.compose.nostr.media.GroupMediaPolicy.withPeerToPeerFiles(current, allowed).encode(),
                            ).toHexKey(),
                        ),
                    ),
                    bob,
                ),
            ),
            currentMediaPolicy = { current },
        ).detail

        assertEquals("Turns peer-to-peer files off", summary(allowed = false, current = now))
        assertEquals("Turns peer-to-peer files on", summary(allowed = true, current = EncryptedMediaPolicyV2.REFERENCE))
        assertEquals("Turns peer-to-peer files on", summary(allowed = true, current = null))
    }
}
