package mobi.giza.compose.nostr

import kotlin.io.encoding.Base64
import mobi.giza.compose.network.RemoteMediaPolicy

/**
 * Link previews built by the sender and carried in the rumor. docs/link-previews.md.
 *
 * Everything here is pure: which links may have a preview, the `link_preview` tag both ways
 * (D3), the checks a receiver makes before a card is shown (D5), and the size budget a preview
 * has to fit (D4). The composer, the send path and every receiver call the same functions, so
 * a preview the sender would not have made is a preview no receiver shows.
 */
object LinkPreviews {
    const val TAG = "link_preview"

    const val MAX_TITLE_CHARS = 300
    const val MAX_DESCRIPTION_CHARS = 600

    /** The thumbnail a sender makes: JPEG, at most this many bytes and this long an edge. D4. */
    const val MAX_IMAGE_BYTES = 12 * 1024
    const val SENDER_MAX_IMAGE_EDGE = 600

    /** What a receiver accepts: a little more than a sender makes, never more than this. D5.6. */
    const val MAX_IMAGE_BASE64_CHARS = 16 * 1024
    const val RECEIVER_MAX_IMAGE_EDGE = 1024

    /** The whole tag, serialized. D4. */
    const val MAX_TAG_BYTES = 20 * 1024

    /** Relay event cap a NIP-17 gift wrap must stay under. */
    const val NIP17_WRAP_BUDGET_BYTES = 64 * 1024
    private const val NIP44_MAX_PLAINTEXT_BYTES = 65_535
    private const val SEAL_FIXED_BYTES = 384
    private const val WRAP_FIXED_BYTES = 384

    /**
     * The serialized rumor a preview may bring a message up to. The tightest path sets it: a
     * direct message inside a group is a rumor, NIP-44-encrypted into a seal, encrypted again
     * into a wrap, and carried as `MarmotJson` content, which refuses anything over 64 KiB. Each
     * layer is base64, and NIP-44 pads, so a 28 KiB rumor makes an envelope of about 56 KB and a
     * 40 KiB one does not fit. The same budget keeps a NIP-17 wrap under the 64 KiB many relays
     * cap an event at. `MarmotPayloadBoundsTest` measures it against both.
     */
    const val RUMOR_BUDGET_BYTES = 28 * 1024

    /** A rumor's fields other than its tags and content: id, pubkey, created_at, kind, keys. */
    const val RUMOR_FIXED_BYTES = 256

    /** 2000-01-01T00:00:00Z. A `published` earlier than this is not believed. D5.7. */
    const val EARLIEST_PUBLISHED = 946_684_800L
    const val PUBLISHED_FUTURE_SLACK_SECONDS = 24L * 60L * 60L

    private val ALLOWED_IMAGE_MIMES = setOf(ImageHeaders.JPEG, ImageHeaders.PNG, ImageHeaders.WEBP)

    class Image(
        val mime: String,
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Image && mime == other.mime && width == other.width && height == other.height &&
                bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = (mime.hashCode() * 31 + bytes.contentHashCode()) * 31 + width * 7 + height

        override fun toString(): String = "Image($mime, ${bytes.size} bytes, ${width}x$height)"
    }

    data class LinkPreview(
        val url: String,
        val title: String,
        val description: String? = null,
        val publishedAt: Long? = null,
        val image: Image? = null,
    )

    // -- which links ------------------------------------------------------------------------

    /**
     * Whether [url] may have a preview at all: `https`, a public host the hardened client would
     * fetch from, and a plain ASCII domain name. No IP literals, which have no name to show, and
     * no internationalised names, whose homographs D5.3 refuses rather than tries to detect.
     */
    fun isPreviewable(url: String): Boolean {
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val host = ChatMarkdown.extractUrlHostOrNull(url) ?: return false
        if (!isPlainDomainName(host)) return false
        return RemoteMediaPolicy.validateRemoteMediaUrlOrNull(url) == url
    }

