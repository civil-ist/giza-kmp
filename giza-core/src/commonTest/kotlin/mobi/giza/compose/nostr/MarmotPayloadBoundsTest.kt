package mobi.giza.compose.nostr

import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.foundation.appEvents.MarmotJson
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import mobi.giza.compose.nostr.chronicle.ChronicleEvent
import mobi.giza.compose.nostr.chronicle.TEST_KINDS

/**
 * The app's largest payloads fit inside what a conformant Marmot decoder will read.
 *
 * `MarmotJson` bounds an app payload at 64 KiB, sixteen levels of nesting and 64
 * elements per collection, and refuses anything over before a parser sees it. The
 * app's own rooms would still read an oversized page through the legacy fallback; an
 * MDK peer drops it without a word. So the caps that decide the app's biggest
 * payloads are asserted here against the decoder itself, at their maximum, so that
 * raising one of them past the bound fails in a test rather than in a group.
 */
class MarmotPayloadBoundsTest {
    private val author = "a".repeat(64)
    private val recipient = "d".repeat(64)
    private val at = 1_700_000_000L

    private fun signedPayload(kind: Int, content: String, id: String) = Event(
        id = id,
        pubKey = "b".repeat(64),
        createdAt = at,
        kind = kind,
        tags = arrayOf(arrayOf("alt", "test"), arrayOf("d", "x".repeat(64))),
        content = content,
        sig = "c".repeat(128),
    )

