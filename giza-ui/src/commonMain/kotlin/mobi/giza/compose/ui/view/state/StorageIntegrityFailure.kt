package mobi.giza.compose.ui.view.state

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import mobi.giza.compose.security.DatabaseSecretDecryptionException
import mobi.giza.compose.security.DatabaseSecretKeyException
import mobi.giza.compose.security.DatabaseStateRollbackException

/**
 * Fail-closed classification of local storage / cryptographic integrity failures surfaced during
 * database open or startup profile loading.
 */
@Serializable
enum class StorageIntegrityFailureKind {
    STATE_ROLLBACK,
    KEY_UNAVAILABLE,
    DECRYPTION_FAILED,
}

@Serializable
data class StorageIntegrityFailure(
    val kind: StorageIntegrityFailureKind,
    val detail: String? = null,
)

private const val MAX_CAUSE_CHAIN_HOPS = 16
private const val MAX_DETAIL_CHARS = 240

/**
 * Walks [throwable] and its cause chain (bounded and cycle-safe) for a fail-closed storage
 * integrity exception. Returns `null` for cancellation and unrelated errors so callers can
 * rethrow them normally.
 */
fun classifyStorageIntegrityFailure(throwable: Throwable): StorageIntegrityFailure? {
    if (throwable is CancellationException) return null
    val visited = HashSet<Throwable>()
    var current: Throwable? = throwable
    var hops = 0
    while (current != null && hops < MAX_CAUSE_CHAIN_HOPS && visited.add(current)) {
        val kind = when (current) {
            is DatabaseStateRollbackException -> StorageIntegrityFailureKind.STATE_ROLLBACK
            is DatabaseSecretKeyException -> StorageIntegrityFailureKind.KEY_UNAVAILABLE
            is DatabaseSecretDecryptionException -> StorageIntegrityFailureKind.DECRYPTION_FAILED
            else -> null
        }
        if (kind != null) {
            val detail = current.message
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(MAX_DETAIL_CHARS)
            return StorageIntegrityFailure(kind = kind, detail = detail)
        }
        current = current.cause
        hops++
    }
    return null
}