    internal fun isPlainDomainName(host: String): Boolean {
        if (host.length > 253 || host.isEmpty()) return false
        if (host.any { !(it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.') }) return false
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { it.isEmpty() || it.length > 63 }) return false
        val tld = labels.last()
        return tld.all { it in 'a'..'z' } || tld.startsWith("xn--")
    }

    /** Every link in [content] that may have a preview, in order. */
    fun previewableUrls(content: String): List<String> =
        ChatMarkdown.linkedUrls(content).filter(::isPreviewable)

    /** The link a preview of [content] is for: the first one that may have one. D9. */
    fun firstPreviewableUrl(content: String): String? =
        ChatMarkdown.linkedUrls(content).firstOrNull(::isPreviewable)

    /**
     * What the chat list shows for a line: its preview's title when the line is nothing but
     * the one link, which is all a reader would otherwise see of it; the words otherwise.
     * docs/link-previews.md, Phase 6.
     */
    fun chatListText(content: String, previewTitle: String?): String {
        if (previewTitle.isNullOrBlank()) return content
        val links = ChatMarkdown.linkedUrls(content)
        return if (links.size == 1 && content.trim() == links.single()) previewTitle else content
    }

    /** The domain a card shows: always the URL's own host, never anything the sender said. D5.4. */
    fun displayHost(url: String): String? =
        ChatMarkdown.extractUrlHostOrNull(url)?.removePrefix("www.")

    // -- the tag ----------------------------------------------------------------------------

    fun assembleTag(preview: LinkPreview): Array<String> {
        val entries = ArrayList<String>(7)
        entries += TAG
        entries += "url ${preview.url}"
        entries += "title ${preview.title}"
        preview.description?.let { entries += "description $it" }
        preview.publishedAt?.let { entries += "published $it" }
        preview.image?.let { image ->
            entries += "image data:${image.mime};base64,${Base64.encode(image.bytes)}"
            entries += "dim ${image.width}x${image.height}"
        }
        return entries.toTypedArray()
    }

    /**
     * The preview the first `link_preview` tag in [tags] describes, structurally: `url` and
     * `title` present, the image a bounded, well-formed data URI of an allowed type whose header
     * gives its size. Unknown keys are ignored and the first of a repeated key counts (D3).
     * Nothing here says the preview belongs to its message: that is [acceptForMessage].
     */
    fun parseTag(tags: Array<Array<String>>): LinkPreview? {
        val tag = tags.firstOrNull { it.isNotEmpty() && it[0] == TAG } ?: return null
        val values = HashMap<String, String>()
        for (k in 1 until tag.size) {
            val entry = tag[k]
            val space = entry.indexOf(' ')
            if (space <= 0) continue
            val key = entry.substring(0, space)
            if (key !in values) values[key] = entry.substring(space + 1)
        }
        val url = values["url"] ?: return null
        val title = values["title"] ?: return null
        val image = values["image"]?.let { parseImage(it) ?: return null }
        return LinkPreview(
            url = url,
            title = title,
            description = values["description"],
            publishedAt = values["published"]?.toLongOrNull(),
            image = image,
        )
    }

    private fun parseImage(dataUri: String): Image? {
        if (!dataUri.startsWith("data:")) return null
        val comma = dataUri.indexOf(',')
        if (comma < 0) return null
        val header = dataUri.substring(5, comma)
        if (!header.endsWith(";base64")) return null
        val mime = header.removeSuffix(";base64").lowercase()
        if (mime !in ALLOWED_IMAGE_MIMES) return null
        val payload = dataUri.substring(comma + 1)
        if (payload.isEmpty() || payload.length > MAX_IMAGE_BASE64_CHARS) return null
        val bytes = runCatching { Base64.decode(payload) }.getOrNull() ?: return null
        val size = ImageHeaders.sizeOf(bytes, mime) ?: return null
        if (size.width > RECEIVER_MAX_IMAGE_EDGE || size.height > RECEIVER_MAX_IMAGE_EDGE) return null
        return Image(mime = mime, bytes = bytes, width = size.width, height = size.height)
    }

    // -- the receiver's checks --------------------------------------------------------------

    /**
     * [preview] as it may be shown under a message whose text is [content], written at
     * [createdAt] (unix seconds), or null if it may not be shown at all. D5, in one place: the
     * receivers and the send path both call it, so a stale preview is never sent either.
     */
    fun acceptForMessage(preview: LinkPreview, content: String, createdAt: Long): LinkPreview? {
        if (preview.url != firstPreviewableUrl(content)) return null
        val title = sanitizeText(preview.title, MAX_TITLE_CHARS) ?: return null
        val description = preview.description?.let { sanitizeText(it, MAX_DESCRIPTION_CHARS) }
        val publishedAt = preview.publishedAt?.takeIf {
            it >= EARLIEST_PUBLISHED && it <= createdAt + PUBLISHED_FUTURE_SLACK_SECONDS
        }
        val image = preview.image?.let { image ->
            if (image.mime !in ALLOWED_IMAGE_MIMES) return null
            val declared = ImageHeaders.sizeOf(image.bytes, image.mime) ?: return null
            if (declared.width > RECEIVER_MAX_IMAGE_EDGE || declared.height > RECEIVER_MAX_IMAGE_EDGE) return null
            if (image.bytes.size > MAX_IMAGE_BASE64_CHARS * 3 / 4) return null
            Image(image.mime, image.bytes, declared.width, declared.height)
        }
        return LinkPreview(
            url = preview.url,
            title = title,
            description = description,
            publishedAt = publishedAt,
            image = image,
        )
    }

    /**
     * [raw] as plain, single-line, bounded text, or null if nothing is left. Control characters
     * and the bidi embeddings, overrides and isolates are removed, so a title cannot reverse the
     * text after it. Runs of whitespace become one space. D5.5.
     */
    fun sanitizeText(raw: String, maxChars: Int): String? {
        val out = StringBuilder(minOf(raw.length, maxChars + 1))
        var pendingSpace = false
        for (c in raw) {
            if (isStripped(c)) continue
            if (c.isWhitespace()) {
                pendingSpace = out.isNotEmpty()
                continue
            }
            if (pendingSpace) {
                out.append(' ')
                pendingSpace = false
            }
            out.append(c)
            if (out.length >= maxChars + 1) break
        }
        if (out.isEmpty()) return null
        if (out.length <= maxChars) return out.toString()
        var cut = maxChars - 1
        if (cut > 0 && out[cut - 1].isHighSurrogate()) cut -= 1
        return out.substring(0, cut).trimEnd() + "…"
    }

    private fun isStripped(c: Char): Boolean {
        val code = c.code
        return (code < 0x20 && c != '\t' && c != '\n' && c != '\r') ||
            code in 0x7F..0x9F ||
            code in 0x202A..0x202E ||
            code in 0x2066..0x2069 ||
            code == 0x200E || code == 0x200F || code == 0x061C
    }

    // -- the budget -------------------------------------------------------------------------

    /** The bytes [tag] adds to a serialized rumor's `tags` array. */
    fun serializedTagBytes(tag: Array<String>): Int =
        2 + tag.sumOf { jsonStringBytes(it) + 1 }

    /** The bytes [value] takes as a JSON string, quotes and escapes included. */
    fun jsonStringBytes(value: String): Int {
        var bytes = 2
        for (c in value) {
            bytes += when {
                c == '"' || c == '\\' || c == '\n' || c == '\r' || c == '\t' || c == '\b' || c == '\u000C' -> 2
                c.code < 0x20 -> 6
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                c.isSurrogate() -> 2 // a pair is four bytes, counted two per half
                else -> 3
            }
        }
        return bytes
    }

    /** The serialized bytes of a rumor with [content] and [otherTags], before any preview. */
    fun otherRumorBytes(content: String, otherTags: Array<Array<String>>): Int =
        RUMOR_FIXED_BYTES + jsonStringBytes(content) + otherTags.sumOf { serializedTagBytes(it) + 1 }

    /** Base64 length of a NIP-44 v2 payload for [plaintextBytes], or [Int.MAX_VALUE] past 65,535 B. */
    internal fun nip44Base64Bytes(plaintextBytes: Int): Int {
        if (plaintextBytes !in 1..NIP44_MAX_PLAINTEXT_BYTES) return Int.MAX_VALUE
        val padded = if (plaintextBytes <= 32) {
            32
        } else {
            val nextPower = 1 shl (32 - (plaintextBytes - 1).countLeadingZeroBits())
            val chunk = if (nextPower <= 256) 32 else nextPower / 8
            chunk * (((plaintextBytes - 1) / chunk) + 1)
        }
        val raw = padded + 67
        return ((raw + 2) / 3) * 4
    }

    /** Conservative serialized byte size of a NIP-17 gift wrap carrying [rumorBytes] and [outerWrapTagsBytes]. */
    fun estimatedNip17WrapBytes(rumorBytes: Int, outerWrapTagsBytes: Int): Int {
        val sealedContent = nip44Base64Bytes(rumorBytes)
        if (sealedContent == Int.MAX_VALUE || sealedContent > NIP44_MAX_PLAINTEXT_BYTES - SEAL_FIXED_BYTES) {
            return Int.MAX_VALUE
        }
        val wrappedContent = nip44Base64Bytes(SEAL_FIXED_BYTES + sealedContent)
        if (wrappedContent == Int.MAX_VALUE) return Int.MAX_VALUE
        val overhead = WRAP_FIXED_BYTES.toLong() + outerWrapTagsBytes.coerceAtLeast(0).toLong() + wrappedContent.toLong()
        return overhead.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** Largest rumor budget inside [RUMOR_BUDGET_BYTES] whose NIP-17 wrap stays within [wrapBudgetBytes]. */
    fun nip17RumorBudgetBytes(
        outerWrapTagsBytes: Int,
        wrapBudgetBytes: Int = NIP17_WRAP_BUDGET_BYTES,
    ): Int {
        var lo = 0
        var hi = RUMOR_BUDGET_BYTES
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (estimatedNip17WrapBytes(mid, outerWrapTagsBytes) <= wrapBudgetBytes) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return lo
    }

    /**
     * [baseTags] with [preview]'s tag added, if the preview still belongs to [content] and fits
     * the budget beside it, or [baseTags] unchanged. The send path calls this on every branch
     * before the expiry stamp and before the id is hashed (D2), so the preview is signed with
     * the message and a stale one is never sent.
     */
    fun withPreview(
        baseTags: Array<Array<String>>,
        content: String,
        preview: LinkPreview?,
        createdAt: Long,
        extraReservedRumorBytes: Int = 0,
        budgetBytes: Int = RUMOR_BUDGET_BYTES,
    ): Array<Array<String>> {
        val accepted = preview?.let { acceptForMessage(it, content, createdAt) } ?: return baseTags
        val fitted = fitToBudget(
            preview = accepted,
            otherRumorBytes = otherRumorBytes(content, baseTags) + extraReservedRumorBytes.coerceAtLeast(0),
            budgetBytes = budgetBytes,
        ) ?: return baseTags
        return baseTags + arrayOf(assembleTag(fitted))
    }

    /**
     * [preview] cut down until its tag fits beside [otherRumorBytes] of the rumor's other
     * fields: the image goes first, then the description, then the preview. The message itself
     * is always sent, with or without. D4.
     */
    fun fitToBudget(
        preview: LinkPreview,
        otherRumorBytes: Int,
        budgetBytes: Int = RUMOR_BUDGET_BYTES,
    ): LinkPreview? {
        val candidates = listOf(
            preview,
            preview.copy(image = null),
            preview.copy(image = null, description = null),
        )
        return candidates.firstOrNull { candidate ->
            val tagBytes = serializedTagBytes(assembleTag(candidate))
            tagBytes <= MAX_TAG_BYTES && otherRumorBytes + tagBytes <= budgetBytes
        }
    }
}
