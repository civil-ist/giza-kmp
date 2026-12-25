package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import fr.acinq.bitcoin.crypto.Digest

/**
 * A torrent of one attachment's ciphertext. docs/p2p-media-webtorrent.md, D3.
 *
 * [bytes] is the whole `.torrent`: one dictionary holding only `info`, with no `announce`. Giza adds
 * its own loopback tracker to a torrent locally (D4), and that tracker never leaves the device, so
 * the file names none.
 */
class TorrentFile(
    /** The v1 infohash: SHA-1 of the bencoded `info` dictionary, 20 bytes. */
    val infoHash: ByteArray,
    val bytes: ByteArray,
    val name: String,
    val length: Long,
    val pieceLength: Int,
    val pieceCount: Int,
) {
    val infoHashHex: String get() = infoHash.toHexKey()
    val magnetUri: String get() = Torrents.magnetUri(infoHash)
}

object Torrents {
    /** BitTorrent's block size, and so the smallest piece worth having. */
    const val MIN_PIECE_LENGTH = 16 * 1024

    /** Pieces are doubled until a file has at most this many, so the `info` dictionary stays small. */
    const val MAX_PIECES = 1024

    /** v1 infohashes are SHA-1, 20 bytes. */
    const val INFO_HASH_LENGTH = 20

    private const val SHA1_LENGTH = 20
    private const val MAGNET_PREFIX = "magnet:?xt=urn:btih:"

    /** The smallest power of two, at least [MIN_PIECE_LENGTH], that splits [length] into at most [MAX_PIECES]. */
    fun pieceLengthFor(length: Long): Int {
        require(length > 0) { "an empty file has no torrent" }
        var piece = MIN_PIECE_LENGTH.toLong()
        while ((length + piece - 1) / piece > MAX_PIECES) piece *= 2
        require(piece <= Int.MAX_VALUE) { "a file of $length bytes is too large for one torrent" }
        return piece.toInt()
    }

    /**
     * The torrent of [ciphertext]. Its `name` is [ciphertextSha256] in hex, so the real filename
     * never enters it.
     *
     * It is not `private` (BEP 27). A receiver starts from the magnet URI alone and needs the
     * `info` dictionary from a peer (BEP 9), and libtorrent serves no metadata for a private
     * torrent; the WebRTC gate test stalled at "downloading metadata" until the flag went. What the
     * flag would have guarded against -- the DHT, peer exchange, local discovery -- is switched off
     * in Giza's session instead (D11).
     */
    fun build(ciphertext: ByteArray, ciphertextSha256: ByteArray): TorrentFile {
        require(ciphertextSha256.size == 32) { "ciphertext_sha256 must be 32 bytes" }
        val length = ciphertext.size.toLong()
        val pieceLength = pieceLengthFor(length)
        val pieceCount = ((length + pieceLength - 1) / pieceLength).toInt()

        val pieces = ByteArray(pieceCount * SHA1_LENGTH)
        val sha1 = Digest.sha1()
        val digest = ByteArray(SHA1_LENGTH)
        for (index in 0 until pieceCount) {
            val start = index * pieceLength
            val end = minOf(start + pieceLength, ciphertext.size)
            sha1.reset()
            sha1.update(ciphertext, start, end - start)
            sha1.doFinal(digest, 0)
            digest.copyInto(pieces, index * SHA1_LENGTH)
        }

        val name = ciphertextSha256.toHexKey()
        val info = mapOf(
            "length" to length,
            "name" to name,
            "piece length" to pieceLength.toLong(),
            "pieces" to pieces,
        )
        val encodedInfo = Bencode.encode(info)
        val infoHash = Digest.sha1().hash(encodedInfo)
        val bytes = Bencode.encode(mapOf("info" to info))
        return TorrentFile(infoHash, bytes, name, length, pieceLength, pieceCount)
    }

    /** A magnet URI naming only the v1 infohash: no tracker, no name, no web seed (D3). */
    fun magnetUri(infoHash: ByteArray): String {
        require(infoHash.size == INFO_HASH_LENGTH) { "a v1 infohash is $INFO_HASH_LENGTH bytes" }
        return MAGNET_PREFIX + infoHash.toHexKey()
    }

    /**
     * The infohash a magnet URI names, or null when it is not a v1 magnet with a 40-hex `btih`.
     * Other parameters are ignored: a tracker or web seed in someone else's magnet is not one Giza
     * would use, since it adds its own.
     */
    fun infoHashOf(magnetUri: String): ByteArray? {
        if (!magnetUri.startsWith("magnet:?")) return null
        val xt = magnetUri.removePrefix("magnet:?").split('&')
            .firstOrNull { it.startsWith("xt=urn:btih:", ignoreCase = true) }
            ?: return null
        val hex = xt.substring("xt=urn:btih:".length)
        if (hex.length != INFO_HASH_LENGTH * 2) return null
        return hexToBytes(hex)
    }

    internal fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[2 * i].digitToIntOrNull(16) ?: return null
            val lo = hex[2 * i + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
