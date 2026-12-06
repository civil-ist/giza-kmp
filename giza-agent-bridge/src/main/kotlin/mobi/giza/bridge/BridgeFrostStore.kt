package mobi.giza.bridge

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class BridgeFrostTransportKind {
    NIP17,
    MARMOT,
}

@Serializable
enum class BridgeDkgStage {
    AWAITING_APPROVAL,
    COLLECTING_HOST_KEYS,
    COLLECTING_ROUND_1,
    COLLECTING_ROUND_2,
    COMPLETE,
    FAILED,
}

@Serializable
enum class BridgeFrostStage {
    AWAITING_APPROVAL,
    COLLECTING_NONCES,
    COLLECTING_PARTIALS,
    COMPLETE,
    FAILED,
}

@Serializable
data class StoredDkgSession(
    val id: String,
    val transport: BridgeFrostTransportKind,
    @SerialName("chat_room_id") val chatRoomId: String,
    @SerialName("coordinator_pubkey") val coordinatorPubkey: String,
    val threshold: Int,
    val participants: List<String>,
    val subject: String? = null,
    @SerialName("parent_chat_room_id") val parentChatRoomId: String? = null,
    @SerialName("host_public_key") val hostPublicKey: String,
    @SerialName("round1_random") val round1Random: String,
    @SerialName("round2_aux_random") val round2AuxRandom: String,
    val approved: Boolean = false,
    val stage: BridgeDkgStage = BridgeDkgStage.AWAITING_APPROVAL,
    @SerialName("host_keys") val hostKeys: Map<String, String> = emptyMap(),
    @SerialName("round1_msgs") val round1Msgs: Map<String, String> = emptyMap(),
    @SerialName("round2_msgs") val round2Msgs: Map<String, String> = emptyMap(),
    @SerialName("coordinator_round1") val coordinatorRound1: String? = null,
    val certificate: String? = null,
    @SerialName("threshold_public_key") val thresholdPublicKey: String? = null,
    @SerialName("secret_share") val secretShare: String? = null,
    @SerialName("public_shares") val publicShares: List<String> = emptyList(),
    @SerialName("derived_room_id") val derivedRoomId: String? = null,
    @SerialName("failure_reason") val failureReason: String? = null,
    @SerialName("proposal_sent") val proposalSent: Boolean = true,
) {
    /** 0-based ChillDKG / FROST participant ID map keyed by lowercase Nostr pubkey. */
    fun participantIds(): Map<String, Int> {
        if (hostKeys.size < participants.size) return emptyMap()
        val ordered = hostKeys.entries.sortedBy { it.value.lowercase() }
        return ordered.mapIndexed { idx, entry -> entry.key.lowercase() to idx }.toMap()
    }

    override fun toString(): String =
        "StoredDkgSession(id=${id.take(8)}…, room=${chatRoomId.take(8)}…, stage=$stage, hasSecretShare=${secretShare != null}, secrets=<secret>)"
}

@Serializable
data class StoredFrostItem(
    @SerialName("event_id") val eventId: String,
    @SerialName("unsigned_event_json") val unsignedEventJson: String,
    @SerialName("nonce_random") val nonceRandom: String,
    @SerialName("aggregated_nonce") val aggregatedNonce: String? = null,
    val signature: String? = null,
) {
    override fun toString(): String =
        "StoredFrostItem(eventId=${eventId.take(8)}…, signed=${signature != null}, nonceRandom=<secret>)"
}

@Serializable
data class StoredFrostSession(
    val id: String,
    val transport: BridgeFrostTransportKind,
    @SerialName("chat_room_id") val chatRoomId: String,
    @SerialName("coordinator_pubkey") val coordinatorPubkey: String,
    @SerialName("dkg_session_id") val dkgSessionId: String,
    val threshold: Int,
    @SerialName("participant_count") val participantCount: Int,
    @SerialName("signer_id") val signerId: Int,
    @SerialName("derivation_path") val derivationPath: List<Long> = BridgeFrostProtocol.MARMOT_ADMIN_GROUP_PATH,
    val items: List<StoredFrostItem>,
    val approved: Boolean = false,
    val declined: Boolean = false,
    @SerialName("decline_reason") val declineReason: String? = null,
    val stage: BridgeFrostStage = BridgeFrostStage.AWAITING_APPROVAL,
    val nonces: Map<String, String> = emptyMap(),
    @SerialName("signer_ids") val signerIds: List<Int>? = null,
    val partials: Map<String, String> = emptyMap(),
    val declines: Map<String, String> = emptyMap(),
    @SerialName("signed_events_json") val signedEventsJson: List<String> = emptyList(),
    @SerialName("failure_reason") val failureReason: String? = null,
    @SerialName("proposal_sent") val proposalSent: Boolean = true,
    @SerialName("signer_set_sent") val signerSetSent: Boolean = true,
) {
    fun declinesThatAbandon(): Int = (participantCount - threshold) + 1
}

