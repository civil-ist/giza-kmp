package mobi.giza.compose.nostr.media

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nipB7Blossom.BlossomAuthorizationEvent
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobi.giza.compose.database.dao.MediaCleanupDao
import mobi.giza.compose.database.model.MediaCleanup

/**
 * Uploads an attachment's ciphertext to a Blossom server, and deletes it again when its message
 * expires. docs/p2p-media-webtorrent.md, D5, D8 and D9.
 *
 * Every upload is authorized by a key made for that one file (BUD-02, kind 24242), as White Noise
 * does, so the server cannot tie the blob to the sender's npub. The key is returned so the copy
 * can be deleted later, and it authorizes nothing else. The body is sent as
 * `application/octet-stream`: it is ciphertext, and its real media type is the server's business
 * no more than its contents are.
 */
class BlossomUploader(
    private val http: HttpClient,
    /** For tests against a local server only; a real server is always `https`. */
    private val allowLoopbackCleartext: Boolean = false,
) {
    /**
     * A copy on a server: [url] goes in the `blossom-v1` locator, and [server] and [uploadKeyHex]
     * into [mobi.giza.compose.database.model.ChatAttachment], to delete it from where it was put.
     * The descriptor's [url] may name another host, a CDN in front of the server, and is not
     * where a delete goes.
     */
    data class Uploaded(val url: String, val uploadKeyHex: String, val server: String)

    class UploadFailed(message: String) : Exception(message)

    /**
     * Puts [ciphertext] on [server], authorized by [uploadKeyHex]: a key made for this one file,
     * which the caller makes first ([newUploadKey]) to keep where a failure cannot lose it.
     */
    suspend fun upload(
        server: String,
        ciphertext: ByteArray,
        ciphertextSha256: ByteArray,
        uploadKeyHex: String = newUploadKey(),
    ): Uploaded {
        val root = serverRoot(server)
        val hash = ciphertextSha256.toHexKey()
        val key = KeyPair(privKey = requireNotNull(Torrents.hexToBytes(uploadKeyHex)) { "not a key" })
        val auth = BlossomAuthorizationEvent.createUploadAuth(
            hash = hash,
            size = ciphertext.size.toLong(),
            alt = "Upload an encrypted attachment",
            signer = NostrSignerInternal(key),
            servers = listOf(root),
            expiration = nowSeconds() + AUTH_LIFETIME_SECONDS,
        )
        val response = http.put("$root/upload") {
            transferTimeout()
            header(HttpHeaders.Authorization, auth.toAuthorizationHeader())
            contentType(ContentType.Application.OctetStream)
            setBody(ciphertext)
        }
        if (!response.status.isSuccess()) throw UploadFailed("$root refused the upload: ${response.status}")

        val descriptor = runCatching { json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
            ?: throw UploadFailed("$root answered without a blob descriptor")
        val returnedHash = descriptor["sha256"]?.jsonPrimitive?.contentOrNull
        if (returnedHash?.lowercase() != hash) throw UploadFailed("$root stored a different blob: $returnedHash")
        val url = descriptor["url"]?.jsonPrimitive?.contentOrNull ?: "$root/$hash"
        requireAllowed(url)
        return Uploaded(url, uploadKeyHex, root)
    }

    /** A fresh key for one upload, hex. */
    fun newUploadKey(): String = KeyPair().privKey!!.toHexKey()

    /** The root a copy on [server] lives under, as an upload records it. */
    fun rootOf(server: String): String = serverRoot(server)

    /** Deletes the copy at [server] (BUD-02 `DELETE /<sha256>`), with the key that uploaded it. Whether the server agreed. */
    suspend fun delete(server: String, ciphertextSha256Hex: String, uploadKeyHex: String): Boolean {
        val root = serverRoot(server)
        val signer = NostrSignerInternal(KeyPair(privKey = Torrents.hexToBytes(uploadKeyHex) ?: return false))
        val auth = BlossomAuthorizationEvent.createDeleteAuth(
            hash = ciphertextSha256Hex,
            alt = "Delete an expired attachment",
            signer = signer,
            servers = listOf(root),
        )
        return runCatching {
            val status = http.delete("$root/$ciphertextSha256Hex") { header(HttpHeaders.Authorization, auth.toAuthorizationHeader()) }.status
            // Not there is what a delete is for: a copy an upload never finished, or one gone already.
            status.isSuccess() || status == HttpStatusCode.NotFound
        }.getOrDefault(false)
    }

    /** A file of up to the auto-fetch limit takes longer than a page: the request may run this long. */
    private fun HttpRequestBuilder.transferTimeout() {
        if (http.pluginOrNull(HttpTimeout) != null) timeout { requestTimeoutMillis = TRANSFER_TIMEOUT_MILLIS }
    }

    private fun serverRoot(server: String): String {
        requireAllowed(server)
        return server.trimEnd('/')
    }

    private fun requireAllowed(url: String) {
        val https = url.startsWith("https://")
        val loopback = allowLoopbackCleartext && (url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost"))
        if (!https && !loopback) throw UploadFailed("not an https URL: $url")
    }

    private fun nowSeconds() = kotlin.time.Clock.System.now().epochSeconds

    private companion object {
        /** Some servers refuse a token that lives longer than a minute (quartz notes Buzz's strict mode). */
        const val AUTH_LIFETIME_SECONDS = 60L

        /** A whole transfer of a file Giza sends or fetches, at most 25 MB. */
        const val TRANSFER_TIMEOUT_MILLIS = 120_000L
        val json = Json { ignoreUnknownKeys = true }
    }
}

/**
 * Blossom copies, put up so that a failure cannot lose the key that deletes them.
 * docs/p2p-media-webtorrent.md, D9.
 *
 * [upload] records the copy in [MediaCleanup] before the PUT goes, so a send or a re-key that
 * fails or is killed between the upload and the attachment row that names the copy leaves the
 * key behind; the sweeper deletes a copy no live row names. [kept] lets the record go once that
 * row is committed, and [discard] deletes a copy that was put up for nothing.
 */
class BlossomCopies(
    private val uploader: BlossomUploader,
    private val cleanups: MediaCleanupDao,
    private val now: () -> Instant = { Clock.System.now() },
) {
    /** The copy on [server], or null when the upload failed. Throws only on cancellation. */
    suspend fun upload(server: String, ciphertext: ByteArray, ciphertextSha256: ByteArray): BlossomUploader.Uploaded? {
        val key = uploader.newUploadKey()
        val root = runCatching { uploader.rootOf(server) }.getOrNull() ?: return null
        val at = now()
        cleanups.upsert(
            MediaCleanup(
                server = root,
                ciphertextSha256 = ciphertextSha256.toHexKey(),
                uploadKeyHex = key,
                createdAt = at,
                // Not before a send could have finished: until then, the sender decides.
                nextAttemptAt = Instant.fromEpochSeconds(at.epochSeconds + AttachmentSweeper.ORPHAN_AGE_SECONDS),
            ),
        )
        return try {
            uploader.upload(root, ciphertext, ciphertextSha256, key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // The record stays: a PUT that timed out may still have stored the blob.
            null
        }
    }

    /** [copy] is named by a committed row now, whose removal deletes it: the record goes. */
    suspend fun kept(copy: BlossomUploader.Uploaded, ciphertextSha256Hex: String) {
        cleanups.delete(copy.server, ciphertextSha256Hex)
    }

    /** The copy of [ciphertextSha256Hex] on [server] is named by a committed row now: the record goes. */
    suspend fun keptAt(server: String, ciphertextSha256Hex: String) {
        runCatching { cleanups.delete(server, ciphertextSha256Hex) }.onFailure { if (it is CancellationException) throw it }
    }

    /** Deletes [copy], put up for a message that never went; left for the sweeper if the server says no. */
    suspend fun discard(copy: BlossomUploader.Uploaded, ciphertextSha256Hex: String) {
        if (uploader.delete(copy.server, ciphertextSha256Hex, copy.uploadKeyHex)) cleanups.delete(copy.server, ciphertextSha256Hex)
    }
}
