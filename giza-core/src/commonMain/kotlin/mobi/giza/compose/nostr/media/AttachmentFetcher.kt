package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.dao.ChatAttachmentDao
import mobi.giza.compose.database.model.ChatAttachment

/** How to open an attachment once its ciphertext is here. */
sealed interface AttachmentKeys {
    /**
     * A Marmot attachment: the media secrets to try, the message's epoch first, plus any per-object
     * `file_key`s brought by device-group history sync when the historical epoch secret is absent.
     * A commit between a sender encrypting a file and sending its message moves the epoch, so the
     * one before is worth a try; the AEAD makes a wrong guess harmless.
     */
    class Group(
        val mediaSecrets: List<ByteArray>,
        val fileKeys: List<ByteArray> = emptyList(),
    ) : AttachmentKeys

    /** A NIP-17 attachment: the key and nonce its kind-15 message carried. */
    class Nip17(val key: ByteArray, val nonce: ByteArray) : AttachmentKeys
}

/** What the fetcher needs to know about an attachment's chat. */
class FetchContext(
    val sender: HexKey,
    val members: Collection<HexKey>,
    /** The group's `allowed_locator_kinds`, or null in a NIP-17 room, which allows every kind. */
    val allowedLocatorKinds: Set<String>?,
    /** The group's default Blossom endpoints, for the spec's fallback. */
    val defaultBlossomEndpoints: List<String>,
    val keys: AttachmentKeys,
    val messageExpiresAt: Instant?,
)

/**
 * Fetches, checks, decrypts and stores an attachment, then serves it. docs/p2p-media-webtorrent.md,
 * D10 and Phase 6.
 *
 * Sources in D10's order: the torrent, from peers; then each Blossom URL; then the group's default
 * endpoints, these through the hardened client the app fetches remote media with. Whatever arrives must hash to the message's
 * `ciphertext_sha256` before it is decrypted, and decrypt to its `plaintext_sha256`. A receiver
 * that got the file serves it too: libtorrent already seeds a torrent it fetched, and a file that
 * came from Blossom is made into the same torrent (it is deterministic) and seeded when its
 * infohash is the one the message named.
 */
