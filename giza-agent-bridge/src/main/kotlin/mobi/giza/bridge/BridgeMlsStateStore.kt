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
) {
    override fun toString(): String =
        "StoredKeyPackageBundle(eventId=${eventId.take(8)}…, dTag=$dTag, consumed=$consumed, privateKeys=<secret>)"
}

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
    @SerialName("approval_prompt") val approvalPrompt: StoredApprovalPrompt? = null,
    @SerialName("is_protocol_event") val isProtocolEvent: Boolean = false,
    @SerialName("history_message") val historyMessage: BridgeStoredMessage? = null,
)

/**
 * Thrown when the non-evicting durable outbound chat or protocol outbox is at capacity.
 * Treated by DKG/FROST engines as retryable backpressure rather than a terminal ceremony failure.
 */
class BridgeOutboundOutboxFullException(message: String) : IllegalStateException(message)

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

@Serializable
private data class PersistedInboundDeliveryState(
    val version: Int = 1,
    val processedEventIds: List<String> = emptyList(),
    val pendingInboundDeliveries: List<BridgeInboundMessage> = emptyList(),
    val approvalPrompts: List<StoredApprovalPrompt> = emptyList(),
)

/**
 * Atomic file-backed [MlsGroupStateStore] and metadata store for one Giza agent profile.
 * Keeps mode 0700 directory / mode 0600 files so MLS state and KeyPackage secrets stay private.
 *
 * Persists MLS cryptographic/room state in `bridge-state.json` and all inbound delivery /
 * deduplication / approval-settlement state (`processedEventIds`, `pendingInboundDeliveries`,
 * `approvalPrompts`) together in a single atomically-replaced `inbound-delivery-state.json`
 * file so outbox eviction, processed-event marks, and approval settlement are crash-atomic.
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
    private val deliveryStateFile: Path = stateDir.resolve("inbound-delivery-state.json")
    private val legacyOutboxFile: Path = stateDir.resolve("inbound-outbox.json")
    private var state: PersistedBridgeIndex = loadIndex()
    private var deliveryState: PersistedInboundDeliveryState = loadDeliveryState()
    private var stagedSenderRatchets: MutableMap<String, String>? = null

    internal var onDeliveryStateFileSynced: ((Path) -> Unit)? = null
    internal var onBridgeStateDirSynced: ((Path) -> Unit)? = null
    internal var bridgeStatePersistCount: Int = 0
        private set

    init {
        // Idempotent migration from legacy inline bridge-state.json fields and legacy
        // inbound-outbox.json into the single atomic inbound-delivery-state.json file.
        val hasLegacyOutbox = Files.isRegularFile(legacyOutboxFile)
        val hasLegacyIndexFields =
            state.processedEventIds.isNotEmpty() ||
                state.pendingInboundDeliveries.isNotEmpty() ||
                state.approvalPrompts.isNotEmpty()
        if (hasLegacyOutbox || hasLegacyIndexFields) {
            val legacyOutboxItems: List<BridgeInboundMessage> = if (hasLegacyOutbox) {
                json.decodeFromString(Files.readString(legacyOutboxFile))
            } else {
                emptyList()
            }
            val mergedProcessed = LinkedHashSet<String>().apply {
                addAll(state.processedEventIds)
                addAll(deliveryState.processedEventIds)
            }.toList().takeLast(MAX_PROCESSED_EVENTS)

            val mergedDeliveries = LinkedHashMap<String, BridgeInboundMessage>().apply {
                for (item in state.pendingInboundDeliveries) put(item.eventId.lowercase(), item)
                for (item in legacyOutboxItems) put(item.eventId.lowercase(), item)
                for (item in deliveryState.pendingInboundDeliveries) put(item.eventId.lowercase(), item)
            }.values.toList()

            val mergedPrompts = LinkedHashMap<String, StoredApprovalPrompt>().apply {
                for (p in state.approvalPrompts) put(p.promptEventId.lowercase(), p)
                for (p in deliveryState.approvalPrompts) put(p.promptEventId.lowercase(), p)
            }.values.toList()

            commitDeliveryState(
                PersistedInboundDeliveryState(
                    version = 1,
                    processedEventIds = mergedProcessed,
                    pendingInboundDeliveries = mergedDeliveries,
                    approvalPrompts = mergedPrompts,
                ),
            )
            if (hasLegacyIndexFields) {
                state = state.copy(
                    processedEventIds = emptyList(),
                    pendingInboundDeliveries = emptyList(),
                    approvalPrompts = emptyList(),
                )
                persist()
            }
            if (hasLegacyOutbox) {
                runCatching { Files.deleteIfExists(legacyOutboxFile) }
            }
        }
        reconcilePendingOutboundApprovalPrompts()
    }

    /**
     * Heals a crash between the atomic outbound `bridge-state.json` commit (which embeds
     * `StoredOutboundPublish.approvalPrompt`) and the subsequent `inbound-delivery-state.json`
     * write so a replayed approval prompt on restart always has a live [StoredApprovalPrompt]
     * available to settle replies.
     */
    private fun reconcilePendingOutboundApprovalPrompts() {
        val embeddedPrompts = state.pendingPublishes.mapNotNull { it.approvalPrompt }
        if (embeddedPrompts.isEmpty()) return
        val existingIds = deliveryState.approvalPrompts.mapTo(HashSet()) { it.promptEventId.lowercase() }
        val missing = embeddedPrompts.filter { it.promptEventId.lowercase() !in existingIds }
        if (missing.isEmpty()) return
        var merged = deliveryState.approvalPrompts
        for (prompt in missing) {
            merged = trimApprovalPrompts(merged + prompt, nowEpochSec = TimeUtils.now())
        }
        commitDeliveryState(deliveryState.copy(approvalPrompts = merged))
    }

    private fun loadIndex(): PersistedBridgeIndex {
        if (!Files.exists(indexFile)) return PersistedBridgeIndex()
        if (!Files.isRegularFile(indexFile)) {
            throw IllegalStateException("MLS state path is not a regular file: $indexFile")
        }
        return json.decodeFromString(Files.readString(indexFile))
    }

    private fun loadDeliveryState(): PersistedInboundDeliveryState {
        if (!Files.exists(deliveryStateFile)) return PersistedInboundDeliveryState()
        if (!Files.isRegularFile(deliveryStateFile)) {
            throw IllegalStateException("Inbound delivery state path is not a regular file: $deliveryStateFile")
        }
        return json.decodeFromString(Files.readString(deliveryStateFile))
    }

    private fun persist() {
        BridgeDurableFiles.atomicWriteDurable(
            dir = stateDir,
            target = indexFile,
            tmpPrefix = ".bridge-state.",
            content = json.encodeToString(state),
            onDirSynced = onBridgeStateDirSynced,
        )
        bridgeStatePersistCount += 1
    }

    private fun commitDeliveryState(nextState: PersistedInboundDeliveryState) {
        BridgeDurableFiles.atomicWriteDurable(
            dir = stateDir,
            target = deliveryStateFile,
            tmpPrefix = ".inbound-delivery-state.",
            content = json.encodeToString(nextState),
            onFileSynced = onDeliveryStateFileSynced,
        )
        deliveryState = nextState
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

    /**
     * Stages `MlsGroupStateStore.saveSenderRatchet` updates in memory during outbound MLS
     * encryption so the advanced sender ratchet, MLS group state, signed outbound event, and
     * optional approval prompt metadata are written to disk in ONE atomic commit.
     * Caller MUST hold [BridgeProfileEngine.mutex].
     */
    fun beginStagedOutboundRatchet() {
        stagedSenderRatchets = LinkedHashMap()
    }

    fun discardStagedOutboundRatchet() {
        stagedSenderRatchets = null
    }

    override suspend fun saveSenderRatchet(nostrGroupId: String, ratchet: ByteArray): Boolean {
        if (nostrGroupId !in state.groups) return false
        val staged = stagedSenderRatchets
        if (staged != null) {
            staged[nostrGroupId] = ratchet.toHexKey()
            return true
        }
        state = state.copy(senderRatchets = state.senderRatchets + (nostrGroupId to ratchet.toHexKey()))
        persist()
        return true
    }

    override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? =
        (stagedSenderRatchets?.get(nostrGroupId) ?: state.senderRatchets[nostrGroupId])?.hexToByteArray()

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

    fun hasProcessedEvent(eventId: HexKey): Boolean =
        deliveryState.processedEventIds.any { it.equals(eventId, ignoreCase = true) }

    fun markEventProcessed(eventId: HexKey) {
        if (hasProcessedEvent(eventId)) return
        val next = (deliveryState.processedEventIds + eventId).takeLast(MAX_PROCESSED_EVENTS)
        commitDeliveryState(deliveryState.copy(processedEventIds = next))
    }

    /**
     * Crash-atomically commits any staged sender ratchet, updated MLS group state, and the exact
     * signed [StoredOutboundPublish] (including optional embedded approval prompt recovery
     * metadata) in ONE single durable write to `bridge-state.json`.
     *
     * Never silently evicts existing pending publishes; callers enforce ingress backpressure via
     * [pendingChatPublishCount] / [pendingProtocolPublishCount] BEFORE encrypting.
     */
    fun saveGroupStateAndEnqueuePendingPublish(
        nostrGroupId: String,
        groupState: ByteArray?,
        item: StoredOutboundPublish,
    ) {
        val staged = stagedSenderRatchets
        val updatedRatchets = if (!staged.isNullOrEmpty()) {
            state.senderRatchets + staged
        } else {
            state.senderRatchets
        }
        val updatedGroups = if (groupState != null) {
            state.groups + (nostrGroupId to groupState.toHexKey())
        } else {
            state.groups
        }
        val updatedPending = state.pendingPublishes.filterNot { it.eventId == item.eventId } + item
        val prevState = state
        state = state.copy(
            groups = updatedGroups,
            senderRatchets = updatedRatchets,
            pendingPublishes = updatedPending,
        )
        try {
            persist()
            stagedSenderRatchets = null
        } catch (err: Throwable) {
            // If atomic rename had not completed, restore in-memory snapshot; if rename succeeded
            // (e.g., crash simulated in onDirSynced), disk already reflects the new state.
            if (!Files.exists(indexFile) || runCatching { loadIndex() }.getOrNull() != state) {
                state = prevState
            } else {
                stagedSenderRatchets = null
            }
            throw err
        }
    }

    fun enqueuePendingPublish(item: StoredOutboundPublish) {
        enqueuePendingPublishes(listOf(item))
    }

    /**
     * Atomically enqueues an entire batch of outbound publishes (for example all distinct
     * recipients of a NIP-17 DKG/FROST broadcast or all verified public events of a completed
     * FROST session) in ONE durable write to `bridge-state.json`.
     */
    fun enqueuePendingPublishes(items: List<StoredOutboundPublish>) {
        if (items.isEmpty()) return
        val incomingIds = items.mapTo(HashSet()) { it.eventId }
        val updated = state.pendingPublishes.filterNot { it.eventId in incomingIds } + items
        state = state.copy(pendingPublishes = updated)
        persist()
    }

    fun pendingChatPublishCount(): Int =
        state.pendingPublishes.count { !isEffectiveProtocolEvent(it) }

    fun pendingProtocolPublishCount(): Int =
        state.pendingPublishes.count { isEffectiveProtocolEvent(it) }

    internal fun isEffectiveProtocolEvent(item: StoredOutboundPublish): Boolean {
        if (item.isProtocolEvent) return true
        // Legacy pre-upgrade rows lacked `is_protocol_event`; classify unambiguous protocol kinds.
        val kind = com.vitorpamplona.quartz.nip01Core.core.Event.fromJsonOrNull(item.eventJson)?.kind
            ?: return false
        return kind == com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent.KIND ||
            kind in BridgeFrostProtocol.PUBLIC_PUBLISH_KINDS ||
            kind == BridgePrReviewAttestation.KIND
    }

    fun updatePendingPublishRelays(eventId: String, remainingRelays: List<String>) {
        val distinctRelays = remainingRelays.distinct()
        if (distinctRelays.isEmpty()) {
            removePendingPublish(eventId)
            return
        }
        var found = false
        val updated = state.pendingPublishes.map { existing ->
            if (existing.eventId == eventId) {
                found = true
                existing.copy(relays = distinctRelays)
            } else {
                existing
            }
        }
        if (!found) return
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
     * Atomically records [delivery] and updates `processedEventIds` inside the single durable
     * `inbound-delivery-state.json` file so an engine stop/reload, crash, restart, or absent/stalled
     * subscriber never drops a delivery or splits eviction from processed-event marks.
     *
     * Explicit tiered retention policy:
     *  - Pending settled approvals (`approvalReply != null`) are NEVER evicted (they are bounded
     *    at ingress via [BridgeProfileEngine.sendMessageWithReceipt] before prompt creation).
     *  - Ordinary chat deliveries (`approvalReply == null`) older than [MAX_PENDING_INBOUND_AGE_SECONDS]
     *    are expired and capped to [MAX_PENDING_CHAT_DELIVERIES] newest entries; any evicted IDs are
     *    logged and stripped from `processedEventIds` in the exact same atomic write.
     */
    fun recordInboundDelivery(
        eventId: HexKey,
        delivery: BridgeInboundMessage,
        nowEpochSec: Long = TimeUtils.now(),
    ) {
        val candidate = deliveryState.pendingInboundDeliveries.filterNot {
            it.eventId.equals(delivery.eventId, ignoreCase = true)
        } + delivery
        val (retained, evictedIds) = applyOutboxRetentionPolicy(candidate, nowEpochSec)
        val nextProcessed = updateProcessedEventIds(deliveryState.processedEventIds, eventId, evictedIds)
        commitDeliveryState(
            deliveryState.copy(
                processedEventIds = nextProcessed,
                pendingInboundDeliveries = retained,
            ),
        )
    }

    private fun updateProcessedEventIds(
        existing: List<String>,
        eventId: HexKey,
        evictedIds: List<HexKey>,
    ): List<String> {
        val evictedLower = evictedIds.mapTo(HashSet()) { it.lowercase() }
        val filtered = if (evictedLower.isEmpty()) {
            existing
        } else {
            existing.filterNot { it.lowercase() in evictedLower }
        }
        val eventIdLower = eventId.lowercase()
        return if (eventIdLower in evictedLower || filtered.any { it.equals(eventId, ignoreCase = true) }) {
            filtered
        } else {
            (filtered + eventId).takeLast(MAX_PROCESSED_EVENTS)
        }
    }

    private fun applyOutboxRetentionPolicy(
        deliveries: List<BridgeInboundMessage>,
        nowEpochSec: Long,
    ): Pair<List<BridgeInboundMessage>, List<HexKey>> {
        val evicted = mutableListOf<HexKey>()
        val ageCutoff = nowEpochSec - MAX_PENDING_INBOUND_AGE_SECONDS
        val fresh = ArrayList<BridgeInboundMessage>(deliveries.size)
        var agedOutChat = 0
        for (item in deliveries) {
            // Undelivered settled approvals are bounded at ingress and never evicted by age or cap.
            if (item.approvalReply == null && ageCutoff > 0L && item.createdAt < ageCutoff) {
                evicted += item.eventId
                agedOutChat += 1
            } else {
                fresh += item
            }
        }
        if (agedOutChat > 0) {
            logger.w("Expired $agedOutChat undelivered chat outbox item(s) older than ${MAX_PENDING_INBOUND_AGE_SECONDS}s")
        }

        val chatKeepIds = fresh.asSequence()
            .filter { it.approvalReply == null }
            .toList()
            .takeLast(MAX_PENDING_CHAT_DELIVERIES)
            .mapTo(HashSet()) { it.eventId.lowercase() }

        val retained = ArrayList<BridgeInboundMessage>(fresh.size)
        var droppedChat = 0
        for (item in fresh) {
            val keep = item.approvalReply != null || item.eventId.lowercase() in chatKeepIds
            if (keep) {
                retained += item
            } else {
                evicted += item.eventId
                droppedChat += 1
            }
        }
        if (droppedChat > 0) {
            logger.w(
                "Inbound chat outbox retention cap enforced: dropped $droppedChat chat delivery(ies) " +
                    "(cap=$MAX_PENDING_CHAT_DELIVERIES; pending approvals preserved)",
            )
        }
        return retained to evicted
    }

    fun pendingInboundDeliveries(): List<BridgeInboundMessage> = deliveryState.pendingInboundDeliveries

    fun pendingApprovalDeliveryCount(): Int =
        deliveryState.pendingInboundDeliveries.count { it.approvalReply != null }

    fun activeApprovalPromptCount(nowEpochSec: Long = TimeUtils.now()): Int =
        deliveryState.approvalPrompts.count { !it.settled && nowEpochSec < it.expiresAt }

    fun removePendingInboundDelivery(eventId: HexKey) {
        removePendingInboundDeliveries(listOf(eventId))
    }

    fun removePendingInboundDeliveries(eventIds: Collection<HexKey>) {
        if (eventIds.isEmpty() || deliveryState.pendingInboundDeliveries.isEmpty()) return
        val targets = eventIds.mapTo(HashSet()) { it.lowercase() }
        val next = deliveryState.pendingInboundDeliveries.filterNot { it.eventId.lowercase() in targets }
        if (next.size == deliveryState.pendingInboundDeliveries.size) return
        commitDeliveryState(deliveryState.copy(pendingInboundDeliveries = next))
    }

    private fun trimApprovalPrompts(
        prompts: List<StoredApprovalPrompt>,
        nowEpochSec: Long,
    ): List<StoredApprovalPrompt> {
        if (prompts.size <= MAX_APPROVAL_PROMPTS) return prompts
        // Preserve all live unsettled prompts; drop oldest settled/expired prompts first.
        val liveIds = prompts.asSequence()
            .filter { !it.settled && nowEpochSec < it.expiresAt }
            .mapTo(HashSet()) { it.promptEventId.lowercase() }
        val historicalKeepBudget = (MAX_APPROVAL_PROMPTS - liveIds.size).coerceAtLeast(0)
        val historicalKeepIds = prompts.asSequence()
            .filter { it.promptEventId.lowercase() !in liveIds }
            .toList()
            .takeLast(historicalKeepBudget)
            .mapTo(HashSet()) { it.promptEventId.lowercase() }
        return prompts.filter {
            val id = it.promptEventId.lowercase()
            id in liveIds || id in historicalKeepIds
        }
    }

    fun saveApprovalPrompt(prompt: StoredApprovalPrompt, nowEpochSec: Long = TimeUtils.now()) {
        val withoutDup = deliveryState.approvalPrompts.filterNot {
            it.promptEventId.equals(prompt.promptEventId, ignoreCase = true)
        } + prompt
        val trimmed = trimApprovalPrompts(withoutDup, nowEpochSec)
        commitDeliveryState(deliveryState.copy(approvalPrompts = trimmed))
    }

    /**
     * Ensures [prompt] is durably persisted in `inbound-delivery-state.json` without overwriting
     * an already-present (settled or live) prompt with the same `promptEventId`. Used both during
     * startup reconciliation and immediately before replaying a pending outbound approval event so
     * an in-process flush can never publish/delete the recovery copy before the live prompt exists.
     */
    fun ensureApprovalPromptPersisted(
        prompt: StoredApprovalPrompt,
        nowEpochSec: Long = TimeUtils.now(),
    ) {
        if (deliveryState.approvalPrompts.any { it.promptEventId.equals(prompt.promptEventId, ignoreCase = true) }) {
            return
        }
        saveApprovalPrompt(prompt, nowEpochSec = nowEpochSec)
    }

    fun approvalPrompts(): List<StoredApprovalPrompt> = deliveryState.approvalPrompts

    /**
     * Removes a newly-created, still-unsettled approval prompt after a definitive pre-publish
     * cancellation/stop or relay rejection so unpublished prompts cannot consume approval ingress
     * capacity. Never removes an already-settled prompt.
     */
    fun removeUnsettledApprovalPrompt(promptEventId: HexKey): Boolean {
        val next = deliveryState.approvalPrompts.filterNot { prompt ->
            !prompt.settled && prompt.promptEventId.equals(promptEventId, ignoreCase = true)
        }
        if (next.size == deliveryState.approvalPrompts.size) return false
        commitDeliveryState(deliveryState.copy(approvalPrompts = next))
        return true
    }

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
        val matches = deliveryState.approvalPrompts.filter { prompt ->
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
     * Atomically validates and settles a live persisted approval prompt, appends its verified
     * [BridgeInboundMessage] to the non-evicting approval outbox, and marks [replyEventId]
     * processed in ONE single durable write to `inbound-delivery-state.json`.
     * Caller MUST hold [BridgeProfileEngine.mutex].
     */
    fun trySettleAndRecordApprovalDelivery(
        roomId: HexKey,
        agentPubkey: HexKey,
        requestId: String,
        promptEventId: HexKey,
        choice: String,
        deciderPubkey: HexKey,
        replyEventId: HexKey,
        nowEpochSec: Long,
        replyCreatedAt: Long,
        buildDelivery: (StoredApprovalPrompt) -> BridgeInboundMessage,
    ): StoredApprovalPrompt? {
        val normalizedChoice = choice.trim().lowercase()
        val idx = deliveryState.approvalPrompts.indexOfFirst { prompt ->
            prompt.roomId.equals(roomId, ignoreCase = true) &&
                prompt.agentPubkey.equals(agentPubkey, ignoreCase = true) &&
                prompt.requestId == requestId &&
                prompt.promptEventId.equals(promptEventId, ignoreCase = true)
        }
        if (idx < 0) return null
        val prompt = deliveryState.approvalPrompts[idx]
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
        val updatedPrompts = deliveryState.approvalPrompts.toMutableList()
        updatedPrompts[idx] = settled

        val delivery = buildDelivery(settled)
        val candidateOutbox = deliveryState.pendingInboundDeliveries.filterNot {
            it.eventId.equals(delivery.eventId, ignoreCase = true)
        } + delivery
        val (retainedOutbox, evictedIds) = applyOutboxRetentionPolicy(candidateOutbox, nowEpochSec)
        val nextProcessed = updateProcessedEventIds(deliveryState.processedEventIds, replyEventId, evictedIds)

        commitDeliveryState(
            deliveryState.copy(
                approvalPrompts = updatedPrompts,
                pendingInboundDeliveries = retainedOutbox,
                processedEventIds = nextProcessed,
            ),
        )
        return settled
    }

    companion object {
        private const val MAX_PROCESSED_EVENTS = 4096
        internal const val MAX_PENDING_OUTBOUND_CHAT = 512
        internal const val MAX_PENDING_OUTBOUND_PROTOCOL = 512
        internal const val MAX_PENDING_APPROVAL_DELIVERIES = 512
        internal const val MAX_PENDING_CHAT_DELIVERIES = 512
        internal const val MAX_PENDING_INBOUND_AGE_SECONDS = 7L * 24L * 3600L
        private const val MAX_APPROVAL_PROMPTS = 512
        private const val APPROVAL_CLOCK_SKEW_SECONDS = 300L
    }
}
