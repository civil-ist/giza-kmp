package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import io.ktor.client.HttpClient
import io.ktor.client.request.head
import io.ktor.client.request.header
import kotlinx.coroutines.CancellationException

/**
 * Whether a server a person typed can hold their files' copies. docs/p2p-media-webtorrent.md, D5
 * and D8.
 *
 * The address is made a base URL the way the group's media policy makes one, and has to be
 * `https`: the copy is ciphertext, but where it is fetched from is not. The server then has to
 * answer at all, and not refuse an upload: BUD-06's `HEAD /upload` asks without sending one. A
 * server that does not implement BUD-06 answers 404 or 405, which says nothing against it, and
 * one that wants the upload signed answers 401, which every upload is. Whether it honours range
 * requests, which a web seed needs, cannot be asked without a blob on it, and is open (Phase 0,
 * check 8).
 */
object BlossomServerCheck {
    sealed interface Result {
        /** Usable, as this base URL. */
        data class Usable(val baseUrl: String) : Result
        data object NeedsHttps : Result
        data object Unreachable : Result
        data object RefusesUploads : Result
    }

    /** [input] checked with [head], which answers a status code, or null when nothing answered. */
    suspend fun check(input: String, head: suspend (url: String, headers: Map<String, String>) -> Int?): Result {
        val typed = input.trim().let { if ("://" in it) it else "https://$it" }
        val baseUrl = runCatching { EncryptedMediaPolicyV2.normalizeBaseUrl(typed) }.getOrNull() ?: return Result.Unreachable
        if (!baseUrl.startsWith("https://")) return Result.NeedsHttps
        val status = try {
            head(baseUrl.trimEnd('/') + "/upload", PREFLIGHT_HEADERS)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return Result.Unreachable
        return when (status) {
            in 200..299, 401, 404, 405 -> Result.Usable(baseUrl)
            403, 411, 413, 415 -> Result.RefusesUploads
            else -> if (status >= 500) Result.Unreachable else Result.Usable(baseUrl)
        }
    }

    suspend fun check(input: String, http: HttpClient): Result = check(input) { url, headers ->
        http.head(url) { headers.forEach { (name, value) -> header(name, value) } }.status.value
    }

    /** BUD-06's question, for a small blob of ciphertext: the hash is of empty bytes, as any would do. */
    private val PREFLIGHT_HEADERS = mapOf(
        "X-SHA-256" to "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        "X-Content-Length" to "1024",
        "X-Content-Type" to "application/octet-stream",
    )
}
