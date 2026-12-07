package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BridgeStoredMessage(
    @SerialName("room_id") val roomId: String,
    @SerialName("routing_id") val routingId: String,
    @SerialName("is_dm") val isDm: Boolean,
    @SerialName("event_id") val eventId: String,
    @SerialName("sender_pubkey") val senderPubkey: String,
    @SerialName("created_at") val createdAt: Long,
    val text: String,
    @SerialName("thread_root_event_id") val threadRootEventId: String? = null,
    @SerialName("reply_to_event_id") val replyToEventId: String? = null,
    @SerialName("notice_kind") val noticeKind: String? = null,
    @SerialName("is_mentioned") val isMentioned: Boolean = false,
    @SerialName("expires_at") val expiresAt: Long? = null,
) {
    override fun toString(): String =
        "BridgeStoredMessage(roomId=${roomId.take(8)}…, eventId=${eventId.take(8)}…, " +
            "sender=${senderPubkey.take(8)}…, createdAt=$createdAt, expiresAt=$expiresAt, " +
            "noticeKind=$noticeKind, text=<redacted len=${text.length}>)"
}

@Serializable
data class BridgeRoomMemberInfo(
    val pubkey: String,
    val name: String? = null,
)

@Serializable
data class BridgeRoomDirectoryEntry(
    @SerialName("room_id") val roomId: String,
    @SerialName("routing_id") val routingId: String,
    val name: String? = null,
    val description: String? = null,
    @SerialName("is_dm") val isDm: Boolean,
    val epoch: Long,
    val governed: Boolean,
    val relays: List<String> = emptyList(),
    @SerialName("member_count") val memberCount: Int,
    val members: List<BridgeRoomMemberInfo> = emptyList(),
)

data class BridgeMessageHistoryQueryResult(
    val messages: List<BridgeStoredMessage>,
    val truncated: Boolean,
)

@Serializable
private data class HistoryStoreMeta(
    val version: Int = 2,
    @SerialName("owner_pubkey") val ownerPubkey: String? = null,
)

@Serializable
private data class LegacyPersistedMessageHistory(
    val version: Int = 1,
    val rooms: Map<String, List<BridgeStoredMessage>> = emptyMap(),
)

/**
 * Mode-0600, owner-bound, per-room sharded `.jsonl` ring buffer of decrypted chat messages for a
 * single bridge profile (`message-history/<roomId>.jsonl` + `message-history/meta.json`).
 *
 * Security & performance properties:
 * - **O(1) steady-state writes (M7):** Normal in-order appends write a single bounded JSONL line
 *   to that room's shard without rewriting unrelated rooms or whole-store JSON snapshots; periodic
 *   compaction atomically rewrites only the single room shard when its on-disk line count reaches
 *   `2 × maxMessagesPerRoom` or when expired messages are purged.
 * - **Owner binding & self-quarantine (M6):** `meta.json` binds `owner_pubkey`. When opened with
 *   a non-null [ownerPubkey], any mismatched or ownerless non-empty history (including legacy
 *   ownerless `message-history.json`) is quarantined crash-safely before loading.
 * - **Disappearing message expiry (M5):** Messages with `expiresAt <= now` are rejected on write,
 *   never returned by [query], and actively purged from disk on load, record, and query.
 *
 * Kept strictly separate from `bridge-state.json` (MLS keys/ratchets) and
 * `inbound-delivery-state.json` (subscriber delivery outbox / command approvals).
 *
 * Thread-safe (`synchronized(lock)`), with an internal daemon timer guaranteeing bounded-time disk
 * scrubbing of expired disappearing messages even when the profile goes idle after a message batch.
 */