@Serializable
data class StoredPendingRumor(
    val transport: BridgeFrostTransportKind,
    @SerialName("chat_room_id") val chatRoomId: String,
    @SerialName("event_json") val eventJson: String,
    @SerialName("received_at") val receivedAt: Long = 0L,
)

@Serializable
private data class BridgeFrostSnapshot(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    @SerialName("owner_pubkey") val ownerPubkey: String? = null,
    val dkgSessions: MutableMap<String, StoredDkgSession> = LinkedHashMap(),
    val frostSessions: MutableMap<String, StoredFrostSession> = LinkedHashMap(),
    val pendingDkgBySession: MutableMap<String, MutableList<StoredPendingRumor>> = LinkedHashMap(),
    val pendingFrostBySession: MutableMap<String, MutableList<StoredPendingRumor>> = LinkedHashMap(),
)

/**
 * Atomic, profile-scoped `0600` persistence for ChillDKG key shares and FROST signing sessions.
 */
class BridgeFrostStore(
    private val stateDir: Path,
    private val maxPendingSessions: Int = MAX_PENDING_SESSIONS,
    private val maxPendingPerSession: Int = MAX_PENDING_PER_SESSION,
    private val maxPendingRumorBytes: Int = MAX_PENDING_RUMOR_BYTES,
    private val maxTotalPendingBytes: Int = MAX_TOTAL_PENDING_BYTES,
    private val maxPendingAgeSeconds: Long = MAX_PENDING_AGE_SECONDS,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    ownerPubkey: String? = null,
    ownerHostPubkey: String? = null,
    private val quarantineSiblingStateFiles: List<Path> = emptyList(),
) {
    private val normalizedOwnerPubkey: String? = ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    private val normalizedOwnerHostPubkey: String? = ownerHostPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val file: Path = stateDir.resolve("frost-state.json")
    private var snapshot: BridgeFrostSnapshot
    internal var quarantinedIdentityDir: Path? = null
        private set

    init {
        val resumed = BridgeDurableFiles.resumeQuarantineIfPresent(stateDir)
        if (resumed != null) {
            quarantinedIdentityDir = resumed
        }
        snapshot = loadFromDisk()
        val hadFile = Files.exists(file)
        var dirty = false
        if (normalizedOwnerPubkey != null) {
            val mismatchedOwnerTag = detectMismatchedOwnerTag(normalizedOwnerPubkey, normalizedOwnerHostPubkey)
            if (mismatchedOwnerTag != null) {
                val toQuarantine = LinkedHashSet<Path>().apply {
                    add(file)
                    addAll(quarantineSiblingStateFiles)
                }.toList()
                quarantinedIdentityDir = BridgeDurableFiles.quarantineFilesCrashSafe(
                    stateDir = stateDir,
                    targetOwnerPubkey = normalizedOwnerPubkey,
                    previousOwnerTag = mismatchedOwnerTag,
                    files = toQuarantine,
                ) ?: quarantinedIdentityDir
                snapshot = BridgeFrostSnapshot(
                    schemaVersion = CURRENT_SCHEMA_VERSION,
                    ownerPubkey = normalizedOwnerPubkey,
                )
                dirty = true
            } else if (snapshot.ownerPubkey == null) {
                snapshot = snapshot.copy(ownerPubkey = normalizedOwnerPubkey)
                if (hadFile) dirty = true
            }
        }
        if (migrateLegacyCoordinatorBroadcastFlags(hadFile)) {
            dirty = true
        }
        if (migrateLegacyPendingTimestamps(nowSeconds())) {
            dirty = true
        }
        if (dirty) {
            persist()
        }
    }

    /**
     * Upgrades pre-v2 `frost-state.json` snapshots where `proposal_sent` and `signer_set_sent`
     * did not exist (and therefore defaulted to `true` during deserialization) so a legacy
     * coordinator crash between persisting state and broadcasting `DKG_PROPOSAL`,
     * `FROST_PROPOSAL`, or `FROST_SIGNER_SET` is cleanly re-emitted on resume.
     *
     * Peers handle duplicate `DKG_PROPOSAL`, `FROST_PROPOSAL`, and `FROST_SIGNER_SET` messages
     * idempotently (and `FROST_SIGNER_SET` is write-once), so clearing the flag for in-flight
     * coordinator sessions without peer progress is safe and breaks crash stranding.
     */
    private fun migrateLegacyCoordinatorBroadcastFlags(hadFile: Boolean): Boolean {
        if (snapshot.schemaVersion >= CURRENT_SCHEMA_VERSION) return false
        for ((id, dkg) in snapshot.dkgSessions.toMap()) {
            if (dkg.stage == BridgeDkgStage.COMPLETE || dkg.stage == BridgeDkgStage.FAILED) continue
            val isOwnedCoordinator = normalizedOwnerPubkey == null ||
                dkg.coordinatorPubkey.equals(normalizedOwnerPubkey, ignoreCase = true)
            val noPeerHostKeys = dkg.hostKeys.keys.none { !it.equals(dkg.coordinatorPubkey, ignoreCase = true) }
            if (isOwnedCoordinator && dkg.stage == BridgeDkgStage.COLLECTING_HOST_KEYS && noPeerHostKeys && dkg.proposalSent) {
                snapshot.dkgSessions[id] = dkg.copy(proposalSent = false)
            }
        }
        for ((id, frost) in snapshot.frostSessions.toMap()) {
            if (frost.stage == BridgeFrostStage.COMPLETE || frost.stage == BridgeFrostStage.FAILED) continue
            val isOwnedCoordinator = normalizedOwnerPubkey == null ||
                frost.coordinatorPubkey.equals(normalizedOwnerPubkey, ignoreCase = true)
            if (!isOwnedCoordinator) continue
            var updated = frost
            val noPeerNonces = frost.nonces.keys.none { !it.equals(frost.coordinatorPubkey, ignoreCase = true) }
            if (frost.stage == BridgeFrostStage.COLLECTING_NONCES && noPeerNonces && frost.proposalSent) {
                updated = updated.copy(proposalSent = false)
            }
            if (frost.signerIds != null && frost.partials.size < frost.threshold && frost.signerSetSent) {
                updated = updated.copy(signerSetSent = false)
            }
            if (updated !== frost) {
                snapshot.frostSessions[id] = updated
            }
        }
        snapshot = snapshot.copy(schemaVersion = CURRENT_SCHEMA_VERSION)
        return hadFile
    }

    private fun detectMismatchedOwnerTag(expectedOwner: String, expectedHostPub: String?): String? {
        val persistedOwner = snapshot.ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (persistedOwner != null) {
            return if (persistedOwner != expectedOwner) persistedOwner.take(16) else null
        }
        val hasAnyLegacyData = snapshot.dkgSessions.isNotEmpty() ||
            snapshot.frostSessions.isNotEmpty() ||
            snapshot.pendingDkgBySession.isNotEmpty() ||
            snapshot.pendingFrostBySession.isNotEmpty()
        if (!hasAnyLegacyData) return null
        if (snapshot.dkgSessions.isEmpty()) return "unproven-frost"
        val matchesCurrent = snapshot.dkgSessions.values.any { dkg ->
            val inParticipants = dkg.participants.any { it.equals(expectedOwner, ignoreCase = true) }
            val hostMatches = expectedHostPub == null || dkg.hostPublicKey.equals(expectedHostPub, ignoreCase = true)
            inParticipants && hostMatches
        }
        if (matchesCurrent) return null
        val fallbackTag = snapshot.dkgSessions.values.firstOrNull()?.hostPublicKey?.take(16) ?: "legacy-frost"
        return fallbackTag
    }

    fun ownerPubkey(): String? = snapshot.ownerPubkey

    /**
     * Stamps pre-upgrade pending DKG/FROST rumors that lack a `received_at` field (`<= 0`)
     * with [migrationNow] so upgrading the bridge does not immediately delete valid in-flight
     * ceremony rumors before their proposal arrives. Persisted once on load so normal TTL
     * expiration applies afterward.
     */
    private fun migrateLegacyPendingTimestamps(migrationNow: Long): Boolean {
        val stamp = migrationNow.coerceAtLeast(1L)
        var migrated = false
        for (map in listOf(snapshot.pendingDkgBySession, snapshot.pendingFrostBySession)) {
            for ((_, list) in map) {
                for (i in list.indices) {
                    if (list[i].receivedAt <= 0L) {
                        list[i] = list[i].copy(receivedAt = stamp)
                        migrated = true
                    }
                }
            }
        }
        return migrated
    }

    private fun loadFromDisk(): BridgeFrostSnapshot {
        if (!Files.exists(file)) return BridgeFrostSnapshot(schemaVersion = CURRENT_SCHEMA_VERSION)
        if (!Files.isRegularFile(file)) {
            throw IllegalStateException("FROST state path is not a regular file: $file")
        }
        return try {
            json.decodeFromString<BridgeFrostSnapshot>(Files.readString(file))
        } catch (err: Exception) {
            throw IllegalStateException(
                "Refusing to overwrite malformed or unreadable FROST state file $file: ${err.message}",
                err,
            )
        }
    }

    private fun persist() {
        BridgeDurableFiles.atomicWriteDurable(
            dir = stateDir,
            target = file,
            tmpPrefix = ".frost-state.",
            content = json.encodeToString(snapshot),
        )
    }

    fun getDkg(sessionId: String): StoredDkgSession? = snapshot.dkgSessions[sessionId]

    fun allDkg(): List<StoredDkgSession> = snapshot.dkgSessions.values.toList()

    fun findCompletedDkgForRoom(roomId: String): StoredDkgSession? {
        val target = roomId.lowercase()
        return snapshot.dkgSessions.values.firstOrNull {
            it.stage == BridgeDkgStage.COMPLETE &&
                it.secretShare != null &&
                (it.derivedRoomId?.equals(target, ignoreCase = true) == true ||
                    it.chatRoomId.equals(target, ignoreCase = true))
        }
    }

    fun saveDkg(session: StoredDkgSession) {
        snapshot.dkgSessions[session.id] = session
        persist()
    }

    fun deleteDkg(sessionId: String) {
        if (snapshot.dkgSessions.remove(sessionId) != null) {
            persist()
        }
    }

    fun getFrost(sessionId: String): StoredFrostSession? = snapshot.frostSessions[sessionId]

    fun allFrost(): List<StoredFrostSession> = snapshot.frostSessions.values.toList()

    fun saveFrost(session: StoredFrostSession) {
        snapshot.frostSessions[session.id] = session
        persist()
    }

    fun deleteFrost(sessionId: String) {
        if (snapshot.frostSessions.remove(sessionId) != null) {
            persist()
        }
    }

    fun stashPendingDkg(sessionId: String, rumor: StoredPendingRumor): Boolean =
        stashPending(snapshot.pendingDkgBySession, sessionId, rumor)

    fun takePendingDkg(sessionId: String): List<StoredPendingRumor> =
        takePending(snapshot.pendingDkgBySession, sessionId)

    fun stashPendingFrost(sessionId: String, rumor: StoredPendingRumor): Boolean =
        stashPending(snapshot.pendingFrostBySession, sessionId, rumor)

    fun takePendingFrost(sessionId: String): List<StoredPendingRumor> =
        takePending(snapshot.pendingFrostBySession, sessionId)

    internal fun pendingDkgSessionCount(): Int = snapshot.pendingDkgBySession.size

    internal fun pendingFrostSessionCount(): Int = snapshot.pendingFrostBySession.size

    internal fun pendingDkgRumorCount(): Int = snapshot.pendingDkgBySession.values.sumOf { it.size }

    internal fun pendingFrostRumorCount(): Int = snapshot.pendingFrostBySession.values.sumOf { it.size }

    internal fun pendingTotalBytes(): Long = totalPendingBytes()

    private fun rumorByteSize(rumor: StoredPendingRumor): Int =
        rumor.eventJson.toByteArray(Charsets.UTF_8).size + rumor.chatRoomId.toByteArray(Charsets.UTF_8).size + 32

    private fun totalPendingBytes(): Long {
        var total = 0L
        snapshot.pendingDkgBySession.values.forEach { list -> list.forEach { total += rumorByteSize(it) } }
        snapshot.pendingFrostBySession.values.forEach { list -> list.forEach { total += rumorByteSize(it) } }
        return total
    }

    private fun pruneExpiredFromMap(
        map: MutableMap<String, MutableList<StoredPendingRumor>>,
        now: Long,
    ): Boolean {
        if (maxPendingAgeSeconds <= 0L) return false
        var changed = false
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val before = entry.value.size
            entry.value.removeAll { item ->
                val age = now - item.receivedAt
                item.receivedAt <= 0L || age > maxPendingAgeSeconds
            }
            if (entry.value.size != before) changed = true
            if (entry.value.isEmpty()) {
                iter.remove()
                changed = true
            }
        }
        return changed
    }

    private fun pruneExpiredPending(now: Long): Boolean {
        val prunedDkg = pruneExpiredFromMap(snapshot.pendingDkgBySession, now)
        val prunedFrost = pruneExpiredFromMap(snapshot.pendingFrostBySession, now)
        return prunedDkg || prunedFrost
    }

    private fun evictOldestPendingRumor(): Boolean {
        var oldestMap: MutableMap<String, MutableList<StoredPendingRumor>>? = null
        var oldestSessionKey: String? = null
        var oldestIndex = -1
        var oldestTimestamp = Long.MAX_VALUE

        for (map in listOf(snapshot.pendingDkgBySession, snapshot.pendingFrostBySession)) {
            for ((sid, list) in map) {
                for (i in list.indices) {
                    val ts = list[i].receivedAt
                    if (ts < oldestTimestamp) {
                        oldestTimestamp = ts
                        oldestMap = map
                        oldestSessionKey = sid
                        oldestIndex = i
                    }
                }
            }
        }
        if (oldestMap == null || oldestSessionKey == null || oldestIndex < 0) return false
        val list = oldestMap[oldestSessionKey] ?: return false
        list.removeAt(oldestIndex)
        if (list.isEmpty()) {
            oldestMap.remove(oldestSessionKey)
        }
        return true
    }

    private fun stashPending(
        targetMap: MutableMap<String, MutableList<StoredPendingRumor>>,
        sessionId: String,
        rawRumor: StoredPendingRumor,
    ): Boolean {
        val now = nowSeconds()
        val pruned = pruneExpiredPending(now)
        if (sessionId.isBlank() || sessionId.length > MAX_PENDING_SESSION_ID_LENGTH) {
            if (pruned) persist()
            return false
        }
        val stamped = if (rawRumor.receivedAt > 0L) rawRumor else rawRumor.copy(receivedAt = now)
        val rumorBytes = rumorByteSize(stamped)
        if (rumorBytes > maxPendingRumorBytes || rumorBytes > maxTotalPendingBytes) {
            if (pruned) persist()
            return false
        }
        val existingList = targetMap[sessionId]
        if (existingList != null && existingList.any { it.eventJson == stamped.eventJson }) {
            if (pruned) persist()
            return false
        }
        if (existingList == null && targetMap.size >= maxPendingSessions) {
            while (targetMap.size >= maxPendingSessions) {
                val oldestKey = targetMap.entries
                    .minByOrNull { (_, list) -> list.minOfOrNull { it.receivedAt } ?: Long.MIN_VALUE }
                    ?.key ?: break
                targetMap.remove(oldestKey)
            }
        }
        val list = targetMap.getOrPut(sessionId) { mutableListOf() }
        while (list.size >= maxPendingPerSession) {
            list.removeAt(0)
        }
        while (totalPendingBytes() + rumorBytes > maxTotalPendingBytes) {
            if (!evictOldestPendingRumor()) break
        }
        if (totalPendingBytes() + rumorBytes > maxTotalPendingBytes) {
            if (list.isEmpty()) targetMap.remove(sessionId)
            if (pruned) persist()
            return false
        }
        // Re-fetch in case eviction removed an empty bucket for sessionId.
        val bucket = targetMap.getOrPut(sessionId) { mutableListOf() }
        bucket += stamped
        persist()
        return true
    }

    private fun takePending(
        targetMap: MutableMap<String, MutableList<StoredPendingRumor>>,
        sessionId: String,
    ): List<StoredPendingRumor> {
        val pruned = pruneExpiredPending(nowSeconds())
        val removed = targetMap.remove(sessionId)
        if (removed != null || pruned) {
            persist()
        }
        return removed ?: emptyList()
    }

    companion object {
        internal const val CURRENT_SCHEMA_VERSION = 2
        const val MAX_PENDING_SESSION_ID_LENGTH = 128
        const val MAX_PENDING_SESSIONS = 32
        const val MAX_PENDING_PER_SESSION = 32
        const val MAX_PENDING_RUMOR_BYTES = 64 * 1024
        const val MAX_TOTAL_PENDING_BYTES = 512 * 1024
        const val MAX_PENDING_AGE_SECONDS = 3_600L
    }
}
