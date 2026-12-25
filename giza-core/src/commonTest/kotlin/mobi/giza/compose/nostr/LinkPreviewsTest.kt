package mobi.giza.compose.nostr

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mobi.giza.compose.nostr.LinkPreviews.LinkPreview

/** docs/link-previews.md, D3 to D5: the tag, the checks a receiver makes, and the budget. */
class LinkPreviewsTest {
    private val at = 1_766_361_600L
    private val url = "https://example.com/article"
    private val content = "have a look $url"

    // -- headers built by hand: only the bytes the size readers look at ---------------------

    private fun jpeg(width: Int, height: Int): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08,
        (height shr 8).toByte(), height.toByte(), (width shr 8).toByte(), width.toByte(),
        0x03, 0x01, 0x22, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01,
        0xFF.toByte(), 0xD9.toByte(),
    )

    private fun png(width: Int, height: Int): ByteArray {
        fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        return byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            be32(13) + "IHDR".encodeToByteArray() + be32(width) + be32(height) +
            byteArrayOf(8, 2, 0, 0, 0) + be32(0)
    }

    private fun webpExtended(width: Int, height: Int): ByteArray {
        fun le24(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte())
        return "RIFF".encodeToByteArray() + byteArrayOf(22, 0, 0, 0) + "WEBP".encodeToByteArray() +
            "VP8X".encodeToByteArray() + byteArrayOf(10, 0, 0, 0) + byteArrayOf(0, 0, 0, 0) +
            le24(width - 1) + le24(height - 1)
    }

    private fun image(bytes: ByteArray = jpeg(400, 210), mime: String = ImageHeaders.JPEG) =
        LinkPreviews.Image(mime, bytes, 400, 210)

    private fun preview(
        url: String = this.url,
        title: String = "The title",
        description: String? = "A line about it",
        publishedAt: Long? = at - 3_600,
        image: LinkPreviews.Image? = image(),
    ) = LinkPreview(url, title, description, publishedAt, image)

    // -- headers ----------------------------------------------------------------------------

    @Test
    fun `reads the size from JPEG PNG and WebP headers without decoding`() {
        assertEquals(ImageHeaders.Size(400, 210), ImageHeaders.sizeOf(jpeg(400, 210), ImageHeaders.JPEG))
        assertEquals(ImageHeaders.Size(64, 48), ImageHeaders.sizeOf(png(64, 48), ImageHeaders.PNG))
        assertEquals(ImageHeaders.Size(1000, 700), ImageHeaders.sizeOf(webpExtended(1000, 700), ImageHeaders.WEBP))
        assertNull(ImageHeaders.sizeOf(png(64, 48), ImageHeaders.JPEG), "a PNG labelled JPEG")
        assertNull(ImageHeaders.sizeOf(byteArrayOf(0xFF.toByte(), 0xD8.toByte()), ImageHeaders.JPEG))
        assertNull(ImageHeaders.sizeOf(ByteArray(0), ImageHeaders.PNG))
        assertNull(ImageHeaders.sizeOf(jpeg(0, 10), ImageHeaders.JPEG), "a zero edge")
        // SOF length must be at least 7 and fit inside the available bytes.
        val shortSof = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x06, 0x08, 0x00, 0x0A, 0x00, 0x0A,
        )
        assertNull(ImageHeaders.sizeOf(shortSof, ImageHeaders.JPEG), "SOF segment shorter than 7 bytes")
        val truncatedSof = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x20, 0x08, 0x00, 0x0A, 0x00, 0x0A,
        )
        assertNull(ImageHeaders.sizeOf(truncatedSof, ImageHeaders.JPEG), "SOF segment exceeds byte buffer")
    }

    // -- which links ------------------------------------------------------------------------

    @Test
    fun `only https links to plain public domain names may have a preview`() {
        assertTrue(LinkPreviews.isPreviewable("https://example.com/a"))
        assertTrue(LinkPreviews.isPreviewable("https://xn--bcher-kva.example/"))
        assertFalse(LinkPreviews.isPreviewable("http://example.com/a"), "http")
        assertFalse(LinkPreviews.isPreviewable("https://bücher.example/"), "non-ASCII host")
        assertFalse(LinkPreviews.isPreviewable("https://93.184.216.34/"), "IPv4 literal")
        assertFalse(LinkPreviews.isPreviewable("https://[2606:2800:220:1::1]/"), "IPv6 literal")
        assertFalse(LinkPreviews.isPreviewable("https://localhost/"), "single label")
        assertFalse(LinkPreviews.isPreviewable("https://router.local/"), "local name")
        assertFalse(LinkPreviews.isPreviewable("https://user:pass@example.com/"), "credentials")
    }

    @Test
    fun `the first previewable link is the one a preview is for`() {
        val text = "http://plain.example then `https://code.example` then $url and https://second.example"
        assertEquals(listOf(url, "https://second.example"), LinkPreviews.previewableUrls(text))
        assertEquals(url, LinkPreviews.firstPreviewableUrl(text))
        assertNull(LinkPreviews.firstPreviewableUrl("no links here"))
        assertEquals("example.com", LinkPreviews.displayHost("https://www.example.com/x"))
    }

    // -- the tag ----------------------------------------------------------------------------

    @Test
    fun `the tag round-trips`() {
        val original = preview()
        val tag = LinkPreviews.assembleTag(original)
        assertEquals(LinkPreviews.TAG, tag[0])
        assertEquals("url $url", tag[1])
        assertEquals(original, LinkPreviews.parseTag(arrayOf(arrayOf("p", "a".repeat(64)), tag)))

        val bare = preview(description = null, publishedAt = null, image = null)
        assertEquals(bare, LinkPreviews.parseTag(arrayOf(LinkPreviews.assembleTag(bare))))
    }

    @Test
    fun `unknown keys are ignored while the first of a repeated key counts and url and title are required`() {
        val parsed = LinkPreviews.parseTag(
            arrayOf(arrayOf(LinkPreviews.TAG, "url $url", "colour blue", "title First", "title Second", "nokey"))
        )
        assertEquals("First", parsed?.title)
        assertNull(LinkPreviews.parseTag(arrayOf(arrayOf(LinkPreviews.TAG, "url $url"))))
        assertNull(LinkPreviews.parseTag(arrayOf(arrayOf(LinkPreviews.TAG, "title only"))))
        assertNull(LinkPreviews.parseTag(arrayOf(arrayOf("e", "x"))))

        // Only the first link_preview tag is read.
        val two = arrayOf(
            arrayOf(LinkPreviews.TAG, "url $url", "title One"),
            arrayOf(LinkPreviews.TAG, "url https://other.example", "title Two"),
        )
        assertEquals("One", LinkPreviews.parseTag(two)?.title)
    }

    @Test
    fun `a bad image makes the preview unreadable`() {
        fun withImage(dataUri: String) =
            LinkPreviews.parseTag(arrayOf(arrayOf(LinkPreviews.TAG, "url $url", "title T", "image $dataUri")))

        val good = Base64.encode(jpeg(400, 210))
        assertNotNull(withImage("data:image/jpeg;base64,$good"))
        assertNotNull(withImage("data:image/png;base64,${Base64.encode(png(10, 10))}"))
        assertNull(withImage("data:image/svg+xml;base64,$good"), "svg")
        assertNull(withImage("data:image/png;base64,$good"), "mislabelled")
        assertNull(withImage("https://example.com/i.jpg"), "a URL, which a receiver would have to fetch")
        assertNull(withImage("data:image/jpeg,$good"), "not base64")
        assertNull(withImage("data:image/jpeg;base64,!!!"), "garbage")
        assertNull(withImage("data:image/jpeg;base64,${"A".repeat(LinkPreviews.MAX_IMAGE_BASE64_CHARS + 4)}"), "oversized")
        assertNull(withImage("data:image/jpeg;base64,${Base64.encode(jpeg(4000, 3000))}"), "decompression bomb")
    }

    // -- the receiver's checks --------------------------------------------------------------

    @Test
    fun `a preview is shown only for the first previewable link in its own message`() {
        assertNotNull(LinkPreviews.acceptForMessage(preview(), content, at))
        assertNull(LinkPreviews.acceptForMessage(preview(), "no link here", at), "URL missing from the text")
        assertNull(
            LinkPreviews.acceptForMessage(preview(), "first https://first.example then $url", at),
            "not the first link",
        )
        assertNull(LinkPreviews.acceptForMessage(preview(), "in code: `$url`", at), "inside code")
        assertNull(
            LinkPreviews.acceptForMessage(preview(url = "http://example.com/a"), "see http://example.com/a", at),
            "http",
        )
        assertNull(LinkPreviews.acceptForMessage(preview(title = " ‮\u0007 "), content, at), "nothing left of the title")
    }

    @Test
    fun `text is plain single-line and bounded`() {
        val accepted = LinkPreviews.acceptForMessage(
            preview(
                title = "Invoice‮gpj.exe\n\n  for   you",
                description = "x".repeat(2_000),
            ),
            content,
            at,
        )!!
        assertEquals("Invoicegpj.exe for you", accepted.title)
        assertEquals(LinkPreviews.MAX_DESCRIPTION_CHARS, accepted.description!!.length)
        assertTrue(accepted.description!!.endsWith("…"))

        assertNull(LinkPreviews.sanitizeText("⁦⁩‎", 10))
        assertEquals("a b", LinkPreviews.sanitizeText("  a \t\r\n b  ", 10))
        // A cut never splits a surrogate pair.
        val emoji = "😀".repeat(10)
        val cut = LinkPreviews.sanitizeText(emoji, 6)!!
        assertFalse(cut.dropLast(1).last().isHighSurrogate())
    }

    @Test
    fun `an implausible date is dropped and the rest kept`() {
        assertNull(LinkPreviews.acceptForMessage(preview(publishedAt = 100L), content, at)!!.publishedAt)
        assertNull(LinkPreviews.acceptForMessage(preview(publishedAt = at + 3 * 86_400L), content, at)!!.publishedAt)
        assertEquals(at - 3_600, LinkPreviews.acceptForMessage(preview(), content, at)!!.publishedAt)
    }

    // -- the budget -------------------------------------------------------------------------

    @Test
    fun `a preview drops its image then its description then itself before dropping the message`() {
        val full = preview(image = image(ByteArray(LinkPreviews.MAX_IMAGE_BYTES).also { jpeg(400, 210).copyInto(it) }))
        val fullBytes = LinkPreviews.serializedTagBytes(LinkPreviews.assembleTag(full))
        assertTrue(fullBytes <= LinkPreviews.MAX_TAG_BYTES, "a maximal preview fits its own cap: $fullBytes")

        assertEquals(full, LinkPreviews.fitToBudget(full, otherRumorBytes = 1_000))
        assertNull(LinkPreviews.fitToBudget(full, otherRumorBytes = LinkPreviews.RUMOR_BUDGET_BYTES - 1_000)?.image)

        val longDescription = full.copy(description = "d".repeat(LinkPreviews.MAX_DESCRIPTION_CHARS))
        val tight = LinkPreviews.RUMOR_BUDGET_BYTES - LinkPreviews.serializedTagBytes(
            LinkPreviews.assembleTag(longDescription.copy(image = null, description = null))
        )
        val fitted = LinkPreviews.fitToBudget(longDescription, otherRumorBytes = tight)
        assertNotNull(fitted)
        assertNull(fitted.image)
        assertNull(fitted.description)
        assertNull(LinkPreviews.fitToBudget(full, otherRumorBytes = LinkPreviews.RUMOR_BUDGET_BYTES))
    }

    @Test
    fun `JSON string sizes count escapes and multi-byte characters`() {
        assertEquals(2, LinkPreviews.jsonStringBytes(""))
        assertEquals(5, LinkPreviews.jsonStringBytes("abc"))
        assertEquals(6, LinkPreviews.jsonStringBytes("\"\n"))
        assertEquals(8, LinkPreviews.jsonStringBytes("\u0001"))
        assertEquals(4, LinkPreviews.jsonStringBytes("é"))
        assertEquals(6, LinkPreviews.jsonStringBytes("😀"))
    }

    @Test
    fun `the send path adds a preview only while it belongs to the text`() {
        val base = arrayOf(arrayOf("p", "a".repeat(64)))
        val withIt = LinkPreviews.withPreview(base, content, preview(), at)
        assertEquals(2, withIt.size)
        assertEquals(LinkPreviews.TAG, withIt.last()[0])
        assertEquals(base.toList().map { it.toList() }, withIt.dropLast(1).map { it.toList() })

        assertEquals(base, LinkPreviews.withPreview(base, content, null, at))
        assertEquals(base, LinkPreviews.withPreview(base, "the link was deleted", preview(), at))

        // A long message keeps its preview without the image.
        val long = "$content " + "x".repeat(LinkPreviews.RUMOR_BUDGET_BYTES - 4_000)
        val fullImage = image(ByteArray(LinkPreviews.MAX_IMAGE_BYTES).also { jpeg(400, 210).copyInto(it) })
        val fitted = LinkPreviews.parseTag(LinkPreviews.withPreview(base, long, preview(image = fullImage), at))
        assertNotNull(fitted)
        assertNull(fitted.image)
    }

    @Test
    fun `the chat list shows the title only for a line that is nothing but its link`() {
        assertEquals("The title", LinkPreviews.chatListText("  $url ", "The title"))
        assertEquals(content, LinkPreviews.chatListText(content, "The title"), "words beside the link are kept")
        assertEquals(url, LinkPreviews.chatListText(url, null))
        assertEquals("$url $url", LinkPreviews.chatListText("$url $url", "The title"))
    }

    @Test
    fun `ambiguous authority and backslash urls are neither previewable nor given a display host`() {
        val badUrls = listOf(
            "https://user:pass@bank.com/article",
            "https://@bank.com/article",
            "https://evil.com\\@bank.com/article",
            "https://evil.com\\\\@bank.com/article",
            "https://bank.com:0/article",
            "https://bank.com:-0/article",
            "https://bank.com:/article",
            "https://bank.com:+443/article",
            "https://bank.com:65536/article",
            "https://[2001:4860:4860::8888]:+443/article",
        )
        badUrls.forEach { bad ->
            assertFalse(LinkPreviews.isPreviewable(bad), "expected not previewable: $bad")
            assertNull(LinkPreviews.displayHost(bad), "expected null displayHost: $bad")
        }
        assertTrue(LinkPreviews.isPreviewable("https://bank.com:8443/article"))
        assertEquals("bank.com", LinkPreviews.displayHost("https://bank.com:8443/article"))
    }
}
