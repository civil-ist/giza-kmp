package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.appComponents.EncryptedMediaReferenceV2
import com.vitorpamplona.marmot.appComponents.MediaLocatorV2
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import mobi.giza.compose.nostr.DisappearingMessages

/**
 * Where an attachment's ciphertext can be fetched from, and in what order.
 * docs/p2p-media-webtorrent.md, D3, D5 and D10.
 */
object MediaLocators {
    /** The locator kind this plan adds: a magnet URI naming the ciphertext's torrent (D3). */
    const val WEBTORRENT_V1 = "webtorrent-v1"

    /** encrypted-media-v2's first locator kind. */
    const val BLOSSOM_V1 = EncryptedMediaPolicyV2.INITIAL_LOCATOR_KIND

    /**
     * The locators a sender puts in an `imeta` tag, torrent first (D3). White Noise, and any
     * client that does not know `webtorrent-v1`, skips the first and fetches the Blossom one.
     */
    fun forSending(infoHash: ByteArray?, blossomUrl: String?): List<MediaLocatorV2> {
        val locators = buildList {
            infoHash?.let { add(MediaLocatorV2(WEBTORRENT_V1, Torrents.magnetUri(it))) }
            blossomUrl?.let { add(MediaLocatorV2(BLOSSOM_V1, it)) }
        }
        require(locators.isNotEmpty()) { "an attachment needs a torrent, a Blossom copy, or both" }
        return locators
    }

    /** The first `webtorrent-v1` locator's infohash, or null. */
    fun infoHashOf(reference: EncryptedMediaReferenceV2): ByteArray? =
        reference.locators.firstNotNullOfOrNull { locator ->
            if (locator.kind == WEBTORRENT_V1) Torrents.infoHashOf(locator.value) else null
        }

    /**
     * A kind-15 message's content, which other NIP-17 clients read as the file's URL (D7): the
     * Blossom URL when there is a copy, so they can fetch it, and otherwise the magnet URI.
     */
    fun nip17ContentUrl(infoHash: ByteArray?, blossomUrl: String?): String =
        blossomUrl ?: Torrents.magnetUri(requireNotNull(infoHash) { "an attachment needs a torrent or a Blossom copy" })
}

/** One place to fetch an attachment's ciphertext from (D10). */
sealed interface MediaSource {
    /** The torrent, with every Blossom URL known for the file as a web seed beside its peers (D5). */
    data class Torrent(val infoHashHex: String, val webSeeds: List<String>) : MediaSource

    /** A Blossom URL, fetched with BUD-01's `GET`. */
    data class Blossom(val url: String) : MediaSource
}

object MediaSources {
    /**
     * Where to look, in order (D10): the torrent, with the web seeds beside it; then the Blossom
     * locators; then the group's default Blossom endpoints, as `server_root/<ciphertext hash>`,
     * which is the spec's fallback.
     *
     * [allowedLocatorKinds] is the group's policy, or null in a NIP-17 room, which has none. A
     * locator whose kind the policy does not list is unfetchable, and skipped, as the spec says.
     */
    fun fetchOrder(
        reference: EncryptedMediaReferenceV2,
        allowedLocatorKinds: Set<String>?,
        defaultBlossomEndpoints: List<String>,
    ): List<MediaSource> {
        fun allowed(kind: String) = allowedLocatorKinds == null || kind in allowedLocatorKinds

        val blossomLocators = if (allowed(MediaLocators.BLOSSOM_V1)) {
            reference.locators.filter { it.kind == MediaLocators.BLOSSOM_V1 }.map { it.value }
        } else {
            emptyList()
        }
        val fallbacks = if (allowed(MediaLocators.BLOSSOM_V1)) {
            val hash = reference.ciphertextSha256.toHexKey()
            defaultBlossomEndpoints.map { it.trimEnd('/') + "/" + hash }
        } else {
            emptyList()
        }
        val torrent = if (allowed(MediaLocators.WEBTORRENT_V1)) {
            MediaLocators.infoHashOf(reference)?.let {
                MediaSource.Torrent(it.toHexKey(), (blossomLocators + fallbacks).distinct())
            }
        } else {
            null
        }
        return listOfNotNull(torrent) + (blossomLocators + fallbacks).distinct().map { MediaSource.Blossom(it) }
    }
}

/** How long a device seeds an attachment, and when it fetches one without a tap. D9 and D10. */
object MediaLifetimes {
    /** The seeding cap for a message that never expires. Proposed, and waiting on a decision (Phase 0, check 11). */
    const val SEEDING_CAP_SECONDS: Long = 30 * DisappearingMessages.DAY

    /**
     * Larger attachments wait for a tap. Proposed, and waiting on a decision (Phase 0, check 11).
     * A plaintext size: what a sender may send.
     */
    const val AUTO_FETCH_MAX_BYTES: Long = 25L * 1024 * 1024

    /** What either cipher adds to a file: the AEAD's tag, ChaCha20-Poly1305's or AES-GCM's. Nothing is padded. */
    const val CIPHER_OVERHEAD_BYTES: Long = 16

    /**
     * The most ciphertext a receiver takes without a tap: the largest file a sender may send,
     * encrypted. Every fetch is capped at this, not at [AUTO_FETCH_MAX_BYTES], or a file at the
     * limit would be sent and then refused by everyone it was sent to.
     */
    const val AUTO_FETCH_MAX_CIPHERTEXT_BYTES: Long = AUTO_FETCH_MAX_BYTES + CIPHER_OVERHEAD_BYTES

    /**
     * When this device stops seeding: the message's expiry, or the cap after it was sent,
     * whichever is first. A deletion ends it sooner, and is the caller's to notice.
     */
    fun seedingEndsAt(sentAt: Long, messageExpiresAt: Long?): Long {
        val cap = sentAt + SEEDING_CAP_SECONDS
        return if (messageExpiresAt == null) cap else minOf(messageExpiresAt, cap)
    }

    fun fetchesAutomatically(lengthBytes: Long): Boolean = lengthBytes in 1..AUTO_FETCH_MAX_BYTES
}