class BridgeMessageHistoryStore(
    private val stateDir: Path,
    private val maxRooms: Int = MAX_ROOMS,
    private val maxMessagesPerRoom: Int = MAX_MESSAGES_PER_ROOM,
    private val maxStoredTextChars: Int = MAX_STORED_TEXT_CHARS,
    ownerPubkey: HexKey? = null,
    private val nowSeconds: () -> Long = { TimeUtils.now() },
    private val expiryCompactionCooldownSeconds: Long = DEFAULT_EXPIRY_COMPACTION_COOLDOWN_SECONDS,
) : Closeable {
    private val lock = Any()
    private val normalizedOwnerPubkey: String? = ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    private val logger = Logger.withTag("BridgeMessageHistoryStore")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }
    internal val historyDir: Path = stateDir.resolve(HISTORY_DIR_NAME)
    private val metaFile: Path = historyDir.resolve(META_FILE_NAME)
    private val legacyHistoryFile: Path = stateDir.resolve(LEGACY_HISTORY_FILE_NAME)

    private val rooms: LinkedHashMap<String, MutableList<BridgeStoredMessage>> = LinkedHashMap()
    private val onDiskLineCounts: HashMap<String, Int> = HashMap()
    private val lastExpiryCompactionEpochSec: HashMap<String, Long> = HashMap()
    private val uncompactedExpiredRooms: HashSet<String> = HashSet()
    private var historyDirParentFsyncPending: Boolean = false
    private var historyDirStartupFsyncPending: Boolean = false
    private var metaDirFsyncPending: Boolean = false
    private val pendingDirFsyncShards: HashSet<String> = HashSet()
    private val startupUnverifiedShardRooms: HashSet<String> = HashSet()
    private val pendingSyncedAppendedEventsByRoom: HashMap<String, HashSet<String>> = HashMap()
    private val pendingDirFsyncDeletes: HashSet<Path> = HashSet()
    private val pendingOrphanTempDeletes: HashSet<Path> = HashSet()
    private var orphanTempScanPending: Boolean = false
    private var meta: HistoryStoreMeta = HistoryStoreMeta(version = 2, ownerPubkey = normalizedOwnerPubkey)
    private var closed: Boolean = false
    private var scheduledCompactionFuture: ScheduledFuture<*>? = null
    private var scheduledTargetEpochSec: Long? = null
    private var consecutiveTimerFailures: Int = 0
    private val compactionScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "giza-bridge-history-expiry-compactor").apply {
                isDaemon = true
            }
        }

    internal var quarantinedIdentityDir: Path? = null
        private set
    internal var onBeforePersist: (() -> Unit)? = null
    internal var onAppendSyncedForTest: ((shard: Path, dirFsynced: Boolean) -> Unit)? = null
    internal var onShardForcedForTest: ((shard: Path) -> Unit)? = null
    @Volatile
    internal var lastWriteBytesForTest: Int = 0
        private set
    @Volatile
    internal var compactionCountForTest: Int = 0
        private set

    init {
        require(maxRooms >= 1) { "maxRooms must be positive" }
        require(maxMessagesPerRoom >= 1) { "maxMessagesPerRoom must be positive" }
        require(maxStoredTextChars >= 16) { "maxStoredTextChars must be at least 16" }
        require(expiryCompactionCooldownSeconds >= 0L) { "expiryCompactionCooldownSeconds must be non-negative" }

        synchronized(lock) {
            val resumed = BridgeDurableFiles.resumeQuarantineIfPresent(stateDir)
            if (resumed != null) {
                quarantinedIdentityDir = resumed
            }
            val startupRetryNeeded = initializeAndLoad()
            scheduleNextExpiryFlushLocked(nowSeconds(), retryAfterFailure = startupRetryNeeded)
        }
    }

    fun ownerPubkey(): String? = synchronized(lock) { meta.ownerPubkey }

    internal fun shardFileForRoom(roomId: HexKey): Path {
        val roomKey = sanitizeRoomKey(roomId)
            ?: throw IllegalArgumentException("Invalid room ID for history shard")
        val resolved = historyDir.resolve("$roomKey.jsonl").normalize()
        require(resolved.parent == historyDir.normalize()) { "History shard escapes directory" }
        return resolved
    }

    private fun initializeAndLoad(): Boolean {
        val hasLegacyFile = Files.exists(legacyHistoryFile, LinkOption.NOFOLLOW_LINKS)
        val hasHistoryDir = Files.exists(historyDir, LinkOption.NOFOLLOW_LINKS)

        if (hasLegacyFile && Files.isSymbolicLink(legacyHistoryFile)) {
            throw IllegalStateException("Legacy message history path is a symbolic link: $legacyHistoryFile")
        }
        if (hasHistoryDir && Files.isSymbolicLink(historyDir)) {
            throw IllegalStateException("Message history directory is a symbolic link: $historyDir")
        }
        if (hasHistoryDir && !Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) {
            throw IllegalStateException("Message history path is not a directory: $historyDir")
        }

        if (normalizedOwnerPubkey != null) {
            val quarantineTag = evaluateIdentityQuarantineTag(
                expectedOwner = normalizedOwnerPubkey,
                hasLegacyFile = hasLegacyFile,
                hasHistoryDir = hasHistoryDir,
            )
            if (quarantineTag != null) {
                logger.w(
                    "Quarantining mismatched or unproven message history in $stateDir " +
                        "(reason=$quarantineTag, current=${normalizedOwnerPubkey.take(8)}…)",
                )
                quarantinedIdentityDir = BridgeDurableFiles.quarantineFilesCrashSafe(
                    stateDir = stateDir,
                    targetOwnerPubkey = normalizedOwnerPubkey,
                    previousOwnerTag = quarantineTag,
                    files = listOf(legacyHistoryFile, historyDir),
                ) ?: quarantinedIdentityDir
                rooms.clear()
                onDiskLineCounts.clear()
                meta = HistoryStoreMeta(version = 2, ownerPubkey = normalizedOwnerPubkey)
                persistMeta()
                return false
            }
        }

        if (hasHistoryDir) {
            historyDirParentFsyncPending = true
            historyDirStartupFsyncPending = true
            val retryNeeded = loadShardedDirectory()
            if (normalizedOwnerPubkey != null && meta.ownerPubkey == null) {
                meta = meta.copy(ownerPubkey = normalizedOwnerPubkey)
                persistMeta()
            }
            var startupBarrierFailed = false
            runCatching { flushPendingDirBarriersLocked() }
                .onFailure { err ->
                    startupBarrierFailed = true
                    logger.w(
                        "Startup directory fsync barrier failed; retaining barrier for retry " +
                            "(${err::class.simpleName ?: "Exception"})",
                    )
                }
            return retryNeeded || startupBarrierFailed
        } else if (hasLegacyFile && normalizedOwnerPubkey == null) {
            // Legacy unowned mode (unit tests without ownerPubkey): migrate legacy JSON into shards
            // or recover cleanly to empty on corruption.
            loadLegacyFileUnowned()
        }
        return false
    }

    private fun evaluateIdentityQuarantineTag(
        expectedOwner: String,
        hasLegacyFile: Boolean,
        hasHistoryDir: Boolean,
    ): String? {
        if (hasLegacyFile) {
            if (!Files.isRegularFile(legacyHistoryFile, LinkOption.NOFOLLOW_LINKS)) {
                return "invalid-legacy-history"
            }
            val legacyNonEmpty = runCatching {
                val raw = Files.readString(legacyHistoryFile, StandardCharsets.UTF_8)
                val parsed = json.decodeFromString<LegacyPersistedMessageHistory>(raw)
                parsed.rooms.values.any { it.isNotEmpty() }
            }.getOrElse { true } // Corrupt/unreadable legacy history fails closed under identity binding.
            if (legacyNonEmpty) {
                return "unproven-history"
            }
            // Empty legacy shell: safe to remove quietly.
            runCatching { Files.deleteIfExists(legacyHistoryFile) }
        }

        if (!hasHistoryDir) return null

        val persistedMeta = readMetaOrNull()
        val persistedOwner = persistedMeta?.ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (persistedOwner != null) {
            return if (persistedOwner != expectedOwner) persistedOwner.take(16) else null
        }

        // No authoritative owner_pubkey in meta.json: fail closed if any shard file, orphan temp shard, or corrupt meta exists.
        val hasAnyShard = listShardFiles().isNotEmpty() || listOrphanTempFiles().isNotEmpty()
        val hasMetaFile = Files.exists(metaFile, LinkOption.NOFOLLOW_LINKS)
        if (hasAnyShard || (hasMetaFile && persistedMeta == null)) {
            return "unproven-history"
        }
        return null
    }

    private fun readMetaOrNull(): HistoryStoreMeta? {
        if (!Files.exists(metaFile, LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS)) return null
        return runCatching {
            json.decodeFromString<HistoryStoreMeta>(Files.readString(metaFile, StandardCharsets.UTF_8))
        }.getOrNull()
    }

    private fun listShardFiles(): List<Path> {
        if (!Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return Files.list(historyDir).use { stream ->
            stream
                .filter { p ->
                    val name = p.fileName?.toString() ?: ""
                    name.endsWith(".jsonl") && !name.startsWith(".")
                }
                .toList()
        }
    }

    private fun listOrphanTempFiles(): List<Path> {
        if (!Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        listOrphanTempFilesImplForTest?.let { return it(historyDir) }
        return Files.list(historyDir).use { stream ->
            stream
                .filter { p ->
                    val name = p.fileName?.toString() ?: ""
                    name.endsWith(".tmp") &&
                        (name.startsWith(".room-") || name.startsWith(".meta.")) &&
                        !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                }
                .toList()
        }
    }

    private fun cleanupOrphanTempFilesLocked(throwOnFailure: Boolean): Boolean {
        if (!Files.exists(historyDir, LinkOption.NOFOLLOW_LINKS)) {
            pendingOrphanTempDeletes.clear()
            orphanTempScanPending = false
            return false
        }
        val targets = LinkedHashSet<Path>()
        targets.addAll(pendingOrphanTempDeletes)
        val discovered = try {
            listOrphanTempFiles()
        } catch (err: Throwable) {
            orphanTempScanPending = true
            if (throwOnFailure) throw err
            logger.w("Failed listing orphaned history temp files (${err::class.simpleName ?: "Exception"})")
            return true
        }
        targets.addAll(discovered)
        if (targets.isEmpty()) {
            orphanTempScanPending = false
            return false
        }

        var anyFailure = false
        var unlinkedAny = false
        var firstError: Throwable? = null
        fun recordError(err: Throwable) {
            anyFailure = true
            val current = firstError
            if (current == null) {
                firstError = err
            } else {
                current.addSuppressed(err)
            }
        }

        for (orphan in targets) {
            try {
                onBeforePersist?.invoke()
                if (Files.isDirectory(orphan, LinkOption.NOFOLLOW_LINKS)) {
                    pendingOrphanTempDeletes.remove(orphan)
                    continue
                }
                val existed = deleteOrphanTempFileImplForTest?.invoke(orphan) ?: Files.deleteIfExists(orphan)
                if (existed) {
                    pendingDirFsyncDeletes.add(orphan)
                    unlinkedAny = true
                }
                pendingOrphanTempDeletes.remove(orphan)
            } catch (err: Throwable) {
                pendingOrphanTempDeletes.add(orphan)
                recordError(err)
                logger.w("Failed deleting orphaned history temp file ${orphan.fileName} (${err::class.simpleName ?: "Exception"})")
            }
        }

        if (unlinkedAny || pendingDirFsyncDeletes.isNotEmpty()) {
            try {
                BridgeDurableFiles.fsyncDirectoryStrict(historyDir)
                pendingDirFsyncDeletes.clear()
                historyDirStartupFsyncPending = false
                metaDirFsyncPending = false
                pendingDirFsyncShards.clear()
            } catch (err: Throwable) {
                recordError(err)
                logger.w("Failed syncing history directory after deleting orphaned temp files (${err::class.simpleName ?: "Exception"})")
            }
        }
        orphanTempScanPending = anyFailure
        if (throwOnFailure) {
            firstError?.let { throw it }
        }
        return anyFailure
    }

    private fun loadShardedDirectory(): Boolean {
        val loadedMeta = readMetaOrNull()
        meta = loadedMeta ?: HistoryStoreMeta(version = 2, ownerPubkey = normalizedOwnerPubkey)
        val now = nowSeconds()
        var startupRetryNeeded = cleanupOrphanTempFilesLocked(throwOnFailure = false)
        for (shard in listShardFiles()) {
            if (Files.isSymbolicLink(shard) || !Files.isRegularFile(shard, LinkOption.NOFOLLOW_LINKS)) {
                continue
            }
            val fileName = shard.fileName.toString()
            val roomKey = fileName.removeSuffix(".jsonl").lowercase()
            if (sanitizeRoomKey(roomKey) == null) continue

            val parsedByEventId = LinkedHashMap<String, BridgeStoredMessage>()
            var rawLineCount = 0
            var hadExpiredOrCorrupt = false
            val lines = runCatching { Files.readAllLines(shard, StandardCharsets.UTF_8) }
                .getOrElse { err ->
                    logger.w("Recovering from unreadable history shard $fileName (${err::class.simpleName ?: "Exception"})")
                    uncompactedExpiredRooms.add(roomKey)
                    runCatching { deleteShardDurable(shard) }
                        .onSuccess { uncompactedExpiredRooms.remove(roomKey) }
                        .onFailure { delErr ->
                            startupRetryNeeded = true
                            logger.w("Startup cleanup of unreadable shard $fileName failed; retaining retry marker (${delErr::class.simpleName ?: "Exception"})")
                        }
                    continue
                }
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                rawLineCount += 1
                val msg = runCatching { json.decodeFromString<BridgeStoredMessage>(trimmed) }.getOrNull()
                if (msg == null) {
                    hadExpiredOrCorrupt = true
                    continue
                }
                if (isExpired(msg, now)) {
                    hadExpiredOrCorrupt = true
                    continue
                }
                val eventKey = msg.eventId.trim().lowercase()
                if (eventKey.isEmpty()) {
                    hadExpiredOrCorrupt = true
                    continue
                }
                parsedByEventId[eventKey] = msg.copy(roomId = roomKey, eventId = eventKey)
            }

            val retained = parsedByEventId.values
                .sortedBy { it.createdAt }
                .takeLast(maxMessagesPerRoom)
                .toMutableList()
            if (retained.isEmpty()) {
                if (rawLineCount > 0 || hadExpiredOrCorrupt) {
                    uncompactedExpiredRooms.add(roomKey)
                    runCatching { deleteShardDurable(shard) }
                        .onSuccess { uncompactedExpiredRooms.remove(roomKey) }
                        .onFailure { delErr ->
                            startupRetryNeeded = true
                            logger.w("Startup cleanup of expired shard $fileName failed; retaining retry marker (${delErr::class.simpleName ?: "Exception"})")
                        }
                }
                continue
            }
            rooms[roomKey] = retained
            onDiskLineCounts[roomKey] = rawLineCount
            startupUnverifiedShardRooms.add(roomKey)
            if (hadExpiredOrCorrupt || rawLineCount > compactionThreshold()) {
                if (hadExpiredOrCorrupt) {
                    uncompactedExpiredRooms.add(roomKey)
                }
                runCatching { rewriteRoomShard(roomKey, retained) }
                    .onSuccess {
                        if (hadExpiredOrCorrupt) {
                            uncompactedExpiredRooms.remove(roomKey)
                            lastExpiryCompactionEpochSec[roomKey] = now
                        }
                    }
                    .onFailure { rwErr ->
                        if (hadExpiredOrCorrupt) {
                            startupRetryNeeded = true
                            logger.w("Startup compaction of expired shard $fileName failed; retaining retry marker (${rwErr::class.simpleName ?: "Exception"})")
                        } else {
                            throw rwErr
                        }
                    }
            }
        }
        enforceRoomCapLocked(protectedRoomKey = null, activeRoomIds = emptySet())
        return startupRetryNeeded
    }

    private fun loadLegacyFileUnowned() {
        if (!Files.isRegularFile(legacyHistoryFile, LinkOption.NOFOLLOW_LINKS)) {
            throw IllegalStateException("Message history path is not a regular file: $legacyHistoryFile")
        }
        val legacy = runCatching {
            json.decodeFromString<LegacyPersistedMessageHistory>(
                Files.readString(legacyHistoryFile, StandardCharsets.UTF_8),
            )
        }.getOrElse { err ->
            logger.w("Recovering from corrupt disposable message-history.json (${err::class.simpleName ?: "Exception"})")
            return
        }
        val now = nowSeconds()
        for ((rawRoomKey, msgs) in legacy.rooms) {
            val roomKey = sanitizeRoomKey(rawRoomKey) ?: continue
            val retained = msgs
                .asSequence()
                .filterNot { isExpired(it, now) }
                .sortedBy { it.createdAt }
                .toList()
                .takeLast(maxMessagesPerRoom)
                .toMutableList()
            if (retained.isNotEmpty()) {
                rooms[roomKey] = retained
                rewriteRoomShard(roomKey, retained)
            }
        }
        enforceRoomCapLocked(protectedRoomKey = null, activeRoomIds = emptySet())
    }

    private fun ensureHistoryDir() {
        var created = false
        if (Files.exists(historyDir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(historyDir)) {
                throw IllegalStateException("Message history directory is a symbolic link: $historyDir")
            }
            if (!Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalStateException("Message history path is not a directory: $historyDir")
            }
        } else {
            runCatching {
                Files.createDirectories(
                    historyDir,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
                )
            }.onFailure {
                Files.createDirectories(historyDir)
            }
            created = true
        }
        runCatching {
            Files.setPosixFilePermissions(historyDir, PosixFilePermissions.fromString("rwx------"))
        }
        if (created) {
            historyDirParentFsyncPending = true
        }
        if (historyDirParentFsyncPending) {
            // Persist the new `message-history/` directory entry inside `stateDir` BEFORE writing
            // meta/shards or removing the corresponding outbox recovery row in `bridge-state.json`;
            // retain pending flag across failures so retries still sync `stateDir`.
            BridgeDurableFiles.fsyncDirectoryStrict(stateDir)
            historyDirParentFsyncPending = false
        }
    }

    private fun persistMeta() {
        ensureHistoryDir()
        val encoded = json.encodeToString(meta)
        metaDirFsyncPending = true
        BridgeDurableFiles.atomicWriteDurable(
            dir = historyDir,
            target = metaFile,
            tmpPrefix = ".meta.",
            content = encoded,
        )
        metaDirFsyncPending = false
    }

    private fun hasPendingDirBarriersLocked(): Boolean =
        historyDirParentFsyncPending ||
            historyDirStartupFsyncPending ||
            metaDirFsyncPending ||
            pendingDirFsyncShards.isNotEmpty() ||
            pendingDirFsyncDeletes.isNotEmpty() ||
            pendingOrphanTempDeletes.isNotEmpty() ||
            orphanTempScanPending

    private fun flushPendingDirBarriersLocked() {
        if (historyDirParentFsyncPending && Files.exists(stateDir, LinkOption.NOFOLLOW_LINKS)) {
            BridgeDurableFiles.fsyncDirectoryStrict(stateDir)
            historyDirParentFsyncPending = false
        }
        if (historyDirStartupFsyncPending ||
            metaDirFsyncPending ||
            pendingDirFsyncShards.isNotEmpty() ||
            pendingDirFsyncDeletes.isNotEmpty()
        ) {
            if (Files.exists(historyDir, LinkOption.NOFOLLOW_LINKS)) {
                BridgeDurableFiles.fsyncDirectoryStrict(historyDir)
            }
            historyDirStartupFsyncPending = false
            metaDirFsyncPending = false
            pendingDirFsyncShards.clear()
            pendingDirFsyncDeletes.clear()
        }
    }

    private fun forceShardFileStrict(shard: Path) {
        if (Files.isSymbolicLink(shard)) {
            throw IllegalStateException("History shard is a symbolic link: $shard")
        }
        if (!Files.exists(shard, LinkOption.NOFOLLOW_LINKS)) return
        FileChannel.open(shard, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { ch ->
            ch.force(true)
        }
        onShardForcedForTest?.invoke(shard)
    }

    private fun ensureDuplicateShardDurableLocked(roomKey: String) {
        val unverifiedStartup = roomKey in startupUnverifiedShardRooms
        val needsShardDirSync = unverifiedStartup ||
            roomKey in pendingDirFsyncShards ||
            historyDirStartupFsyncPending ||
            metaDirFsyncPending ||
            pendingDirFsyncDeletes.isNotEmpty()
        val needsParentDirSync = unverifiedStartup || historyDirParentFsyncPending
        if (!unverifiedStartup && !needsShardDirSync && !needsParentDirSync) {
            return
        }
        ensureHistoryDir()
        ensureMetaWritten()
        val shard = shardFileForRoom(roomKey)
        if (unverifiedStartup) {
            forceShardFileStrict(shard)
        }
        if (needsShardDirSync && Files.exists(historyDir, LinkOption.NOFOLLOW_LINKS)) {
            BridgeDurableFiles.fsyncDirectoryStrict(historyDir)
            historyDirStartupFsyncPending = false
            metaDirFsyncPending = false
            pendingDirFsyncShards.clear()
            pendingDirFsyncDeletes.clear()
        }
        if (needsParentDirSync && Files.exists(stateDir, LinkOption.NOFOLLOW_LINKS)) {
            BridgeDurableFiles.fsyncDirectoryStrict(stateDir)
            historyDirParentFsyncPending = false
        }
        if (unverifiedStartup) {
            startupUnverifiedShardRooms.remove(roomKey)
        }
    }

    private fun ensureMetaWritten() {
        if (!Files.exists(metaFile, LinkOption.NOFOLLOW_LINKS)) {
            persistMeta()
        } else if (metaDirFsyncPending) {
            BridgeDurableFiles.fsyncDirectoryStrict(historyDir)
            metaDirFsyncPending = false
        }
    }

    private fun compactionThreshold(): Int =
        (maxMessagesPerRoom * COMPACTION_MULTIPLIER).coerceAtLeast(maxMessagesPerRoom + 1)

    private fun appendRoomLine(roomKey: String, eventKey: String, line: String) {
        onBeforePersist?.invoke()
        ensureHistoryDir()
        ensureMetaWritten()
        val shard = shardFileForRoom(roomKey)
        if (Files.isSymbolicLink(shard)) {
            throw IllegalStateException("History shard is a symbolic link: $shard")
        }
        val isNewShard = !Files.exists(shard, LinkOption.NOFOLLOW_LINKS)
        if (isNewShard) {
            pendingDirFsyncShards.add(roomKey)
        }
        val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
        val pendingEvents = pendingSyncedAppendedEventsByRoom.getOrPut(roomKey) { HashSet() }
        val alreadyForcedLine = eventKey in pendingEvents
        if (!alreadyForcedLine) {
            val openOptions = setOf(
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS,
            )
            val channel = try {
                FileChannel.open(
                    shard,
                    openOptions,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
            } catch (_: UnsupportedOperationException) {
                FileChannel.open(
                    shard,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND,
                )
            }
            channel.use { ch ->
                runCatching {
                    Files.setPosixFilePermissions(shard, PosixFilePermissions.fromString("rw-------"))
                }
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    ch.write(buffer)
                }
                // Force both file contents and file-size metadata to stable storage BEFORE any caller
                // deletes the durable outbox recovery copy in bridge-state.json.
                ch.force(true)
            }
            pendingEvents.add(eventKey)
            onDiskLineCounts[roomKey] = (onDiskLineCounts[roomKey] ?: 0) + 1
        }
        val needsDirFsync =
            roomKey in pendingDirFsyncShards ||
                historyDirStartupFsyncPending ||
                metaDirFsyncPending ||
                pendingDirFsyncDeletes.isNotEmpty() ||
                historyDirParentFsyncPending
        if (needsDirFsync) {
            flushPendingDirBarriersLocked()
        }
        startupUnverifiedShardRooms.remove(roomKey)
        pendingEvents.remove(eventKey)
        if (pendingEvents.isEmpty()) {
            pendingSyncedAppendedEventsByRoom.remove(roomKey)
        }
        onAppendSyncedForTest?.invoke(shard, needsDirFsync)
        lastWriteBytesForTest = bytes.size
    }

    private fun deleteShardDurable(shard: Path, forceDirFsync: Boolean = false) {
        val existed = Files.deleteIfExists(shard)
        if (existed) {
            pendingDirFsyncDeletes.add(shard)
        }
        if ((existed || forceDirFsync || shard in pendingDirFsyncDeletes) &&
            Files.exists(historyDir, LinkOption.NOFOLLOW_LINKS)
        ) {
            BridgeDurableFiles.fsyncDirectoryStrict(historyDir)
            pendingDirFsyncDeletes.remove(shard)
        }
    }

    private fun rewriteRoomShard(roomKey: String, messages: List<BridgeStoredMessage>) {
        onBeforePersist?.invoke()
        val shard = shardFileForRoom(roomKey)
        if (messages.isEmpty()) {
            val forceDirFsync = (roomKey in uncompactedExpiredRooms) ||
                (shard in pendingDirFsyncDeletes) ||
                historyDirStartupFsyncPending
            deleteShardDurable(shard, forceDirFsync = forceDirFsync)
            pendingDirFsyncShards.remove(roomKey)
            startupUnverifiedShardRooms.remove(roomKey)
            pendingSyncedAppendedEventsByRoom.remove(roomKey)
            onDiskLineCounts.remove(roomKey)
            lastWriteBytesForTest = 0
            return
        }
        ensureHistoryDir()
        ensureMetaWritten()
        val content = buildString {
            for (msg in messages) {
                append(json.encodeToString(msg))
                append('\n')
            }
        }
        pendingDirFsyncShards.add(roomKey)
        BridgeDurableFiles.atomicWriteDurable(
            dir = historyDir,
            target = shard,
            tmpPrefix = ".room-$roomKey.",
            content = content,
        )
        historyDirStartupFsyncPending = false
        metaDirFsyncPending = false
        pendingDirFsyncShards.clear()
        startupUnverifiedShardRooms.remove(roomKey)
        pendingSyncedAppendedEventsByRoom.remove(roomKey)
        pendingDirFsyncDeletes.clear()
        lastWriteBytesForTest = content.toByteArray(StandardCharsets.UTF_8).size
        onDiskLineCounts[roomKey] = messages.size
        compactionCountForTest += 1
    }

    private fun shouldCompactExpiredNow(roomKey: String, nowEpochSec: Long): Boolean {
        val last = lastExpiryCompactionEpochSec[roomKey] ?: return true
        return nowEpochSec - last >= expiryCompactionCooldownSeconds
    }

    /**
     * Coalesces on-disk room shard rewrites caused by expiring disappearing messages to at most
     * one compaction per [expiryCompactionCooldownSeconds] per room (while immediately evicting
     * expired entries from memory and deleting completely emptied shards in O(1)), preventing a
     * stream of short-TTL disappearing messages from triggering an O(N) full-shard rewrite + fsync
     * on every message under `BridgeProfileEngine.mutex`.
     *
     * Bookkeeping (`rooms.remove`, `uncompactedExpiredRooms.remove`, `lastExpiryCompactionEpochSec`)
     * is updated strictly AFTER [rewriteRoomShard] succeeds on disk so transient write/delete failures
     * always retain the dirty marker for retry and `close()` (Kimi-P1 #3 / GPT-P2).
     */
    private fun compactRoomAfterExpiryOrDefer(
        roomKey: String,
        retained: MutableList<BridgeStoredMessage>,
        nowEpochSec: Long,
    ) {
        if (retained.isEmpty()) {
            uncompactedExpiredRooms.add(roomKey)
            rewriteRoomShard(roomKey, emptyList())
            rooms.remove(roomKey)
            uncompactedExpiredRooms.remove(roomKey)
            lastExpiryCompactionEpochSec.remove(roomKey)
            return
        }
        if (shouldCompactExpiredNow(roomKey, nowEpochSec)) {
            uncompactedExpiredRooms.add(roomKey)
            rewriteRoomShard(roomKey, retained)
            uncompactedExpiredRooms.remove(roomKey)
            lastExpiryCompactionEpochSec[roomKey] = nowEpochSec
        } else {
            uncompactedExpiredRooms.add(roomKey)
        }
    }

    /**
     * Flushes any deferred or newly-expired room compactions immediately (invoked on engine stop).
     */
    fun flushPendingCompactions(nowEpochSec: Long = nowSeconds()) {
        synchronized(lock) {
            try {
                flushPendingCompactionsLocked(nowEpochSec)
            } finally {
                if (!closed) {
                    scheduleNextExpiryFlushLocked(nowEpochSec)
                }
            }
        }
    }

    private fun flushPendingCompactionsLocked(nowEpochSec: Long) {
        for (roomKey in rooms.keys.toList()) {
            val list = rooms[roomKey] ?: continue
            val before = list.size
            list.removeAll { isExpired(it, nowEpochSec) }
            if (list.size != before) {
                uncompactedExpiredRooms.add(roomKey)
            }
        }
        val failures = mutableListOf<Throwable>()
        for (roomKey in uncompactedExpiredRooms.toList()) {
            try {
                val list = rooms[roomKey]
                if (list == null) {
                    rewriteRoomShard(roomKey, emptyList())
                    uncompactedExpiredRooms.remove(roomKey)
                    lastExpiryCompactionEpochSec.remove(roomKey)
                    continue
                }
                list.removeAll { isExpired(it, nowEpochSec) }
                if (list.isEmpty()) {
                    rewriteRoomShard(roomKey, emptyList())
                    rooms.remove(roomKey)
                    uncompactedExpiredRooms.remove(roomKey)
                    lastExpiryCompactionEpochSec.remove(roomKey)
                } else {
                    rewriteRoomShard(roomKey, list)
                    uncompactedExpiredRooms.remove(roomKey)
                    lastExpiryCompactionEpochSec[roomKey] = nowEpochSec
                }
            } catch (err: Throwable) {
                failures += err
            }
        }
        try {
            cleanupOrphanTempFilesLocked(throwOnFailure = true)
        } catch (err: Throwable) {
            failures += err
        }
        if (failures.isEmpty()) {
            try {
                flushPendingDirBarriersLocked()
            } catch (err: Throwable) {
                failures += err
            }
        } else {
            runCatching { flushPendingDirBarriersLocked() }.onFailure { failures += it }
        }
        if (failures.isNotEmpty()) {
            val primary = failures.first()
            for (extra in failures.drop(1)) {
                primary.addSuppressed(extra)
            }
            throw primary
        }
    }

    private fun scheduleNextExpiryFlushLocked(
        nowEpochSec: Long,
        retryAfterFailure: Boolean = false,
    ) {
        if (closed) return
        var earliestDueSec: Long? = null
        fun consider(candidateSec: Long) {
            if (earliestDueSec == null || candidateSec < earliestDueSec!!) {
                earliestDueSec = candidateSec
            }
        }

        for (roomKey in uncompactedExpiredRooms) {
            val last = lastExpiryCompactionEpochSec[roomKey]
            val dueSec = if (last == null) nowEpochSec else safeAddSeconds(last, expiryCompactionCooldownSeconds)
            consider(dueSec)
        }
        if (hasPendingDirBarriersLocked()) {
            consider(nowEpochSec)
        }
        for ((roomKey, list) in rooms) {
            val minExpiresAt = list.asSequence().mapNotNull { it.expiresAt }.minOrNull() ?: continue
            val cooldownEnd = lastExpiryCompactionEpochSec[roomKey]?.let {
                safeAddSeconds(it, expiryCompactionCooldownSeconds)
            } ?: minExpiresAt
            consider(maxOf(minExpiresAt, cooldownEnd))
        }

        val targetSec = earliestDueSec
        if (targetSec == null) {
            scheduledCompactionFuture?.cancel(false)
            scheduledCompactionFuture = null
            scheduledTargetEpochSec = null
            return
        }

        val existingFuture = scheduledCompactionFuture
        val existingTarget = scheduledTargetEpochSec
        if (!retryAfterFailure &&
            existingFuture != null &&
            !existingFuture.isDone &&
            existingTarget != null &&
            existingTarget <= targetSec
        ) {
            return
        }

        existingFuture?.cancel(false)
        scheduledTargetEpochSec = targetSec
        val remainingSec = if (targetSec <= nowEpochSec) {
            0L
        } else if (nowEpochSec < 0L && targetSec > Long.MAX_VALUE + nowEpochSec) {
            Long.MAX_VALUE
        } else {
            targetSec - nowEpochSec
        }
        val minDelayMs = if (retryAfterFailure) {
            val shift = (consecutiveTimerFailures - 1).coerceIn(0, 4)
            minOf(MAX_FAILED_RETRY_DELAY_MS, FAILED_RETRY_DELAY_MS shl shift)
        } else {
            MIN_TIMER_DELAY_MS
        }
        val delayMs = if (remainingSec > Long.MAX_VALUE / 1_000L) {
            Long.MAX_VALUE
        } else {
            (remainingSec * 1_000L).coerceAtLeast(minDelayMs)
        }
        val scheduledBaseSec = nowEpochSec
        val clockNowAtSchedule = nowSeconds()
        val scheduledAtNanos = System.nanoTime()
        scheduledCompactionFuture = runCatching {
            compactionScheduler.schedule(
                {
                    val elapsedSec = ((System.nanoTime() - scheduledAtNanos) / 1_000_000_000L).coerceAtLeast(0L)
                    val clockNow = nowSeconds()
                    val effectiveNow = if (abs(scheduledBaseSec - clockNowAtSchedule) <= 5L) {
                        maxOf(clockNow, safeAddSeconds(scheduledBaseSec, elapsedSec))
                    } else {
                        safeAddSeconds(scheduledBaseSec, elapsedSec)
                    }
                    flushDueCompactionsFromTimer(effectiveNow)
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
    }

    private fun flushDueCompactionsFromTimer(nowEpochSec: Long) {
        synchronized(lock) {
            scheduledCompactionFuture = null
            scheduledTargetEpochSec = null
            if (closed) return
            var anyFailure = false
            try {
                for (roomKey in rooms.keys.toList()) {
                    val list = rooms[roomKey] ?: continue
                    val before = list.size
                    list.removeAll { isExpired(it, nowEpochSec) }
                    val newlyExpired = list.size != before
                    if (newlyExpired || roomKey in uncompactedExpiredRooms) {
                        try {
                            compactRoomAfterExpiryOrDefer(roomKey, list, nowEpochSec)
                        } catch (err: Throwable) {
                            anyFailure = true
                            logger.w("Background expired-message shard compaction failed for room ${roomKey.take(8)}… (${err::class.simpleName ?: "Exception"})")
                        }
                    }
                }
                for (roomKey in uncompactedExpiredRooms.toList()) {
                    if (roomKey !in rooms && shouldCompactExpiredNow(roomKey, nowEpochSec)) {
                        try {
                            rewriteRoomShard(roomKey, emptyList())
                            uncompactedExpiredRooms.remove(roomKey)
                            lastExpiryCompactionEpochSec.remove(roomKey)
                        } catch (err: Throwable) {
                            anyFailure = true
                            logger.w("Background empty-shard cleanup failed for room ${roomKey.take(8)}… (${err::class.simpleName ?: "Exception"})")
                        }
                    }
                }
                if (orphanTempScanPending || pendingOrphanTempDeletes.isNotEmpty()) {
                    if (cleanupOrphanTempFilesLocked(throwOnFailure = false)) {
                        anyFailure = true
                    }
                }
                if (hasPendingDirBarriersLocked()) {
                    try {
                        flushPendingDirBarriersLocked()
                    } catch (err: Throwable) {
                        anyFailure = true
                        logger.w("Background history directory barrier fsync failed (${err::class.simpleName ?: "Exception"})")
                    }
                }
            } finally {
                consecutiveTimerFailures = if (anyFailure) {
                    (consecutiveTimerFailures + 1).coerceAtMost(10)
                } else {
                    0
                }
                scheduleNextExpiryFlushLocked(nowEpochSec, retryAfterFailure = anyFailure)
            }
        }
    }

    override fun close() {
        var closeError: Throwable? = null
        var shouldShutdownScheduler = false
        synchronized(lock) {
            scheduledCompactionFuture?.cancel(false)
            scheduledCompactionFuture = null
            scheduledTargetEpochSec = null
            try {
                flushPendingCompactionsLocked(nowSeconds())
            } catch (err: Throwable) {
                closeError = err
            }
            if (closeError == null &&
                uncompactedExpiredRooms.isEmpty() &&
                pendingOrphanTempDeletes.isEmpty() &&
                !orphanTempScanPending &&
                !hasPendingDirBarriersLocked()
            ) {
                closed = true
                shouldShutdownScheduler = true
            } else {
                // Keep expiry retry scheduling alive until every uncompacted expired shard is
                // durably scrubbed or a later close() succeeds (Kimi-P1 #4).
                closed = false
                consecutiveTimerFailures = (consecutiveTimerFailures + 1).coerceAtMost(10)
                scheduleNextExpiryFlushLocked(nowSeconds(), retryAfterFailure = true)
            }
        }
        if (shouldShutdownScheduler) {
            compactionScheduler.shutdownNow()
        }
        closeError?.let { throw it }
    }

    private fun purgeExpiredInRoom(roomKey: String, nowEpochSec: Long): Boolean {
        val list = rooms[roomKey] ?: return false
        val before = list.size
        list.removeAll { isExpired(it, nowEpochSec) }
        val newlyExpired = list.size != before
        if (!newlyExpired && roomKey !in uncompactedExpiredRooms) return false
        compactRoomAfterExpiryOrDefer(roomKey, list, nowEpochSec)
        return newlyExpired
    }

    private fun enforceRoomCapLocked(protectedRoomKey: String?, activeRoomIds: Set<String>) {
        if (rooms.size <= maxRooms) return
        val activeLower = activeRoomIds.mapTo(HashSet()) { it.lowercase() }
        while (rooms.size > maxRooms) {
            val evictKey = rooms.entries
                .asSequence()
                .filter { it.key != protectedRoomKey }
                .sortedWith(
                    compareBy<Map.Entry<String, MutableList<BridgeStoredMessage>>> { it.key in activeLower }
                        .thenBy { it.value.lastOrNull()?.createdAt ?: Long.MIN_VALUE }
                        .thenBy { it.key },
                )
                .firstOrNull()
                ?.key
                ?: break
            val deleted = runCatching {
                deleteShardDurable(shardFileForRoom(evictKey))
                true
            }.getOrDefault(false)
            if (!deleted) break
            rooms.remove(evictKey)
            onDiskLineCounts.remove(evictKey)
            uncompactedExpiredRooms.remove(evictKey)
            lastExpiryCompactionEpochSec.remove(evictKey)
            startupUnverifiedShardRooms.remove(evictKey)
        }
    }

    fun record(
        message: BridgeStoredMessage,
        activeRoomIds: Set<String> = emptySet(),
        nowEpochSec: Long = nowSeconds(),
    ): Boolean = synchronized(lock) {
        try {
            recordLocked(message, activeRoomIds, nowEpochSec)
        } finally {
            scheduleNextExpiryFlushLocked(nowEpochSec)
        }
    }

    private fun recordLocked(
        message: BridgeStoredMessage,
        activeRoomIds: Set<String>,
        nowEpochSec: Long,
    ): Boolean {
        val roomKey = sanitizeRoomKey(message.roomId) ?: return false
        val eventKey = message.eventId.trim().lowercase()
        if (eventKey.isEmpty()) return false

        // Reject already-expired messages before mutating memory or disk (M5).
        if (isExpired(message, nowEpochSec)) {
            purgeExpiredInRoom(roomKey, nowEpochSec)
            return false
        }

        val existing = rooms[roomKey]
        var expiredPurged = false
        if (existing != null) {
            val before = existing.size
            existing.removeAll { isExpired(it, nowEpochSec) }
            expiredPurged = existing.size != before
            if (existing.any { it.eventId.equals(eventKey, ignoreCase = true) }) {
                if (expiredPurged || roomKey in uncompactedExpiredRooms) {
                    compactRoomAfterExpiryOrDefer(roomKey, existing, nowEpochSec)
                }
                ensureDuplicateShardDurableLocked(roomKey)
                return false
            }
        }

        val normalized = normalizeAndBoundMessage(message, roomKey, eventKey)
        val serializedLine = json.encodeToString(normalized)

        val currentList = existing ?: mutableListOf()
        val lastTimestamp = currentList.lastOrNull()?.createdAt ?: Long.MIN_VALUE
        val inOrder = normalized.createdAt >= lastTimestamp

        val nextList = if (inOrder) {
            (currentList + normalized).takeLast(maxMessagesPerRoom).toMutableList()
        } else {
            (currentList + normalized).sortedBy { it.createdAt }.takeLast(maxMessagesPerRoom).toMutableList()
        }

        // If an out-of-order message is older than the retained ring buffer window, drop it
        // without touching disk (unless a due expiry compaction needs to run).
        val retainedNew = nextList.any { it.eventId == eventKey }
        if (!retainedNew) {
            if (expiredPurged || roomKey in uncompactedExpiredRooms) {
                compactRoomAfterExpiryOrDefer(roomKey, currentList, nowEpochSec)
            }
            return false
        }

        // Out-of-order messages and sub-cooldown expiry purges still append in O(1); only a due
        // expiry compaction (throttled per room) or hitting the 2x line threshold triggers a
        // single-room compaction rewrite, preventing short-TTL message floods from causing O(N) churn.
        val projectedDiskLines = (onDiskLineCounts[roomKey] ?: 0) + 1
        val hasExpiredToScrub = expiredPurged || roomKey in uncompactedExpiredRooms
        val dueExpiryCompaction = hasExpiredToScrub && shouldCompactExpiredNow(roomKey, nowEpochSec)
        val needsCompaction = dueExpiryCompaction || projectedDiskLines >= compactionThreshold()

        if (needsCompaction) {
            if (hasExpiredToScrub) {
                uncompactedExpiredRooms.add(roomKey)
            }
            rewriteRoomShard(roomKey, nextList)
            if (hasExpiredToScrub) {
                uncompactedExpiredRooms.remove(roomKey)
                lastExpiryCompactionEpochSec[roomKey] = nowEpochSec
            }
        } else {
            if (hasExpiredToScrub) {
                uncompactedExpiredRooms.add(roomKey)
            }
            appendRoomLine(roomKey, eventKey, serializedLine)
        }
        rooms[roomKey] = nextList
        enforceRoomCapLocked(protectedRoomKey = roomKey, activeRoomIds = activeRoomIds)
        return true
    }

    fun deleteRoom(roomId: HexKey) {
        synchronized(lock) {
            val roomKey = sanitizeRoomKey(roomId) ?: return
            val hadInMemory = rooms.containsKey(roomKey)
            val shard = shardFileForRoom(roomKey)
            val shardExists = Files.exists(shard, LinkOption.NOFOLLOW_LINKS)
            val pendingDeleteFsync = shard in pendingDirFsyncDeletes
            if (!hadInMemory && !shardExists && !pendingDeleteFsync) {
                uncompactedExpiredRooms.remove(roomKey)
                lastExpiryCompactionEpochSec.remove(roomKey)
                onDiskLineCounts.remove(roomKey)
                pendingDirFsyncShards.remove(roomKey)
                startupUnverifiedShardRooms.remove(roomKey)
                pendingSyncedAppendedEventsByRoom.remove(roomKey)
                return
            }
            try {
                if (shardExists || pendingDeleteFsync) {
                    onBeforePersist?.invoke()
                    deleteShardDurable(shard, forceDirFsync = true)
                }
                rooms.remove(roomKey)
                uncompactedExpiredRooms.remove(roomKey)
                lastExpiryCompactionEpochSec.remove(roomKey)
                onDiskLineCounts.remove(roomKey)
                pendingDirFsyncShards.remove(roomKey)
                startupUnverifiedShardRooms.remove(roomKey)
                pendingSyncedAppendedEventsByRoom.remove(roomKey)
            } finally {
                scheduleNextExpiryFlushLocked(nowSeconds())
            }
        }
    }

    fun query(
        roomId: HexKey,
        threadRootEventId: HexKey? = null,
        since: Long? = null,
        limit: Int = DEFAULT_QUERY_LIMIT,
        includeNotices: Boolean = true,
        nowEpochSec: Long = nowSeconds(),
    ): BridgeMessageHistoryQueryResult = synchronized(lock) {
        try {
            queryLocked(
                roomId = roomId,
                threadRootEventId = threadRootEventId,
                since = since,
                limit = limit,
                includeNotices = includeNotices,
                nowEpochSec = nowEpochSec,
            )
        } finally {
            scheduleNextExpiryFlushLocked(nowEpochSec)
        }
    }

    private fun queryLocked(
        roomId: HexKey,
        threadRootEventId: HexKey?,
        since: Long?,
        limit: Int,
        includeNotices: Boolean,
        nowEpochSec: Long,
    ): BridgeMessageHistoryQueryResult {
        val roomKey = sanitizeRoomKey(roomId)
            ?: return BridgeMessageHistoryQueryResult(messages = emptyList(), truncated = false)
        purgeExpiredInRoom(roomKey, nowEpochSec)
        val normThread = threadRootEventId?.trim()?.lowercase()?.ifEmpty { null }
        val boundedLimit = limit.coerceIn(1, MAX_QUERY_LIMIT)
        val raw = rooms[roomKey].orEmpty()
        if (raw.isEmpty()) {
            return BridgeMessageHistoryQueryResult(messages = emptyList(), truncated = false)
        }
        val filtered = raw.filter { msg ->
            if (isExpired(msg, nowEpochSec)) return@filter false
            if (normThread != null && msg.threadRootEventId != normThread && msg.eventId != normThread) {
                return@filter false
            }
            if (since != null && msg.createdAt < since) {
                return@filter false
            }
            if (!includeNotices && msg.noticeKind != null) {
                return@filter false
            }
            true
        }
        val truncated = filtered.size > boundedLimit
        return BridgeMessageHistoryQueryResult(
            messages = filtered.takeLast(boundedLimit),
            truncated = truncated,
        )
    }

    private fun normalizeAndBoundMessage(
        message: BridgeStoredMessage,
        roomKey: String,
        eventKey: String,
    ): BridgeStoredMessage {
        var textBudgetChars = maxStoredTextChars
        var textBudgetBytes = MAX_STORED_TEXT_UTF8_BYTES
        var candidate = message.copy(
            roomId = roomKey,
            routingId = message.routingId.trim().lowercase(),
            eventId = eventKey,
            senderPubkey = message.senderPubkey.trim().lowercase(),
            text = truncateTextToMaxBytes(message.text, textBudgetChars, textBudgetBytes),
            threadRootEventId = message.threadRootEventId?.trim()?.lowercase()?.ifEmpty { null },
            replyToEventId = message.replyToEventId?.trim()?.lowercase()?.ifEmpty { null },
            noticeKind = message.noticeKind?.trim()?.lowercase()?.ifEmpty { null },
        )
        // Enforce a hard serialized JSON byte ceiling so JSON escaping (e.g. control chars `\u0001`)
        // cannot amplify a single record beyond MAX_STORED_RECORD_JSON_BYTES (M7).
        while (json.encodeToString(candidate).toByteArray(StandardCharsets.UTF_8).size > MAX_STORED_RECORD_JSON_BYTES &&
            textBudgetChars > 16
        ) {
            textBudgetChars = (textBudgetChars / 2).coerceAtLeast(16)
            textBudgetBytes = (textBudgetBytes / 2).coerceAtLeast(16)
            candidate = candidate.copy(
                text = truncateTextToMaxBytes(message.text, textBudgetChars, textBudgetBytes),
            )
        }
        return candidate
    }

    companion object {
        internal const val HISTORY_DIR_NAME = "message-history"
        internal const val META_FILE_NAME = "meta.json"
        internal const val LEGACY_HISTORY_FILE_NAME = "message-history.json"
        internal const val MAX_ROOMS = 64
        internal const val MAX_MESSAGES_PER_ROOM = 500
        internal const val COMPACTION_MULTIPLIER = 2
        internal const val DEFAULT_EXPIRY_COMPACTION_COOLDOWN_SECONDS = 60L
        internal const val MIN_TIMER_DELAY_MS = 50L
        internal const val FAILED_RETRY_DELAY_MS = 250L
        internal const val MAX_FAILED_RETRY_DELAY_MS = 5_000L
        internal const val MAX_STORED_TEXT_CHARS = 8_192
        internal const val MAX_STORED_TEXT_UTF8_BYTES = 16_384
        internal const val MAX_STORED_RECORD_JSON_BYTES = 20_480
        internal const val DEFAULT_QUERY_LIMIT = 50
        internal const val MAX_QUERY_LIMIT = 200
        private val SAFE_ROOM_KEY_REGEX = Regex("^[a-z0-9_-]{1,128}$")

        @Volatile
        internal var deleteOrphanTempFileImplForTest: ((Path) -> Boolean)? = null

        @Volatile
        internal var listOrphanTempFilesImplForTest: ((Path) -> List<Path>)? = null

        private fun sanitizeRoomKey(raw: String): String? {
            val normalized = raw.trim().lowercase()
            return normalized.takeIf { SAFE_ROOM_KEY_REGEX.matches(it) }
        }

        private fun isExpired(msg: BridgeStoredMessage, nowEpochSec: Long): Boolean =
            msg.expiresAt != null && msg.expiresAt <= nowEpochSec

        private fun safeAddSeconds(baseSec: Long, deltaSec: Long): Long {
            if (deltaSec <= 0L) return baseSec
            return if (baseSec > Long.MAX_VALUE - deltaSec) Long.MAX_VALUE else baseSec + deltaSec
        }

        private fun truncateTextToMaxBytes(text: String, maxChars: Int, maxUtf8Bytes: Int): String {
            val charBounded = if (text.length > maxChars) text.take(maxChars - 1) + "…" else text
            val utf8 = charBounded.encodeToByteArray()
            if (utf8.size <= maxUtf8Bytes) return charBounded
            val ellipsisBytes = "…".encodeToByteArray().size
            val budget = (maxUtf8Bytes - ellipsisBytes).coerceAtLeast(1)
            val sb = StringBuilder()
            var used = 0
            var i = 0
            while (i < charBounded.length) {
                val cp = charBounded.codePointAt(i)
                val cpLen = Character.charCount(cp)
                val cpBytes = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (used + cpBytes > budget) break
                sb.appendCodePoint(cp)
                used += cpBytes
                i += cpLen
            }
            sb.append('…')
            return sb.toString()
        }
    }
}
