package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class StoredKeyPackageBundle(
    val eventId: String,
    val dTag: String,
    val keyPackageTlsHex: String,
    val initPrivateKeyHex: String,
    val encryptionPrivateKeyHex: String,
    val signaturePrivateKeyHex: String,
    val createdAt: Long,
    val consumed: Boolean = false,
    val signedEventJson: String? = null,
)

@Serializable
data class StoredRoomMapping(
    val routingId: String,
    val roomId: String,
    val isDm: Boolean,
    val relays: List<String> = emptyList(),
)

@Serializable
data class StoredOutboundPublish(
    val eventId: String,
    val eventJson: String,
    val relays: List<String>,
)

@Serializable
data class StoredApprovalPrompt(
    @SerialName("room_id") val roomId: String,
    @SerialName("agent_pubkey") val agentPubkey: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("prompt_event_id") val promptEventId: String,
    @SerialName("command_hash") val commandHash: String,
    val choices: List<String>,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("expires_at") val expiresAt: Long,
    val settled: Boolean = false,
    @SerialName("settled_by") val settledBy: String? = null,
    @SerialName("settled_choice") val settledChoice: String? = null,
    @SerialName("settled_event_id") val settledEventId: String? = null,
)

@Serializable
private data class PersistedBridgeIndex(
    val version: Int = 1,
    val groups: Map<String, String> = emptyMap(),
    val retainedEpochs: Map<String, List<String>> = emptyMap(),
    val senderRatchets: Map<String, String> = emptyMap(),
    val bundles: List<StoredKeyPackageBundle> = emptyList(),
    val rooms: Map<String, StoredRoomMapping> = emptyMap(),
    val processedEventIds: List<String> = emptyList(),
    val pendingPublishes: List<StoredOutboundPublish> = emptyList(),
    val approvalPrompts: List<StoredApprovalPrompt> = emptyList(),
    val pendingInboundDeliveries: List<BridgeInboundMessage> = emptyList(),
)

/**
 * Atomic file-backed [MlsGroupStateStore] and metadata store for one Giza agent profile.
 * Keeps mode 0700 directory / mode 0600 files so MLS state and KeyPackage secrets stay private.
 */
