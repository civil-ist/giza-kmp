package mobi.giza.compose.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import okio.Path

private const val ANDROID_KEY_STORE_NAME = "AndroidKeyStore"
private const val ANDROID_STATE_EPOCH_ALIAS_PREFIX = "giza_db_epoch_"
private val ANDROID_ANCHOR_ID_REGEX = Regex("^[0-9a-f]{32}$")

/**
 * Abstraction over AndroidKeyStore alias enumeration/creation/deletion so Android unit tests on
 * JVM (where the `AndroidKeyStore` provider is absent) can exhaustively verify the exact key-alias
 * ratcheting state machine.
 */
internal interface AndroidStateEpochAliasBackend {
    fun listAliasesWithPrefix(prefix: String): Set<String>
    fun ensureAliasExists(alias: String)
    fun deleteAlias(alias: String)
}

private object AndroidKeyStoreStateEpochBackend : AndroidStateEpochAliasBackend {
    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEY_STORE_NAME).apply { load(null) }

    override fun listAliasesWithPrefix(prefix: String): Set<String> {
        val ks = loadKeyStore()
        val matching = mutableSetOf<String>()
        val aliases = ks.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (alias.startsWith(prefix)) {
                matching += alias
            }
        }
        return matching
    }

    override fun ensureAliasExists(alias: String) {
        val ks = loadKeyStore()
        if (ks.containsAlias(alias)) return
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE_NAME)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        keyGenerator.generateKey()
    }

    override fun deleteAlias(alias: String) {
        val ks = loadKeyStore()
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }
    }
}

@Volatile
internal var androidStateEpochBackendOverride: AndroidStateEpochAliasBackend? = null

private fun activeAndroidStateEpochBackend(): AndroidStateEpochAliasBackend =
    androidStateEpochBackendOverride ?: AndroidKeyStoreStateEpochBackend

private fun epochPrefixFor(anchorId: String): String {
    require(ANDROID_ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid state epoch anchor id format" }
    return "${ANDROID_STATE_EPOCH_ALIAS_PREFIX}${anchorId}_"
}

private fun aliasForEpoch(anchorId: String, epoch: Long): String {
    require(epoch >= PlatformStateEpochSnapshot.INITIAL_EPOCH) { "Invalid state epoch: $epoch" }
    return "${epochPrefixFor(anchorId)}$epoch"
}

private fun parseEpochs(prefix: String, aliases: Set<String>): List<Long> {
    val epochs = mutableListOf<Long>()
    for (alias in aliases) {
        val suffix = alias.removePrefix(prefix)
        val parsed = suffix.toLongOrNull()
            ?: throw DatabaseStateRollbackException("Corrupt AndroidKeyStore state epoch alias suffix: $suffix")
        if (parsed < PlatformStateEpochSnapshot.INITIAL_EPOCH) {
            throw DatabaseStateRollbackException("Out-of-range AndroidKeyStore state epoch: $parsed")
        }
        epochs += parsed
    }
    epochs.sort()
    return epochs
}

internal actual fun loadPlatformStateEpoch(
    anchorId: String,
    dir: Path,
    keyName: String,
): PlatformStateEpochSnapshot? = try {
    val backend = activeAndroidStateEpochBackend()
    val prefix = epochPrefixFor(anchorId)
    val epochs = parseEpochs(prefix, backend.listAliasesWithPrefix(prefix))
    when {
        epochs.isEmpty() -> null
        epochs.size == 1 -> PlatformStateEpochSnapshot(committedEpoch = epochs[0], pendingEpoch = null)
        else -> {
            val max = epochs.last()
            val prev = epochs[epochs.size - 2]
            if (prev == max - 1L) {
                PlatformStateEpochSnapshot(committedEpoch = prev, pendingEpoch = max)
            } else {
                // max - 1 was already retired, so max is committed; any older stragglers are < max - 1.
                PlatformStateEpochSnapshot(committedEpoch = max, pendingEpoch = null)
            }
        }
    }
} catch (err: DatabaseStateRollbackException) {
    throw err
} catch (err: Exception) {
    throw DatabaseSecretKeyException("Failed to load AndroidKeyStore monotonic state epoch", err)
}

internal actual fun initPlatformStateEpoch(
    anchorId: String,
    initialEpoch: Long,
    dir: Path,
    keyName: String,
) {
    try {
        val backend = activeAndroidStateEpochBackend()
        val prefix = epochPrefixFor(anchorId)
        val existing = parseEpochs(prefix, backend.listAliasesWithPrefix(prefix))
        if (existing.isNotEmpty() && existing.last() > initialEpoch) {
            throw DatabaseStateRollbackException(
                "Refusing to initialize AndroidKeyStore state epoch $initialEpoch below existing ${existing.last()}",
            )
        }
        backend.ensureAliasExists(aliasForEpoch(anchorId, initialEpoch))
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to initialize AndroidKeyStore monotonic state epoch", err)
    }
}

internal actual fun beginPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    nextEpoch: Long,
    dir: Path,
    keyName: String,
) {
    require(nextEpoch == committedEpoch + 1L) {
        "Non-monotonic state epoch advance: committed=$committedEpoch, next=$nextEpoch"
    }
    try {
        val backend = activeAndroidStateEpochBackend()
        val prefix = epochPrefixFor(anchorId)
        val existing = parseEpochs(prefix, backend.listAliasesWithPrefix(prefix))
        if (existing.isNotEmpty()) {
            val max = existing.last()
            if (max > nextEpoch || (max == nextEpoch && committedEpoch !in existing)) {
                throw DatabaseStateRollbackException(
                    "AndroidKeyStore state epoch ($existing) is already at or ahead of requested advance [$committedEpoch, $nextEpoch]",
                )
            }
        }
        // Keep committedEpoch alias alive while staging nextEpoch so a pre-SQLite-commit crash
        // retains [committedEpoch, nextEpoch].
        backend.ensureAliasExists(aliasForEpoch(anchorId, committedEpoch))
        backend.ensureAliasExists(aliasForEpoch(anchorId, nextEpoch))
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to begin AndroidKeyStore monotonic state epoch advance", err)
    }
}

internal actual fun commitPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    dir: Path,
    keyName: String,
) {
    try {
        val backend = activeAndroidStateEpochBackend()
        val prefix = epochPrefixFor(anchorId)
        val existing = parseEpochs(prefix, backend.listAliasesWithPrefix(prefix))
        if (existing.isNotEmpty() && existing.last() > committedEpoch) {
            throw DatabaseStateRollbackException(
                "AndroidKeyStore state epoch (${existing.last()}) is ahead of commit target ($committedEpoch)",
            )
        }
        backend.ensureAliasExists(aliasForEpoch(anchorId, committedEpoch))
        // Delete every superseded alias < committedEpoch so rolling back even 1 step fails closed.
        for (epoch in existing) {
            if (epoch < committedEpoch) {
                backend.deleteAlias(aliasForEpoch(anchorId, epoch))
            }
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to commit AndroidKeyStore monotonic state epoch advance", err)
    }
}
