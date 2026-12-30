package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.utils.TimeUtils
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.extensions.parseEventQuietlyOrNull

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
    @SerialName("owner_pubkey") val ownerPubkey: String? = null,
) {
    /**
     * Verifies that this persisted bundle belongs strictly to [expectedPubkeyHex]:
     * - explicit `ownerPubkey` (when recorded) must match;
     * - any embedded `signedEventJson` must parse as a validly signed `kind:30443` event authored
     *   by [expectedPubkeyHex];
     * - the decoded MLS KeyPackage Basic credential identity must match [expectedPubkeyHex].
     */
    fun matchesOwner(expectedPubkeyHex: HexKey): Boolean {
        val expected = expectedPubkeyHex.trim().lowercase()
        if (expected.isEmpty()) return false
        if (ownerPubkey != null && !ownerPubkey.equals(expected, ignoreCase = true)) {
            return false
        }
        if (signedEventJson != null) {
            val ev = parseEventQuietlyOrNull(signedEventJson) ?: return false
            if (ev.kind != KeyPackageEvent.KIND) return false
            if (!ev.pubKey.equals(expected, ignoreCase = true)) return false
            if (!ev.verify()) return false
        }
        val credentialOwner = extractMlsCredentialPubkeyHex() ?: return false
        return credentialOwner.equals(expected, ignoreCase = true)
    }

    internal fun extractMlsCredentialPubkeyHex(): String? {
        val kp = runCatching { KeyPackageUtils.decodeKeyPackage(keyPackageTlsHex.hexToByteArray()) }
            .getOrNull() ?: return null
        val basic = kp.leafNode.credential as? Credential.Basic ?: return null
        val bytes = basic.identity
        return when (bytes.size) {
            32 -> bytes.toHexKey().lowercase()
            64 -> bytes.decodeToString().lowercase().takeIf { HEX_64_REGEX.matches(it) }
            else -> null
        }
    }

    internal fun inferredOwnerPubkey(): String? {
        ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { return it }
        signedEventJson?.let { raw ->
            parseEventQuietlyOrNull(raw)?.pubKey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return extractMlsCredentialPubkeyHex()
    }

    override fun toString(): String =
        "StoredKeyPackageBundle(eventId=${eventId.take(8)}…, dTag=$dTag, consumed=$consumed, privateKeys=<secret>)"

    companion object {
        private val HEX_64_REGEX = Regex("^[0-9a-f]{64}$")
    }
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
    @SerialName("ceremony_dkg_id") val ceremonyDkgSessionId: String? = null,
    @SerialName("ceremony_frost_id") val ceremonyFrostSessionId: String? = null,
    @SerialName("outbound_schema_version") val outboundSchemaVersion: Int = OUTBOUND_SCHEMA_VERSION_LEGACY,
) {
    companion object {
        const val OUTBOUND_SCHEMA_VERSION_LEGACY: Int = 0
        const val OUTBOUND_SCHEMA_VERSION_CLASSIFIED: Int = 2
    }
}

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
data class StoredPendingLeafRefresh(
    @SerialName("routing_id") val routingId: String,
    @SerialName("room_id") val roomId: String,
    @SerialName("source_epoch") val sourceEpoch: Long,
    @SerialName("outer_event_id") val outerEventId: String,
    @SerialName("outer_event_json") val outerEventJson: String,
    @SerialName("inner_commit_event_id") val innerCommitEventId: String,
    @SerialName("framed_commit_hex") val framedCommitHex: String,
    @SerialName("prior_state_hex") val priorStateHex: String,
    @SerialName("pending_state_hex") val pendingStateHex: String,
) {
    override fun toString(): String =
        "StoredPendingLeafRefresh(routingId=${routingId.take(8)}…, roomId=${roomId.take(8)}…, " +
            "sourceEpoch=$sourceEpoch, outerEventId=${outerEventId.take(8)}…, state=<secret>)"
}

@Serializable
private data class PersistedBridgeIndex(
    val version: Int = 1,
    @SerialName("owner_pubkey") val ownerPubkey: String? = null,
    val groups: Map<String, String> = emptyMap(),
    val retainedEpochs: Map<String, List<String>> = emptyMap(),
    val senderRatchets: Map<String, String> = emptyMap(),
    val bundles: List<StoredKeyPackageBundle> = emptyList(),
    val rooms: Map<String, StoredRoomMapping> = emptyMap(),
    val processedEventIds: List<String> = emptyList(),
    val pendingPublishes: List<StoredOutboundPublish> = emptyList(),
    val approvalPrompts: List<StoredApprovalPrompt> = emptyList(),
    val pendingInboundDeliveries: List<BridgeInboundMessage> = emptyList(),
    @SerialName("pending_leaf_refreshes") val pendingLeafRefreshes: Map<String, StoredPendingLeafRefresh> = emptyMap(),
    @SerialName("convergence_windows") val convergenceWindows: Map<String, String> = emptyMap(),
)

@Serializable
private data class PersistedInboundDeliveryState(
    val version: Int = 1,
    @SerialName("owner_pubkey") val ownerPubkey: String? = null,
    val processedEventIds: List<String> = emptyList(),
    val pendingInboundDeliveries: List<BridgeInboundMessage> = emptyList(),
    val approvalPrompts: List<StoredApprovalPrompt> = emptyList(),
    @SerialName("settled_approval_tombstones") val settledApprovalTombstones: Map<String, Long> = emptyMap(),
)

/**
 * Atomic file-backed [MlsGroupStateStore] and metadata store for one Giza agent profile.
 * Keeps mode 0700 directory / mode 0600 files so MLS state and KeyPackage secrets stay private.
 *
 * Persists MLS cryptographic/room state in `bridge-state.json` and all inbound delivery /
 * deduplication / approval-settlement state (`processedEventIds`, `pendingInboundDeliveries`,
 * `approvalPrompts`, `settledApprovalTombstones`) together in a single atomically-replaced
 * `inbound-delivery-state.json` file so outbox eviction, processed-event marks, and approval
 * settlement (including tombstones surviving prompt-history eviction) are crash-atomic.
 */
class BridgeMlsStateStore(
    private val stateDir: Path,
    ownerPubkey: HexKey? = null,
    private val quarantineSiblingStateFiles: List<Path> = emptyList(),
    onQuarantineProgressForTest: ((stage: String, movedCount: Int) -> Unit)? = null,
    private val onBeforeClearLegacyEmbeddedPromptsForTest: (() -> Unit)? = null,
    private val onBeforeLegacyPromptRemovalForTest: (() -> Unit)? = null,
) : MlsGroupStateStore {

    private val normalizedOwnerPubkey: String? = ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    private val logger = Logger.withTag("BridgeMlsStateStore")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val indexFile: Path = stateDir.resolve("bridge-state.json")
    private val deliveryStateFile: Path = stateDir.resolve("inbound-delivery-state.json")
    private val legacyOutboxFile: Path = stateDir.resolve("inbound-outbox.json")
    private var state: PersistedBridgeIndex
    private var deliveryState: PersistedInboundDeliveryState
    private var stagedSenderRatchets: MutableMap<String, String>? = null

    internal var onDeliveryStateFileSynced: ((Path) -> Unit)? = null
    internal var onBridgeStateDirSynced: ((Path) -> Unit)? = null
    internal var bridgeStatePersistCount: Int = 0
        private set
    internal var quarantinedIdentityDir: Path? = null
        private set

    init {
        // 1. Crash-resumable quarantine recovery MUST run BEFORE reading or migrating any state
        //    files so an interrupted key-rotation move can never leave an orphaned legacy file
        //    (such as `inbound-outbox.json`) to be imported under the replacement identity.
        val resumedQuarantine = BridgeDurableFiles.resumeQuarantineIfPresent(
            stateDir = stateDir,
            onProgressForTest = onQuarantineProgressForTest,
        )
        if (resumedQuarantine != null) {
            quarantinedIdentityDir = resumedQuarantine
            logger.w("Resumed interrupted identity quarantine in $stateDir -> $resumedQuarantine")
        }

        state = loadIndex()
        deliveryState = loadDeliveryState()

        val hadIndexFile = Files.exists(indexFile)
        val hadDeliveryFile = Files.exists(deliveryStateFile)
        val hadLegacyOutboxFile = Files.isRegularFile(legacyOutboxFile)
        var quarantined = resumedQuarantine != null
        if (normalizedOwnerPubkey != null) {
            val quarantineTag = evaluateIdentityQuarantineTag(
                expectedOwner = normalizedOwnerPubkey,
                hadLegacyOutboxFile = hadLegacyOutboxFile,
            )
            if (quarantineTag != null) {
                logger.w(
                    "Quarantining mismatched or unproven legacy state in $stateDir " +
                        "(reason=$quarantineTag, current=${normalizedOwnerPubkey.take(8)}…)",
                )
                val toQuarantine = LinkedHashSet<Path>().apply {
                    add(indexFile)
                    add(deliveryStateFile)
                    add(legacyOutboxFile)
                    addAll(quarantineSiblingStateFiles)
                }.toList()
                quarantinedIdentityDir = BridgeDurableFiles.quarantineFilesCrashSafe(
                    stateDir = stateDir,
                    targetOwnerPubkey = normalizedOwnerPubkey,
                    previousOwnerTag = quarantineTag,
                    files = toQuarantine,
                    onProgressForTest = onQuarantineProgressForTest,
                ) ?: quarantinedIdentityDir
                state = PersistedBridgeIndex(ownerPubkey = normalizedOwnerPubkey)
                deliveryState = PersistedInboundDeliveryState(ownerPubkey = normalizedOwnerPubkey)
                persist()
                commitDeliveryState(deliveryState)
                quarantined = true
            } else {
                if (state.ownerPubkey == null) {
                    state = state.copy(ownerPubkey = normalizedOwnerPubkey)
                    if (hadIndexFile) persist()
                }
                if (deliveryState.ownerPubkey == null) {
                    val stamped = deliveryState.copy(ownerPubkey = normalizedOwnerPubkey)
                    if (hadDeliveryFile) {
                        commitDeliveryState(stamped)
                    } else {
                        deliveryState = stamped
                    }
                }
            }
        }

        // Idempotent migration from legacy inline bridge-state.json fields and legacy
        // inbound-outbox.json into the single atomic inbound-delivery-state.json file.
        val hasLegacyOutbox = !quarantined && Files.isRegularFile(legacyOutboxFile)
        val hasLegacyIndexFields = !quarantined && (
            state.processedEventIds.isNotEmpty() ||
                state.pendingInboundDeliveries.isNotEmpty() ||
                state.approvalPrompts.isNotEmpty()
            )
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
                for (p in state.approvalPrompts) {
                    val clamped = clampPromptExpiry(p)
                    put(clamped.promptEventId.lowercase(), clamped)
                }
                for (p in deliveryState.approvalPrompts) {
                    val clamped = clampPromptExpiry(p)
                    put(clamped.promptEventId.lowercase(), clamped)
                }
            }.values.toList()

            val embeddedExpiryByPromptId = state.pendingPublishes
                .mapNotNull { it.approvalPrompt }
                .associate { it.promptEventId.lowercase() to it.expiresAt }
            val promptExpiryById = mergedPrompts.associate { it.promptEventId.lowercase() to it.expiresAt }
            val initNow = TimeUtils.now()
            val mergedTombstones = LinkedHashMap(deliveryState.settledApprovalTombstones).apply {
                for (p in mergedPrompts) {
                    if (p.settled) {
                        putIfAbsent(
                            p.promptEventId.lowercase(),
                            boundedTombstoneExpiry(p.expiresAt, p.createdAt, initNow),
                        )
                    }
                }
                for (delivery in mergedDeliveries) {
                    val promptId = delivery.approvalReply?.promptEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                        ?: continue
                    val rawExpiry = promptExpiryById[promptId] ?: embeddedExpiryByPromptId[promptId]
                    val expiresAt = boundedTombstoneExpiry(rawExpiry, delivery.createdAt, initNow)
                    putIfAbsent(promptId, expiresAt)
                }
            }

            commitDeliveryState(
                PersistedInboundDeliveryState(
                    version = 1,
                    ownerPubkey = normalizedOwnerPubkey ?: deliveryState.ownerPubkey,
                    processedEventIds = mergedProcessed,
                    pendingInboundDeliveries = mergedDeliveries,
                    approvalPrompts = mergedPrompts,
                    settledApprovalTombstones = mergedTombstones,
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
        val clampedExisting = deliveryState.approvalPrompts.map(::clampPromptExpiry)
        if (clampedExisting != deliveryState.approvalPrompts) {
            commitDeliveryState(deliveryState.copy(approvalPrompts = clampedExisting))
        }
        backfillSettledApprovalTombstones()
        reconcilePendingOutboundApprovalPrompts()
        val startupNow = TimeUtils.now()
        purgeExpiredOutboundHistory(startupNow)
        purgeExpiredInboundDeliveries(startupNow)
        prunePersistedApprovalTombstones(startupNow)
    }

    private fun extractGroupOwnerPubkeyHex(encodedGroupStateHex: String): String? {
        val decoded = runCatching { MlsGroupState.decodeTls(encodedGroupStateHex.hexToByteArray()) }
            .getOrNull() ?: return null
        val group = runCatching { MlsGroup.restore(decoded, MarmotGroupPolicy) }
            .getOrNull() ?: return null
        return group.memberIdentityHex(decoded.myLeafIndex)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    }

    private fun hasAnyPersistedLegacyData(hadLegacyOutboxFile: Boolean): Boolean =
        hadLegacyOutboxFile ||
            state.groups.isNotEmpty() ||
            state.retainedEpochs.isNotEmpty() ||
            state.senderRatchets.isNotEmpty() ||
            state.bundles.isNotEmpty() ||
            state.rooms.isNotEmpty() ||
            state.pendingPublishes.isNotEmpty() ||
            state.processedEventIds.isNotEmpty() ||
            state.pendingInboundDeliveries.isNotEmpty() ||
            state.approvalPrompts.isNotEmpty() ||
            deliveryState.processedEventIds.isNotEmpty() ||
            deliveryState.pendingInboundDeliveries.isNotEmpty() ||
            deliveryState.approvalPrompts.isNotEmpty() ||
            deliveryState.settledApprovalTombstones.isNotEmpty()

    /**
     * Returns a non-null quarantine tag if the persisted state in `stateDir` belongs to a
     * different identity OR contains non-empty legacy data whose ownership cannot be proven to
     * match [expectedOwner] (fail-closed against legacy groups/rooms/ratchets/outbox leakage).
     */
    private fun evaluateIdentityQuarantineTag(
        expectedOwner: String,
        hadLegacyOutboxFile: Boolean,
    ): String? {
        val observedOwners = LinkedHashSet<String>()
        state.ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { observedOwners += it }
        deliveryState.ownerPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { observedOwners += it }
        for (bundle in state.bundles) {
            bundle.inferredOwnerPubkey()?.let { observedOwners += it }
        }
        var hasUnverifiableGroup = false
        for (groupHex in state.groups.values) {
            val groupOwner = extractGroupOwnerPubkeyHex(groupHex)
            if (groupOwner != null) {
                observedOwners += groupOwner
            } else {
                hasUnverifiableGroup = true
            }
        }
        for (prompt in deliveryState.approvalPrompts) {
            prompt.agentPubkey.trim().lowercase().takeIf { it.isNotEmpty() }?.let { observedOwners += it }
        }
        for (prompt in state.approvalPrompts) {
            prompt.agentPubkey.trim().lowercase().takeIf { it.isNotEmpty() }?.let { observedOwners += it }
        }
        for (pending in state.pendingPublishes) {
            pending.approvalPrompt?.agentPubkey?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let {
                observedOwners += it
            }
            val ev = parseEventQuietlyOrNull(pending.eventJson) ?: continue
            if (ev.kind == KeyPackageEvent.KIND || ev.kind == BridgePrReviewAttestation.KIND) {
                ev.pubKey.trim().lowercase().takeIf { it.isNotEmpty() }?.let { observedOwners += it }
            }
        }

        val mismatchedOwner = observedOwners.firstOrNull { !it.equals(expectedOwner, ignoreCase = true) }
        if (mismatchedOwner != null) {
            return mismatchedOwner.take(16)
        }
        if (hasUnverifiableGroup) {
            return "unverified-group"
        }
        // Fail closed when non-empty legacy state (e.g. rooms/ratchets/processed IDs/outbox) has
        // no authoritative owner_pubkey and no cryptographically verifiable owner binding.
        if (observedOwners.isEmpty() && hasAnyPersistedLegacyData(hadLegacyOutboxFile)) {
            return "unproven-legacy"
        }
        return null
    }

    fun ownerPubkey(): String? = state.ownerPubkey

    private fun backfillSettledApprovalTombstones() {
        val now = TimeUtils.now()
        val nextTombstones = LinkedHashMap(deliveryState.settledApprovalTombstones)
        var changed = false
        val promptExpiryById = deliveryState.approvalPrompts.associate { it.promptEventId.lowercase() to it.expiresAt }
        val embeddedExpiryByPromptId = state.pendingPublishes
            .mapNotNull { it.approvalPrompt }
            .associate { it.promptEventId.lowercase() to it.expiresAt }
        for (prompt in deliveryState.approvalPrompts) {
            val id = prompt.promptEventId.lowercase()
            if (prompt.settled && id !in nextTombstones) {
                nextTombstones[id] = boundedTombstoneExpiry(prompt.expiresAt, prompt.createdAt, now)
                changed = true
            }
        }
        // Also derive settlement tombstones from persisted settled approval deliveries so a
        // pre-tombstone evicted prompt can never be resurrected when its delivery evidence exists.
        for (delivery in deliveryState.pendingInboundDeliveries) {
            val promptId = delivery.approvalReply?.promptEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: continue
            if (promptId !in nextTombstones) {
                val rawExpiry = promptExpiryById[promptId] ?: embeddedExpiryByPromptId[promptId]
                nextTombstones[promptId] = boundedTombstoneExpiry(rawExpiry, delivery.createdAt, now)
                changed = true
            }
        }
        if (changed) {
            commitDeliveryState(deliveryState.copy(settledApprovalTombstones = nextTombstones))
        }
    }

    private fun prunePersistedApprovalTombstones(nowEpochSec: Long) {
        val pruned = pruneSettledApprovalTombstones(deliveryState.settledApprovalTombstones, nowEpochSec)
        if (pruned != deliveryState.settledApprovalTombstones) {
            commitDeliveryState(deliveryState.copy(settledApprovalTombstones = pruned))
        }
    }

    private fun clampPromptExpiry(prompt: StoredApprovalPrompt): StoredApprovalPrompt {
        val maxExpiry = if (prompt.createdAt >= Long.MAX_VALUE - MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS) {
            Long.MAX_VALUE - 1L
        } else {
            prompt.createdAt + MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS
        }
        return if (prompt.expiresAt > maxExpiry) prompt.copy(expiresAt = maxExpiry) else prompt
    }

    private fun boundedTombstoneExpiry(
        candidateExpiry: Long?,
        fallbackBaseSec: Long,
        nowEpochSec: Long,
    ): Long {
        val base = maxOf(fallbackBaseSec, nowEpochSec)
        val maxAllowed = if (Long.MAX_VALUE - base <= MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS) {
            Long.MAX_VALUE - 1L
        } else {
            base + MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS
        }
        return if (candidateExpiry == null || candidateExpiry > maxAllowed) {
            maxAllowed
        } else {
            candidateExpiry
        }
    }

    /**
     * Heals a crash between the atomic outbound `bridge-state.json` commit (which embeds
     * `StoredOutboundPublish.approvalPrompt`) and the subsequent `inbound-delivery-state.json`
     * write so a replayed approval prompt on restart always has a live [StoredApprovalPrompt]
     * available to settle replies — while NEVER resurrecting a prompt that has already been
     * settled (tracked via durable `settledApprovalTombstones` + settled delivery evidence) or
     * a legacy unclassified (`outboundSchemaVersion < 2`) embedded prompt whose pre-upgrade
     * settlement cannot be disproven.
     */
    private fun reconcilePendingOutboundApprovalPrompts() {
        val rowsWithPrompts = state.pendingPublishes.filter { it.approvalPrompt != null }
        if (rowsWithPrompts.isEmpty()) return
        val now = TimeUtils.now()
        val settledIds = HashSet<String>(deliveryState.settledApprovalTombstones.keys).apply {
            for (p in deliveryState.approvalPrompts) {
                if (p.settled) add(p.promptEventId.lowercase())
            }
            for (d in deliveryState.pendingInboundDeliveries) {
                d.approvalReply?.promptEventId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        val legacyUnclassifiedPromptIds = rowsWithPrompts
            .filter { it.outboundSchemaVersion < StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED }
            .mapNotNull { it.approvalPrompt?.promptEventId?.lowercase() }
            .toSet()
        val clearEmbeddedIds = rowsWithPrompts
            .mapNotNull { it.approvalPrompt?.promptEventId?.lowercase() }
            .filter { it in settledIds || it in legacyUnclassifiedPromptIds }
            .toSet()
        // Fail closed across interruption: remove matching unsettled legacy prompts from
        // inbound-delivery-state.json FIRST, and only THEN clear the embedded outbound markers in
        // bridge-state.json. A crash before the first write leaves the embedded marker intact so
        // restart retries removal; a crash between the two writes leaves the live prompt already
        // gone and restart finishes clearing the embedded marker without resurrecting anything.
        val unsettledLegacyIdsToRemove = legacyUnclassifiedPromptIds.filterTo(HashSet()) { it !in settledIds }
        if (unsettledLegacyIdsToRemove.isNotEmpty()) {
            onBeforeLegacyPromptRemovalForTest?.invoke()
            val filteredPrompts = deliveryState.approvalPrompts.filterNot { prompt ->
                !prompt.settled && prompt.promptEventId.lowercase() in unsettledLegacyIdsToRemove
            }
            if (filteredPrompts.size != deliveryState.approvalPrompts.size) {
                commitDeliveryState(deliveryState.copy(approvalPrompts = filteredPrompts))
            }
        }
        if (clearEmbeddedIds.isNotEmpty()) {
            onBeforeClearLegacyEmbeddedPromptsForTest?.invoke()
            clearPendingOutboundApprovalPrompts(clearEmbeddedIds)
        }
        val existingIds = deliveryState.approvalPrompts.mapTo(HashSet()) { it.promptEventId.lowercase() }
        val missing = rowsWithPrompts
            .filter { it.outboundSchemaVersion >= StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED }
            .mapNotNull { it.approvalPrompt?.let(::clampPromptExpiry) }
            .filter { prompt ->
                val id = prompt.promptEventId.lowercase()
                id !in settledIds && id !in legacyUnclassifiedPromptIds && id !in existingIds && now < prompt.expiresAt
            }
        if (missing.isEmpty()) return
        var merged = deliveryState.approvalPrompts
        for (prompt in missing) {
            merged = trimApprovalPrompts(merged + prompt, nowEpochSec = now)
        }
        commitDeliveryState(deliveryState.copy(approvalPrompts = merged))
    }

    private fun clearPendingOutboundApprovalPrompts(promptEventIdsLower: Set<String>) {
        if (promptEventIdsLower.isEmpty()) return
        var changed = false
        val updated = state.pendingPublishes.map { existing ->
            val embedded = existing.approvalPrompt
            if (embedded != null && embedded.promptEventId.lowercase() in promptEventIdsLower) {
                changed = true
                existing.copy(approvalPrompt = null)
            } else {
                existing
            }
        }
        if (!changed) return
        state = state.copy(pendingPublishes = updated)
        persist()
    }

    /**
     * Atomically purges expired disappearing-message plaintext from durable outbound recovery
     * rows in `bridge-state.json` (M5).
     *
     * - Plain disappearing chat rows (`!isProtocolEvent`, no approval prompt, no ceremony binding)
     *   whose `historyMessage.expiresAt <= nowEpochSec` are dropped completely so neither plaintext
     *   nor expired ciphertext lingers during relay outages.
     * - Any other row carrying an expired `historyMessage` has `historyMessage` stripped to `null`.
     */
    fun purgeExpiredOutboundHistory(nowEpochSec: Long = TimeUtils.now()): Int {
        if (state.pendingPublishes.isEmpty()) return 0
        var purgedCount = 0
        val next = ArrayList<StoredOutboundPublish>(state.pendingPublishes.size)
        for (item in state.pendingPublishes) {
            val hist = item.historyMessage
            val expired = hist != null && hist.expiresAt != null && hist.expiresAt <= nowEpochSec
            if (!expired) {
                next += item
                continue
            }
            purgedCount += 1
            val isPlainDisappearingChat = !item.isProtocolEvent &&
                item.approvalPrompt == null &&
                item.ceremonyDkgSessionId == null &&
                item.ceremonyFrostSessionId == null
            if (!isPlainDisappearingChat) {
                next += item.copy(historyMessage = null)
            }
        }
        if (purgedCount > 0) {
            state = state.copy(pendingPublishes = next)
            persist()
        }
        return purgedCount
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
            pendingLeafRefreshes = state.pendingLeafRefreshes - nostrGroupId.lowercase(),
            convergenceWindows = state.convergenceWindows - nostrGroupId,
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

    override suspend fun saveConvergenceWindow(nostrGroupId: String, window: ByteArray): Boolean {
        if (nostrGroupId !in state.groups) return false
        state = state.copy(
            convergenceWindows = state.convergenceWindows + (nostrGroupId to window.toHexKey()),
        )
        persist()
        return true
    }

    override suspend fun loadConvergenceWindow(nostrGroupId: String): ByteArray? =
        state.convergenceWindows[nostrGroupId]?.hexToByteArray()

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

    fun removeMismatchedBundles(expectedOwner: HexKey): Int {
        val retained = state.bundles.filter { it.matchesOwner(expectedOwner) }
        val removed = state.bundles.size - retained.size
        if (removed > 0) {
            state = state.copy(bundles = retained)
            persist()
        }
        return removed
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
    fun saveGroupStateAndPendingLeafRefresh(
        nostrGroupId: String,
        groupState: ByteArray?,
        pending: StoredPendingLeafRefresh,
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
        val key = pending.routingId.lowercase()
        val prevState = state
        state = state.copy(
            groups = updatedGroups,
            senderRatchets = updatedRatchets,
            pendingLeafRefreshes = state.pendingLeafRefreshes + (key to pending),
        )
        try {
            persist()
            stagedSenderRatchets = null
        } catch (err: Throwable) {
            if (!Files.exists(indexFile) || runCatching { loadIndex() }.getOrNull() != state) {
                state = prevState
            } else {
                stagedSenderRatchets = null
            }
            throw err
        }
    }

    fun pendingLeafRefresh(routingId: HexKey): StoredPendingLeafRefresh? =
        state.pendingLeafRefreshes[routingId.lowercase()]

    fun removePendingLeafRefresh(routingId: HexKey) {
        val key = routingId.lowercase()
        if (key !in state.pendingLeafRefreshes) return
        state = state.copy(pendingLeafRefreshes = state.pendingLeafRefreshes - key)
        persist()
    }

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
        val kind = parseEventQuietlyOrNull(item.eventJson)?.kind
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
        var expiredDisappearingChat = 0
        for (item in deliveries) {
            // Disappearing-message expiry (M5): purge expired chat plaintext from the durable
            // inbound outbox WITHOUT stripping its eventId from `processedEventIds`, so neither
            // late IPC subscribers nor relay replays can resurrect an expired message.
            if (item.approvalReply == null && item.expiresAt != null && item.expiresAt <= nowEpochSec) {
                expiredDisappearingChat += 1
                continue
            }
            // Undelivered settled approvals are bounded at ingress and never evicted by age or cap.
            if (item.approvalReply == null && ageCutoff > 0L && item.createdAt < ageCutoff) {
                evicted += item.eventId
                agedOutChat += 1
            } else {
                fresh += item
            }
        }
        if (expiredDisappearingChat > 0) {
            logger.d("Purged $expiredDisappearingChat disappearing-expired chat item(s) from inbound outbox")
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

    /**
     * Purges any undelivered disappearing chat messages whose `expiresAt <= nowEpochSec` from
     * `inbound-delivery-state.json` while retaining `processedEventIds` deduplication marks (M5).
     */
    fun purgeExpiredInboundDeliveries(nowEpochSec: Long = TimeUtils.now()): Int {
        if (deliveryState.pendingInboundDeliveries.isEmpty()) return 0
        val retained = deliveryState.pendingInboundDeliveries.filterNot { item ->
            item.approvalReply == null && item.expiresAt != null && item.expiresAt <= nowEpochSec
        }
        val purged = deliveryState.pendingInboundDeliveries.size - retained.size
        if (purged <= 0) return 0
        commitDeliveryState(deliveryState.copy(pendingInboundDeliveries = retained))
        return purged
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

    fun isApprovalPromptSettled(promptEventId: HexKey): Boolean {
        val id = promptEventId.lowercase()
        return id in deliveryState.settledApprovalTombstones ||
            deliveryState.approvalPrompts.any { it.settled && it.promptEventId.equals(id, ignoreCase = true) } ||
            deliveryState.pendingInboundDeliveries.any {
                it.approvalReply?.promptEventId.equals(id, ignoreCase = true)
            }
    }

    fun settledApprovalTombstones(): Map<String, Long> = deliveryState.settledApprovalTombstones

    private fun pruneSettledApprovalTombstones(
        tombstones: Map<String, Long>,
        nowEpochSec: Long,
    ): Map<String, Long> {
        if (tombstones.isEmpty()) return tombstones
        val referencedByOutbox = state.pendingPublishes
            .mapNotNull { it.approvalPrompt?.promptEventId?.lowercase() }
            .toSet()
        val referencedByDeliveries = deliveryState.pendingInboundDeliveries
            .mapNotNull { it.approvalReply?.promptEventId?.trim()?.lowercase()?.takeIf { id -> id.isNotEmpty() } }
            .toSet()
        val pinned = LinkedHashMap<String, Long>()
        val unreferencedLive = ArrayList<Pair<String, Long>>()
        for ((id, rawExpiresAt) in tombstones) {
            val clampedExpiry = boundedTombstoneExpiry(rawExpiresAt, nowEpochSec, nowEpochSec)
            val isPinned = id in referencedByOutbox || id in referencedByDeliveries
            if (isPinned) {
                pinned[id] = clampedExpiry
            } else if (clampedExpiry > nowEpochSec) {
                unreferencedLive += id to clampedExpiry
            }
        }
        val unreferencedBudget = (MAX_SETTLED_APPROVAL_TOMBSTONES - pinned.size).coerceAtLeast(0)
        val retainedUnreferenced = if (unreferencedLive.size <= unreferencedBudget) {
            unreferencedLive
        } else {
            unreferencedLive.sortedBy { it.second }.takeLast(unreferencedBudget)
        }
        val kept = LinkedHashMap<String, Long>(pinned.size + retainedUnreferenced.size)
        kept.putAll(pinned)
        for ((id, exp) in retainedUnreferenced) {
            kept[id] = exp
        }
        return kept
    }

    fun saveApprovalPrompt(prompt: StoredApprovalPrompt, nowEpochSec: Long = TimeUtils.now()) {
        val clampedPrompt = clampPromptExpiry(prompt)
        if (!clampedPrompt.settled && isApprovalPromptSettled(clampedPrompt.promptEventId)) {
            logger.w("Refusing to reopen already-settled approval prompt ${clampedPrompt.promptEventId.take(8)}…")
            return
        }
        val withoutDup = deliveryState.approvalPrompts.filterNot {
            it.promptEventId.equals(clampedPrompt.promptEventId, ignoreCase = true)
        } + clampedPrompt
        val trimmed = trimApprovalPrompts(withoutDup, nowEpochSec)
        val nextTombstones = if (clampedPrompt.settled) {
            val boundedExp = boundedTombstoneExpiry(clampedPrompt.expiresAt, clampedPrompt.createdAt, nowEpochSec)
            pruneSettledApprovalTombstones(
                deliveryState.settledApprovalTombstones + (clampedPrompt.promptEventId.lowercase() to boundedExp),
                nowEpochSec,
            )
        } else {
            pruneSettledApprovalTombstones(deliveryState.settledApprovalTombstones, nowEpochSec)
        }
        commitDeliveryState(
            deliveryState.copy(
                approvalPrompts = trimmed,
                settledApprovalTombstones = nextTombstones,
            ),
        )
    }

    /**
     * Ensures [prompt] is durably persisted in `inbound-delivery-state.json` without overwriting
     * an already-present (settled or live) prompt or resurrecting an evicted settled prompt whose
     * durable tombstone is recorded in `settledApprovalTombstones`. Used immediately before
     * replaying a pending outbound approval event so an in-process flush can never publish/delete
     * the recovery copy before the live prompt exists while remaining immune to post-settlement
     * resurrection.
     */
    fun ensureApprovalPromptPersisted(
        prompt: StoredApprovalPrompt,
        nowEpochSec: Long = TimeUtils.now(),
    ) {
        val clampedPrompt = clampPromptExpiry(prompt)
        val idLower = clampedPrompt.promptEventId.lowercase()
        if (isApprovalPromptSettled(idLower)) {
            clearPendingOutboundApprovalPrompts(setOf(idLower))
            return
        }
        if (deliveryState.approvalPrompts.any { it.promptEventId.equals(idLower, ignoreCase = true) }) {
            return
        }
        if (nowEpochSec >= clampedPrompt.expiresAt) {
            return
        }
        saveApprovalPrompt(clampedPrompt, nowEpochSec = nowEpochSec)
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
        if (isApprovalPromptSettled(promptEventId)) return null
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

        val boundedSettledExp = boundedTombstoneExpiry(settled.expiresAt, settled.createdAt, nowEpochSec)
        val nextTombstones = pruneSettledApprovalTombstones(
            deliveryState.settledApprovalTombstones + (settled.promptEventId.lowercase() to boundedSettledExp),
            nowEpochSec,
        )

        val delivery = buildDelivery(settled)
        val candidateOutbox = deliveryState.pendingInboundDeliveries.filterNot {
            it.eventId.equals(delivery.eventId, ignoreCase = true)
        } + delivery
        val (retainedOutbox, evictedIds) = applyOutboxRetentionPolicy(candidateOutbox, nowEpochSec)
        val nextProcessed = updateProcessedEventIds(deliveryState.processedEventIds, replyEventId, evictedIds)

        commitDeliveryState(
            deliveryState.copy(
                approvalPrompts = updatedPrompts,
                settledApprovalTombstones = nextTombstones,
                pendingInboundDeliveries = retainedOutbox,
                processedEventIds = nextProcessed,
            ),
        )
        // Best-effort clear of the embedded recovery copy on any still-pending outbound publish
        // row; even if a crash precedes this second write, `settledApprovalTombstones` above is
        // already durable and prevents both restart reconciliation and flush from reopening it.
        runCatching {
            clearPendingOutboundApprovalPrompts(setOf(settled.promptEventId.lowercase()))
        }
        return settled
    }

    companion object {
        private const val MAX_PROCESSED_EVENTS = 4096
        internal const val MAX_PENDING_OUTBOUND_CHAT = 512
        internal const val MAX_PENDING_OUTBOUND_PROTOCOL = 512
        internal const val MAX_PENDING_APPROVAL_DELIVERIES = 512
        internal const val MAX_PENDING_CHAT_DELIVERIES = 512
        internal const val MAX_PENDING_INBOUND_AGE_SECONDS = 7L * 24L * 3600L
        internal const val MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS = 30L * 24L * 3600L
        internal const val MAX_SETTLED_APPROVAL_TOMBSTONES = 4096
        private const val MAX_APPROVAL_PROMPTS = 512
        private const val APPROVAL_CLOCK_SKEW_SECONDS = 300L
    }
}
