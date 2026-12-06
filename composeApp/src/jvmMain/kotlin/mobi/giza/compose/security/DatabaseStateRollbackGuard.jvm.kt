package mobi.giza.compose.security

import com.vitorpamplona.crypto.random.RandomInstance
import mobi.giza.compose.extensions.toHex
import okio.Path

private const val JVM_STATE_EPOCH_FILE_NAME = "aux-db-state-epoch.anchor"
private const val JVM_STATE_EPOCH_TEMP_PREFIX = "aux-db-state-epoch.anchor.tmp"
private const val JVM_STATE_EPOCH_AAD = "giza-db-state-epoch-anchor-v1"
private val JVM_STATE_EPOCH_ANCHOR_ID_REGEX = Regex("^[0-9a-f]{32}$")

/**
 * Desktop (JVM) monotonic state epoch store backed by an AEAD-authenticated sidecar file
 * (`aux-db-state-epoch.anchor`) sealed under `JvmKeyStore` and serialized under
 * [withDatabaseKeyDirectoryLock].
 *
 * Detects `aux.db`-only snapshot rollbacks and missing-anchor tampering for advanced DBs
 * (`dbEpoch > 1`). Full-directory rollback/deletion on Desktop remains explicitly outside
 * `JvmKeyStore`'s file-backed trust boundary until an OS keychain replaces `JvmKeyStore`.
 */