class BridgeMlsStateStore(
    private val stateDir: Path,
) : MlsGroupStateStore {

    private val logger = Logger.withTag("BridgeMlsStateStore")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val indexFile: Path = stateDir.resolve("bridge-state.json")
    private val outboxFile: Path = stateDir.resolve("inbound-outbox.json")
    private var state: PersistedBridgeIndex = loadIndex()
    private var pendingOutbox: List<BridgeInboundMessage> = loadOutbox()

    init {
        // Migrate any legacy inline pendingInboundDeliveries from bridge-state.json into the
        // dedicated inbound-outbox.json file so outbox drains do not rewrite full MLS state.
        if (state.pendingInboundDeliveries.isNotEmpty()) {
            val merged = LinkedHashMap<String, BridgeInboundMessage>()
            for (item in state.pendingInboundDeliveries) {
                merged[item.eventId.lowercase()] = item
            }
            for (item in pendingOutbox) {
                merged[item.eventId.lowercase()] = item
            }
            pendingOutbox = merged.values.toList()
            persistOutbox()
            state = state.copy(pendingInboundDeliveries = emptyList())
            persist()
        }
    }

    private fun loadIndex(): PersistedBridgeIndex {
        if (!Files.exists(indexFile)) return PersistedBridgeIndex()
        if (!Files.isRegularFile(indexFile)) {
            throw IllegalStateException("MLS state path is not a regular file: $indexFile")
        }
        return json.decodeFromString(Files.readString(indexFile))
    }

    private fun loadOutbox(): List<BridgeInboundMessage> {
        if (!Files.exists(outboxFile)) return emptyList()
        if (!Files.isRegularFile(outboxFile)) {
            throw IllegalStateException("Inbound outbox path is not a regular file: $outboxFile")
        }
        return json.decodeFromString(Files.readString(outboxFile))
    }

    private fun persist() {
        BridgeDurableFiles.atomicWriteDurable(
            dir = stateDir,
            target = indexFile,
            tmpPrefix = ".bridge-state.",
            content = json.encodeToString(state),
        )
    }

    private fun persistOutbox() {
        BridgeDurableFiles.atomicWriteDurable(
            dir = stateDir,
            target = outboxFile,
            tmpPrefix = ".inbound-outbox.",
            content = json.encodeToString(pendingOutbox),
        )
    }

    override suspend fun save(nostrGroupId: String, state: ByteArray) {
        this.state = this.state.copy(groups = this.state.groups + (nostrGroupId to state.toHexKey()))
        persist()
    }

    override suspend fun load(nostrGroupId: String): ByteArray? =
        state.groups[nostrGroupId]?.hexToByteArray()

    override suspend fun delete(nostrGroupId: String) {
        state = state.copy(
            groups = state.groups - nostrGroupId,
            retainedEpochs = state.retainedEpochs - nostrGroupId,
            senderRatchets = state.senderRatchets - nostrGroupId,
            rooms = state.rooms - nostrGroupId,
        )
        persist()
    }

    override suspend fun listGroups(): List<String> = state.groups.keys.toList()

    override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
        state = state.copy(
            retainedEpochs = state.retainedEpochs + (nostrGroupId to retainedSecrets.map { it.toHexKey() })
        )
        persist()
    }

    override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> =
        state.retainedEpochs[nostrGroupId].orEmpty().map { it.hexToByteArray() }

    override suspend fun saveSenderRatchet(nostrGroupId: String, ratchet: ByteArray): Boolean {
        if (nostrGroupId !in state.groups) return false
        state = state.copy(senderRatchets = state.senderRatchets + (nostrGroupId to ratchet.toHexKey()))
        persist()
        return true
    }

    override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? =
        state.senderRatchets[nostrGroupId]?.hexToByteArray()

    fun saveBundle(bundle: StoredKeyPackageBundle) {
        val updated = state.bundles.filterNot { it.eventId == bundle.eventId } + bundle
        state = state.copy(bundles = updated.takeLast(16))
        persist()
    }

    fun markBundleConsumed(eventId: String) {
        state = state.copy(
            bundles = state.bundles.map { if (it.eventId == eventId) it.copy(consumed = true) else it }
        )
        persist()
    }

    fun allBundles(): List<StoredKeyPackageBundle> = state.bundles

    fun unconsumedBundles(): List<StoredKeyPackageBundle> =
        state.bundles.filterNot { it.consumed }

    fun activeBundle(): StoredKeyPackageBundle? =
        state.bundles.lastOrNull { !it.consumed }

    fun saveRoomMapping(mapping: StoredRoomMapping) {
        state = state.copy(rooms = state.rooms + (mapping.routingId to mapping))
        persist()
    }

    fun roomByRoutingId(routingId: HexKey): StoredRoomMapping? = state.rooms[routingId]

    fun roomByRoomId(roomId: HexKey): StoredRoomMapping? =
        state.rooms.values.firstOrNull { it.roomId.equals(roomId, ignoreCase = true) }

    fun allRooms(): List<StoredRoomMapping> = state.rooms.values.toList()

    fun hasProcessedEvent(eventId: HexKey): Boolean = eventId in state.processedEventIds

    fun markEventProcessed(eventId: HexKey) {
        if (eventId in state.processedEventIds) return
        val next = (state.processedEventIds + eventId).takeLast(MAX_PROCESSED_EVENTS)
        state = state.copy(processedEventIds = next)
        persist()
    }

    fun enqueuePendingPublish(item: StoredOutboundPublish) {
        val updated = (state.pendingPublishes.filterNot { it.eventId == item.eventId } + item)
            .takeLast(MAX_PENDING_PUBLISHES)
        state = state.copy(pendingPublishes = updated)
        persist()
    }

    fun removePendingPublish(eventId: String) {
        if (state.pendingPublishes.none { it.eventId == eventId }) return
        state = state.copy(pendingPublishes = state.pendingPublishes.filterNot { it.eventId == eventId })
        persist()
    }

    fun pendingPublishes(): List<StoredOutboundPublish> = state.pendingPublishes

    /**
     * Persists [delivery] in the dedicated `inbound-outbox.json` file before marking [eventId]
     * processed in `bridge-state.json`, so an engine stop/reload, restart, or absent/stalled
     * subscriber never drops a settled approval decision or chat delivery.
     *
     * Explicit tiered retention policy:
     *  - Entries older than [MAX_PENDING_INBOUND_AGE_SECONDS] are expired with a warning log.
     *  - Settled approval replies (`approvalReply != null`) and ordinary chat deliveries are capped
     *    separately ([MAX_PENDING_APPROVAL_DELIVERIES] and [MAX_PENDING_CHAT_DELIVERIES]) so chat
     *    backlogs never evict pending approval decisions.
     *  - Any evicted entry is logged and removed from `processedEventIds` rather than silently
     *    discarded while keeping its processed mark.
     */
    fun recordInboundDelivery(
        eventId: HexKey,
        delivery: BridgeInboundMessage,
        nowEpochSec: Long = TimeUtils.now(),
    ) {
        val candidate = pendingOutbox.filterNot {
            it.eventId.equals(delivery.eventId, ignoreCase = true)
        } + delivery
        val (retained, evictedIds) = applyOutboxRetentionPolicy(candidate, nowEpochSec)

        pendingOutbox = retained
        persistOutbox()

        val evictedLower = evictedIds.mapTo(HashSet()) { it.lowercase() }
        val filteredProcessed = if (evictedLower.isEmpty()) {
            state.processedEventIds
        } else {
            state.processedEventIds.filterNot { it.lowercase() in evictedLower }
        }
        val nextProcessed = if (eventId.lowercase() in evictedLower || eventId in filteredProcessed) {
            filteredProcessed
        } else {
            (filteredProcessed + eventId).takeLast(MAX_PROCESSED_EVENTS)
        }
        if (nextProcessed != state.processedEventIds) {
            state = state.copy(processedEventIds = nextProcessed)
            persist()
        }
    }

    private fun applyOutboxRetentionPolicy(
        deliveries: List<BridgeInboundMessage>,
        nowEpochSec: Long,
    ): Pair<List<BridgeInboundMessage>, List<HexKey>> {
        val evicted = mutableListOf<HexKey>()
        val ageCutoff = nowEpochSec - MAX_PENDING_INBOUND_AGE_SECONDS
        val fresh = ArrayList<BridgeInboundMessage>(deliveries.size)
        var agedOutCount = 0
        for (item in deliveries) {
            if (ageCutoff > 0L && item.createdAt < ageCutoff) {
                evicted += item.eventId
                agedOutCount += 1
            } else {
                fresh += item
            }
        }
        if (agedOutCount > 0) {
            logger.w("Expired $agedOutCount undelivered inbound outbox item(s) older than ${MAX_PENDING_INBOUND_AGE_SECONDS}s")
        }

        val approvalKeepIds = fresh.asSequence()
            .filter { it.approvalReply != null }
            .toList()
            .takeLast(MAX_PENDING_APPROVAL_DELIVERIES)
            .mapTo(HashSet()) { it.eventId.lowercase() }
        val chatKeepIds = fresh.asSequence()
            .filter { it.approvalReply == null }
            .toList()
            .takeLast(MAX_PENDING_CHAT_DELIVERIES)
            .mapTo(HashSet()) { it.eventId.lowercase() }

        val retained = ArrayList<BridgeInboundMessage>(fresh.size)
        var droppedApprovals = 0
        var droppedChat = 0
        for (item in fresh) {
            val idLower = item.eventId.lowercase()
            val keep = if (item.approvalReply != null) idLower in approvalKeepIds else idLower in chatKeepIds
            if (keep) {
                retained += item
            } else {
                evicted += item.eventId
                if (item.approvalReply != null) droppedApprovals += 1 else droppedChat += 1
            }
        }
        if (droppedChat > 0 || droppedApprovals > 0) {
            logger.w(
                "Inbound outbox retention cap enforced: dropped $droppedChat chat and " +
                    "$droppedApprovals approval delivery(ies) (caps: chat=$MAX_PENDING_CHAT_DELIVERIES, " +
                    "approvals=$MAX_PENDING_APPROVAL_DELIVERIES)",
            )
        }
        return retained to evicted
    }

    fun pendingInboundDeliveries(): List<BridgeInboundMessage> = pendingOutbox

    fun removePendingInboundDelivery(eventId: HexKey) {
        removePendingInboundDeliveries(listOf(eventId))
    }

    fun removePendingInboundDeliveries(eventIds: Collection<HexKey>) {
        if (eventIds.isEmpty() || pendingOutbox.isEmpty()) return
        val targets = eventIds.mapTo(HashSet()) { it.lowercase() }
        val next = pendingOutbox.filterNot { it.eventId.lowercase() in targets }
        if (next.size == pendingOutbox.size) return
        pendingOutbox = next
        persistOutbox()
    }

    fun saveApprovalPrompt(prompt: StoredApprovalPrompt) {
        val updated = (state.approvalPrompts.filterNot {
            it.promptEventId.equals(prompt.promptEventId, ignoreCase = true)
        } + prompt).takeLast(MAX_APPROVAL_PROMPTS)
        state = state.copy(approvalPrompts = updated)
        persist()
    }

    fun approvalPrompts(): List<StoredApprovalPrompt> = state.approvalPrompts

    /**
     * Resolves a single unambiguous active approval prompt for [roomId] + [agentPubkey].
     * Requires at least one of [promptEventId] or [requestId], and returns null if zero or
     * multiple active prompts match (failing closed against cross-prompt ambiguity).
     */
    fun findActiveApprovalPrompt(
        roomId: HexKey,
        agentPubkey: HexKey,
        promptEventId: HexKey? = null,
        requestId: String? = null,
        nowEpochSec: Long,
    ): StoredApprovalPrompt? {
        if (promptEventId == null && requestId == null) return null
        val matches = state.approvalPrompts.filter { prompt ->
            !prompt.settled &&
                nowEpochSec < prompt.expiresAt &&
                prompt.roomId.equals(roomId, ignoreCase = true) &&
                prompt.agentPubkey.equals(agentPubkey, ignoreCase = true) &&
                (promptEventId == null || prompt.promptEventId.equals(promptEventId, ignoreCase = true)) &&
                (requestId == null || prompt.requestId == requestId)
        }
        return matches.singleOrNull()
    }

    /**
     * Atomically validates and settles a live persisted approval prompt once.
     * Caller MUST hold [BridgeProfileEngine.mutex].
     */
    fun trySettleApprovalPrompt(
        roomId: HexKey,
        agentPubkey: HexKey,
        requestId: String,
        promptEventId: HexKey,
        choice: String,
        deciderPubkey: HexKey,
        replyEventId: HexKey,
        nowEpochSec: Long,
        replyCreatedAt: Long,
    ): StoredApprovalPrompt? {
        val normalizedChoice = choice.trim().lowercase()
        val idx = state.approvalPrompts.indexOfFirst { prompt ->
            prompt.roomId.equals(roomId, ignoreCase = true) &&
                prompt.agentPubkey.equals(agentPubkey, ignoreCase = true) &&
                prompt.requestId == requestId &&
                prompt.promptEventId.equals(promptEventId, ignoreCase = true)
        }
        if (idx < 0) return null
        val prompt = state.approvalPrompts[idx]
        if (prompt.settled) return null
        if (normalizedChoice !in prompt.choices) return null
        if (nowEpochSec >= prompt.expiresAt || replyCreatedAt >= prompt.expiresAt) return null
        if (replyCreatedAt < prompt.createdAt - APPROVAL_CLOCK_SKEW_SECONDS) return null

        val settled = prompt.copy(
            settled = true,
            settledBy = deciderPubkey.lowercase(),
            settledChoice = normalizedChoice,
            settledEventId = replyEventId.lowercase(),
        )
        val updated = state.approvalPrompts.toMutableList()
        updated[idx] = settled
        state = state.copy(approvalPrompts = updated)
        persist()
        return settled
    }

    companion object {
        private const val MAX_PROCESSED_EVENTS = 4096
        private const val MAX_PENDING_PUBLISHES = 512
        internal const val MAX_PENDING_APPROVAL_DELIVERIES = 512
        internal const val MAX_PENDING_CHAT_DELIVERIES = 512
        internal const val MAX_PENDING_INBOUND_AGE_SECONDS = 7L * 24L * 3600L
        private const val MAX_APPROVAL_PROMPTS = 256
        private const val APPROVAL_CLOCK_SKEW_SECONDS = 300L
    }
}