class AttachmentFetcher(
    private val seeder: TorrentSeeder,
    private val fetchTorrent: suspend (infoHashHex: String, directory: String, webSeeds: List<String>) -> Unit,
    private val httpGet: suspend (url: String) -> ByteArray?,
    private val readFile: suspend (path: String) -> ByteArray?,
    private val writeFile: suspend (path: String, bytes: ByteArray) -> Unit,
    private val directory: String,
    private val attachments: ChatAttachmentDao,
    private val torrentTimeout: Duration = TORRENT_TIMEOUT,
    private val now: () -> Instant = { kotlin.time.Clock.System.now() },
    /** Ends a torrent this fetch gave up on, with whatever of it arrived, so a retry starts clean. */
    private val stopTorrent: suspend (infoHashHex: String) -> Unit = {},
) {
    private val logger = Logger.withTag("AttachmentFetcher")

    suspend fun fetch(attachment: ChatAttachment, context: FetchContext): ChatAttachment.State {
        attachments.setState(attachment.messageEventId, attachment.position, ChatAttachment.State.FETCHING, null)

        val allowed = { kind: String -> context.allowedLocatorKinds == null || kind in context.allowedLocatorKinds }
        val blossomUrls = buildList {
            if (allowed(MediaLocators.BLOSSOM_V1)) {
                attachment.blossomUrl?.let(::add)
                context.defaultBlossomEndpoints.forEach { add(it.trimEnd('/') + "/" + attachment.ciphertextSha256) }
            }
        }.distinct()
        val torrentAllowed = attachment.infoHash != null && allowed(MediaLocators.WEBTORRENT_V1)

        var viaTorrent = false
        var ciphertext: ByteArray? = null
        if (torrentAllowed) {
            seeder.register(attachment.infoHash!!, attachment.chatRoomId, context.sender, context.members)
            // From peers only. The Blossom URLs are a peer's to name, and libtorrent would fetch a
            // web seed natively, past the checks every other fetch of one goes through; they are
            // tried below, through those checks, if the torrent does not come.
            val done = try {
                withTimeoutOrNull(torrentTimeout) { fetchTorrent(attachment.infoHash, directory, emptyList()) }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } catch (t: Throwable) {
                // An error, a torrent too large to take, or one stopped: the next source is tried.
                logger.w(throwable = t) { "fetchTorrent failed for infoHash=${attachment.infoHash.take(8)}" }
                null
            }
            if (done == null) {
                logger.w { "fetchTorrent returned null/timed out after $torrentTimeout for infoHash=${attachment.infoHash.take(8)}" }
            }
            if (done != null) {
                ciphertext = readFile("$directory/${attachment.ciphertextSha256}")?.takeIf { matches(attachment, it) }
                viaTorrent = ciphertext != null
                if (!viaTorrent) {
                    logger.w { "fetchTorrent completed for infoHash=${attachment.infoHash.take(8)} but ciphertext missing or hash mismatch at $directory/${attachment.ciphertextSha256}" }
                }
            }
            if (!viaTorrent) runCatching { stopTorrent(attachment.infoHash) }.onFailure { if (it is CancellationException) throw it }
        }
        if (ciphertext == null) {
            ciphertext = blossomUrls.firstNotNullOfOrNull { url ->
                try {
                    httpGet(url)?.takeIf { matches(attachment, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
        }
        if (ciphertext == null) {
            attachments.setState(attachment.messageEventId, attachment.position, ChatAttachment.State.UNAVAILABLE, null)
            return ChatAttachment.State.UNAVAILABLE
        }

        // From here a torrent may be seeding for this attachment; if anything fails before the row
        // says so, it is stopped, so nothing seeds what no row will ever end.
        var seeding = viaTorrent
        try {
            return finish(attachment, context, ciphertext, viaTorrent, torrentAllowed) { seeding = true }
        } catch (e: Throwable) {
            if (seeding) withContext(NonCancellable) { attachment.infoHash?.let { runCatching { seeder.unseed(it) } } }
            throw e
        }
    }

    private suspend fun finish(
        attachment: ChatAttachment,
        context: FetchContext,
        ciphertext: ByteArray,
        viaTorrent: Boolean,
        torrentAllowed: Boolean,
        startedSeeding: () -> Unit,
    ): ChatAttachment.State {
        val plaintext = decrypt(ciphertext, attachment, context.keys)
        if (plaintext == null) {
            attachments.setState(attachment.messageEventId, attachment.position, ChatAttachment.State.FAILED, null)
            if (viaTorrent) attachment.infoHash?.let { seeder.unseed(it) }
            return ChatAttachment.State.FAILED
        }

        val path = "$directory/files/${attachment.plaintextSha256}"
        writeFile(path, plaintext)

        // Serve it on. A torrent fetched is already being seeded; one that came from Blossom is
        // seeded when rebuilding it gives the infohash the message named, with no web seed: the
        // URLs are a peer's to name, and libtorrent would fetch them past the checks (D5).
        var seeding = viaTorrent
        if (!viaTorrent && torrentAllowed) {
            try {
                val rebuilt = Torrents.build(ciphertext, sha256(ciphertext))
                if (rebuilt.infoHashHex == attachment.infoHash) {
                    writeFile("$directory/${rebuilt.name}", ciphertext)
                    seeder.seed(rebuilt.bytes, directory, emptyList())
                    startedSeeding()
                    seeding = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Optional reseeding failed; keep the verified downloaded file available without seeding.
                seeding = false
            }
        }
        val recorded = attachments.markFetched(
            messageEventId = attachment.messageEventId,
            position = attachment.position,
            localPath = path,
            seedingEndsAt = if (seeding) {
                Instant.fromEpochSeconds(MediaLifetimes.seedingEndsAt(now().epochSeconds, context.messageExpiresAt?.epochSeconds))
            } else {
                null
            },
            state = ChatAttachment.State.AVAILABLE,
        )
        if (recorded == 0) {
            // Deleted, or expired and swept, while it was fetched. Nothing is put back: the torrent
            // stops, and its files, which no row names now, go to the orphan sweep once this
            // fetch lets go of them. Not deleted here, since another chat may have the same file.
            if (seeding) attachment.infoHash?.let { seeder.unseed(it) }
            return ChatAttachment.State.UNAVAILABLE
        }
        return ChatAttachment.State.AVAILABLE
    }

    private fun matches(attachment: ChatAttachment, bytes: ByteArray) = sha256(bytes).toHexKey() == attachment.ciphertextSha256

    private fun decrypt(ciphertext: ByteArray, attachment: ChatAttachment, keys: AttachmentKeys): ByteArray? {
        val plaintextSha256 = Torrents.hexToBytes(attachment.plaintextSha256) ?: return null
        val nonce = Torrents.hexToBytes(attachment.nonceHex) ?: return null
        return when (keys) {
            is AttachmentKeys.Group -> {
                keys.mediaSecrets.firstNotNullOfOrNull { secret ->
                    runCatching {
                        EncryptedMediaV2.decrypt(ciphertext, secret, nonce, plaintextSha256, attachment.mediaType, attachment.filename)
                    }.getOrNull()
                } ?: keys.fileKeys.firstNotNullOfOrNull { fileKey ->
                    runCatching {
                        EncryptedMediaV2.decryptWithFileKey(ciphertext, fileKey, nonce, plaintextSha256, attachment.mediaType, attachment.filename)
                    }.getOrNull()
                }
            }
            is AttachmentKeys.Nip17 -> runCatching {
                AttachmentCrypto.decryptForNip17(ciphertext, keys.key, keys.nonce, plaintextSha256)
            }.getOrNull()
        }
    }

    private companion object {
        /** How long peers get before the fetcher tries Blossom instead. */
        val TORRENT_TIMEOUT: Duration = 60.seconds
    }
}