internal actual fun loadPlatformStateEpoch(
    anchorId: String,
    dir: Path,
    keyName: String,
): PlatformStateEpochSnapshot? {
    require(JVM_STATE_EPOCH_ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid state epoch anchor id format" }
    return try {
        withDatabaseKeyDirectoryLock(dir) {
            readJvmStateEpochMapOrEmpty(dir, keyName)[anchorId]
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to load JVM monotonic state epoch anchor", err)
    }
}

internal actual fun initPlatformStateEpoch(
    anchorId: String,
    initialEpoch: Long,
    dir: Path,
    keyName: String,
) {
    require(JVM_STATE_EPOCH_ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid state epoch anchor id format" }
    try {
        withDatabaseKeyDirectoryLock(dir) {
            val map = readJvmStateEpochMapOrEmpty(dir, keyName).toMutableMap()
            val existing = map[anchorId]
            if (existing != null) {
                val highest = existing.pendingEpoch ?: existing.committedEpoch
                if (highest > initialEpoch) {
                    throw DatabaseStateRollbackException(
                        "Refusing to initialize JVM state epoch $initialEpoch below existing $highest",
                    )
                }
                return@withDatabaseKeyDirectoryLock
            }
            map[anchorId] = PlatformStateEpochSnapshot(committedEpoch = initialEpoch, pendingEpoch = null)
            writeJvmStateEpochMap(dir, keyName, map)
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to initialize JVM monotonic state epoch anchor", err)
    }
}

internal actual fun beginPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    nextEpoch: Long,
    dir: Path,
    keyName: String,
) {
    require(JVM_STATE_EPOCH_ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid state epoch anchor id format" }
    require(nextEpoch == committedEpoch + 1L) {
        "Non-monotonic state epoch advance: committed=$committedEpoch, next=$nextEpoch"
    }
    try {
        withDatabaseKeyDirectoryLock(dir) {
            val map = readJvmStateEpochMapOrEmpty(dir, keyName).toMutableMap()
            val existing = map[anchorId]
            if (existing != null) {
                if (existing.committedEpoch == committedEpoch && existing.pendingEpoch == nextEpoch) {
                    return@withDatabaseKeyDirectoryLock
                }
                if (existing.committedEpoch != committedEpoch || existing.pendingEpoch != null) {
                    throw DatabaseStateRollbackException(
                        "JVM state epoch (committed=${existing.committedEpoch}, pending=${existing.pendingEpoch}) " +
                            "cannot stage non-contiguous advance [$committedEpoch, $nextEpoch]",
                    )
                }
            }
            map[anchorId] = PlatformStateEpochSnapshot(committedEpoch = committedEpoch, pendingEpoch = nextEpoch)
            writeJvmStateEpochMap(dir, keyName, map)
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to begin JVM monotonic state epoch advance", err)
    }
}

internal actual fun commitPlatformStateEpochAdvance(
    anchorId: String,
    committedEpoch: Long,
    dir: Path,
    keyName: String,
) {
    require(JVM_STATE_EPOCH_ANCHOR_ID_REGEX.matches(anchorId)) { "Invalid state epoch anchor id format" }
    try {
        withDatabaseKeyDirectoryLock(dir) {
            val map = readJvmStateEpochMapOrEmpty(dir, keyName).toMutableMap()
            val existing = map[anchorId]
            if (existing != null) {
                val highest = existing.pendingEpoch ?: existing.committedEpoch
                if (highest > committedEpoch) {
                    throw DatabaseStateRollbackException(
                        "JVM state epoch ($highest) is ahead of commit target ($committedEpoch)",
                    )
                }
            }
            map[anchorId] = PlatformStateEpochSnapshot(committedEpoch = committedEpoch, pendingEpoch = null)
            writeJvmStateEpochMap(dir, keyName, map)
        }
    } catch (err: DatabaseSecretKeyException) {
        throw err
    } catch (err: Exception) {
        throw DatabaseSecretKeyException("Failed to commit JVM monotonic state epoch advance", err)
    }
}

private fun readJvmStateEpochMapOrEmpty(
    dir: Path,
    keyName: String,
): Map<String, PlatformStateEpochSnapshot> {
    verifyPlatformKeyStoreBeforeRead(dir)
    val file = dir.resolve(JVM_STATE_EPOCH_FILE_NAME)
    val sealed = readDatabaseKeyFileNoFollow(file) ?: return emptyMap()
    if (sealed.isEmpty()) {
        throw DatabaseStateRollbackException("JVM state epoch anchor file is empty")
    }
    val plain = try {
        openDatabaseDekAead(keyName, dir, JVM_STATE_EPOCH_AAD.encodeToByteArray(), sealed)
    } catch (err: Exception) {
        throw DatabaseStateRollbackException("JVM state epoch anchor authentication failed", err)
    }
    val text = plain.decodeToString()
    val result = linkedMapOf<String, PlatformStateEpochSnapshot>()
    val lines = text.lineSequence().filter { it.isNotEmpty() }.toList()
    if (lines.isEmpty()) {
        throw DatabaseStateRollbackException("JVM state epoch anchor payload is empty")
    }
    for (line in lines) {
        val kv = line.split('=')
        if (kv.size != 2 || !JVM_STATE_EPOCH_ANCHOR_ID_REGEX.matches(kv[0])) {
            throw DatabaseStateRollbackException("JVM state epoch anchor entry is corrupt")
        }
        val parts = kv[1].split(':')
        if (parts.size != 2) {
            throw DatabaseStateRollbackException("JVM state epoch anchor value is corrupt")
        }
        val committed = parts[0].toLongOrNull()
            ?: throw DatabaseStateRollbackException("JVM state epoch committed value is corrupt")
        val pending = if (parts[1].isEmpty()) {
            null
        } else {
            parts[1].toLongOrNull()
                ?: throw DatabaseStateRollbackException("JVM state epoch pending value is corrupt")
        }
        result[kv[0]] = try {
            PlatformStateEpochSnapshot(committedEpoch = committed, pendingEpoch = pending)
        } catch (err: IllegalArgumentException) {
            throw DatabaseStateRollbackException("JVM state epoch range is invalid", err)
        }
    }
    return result
}

private fun writeJvmStateEpochMap(
    dir: Path,
    keyName: String,
    map: Map<String, PlatformStateEpochSnapshot>,
) {
    ensurePlatformKeyStorePersisted(keyName, dir)
    hardenDatabaseKeyDirectory(dir)
    val payload = map.entries
        .sortedBy { it.key }
        .joinToString("\n") { (id, snap) -> "$id=${snap.committedEpoch}:${snap.pendingEpoch ?: ""}" }
        .encodeToByteArray()
    val sealed = sealDatabaseDekAead(keyName, dir, JVM_STATE_EPOCH_AAD.encodeToByteArray(), payload)
    val pid = runCatching { ProcessHandle.current().pid() }.getOrDefault(0L)
    val tmpName = "$JVM_STATE_EPOCH_TEMP_PREFIX.$pid.${RandomInstance.bytes(8).toHex()}"
    val target = dir.resolve(JVM_STATE_EPOCH_FILE_NAME)
    verifyDatabaseKeyFileBeforeRead(target)
    writeDatabaseKeyFileDurably(
        dir = dir,
        fileName = JVM_STATE_EPOCH_FILE_NAME,
        temporaryFileName = tmpName,
        bytes = sealed,
    )
    hardenDatabaseKeyFile(target)
    val readBack = readDatabaseKeyFileNoFollow(target)
        ?: throw DatabaseSecretKeyException("JVM state epoch anchor missing after durable write")
    if (!readBack.contentEquals(sealed)) {
        throw DatabaseSecretKeyException("JVM state epoch anchor write verification failed")
    }
}