    /** The app event the outbound path builds for a chronicle page: the rumor, canonical. */
    private fun chronicleAppEvent(payloads: List<Event>): MarmotAppEvent {
        val template = ChronicleEvent.build(
            payloads = payloads,
            chronicleId = "e".repeat(64),
            index = 0,
            count = 1,
            recipient = recipient,
            createdAt = at,
            // The app's own list carries nothing without a host, so the page is
            // built over the chronicle tests' list: what is under test is the
            // envelope's size, not which kinds fill it.
            kinds = TEST_KINDS,
        )
        // From the template's fields, as the outbound queue assembles every rumor from
        // the row's: the typed template is not what goes through RumorAssembler.
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = author,
            ev = EventTemplate(createdAt = template.createdAt, kind = template.kind, tags = template.tags, content = template.content),
        )
        return MarmotAppEvent.fromEvent(rumor)
    }

    private fun assertConformant(appEvent: MarmotAppEvent) {
        val json = appEvent.toJson()
        assertTrue(
            MarmotJson.withinResourceBounds(json),
            "${json.encodeToByteArray().size} bytes is outside the decoder's bounds",
        )
        assertEquals(appEvent.id, MarmotAppEvent.decode(json).id)
    }

    @Test
    fun `a chronicle page of the most smallest payloads is a conformant app event`() {
        val payloads = (0 until ChronicleEvent.MAX_PAGE_EVENTS).map {
            signedPayload(TextNoteEvent.KIND, content = "d", id = it.toString().padStart(64, '0'))
        }

        assertConformant(chronicleAppEvent(payloads))
    }

    /**
     * The worst case for the byte bound: content that is itself dense JSON, so every
     * quote in the page doubles when the page becomes the app event's `content`.
     */
    @Test
    fun `a chronicle page at the byte cap is a conformant app event after escaping`() {
        val dense = buildString {
            while (length < 4_096) append("{\"k\":\"v\",\"n\":[\"a\",\"b\"]}")
        }
        val payloads = (0 until ChronicleEvent.MAX_PAGE_EVENTS).map {
            signedPayload(TextNoteEvent.KIND, content = dense, id = it.toString().padStart(64, '0'))
        }
        // As many dense payloads as the byte cap admits, measured the way the packer
        // measures them: by the bytes the page occupies once escaped into the app
        // event's content. Measured raw, this page is under the cap and the app
        // event is over the decoder's bound -- which is the bug the measure fixes.
        val page = (payloads.size downTo 1).firstNotNullOf { n ->
            payloads.take(n).takeIf {
                ChronicleEvent.escapedByteSize(ChronicleEvent.encodePage(it)) <= ChronicleEvent.MAX_PAGE_BYTES
            }
        }
        assertTrue(page.size < payloads.size, "the byte cap never bound; the page is not at its maximum")
        assertTrue(
            ChronicleEvent.encodePage(page + payloads[page.size]).encodeToByteArray().size <= ChronicleEvent.MAX_PAGE_BYTES,
            "measured raw, one more payload would still have fit -- the escaped measure is not the binding one here",
        )

        assertConformant(chronicleAppEvent(page))
    }

    @Test
    fun `a direct message envelope is a conformant app event`() {
        val sender = NostrSignerSync(KeyPair())
        val bob = KeyPair()
        val wrap = MarmotDirectMessage.wrap(
            signer = sender,
            recipientPublicKey = bob.pubKey.toHexKey(),
            kind = ChatMessageEvent.KIND,
            createdAt = at,
            tags = arrayOf(PTag.assemble(bob.pubKey.toHexKey(), null)),
            content = "x".repeat(8_192),
        )
        val envelope = MarmotDirectMessage.envelope(sender.pubKey, bob.pubKey.toHexKey(), wrap, at)

        assertConformant(envelope)
        val inside = assertNotNull(MarmotDirectMessage.wrapInside(Event.fromJsonOrNull(envelope.toJson())!!))
        assertEquals(wrap.id, inside.id)
    }

    /** The largest preview D4 lets a sender make, beside the most text the budget leaves it. */
    private fun maximalPreviewTags(otherTags: Array<Array<String>>): Pair<Array<Array<String>>, String> {
        val jpeg = ByteArray(LinkPreviews.MAX_IMAGE_BYTES).also {
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08,
                0x02, 0x58, 0x01, 0x3B,
            ).copyInto(it)
        }
        val url = "https://example.com/" + "a".repeat(200)
        val preview = LinkPreviews.LinkPreview(
            url = url,
            title = "\"".repeat(LinkPreviews.MAX_TITLE_CHARS),
            description = "\"".repeat(LinkPreviews.MAX_DESCRIPTION_CHARS),
            publishedAt = at,
            image = LinkPreviews.Image(ImageHeaders.JPEG, jpeg, 315, 600),
        )
        val tag = LinkPreviews.assembleTag(preview)
        // Text of quotes, the worst case for escaping, as long as the budget allows.
        val prefix = "$url "
        var quotes = 0
        while (LinkPreviews.otherRumorBytes(prefix + "\"".repeat(quotes + 64), otherTags) +
            LinkPreviews.serializedTagBytes(tag) <= LinkPreviews.RUMOR_BUDGET_BYTES
        ) {
            quotes += 64
        }
        val content = prefix + "\"".repeat(quotes)
        assertEquals(
            preview,
            LinkPreviews.fitToBudget(preview, LinkPreviews.otherRumorBytes(content, otherTags)),
            "the whole preview should fit at the budget",
        )
        return (otherTags + arrayOf(tag)) to content
    }

    @Test
    fun `a group message with the largest preview at the rumor budget is a conformant app event`() {
        val (tags, content) = maximalPreviewTags(
            arrayOf(arrayOf("e", "f".repeat(64), "", "reply"), arrayOf("e", "e".repeat(64), "", "root")),
        )
        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = author,
            ev = EventTemplate(createdAt = at, kind = ChatEvent.KIND, tags = tags, content = content),
        )
        assertTrue(rumor.toJson().encodeToByteArray().size <= LinkPreviews.RUMOR_BUDGET_BYTES)
        assertConformant(MarmotAppEvent.fromEvent(rumor))
    }

    @Test
    fun `a direct message with the largest preview at the rumor budget fits its envelope and wrap`() {
        val sender = NostrSignerSync(KeyPair())
        val bob = KeyPair()
        val (tags, content) = maximalPreviewTags(
            arrayOf(PTag.assemble(bob.pubKey.toHexKey(), null), arrayOf("expiration", "${at + 86_400}")),
        )
        val wrap = MarmotDirectMessage.wrap(
            signer = sender,
            recipientPublicKey = bob.pubKey.toHexKey(),
            kind = ChatMessageEvent.KIND,
            createdAt = at,
            tags = tags,
            content = content,
        )
        // A NIP-17 wrap is the same three layers without the envelope: this is the event a
        // relay is asked to keep, and 64 KiB is a common cap.
        val wrapBytes = wrap.toJson().encodeToByteArray().size
        assertTrue(wrapBytes <= 64 * 1024, "the wrap is $wrapBytes bytes")

        val envelope = MarmotDirectMessage.envelope(sender.pubKey, bob.pubKey.toHexKey(), wrap, at)
        assertConformant(envelope)
    }

    @Test
    fun `a NIP-17 message with an 11 KiB relay hint and expiry stays within the 64 KiB wrap budget`() {
        val sender = NostrSignerSync(KeyPair())
        val bob = KeyPair()
        val longHint = "wss://relay.example/" + "a".repeat(11_000)
        val relay = NormalizedRelayUrl(longHint)
        val pTag = PTag.assemble(bob.pubKey.toHexKey(), relay)
        val expiryTag = arrayOf("expiration", "${at + 86_400}")
        val content = "https://example.com/article " + "x".repeat(9_100)
        val preview = LinkPreviews.LinkPreview(
            url = "https://example.com/article",
            title = "Short title",
            description = "Desc",
            publishedAt = at - 60,
        )
        val outerTagsBytes = LinkPreviews.serializedTagBytes(pTag) + 1 + LinkPreviews.serializedTagBytes(expiryTag) + 1
        val expiryRumorBytes = LinkPreviews.serializedTagBytes(expiryTag) + 1
        val budget = LinkPreviews.nip17RumorBudgetBytes(outerTagsBytes)
        val baseTags = arrayOf(pTag)
        val withPreview = LinkPreviews.withPreview(
            baseTags = baseTags,
            content = content,
            preview = preview,
            createdAt = at,
            extraReservedRumorBytes = expiryRumorBytes,
            budgetBytes = budget,
        ) + arrayOf(expiryTag)

        val rumor = RumorAssembler.assembleRumor<Event>(
            pubKey = sender.pubKey,
            ev = EventTemplate(createdAt = at, kind = ChatMessageEvent.KIND, tags = withPreview, content = content),
        )
        val sealed = sender.sign<com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent>(
            createdAt = at,
            kind = com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent.KIND,
            tags = emptyArray(),
            content = sender.nip44Encrypt(rumor.toJson(), bob.pubKey.toHexKey()),
        )
        val wrapper = NostrSignerSync(KeyPair())
        val wrap = wrapper.signNormal<GiftWrapEvent>(
            createdAt = at,
            kind = GiftWrapEvent.KIND,
            tags = arrayOf(pTag, expiryTag),
            content = wrapper.nip44Encrypt(sealed.toJson(), bob.pubKey.toHexKey()),
        )
        val wrapBytes = wrap.toJson().encodeToByteArray().size
        assertTrue(wrapBytes <= LinkPreviews.NIP17_WRAP_BUDGET_BYTES, "wrap was $wrapBytes bytes")
    }
}
