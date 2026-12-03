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
) {
    /** 0-based ChillDKG / FROST participant ID map keyed by lowercase Nostr pubkey. */
    fun participantIds(): Map<String, Int> {
        if (hostKeys.size < participants.size) return emptyMap()
        val ordered = hostKeys.entries.sortedBy { it.value.lowercase() }
        return ordered.mapIndexed { idx, entry -> entry.key.lowercase() to idx }.toMap()
    }
}

@Serializable
data class StoredFrostItem(
    @SerialName("event_id") val eventId: String,
    @SerialName("unsigned_event_json") val unsignedEventJson: String,
    @SerialName("nonce_random") val nonceRandom: String,
    @SerialName("aggregated_nonce") val aggregatedNonce: String? = null,
    val signature: String? = null,
)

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
) {
    fun declinesThatAbandon(): Int = (participantCount - threshold) + 1
}

@Serializable
data class StoredPendingRumor(
    val transport: BridgeFrostTransportKind,
    @SerialName("chat_room_id") val chatRoomId: String,
    @SerialName("event_json") val eventJson: String,
)

@Serializable
private data class BridgeFrostSnapshot(
    val dkgSessions: MutableMap<String, StoredDkgSession> = LinkedHashMap(),
    val frostSessions: MutableMap<String, StoredFrostSession> = LinkedHashMap(),
    val pendingDkgBySession: MutableMap<String, MutableList<StoredPendingRumor>> = LinkedHashMap(),
    val pendingFrostBySession: MutableMap<String, MutableList<StoredPendingRumor>> = LinkedHashMap(),
)

/**
 * Atomic, profile-scoped `0600` persistence for ChillDKG key shares and FROST signing sessions.
 */
class BridgeFrostStore(private val stateDir: Path) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val file: Path = stateDir.resolve("frost-state.json")
    private var snapshot: BridgeFrostSnapshot = loadFromDisk()

    private fun loadFromDisk(): BridgeFrostSnapshot {
        if (!Files.exists(file)) return BridgeFrostSnapshot()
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
        Files.createDirectories(stateDir)
        runCatching {
            Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwx------"))
        }
        val tmp = Files.createTempFile(stateDir, ".frost-state.", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(snapshot))
            runCatching {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (err: Exception) {
            runCatching { Files.deleteIfExists(tmp) }
            throw err
        }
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

    fun getFrost(sessionId: String): StoredFrostSession? = snapshot.frostSessions[sessionId]

    fun allFrost(): List<StoredFrostSession> = snapshot.frostSessions.values.toList()

    fun saveFrost(session: StoredFrostSession) {
        snapshot.frostSessions[session.id] = session
        persist()
    }

    fun stashPendingDkg(sessionId: String, rumor: StoredPendingRumor) {
        val list = snapshot.pendingDkgBySession.getOrPut(sessionId) { mutableListOf() }
        if (list.none { it.eventJson == rumor.eventJson }) {
            list += rumor
            persist()
        }
    }

    fun takePendingDkg(sessionId: String): List<StoredPendingRumor> {
        val removed = snapshot.pendingDkgBySession.remove(sessionId) ?: return emptyList()
        persist()
        return removed
    }

    fun stashPendingFrost(sessionId: String, rumor: StoredPendingRumor) {
        val list = snapshot.pendingFrostBySession.getOrPut(sessionId) { mutableListOf() }
        if (list.none { it.eventJson == rumor.eventJson }) {
            list += rumor
            persist()
        }
    }

    fun takePendingFrost(sessionId: String): List<StoredPendingRumor> {
        val removed = snapshot.pendingFrostBySession.remove(sessionId) ?: return emptyList()
        persist()
        return removed
    }
}
