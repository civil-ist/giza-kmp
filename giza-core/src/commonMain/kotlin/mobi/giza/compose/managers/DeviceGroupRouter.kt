package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.marmot.OutboundGroupEvent
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.DeviceEntryV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterRules
import com.vitorpamplona.marmot.appComponents.DeviceRosterUpdateV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterV1
import com.vitorpamplona.marmot.appComponents.DeviceStatusV1
import com.vitorpamplona.marmot.appComponents.DeviceTagV1
import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.marmot.appComponents.MarmotGroupState
import com.vitorpamplona.marmot.appComponents.NostrRoutingV1
import com.vitorpamplona.marmot.appComponents.RosterOperationV1
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountIdentityProofV3
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountPqSeedUnavailableException
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.PeerPqKeyUnconfirmedException
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.WelcomeDelivery
import com.vitorpamplona.marmot.MarmotOutboundProcessor
import com.vitorpamplona.marmot.WelcomeResult
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestPqWelcome
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.accountSync.HistoryAttachmentKey
import com.vitorpamplona.marmot.features.accountSync.HistoryBundles
import com.vitorpamplona.marmot.features.accountSync.HistoryDelivery
import com.vitorpamplona.marmot.features.accountSync.HistoryEvent
import com.vitorpamplona.marmot.features.accountSync.HistoryKeys
import com.vitorpamplona.marmot.features.accountSync.SmallStateItem
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupOutbox
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupWork
import com.vitorpamplona.marmot.features.deviceGroup.LinkChatInventory
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupKinds
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupManager
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackageHandOff
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackageRequest
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.features.deviceGroup.SiblingWelcome
import com.vitorpamplona.marmot.features.devicePairing.CancelReason
import com.vitorpamplona.marmot.features.devicePairing.ConfirmedLink
import com.vitorpamplona.marmot.features.devicePairing.ExistingDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.NewDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.PairingEndReason
import com.vitorpamplona.marmot.features.devicePairing.PairingError
import com.vitorpamplona.marmot.features.devicePairing.PairingException
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.groups.MlsGroupStateStore
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.GroupLifecycleState
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.components.AppDataDictionary
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.OwnSenderRatchet
import com.vitorpamplona.mls.messages.CommitResult
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.messages.KeyPackageBundleCodec
import com.vitorpamplona.mls.tree.Extension
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.eventTemplate
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mobi.giza.compose.PlatformLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.exceptions.MarmotCommitPendingException
import mobi.giza.compose.exceptions.MarmotConvergencePendingException
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.getPlatform
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.KeyPackageByIdSync

private const val DEFAULT_NEW_DEVICE_LABEL = "Linked device"
private const val DEFAULT_OUTBOX_FLUSH_BUDGET_MS = 10_000L
private const val OUTBOX_SETTLE_GRACE_MS = 500L
private const val MAX_OUTBOX_BATCH_SIZE = 32
private const val TARGET_SUPPRESSION_THRESHOLD = 2
private const val OUTBOX_RETRY_INITIAL_DELAY_MS = 2_000L
private const val OUTBOX_RETRY_MAX_DELAY_MS = 60_000L
private const val MAX_RETAINED_EPOCH_LEAF_SLOTS = 64
private const val KEY_PACKAGE_REQUEST_MIN_INTERVAL_SECS = 60L
private const val KEY_PACKAGE_TARGET_PER_SIBLING = 4
private const val MAX_OWN_LEAF_RETAGS_PER_TICK = 2
private const val MAX_PENDING_OUTBOUND_APP_EVENTS = 256
private const val MAX_SIGNED_STATE_THROTTLE_ENTRIES = 256
private const val MAX_ANSWERED_KP_REQUESTS = 512
private const val DEFAULT_SIGNER_RETRY_INITIAL_BACKOFF_SECS = 15L
private const val DEFAULT_SIGNER_RETRY_MAX_BACKOFF_SECS = 300L
private const val DEFAULT_SIGNER_REJECTION_COOLDOWN_SECS = 60L
private const val PENDING_APPROVAL_TTL_SECS = 300L
private const val KEY_PACKAGE_ISSUE_SIGNER_BUCKET = "kp-issue"

internal data class DeviceGroupGiftWrapRouteResult(
    val outcome: DeviceGroupRouteOutcome,
    val ordinarySeal: SealEvent? = null,
    val ordinaryRumor: Event? = null,
)

/** Production-path pairing and hidden-event routing for one engine and one account. */
@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRouter(
    private val engine: MarmotEngine,
    private val database: GizaDatabase,
    private val publisher: MarmotPublisher,
    private val deviceStores: DeviceGroupStores? = null,
    private val defaultDeviceLabel: () -> String = { getPlatform().defaultDeviceLabel },
    private val clock: () -> Long = { TimeUtils.now() },
) {
    private val logger = Logger.withTag("DeviceGroupRouter")
    private val manager: MarmotManager = requireNotNull(engine.manager)
    private val groups = requireNotNull(manager.deviceGroups)
    private val mutex = Mutex()
    private val outboxFlushLock = PlatformLock()
    private var activeOutboxFlushJob: Deferred<OutboxFlushResult>? = null
    private val outboxRetryLock = PlatformLock()
    private var outboxRetryActive = false
    private var outboxRetryJob: Job? = null
    private var outboxRetryRearmRequested = false
    private val deprioritizedOutboxEventIds = LinkedHashSet<HexKey>()
    private var newDevice: NewDevicePairing? = null
    private var existing: ExistingDevicePairing? = null
    private val publications = mutableMapOf<HexKey, Publication>()
    private val pendingPairingMessages = linkedMapOf<Pair<HexKey, PairingPhase>, PairingMessage>()
    private val pendingPairingWraps = mutableMapOf<Pair<HexKey, PairingPhase>, GiftWrapEvent>()
    private val pendingPairingOutboundMeta = hashMapOf<Pair<HexKey, PairingPhase>, Pair<PairingMessage, Long>>()
    private val pendingNewDeviceLinkedConfirm = hashMapOf<HexKey, Pair<ConfirmedLink, PairingMessage>>()
    private val pendingApprovals = linkedMapOf<HexKey, PendingApproval>()
    private val inFlightApprovalSessions = hashSetOf<HexKey>()
    private var pendingPairingContinuationsLoaded = false
    private val signerBackoffByBucket = hashMapOf<String, SignerBackoffEntry>()
    private val incomingPrompts = linkedMapOf<HexKey, IncomingPrompt>()
    private val keyPackageFetchRequested = hashSetOf<HexKey>()
    private val pendingRemovalSlots = hashSetOf<HexKey>()
    private val inMemoryPendingSiblingWelcomes = linkedMapOf<String, PendingSiblingWelcome>()
    private val inMemoryPendingAppEvents = linkedMapOf<String, PendingDeviceGroupAppEvent>()
    private var inMemoryFrostCustodyState = FrostCustodyStoreState()
    private var inMemoryFrostRemoteSigningState = FrostRemoteSigningStoreState()
    private data class PendingOutboundAppEvent(
        val logicalKey: String,
        val signedEvent: GroupEvent,
        val ackKind: Int = DeviceGroupStores.OUTBOUND_APP_ACK_NONE,
        val ackSlot: HexKey = "",
        val ackTimestamp: Long = 0L,
    )

    private val outboundRoomSyncMutex = Mutex()
    private val pendingOutboundAppEvents = linkedMapOf<String, PendingOutboundAppEvent>()
    private val deprioritizedOutboundAppEventIds = LinkedHashSet<HexKey>()
    private var pendingOutboundAppEventsLoaded = false
    private var outboundAppEventsDirty = false
    private var siblingTopUpDeferredForCapacity = false
    private val lastKeyPackageRequestAt = hashMapOf<Pair<HexKey, Int>, Long>()
    private val lastSignedStateRequestAt = hashMapOf<Pair<HexKey, HexKey>, Long>()
    private val lastSignedStateResponseAt = hashMapOf<Pair<HexKey, HexKey>, Long>()
    private val lastInventoryRevision = hashMapOf<HexKey, Long>()
    private var inventoryRevisionsLoaded = false
    private val lastInventoryFingerprint = hashMapOf<HexKey, String>()
    private val epochLeafSlots = linkedMapOf<Long, Map<Int, HexKey>>()
    private var epochLeafSlotsGroupId: HexKey? = null
    private var epochLeafSlotsLoaded = false
    private var epochLeafSlotsDirty = false
    private var newDevicePhase: NewDevicePairingPhase = NewDevicePairingPhase.Idle
    private var linkedSessionId: HexKey? = null
    private var pendingEvictedGroupReloadId: HexKey? = null
    private val _state = MutableStateFlow(DeviceGroupSnapshot(ownerPublicKey = manager.signer.pubKey))
    val state: StateFlow<DeviceGroupSnapshot> = _state.asStateFlow()

    internal var outboxFlushBudgetMs: Long = DEFAULT_OUTBOX_FLUSH_BUDGET_MS
    internal var outboxRetryInitialDelayMs: Long = OUTBOX_RETRY_INITIAL_DELAY_MS
    internal var outboxRetryMaxDelayMs: Long = OUTBOX_RETRY_MAX_DELAY_MS
    internal var signerInteractiveTimeoutMs: Long = DeviceGroupDelivery.DEFAULT_SIGNER_INTERACTIVE_TIMEOUT_MS
    internal var signerBackgroundTimeoutMs: Long = DeviceGroupDelivery.DEFAULT_SIGNER_BACKGROUND_TIMEOUT_MS
    internal var signerRetryInitialBackoffSecs: Long = DEFAULT_SIGNER_RETRY_INITIAL_BACKOFF_SECS
    internal var signerRetryMaxBackoffSecs: Long = DEFAULT_SIGNER_RETRY_MAX_BACKOFF_SECS
    internal var signerRejectionCooldownSecs: Long = DEFAULT_SIGNER_REJECTION_COOLDOWN_SECS
    internal var lastSignerFailureKindForTest: RemoteSignerFailureKind? = null
    internal var readStateHookForTest: (suspend () -> Unit)? = null
    internal var keyPackageFetchHookForTest: (suspend (HexKey) -> Unit)? = null
    internal var beforeRequestAdmissionHookForTest: (suspend () -> Unit)? = null
    internal var beforeHistoryImportHookForTest: (suspend (HexKey, List<Event>) -> Unit)?
        get() = engine.beforeHistoryImportHookForTest
        set(value) { engine.beforeHistoryImportHookForTest = value }
    private val transientIncompleteHistoryChats = linkedSetOf<HexKey>()
    private val strictHistoryStore: GizaHistoryMessageStore? =
        deviceStores?.let { GizaHistoryMessageStore(database, manager.signer.pubKey, it, clock) }
    internal var beforeLoadHistoryForExportHookForTest: (suspend (HexKey) -> Unit)? = null
    internal var beforeBuildHistoryDeliveryHookForTest: ((Int, Event) -> Unit)? = null
    internal var beforeReadChatRoomsForSummaryHookForTest: (suspend () -> Unit)? = null
    internal var persistedChatSyncDecodeCountForTest: Int = 0
    private val chatSyncDecodedCache = mutableMapOf<String, CachedRoomMlsState>()
    internal fun chatSyncDecodedCacheSizeForTest(): Int = chatSyncDecodedCache.size

    internal fun currentClockSeconds(): Long = clock()
    internal var beforePeekOutboxInOnGroupEventHookForTest: (suspend () -> Unit)? = null
    internal var beforeAppEventDispatchForTest: (suspend (PendingDeviceGroupAppEvent) -> Unit)? = null
    internal var beforeFinalCeremonyLeadershipSaveForTest: (suspend () -> Unit)? = null
    internal var beforeSiblingWelcomeFollowThroughForTest: (suspend (PendingSiblingWelcome, Boolean) -> Unit)? = null
    internal var inventoryListedCountOverrideForTest: Int? = null
    internal var beforeFinalizePendingSiblingAddTransitionForTest: (() -> Unit)? = null

    private data class OutboxFlushResult(
        val madeProgress: Boolean,
        val hasRemainder: Boolean,
    )

    private enum class AppEventDispatchOutcome {
        DROP,
        KEEP,
    }

    private enum class SignedStateEnqueueResult {
        ENQUEUED,
        NO_SIGNED_STATE,
        OUTBOX_FULL,
    }

    private data class DeferredFrostAppEvent(
        val groupId: HexKey,
        val inner: Event,
        val senderSlot: HexKey,
        val roster: DeviceRosterV1,
        val ownSlot: HexKey,
        val removalDecisionSlots: Set<HexKey>,
    )

    private enum class PairingPhase {
        REQUEST,
        ANSWER,
        REVEAL,
        CONFIRM_EXISTING,
        CONFIRM_NEW,
    }

    private data class SignerBackoffEntry(
        val attempts: Int,
        val nextAllowedAtSecs: Long,
        val lastKind: RemoteSignerFailureKind,
    )

    private data class PendingApproval(
        val event: ExistingDevicePairing.Event.Linked,
        val expiresAt: Long,
        val approvedLabel: String = DEFAULT_NEW_DEVICE_LABEL,
        var persistedWelcomeEventId: String? = null,
        var cachedStaged: StagedApprovalContext? = null,
    )

    private data class PairingFollowUps(
        val wrapsToSend: List<Pair<HexKey, PairingPhase>> = emptyList(),
        val approvalToRun: PendingApproval? = null,
        val bestEffortCancels: List<Pair<PairingMessage, Set<NormalizedRelayUrl>>> = emptyList(),
    )

    private enum class AnswerPrepResult {
        ALREADY_ANSWERED,
        NEEDS_SEND,
        UNAVAILABLE,
    }

    private data class Publication(
        val keyPackageBytes: ByteArray,
        val newDeviceSlot: HexKey,
    )

    private data class IncomingPrompt(
        val sessionId: HexKey,
        val keyPackageEventId: HexKey,
        val keyPackageRef: HexKey,
        val requestedAt: Long,
        var slot: HexKey? = null,
        var approvedLabel: String? = null,
        var state: IncomingLinkRequestState = IncomingLinkRequestState.Preparing,
    )

    private suspend fun relays(): Set<NormalizedRelayUrl> {
        val config = manager.deviceGroupConfig
        val configured = config?.relays.orEmpty() + config?.relayProvider?.invoke().orEmpty()
        return configured.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }.toSet()
    }

    private suspend fun existing(): ExistingDevicePairing =
        existing ?: ExistingDevicePairing(manager.signer.pubKey, groups.trust().ownSlot).also { existing = it }

    private fun isBackgroundSignerCoolingDownLocked(bucket: String, now: Long): Boolean {
        val entry = signerBackoffByBucket[bucket]
        return entry != null && now < entry.nextAllowedAtSecs
    }

    private fun recordSignerFailureLocked(bucket: String, kind: RemoteSignerFailureKind, now: Long) {
        val attempts = (signerBackoffByBucket[bucket]?.attempts ?: 0) + 1
        val base = signerRetryInitialBackoffSecs.coerceAtLeast(1L)
        val max = signerRetryMaxBackoffSecs.coerceAtLeast(base)
        val shift = (attempts - 1).coerceIn(0, 10)
        val factor = 1L shl shift
        val exp = if (base > max / factor) max else base * factor
        val delaySecs = if (kind == RemoteSignerFailureKind.REJECTED) {
            maxOf(exp, signerRejectionCooldownSecs.coerceAtLeast(1L)).coerceAtMost(max)
        } else {
            exp
        }
        val nextAllowed = now + delaySecs
        signerBackoffByBucket[bucket] = SignerBackoffEntry(attempts, nextAllowed, kind)
        lastSignerFailureKindForTest = kind
        armRemoteSignerRetryPumpLocked(now)
    }

    private fun clearSignerBackoffLocked(bucket: String) {
        val removed = signerBackoffByBucket.remove(bucket)
        if (removed != null && signerBackoffByBucket.isEmpty()) {
            lastSignerFailureKindForTest = null
        }
    }

    private fun earliestRemoteSignerRetryDelayMsLocked(now: Long): Long? {
        val earliestNextSecs = signerBackoffByBucket.values.minOfOrNull { it.nextAllowedAtSecs } ?: return null
        val waitSecs = (earliestNextSecs - now).coerceAtLeast(1L)
        return waitSecs * 1000L
    }

    private fun fallbackRetryDelayMsLocked(): Long =
        signerRetryInitialBackoffSecs.coerceAtLeast(1L) * 1000L

    private fun armRemoteSignerRetryPumpLocked(now: Long) {
        if (!engine.isActive) return
        val delayMs = earliestRemoteSignerRetryDelayMsLocked(now) ?: return
        engine.scheduleRemoteSignerRetryPump(this, delayMs)
    }

    private fun armFallbackRetryPumpLocked(delayMs: Long = fallbackRetryDelayMsLocked()) {
        if (!engine.isActive) return
        engine.scheduleRemoteSignerRetryPump(this, delayMs.coerceAtLeast(1L))
    }

    /**
     * Single pass invoked by [MarmotEngine.scheduleRemoteSignerRetryPump] when a remote-signer
     * backoff deadline expires, independent of whether the Devices UI is open.
     *
     * Returns the next earliest backoff delay in milliseconds if deferred work remains,
     * or `null` once all deferred work has completed or expired.
     */
    internal suspend fun runRemoteSignerRetryPass(): Long? {
        if (!engine.isActive) return null
        tickInternal(armRoomSyncPump = true)
        if (!engine.isActive) return null
        val topUpDeferred = runSiblingKeyPackageTopUpOutsideLocks(clock())
        return mutex.withLock {
            if (!engine.isActive) return@withLock null
            ensurePendingPairingContinuationsLoadedLocked()
            val now = clock()
            val hasDeferredWork = pendingPairingMessages.isNotEmpty() ||
                pendingPairingWraps.isNotEmpty() ||
                pendingApprovals.isNotEmpty() ||
                (deviceStores?.loadPendingLinkWelcomes()?.isNotEmpty() == true) ||
                (deviceStores?.loadPendingInboundLinkWelcomes()?.isNotEmpty() == true) ||
                (deviceStores?.work?.load()?.pendingKeyPackageRequests?.isNotEmpty() == true) ||
                hasPendingKeyPackageAppEventsLocked() ||
                (KEY_PACKAGE_ISSUE_SIGNER_BUCKET in signerBackoffByBucket) ||
                siblingTopUpDeferredForCapacity ||
                topUpDeferred
            if (!hasDeferredWork) {
                signerBackoffByBucket.clear()
                null
            } else {
                earliestRemoteSignerRetryDelayMsLocked(now) ?: fallbackRetryDelayMsLocked()
            }
        }
    }

    private suspend fun refreshGroupsWithoutSignerLocked() {
        groups.refresh()
    }

    private suspend fun applyStagedWithoutSignerLocked(
        staged: MarmotDeviceGroupManager.Staged,
    ): MarmotDeviceGroupManager.Applied {
        val commitOnly = if (staged.linkKeyPackageEventId != null || staged.linkKeyPackage != null) {
            MarmotDeviceGroupManager.Staged(
                nostrGroupId = staged.nostrGroupId,
                staged = staged.staged,
                isFounding = staged.isFounding,
                linkKeyPackageEventId = null,
                linkKeyPackage = null,
            )
        } else {
            staged
        }
        return groups.applyStaged(commitOnly)
    }

    private fun encodeKeyPackageMlsMessage(keyPackageTlsBytes: ByteArray): ByteArray {
        val writer = TlsWriter()
        MlsMessage(wireFormat = WireFormat.KEY_PACKAGE, payload = keyPackageTlsBytes).encodeTls(writer)
        return writer.toByteArray()
    }

    private fun issuedCiphersuiteId(issued: PrivateKeyPackages.Issued): Int =
        runCatching { KeyPackageBundleCodec.decode(issued.bundle).keyPackage.cipherSuite }
            .getOrDefault(MlsCiphersuite.DEFAULT.id)

    private fun issuedCarriesPqKey(issued: PrivateKeyPackages.Issued, ownPqPubKey: ByteArray?): Boolean {
        if (ownPqPubKey == null) return true
        return runCatching {
            val leaf = KeyPackageBundleCodec.decode(issued.bundle).keyPackage.leafNode
            val dict = AppDataDictionary.fromExtensions(leaf.extensions) ?: return false
            val proof = dict[AccountIdentityProofV3.COMPONENT_ID] ?: return false
            AccountIdentityProofV3.pqPubKeyOf(proof)?.contentEquals(ownPqPubKey) == true
        }.getOrDefault(false)
    }

    private fun ownLeafTaggedLocked(
        deviceGroupId: HexKey,
        roster: DeviceRosterV1,
        trust: DeviceGroupTrust,
    ): Boolean {
        val group = engine.groupManager.getGroup(deviceGroupId) ?: return false
        val view = group.view()
        val ownLeaf = view.leafNode(view.myLeafIndex) ?: return false
        return DeviceTagV1.read(ownLeaf, roster, group.cipherSuite) == DeviceTagV1.Claim.Device(trust.ownSlot)
    }

    private fun madeSlotsAndSuitesLocked(
        deviceGroupId: HexKey,
        roster: DeviceRosterV1,
    ): Pair<Set<HexKey>, Map<HexKey, Set<Int>>> {
        val group = engine.groupManager.getGroup(deviceGroupId) ?: return emptySet<HexKey>() to emptyMap()
        val view = group.view()
        val madeSlots = HashSet<HexKey>()
        val slotSuites = HashMap<HexKey, MutableSet<Int>>()
        for (idx in 0 until view.leafCount) {
            val leaf = view.leafNode(idx) ?: continue
            val claim = DeviceTagV1.read(leaf, roster, group.cipherSuite) as? DeviceTagV1.Claim.Device ?: continue
            madeSlots += claim.slot
            slotSuites.getOrPut(claim.slot) { LinkedHashSet() }.addAll(leaf.capabilities.ciphersuites)
        }
        return madeSlots to slotSuites
    }

    private suspend fun hasDeviceGroupOutboxCapacityForHandOffsLocked(neededEvents: Int): Boolean {
        if (neededEvents <= 0) return true
        return hasOutboundAppEventCapacityLocked(neededEvents) &&
            groups.peekOutbox().size + neededEvents <= DeviceGroupOutbox.MAX_EVENTS
    }

    private fun estimatedHandOffBatches(keyPackageCount: Int): Int {
        if (keyPackageCount <= 0) return 0
        val maxPerBatch = PrivateKeyPackageHandOff.MAX_KEY_PACKAGES.coerceAtLeast(1)
        return ((keyPackageCount + maxPerBatch - 1) / maxPerBatch).coerceAtLeast(1)
    }

    private fun snapshotPendingOutboundAppEventsWithAddedLocked(
        added: List<Pair<String, GroupEvent>>,
    ): List<PersistedOutboundAppEvent> {
        val merged = LinkedHashMap<String, PersistedOutboundAppEvent>(pendingOutboundAppEvents.size + added.size)
        pendingOutboundAppEvents.values.forEach { entry ->
            merged[entry.logicalKey] = PersistedOutboundAppEvent(
                logicalKey = entry.logicalKey,
                eventJson = entry.signedEvent.toJson(),
                ackKind = entry.ackKind,
                ackSlot = entry.ackSlot,
                ackTimestamp = entry.ackTimestamp,
            )
        }
        added.forEach { (logicalKey, signedEvent) ->
            merged[logicalKey] = PersistedOutboundAppEvent(
                logicalKey = logicalKey,
                eventJson = signedEvent.toJson(),
            )
        }
        return merged.values.toList()
    }

    private suspend fun buildDeviceGroupAppEventLocked(
        deviceGroupId: HexKey,
        kind: Int,
        content: String,
        createdAt: Long,
    ): OutboundGroupEvent {
        val rumor = RumorAssembler.assembleRumor<Event>(
            manager.signer.pubKey,
            EventTemplate(createdAt = createdAt, kind = kind, tags = emptyArray(), content = content),
        )
        return manager.buildGroupMessage(deviceGroupId, rumor)
    }

    private data class MintedPrivateKeyPackage(
        val issued: PrivateKeyPackages.Issued,
        val mlsMessageBytes: ByteArray,
    )

    private data class MintPrivateKeyPackagesResult(
        val minted: List<MintedPrivateKeyPackage>,
        val failure: Throwable? = null,
    )

    /**
     * Mints up to [count] `kind:450`-signed private KeyPackages OUTSIDE locks with a per-KeyPackage
     * bounded timeout so slow or per-prompt remote signers preserve partial progress instead of
     * discarding already-minted KeyPackages when a later RPC times out or is rejected.
     */
    private suspend fun mintPrivateKeyPackagesOutsideLocks(
        toSlot: HexKey,
        suite: MlsCiphersuite,
        count: Int,
        now: Long,
        operation: String,
    ): MintPrivateKeyPackagesResult {
        if (count <= 0) return MintPrivateKeyPackagesResult(emptyList(), null)
        val pqKeyPair = manager.pqIdentity?.keyPair()
        val result = ArrayList<MintedPrivateKeyPackage>(count)
        for (i in 0 until count) {
            if (!engine.isActive) break
            try {
                val mintedOne = DeviceGroupDelivery.withSignerTimeout(signerBackgroundTimeoutMs, operation) {
                    val bundle = CurrentProfileGroupFactory.createKeyPackage(
                        signer = manager.signer,
                        lastResort = false,
                        ciphersuite = suite,
                        supportedComponents = manager.supportedComponents,
                        joinsFromTreeReference = false,
                        welcomeWrapKey = null,
                        supportedCiphersuites = manager.supportedCiphersuites,
                        pqIdentity = pqKeyPair,
                        leafComponents = { sigPubKey -> groups.ownTagComponents(sigPubKey) },
                    )
                    val kp = bundle.keyPackage
                    val lifetime = checkNotNull(kp.leafNode.lifetime) { "Issued KeyPackage missing lifetime" }
                    val issued = PrivateKeyPackages.Issued(
                        toSlot = toSlot,
                        ref = kp.reference().toHexKey(),
                        notBefore = lifetime.notBefore,
                        notAfter = lifetime.notAfter,
                        handedAt = now,
                        bundle = KeyPackageBundleCodec.encode(bundle),
                    )
                    MintedPrivateKeyPackage(
                        issued = issued,
                        mlsMessageBytes = encodeKeyPackageMlsMessage(kp.toTlsBytes()),
                    )
                }
                result += mintedOne
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                return MintPrivateKeyPackagesResult(minted = result, failure = t)
            }
        }
        return MintPrivateKeyPackagesResult(minted = result, failure = null)
    }

    private suspend fun hasPendingKeyPackageAppEventsLocked(): Boolean {
        val stores = deviceStores
        val entries = if (stores != null) {
            runCatching { stores.loadPendingAppEvents() }.getOrDefault(emptyList()) + inMemoryPendingAppEvents.values
        } else {
            inMemoryPendingAppEvents.values.toList()
        }
        return entries.any { entry ->
            Event.fromJsonOrNull(entry.innerEventJson)?.kind == MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_REQUEST
        }
    }

    private data class DeferredKpPlan(
        val request: DeviceGroupWork.PendingKeyPackageRequest,
        val deviceGroupId: HexKey,
        val ownSlot: HexKey,
        val suite: MlsCiphersuite,
        val needFresh: Int,
        val now: Long,
        val bucket: String,
    )

    /**
     * Drains persisted `DeviceGroupWork.pendingKeyPackageRequests` by minting fresh `kind:450`-signed
     * private KeyPackages OUTSIDE both [mutex] and [MarmotEngine.stateTransitionMutex], then
     * atomically committing [PrivateKeyPackages], `kind:460` hand-offs, and `DeviceGroupWork` under locks.
     */
    private suspend fun drainDeferredKeyPackageRequestsOutsideLocks(): Boolean {
        val stores = deviceStores ?: return false
        var shouldFlushOutbox = false
        while (engine.isActive) {
            val plan = mutex.withLock {
                if (!engine.isActive) return@withLock null
                val work = stores.work.load() ?: return@withLock null
                val pending = work.pendingKeyPackageRequests
                if (pending.isEmpty()) return@withLock null
                val deviceGroupId = groups.deviceGroupNostrId() ?: return@withLock null
                val trust = groups.trust()
                val roster = groups.roster() ?: return@withLock null
                val now = clock()
                if (groups.accountPqSeedHoldUntil(now) != null) {
                    armFallbackRetryPumpLocked()
                    return@withLock null
                }
                if (!ownLeafTaggedLocked(deviceGroupId, roster, trust)) return@withLock null
                val pkps = stores.privateKeyPackages.load() ?: PrivateKeyPackages()
                val ownPqPubKey = manager.pqIdentity?.loadedPublicKey()
                val supportedSuites = manager.supportedCiphersuites
                    .mapNotNull { MlsCiphersuite.fromId(it) }
                    .ifEmpty { listOf(MlsCiphersuite.DEFAULT) }
                val dropKeys = HashSet<Pair<String, String>>()
                val newlyAnswered = ArrayList<String>()
                var chosen: DeferredKpPlan? = null

                for (req in pending) {
                    val reqKey = req.requestEventId to req.senderSlot.lowercase()
                    val reqBucket = KEY_PACKAGE_ISSUE_SIGNER_BUCKET
                    if (req.requestEventId in pkps.answeredRequests) {
                        dropKeys += reqKey
                        continue
                    }
                    val targetDevice = roster.device(req.senderSlot)
                    if (targetDevice == null || targetDevice.slot == trust.ownSlot) {
                        dropKeys += reqKey
                        continue
                    }
                    val suite = MlsCiphersuite.fromId(req.ciphersuite)?.takeIf { s -> supportedSuites.any { it.id == s.id } }
                    if (suite == null) {
                        newlyAnswered += req.requestEventId
                        dropKeys += reqKey
                        continue
                    }
                    if (isBackgroundSignerCoolingDownLocked(reqBucket, now)) {
                        continue
                    }
                    val want = req.want.coerceIn(1, PrivateKeyPackageRequest.MAX_WANT)
                    val unexpiredCount = pkps.issued.count { issued ->
                        issued.toSlot.equals(req.senderSlot, ignoreCase = true) &&
                            issued.notAfter > now &&
                            issuedCiphersuiteId(issued) == suite.id &&
                            issuedCarriesPqKey(issued, ownPqPubKey)
                    }
                    val roomForFresh = (MarmotDeviceGroupManager.MAX_PRIVATE_PER_SIBLING - unexpiredCount).coerceAtLeast(0)
                    val needFresh = want.coerceAtMost(roomForFresh)
                    val neededBatches = estimatedHandOffBatches(needFresh)
                    ensurePendingOutboundAppEventsLoadedLocked()
                    if (neededBatches > 0 && !hasDeviceGroupOutboxCapacityForHandOffsLocked(neededBatches)) {
                        armFallbackRetryPumpLocked()
                        continue
                    }
                    chosen = DeferredKpPlan(
                        request = req,
                        deviceGroupId = deviceGroupId,
                        ownSlot = trust.ownSlot,
                        suite = suite,
                        needFresh = needFresh,
                        now = now,
                        bucket = reqBucket,
                    )
                    break
                }
                if (dropKeys.isNotEmpty() || newlyAnswered.isNotEmpty()) {
                    val updatedPkps = if (newlyAnswered.isNotEmpty()) {
                        pkps.copy(
                            answeredRequests = (pkps.answeredRequests + newlyAnswered).takeLast(MAX_ANSWERED_KP_REQUESTS),
                        )
                    } else {
                        null
                    }
                    stores.commitKeyPackageIssuance(
                        updatedPrivateKeyPackages = updatedPkps,
                        updatedOutboundAppEvents = null,
                        deferredKpRequestsTransform = { list ->
                            list.filterNot { (it.requestEventId to it.senderSlot.lowercase()) in dropKeys }
                        },
                    )
                }
                chosen
            } ?: break

            val mintResult = mintPrivateKeyPackagesOutsideLocks(
                toSlot = plan.request.senderSlot,
                suite = plan.suite,
                count = plan.needFresh,
                now = plan.now,
                operation = "issue deferred private key packages",
            )
            val minted = mintResult.minted
            val mintFailure = mintResult.failure

            if (mintFailure != null && minted.isEmpty()) {
                val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(mintFailure)
                mutex.withLock {
                    if (engine.isActive) {
                        if (failureKind != null) {
                            recordSignerFailureLocked(plan.bucket, failureKind, clock())
                            logger.w("Deferring pending KeyPackage request ${plan.request.requestEventId.take(8)}… after remote signer $failureKind: ${mintFailure.message}")
                        } else {
                            armFallbackRetryPumpLocked()
                            logger.w("Deferring pending KeyPackage request ${plan.request.requestEventId.take(8)}… after error: ${mintFailure.message}", mintFailure)
                        }
                    }
                }
                break
            }

            val committed = mutex.withLock {
                if (!engine.isActive) return@withLock false
                engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                    val currentGroupId = groups.deviceGroupNostrId()
                    val currentRoster = groups.roster()
                    if (currentGroupId != plan.deviceGroupId || currentRoster?.device(plan.request.senderSlot) == null) {
                        return@withStateTransition false
                    }
                    val currentPkps = stores.privateKeyPackages.load() ?: PrivateKeyPackages()
                    if (plan.request.requestEventId in currentPkps.answeredRequests) {
                        stores.commitKeyPackageIssuance(
                            updatedPrivateKeyPackages = null,
                            updatedOutboundAppEvents = null,
                            deferredKpRequestsTransform = { list ->
                                list.filterNot {
                                    it.requestEventId == plan.request.requestEventId &&
                                        it.senderSlot.equals(plan.request.senderSlot, ignoreCase = true)
                                }
                            },
                        )
                        clearSignerBackoffLocked(plan.bucket)
                        return@withStateTransition true
                    }
                    val batches = if (minted.isEmpty()) {
                        emptyList()
                    } else {
                        PrivateKeyPackageHandOff.batches(minted.map { it.mlsMessageBytes })
                    }
                    ensurePendingOutboundAppEventsLoadedLocked()
                    if (batches.isNotEmpty() && !hasDeviceGroupOutboxCapacityForHandOffsLocked(batches.size)) {
                        armFallbackRetryPumpLocked()
                        return@withStateTransition false
                    }
                    val builtEvents = ArrayList<Pair<String, GroupEvent>>(batches.size)
                    for (batch in batches) {
                        val handOff = PrivateKeyPackageHandOff(
                            from = plan.ownSlot,
                            to = plan.request.senderSlot,
                            keyPackages = batch,
                        )
                        val outbound = buildDeviceGroupAppEventLocked(
                            deviceGroupId = plan.deviceGroupId,
                            kind = MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_HAND_OFF,
                            content = handOff.content(),
                            createdAt = plan.now,
                        )
                        builtEvents += "kp-handoff:${outbound.signedEvent.id.lowercase()}" to outbound.signedEvent
                    }
                    val completed = mintFailure == null
                    val nextAnswered = if (completed) {
                        (currentPkps.answeredRequests + plan.request.requestEventId).takeLast(MAX_ANSWERED_KP_REQUESTS)
                    } else {
                        currentPkps.answeredRequests
                    }
                    val updatedPkps = currentPkps.copy(
                        issued = currentPkps.issued + minted.map { it.issued },
                        answeredRequests = nextAnswered,
                    )
                    val remainingWant = (plan.needFresh - minted.size).coerceAtLeast(1)
                    val updatedOutbound = if (builtEvents.isNotEmpty()) {
                        snapshotPendingOutboundAppEventsWithAddedLocked(builtEvents)
                    } else {
                        null
                    }
                    stores.commitKeyPackageIssuance(
                        updatedPrivateKeyPackages = updatedPkps,
                        updatedOutboundAppEvents = updatedOutbound,
                        deferredKpRequestsTransform = { list ->
                            if (completed) {
                                list.filterNot {
                                    it.requestEventId == plan.request.requestEventId &&
                                        it.senderSlot.equals(plan.request.senderSlot, ignoreCase = true)
                                }
                            } else {
                                list.map { existingReq ->
                                    if (existingReq.requestEventId == plan.request.requestEventId &&
                                        existingReq.senderSlot.equals(plan.request.senderSlot, ignoreCase = true)
                                    ) {
                                        existingReq.copy(want = remainingWant)
                                    } else {
                                        existingReq
                                    }
                                }
                            }
                        },
                    )
                    builtEvents.forEach { (logicalKey, signedEvent) ->
                        pendingOutboundAppEvents[logicalKey] = PendingOutboundAppEvent(
                            logicalKey = logicalKey,
                            signedEvent = signedEvent,
                        )
                    }
                    if (builtEvents.isNotEmpty()) {
                        outboundAppEventsDirty = false
                        shouldFlushOutbox = true
                    }
                    if (completed) {
                        clearSignerBackoffLocked(plan.bucket)
                    } else if (mintFailure != null) {
                        val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(mintFailure)
                        if (failureKind != null) {
                            recordSignerFailureLocked(plan.bucket, failureKind, clock())
                            logger.w("Committed ${minted.size}/${plan.needFresh} deferred KeyPackages for ${plan.request.requestEventId.take(8)}… before remote signer $failureKind; deferring remainder: ${mintFailure.message}")
                        } else {
                            armFallbackRetryPumpLocked()
                            logger.w("Committed ${minted.size}/${plan.needFresh} deferred KeyPackages for ${plan.request.requestEventId.take(8)}… before error; deferring remainder: ${mintFailure.message}", mintFailure)
                        }
                    }
                    completed
                }
            }
            if (!committed) break
        }
        if (shouldFlushOutbox && engine.isActive) {
            flushDeviceGroupOutboxInternal()
        }
        return shouldFlushOutbox
    }

    private data class PendingKpAppEventPlan(
        val entry: PendingDeviceGroupAppEvent,
        val requestEventId: HexKey,
        val senderSlot: HexKey,
        val deviceGroupId: HexKey,
        val ownSlot: HexKey,
        val suite: MlsCiphersuite,
        val needFresh: Int,
        val now: Long,
        val bucket: String,
    )

    /**
     * Drains persisted [PendingDeviceGroupAppEvent] entries of kind `PRIVATE_KEY_PACKAGE_REQUEST`
     * by minting fresh `kind:450`-signed KeyPackages OUTSIDE both [mutex] and
     * [MarmotEngine.stateTransitionMutex], committing atomically, leaving MLS/DB intact, and
     * backing off on signer errors while preserving partial progress.
     */
    private suspend fun drainPendingKeyPackageAppEventsOutsideLocks(
        onlyGroupId: HexKey? = null,
    ): Boolean {
        val stores = deviceStores ?: return false
        var madeProgress = false
        var shouldFlushOutbox = false
        val skippedKeys = HashSet<String>()
        while (engine.isActive) {
            val plan = mutex.withLock {
                if (!engine.isActive) return@withLock null
                val pending = (stores.loadPendingAppEvents() + inMemoryPendingAppEvents.values)
                    .distinctBy { it.key }
                    .filter { onlyGroupId == null || it.groupId.equals(onlyGroupId, ignoreCase = true) }
                    .filter { it.key !in skippedKeys }
                var chosen: PendingKpAppEventPlan? = null
                for (entry in pending) {
                    val inner = Event.fromJsonOrNull(entry.innerEventJson) ?: continue
                    if (inner.kind != MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_REQUEST) continue
                    val bucket = KEY_PACKAGE_ISSUE_SIGNER_BUCKET
                    val now = clock()
                    if (isBackgroundSignerCoolingDownLocked(bucket, now)) {
                        skippedKeys += entry.key
                        continue
                    }
                    if (!groups.isTrustedDeviceGroup(entry.groupId)) {
                        stores.removePendingAppEvent(entry.key)
                        inMemoryPendingAppEvents.remove(entry.key)
                        continue
                    }
                    val group = engine.groupManager.getGroup(entry.groupId) ?: run {
                        skippedKeys += entry.key
                        continue
                    }
                    val roster = groups.roster() ?: run {
                        skippedKeys += entry.key
                        continue
                    }
                    val trust = groups.trust()
                    if (groups.accountPqSeedHoldUntil(now) != null) {
                        armFallbackRetryPumpLocked()
                        skippedKeys += entry.key
                        continue
                    }
                    if (!ownLeafTaggedLocked(entry.groupId, roster, trust)) {
                        skippedKeys += entry.key
                        continue
                    }
                    val senderSlot = entry.senderSlot.lowercase().ifBlank {
                        if (!hydrateEpochLeafSlotsLocked()) {
                            skippedKeys += entry.key
                            continue
                        }
                        authenticateSenderSlotLocked(entry.groupId, entry.senderLeafIndex, entry.epoch)
                            .orEmpty()
                            .lowercase()
                    }
                    if (senderSlot.isEmpty() || senderSlot == trust.ownSlot.lowercase() || roster.device(senderSlot) == null) {
                        stores.removePendingAppEvent(entry.key)
                        inMemoryPendingAppEvents.remove(entry.key)
                        continue
                    }
                    val view = group.view()
                    val groupSuite = group.cipherSuite
                    val hasLiveLeaf = (0 until view.leafCount).any { idx ->
                        val leaf = view.leafNode(idx) ?: return@any false
                        (DeviceTagV1.read(leaf, roster, groupSuite) as? DeviceTagV1.Claim.Device)?.slot.equals(senderSlot, ignoreCase = true)
                    }
                    if (!hasLiveLeaf) {
                        if (entry.epoch == group.epoch) {
                            stores.removePendingAppEvent(entry.key)
                            inMemoryPendingAppEvents.remove(entry.key)
                        } else {
                            skippedKeys += entry.key
                        }
                        continue
                    }
                    val parsed = PrivateKeyPackageRequest.parse(inner.content)
                    if (parsed == null ||
                        !parsed.from.equals(senderSlot, ignoreCase = true) ||
                        !parsed.to.equals(trust.ownSlot, ignoreCase = true)
                    ) {
                        stores.removePendingAppEvent(entry.key)
                        inMemoryPendingAppEvents.remove(entry.key)
                        continue
                    }
                    val pkps = stores.privateKeyPackages.load() ?: PrivateKeyPackages()
                    val requestId = inner.id.ifBlank { entry.key }
                    if (requestId in pkps.answeredRequests) {
                        stores.removePendingAppEvent(entry.key)
                        inMemoryPendingAppEvents.remove(entry.key)
                        continue
                    }
                    val supportedSuites = manager.supportedCiphersuites
                        .mapNotNull { MlsCiphersuite.fromId(it) }
                        .ifEmpty { listOf(MlsCiphersuite.DEFAULT) }
                    val suite = MlsCiphersuite.fromId(parsed.ciphersuite)?.takeIf { s -> supportedSuites.any { it.id == s.id } }
                    if (suite == null) {
                        stores.commitKeyPackageIssuance(
                            updatedPrivateKeyPackages = pkps.copy(
                                answeredRequests = (pkps.answeredRequests + requestId).takeLast(MAX_ANSWERED_KP_REQUESTS),
                            ),
                            updatedOutboundAppEvents = null,
                            removePendingAppEventKey = entry.key,
                        )
                        inMemoryPendingAppEvents.remove(entry.key)
                        continue
                    }
                    val ownPqPubKey = manager.pqIdentity?.loadedPublicKey()
                    val want = parsed.want.coerceIn(1, PrivateKeyPackageRequest.MAX_WANT)
                    val unexpiredCount = pkps.issued.count { issued ->
                        issued.toSlot.equals(senderSlot, ignoreCase = true) &&
                            issued.notAfter > now &&
                            issuedCiphersuiteId(issued) == suite.id &&
                            issuedCarriesPqKey(issued, ownPqPubKey)
                    }
                    val roomForFresh = (MarmotDeviceGroupManager.MAX_PRIVATE_PER_SIBLING - unexpiredCount).coerceAtLeast(0)
                    val needFresh = want.coerceAtMost(roomForFresh)
                    val neededBatches = estimatedHandOffBatches(needFresh)
                    ensurePendingOutboundAppEventsLoadedLocked()
                    if (neededBatches > 0 && !hasDeviceGroupOutboxCapacityForHandOffsLocked(neededBatches)) {
                        val deferredReq = DeviceGroupWork.PendingKeyPackageRequest(
                            senderSlot = senderSlot,
                            requestEventId = requestId,
                            want = needFresh,
                            ciphersuite = suite.id,
                            requestedAt = now,
                        )
                        stores.commitKeyPackageIssuance(
                            updatedPrivateKeyPackages = null,
                            updatedOutboundAppEvents = null,
                            removePendingAppEventKey = entry.key,
                            deferredKpRequestsTransform = { list ->
                                list.filterNot {
                                    it.requestEventId == deferredReq.requestEventId &&
                                        it.senderSlot.equals(deferredReq.senderSlot, ignoreCase = true)
                                } + deferredReq
                            },
                        )
                        inMemoryPendingAppEvents.remove(entry.key)
                        armFallbackRetryPumpLocked()
                        continue
                    }
                    chosen = PendingKpAppEventPlan(
                        entry = entry,
                        requestEventId = requestId,
                        senderSlot = senderSlot,
                        deviceGroupId = entry.groupId,
                        ownSlot = trust.ownSlot,
                        suite = suite,
                        needFresh = needFresh,
                        now = now,
                        bucket = bucket,
                    )
                    break
                }
                chosen
            } ?: break

            val mintResult = try {
                beforeAppEventDispatchForTest?.invoke(plan.entry)
                mintPrivateKeyPackagesOutsideLocks(
                    toSlot = plan.senderSlot,
                    suite = plan.suite,
                    count = plan.needFresh,
                    now = plan.now,
                    operation = "device-group app event kind=${MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_REQUEST}",
                )
            } catch (e: CancellationException) {
                if (engine.isActive) engine.schedulePendingDeviceGroupContinuationDrain()
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                MintPrivateKeyPackagesResult(emptyList(), t)
            }
            val minted = mintResult.minted
            val mintFailure = mintResult.failure

            if (mintFailure != null && minted.isEmpty()) {
                val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(mintFailure)
                mutex.withLock {
                    if (engine.isActive) {
                        if (failureKind != null) {
                            recordSignerFailureLocked(plan.bucket, failureKind, clock())
                            logger.w("Deferring device-group app event continuation ${plan.entry.key} after remote signer $failureKind: ${mintFailure.message}")
                        } else {
                            logger.w("Deferring device-group app event continuation ${plan.entry.key} after error: ${mintFailure.message}", mintFailure)
                            engine.schedulePendingDeviceGroupContinuationDrain()
                        }
                    }
                }
                skippedKeys += plan.entry.key
                continue
            }

            val committed = mutex.withLock {
                if (!engine.isActive) return@withLock false
                engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                    if (!groups.isTrustedDeviceGroup(plan.deviceGroupId) ||
                        groups.roster()?.device(plan.senderSlot) == null
                    ) {
                        stores.removePendingAppEvent(plan.entry.key)
                        inMemoryPendingAppEvents.remove(plan.entry.key)
                        clearSignerBackoffLocked(plan.bucket)
                        return@withStateTransition true
                    }
                    val currentPkps = stores.privateKeyPackages.load() ?: PrivateKeyPackages()
                    if (plan.requestEventId in currentPkps.answeredRequests) {
                        stores.removePendingAppEvent(plan.entry.key)
                        inMemoryPendingAppEvents.remove(plan.entry.key)
                        clearSignerBackoffLocked(plan.bucket)
                        return@withStateTransition true
                    }
                    val batches = if (minted.isEmpty()) {
                        emptyList()
                    } else {
                        PrivateKeyPackageHandOff.batches(minted.map { it.mlsMessageBytes })
                    }
                    ensurePendingOutboundAppEventsLoadedLocked()
                    if (batches.isNotEmpty() && !hasDeviceGroupOutboxCapacityForHandOffsLocked(batches.size)) {
                        armFallbackRetryPumpLocked()
                        return@withStateTransition false
                    }
                    val builtEvents = ArrayList<Pair<String, GroupEvent>>(batches.size)
                    for (batch in batches) {
                        val handOff = PrivateKeyPackageHandOff(
                            from = plan.ownSlot,
                            to = plan.senderSlot,
                            keyPackages = batch,
                        )
                        val outbound = buildDeviceGroupAppEventLocked(
                            deviceGroupId = plan.deviceGroupId,
                            kind = MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_HAND_OFF,
                            content = handOff.content(),
                            createdAt = plan.now,
                        )
                        builtEvents += "kp-handoff:${outbound.signedEvent.id.lowercase()}" to outbound.signedEvent
                    }
                    val completed = mintFailure == null
                    val updatedPkps = currentPkps.copy(
                        issued = currentPkps.issued + minted.map { it.issued },
                        answeredRequests = if (completed) {
                            (currentPkps.answeredRequests + plan.requestEventId).takeLast(MAX_ANSWERED_KP_REQUESTS)
                        } else {
                            currentPkps.answeredRequests
                        },
                    )
                    val remainingWant = (plan.needFresh - minted.size).coerceAtLeast(1)
                    val updatedOutbound = if (builtEvents.isNotEmpty()) {
                        snapshotPendingOutboundAppEventsWithAddedLocked(builtEvents)
                    } else {
                        null
                    }
                    val remainderReq = if (!completed) {
                        DeviceGroupWork.PendingKeyPackageRequest(
                            senderSlot = plan.senderSlot,
                            requestEventId = plan.requestEventId,
                            want = remainingWant,
                            ciphersuite = plan.suite.id,
                            requestedAt = plan.now,
                        )
                    } else {
                        null
                    }
                    stores.commitKeyPackageIssuance(
                        updatedPrivateKeyPackages = updatedPkps,
                        updatedOutboundAppEvents = updatedOutbound,
                        removePendingAppEventKey = plan.entry.key,
                        deferredKpRequestsTransform = remainderReq?.let { rem ->
                            { list ->
                                list.filterNot {
                                    it.requestEventId == rem.requestEventId &&
                                        it.senderSlot.equals(rem.senderSlot, ignoreCase = true)
                                } + rem
                            }
                        },
                    )
                    builtEvents.forEach { (logicalKey, signedEvent) ->
                        pendingOutboundAppEvents[logicalKey] = PendingOutboundAppEvent(
                            logicalKey = logicalKey,
                            signedEvent = signedEvent,
                        )
                    }
                    if (builtEvents.isNotEmpty()) {
                        outboundAppEventsDirty = false
                        shouldFlushOutbox = true
                    }
                    inMemoryPendingAppEvents.remove(plan.entry.key)
                    madeProgress = true
                    if (completed) {
                        clearSignerBackoffLocked(plan.bucket)
                    } else if (mintFailure != null) {
                        val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(mintFailure)
                        if (failureKind != null) {
                            recordSignerFailureLocked(plan.bucket, failureKind, clock())
                            logger.w("Committed ${minted.size}/${plan.needFresh} KeyPackages for ${plan.entry.key} before remote signer $failureKind; deferring remainder: ${mintFailure.message}")
                        } else {
                            armFallbackRetryPumpLocked()
                            logger.w("Committed ${minted.size}/${plan.needFresh} KeyPackages for ${plan.entry.key} before error; deferring remainder: ${mintFailure.message}", mintFailure)
                        }
                    }
                    completed
                }
            }
            if (!committed) {
                skippedKeys += plan.entry.key
            }
        }
        if (shouldFlushOutbox && engine.isActive) {
            flushDeviceGroupOutboxInternal()
        }
        return madeProgress
    }

    private data class SiblingTopUpPlan(
        val deviceGroupId: HexKey,
        val ownSlot: HexKey,
        val items: List<Triple<HexKey, MlsCiphersuite, Int>>,
    )

    /**
     * Proactively tops up private KeyPackage stock for sibling devices OUTSIDE both [mutex] and
     * [MarmotEngine.stateTransitionMutex] so NIP-46 `kind:450` signing never stalls MLS transitions.
     * Commits each minted batch incrementally so slow or per-prompt signers make forward progress.
     * Returns `true` if top-up work had to be deferred (cooldown/capacity/signer failure).
     */
    private suspend fun runSiblingKeyPackageTopUpOutsideLocks(now: Long): Boolean {
        val stores = deviceStores ?: return false
        val (plan, earlyDeferred) = mutex.withLock {
            if (!engine.isActive) return@withLock null to false
            val deviceGroupId = groups.deviceGroupNostrId() ?: return@withLock null to false
            val trust = groups.trust()
            if (trust.unlinked || groups.firstCommitDue()) return@withLock null to false
            if (groups.accountPqSeedHoldUntil(now) != null) {
                armFallbackRetryPumpLocked()
                return@withLock null to true
            }
            val roster = groups.roster() ?: return@withLock null to false
            if (!ownLeafTaggedLocked(deviceGroupId, roster, trust)) return@withLock null to false
            ensurePendingOutboundAppEventsLoadedLocked()
            if (!hasDeviceGroupOutboxCapacityForHandOffsLocked(roster.devices.size.coerceAtLeast(1))) {
                siblingTopUpDeferredForCapacity = true
                armFallbackRetryPumpLocked()
                return@withLock null to true
            }
            if (isBackgroundSignerCoolingDownLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET, now)) {
                return@withLock null to true
            }
            val (madeSlots, slotSuites) = madeSlotsAndSuitesLocked(deviceGroupId, roster)
            val pkps = stores.privateKeyPackages.load() ?: PrivateKeyPackages()
            val ownPqPubKey = manager.pqIdentity?.loadedPublicKey()
            val supportedSuites = manager.supportedCiphersuites
                .mapNotNull { MlsCiphersuite.fromId(it) }
                .ifEmpty { listOf(MlsCiphersuite.DEFAULT) }
            val items = ArrayList<Triple<HexKey, MlsCiphersuite, Int>>()
            for (device in roster.devices) {
                if (device.slot == trust.ownSlot) continue
                if (device.slot !in madeSlots) continue
                val advertised = slotSuites[device.slot].orEmpty()
                val candidateSuites = supportedSuites.filter { s ->
                    s.id == MlsCiphersuite.DEFAULT.id || s.id in advertised
                }
                for (suite in candidateSuites) {
                    val freshCount = pkps.issued.count { issued ->
                        issued.toSlot == device.slot &&
                            issued.halfway > now &&
                            issuedCiphersuiteId(issued) == suite.id &&
                            issuedCarriesPqKey(issued, ownPqPubKey)
                    }
                    if (freshCount < MarmotDeviceGroupManager.STOCK_LOW) {
                        val unexpiredCount = pkps.issued.count { issued ->
                            issued.toSlot == device.slot &&
                                issued.notAfter > now &&
                                issuedCiphersuiteId(issued) == suite.id &&
                                issuedCarriesPqKey(issued, ownPqPubKey)
                        }
                        val room = (MarmotDeviceGroupManager.MAX_PRIVATE_PER_SIBLING - unexpiredCount).coerceAtLeast(0)
                        val need = (MarmotDeviceGroupManager.STOCK_TARGET - freshCount).coerceAtMost(room)
                        if (need > 0) {
                            items += Triple(device.slot, suite, need)
                        }
                    }
                }
            }
            if (items.isEmpty()) {
                siblingTopUpDeferredForCapacity = false
                null to false
            } else {
                SiblingTopUpPlan(deviceGroupId, trust.ownSlot, items) to false
            }
        }
        if (plan == null) return earlyDeferred

        var deferred = false
        var shouldFlushOutbox = false
        for ((slot, suite, need) in plan.items) {
            if (!engine.isActive) return true
            val mintResult = mintPrivateKeyPackagesOutsideLocks(
                toSlot = slot,
                suite = suite,
                count = need,
                now = now,
                operation = "top up sibling key packages",
            )
            val minted = mintResult.minted
            val mintFailure = mintResult.failure
            if (minted.isNotEmpty()) {
                mutex.withLock {
                    if (!engine.isActive) return@withLock
                    engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                        if (groups.deviceGroupNostrId() != plan.deviceGroupId) return@withStateTransition
                        val roster = groups.roster() ?: return@withStateTransition
                        if (roster.device(slot) == null) return@withStateTransition
                        val batches = PrivateKeyPackageHandOff.batches(minted.map { it.mlsMessageBytes })
                        ensurePendingOutboundAppEventsLoadedLocked()
                        if (!hasDeviceGroupOutboxCapacityForHandOffsLocked(batches.size)) {
                            siblingTopUpDeferredForCapacity = true
                            deferred = true
                            armFallbackRetryPumpLocked()
                            return@withStateTransition
                        }
                        val currentPkps = stores.privateKeyPackages.load() ?: PrivateKeyPackages()
                        val builtEvents = ArrayList<Pair<String, GroupEvent>>(batches.size)
                        for (batch in batches) {
                            val handOff = PrivateKeyPackageHandOff(
                                from = plan.ownSlot,
                                to = slot,
                                keyPackages = batch,
                            )
                            val outbound = buildDeviceGroupAppEventLocked(
                                deviceGroupId = plan.deviceGroupId,
                                kind = MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_HAND_OFF,
                                content = handOff.content(),
                                createdAt = now,
                            )
                            builtEvents += "topup:${outbound.signedEvent.id.lowercase()}" to outbound.signedEvent
                        }
                        val updatedOutbound = snapshotPendingOutboundAppEventsWithAddedLocked(builtEvents)
                        stores.commitKeyPackageIssuance(
                            updatedPrivateKeyPackages = currentPkps.copy(issued = currentPkps.issued + minted.map { it.issued }),
                            updatedOutboundAppEvents = updatedOutbound,
                        )
                        builtEvents.forEach { (logicalKey, signedEvent) ->
                            pendingOutboundAppEvents[logicalKey] = PendingOutboundAppEvent(
                                logicalKey = logicalKey,
                                signedEvent = signedEvent,
                            )
                        }
                        outboundAppEventsDirty = false
                        shouldFlushOutbox = true
                    }
                }
            }
            if (mintFailure != null) {
                val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(mintFailure)
                mutex.withLock {
                    if (engine.isActive) {
                        if (failureKind != null) {
                            recordSignerFailureLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET, failureKind, clock())
                            logger.w("Committed ${minted.size}/$need top-up KeyPackages for ${slot.take(8)}… before remote signer $failureKind; deferring remainder: ${mintFailure.message}")
                        } else {
                            armFallbackRetryPumpLocked()
                            logger.w("Committed ${minted.size}/$need top-up KeyPackages for ${slot.take(8)}… before error; deferring remainder: ${mintFailure.message}", mintFailure)
                        }
                    }
                }
                deferred = true
                break
            }
        }
        if (!deferred) {
            mutex.withLock {
                if (engine.isActive) {
                    siblingTopUpDeferredForCapacity = false
                    clearSignerBackoffLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET)
                }
            }
        }
        if (shouldFlushOutbox && engine.isActive) {
            flushDeviceGroupOutboxInternal()
        }
        return deferred
    }

    private suspend fun ensurePendingPairingContinuationsLoadedLocked() {
        if (pendingPairingContinuationsLoaded) return
        val stores = deviceStores
        if (stores != null) {
            val now = clock()
            val currentRoster = try {
                groups.roster()
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            val unresolvedOnLoad = isDeviceGroupApprovalUnresolvedLocked(groups.deviceGroupNostrId())
            stores.loadPendingPairingApprovals().forEach { persisted ->
                if (!unresolvedOnLoad && currentRoster?.device(persisted.newDeviceSlot) != null) {
                    stores.removePendingPairingApproval(persisted.sessionId)
                    return@forEach
                }
                val link = ConfirmedLink(
                    sessionId = persisted.sessionId,
                    keyPackageEventId = persisted.keyPackageEventId,
                    keyPackageRef = persisted.keyPackageRef,
                    deviceGroupId = persisted.deviceGroupId,
                    welcomeSenderKey = persisted.welcomeSenderKey,
                    existingDeviceSlot = persisted.existingDeviceSlot,
                )
                if (persisted.sessionId !in publications) {
                    publications[persisted.sessionId] = Publication(
                        keyPackageBytes = persisted.keyPackageBytes,
                        newDeviceSlot = persisted.newDeviceSlot,
                    )
                }
                val label = persisted.approvedLabel.ifBlank { DEFAULT_NEW_DEVICE_LABEL }
                if (persisted.sessionId !in pendingApprovals) {
                    pendingApprovals[persisted.sessionId] = PendingApproval(
                        event = ExistingDevicePairing.Event.Linked(link),
                        expiresAt = persisted.expiresAt,
                        approvedLabel = label,
                        persistedWelcomeEventId = persisted.pendingWelcomeEventId,
                    )
                }
                if (persisted.sessionId !in incomingPrompts) {
                    incomingPrompts[persisted.sessionId] = IncomingPrompt(
                        sessionId = persisted.sessionId,
                        keyPackageEventId = persisted.keyPackageEventId,
                        keyPackageRef = persisted.keyPackageRef,
                        requestedAt = persisted.expiresAt - PENDING_APPROVAL_TTL_SECS,
                        slot = persisted.newDeviceSlot,
                        approvedLabel = label,
                        state = IncomingLinkRequestState.WaitingForNewDeviceConfirm(confirmPendingAck = false),
                    )
                }
            }
            stores.loadPendingPairingOutbound().forEach { persisted ->
                val phase = PairingPhase.entries.firstOrNull { it.name == persisted.phaseName }
                val message = runCatching {
                    PairingMessage.fromContent(persisted.messageKind, persisted.messageContent)
                }.getOrNull()
                if (phase != PairingPhase.CONFIRM_NEW || message == null || persisted.expiresAt <= now) {
                    stores.removePendingPairingOutbound(persisted.sessionId, persisted.phaseName)
                    return@forEach
                }
                val key = persisted.sessionId to phase
                pendingPairingOutboundMeta[key] = message to persisted.expiresAt
                val wrap = persisted.wrapEventJson?.let { Event.fromJsonOrNull(it) as? GiftWrapEvent }
                if (wrap != null) {
                    if (key !in pendingPairingWraps) {
                        pendingPairingWraps[key] = wrap
                    }
                } else {
                    if (key !in pendingPairingMessages && key !in pendingPairingWraps) {
                        pendingPairingMessages[key] = message
                    }
                }
            }
        }
        pendingPairingContinuationsLoaded = true
    }

    /**
     * Startup-restore helper that loads persisted pairing approvals and outbound pairing messages
     * from encrypted [DeviceGroupStores] without invoking remote-signer RPCs inside
     * `MarmotEngine.ensureRestored()`. Returns `true` if any durable pairing work awaits retry.
     */
    internal suspend fun restorePendingPairingContinuationsForRestore(): Boolean = mutex.withLock {
        if (!engine.isActive) return@withLock false
        ensurePendingPairingContinuationsLoadedLocked()
        val hasWork = pendingApprovals.isNotEmpty() ||
            pendingPairingMessages.isNotEmpty() ||
            pendingPairingWraps.isNotEmpty() ||
            (deviceStores?.loadPendingLinkWelcomes()?.isNotEmpty() == true) ||
            (deviceStores?.loadPendingInboundLinkWelcomes()?.isNotEmpty() == true)
        if (hasWork) {
            refreshSnapshotLocked()
        }
        hasWork
    }

    private suspend fun queuePendingPairingMessageLocked(
        sessionId: HexKey,
        phase: PairingPhase,
        message: PairingMessage,
        now: Long,
        expiresAt: Long = now + PENDING_APPROVAL_TTL_SECS,
    ) {
        val key = sessionId to phase
        if (phase == PairingPhase.CONFIRM_NEW) {
            deviceStores?.savePendingPairingOutbound(
                PersistedPendingPairingOutbound(
                    sessionId = sessionId,
                    phaseName = phase.name,
                    messageKind = message.kind,
                    messageContent = message.content(),
                    wrapEventJson = null,
                    expiresAt = expiresAt,
                ),
            )
        }
        pendingPairingMessages[key] = message
        pendingPairingOutboundMeta[key] = message to expiresAt
    }

    private suspend fun persistPendingPairingApprovalLocked(approval: PendingApproval) {
        val link = approval.event.link
        val publication = publications[link.sessionId] ?: error("Confirmed link has no validated KeyPackage")
        deviceStores?.savePendingPairingApproval(
            PersistedPendingPairingApproval(
                sessionId = link.sessionId,
                keyPackageEventId = link.keyPackageEventId,
                keyPackageRef = link.keyPackageRef,
                deviceGroupId = link.deviceGroupId,
                welcomeSenderKey = link.welcomeSenderKey,
                existingDeviceSlot = link.existingDeviceSlot,
                keyPackageBytes = publication.keyPackageBytes,
                newDeviceSlot = publication.newDeviceSlot,
                approvedLabel = approval.approvedLabel,
                expiresAt = approval.expiresAt,
                pendingWelcomeEventId = approval.persistedWelcomeEventId,
            ),
        )
        pendingApprovals[link.sessionId] = approval
    }

    private suspend fun removePendingPairingApprovalLocked(sessionId: HexKey) {
        pendingApprovals.remove(sessionId)
        deviceStores?.removePendingPairingApproval(sessionId)
    }

    private suspend fun removePendingPairingOutboundLocked(sessionId: HexKey, phase: PairingPhase) {
        val key = sessionId to phase
        pendingPairingMessages.remove(key)
        pendingPairingWraps.remove(key)
        pendingPairingOutboundMeta.remove(key)
        if (phase == PairingPhase.CONFIRM_NEW) {
            deviceStores?.removePendingPairingOutbound(sessionId, phase.name)
        }
    }

    private suspend fun clearSessionPairingStateLocked(sessionId: HexKey) {
        pendingPairingWraps.keys.filter { it.first == sessionId }.forEach { pendingPairingWraps.remove(it) }
        pendingPairingMessages.keys.filter { it.first == sessionId }.forEach { pendingPairingMessages.remove(it) }
        pendingPairingOutboundMeta.keys.filter { it.first == sessionId }.forEach { pendingPairingOutboundMeta.remove(it) }
        pendingNewDeviceLinkedConfirm.remove(sessionId)
        pendingApprovals.remove(sessionId)
        signerBackoffByBucket.keys
            .filter { it.startsWith("wrap:$sessionId:") || it == "approve:$sessionId" }
            .forEach { signerBackoffByBucket.remove(it) }
        deviceStores?.removePendingPairingApproval(sessionId)
        deviceStores?.removePendingPairingOutboundForSession(sessionId)
    }

    private suspend fun publishPreparedWrap(
        sessionId: HexKey,
        phase: PairingPhase,
        wrap: GiftWrapEvent,
        publishRelays: Set<NormalizedRelayUrl>,
        label: String,
    ): Boolean {
        val ack = try {
            publisher.publish(wrap, publishRelays)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.w("$label failed: ${t.message}", t)
            false
        }
        if (ack) {
            pendingPairingWraps.remove(sessionId to phase)
        } else {
            logger.w("$label was not acknowledged")
        }
        return ack
    }

    /**
     * Wraps (outside [mutex] with bounded timeout and backoff) and publishes a retained pairing
     * message for ([sessionId], [phase]). On remote-signer failure, retains the message in
     * [pendingPairingMessages] with backoff; when [interactive] is true, rethrows the failure
     * so foreground UI displays exact signer feedback.
     */
    private suspend fun wrapAndPublishPendingPairing(
        sessionId: HexKey,
        phase: PairingPhase,
        interactive: Boolean,
    ): Boolean {
        val key = sessionId to phase
        val bucket = "wrap:$sessionId:$phase"
        val (existingWrap, messageToWrap, signNow, initialRelays) = mutex.withLock {
            if (!engine.isActive) {
                if (interactive) check(engine.isActive) { "The profile's Marmot engine has been retired" }
                return false
            }
            val ready = pendingPairingWraps[key]
            if (ready != null) {
                Quad(ready, null, clock(), relays())
            } else {
                val msg = pendingPairingMessages[key] ?: return true
                val now = clock()
                if (!interactive && isBackgroundSignerCoolingDownLocked(bucket, now)) {
                    return false
                }
                Quad(null, msg, now, emptySet())
            }
        }

        val wrapToPublish: GiftWrapEvent
        val publishRelays: Set<NormalizedRelayUrl>
        val label: String
        if (existingWrap != null) {
            wrapToPublish = existingWrap
            publishRelays = initialRelays
            label = "Pairing wrap ${existingWrap.id.take(8)}"
        } else {
            val message = checkNotNull(messageToWrap)
            val timeoutMs = if (interactive) signerInteractiveTimeoutMs else signerBackgroundTimeoutMs
            val wrapped = try {
                DeviceGroupDelivery.withSignerTimeout(timeoutMs, "wrap pairing ${message.kind}") {
                    DeviceGroupDelivery.wrapPairing(message, manager.signer, signNow)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
                mutex.withLock {
                    if (engine.isActive) {
                        if (failureKind != null) {
                            recordSignerFailureLocked(bucket, failureKind, clock())
                            logger.w("Deferring pairing wrap ${message.kind} after remote signer $failureKind: ${t.message}")
                        } else {
                            logger.w("Wrapping pairing ${message.kind} failed: ${t.message}", t)
                        }
                        refreshSnapshotLocked()
                    }
                }
                if (interactive) throw t
                return false
            }
            val installed = mutex.withLock {
                if (!engine.isActive) {
                    if (interactive) check(engine.isActive) { "The profile's Marmot engine has been retired" }
                    return false
                }
                clearSignerBackoffLocked(bucket)
                if (key !in pendingPairingMessages) {
                    // Session ended or cancelled while wrapping.
                    return false
                }
                pendingPairingMessages.remove(key)
                pendingPairingWraps[key] = wrapped
                val expiresAt = pendingPairingOutboundMeta[key]?.second ?: (clock() + PENDING_APPROVAL_TTL_SECS)
                pendingPairingOutboundMeta[key] = message to expiresAt
                if (phase == PairingPhase.CONFIRM_NEW) {
                    runCatching {
                        deviceStores?.savePendingPairingOutbound(
                            PersistedPendingPairingOutbound(
                                sessionId = sessionId,
                                phaseName = phase.name,
                                messageKind = message.kind,
                                messageContent = message.content(),
                                wrapEventJson = wrapped.toJson(),
                                expiresAt = expiresAt,
                            ),
                        )
                    }.onFailure { t ->
                        if (t is CancellationException) throw t
                        if (t is mobi.giza.compose.security.DatabaseStateRollbackException) throw t
                        logger.w("Failed persisting prepared pairing wrap for ${sessionId.take(8)}…: ${t.message}", t)
                    }
                }
                wrapped to relays()
            }
            wrapToPublish = installed.first
            publishRelays = installed.second
            label = "Pairing ${message.kind}"
        }

        val ack = try {
            publisher.publish(wrapToPublish, publishRelays)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.w("$label failed: ${t.message}", t)
            false
        }
        mutex.withLock {
            if (!engine.isActive) return false
            if (ack) {
                if (pendingPairingWraps[key] === wrapToPublish) {
                    removePendingPairingOutboundLocked(sessionId, phase)
                }
                updatePairingPendingAckAfterPublishLocked(sessionId, phase)
            } else {
                logger.w("$label was not acknowledged")
                armFallbackRetryPumpLocked()
            }
            refreshSnapshotLocked()
        }
        return ack
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun updatePairingPendingAckAfterPublishLocked(sessionId: HexKey, phase: PairingPhase) {
        when (phase) {
            PairingPhase.REVEAL -> {
                val cur = newDevicePhase
                if (cur is NewDevicePairingPhase.Comparing && cur.sessionId == sessionId && cur.revealPendingAck) {
                    newDevicePhase = cur.copy(revealPendingAck = false)
                }
            }
            PairingPhase.CONFIRM_NEW -> {
                val cur = newDevicePhase
                if (cur is NewDevicePairingPhase.WaitingForWelcome && cur.sessionId == sessionId && cur.confirmPendingAck) {
                    newDevicePhase = cur.copy(confirmPendingAck = false)
                }
            }
            PairingPhase.CONFIRM_EXISTING -> {
                val prompt = incomingPrompts[sessionId]
                if (prompt?.state is IncomingLinkRequestState.WaitingForNewDeviceConfirm) {
                    prompt.state = IncomingLinkRequestState.WaitingForNewDeviceConfirm(confirmPendingAck = false)
                }
            }
            else -> Unit
        }
    }

    private suspend fun wrapAndPublishBestEffortCancel(
        cancel: PairingMessage,
        publishRelays: Set<NormalizedRelayUrl>,
        now: Long,
    ): Boolean {
        val wrap = try {
            DeviceGroupDelivery.withSignerTimeout(signerBackgroundTimeoutMs, "wrap pairing cancel") {
                DeviceGroupDelivery.wrapPairing(cancel, manager.signer, now)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
            if (failureKind != null) {
                logger.w("Skipping best-effort pairing cancel ${cancel.kind} after remote signer $failureKind: ${t.message}")
            } else {
                logger.w("Skipping best-effort pairing cancel ${cancel.kind}: ${t.message}", t)
            }
            return false
        }
        return try {
            val ack = publisher.publish(wrap, publishRelays)
            if (!ack) logger.w("Pairing ${cancel.kind} was not acknowledged")
            ack
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Publishing pairing cancel ${cancel.kind} failed: ${t.message}", t)
            false
        }
    }

    /** Publishes this device's KeyPackage and starts one internal, explicitly confirmed pairing session. */
    suspend fun startPairing(): HexKey {
        engine.ensureRestored()
        val (existingSessionId, relaySet) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val currentSession = newDevice
            if (currentSession != null && currentSession.endReason() == null && currentSession.linked() == null) {
                val existingKey = currentSession.sessionId to PairingPhase.REQUEST
                val existingWrap = pendingPairingWraps[existingKey]
                if (existingWrap != null) {
                    val publishRelays = relays()
                    check(engine.isActive) { "The profile's Marmot engine has been retired" }
                    beforeRequestAdmissionHookForTest?.invoke()
                    withContext(NonCancellable) {
                        val ack = engine.withAdmittedDeviceGroupPublish(
                            onAdmitted = {},
                            publish = {
                                publishPreparedWrap(
                                    currentSession.sessionId,
                                    PairingPhase.REQUEST,
                                    existingWrap,
                                    publishRelays,
                                    "Pairing ${currentSession.requestMessage.kind}",
                                )
                            },
                        )
                        if (newDevice === currentSession && newDevicePhase is NewDevicePairingPhase.WaitingForAnswer) {
                            newDevicePhase = NewDevicePairingPhase.WaitingForAnswer(
                                sessionId = currentSession.sessionId,
                                requestPendingAck = !ack,
                            )
                        }
                    }
                }
                if (engine.isActive) {
                    refreshSnapshotLocked()
                } else {
                    _state.value = _state.value.copy(
                        newDevicePairing = newDevicePhase,
                        readError = DeviceGroupReadError.ENGINE_RETIRED,
                    )
                }
                currentSession.sessionId to emptySet()
            } else {
                val configured = relays()
                check(configured.isNotEmpty()) { "No device-group relays configured" }
                null to configured
            }
        }
        if (existingSessionId != null) return existingSessionId

        // Perform remote-signer KeyPackage generation and REQUEST wrapping OUTSIDE mutex so
        // slow/offline NIP-46 signers never block router state reads or MLS transitions.
        val keyPackage = try {
            DeviceGroupDelivery.withSignerTimeout(signerInteractiveTimeoutMs, "generate key package") {
                manager.generateKeyPackageEvent(relays = relaySet.toList())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
            if (failureKind != null) {
                mutex.withLock {
                    if (engine.isActive) {
                        recordSignerFailureLocked("startPairing", failureKind, clock())
                    }
                }
            }
            throw t
        }
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        check(publisher.publish(keyPackage, relaySet)) { "The device KeyPackage was not acknowledged" }
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        val bytes = Base64.decode(keyPackage.content)
        val ref = KeyPackageUtils.decodeKeyPackage(bytes).reference().toHexKey()
        val now = clock()
        val session = NewDevicePairing.start(manager.signer.pubKey, keyPackage.id, ref, now)
        // Build wrap before mutating session state so wrap-construction failures never stall newDevice.
        val requestWrap = try {
            DeviceGroupDelivery.withSignerTimeout(signerInteractiveTimeoutMs, "wrap pairing request") {
                DeviceGroupDelivery.wrapPairing(session.requestMessage, manager.signer, now)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
            if (failureKind != null) {
                mutex.withLock {
                    if (engine.isActive) {
                        recordSignerFailureLocked("startPairing", failureKind, clock())
                    }
                }
            }
            throw t
        }

        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            clearSignerBackoffLocked("startPairing")
            val concurrentSession = newDevice
            if (concurrentSession != null && concurrentSession.endReason() == null && concurrentSession.linked() == null) {
                refreshSnapshotLocked()
                return@withLock concurrentSession.sessionId
            }
            val publishRelays = relays()
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            beforeRequestAdmissionHookForTest?.invoke()
            // Engine admission lock linearizes session installation + REQUEST publication against
            // both cancelForWipe() and awaitDrained() across dispatchers before suspending in publish.
            withContext(NonCancellable) {
                val key = session.sessionId to PairingPhase.REQUEST
                val ack = engine.withAdmittedDeviceGroupPublish(
                    onAdmitted = {
                        pendingPairingWraps[key] = requestWrap
                        newDevice = session
                        linkedSessionId = null
                        newDevicePhase = NewDevicePairingPhase.WaitingForAnswer(
                            sessionId = session.sessionId,
                            requestPendingAck = true,
                        )
                        _state.value = _state.value.copy(newDevicePairing = newDevicePhase)
                    },
                    publish = {
                        publishPreparedWrap(
                            session.sessionId,
                            PairingPhase.REQUEST,
                            requestWrap,
                            publishRelays,
                            "Pairing ${session.requestMessage.kind}",
                        )
                    },
                )
                if (newDevice === session && newDevicePhase is NewDevicePairingPhase.WaitingForAnswer) {
                    newDevicePhase = NewDevicePairingPhase.WaitingForAnswer(
                        sessionId = session.sessionId,
                        requestPendingAck = !ack,
                    )
                }
                if (engine.isActive) {
                    refreshSnapshotLocked()
                } else {
                    _state.value = _state.value.copy(
                        newDevicePairing = newDevicePhase,
                        readError = DeviceGroupReadError.ENGINE_RETIRED,
                    )
                }
                session.sessionId
            }
        }
    }

    /** Answers a request only after its signed KeyPackage publication and decoded reference validate. */
    suspend fun answerPairing(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        val prep = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            prepareAnswerPairingLocked(sessionId).also {
                if (it != AnswerPrepResult.NEEDS_SEND) refreshSnapshotLocked()
            }
        }
        return when (prep) {
            AnswerPrepResult.ALREADY_ANSWERED -> true
            AnswerPrepResult.UNAVAILABLE -> false
            AnswerPrepResult.NEEDS_SEND -> wrapAndPublishPendingPairing(sessionId, PairingPhase.ANSWER, interactive = true)
        }
    }

    private suspend fun prepareAnswerPairingLocked(sessionId: HexKey): AnswerPrepResult {
        val key = sessionId to PairingPhase.ANSWER
        if (key in pendingPairingWraps || key in pendingPairingMessages) {
            return AnswerPrepResult.NEEDS_SEND
        }
        val now = clock()
        val request = existing().liveRequests(now).firstOrNull { it.sessionId == sessionId }
            ?: return AnswerPrepResult.UNAVAILABLE
        if (request.answered) return AnswerPrepResult.ALREADY_ANSWERED
        val prompt = incomingPrompts[sessionId]
        val row = database.marmotKeyPackageDao().getMarmotKeyPackageById(request.keyPackageEventId)
        val wire = database.nostrEventDao().getNostrEventById(request.keyPackageEventId)
        if (row == null || wire == null) {
            enqueueKeyPackageFetchIfNeeded(request.keyPackageEventId)
            return AnswerPrepResult.UNAVAILABLE
        }
        if (row.publicKey != manager.signer.pubKey ||
            wire.kind != KeyPackageEvent.KIND ||
            wire.pubKey != manager.signer.pubKey
        ) {
            cancelInvalidIncomingPromptLocked(sessionId, DeviceLinkEndReason.CANNOT_LINK)
            return AnswerPrepResult.UNAVAILABLE
        }
        val slot = wire.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
        if (slot == null || slot.length != 64 || slot.any { !it.isDigit() && it !in 'a'..'f' }) {
            cancelInvalidIncomingPromptLocked(sessionId, DeviceLinkEndReason.CANNOT_LINK)
            return AnswerPrepResult.UNAVAILABLE
        }
        val decoded = runCatching { KeyPackageUtils.decodeKeyPackage(row.tlsEncodedMarmotKeyPackage) }.getOrNull()
        if (decoded == null || decoded.reference().toHexKey() != request.keyPackageRef) {
            cancelInvalidIncomingPromptLocked(sessionId, DeviceLinkEndReason.CANNOT_LINK)
            return AnswerPrepResult.UNAVAILABLE
        }
        val trust = groups.trust()
        val roster = groups.roster()
        if (slot == trust.ownSlot || roster?.device(slot) != null) {
            // Own request echo or device already in roster: remove without counting as competing.
            existing().cancel(sessionId)
            incomingPrompts.remove(sessionId)
            return AnswerPrepResult.UNAVAILABLE
        }
        prompt?.slot = slot
        return try {
            val answer = existing().answer(
                sessionId,
                ExistingDevicePairing.PublishedKeyPackage(request.keyPackageEventId, request.keyPackageRef),
                now,
            )
            publications[sessionId] = Publication(row.tlsEncodedMarmotKeyPackage, slot)
            queuePendingPairingMessageLocked(sessionId, PairingPhase.ANSWER, answer, now)
            AnswerPrepResult.NEEDS_SEND
        } catch (e: PairingException) {
            applyPairingExceptionToPromptLocked(sessionId, e, now)
            AnswerPrepResult.UNAVAILABLE
        }
    }

    private suspend fun enqueueKeyPackageFetchIfNeeded(keyPackageEventId: HexKey) {
        if (keyPackageEventId in keyPackageFetchRequested) return
        try {
            val targets = KeyPackageByIdSync.targetRelayUrlsFor(database, manager.signer.pubKey)
            if (targets.isEmpty()) return
            keyPackageFetchHookForTest?.invoke(keyPackageEventId)
            KeyPackageByIdSync.enqueueFetchById(
                database = database,
                keyPackageEventId = keyPackageEventId,
                authorPublicKey = manager.signer.pubKey,
                ownerPublicKey = manager.signer.pubKey,
            )
            keyPackageFetchRequested.add(keyPackageEventId)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed to enqueue KeyPackage fetch ${keyPackageEventId.take(8)}: ${t.message}", t)
        }
    }

    private suspend fun cancelInvalidIncomingPromptLocked(sessionId: HexKey, reason: DeviceLinkEndReason) {
        existing?.cancel(sessionId)
        clearSessionPairingStateLocked(sessionId)
        incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(reason)
    }

    private fun applyPairingExceptionToPromptLocked(sessionId: HexKey, e: PairingException, now: Long) {
        val prompt = incomingPrompts[sessionId] ?: return
        prompt.state = when (e.error) {
            PairingError.COMPETING_REQUESTS -> IncomingLinkRequestState.CompetingRequests
            PairingError.RATE_LIMITED -> IncomingLinkRequestState.RateLimited(e.retryAt ?: now)
            PairingError.EXPIRED -> IncomingLinkRequestState.Ended(DeviceLinkEndReason.TIMED_OUT)
            PairingError.KEY_PACKAGE_MISMATCH -> IncomingLinkRequestState.Ended(DeviceLinkEndReason.CANNOT_LINK)
            PairingError.UNKNOWN_SESSION,
            PairingError.WRONG_STEP,
            PairingError.INVALID_GROUP_ID -> IncomingLinkRequestState.Ended(DeviceLinkEndReason.LINK_FAILED)
        }
    }

    /** Confirms the SAS match on the new device; idempotent on duplicate taps. */
    suspend fun confirmNewDevice(): Boolean {
        engine.ensureRestored()
        val (sessionIdForReveal, sessionIdForConfirm) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            ensurePendingPairingContinuationsLoadedLocked()
            val session = newDevice
            val activeSessionId = session?.sessionId ?: groups.trust().pendingLink?.link?.sessionId
            if (activeSessionId == null) {
                refreshSnapshotLocked()
                return false
            }
            val revealKey = activeSessionId to PairingPhase.REVEAL
            val confirmKey = activeSessionId to PairingPhase.CONFIRM_NEW
            val needsReveal = session != null && (revealKey in pendingPairingWraps || revealKey in pendingPairingMessages)
            val needsConfirm = confirmKey in pendingPairingWraps || confirmKey in pendingPairingMessages
            (if (needsReveal) activeSessionId else null) to (if (needsConfirm) activeSessionId else null)
        }
        if (sessionIdForReveal != null) {
            if (!wrapAndPublishPendingPairing(sessionIdForReveal, PairingPhase.REVEAL, interactive = true)) {
                return false
            }
        }
        if (sessionIdForConfirm != null) {
            return wrapAndPublishPendingPairing(sessionIdForConfirm, PairingPhase.CONFIRM_NEW, interactive = true)
        }

        val (confirmSessionId, immediateResult, expiredCancel) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice ?: return@withLock Triple(null, false, null).also { refreshSnapshotLocked() }
            if (newDevicePhase is NewDevicePairingPhase.WaitingForOtherDevice) {
                refreshSnapshotLocked()
                return@withLock Triple(null, false, null)
            }
            if (newDevicePhase is NewDevicePairingPhase.WaitingForWelcome ||
                newDevicePhase is NewDevicePairingPhase.FinishingFirstCommit ||
                newDevicePhase is NewDevicePairingPhase.Linked
            ) {
                refreshSnapshotLocked()
                return@withLock Triple(null, true, null)
            }
            val now = clock()
            val pendingLinked = pendingNewDeviceLinkedConfirm[session.sessionId]
            if (pendingLinked != null) {
                queuePendingPairingMessageLocked(session.sessionId, PairingPhase.CONFIRM_NEW, pendingLinked.second, now)
                groups.recordLink(pendingLinked.first, now)
                pendingNewDeviceLinkedConfirm.remove(session.sessionId)
                newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(session.sessionId, confirmPendingAck = true)
                refreshSnapshotLocked()
                return@withLock Triple(session.sessionId, null, null)
            }
            try {
                when (val confirmation = session.confirmMatch(now)) {
                    NewDevicePairing.Confirmation.Waiting -> {
                        newDevicePhase = NewDevicePairingPhase.WaitingForOtherDevice(session.sessionId)
                        refreshSnapshotLocked()
                        Triple(null, false, null)
                    }
                    is NewDevicePairing.Confirmation.Linked -> {
                        pendingNewDeviceLinkedConfirm[session.sessionId] = confirmation.link to confirmation.confirm
                        queuePendingPairingMessageLocked(session.sessionId, PairingPhase.CONFIRM_NEW, confirmation.confirm, now)
                        groups.recordLink(confirmation.link, now)
                        pendingNewDeviceLinkedConfirm.remove(session.sessionId)
                        newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(session.sessionId, confirmPendingAck = true)
                        refreshSnapshotLocked()
                        Triple(session.sessionId, null, null)
                    }
                }
            } catch (e: PairingException) {
                var cancelPayload: Triple<PairingMessage, Set<NormalizedRelayUrl>, Long>? = null
                if (e.error == PairingError.EXPIRED) {
                    val cancel = session.expire(now)
                    clearSessionPairingStateLocked(session.sessionId)
                    if (cancel != null) {
                        cancelPayload = Triple(cancel, relays(), now)
                    }
                    groups.cancelLink(session.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    newDevice = null
                }
                refreshSnapshotLocked()
                Triple(null, false, cancelPayload)
            }
        }
        if (expiredCancel != null) {
            wrapAndPublishBestEffortCancel(expiredCancel.first, expiredCancel.second, expiredCancel.third)
        }
        if (immediateResult != null) return immediateResult
        return wrapAndPublishPendingPairing(checkNotNull(confirmSessionId), PairingPhase.CONFIRM_NEW, interactive = true)
    }

    /** Rejects a mismatched SAS code on the new device and sends Cancel(MISMATCHED_CODE). */
    suspend fun rejectNewDeviceSas(): Boolean {
        engine.ensureRestored()
        val cancelToSend = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice ?: return false
            val now = clock()
            val cancel = try {
                session.rejectMatch(now)
            } catch (_: PairingException) {
                session.cancel()
            }
            clearSessionPairingStateLocked(session.sessionId)
            groups.cancelLink(session.sessionId)
            clearPendingInboundLinkWelcomesLocked()
            val publishRelays = if (cancel != null) relays() else emptySet()
            newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.CODES_DIFFER)
            newDevice = null
            refreshSnapshotLocked()
            cancel?.let { Triple(it, publishRelays, now) }
        }
        return if (cancelToSend != null) {
            wrapAndPublishBestEffortCancel(cancelToSend.first, cancelToSend.second, cancelToSend.third)
        } else {
            true
        }
    }

    /** Cancels an active or persisted pending link on the new device. */
    suspend fun cancelNewDevicePairing(): Boolean {
        engine.ensureRestored()
        val cancelToSend = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice
            val trustPending = groups.trust().pendingLink?.link
            val sessionId = session?.sessionId ?: trustPending?.sessionId
            var cancelPayload: Triple<PairingMessage, Set<NormalizedRelayUrl>, Long>? = null
            if (session != null) {
                val cancel = session.cancel()
                if (cancel != null) {
                    cancelPayload = Triple(cancel, relays(), clock())
                }
                newDevice = null
            }
            if (sessionId != null) {
                clearSessionPairingStateLocked(sessionId)
                groups.cancelLink(sessionId)
                clearPendingInboundLinkWelcomesLocked()
            }
            newDevicePhase = NewDevicePairingPhase.Ended(sessionId, DeviceLinkEndReason.CANCELLED)
            refreshSnapshotLocked()
            cancelPayload
        }
        return if (cancelToSend != null) {
            wrapAndPublishBestEffortCancel(cancelToSend.first, cancelToSend.second, cancelToSend.third)
        } else {
            true
        }
    }

    /** Resets a finished/failed new-device pairing UI state back to Idle. */
    suspend fun resetNewDevicePairingUi() {
        engine.ensureRestored()
        mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val current = newDevicePhase
            if (current is NewDevicePairingPhase.Ended || current is NewDevicePairingPhase.Linked) {
                newDevicePhase = NewDevicePairingPhase.Idle
                linkedSessionId = null
                refreshSnapshotLocked()
            }
        }
    }

    /** Confirms the SAS match on the existing device; idempotent on duplicate taps. */
    suspend fun confirmExistingDevice(
        sessionId: HexKey,
        label: String = DEFAULT_NEW_DEVICE_LABEL,
    ): Boolean {
        engine.ensureRestored()
        val answerPrep = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            prepareAnswerPairingLocked(sessionId).also {
                if (it == AnswerPrepResult.UNAVAILABLE) refreshSnapshotLocked()
            }
        }
        when (answerPrep) {
            AnswerPrepResult.UNAVAILABLE -> return false
            AnswerPrepResult.NEEDS_SEND -> {
                if (!wrapAndPublishPendingPairing(sessionId, PairingPhase.ANSWER, interactive = true)) {
                    return false
                }
            }
            AnswerPrepResult.ALREADY_ANSWERED -> Unit
        }

        val (needsSendExistingConfirm, readyResult, shouldPrepareTarget) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val confirmKey = sessionId to PairingPhase.CONFIRM_EXISTING
            if (confirmKey in pendingPairingWraps || confirmKey in pendingPairingMessages) {
                return@withLock Triple(true, null, false)
            }
            val currentPrompt = incomingPrompts[sessionId]
            if (currentPrompt?.state is IncomingLinkRequestState.WaitingForNewDeviceConfirm ||
                currentPrompt?.state is IncomingLinkRequestState.WaitingForFirstCommit ||
                currentPrompt?.state is IncomingLinkRequestState.Linked
            ) {
                refreshSnapshotLocked()
                return@withLock Triple(false, true, false)
            }
            val now = clock()
            val pairing = existing()
            if (pairing.competingRequests(now)) {
                markCompetingPromptsLocked(now)
                refreshSnapshotLocked()
                return@withLock Triple(false, false, false)
            }
            if (!pairing.canOfferLink(sessionId, now)) {
                refreshSnapshotLocked()
                return@withLock Triple(false, false, false)
            }
            val resolvedLabel = boundedDeviceLabel(label).ifBlank { DEFAULT_NEW_DEVICE_LABEL }
            currentPrompt?.approvedLabel = resolvedLabel
            Triple(false, null, true)
        }
        if (needsSendExistingConfirm) {
            return wrapAndPublishPendingPairing(sessionId, PairingPhase.CONFIRM_EXISTING, interactive = true)
        }
        if (readyResult != null) return readyResult
        if (!shouldPrepareTarget) return false

        // Build/fetch device-group target identity (may invoke signer for kind:450 founding proof)
        // OUTSIDE mutex so remote-signer waits never stall router state or MLS locks.
        val (groupId, signatureKey) = try {
            DeviceGroupDelivery.withSignerTimeout(signerInteractiveTimeoutMs, "confirm device group target") {
                groups.confirmTarget()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
            if (failureKind != null) {
                mutex.withLock {
                    if (engine.isActive) {
                        recordSignerFailureLocked("confirmTarget:$sessionId", failureKind, clock())
                    }
                }
            }
            throw t
        }

        val queuedConfirm = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            clearSignerBackoffLocked("confirmTarget:$sessionId")
            val confirmKey = sessionId to PairingPhase.CONFIRM_EXISTING
            if (confirmKey in pendingPairingWraps || confirmKey in pendingPairingMessages) {
                return@withLock true
            }
            val now = clock()
            val pairing = existing()
            if (pairing.competingRequests(now)) {
                markCompetingPromptsLocked(now)
                refreshSnapshotLocked()
                return@withLock false
            }
            if (!pairing.canOfferLink(sessionId, now)) {
                refreshSnapshotLocked()
                return@withLock false
            }
            try {
                val confirm = pairing.confirmLink(sessionId, groupId, signatureKey, now)
                queuePendingPairingMessageLocked(sessionId, PairingPhase.CONFIRM_EXISTING, confirm, now)
                incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForNewDeviceConfirm(confirmPendingAck = true)
                refreshSnapshotLocked()
                true
            } catch (e: PairingException) {
                applyPairingExceptionToPromptLocked(sessionId, e, now)
                refreshSnapshotLocked()
                false
            }
        }
        if (!queuedConfirm) return false
        return wrapAndPublishPendingPairing(sessionId, PairingPhase.CONFIRM_EXISTING, interactive = true)
    }

    /** Rejects an incoming pairing session due to SAS code mismatch on the existing device. */
    suspend fun rejectIncomingPairing(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        val cancelToSend = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val pairing = existing()
            val now = clock()
            clearSessionPairingStateLocked(sessionId)
            val cancel = try {
                pairing.rejectLink(sessionId, now)
            } catch (_: PairingException) {
                pairing.cancel(sessionId)
            }
            val publishRelays = if (cancel != null) relays() else emptySet()
            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(
                if (cancel?.reason == CancelReason.MISMATCHED_CODE) {
                    DeviceLinkEndReason.CODES_DIFFER
                } else {
                    DeviceLinkEndReason.CANCELLED
                },
            )
            reconcileLivePromptsAfterChangeLocked(now)
            refreshSnapshotLocked()
            cancel?.let { Triple(it, publishRelays, now) }
        }
        return if (cancelToSend != null) {
            wrapAndPublishBestEffortCancel(cancelToSend.first, cancelToSend.second, cancelToSend.third)
        } else {
            true
        }
    }

    /** Declines/dismisses an incoming pairing request on the existing device. */
    suspend fun declineIncomingPairing(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        val cancelToSend = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val pairing = existing()
            val now = clock()
            clearSessionPairingStateLocked(sessionId)
            val cancel = pairing.cancel(sessionId)
            val publishRelays = if (cancel != null) relays() else emptySet()
            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.DECLINED)
            reconcileLivePromptsAfterChangeLocked(now)
            refreshSnapshotLocked()
            cancel?.let { Triple(it, publishRelays, now) }
        }
        return if (cancelToSend != null) {
            wrapAndPublishBestEffortCancel(cancelToSend.first, cancelToSend.second, cancelToSend.third)
        } else {
            true
        }
    }

    /** Dismisses a finished or declined incoming pairing card from the UI list. */
    suspend fun dismissIncomingPrompt(sessionId: HexKey) {
        engine.ensureRestored()
        mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val state = incomingPrompts[sessionId]?.state
            if (state is IncomingLinkRequestState.Ended || state is IncomingLinkRequestState.Linked) {
                incomingPrompts.remove(sessionId)
                refreshSnapshotLocked()
            }
        }
    }

    /** Refreshes roster, link status, and pairing state; retains prior roster on read errors. */
    suspend fun refresh(): Boolean {
        engine.ensureRestored()
        drainDeferredKeyPackageRequestsOutsideLocks()
        drainPendingKeyPackageAppEventsOutsideLocks()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            engine.evictRejectedMaterializations()
            val relinkRecoveryError = retryRelinkCompletionIfPendingLocked()
            val reloadRecoveryError = !ensureDeviceGroupLoadedLocked()
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
            }
            refreshSnapshotLocked(historyRecoveryError = relinkRecoveryError || reloadRecoveryError).also {
                if (hasPendingContinuationsLocked()) {
                    engine.schedulePendingDeviceGroupContinuationDrain()
                }
                if (_state.value.historyStatus.hasPendingWork) {
                    engine.scheduleHistoryRecoveryPump(this)
                }
            }
        }
    }

    /** Periodic maintenance: expires timed-out sessions/links, retries pending wraps/Welcomes/first commit. */
    suspend fun tick() {
        tickInternal(armRoomSyncPump = true)
    }

    private suspend fun tickInternal(armRoomSyncPump: Boolean) {
        engine.ensureRestored()
        val (bestEffortCancels, pendingWrapKeys, pendingApprovalList) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            ensurePendingPairingContinuationsLoadedLocked()
            engine.evictRejectedMaterializations()
            val now = clock()
            val expiredOutboundKeys = pendingPairingOutboundMeta.entries
                .filter { (_, meta) -> now >= meta.second }
                .map { it.key }
            expiredOutboundKeys.forEach { (expiredSessionId, expiredPhase) ->
                removePendingPairingOutboundLocked(expiredSessionId, expiredPhase)
            }
            val cancels = ArrayList<Triple<PairingMessage, Set<NormalizedRelayUrl>, Long>>()
            var resolvedRelays: Set<NormalizedRelayUrl>? = null
            suspend fun targetRelays(): Set<NormalizedRelayUrl> =
                resolvedRelays ?: relays().also { resolvedRelays = it }

            newDevice?.let { session ->
                session.expire(now)?.let { cancel ->
                    clearSessionPairingStateLocked(session.sessionId)
                    cancels += Triple(cancel, targetRelays(), now)
                    groups.cancelLink(session.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    newDevice = null
                } ?: run {
                    if (session.endReason() == PairingEndReason.Timeout) {
                        clearSessionPairingStateLocked(session.sessionId)
                        groups.cancelLink(session.sessionId)
                        clearPendingInboundLinkWelcomesLocked()
                        newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                        newDevice = null
                    }
                }
            }
            val pairing = existing()
            pairing.expire(now).forEach { cancel ->
                clearSessionPairingStateLocked(cancel.sessionId)
                cancels += Triple(cancel, targetRelays(), now)
                incomingPrompts[cancel.sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.TIMED_OUT)
            }
            // Expire any pending approvals whose TTL elapsed while the remote signer stayed offline,
            // EXCEPT when a publish obligation or convergence window is still unresolved.
            val expiredApprovals = pendingApprovals.values.filter { now >= it.expiresAt }
            expiredApprovals.forEach { expired ->
                val expiredSessionId = expired.event.link.sessionId
                if (expiredSessionId in inFlightApprovalSessions) return@forEach
                val expiredGroupId = expired.cachedStaged?.staged?.nostrGroupId ?: groups.deviceGroupNostrId()
                if (isDeviceGroupApprovalUnresolvedLocked(expiredGroupId)) {
                    armFallbackRetryPumpLocked()
                    return@forEach
                }
                val staleWelcomeId = expired.cachedStaged?.persistedWelcomeEventId ?: expired.persistedWelcomeEventId
                val staleSlot = expired.cachedStaged?.newDeviceSlot ?: publications[expiredSessionId]?.newDeviceSlot
                val alreadyInRoster = if (staleSlot != null) {
                    try {
                        groups.roster()?.device(staleSlot) != null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    false
                }
                if (staleWelcomeId != null && !alreadyInRoster) {
                    deviceStores?.removePendingLinkWelcome(staleWelcomeId)
                }
                pendingApprovals.remove(expiredSessionId)
                clearSessionPairingStateLocked(expiredSessionId)
                val cancel = pairing.cancel(expiredSessionId) ?: PairingMessage.Cancel(expiredSessionId, CancelReason.TIMEOUT)
                cancels += Triple(cancel, targetRelays(), now)
                incomingPrompts[expiredSessionId]?.state =
                    IncomingLinkRequestState.Ended(DeviceLinkEndReason.TIMED_OUT)
            }
            // ExistingDevicePairing.tick() ends unanswered Requested sessions silently without emitting Cancel.
            incomingPrompts.forEach { (sessionId, prompt) ->
                if (prompt.state !is IncomingLinkRequestState.Ended &&
                    prompt.state !is IncomingLinkRequestState.Linked &&
                    prompt.state !is IncomingLinkRequestState.WaitingForFirstCommit
                ) {
                    pairing.endReason(sessionId)?.let { reason ->
                        prompt.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.of(reason))
                    }
                }
            }
            reconcileLivePromptsAfterChangeLocked(now)
            // Retry answering any single live unanswered request (e.g. KeyPackage just arrived or competing cleared).
            if (!pairing.competingRequests(now)) {
                pairing.liveRequests(now).filter { !it.answered }.forEach { req ->
                    prepareAnswerPairingLocked(req.sessionId)
                }
            }
            groups.trust().pendingLink?.let { pending ->
                if (now >= pending.waitUntil) {
                    groups.cancelLink(pending.link.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    if (newDevicePhase is NewDevicePairingPhase.WaitingForWelcome ||
                        newDevicePhase is NewDevicePairingPhase.WaitingForOtherDevice
                    ) {
                        newDevicePhase = NewDevicePairingPhase.Ended(pending.link.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    }
                }
            }
            val keys = (pendingPairingWraps.keys + pendingPairingMessages.keys).toList()
            val approvals = pendingApprovals.values.toList()
            Triple(cancels, keys, approvals)
        }

        // Execute all remote-signer pairing/Welcome wrap & unwrap operations OUTSIDE mutex.
        for ((cancel, publishRelays, cancelNow) in bestEffortCancels) {
            if (!engine.isActive) break
            wrapAndPublishBestEffortCancel(cancel, publishRelays, cancelNow)
        }
        for ((sessionId, phase) in pendingWrapKeys) {
            if (!engine.isActive) break
            wrapAndPublishPendingPairing(sessionId, phase, interactive = false)
        }
        for (approval in pendingApprovalList) {
            if (!engine.isActive) break
            approvePendingLink(approval, interactive = false)
        }
        flushPendingInboundLinkWelcomesOutsideMutex()
        drainDeferredKeyPackageRequestsOutsideLocks()
        drainPendingKeyPackageAppEventsOutsideLocks()

        val shouldFlushOutbox = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val now = clock()
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                groups.checkLinkDeadlines(now)?.let { staged ->
                    applyStagedWithoutSignerLocked(staged)
                }
            }
            groups.deviceGroupNostrId()?.let { groupId ->
                engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                    manager.retryPendingPublishObligations(onlyGroupId = groupId)
                }
            }
            flushPendingWelcomesLocked()
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
            }
            retryPendingSiblingWelcomesLocked(fromReplay = false)
            var recoveryError = retryRelinkCompletionIfPendingLocked()
            recoveryError = !ensureDeviceGroupLoadedLocked() || recoveryError
            completePendingFirstCommitLocked()
            recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
            recoveryError = deliverOwedHistoryLocked(now) || recoveryError
            recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
            recoveryError = importPendingHistoryLocked(now) || recoveryError
            refreshSnapshotLocked(historyRecoveryError = recoveryError)
            if (_state.value.historyStatus.hasPendingWork) {
                engine.scheduleHistoryRecoveryPump(this)
            }
            ensurePendingOutboundAppEventsLoadedLocked()
            val trustedGroupPresent = groups.deviceGroupNostrId() != null
            (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()) to trustedGroupPresent
        }
        val (hasOutbox, trustedGroupPresent) = shouldFlushOutbox
        if (hasOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        if (armRoomSyncPump && trustedGroupPresent) {
            engine.scheduleDeviceGroupRoomSyncPump(this)
        }
    }

    private sealed interface PlannedRoomSyncOp {
        val routingId: HexKey

        data class AddSibling(
            val localChatRoom: LocalChatRoom,
            override val routingId: HexKey,
            val mlsGroupIdHex: HexKey,
            val slot: HexKey,
            val ciphersuite: Int,
            val isGoverned: Boolean,
            val relayUrls: List<String>,
            val siblingWelcomeRelays: List<String>,
            val normalizedRelays: Set<NormalizedRelayUrl>,
        ) : PlannedRoomSyncOp

        data class RemoveLeaves(
            val localChatRoom: LocalChatRoom,
            override val routingId: HexKey,
            val leafIndices: List<Int>,
            val isGoverned: Boolean,
            val relayUrls: List<String>,
            val normalizedRelays: Set<NormalizedRelayUrl>,
        ) : PlannedRoomSyncOp

        data class RetagOwnLeaf(
            val localChatRoom: LocalChatRoom,
            override val routingId: HexKey,
            val isGoverned: Boolean,
            val relayUrls: List<String>,
            val normalizedRelays: Set<NormalizedRelayUrl>,
            val caps: com.vitorpamplona.mls.tree.Capabilities,
            val extensions: List<Extension>,
        ) : PlannedRoomSyncOp
    }

    private data class PlannedOutboundRoomSync(
        val operations: List<PlannedRoomSyncOp>,
        val hasAppEventsToFlush: Boolean,
        val madeProgress: Boolean,
        val needsMoreWork: Boolean,
    )

    internal suspend fun hasTrustedDeviceGroup(): Boolean = mutex.withLock {
        engine.isActive && groups.deviceGroupNostrId() != null
    }

    internal suspend fun syncRooms(): MarmotEngine.DeviceGroupRoomSyncPassResult {
        engine.ensureRestored()
        if (!engine.isActive) return MarmotEngine.DeviceGroupRoomSyncPassResult(needsMoreWork = false)
        val pass = runOutboundRoomSync(clock())
        var madeProgress = pass.madeProgress
        val hasAppOutbox = mutex.withLock {
            if (!engine.isActive) return MarmotEngine.DeviceGroupRoomSyncPassResult(needsMoreWork = false)
            ensurePendingOutboundAppEventsLoadedLocked()
            groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()
        }
        if (hasAppOutbox) {
            val flush = flushDeviceGroupOutboxInternal()
            if (flush.madeProgress) madeProgress = true
        }
        val (hasRemainingOutbox, remainingHistoryWork) = mutex.withLock {
            if (!engine.isActive) return MarmotEngine.DeviceGroupRoomSyncPassResult(needsMoreWork = false)
            val now = clock()
            var recoveryError = flushPendingHistoryDeliveriesLocked(now)
            recoveryError = deliverOwedHistoryLocked(now) || recoveryError
            recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
            recoveryError = importPendingHistoryLocked(now) || recoveryError
            refreshSnapshotLocked(historyRecoveryError = recoveryError)
            if (_state.value.historyStatus.hasPendingWork) {
                engine.scheduleHistoryRecoveryPump(this)
            }
            val outboxRemaining = groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()
            outboxRemaining to (_state.value.historyStatus.hasPendingWork || recoveryError)
        }
        if (hasRemainingOutbox) {
            val flush = flushDeviceGroupOutboxInternal()
            if (flush.madeProgress) madeProgress = true
        }
        val finalOutboxRemaining = mutex.withLock {
            engine.isActive && (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        return MarmotEngine.DeviceGroupRoomSyncPassResult(
            needsMoreWork = pass.needsMoreWork || finalOutboxRemaining || remainingHistoryWork,
            madeProgress = madeProgress,
        )
    }

    internal suspend fun runBackgroundRoomSyncPass(): MarmotEngine.DeviceGroupRoomSyncPassResult = syncRooms()

    private suspend fun finalizePendingSiblingAdd(obligationId: HexKey, now: Long): Boolean {
        val stores = deviceStores ?: return false
        return mutex.withLock {
            if (!engine.isActive) return@withLock false
            val trustedId = groups.deviceGroupNostrId() ?: return@withLock false
            val pending = stores.loadPendingSiblingAdds().firstOrNull {
                it.obligationId.equals(obligationId, ignoreCase = true)
            } ?: return@withLock false
            finalizePendingSiblingAddLocked(pending, trustedId, now)
        }
    }

    private suspend fun finalizePendingSiblingAddLocked(
        pending: PendingSiblingAdd,
        deviceGroupId: HexKey,
        now: Long,
    ): Boolean {
        val stores = deviceStores ?: return false
        ensurePendingOutboundAppEventsLoadedLocked()
        val swKey = "sw:${pending.obligationId.lowercase()}"
        if (!canEnqueueOutboundAppEventLocked(swKey)) {
            logger.w("Outbound device-group app event queue full (${pendingOutboundAppEvents.size}); deferring $swKey")
            return false
        }
        beforeFinalizePendingSiblingAddTransitionForTest?.invoke()
        val enqueued = engine.withStateTransition {
            val kpStore = stores.privateKeyPackages
            val kps = kpStore.load() ?: PrivateKeyPackages()
            val alreadyUsed = kps.used.any { it.ref.equals(pending.keyPackageRef, ignoreCase = true) }
            val updatedHeld = kps.held.filterNot { it.ref.equals(pending.keyPackageRef, ignoreCase = true) }
            val updatedUsed = if (alreadyUsed) {
                kps.used.filter { now < it.notAfter }
            } else {
                kps.used.filter { now < it.notAfter } +
                    PrivateKeyPackages.Ref(pending.keyPackageRef, pending.keyPackageNotAfter)
            }
            val existingRepair = kps.repairs.firstOrNull {
                it.toSlot.equals(pending.slot, ignoreCase = true) &&
                    it.chat.equals(pending.routingId, ignoreCase = true) &&
                    it.ref.equals(pending.keyPackageRef, ignoreCase = true)
            }
            val content = if (existingRepair != null) {
                existingRepair.content
            } else {
                val generation = groups.smallState().generations[pending.mlsGroupIdHex]
                val confirmed = generation == null
                val version = SiblingWelcome.choose(generation, null, confirmed)
                val swRelays = pending.relayUrls.distinct().take(SiblingWelcome.MAX_RELAYS)
                SiblingWelcome(
                    version = version,
                    from = groups.trust().ownSlot,
                    to = pending.slot,
                    invitationGeneration = generation,
                    inviter = null,
                    confirmed = confirmed,
                    keyPackageRef = pending.keyPackageRef,
                    welcome = pending.welcomeBytes,
                    relays = swRelays,
                ).content()
            }
            if (swKey !in pendingOutboundAppEvents) {
                if (!canEnqueueOutboundAppEventLocked(swKey)) {
                    logger.w("Outbound device-group app event queue full (${pendingOutboundAppEvents.size}); deferring $swKey")
                    return@withStateTransition false
                }
                val rumor = RumorAssembler.assembleRumor<Event>(
                    pubKey = manager.signer.pubKey,
                    ev = eventTemplate<Event>(
                        kind = MarmotDeviceGroupKinds.SIBLING_WELCOME,
                        description = content,
                        createdAt = now,
                    ) {},
                )
                if (!enqueueOutboundAppEventLocked(swKey, manager.buildGroupMessage(deviceGroupId, rumor).signedEvent)) {
                    return@withStateTransition false
                }
            }
            val updatedRepairs = if (existingRepair != null) {
                kps.repairs.filter { now < it.notAfter }
            } else {
                val repair = PrivateKeyPackages.Repair(
                    toSlot = pending.slot,
                    chat = pending.routingId,
                    ref = pending.keyPackageRef,
                    notAfter = pending.keyPackageNotAfter,
                    publishedAt = now,
                    content = content,
                )
                kps.repairs.filter { now < it.notAfter } + repair
            }
            if (existingRepair == null || updatedHeld.size != kps.held.size || updatedUsed.size != kps.used.size) {
                kpStore.save(
                    kps.copy(
                        held = updatedHeld,
                        used = updatedUsed,
                        repairs = updatedRepairs,
                    ),
                )
            }
            true
        }
        if (!enqueued) return false
        persistPendingOutboundAppEventsLocked()
        stores.recordOwedHistory(
            DeviceGroupWork.OwedHistory(
                chat = pending.routingId,
                slot = pending.slot,
                owedAt = now,
            ),
        )
        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(pending.routingId)
        stores.savePendingSignedStateWork(
            PendingSignedStateWork(
                kind = DeviceGroupStores.SIGNED_STATE_WORK_PUSH,
                chatRoomId = chatRoomId,
                targetSlot = pending.slot,
                createdAt = now,
            ),
        )
        engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
        // Only remove durable pending record AFTER Repair, kind:461 enqueue, OwedHistory,
        // and durable signed-state push obligation succeed.
        stores.removePendingSiblingAdd(pending.obligationId)
        drainSignedStateBestEffortLocked(deviceGroupId, now)
        return true
    }

    private suspend fun reconcilePendingSiblingAddsLocked(
        deviceGroupId: HexKey,
        now: Long,
    ): Pair<Boolean, Boolean> {
        val stores = deviceStores ?: return false to false
        val pendingAdds = stores.loadPendingSiblingAdds()
        if (pendingAdds.isEmpty()) return false to false
        val activeObligationIds = database.marmotPublishObligationDao()
            .getAll()
            .mapTo(HashSet()) { it.obligationId.lowercase() }
        var madeProgress = false
        var needsMoreWork = false
        for (pending in pendingAdds) {
            if (!engine.isActive) break
            val commitRow = database.marmotCommitResultDao().getMarmotCommitRequestById(pending.carrierId)
            when {
                commitRow?.deletedAt != null -> {
                    // Permanently superseded or discarded; never finalize invalid superseded welcomeBytes.
                    stores.removePendingSiblingAdd(pending.obligationId)
                }
                commitRow?.confirmedAt != null -> {
                    var restoreFailed = false
                    val liveMatches = engine.withStateTransition {
                        val deviceGroup = engine.groupManager.getGroup(deviceGroupId)
                            ?: return@withStateTransition false
                        val roster = DeviceRosterRules.rosterOf(deviceGroup.view().extensions)
                            ?: return@withStateTransition false
                        val liveGroup = engine.groupManager.getGroup(pending.routingId) ?: try {
                            engine.loadGroupInStateTransitionLocked(pending.routingId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            restoreFailed = true
                            logger.w(
                                "Failed reloading evicted room ${pending.routingId.take(8)}… for " +
                                    "PendingSiblingAdd ${pending.obligationId.take(8)}…; retrying: ${t.message}",
                                t,
                            )
                            null
                        } ?: return@withStateTransition false
                        if (!liveGroup.isLocalMember()) return@withStateTransition false
                        val siblingEligible = roster.devices.any { d ->
                            d.slot.equals(pending.slot, ignoreCase = true) &&
                                (d.status == DeviceStatusV1.ACTIVE || d.status == DeviceStatusV1.INACTIVE)
                        }
                        if (!siblingEligible) return@withStateTransition false
                        val view = liveGroup.view()
                        (0 until view.leafCount).any { idx ->
                            val leaf = view.leafNode(idx) ?: return@any false
                            view.memberIdentityHex(idx).equals(manager.signer.pubKey, ignoreCase = true) &&
                                DeviceTagV1.read(leaf, roster, deviceGroup.cipherSuite) == DeviceTagV1.Claim.Device(pending.slot)
                        }
                    }
                    if (!liveMatches) {
                        if (restoreFailed) {
                            // Transient reload failure on an evicted active room: keep pending add and retry on next pass.
                            needsMoreWork = true
                        } else {
                            // `loadGroupInStateTransitionLocked` returns null only when the room is absent from
                            // persisted storage or quarantined (`UnreadableMlsGroupStateException` /
                            // `MalformedSenderRatchetException`); transient reload errors throw and set
                            // `restoreFailed = true` above so they retry instead of dropping.
                            logger.w(
                                "Dropping stale confirmed PendingSiblingAdd ${pending.obligationId.take(8)}… " +
                                    "for ${pending.routingId.take(8)}… (room left, sibling removed, or leaf absent)",
                            )
                            stores.removePendingSiblingAdd(pending.obligationId)
                        }
                    } else if (finalizePendingSiblingAddLocked(pending, deviceGroupId, now)) {
                        madeProgress = true
                    } else {
                        needsMoreWork = true
                    }
                }
                pending.obligationId.lowercase() in activeObligationIds -> {
                    needsMoreWork = true
                }
                commitRow != null && commitRow.rejectedObligationBytes != null -> {
                    val ageSeconds = now - pending.createdAt
                    if (ageSeconds >= MAX_M9_PENDING_SIBLING_ADD_AGE_SECONDS) {
                        val expired = engine.withStateTransition {
                            stores.expireM9PendingSiblingAdd(
                                obligationId = pending.obligationId,
                                carrierId = pending.carrierId,
                                expiredAt = Instant.fromEpochSeconds(now),
                            )
                        }
                        if (expired) {
                            logger.w(
                                "Atomically expired M9-retained PendingSiblingAdd ${pending.obligationId.take(8)}… " +
                                    "for ${pending.routingId.take(8)}… (age=${ageSeconds}s)",
                            )
                        } else {
                            needsMoreWork = true
                        }
                    } else {
                        // Soft-discarded after relay rejection; retain for M9 exact-match echo recovery.
                        // MarmotEngine.recoverRejectedCommit re-arms scheduleDeviceGroupRoomSyncPump()
                        // directly when the exact echo lands.
                    }
                }
                else -> {
                    // Obligation is gone and commit is neither confirmed nor M9-recoverable.
                    stores.removePendingSiblingAdd(pending.obligationId)
                }
            }
        }
        return madeProgress to needsMoreWork
    }

    private suspend fun ensurePendingOutboundAppEventsLoadedLocked() {
        if (pendingOutboundAppEventsLoaded) return
        val stores = deviceStores
        if (stores != null) {
            stores.loadPendingOutboundAppEvents().forEach { persisted ->
                val signed = Event.fromJsonOrNull(persisted.eventJson) as? GroupEvent ?: return@forEach
                if (persisted.logicalKey !in pendingOutboundAppEvents) {
                    pendingOutboundAppEvents[persisted.logicalKey] = PendingOutboundAppEvent(
                        logicalKey = persisted.logicalKey,
                        signedEvent = signed,
                        ackKind = persisted.ackKind,
                        ackSlot = persisted.ackSlot,
                        ackTimestamp = persisted.ackTimestamp,
                    )
                }
            }
        }
        pendingOutboundAppEventsLoaded = true
    }

    private fun persistedOutboundAppEventsSnapshotLocked(): List<PersistedOutboundAppEvent> =
        pendingOutboundAppEvents.values.map { entry ->
            PersistedOutboundAppEvent(
                logicalKey = entry.logicalKey,
                eventJson = entry.signedEvent.toJson(),
                ackKind = entry.ackKind,
                ackSlot = entry.ackSlot,
                ackTimestamp = entry.ackTimestamp,
            )
        }

    private suspend fun persistPendingOutboundAppEventsLocked() {
        val stores = deviceStores ?: return
        stores.savePendingOutboundAppEvents(persistedOutboundAppEventsSnapshotLocked())
        outboundAppEventsDirty = false
    }

    private suspend fun persistPendingOutboundAppEventsWithFrostCustodyLocked(
        custodyState: FrostCustodyStoreState,
    ) {
        val stores = deviceStores
        if (stores != null) {
            stores.savePendingOutboundAppEventsWithFrostCustody(
                entries = persistedOutboundAppEventsSnapshotLocked(),
                custodyState = custodyState,
            )
            outboundAppEventsDirty = false
        } else {
            inMemoryFrostCustodyState = custodyState
            outboundAppEventsDirty = false
        }
    }

    private suspend fun persistPendingOutboundAppEventsWithFrostRemoteSigningLocked(
        remoteState: FrostRemoteSigningStoreState,
    ) {
        val stores = deviceStores
        if (stores != null) {
            stores.savePendingOutboundAppEventsWithFrostRemoteSigning(
                entries = persistedOutboundAppEventsSnapshotLocked(),
                remoteState = remoteState,
            )
            outboundAppEventsDirty = false
        } else {
            inMemoryFrostRemoteSigningState = remoteState
            outboundAppEventsDirty = false
        }
    }

    private suspend fun saveFrostCustodyAndRemoteSigningStateLocked(
        custodyState: FrostCustodyStoreState,
        remoteState: FrostRemoteSigningStoreState,
    ) {
        val stores = deviceStores
        if (stores != null) {
            stores.saveFrostCustodyAndRemoteSigningState(custodyState, remoteState)
        } else {
            inMemoryFrostCustodyState = custodyState
            inMemoryFrostRemoteSigningState = remoteState
        }
    }

    private fun canEnqueueOutboundAppEventLocked(logicalKey: String): Boolean =
        logicalKey in pendingOutboundAppEvents || pendingOutboundAppEvents.size < MAX_PENDING_OUTBOUND_APP_EVENTS

    private fun hasOutboundAppEventCapacityLocked(needed: Int): Boolean =
        needed.coerceAtLeast(0) <= (MAX_PENDING_OUTBOUND_APP_EVENTS - pendingOutboundAppEvents.size).coerceAtLeast(0)

    private fun enqueueOutboundAppEventLocked(
        logicalKey: String,
        signedEvent: GroupEvent,
        ackKind: Int = DeviceGroupStores.OUTBOUND_APP_ACK_NONE,
        ackSlot: HexKey = "",
        ackTimestamp: Long = 0L,
    ): Boolean {
        if (!canEnqueueOutboundAppEventLocked(logicalKey)) {
            logger.w("Outbound device-group app event queue full (${pendingOutboundAppEvents.size}); deferring $logicalKey")
            return false
        }
        pendingOutboundAppEvents[logicalKey] = PendingOutboundAppEvent(
            logicalKey = logicalKey,
            signedEvent = signedEvent,
            ackKind = ackKind,
            ackSlot = ackSlot,
            ackTimestamp = ackTimestamp,
        )
        outboundAppEventsDirty = true
        return true
    }

    private suspend fun maybeQueueKeyPackageRequestLocked(
        slot: HexKey,
        suite: MlsCiphersuite,
        now: Long,
    ): Boolean {
        val logicalKey = "kp-req:${slot.lowercase()}:${suite.id}"
        if (logicalKey in pendingOutboundAppEvents) return false
        if (!canEnqueueOutboundAppEventLocked(logicalKey)) return false
        val key = slot.lowercase() to suite.id
        val lastAt = lastKeyPackageRequestAt[key]
        if (lastAt != null && now - lastAt < KEY_PACKAGE_REQUEST_MIN_INTERVAL_SECS) {
            return false
        }
        val event = groups.requestKeyPackages(slot, KEY_PACKAGE_TARGET_PER_SIBLING, now, suite)
        if (!enqueueOutboundAppEventLocked(logicalKey, event.signedEvent)) return false
        lastKeyPackageRequestAt[key] = now
        return true
    }

    private fun pruneSignedStateThrottleMap(
        map: MutableMap<Pair<HexKey, HexKey>, Long>,
        now: Long,
    ) {
        map.entries.removeAll { (_, ts) -> now - ts >= DeviceGroupSignedStateBridge.REQUEST_MIN_INTERVAL_SECS }
        if (map.size >= MAX_SIGNED_STATE_THROTTLE_ENTRIES) {
            val oldestKey = map.minByOrNull { it.value }?.key
            if (oldestKey != null) map.remove(oldestKey)
        }
    }

    private suspend fun enqueueSignedStateSnapshotForChatRoomLocked(
        deviceGroupId: HexKey,
        chatRoomId: HexKey,
        targetSlot: HexKey,
        now: Long,
    ): SignedStateEnqueueResult {
        ensurePendingOutboundAppEventsLoadedLocked()
        val logicalKey = DeviceGroupSignedStateBridge.snapshotLogicalKey(chatRoomId, targetSlot)
        if (logicalKey in pendingOutboundAppEvents) {
            if (outboundAppEventsDirty) {
                persistPendingOutboundAppEventsLocked()
            }
            return SignedStateEnqueueResult.ENQUEUED
        }
        if (!canEnqueueOutboundAppEventLocked(logicalKey)) return SignedStateEnqueueResult.OUTBOX_FULL
        val rumor = DeviceGroupSignedStateBridge.buildSnapshotRumorForRoom(
            database = database,
            ownerPublicKey = manager.signer.pubKey,
            fromSlot = groups.trust().ownSlot,
            toSlot = targetSlot,
            chatRoomId = chatRoomId,
            nowSeconds = now,
        ) ?: return SignedStateEnqueueResult.NO_SIGNED_STATE
        val signedEvent = engine.withStateTransition { manager.buildGroupMessage(deviceGroupId, rumor).signedEvent }
        if (!enqueueOutboundAppEventLocked(logicalKey, signedEvent)) {
            return SignedStateEnqueueResult.OUTBOX_FULL
        }
        try {
            persistPendingOutboundAppEventsLocked()
        } catch (t: Throwable) {
            pendingOutboundAppEvents.remove(logicalKey)
            throw t
        }
        return SignedStateEnqueueResult.ENQUEUED
    }

    private suspend fun enqueueSignedStateRequestForChatRoomLocked(
        deviceGroupId: HexKey,
        chatRoomId: HexKey,
        targetSlot: HexKey,
        now: Long,
    ): SignedStateEnqueueResult {
        ensurePendingOutboundAppEventsLoadedLocked()
        val normalizedRoomId = chatRoomId.lowercase()
        if (database.groupKeyStateDao().getByChatRoomId(normalizedRoomId) != null) {
            return SignedStateEnqueueResult.NO_SIGNED_STATE
        }
        val logicalKey = DeviceGroupSignedStateBridge.requestLogicalKey(normalizedRoomId, targetSlot)
        if (logicalKey in pendingOutboundAppEvents) {
            if (outboundAppEventsDirty) {
                persistPendingOutboundAppEventsLocked()
            }
            return SignedStateEnqueueResult.ENQUEUED
        }
        if (!canEnqueueOutboundAppEventLocked(logicalKey)) return SignedStateEnqueueResult.OUTBOX_FULL
        val throttleKey = normalizedRoomId to targetSlot.lowercase()
        if (lastSignedStateRequestAt[throttleKey]?.let {
                now - it < DeviceGroupSignedStateBridge.REQUEST_MIN_INTERVAL_SECS
            } == true
        ) {
            return SignedStateEnqueueResult.ENQUEUED
        }
        val rumor = DeviceGroupSignedStateBridge.buildRequestRumorIfMissingKeyState(
            database = database,
            ownerPublicKey = manager.signer.pubKey,
            fromSlot = groups.trust().ownSlot,
            toSlot = targetSlot,
            chatRoomId = normalizedRoomId,
            nowSeconds = now,
        ) ?: return SignedStateEnqueueResult.NO_SIGNED_STATE
        val signedEvent = engine.withStateTransition { manager.buildGroupMessage(deviceGroupId, rumor).signedEvent }
        if (!enqueueOutboundAppEventLocked(logicalKey, signedEvent)) {
            return SignedStateEnqueueResult.OUTBOX_FULL
        }
        try {
            persistPendingOutboundAppEventsLocked()
        } catch (t: Throwable) {
            pendingOutboundAppEvents.remove(logicalKey)
            throw t
        }
        pruneSignedStateThrottleMap(lastSignedStateRequestAt, now)
        lastSignedStateRequestAt[throttleKey] = now
        return SignedStateEnqueueResult.ENQUEUED
    }

    private suspend fun recordSignedStateRequestIfMissingLocked(
        deviceGroupId: HexKey,
        routingId: HexKey,
        senderSlot: HexKey,
        now: Long,
    ): HexKey? {
        retryPendingAppEventsLocked(onlyGroupId = deviceGroupId)
        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(routingId).lowercase()
        if (database.groupKeyStateDao().getByChatRoomId(chatRoomId) != null) {
            return null
        }
        deviceStores?.savePendingSignedStateWork(
            PendingSignedStateWork(
                kind = DeviceGroupStores.SIGNED_STATE_WORK_REQUEST,
                chatRoomId = chatRoomId,
                targetSlot = senderSlot,
                createdAt = now,
            ),
        )
        return chatRoomId
    }

    private suspend fun drainPendingSignedStateWorkLocked(
        deviceGroupId: HexKey,
        now: Long,
    ): Pair<Boolean, Boolean> {
        val stores = deviceStores ?: return false to false
        val items = stores.loadPendingSignedStateWork()
        if (items.isEmpty()) return false to false
        val roster = engine.withStateTransition { groups.roster() } ?: return false to true
        var madeProgress = false
        var needsMoreWork = false
        for (item in items) {
            if (!engine.isActive) break
            if (now - item.createdAt > DeviceGroupSignedStateBridge.MAX_DEFERRED_SNAPSHOT_AGE_SECONDS) {
                stores.removePendingSignedStateWork(item.key)
                continue
            }
            val targetDevice = roster.device(item.targetSlot)
            val targetEligible = targetDevice != null &&
                (targetDevice.status == DeviceStatusV1.ACTIVE || targetDevice.status == DeviceStatusV1.INACTIVE)
            if (!targetEligible) {
                stores.removePendingSignedStateWork(item.key)
                continue
            }
            val result = try {
                when (item.kind) {
                    DeviceGroupStores.SIGNED_STATE_WORK_PUSH ->
                        enqueueSignedStateSnapshotForChatRoomLocked(deviceGroupId, item.chatRoomId, item.targetSlot, now)
                    DeviceGroupStores.SIGNED_STATE_WORK_REQUEST ->
                        enqueueSignedStateRequestForChatRoomLocked(deviceGroupId, item.chatRoomId, item.targetSlot, now)
                    else -> SignedStateEnqueueResult.NO_SIGNED_STATE
                }
            } catch (e: CancellationException) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                engine.scheduleDeviceGroupRoomSyncPump(this)
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Deferring signed-state work ${item.key} after transient failure: ${t.message}", t)
                needsMoreWork = true
                null
            }
            when (result) {
                SignedStateEnqueueResult.ENQUEUED -> {
                    stores.removePendingSignedStateWork(item.key)
                    madeProgress = true
                }
                SignedStateEnqueueResult.NO_SIGNED_STATE -> {
                    stores.removePendingSignedStateWork(item.key)
                }
                SignedStateEnqueueResult.OUTBOX_FULL -> {
                    needsMoreWork = true
                }
                null -> Unit
            }
        }
        return madeProgress to needsMoreWork
    }

    private suspend fun drainSignedStateBestEffortLocked(
        deviceGroupId: HexKey,
        now: Long,
    ) {
        val (madeProgress, needsMoreWork) = try {
            drainPendingSignedStateWorkLocked(deviceGroupId, now)
        } catch (e: CancellationException) {
            engine.schedulePendingDeviceGroupContinuationDrain()
            engine.scheduleDeviceGroupRoomSyncPump(this)
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Deferring group-signed state drain after transient failure: ${t.message}", t)
            false to true
        }
        if (madeProgress) {
            scheduleOutboxRetry()
        }
        if (needsMoreWork) {
            engine.schedulePendingDeviceGroupContinuationDrain()
            engine.scheduleDeviceGroupRoomSyncPump(this)
        }
    }

    private suspend fun dispatchSignedStateAppEventLocked(
        deviceGroupId: HexKey,
        senderSlot: HexKey,
        inner: Event,
        entryCreatedAt: Long,
        now: Long,
    ): AppEventDispatchOutcome = when (inner.kind) {
        DeviceGroupSignedStateBridge.SNAPSHOT_KIND -> {
            val snapshot = DeviceGroupSignedStateBridge.decodeSnapshot(inner.content) ?: return AppEventDispatchOutcome.DROP
            when (
                val outcome = DeviceGroupSignedStateBridge.applySnapshot(
                    database = database,
                    ownerPublicKey = manager.signer.pubKey,
                    expectedFromSlot = senderSlot,
                    ownSlot = groups.trust().ownSlot,
                    snapshot = snapshot,
                    nowSeconds = now,
                )
            ) {
                is DeviceGroupSignedStateBridge.ApplyOutcome.Applied -> AppEventDispatchOutcome.DROP
                DeviceGroupSignedStateBridge.ApplyOutcome.DeferRoomNotReady ->
                    if (now - entryCreatedAt > DeviceGroupSignedStateBridge.MAX_DEFERRED_SNAPSHOT_AGE_SECONDS) {
                        AppEventDispatchOutcome.DROP
                    } else {
                        AppEventDispatchOutcome.KEEP
                    }
                is DeviceGroupSignedStateBridge.ApplyOutcome.Rejected -> {
                    logger.w("Dropped group-signed state snapshot from ${senderSlot.take(8)}…: ${outcome.reason}")
                    AppEventDispatchOutcome.DROP
                }
            }
        }
        DeviceGroupSignedStateBridge.REQUEST_KIND -> {
            val request = DeviceGroupSignedStateBridge.decodeRequest(inner.content) ?: return AppEventDispatchOutcome.DROP
            if (!request.fromSlot.equals(senderSlot, ignoreCase = true) ||
                !request.toSlot.equals(groups.trust().ownSlot, ignoreCase = true)
            ) {
                return AppEventDispatchOutcome.DROP
            }
            val responseKey = request.roomId.lowercase() to senderSlot.lowercase()
            if (lastSignedStateResponseAt[responseKey]?.let {
                    now - it < DeviceGroupSignedStateBridge.REQUEST_MIN_INTERVAL_SECS
                } == true
            ) {
                return AppEventDispatchOutcome.DROP
            }
            when (enqueueSignedStateSnapshotForChatRoomLocked(deviceGroupId, request.roomId, senderSlot, now)) {
                SignedStateEnqueueResult.ENQUEUED -> {
                    pruneSignedStateThrottleMap(lastSignedStateResponseAt, now)
                    lastSignedStateResponseAt[responseKey] = now
                    scheduleOutboxRetry()
                    AppEventDispatchOutcome.DROP
                }
                SignedStateEnqueueResult.NO_SIGNED_STATE -> AppEventDispatchOutcome.DROP
                SignedStateEnqueueResult.OUTBOX_FULL -> {
                    if (now - entryCreatedAt > DeviceGroupSignedStateBridge.MAX_DEFERRED_SNAPSHOT_AGE_SECONDS) {
                        AppEventDispatchOutcome.DROP
                    } else {
                        engine.schedulePendingDeviceGroupContinuationDrain()
                        engine.scheduleDeviceGroupRoomSyncPump(this)
                        AppEventDispatchOutcome.KEEP
                    }
                }
            }
        }
        else -> AppEventDispatchOutcome.DROP
    }

    private suspend fun runOutboundRoomSync(now: Long): MarmotEngine.DeviceGroupRoomSyncPassResult =
        outboundRoomSyncMutex.withLock {
            val topUpDeferredOutsideLocks = if (engine.isActive && deviceStores != null) {
                runSiblingKeyPackageTopUpOutsideLocks(now)
            } else {
                false
            }
            val plan = mutex.withLock {
                if (!engine.isActive) return@withLock null
                planOutboundRoomSyncLocked(now)
            } ?: return@withLock MarmotEngine.DeviceGroupRoomSyncPassResult(needsMoreWork = topUpDeferredOutsideLocks)

            var madeProgress = plan.madeProgress
            var needsMoreWork = plan.needsMoreWork || topUpDeferredOutsideLocks

            if (plan.hasAppEventsToFlush) {
                val flushRes = flushDeviceGroupOutboxInternal()
                if (flushRes.madeProgress) madeProgress = true
                if (flushRes.hasRemainder) needsMoreWork = true
            }

            for (op in plan.operations) {
                if (!engine.isActive) break
                try {
                    when (op) {
                        is PlannedRoomSyncOp.AddSibling -> {
                            if (!engine.canPrepareLocalCommit(op.routingId) ||
                                !engine.inbound.convergenceStatus(op.routingId).allowsOutboundWork
                            ) {
                                needsMoreWork = true
                                continue
                            }
                            val added = addSiblingToRoom(op, now)
                            if (added) {
                                madeProgress = true
                            } else {
                                needsMoreWork = true
                            }
                        }

                        is PlannedRoomSyncOp.RemoveLeaves -> {
                            if (!engine.canPrepareLocalCommit(op.routingId) ||
                                !engine.inbound.convergenceStatus(op.routingId).allowsOutboundWork
                            ) {
                                needsMoreWork = true
                                continue
                            }
                            val removed = removeOwnRemovedDevicesInRoom(op)
                            if (removed) {
                                madeProgress = true
                            } else {
                                needsMoreWork = true
                            }
                        }

                        is PlannedRoomSyncOp.RetagOwnLeaf -> {
                            if (!engine.canPrepareLocalCommit(op.routingId) ||
                                !engine.inbound.convergenceStatus(op.routingId).allowsOutboundWork
                            ) {
                                needsMoreWork = true
                                continue
                            }
                            val retagged = retagOwnLeafInRoom(op)
                            if (retagged) {
                                madeProgress = true
                            } else {
                                needsMoreWork = true
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Outbound room sync failed for ${op.routingId.take(8)}…: ${t.message}", t)
                    needsMoreWork = true
                }
            }

            return@withLock MarmotEngine.DeviceGroupRoomSyncPassResult(
                needsMoreWork = needsMoreWork,
                madeProgress = madeProgress,
            )
        }

    private suspend fun planOutboundRoomSyncLocked(now: Long): PlannedOutboundRoomSync? {
        val ownPubKey = manager.signer.pubKey.lowercase()
        var roomLoadFailed = false
        val rooms = try {
            database.chatRoomDao().getChatRoomListByUserPublicKey(ownPubKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed loading rooms for outbound device-group sync: ${t.message}", t)
            roomLoadFailed = true
            emptyList()
        }

        ensurePendingOutboundAppEventsLoadedLocked()
        if (!inventoryRevisionsLoaded) {
            deviceStores?.loadInventoryRevisions()?.forEach { (slot, rev) ->
                lastInventoryRevision[slot] = maxOf(lastInventoryRevision[slot] ?: 0L, rev)
            }
            inventoryRevisionsLoaded = true
        }

        val context = engine.withStateTransition {
            val deviceGroupId = groups.deviceGroupNostrId() ?: return@withStateTransition null
            val trust = groups.trust()
            val deviceGroup = engine.groupManager.getGroup(deviceGroupId) ?: return@withStateTransition null
            val deviceView = deviceGroup.view()
            val roster = DeviceRosterRules.rosterOf(deviceView.extensions) ?: return@withStateTransition null
            val ownLeaf = deviceView.leafNode(deviceView.myLeafIndex) ?: return@withStateTransition null
            if (DeviceTagV1.read(ownLeaf, roster, deviceGroup.cipherSuite) != DeviceTagV1.Claim.Device(trust.ownSlot)) {
                return@withStateTransition null
            }
            deviceGroupId to trust
        } ?: return null
        val (deviceGroupId, trust) = context
        val (reconciledProgress, reconciledNeedsMoreWork) = reconcilePendingSiblingAddsLocked(
            deviceGroupId = deviceGroupId,
            now = now,
        )
        val (signedStateProgress, signedStateNeedsMoreWork) = drainPendingSignedStateWorkLocked(
            deviceGroupId = deviceGroupId,
            now = now,
        )
        val pendingAppEventsBackpressured = hasPendingAppEventsLocked() &&
            pendingOutboundAppEvents.size >= MAX_PENDING_OUTBOUND_APP_EVENTS
        val retriedAppEvents = if (!pendingAppEventsBackpressured && hasPendingAppEventsLocked()) {
            retryPendingAppEventsLocked(onlyGroupId = deviceGroupId)
        } else {
            false
        }
        if (retriedAppEvents) {
            engine.withStateTransition { groups.refresh() }
        }
        val pendingFrostCustodyAd = prepareLocalFrostCustodyAdvertisementLocked(trust.ownSlot, now, force = false)

        return engine.withStateTransition {
            val deviceGroup = engine.groupManager.getGroup(deviceGroupId) ?: return@withStateTransition null
            val deviceView = deviceGroup.view()
            val roster = DeviceRosterRules.rosterOf(deviceView.extensions) ?: return@withStateTransition null
            val madeSlots = (0 until deviceView.leafCount).mapNotNullTo(HashSet()) { idx ->
                deviceView.leafNode(idx)?.let { (DeviceTagV1.read(it, roster, deviceGroup.cipherSuite) as? DeviceTagV1.Claim.Device)?.slot }
            }
            val eligibleSiblings = roster.devices.filter { d ->
                d.slot != trust.ownSlot &&
                    d.slot in madeSlots &&
                    (d.status == DeviceStatusV1.ACTIVE || d.status == DeviceStatusV1.INACTIVE) &&
                    d.addToAllChats &&
                    trust.approvals.none { it.slot == d.slot && it.outcome != DeviceGroupTrust.Outcome.MADE }
            }
            val activeGroupIds = engine.groupManager.activeGroupIds().toSet()

            var outboxDeferred = false
            if (pendingOutboundAppEvents.keys.none { it.startsWith("pq-seed:") }) {
                if (hasOutboundAppEventCapacityLocked(roster.devices.size)) {
                    groups.accountPqSeedSendsDue(now).forEach { send ->
                        if (!enqueueOutboundAppEventLocked(
                                logicalKey = "pq-seed:${send.slot.lowercase()}",
                                signedEvent = send.event.signedEvent,
                                ackKind = DeviceGroupStores.OUTBOUND_APP_ACK_PQ_SEED,
                                ackSlot = send.slot,
                                ackTimestamp = now,
                            )
                        ) {
                            outboxDeferred = true
                        }
                    }
                } else {
                    outboxDeferred = true
                }
            }
            if ("heartbeat" !in pendingOutboundAppEvents) {
                if (canEnqueueOutboundAppEventLocked("heartbeat")) {
                    groups.heartbeatDue(now)?.let { hb ->
                        if (!enqueueOutboundAppEventLocked(
                                logicalKey = "heartbeat",
                                signedEvent = hb.signedEvent,
                                ackKind = DeviceGroupStores.OUTBOUND_APP_ACK_HEARTBEAT,
                                ackTimestamp = now,
                            )
                        ) {
                            outboxDeferred = true
                        }
                    }
                } else {
                    outboxDeferred = true
                }
            }
            var custodyStateToPersist: FrostCustodyStoreState? = null
            var custodyOutboxKey: String? = null
            var previousCustodyOutboxEntry: PendingOutboundAppEvent? = null
            if (pendingFrostCustodyAd != null) {
                val (nextCustodyState, ad) = pendingFrostCustodyAd
                val custodyKey = "frost-custody:${trust.ownSlot.lowercase()}"
                if (canEnqueueOutboundAppEventLocked(custodyKey)) {
                    val prevEntry = pendingOutboundAppEvents[custodyKey]
                    val rumor = RumorAssembler.assembleRumor<Event>(
                        pubKey = manager.signer.pubKey,
                        ev = eventTemplate<Event>(
                            kind = DeviceGroupFrostCustody.FROST_CUSTODY_KIND,
                            description = DeviceGroupFrostCustody.encodeAdvertisement(ad),
                            createdAt = now,
                        ) {},
                    )
                    if (enqueueOutboundAppEventLocked(custodyKey, manager.buildGroupMessage(deviceGroupId, rumor).signedEvent)) {
                        custodyStateToPersist = nextCustodyState
                        custodyOutboxKey = custodyKey
                        previousCustodyOutboxEntry = prevEntry
                    } else {
                        outboxDeferred = true
                    }
                } else {
                    outboxDeferred = true
                }
            }
            if (deviceStores == null) {
                if (hasOutboundAppEventCapacityLocked(roster.devices.size.coerceAtLeast(1))) {
                    if (isBackgroundSignerCoolingDownLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET, now)) {
                        outboxDeferred = true
                    } else {
                        try {
                            val handOffs = DeviceGroupDelivery.withSignerTimeout(
                                timeoutMs = signerBackgroundTimeoutMs,
                                operation = "top up sibling key packages",
                            ) {
                                groups.topUpSiblings(now)
                            }
                            clearSignerBackoffLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET)
                            handOffs.forEach { handOff ->
                                if (!enqueueOutboundAppEventLocked("topup:${handOff.signedEvent.id.lowercase()}", handOff.signedEvent)) {
                                    outboxDeferred = true
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
                            if (failureKind != null) {
                                recordSignerFailureLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET, failureKind, now)
                                logger.w("Deferring sibling KeyPackage top-up after remote signer $failureKind: ${t.message}")
                            } else {
                                logger.w("Deferring sibling KeyPackage top-up after error: ${t.message}", t)
                            }
                            outboxDeferred = true
                        }
                    }
                } else {
                    outboxDeferred = true
                }
            }
            val pendingRepairCount = deviceStores?.privateKeyPackages?.load()?.repairs?.size ?: 0
            if (pendingRepairCount > 0 && pendingOutboundAppEvents.keys.none { it.startsWith("sw-repair:") }) {
                if (hasOutboundAppEventCapacityLocked(pendingRepairCount)) {
                    groups.siblingWelcomeRepairs(now).forEach { repair ->
                        if (!enqueueOutboundAppEventLocked("sw-repair:${repair.signedEvent.id.lowercase()}", repair.signedEvent)) {
                            outboxDeferred = true
                        }
                    }
                } else {
                    outboxDeferred = true
                }
            }

            val inventoryUpdatesToPersist = ArrayList<Pair<HexKey, Long>>()
            // Publish or refresh post-link inventory for devices this device approved.
            roster.devices
                .filter { d ->
                    d.linkedBy == trust.ownSlot &&
                        d.announcedKeyPackage != null &&
                        d.slot in madeSlots &&
                        (d.status == DeviceStatusV1.ACTIVE || d.status == DeviceStatusV1.INACTIVE)
                }
                .forEach { target ->
                    val ref = target.announcedKeyPackage ?: return@forEach
                    val invPrefix = "inventory:${target.slot.lowercase()}:"
                    if (pendingOutboundAppEvents.keys.any { it.startsWith(invPrefix) }) return@forEach
                    val listed = ArrayList<String>()
                    var closed = 0L
                    for (chatId in activeGroupIds) {
                        if (chatId.equals(deviceGroupId, ignoreCase = true)) continue
                        val g = engine.groupManager.getGroup(chatId) ?: continue
                        val ext = g.view().extensions
                        val routing = AppDataDictionary.fromExtensionsOrEmpty(ext)[NostrRoutingV1.COMPONENT_ID]
                        val relays = routing?.let { runCatching { NostrRoutingV1.decode(it).relays }.getOrNull() }.orEmpty()
                        val accountClaims = (0 until g.view().leafCount).mapNotNull { idx ->
                            val leaf = g.view().leafNode(idx) ?: return@mapNotNull null
                            if (!g.view().memberIdentityHex(idx).equals(ownPubKey, ignoreCase = true)) {
                                null
                            } else {
                                DeviceTagV1.read(leaf, roster, deviceGroup.cipherSuite)
                            }
                        }
                        val place = MarmotDeviceGroupManager.inventoryPlace(
                            requiresAccountDevices = AccountDevicesV1.isRequired(ext),
                            siblingWelcomeRelays = relays.count { runCatching { NostrRoutingV1.requireValidRelayUrl(it) }.isSuccess },
                            accountLeaves = accountClaims.size,
                            holdsNewDevice = DeviceTagV1.Claim.Device(target.slot) in accountClaims,
                        )
                        // Match `MarmotDeviceGroupManager.chatInventory` bit-for-bit: iterate all active groups
                        // excluding `deviceGroupId` without filtering `MarmotGroupState` so producer-only changes
                        // (e.g., disbanded rooms) bump the fingerprint and advisory inventory revision.
                        when (place) {
                            MarmotDeviceGroupManager.InventoryPlace.LISTED -> listed += g.groupId.toHexKey()
                            MarmotDeviceGroupManager.InventoryPlace.CLOSED -> closed++
                        }
                    }
                    val fingerprint = "$ref:${listed.sorted().joinToString(",")}:$closed"
                    if (lastInventoryFingerprint[target.slot] != fingerprint) {
                        val listedChatCount = inventoryListedCountOverrideForTest ?: listed.size
                        val estimatedPages = estimateInventoryPages(listedChatCount)
                        if (!hasOutboundAppEventCapacityLocked(estimatedPages)) {
                            if (estimatedPages <= MAX_PENDING_OUTBOUND_APP_EVENTS) {
                                outboxDeferred = true
                            } else {
                                logger.w(
                                    "Deferring chat inventory for ${target.slot.take(8)}…: $estimatedPages pages exceeds outbound app event cap ($MAX_PENDING_OUTBOUND_APP_EVENTS)",
                                )
                            }
                            return@forEach
                        }
                        val nextRev = (lastInventoryRevision[target.slot] ?: 0L) + 1L
                        val invEvents = groups.chatInventory(target.slot, nextRev, now)
                        if (invEvents.isNotEmpty()) {
                            val addedKeys = ArrayList<String>()
                            var queuedAll = true
                            invEvents.forEachIndexed { idx, ev ->
                                val key = "$invPrefix$idx"
                                if (!enqueueOutboundAppEventLocked(key, ev.signedEvent)) {
                                    queuedAll = false
                                } else {
                                    addedKeys += key
                                }
                            }
                            if (queuedAll) {
                                lastInventoryRevision[target.slot] = nextRev
                                lastInventoryFingerprint[target.slot] = fingerprint
                                inventoryUpdatesToPersist += target.slot to nextRev
                            } else {
                                addedKeys.forEach { pendingOutboundAppEvents.remove(it) }
                                outboxDeferred = true
                            }
                        }
                    }
                }

            val smallState = groups.smallState()
            val operations = ArrayList<PlannedRoomSyncOp>()
            var needsMoreWork = roomLoadFailed ||
                reconciledNeedsMoreWork ||
                signedStateNeedsMoreWork ||
                pendingAppEventsBackpressured ||
                outboxDeferred
            var retagsPlanned = 0

            val fallbackRelayUrls = relays().map { it.url }
            val knownDeviceGroupIds = listOfNotNull(deviceGroupId, trust.trustedNostrGroupId)
                .map { it.lowercase() }
                .toSet()

            for (local in rooms) {
                val room = local.chatRoom
                if (!room.userPublicKey.equals(ownPubKey, ignoreCase = true)) continue
                if (room.leftGroupAt != null) {
                    engine.forgetKnownOrdinaryRoom(local.routingId)
                    continue
                }
                val routingId = local.routingId
                if (routingId.lowercase() in knownDeviceGroupIds || room.id.lowercase() in knownDeviceGroupIds) continue
                val group = engine.groupManager.getGroup(routingId) ?: continue
                if (!group.isLocalMember()) continue
                val view = group.view()
                val extensions = view.extensions
                if (DeviceRosterRules.rosterOf(extensions) != null) continue
                val marmotState = runCatching { MarmotGroupState.fromExtensions(extensions) }.getOrNull() ?: continue
                if (!marmotState.isCurrentProfile || marmotState.isDisbanded) continue
                if (!AccountDevicesV1.isRequired(extensions)) continue

                val isGoverned = GovernanceGate.isGoverned(group)
                val targetRelayUrls = (
                    group.roomRelays()
                        .ifEmpty { room.announcedRoomRelays() }
                        .ifEmpty { fallbackRelayUrls }
                    ).distinct()
                val normalizedRelays = targetRelayUrls.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }.toSet()
                if (normalizedRelays.isEmpty()) continue

                if (!engine.isActive) return@withStateTransition null
                if (!engine.canPrepareLocalCommit(routingId) ||
                    !engine.inbound.convergenceStatus(routingId).allowsOutboundWork
                ) {
                    needsMoreWork = true
                    continue
                }

                val claims = (0 until view.leafCount).mapNotNull { idx ->
                    val leaf = view.leafNode(idx) ?: return@mapNotNull null
                    if (!view.memberIdentityHex(idx).equals(ownPubKey, ignoreCase = true)) {
                        null
                    } else {
                        idx to DeviceTagV1.read(leaf, roster, deviceGroup.cipherSuite)
                    }
                }

                val goneLeafIndices = claims
                    .filter { (idx, claim) -> idx != view.myLeafIndex && claim is DeviceTagV1.Claim.RemovedSlot }
                    .map { it.first }
                if (goneLeafIndices.isNotEmpty()) {
                    operations += PlannedRoomSyncOp.RemoveLeaves(
                        localChatRoom = local,
                        routingId = routingId,
                        leafIndices = goneLeafIndices,
                        isGoverned = isGoverned,
                        relayUrls = targetRelayUrls,
                        normalizedRelays = normalizedRelays,
                    )
                    continue
                }

                val claimedSlots = claims.mapNotNullTo(HashSet()) { (_, claim) ->
                    (claim as? DeviceTagV1.Claim.Device)?.slot
                }
                val mlsGroupIdHex = group.groupId.toHexKey()
                val gen = smallState.generations[mlsGroupIdHex]
                val declined = gen != null && (smallState.held("$mlsGroupIdHex/invite/$gen") as? SmallStateItem.Invite)?.accept == false

                var scheduledAddForRoom = false
                if (!declined) {
                    val missingSiblings = eligibleSiblings.filter { it.slot !in claimedSlots }
                    if (missingSiblings.isNotEmpty()) {
                        val firstMissing = missingSiblings.first()
                        val suiteId = group.cipherSuite.id
                        if (groups.heldFrom(firstMissing.slot, now, suiteId) > 0) {
                            val swRelays = AppDataDictionary.fromExtensionsOrEmpty(extensions)[NostrRoutingV1.COMPONENT_ID]
                                ?.let { runCatching { NostrRoutingV1.decode(it).relays }.getOrNull() }
                                .orEmpty()
                                .ifEmpty { targetRelayUrls }
                            operations += PlannedRoomSyncOp.AddSibling(
                                localChatRoom = local,
                                routingId = routingId,
                                mlsGroupIdHex = mlsGroupIdHex,
                                slot = firstMissing.slot,
                                ciphersuite = suiteId,
                                isGoverned = isGoverned,
                                relayUrls = targetRelayUrls,
                                siblingWelcomeRelays = swRelays,
                                normalizedRelays = normalizedRelays,
                            )
                            scheduledAddForRoom = true
                            if (missingSiblings.size > 1) {
                                needsMoreWork = true
                            }
                        } else {
                            MlsCiphersuite.fromId(suiteId)?.let { suite ->
                                maybeQueueKeyPackageRequestLocked(firstMissing.slot, suite, now)
                            }
                            needsMoreWork = true
                        }
                    }
                }

                if (!scheduledAddForRoom && retagsPlanned < MAX_OWN_LEAF_RETAGS_PER_TICK) {
                    val myLeaf = view.leafNode(view.myLeafIndex)
                    val ownClaim = myLeaf?.let { DeviceTagV1.read(it, roster, deviceGroup.cipherSuite) }
                    if (myLeaf != null && ownClaim != DeviceTagV1.Claim.Device(trust.ownSlot)) {
                        val tag = groups.ownTagComponents(myLeaf.signatureKey).singleOrNull()
                        val caps = view.leafCapabilities(view.myLeafIndex)
                        if (tag != null && caps != null) {
                            val dictionary = AppDataDictionary.fromExtensionsOrEmpty(myLeaf.extensions)
                                .with(tag.componentId, tag.data)
                            val updatedExtensions = myLeaf.extensions.filterNot {
                                it.extensionType == AppDataDictionary.EXTENSION_TYPE
                            } + dictionary.toExtension()
                            operations += PlannedRoomSyncOp.RetagOwnLeaf(
                                localChatRoom = local,
                                routingId = routingId,
                                isGoverned = isGoverned,
                                relayUrls = targetRelayUrls,
                                normalizedRelays = normalizedRelays,
                                caps = caps,
                                extensions = updatedExtensions,
                            )
                            retagsPlanned++
                        } else {
                            needsMoreWork = true
                        }
                    }
                } else if (!scheduledAddForRoom && retagsPlanned >= MAX_OWN_LEAF_RETAGS_PER_TICK) {
                    val myLeaf = view.leafNode(view.myLeafIndex)
                    if (myLeaf != null &&
                        DeviceTagV1.read(myLeaf, roster, deviceGroup.cipherSuite) != DeviceTagV1.Claim.Device(trust.ownSlot)
                    ) {
                        needsMoreWork = true
                    }
                }
            }

            Triple(
                PlannedOutboundRoomSync(
                    operations = operations,
                    hasAppEventsToFlush = groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty(),
                    madeProgress = reconciledProgress || signedStateProgress || retriedAppEvents,
                    needsMoreWork = needsMoreWork,
                ),
                inventoryUpdatesToPersist,
                custodyStateToPersist?.let { Triple(it, custodyOutboxKey, previousCustodyOutboxEntry) },
            )
        }?.let { (plan, inventoryUpdates, custodyCommit) ->
            if (custodyCommit != null) {
                val (custodyStateToPersist, custodyOutboxKey, previousCustodyOutboxEntry) = custodyCommit
                try {
                    persistPendingOutboundAppEventsWithFrostCustodyLocked(custodyStateToPersist)
                } catch (t: Throwable) {
                    if (custodyOutboxKey != null) {
                        if (previousCustodyOutboxEntry == null) {
                            pendingOutboundAppEvents.remove(custodyOutboxKey)
                        } else {
                            pendingOutboundAppEvents[custodyOutboxKey] = previousCustodyOutboxEntry
                        }
                    }
                    throw t
                }
            }
            val leadershipQueued = runCatching {
                maybeEnqueueCeremonyLeadershipLocked(now)
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                logger.w("Failed to enqueue ceremony leadership sync: ${e.message}", e)
                false
            }
            if (outboundAppEventsDirty) {
                persistPendingOutboundAppEventsLocked()
            }
            inventoryUpdates.forEach { (slot, rev) ->
                deviceStores?.saveInventoryRevision(slot, rev)
            }
            plan.copy(hasAppEventsToFlush = plan.hasAppEventsToFlush || leadershipQueued)
        }
    }

    private suspend fun persistUngovernedCommitInTransaction(
        localChatRoom: LocalChatRoom,
        commitResult: CommitResult,
        obligationId: HexKey,
        relays: List<String>,
    ): GroupEvent {
        val encryptedContent = GroupEventEncryption.encrypt(
            commitResult.framedCommitBytes,
            commitResult.preCommitExporterSecret,
        )
        val template = GroupEvent.build(
            encryptedContentBase64 = encryptedContent,
            nostrGroupId = localChatRoom.routingId,
        )
        val ephemeralSigner = NostrSignerInternal(KeyPair())
        val commitEvent: GroupEvent = ephemeralSigner.sign(template)
        val createdAt = Instant.fromEpochSeconds(commitEvent.createdAt)
        val me = localChatRoom.chatRoom.userPublicKey
        database.nostrEventDao().upsert(
            NostrEvent(
                id = commitEvent.id,
                createdAt = createdAt,
                content = commitEvent.content,
                sig = commitEvent.sig,
                tags = commitEvent.tags,
                kind = commitEvent.kind,
                pubKey = commitEvent.pubKey,
            ),
        )
        database.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = commitEvent.id,
                createdAt = createdAt,
                encryptedContent = commitEvent.encryptedContent(),
                publicKey = commitEvent.pubKey,
                userPublicKey = me,
                expiresAt = commitEvent.expiration()?.let { Instant.fromEpochSeconds(it) },
                chatRoomId = localChatRoom.chatRoom.id,
                signature = commitEvent.sig,
            ),
        )
        database.marmotCommitResultDao().upsert(
            MarmotCommitResult.from(
                commitEventId = commitEvent.id,
                commitResult = commitResult,
                chatRoomId = localChatRoom.chatRoom.id,
                userPublicKey = me,
                peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                isOneMemberInitialGroupCreation = false,
                createdAt = createdAt,
                obligationId = obligationId,
            ),
        )
        database.broadcastNostrEventRequestDao().insert(
            relays.map { BroadcastNostrEventRequest(nostrEventId = commitEvent.id, relayURL = it) },
        )
        return commitEvent
    }

    private suspend fun addSiblingToRoom(
        op: PlannedRoomSyncOp.AddSibling,
        now: Long,
    ): Boolean {
        val stores = deviceStores ?: return false
        val held = mutex.withLock {
            if (!engine.isActive) return false
            stores.privateKeyPackages.load()?.held
                ?.filter {
                    it.fromSlot.equals(op.slot, ignoreCase = true) &&
                        now < it.notAfter &&
                        runCatching { KeyPackageUtils.decodeKeyPackage(it.keyPackage).cipherSuite }.getOrNull() == op.ciphersuite
                }
                ?.minByOrNull { it.notAfter }
        } ?: return false

        val keyPackageBytes = KeyPackageUtils.decodeKeyPackage(held.keyPackage).toTlsBytes()
        var persistedObligationId: HexKey? = null

        val confirmCallback: suspend () -> Unit = {
            val oblId = persistedObligationId
            if (oblId != null) {
                // PendingSiblingAdd is durable; dispatch asynchronously to preserve
                // the documented lock order (DeviceGroupRouter.mutex -> sideEffectsMutex).
                engine.launchEngineTask {
                    var shouldSchedulePump = true
                    try {
                        finalizePendingSiblingAdd(oblId, clock())
                    } catch (e: CancellationException) {
                        if (!engine.isActive || currentCoroutineContext()[Job]?.isCancelled == true) {
                            shouldSchedulePump = false
                            throw e
                        }
                        logger.w(
                            "Async sibling-add finalization hit dependency cancellation while active for ${oblId.take(8)}…; room-sync pump will retry: ${e.message}",
                            e,
                        )
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        shouldSchedulePump = false
                        logger.w(
                            "Async sibling-add finalization stopped after rollback exception for ${oblId.take(8)}…: ${e.message}",
                            e,
                        )
                    } catch (t: Throwable) {
                        if (!engine.isActive) {
                            shouldSchedulePump = false
                        } else {
                            logger.w(
                                "Async sibling-add finalization failed for ${oblId.take(8)}…; room-sync pump will retry: ${t.message}",
                                t,
                            )
                        }
                    } finally {
                        if (shouldSchedulePump && engine.isActive) {
                            engine.scheduleDeviceGroupRoomSyncPump(this@DeviceGroupRouter)
                        }
                    }
                }
            }
        }

        val (signedEvent, obligationId) = if (op.isGoverned) {
            val prepared = GovernanceManager.prepareAccountInternalDeviceCommit(
                database = database,
                localChatRoom = op.localChatRoom,
                relays = op.relayUrls,
                onConfirmed = confirmCallback,
                persistExtraInTransaction = { carrier, obligation, commitResult ->
                    val welcomeBytes = commitResult.welcomeBytes
                        ?: throw IllegalStateException("Governed sibling add commit produced no Welcome")
                    persistedObligationId = obligation.obligationId
                    stores.reserveKeyPackageAndSavePendingSiblingAddInTx(
                        PendingSiblingAdd(
                            obligationId = obligation.obligationId,
                            carrierId = carrier.id,
                            routingId = op.routingId,
                            mlsGroupIdHex = op.mlsGroupIdHex,
                            slot = op.slot,
                            keyPackageRef = held.ref,
                            keyPackageNotAfter = held.notAfter,
                            welcomeBytes = welcomeBytes,
                            relayUrls = op.siblingWelcomeRelays,
                            createdAt = now,
                        ),
                        now = now,
                    )
                },
            ) { clone ->
                clone.proposeAdd(keyPackageBytes)
            } ?: return false
            prepared.carrier to prepared.obligationId
        } else {
            var publishedEvent: GroupEvent? = null
            val (_, oblId) = try {
                engine.prepareGatedCommit(
                    routingId = op.routingId,
                    relays = op.relayUrls,
                    onConfirmed = confirmCallback,
                    persistInTransaction = { commitResult, preparedObligationId ->
                        val actualOblId = checkNotNull(preparedObligationId) {
                            "Missing obligationId for ungoverned sibling add"
                        }
                        val welcomeBytes = commitResult.welcomeBytes
                            ?: throw IllegalStateException("Ungoverned sibling add commit produced no Welcome")
                        publishedEvent = persistUngovernedCommitInTransaction(
                            localChatRoom = op.localChatRoom,
                            commitResult = commitResult,
                            obligationId = actualOblId,
                            relays = op.relayUrls,
                        )
                        persistedObligationId = actualOblId
                        stores.reserveKeyPackageAndSavePendingSiblingAddInTx(
                            PendingSiblingAdd(
                                obligationId = actualOblId,
                                carrierId = publishedEvent!!.id,
                                routingId = op.routingId,
                                mlsGroupIdHex = op.mlsGroupIdHex,
                                slot = op.slot,
                                keyPackageRef = held.ref,
                                keyPackageNotAfter = held.notAfter,
                                welcomeBytes = welcomeBytes,
                                relayUrls = op.siblingWelcomeRelays,
                                createdAt = now,
                            ),
                            now = now,
                        )
                    },
                ) { groupMgr, id ->
                    val live = checkNotNull(groupMgr.getGroup(id)) { "No live group for $id" }
                    val prior = live.saveState()
                    val copyState = if (prior.pendingProposals.isEmpty()) prior else prior.copy(pendingProposals = emptyList())
                    val copy = MlsGroup.restore(copyState, MarmotGroupPolicy)
                    copy.proposeAdd(keyPackageBytes)
                    val result = copy.commit()
                    MlsGroupManager.StagedCommit(result, prior, copy.saveState())
                }
            } catch (_: MarmotCommitPendingException) {
                return false
            } catch (_: MarmotConvergencePendingException) {
                return false
            } catch (_: MarmotMissingChatGroupException) {
                return false
            } catch (e: IllegalStateException) {
                if (e.message?.contains("Live group state changed") == true) return false
                throw e
            }
            val signed = publishedEvent ?: return false
            val actualOblId = oblId ?: return false
            signed to actualOblId
        }

        val acked = publisher.publish(signedEvent, op.normalizedRelays)
        if (!acked) return false

        val outcome = engine.confirmPublished(obligationId, signedEvent.id)
        runCatching {
            database.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(listOf(signedEvent.id))
        }
        return when (outcome) {
            MarmotEngine.CommitApplyOutcome.APPLIED,
            MarmotEngine.CommitApplyOutcome.ALREADY_APPLIED,
            -> {
                finalizePendingSiblingAdd(obligationId, now)
                true
            }
            MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE -> {
                val commitRow = database.marmotCommitResultDao().getMarmotCommitRequestById(signedEvent.id)
                when {
                    commitRow?.confirmedAt != null && commitRow.deletedAt == null -> {
                        // A concurrent broadcast worker already confirmed the commit first.
                        finalizePendingSiblingAdd(obligationId, now)
                        true
                    }
                    commitRow?.deletedAt != null -> {
                        stores.removePendingSiblingAdd(obligationId)
                        false
                    }
                    else -> false // Leave durable entry for reconcilePendingSiblingAddsLocked.
                }
            }
        }
    }

    private suspend fun removeOwnRemovedDevicesInRoom(op: PlannedRoomSyncOp.RemoveLeaves): Boolean {
        if (!op.isGoverned) {
            var publishedEvent: GroupEvent? = null
            val (_, obligationId) = try {
                engine.prepareGatedCommit(
                    routingId = op.routingId,
                    relays = op.relayUrls,
                    persistInTransaction = { commitResult, preparedObligationId ->
                        val actualOblId = checkNotNull(preparedObligationId) {
                            "Missing obligationId for ungoverned device removal"
                        }
                        publishedEvent = persistUngovernedCommitInTransaction(
                            localChatRoom = op.localChatRoom,
                            commitResult = commitResult,
                            obligationId = actualOblId,
                            relays = op.relayUrls,
                        )
                    },
                ) { groupMgr, id ->
                    val live = checkNotNull(groupMgr.getGroup(id)) { "No live group for $id" }
                    val prior = live.saveState()
                    val copyState = if (prior.pendingProposals.isEmpty()) prior else prior.copy(pendingProposals = emptyList())
                    val copy = MlsGroup.restore(copyState, MarmotGroupPolicy)
                    op.leafIndices.distinct().sorted().forEach(copy::proposeRemove)
                    val result = copy.commit()
                    MlsGroupManager.StagedCommit(result, prior, copy.saveState())
                }
            } catch (_: MarmotCommitPendingException) {
                return false
            } catch (_: MarmotConvergencePendingException) {
                return false
            } catch (_: MarmotMissingChatGroupException) {
                return false
            } catch (e: IllegalStateException) {
                if (e.message?.contains("Live group state changed") == true) return false
                throw e
            }
            val signedCommit = publishedEvent ?: return false
            val actualOblId = obligationId ?: return false
            if (!publisher.publish(signedCommit, op.normalizedRelays)) {
                return false
            }
            val outcome = engine.confirmPublished(actualOblId, signedCommit.id)
            runCatching {
                database.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(listOf(signedCommit.id))
            }
            return outcome != MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE
        }
        val prepared = GovernanceManager.prepareAccountInternalDeviceCommit(
            database = database,
            localChatRoom = op.localChatRoom,
            relays = op.relayUrls,
        ) { clone ->
            op.leafIndices.distinct().sorted().forEach(clone::proposeRemove)
        } ?: return false

        if (!publisher.publish(prepared.carrier, op.normalizedRelays)) {
            return false
        }
        val outcome = engine.confirmPublished(prepared.obligationId, prepared.carrier.id)
        runCatching {
            database.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(listOf(prepared.carrier.id))
        }
        return outcome != MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE
    }

    private suspend fun retagOwnLeafInRoom(op: PlannedRoomSyncOp.RetagOwnLeaf): Boolean {
        if (!op.isGoverned) {
            var publishedEvent: GroupEvent? = null
            val (_, obligationId) = try {
                engine.prepareGatedCommit(
                    routingId = op.routingId,
                    relays = op.relayUrls,
                    persistInTransaction = { commitResult, preparedObligationId ->
                        val actualOblId = checkNotNull(preparedObligationId) {
                            "Missing obligationId for ungoverned leaf retag"
                        }
                        publishedEvent = persistUngovernedCommitInTransaction(
                            localChatRoom = op.localChatRoom,
                            commitResult = commitResult,
                            obligationId = actualOblId,
                            relays = op.relayUrls,
                        )
                    },
                ) { groupMgr, id ->
                    val live = checkNotNull(groupMgr.getGroup(id)) { "No live group for $id" }
                    val prior = live.saveState()
                    val copyState = if (prior.pendingProposals.isEmpty()) prior else prior.copy(pendingProposals = emptyList())
                    val copy = MlsGroup.restore(copyState, MarmotGroupPolicy)
                    copy.advertiseInNextCommit(op.caps, op.extensions)
                    val result = copy.commit()
                    MlsGroupManager.StagedCommit(result, prior, copy.saveState())
                }
            } catch (_: MarmotCommitPendingException) {
                return false
            } catch (_: MarmotConvergencePendingException) {
                return false
            } catch (_: MarmotMissingChatGroupException) {
                return false
            } catch (e: IllegalStateException) {
                if (e.message?.contains("Live group state changed") == true) return false
                throw e
            }
            val signedCommit = publishedEvent ?: return false
            val actualOblId = obligationId ?: return false
            if (!publisher.publish(signedCommit, op.normalizedRelays)) {
                return false
            }
            val outcome = engine.confirmPublished(actualOblId, signedCommit.id)
            runCatching {
                database.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(listOf(signedCommit.id))
            }
            return outcome != MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE
        }

        val prepared = GovernanceManager.prepareAccountInternalDeviceCommit(
            database = database,
            localChatRoom = op.localChatRoom,
            relays = op.relayUrls,
            allowExemptSelfUpdate = true,
        ) { clone ->
            clone.advertiseInNextCommit(op.caps, op.extensions)
        } ?: return false

        if (!publisher.publish(prepared.carrier, op.normalizedRelays)) {
            return false
        }
        val outcome = engine.confirmPublished(prepared.obligationId, prepared.carrier.id)
        runCatching {
            database.broadcastNostrEventRequestDao().deleteUnfinishedByNostrEventIds(listOf(prepared.carrier.id))
        }
        return outcome != MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE
    }

    /**
     * Engine-owned post-restore history recovery (called directly from [MarmotEngine.ensureRestored]
     * without re-entering `ensureRestored()`).
     */
    internal suspend fun recoverHistoryAfterRestore(): DeviceGroupHistoryStatus = mutex.withLock {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        try {
            val now = clock()
            var recoveryError = retryRelinkCompletionIfPendingLocked()
            recoveryError = !ensureDeviceGroupLoadedLocked() || recoveryError
            recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
            recoveryError = deliverOwedHistoryLocked(now) || recoveryError
            recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
            recoveryError = importPendingHistoryLocked(now) || recoveryError
            val refreshed = refreshSnapshotLocked(historyRecoveryError = recoveryError)
            val status = _state.value.historyStatus
            if (!refreshed || recoveryError) status.copy(hasRecoveryError = true) else status
        } catch (e: CancellationException) {
            if (engine.isActive) {
                engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
            }
            throw e
        }
    }

    /** Explicitly drives owed history delivery, outbound retry, and kept-delivery import. */
    suspend fun syncHistory(): DeviceGroupHistoryStatus {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            try {
                val now = clock()
                var recoveryError = retryRelinkCompletionIfPendingLocked()
                recoveryError = !ensureDeviceGroupLoadedLocked() || recoveryError
                recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
                recoveryError = deliverOwedHistoryLocked(now) || recoveryError
                recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
                recoveryError = importPendingHistoryLocked(now) || recoveryError
                val refreshed = refreshSnapshotLocked(historyRecoveryError = recoveryError)
                val status = _state.value.historyStatus
                val effective = if (!refreshed || recoveryError) status.copy(hasRecoveryError = true) else status
                if (effective.hasPendingWork) {
                    engine.scheduleHistoryRecoveryPump(this)
                }
                effective
            } catch (e: CancellationException) {
                if (engine.isActive) {
                    engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
                }
                throw e
            }
        }
    }

    /**
     * Returns the per-object `file_key` brought by imported history for [ciphertextSha256] in
     * [nostrGroupId], scoped strictly to that named object and chat, or null if none is held.
     */
    suspend fun importedAttachmentFileKey(
        nostrGroupId: HexKey,
        ciphertextSha256: HexKey,
    ): ByteArray? {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            if (deviceStores?.isWorkScrubbedUntilRelink() == true) return@withLock null
            groups.importedFileKey(nostrGroupId, ciphertextSha256.lowercase())
                ?: groups.importedFileKey(nostrGroupId.lowercase(), ciphertextSha256.lowercase())
                ?: deviceStores?.loadOverflowAttachmentKey(nostrGroupId, ciphertextSha256)
                ?: deviceStores?.work?.load()?.attachmentKeys?.firstOrNull { key ->
                    key.chat.equals(nostrGroupId, ignoreCase = true) &&
                        key.ciphertextSha256.equals(ciphertextSha256, ignoreCase = true)
                }?.fileKey?.hexToByteArray()
        }
    }

    /** Renames a device in the roster; returns true when relay confirmed or label already matches. */
    suspend fun renameDevice(slot: HexKey, newLabel: String): Boolean {
        engine.ensureRestored()
        val trimmed = newLabel.trim()
        require(trimmed.isNotEmpty()) { "Device name cannot be blank" }
        require(trimmed.encodeToByteArray().size <= DeviceRosterV1.TEXT_MAX_BYTES) {
            "Device name exceeds ${DeviceRosterV1.TEXT_MAX_BYTES} UTF-8 bytes"
        }
        val (result, shouldFlushOutbox) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            val applied = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                val staged = groups.stageRename(slot, trimmed) ?: return@withStateTransition null
                applyStagedWithoutSignerLocked(staged)
            } ?: return@withLock true.also { refreshSnapshotLocked() } to false
            refreshSnapshotLocked()
            (applied.event != null) to groups.peekOutbox().isNotEmpty()
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return result
    }

    /** Toggles `keepWhileInactive` for [slot] via a roster update Commit. */
    suspend fun setKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean): Boolean {
        engine.ensureRestored()
        val (result, shouldFlushOutbox) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            val roster = checkNotNull(groups.roster()) { "Device roster is unavailable" }
            val entry = checkNotNull(roster.device(slot)) { "The roster does not list that device" }
            val nextSettings = if (keepWhileInactive) {
                entry.settings or DeviceEntryV1.KEEP_WHILE_INACTIVE
            } else {
                entry.settings and DeviceEntryV1.KEEP_WHILE_INACTIVE.inv()
            }
            if (nextSettings == entry.settings) {
                refreshSnapshotLocked()
                return@withLock true to false
            }
            val renameId = RandomInstance.bytes(DeviceRosterV1.RENAME_ID_SIZE).toHexKey()
            val updated = entry.copy(settings = nextSettings, renameId = renameId)
            val update = DeviceRosterUpdateV1.of(listOf(RosterOperationV1.SetDevice(updated))).encode()
            val applied = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                val staged = manager.groupManager.stageAppDataUpdate(nostrId, DeviceRosterV1.COMPONENT_ID, update)
                applyStagedWithoutSignerLocked(MarmotDeviceGroupManager.Staged(nostrId, staged))
            }
            refreshSnapshotLocked()
            (applied.event != null) to groups.peekOutbox().isNotEmpty()
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return result
    }

    /** Toggles `bringHistory` for [slot] via a roster update Commit. */
    suspend fun setBringHistory(slot: HexKey, bringHistory: Boolean): Boolean {
        engine.ensureRestored()
        val (result, shouldFlushOutbox) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            val roster = checkNotNull(groups.roster()) { "Device roster is unavailable" }
            val entry = checkNotNull(roster.device(slot)) { "The roster does not list that device" }
            val nextSettings = if (bringHistory) {
                entry.settings or DeviceEntryV1.BRING_HISTORY
            } else {
                entry.settings and DeviceEntryV1.BRING_HISTORY.inv()
            }
            if (nextSettings == entry.settings) {
                refreshSnapshotLocked()
                return@withLock true to false
            }
            val renameId = RandomInstance.bytes(DeviceRosterV1.RENAME_ID_SIZE).toHexKey()
            val updated = entry.copy(settings = nextSettings, renameId = renameId)
            val update = DeviceRosterUpdateV1.of(listOf(RosterOperationV1.SetDevice(updated))).encode()
            val applied = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                val staged = manager.groupManager.stageAppDataUpdate(nostrId, DeviceRosterV1.COMPONENT_ID, update)
                applyStagedWithoutSignerLocked(MarmotDeviceGroupManager.Staged(nostrId, staged))
            }
            refreshSnapshotLocked()
            (applied.event != null) to groups.peekOutbox().isNotEmpty()
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return result
    }

    /**
     * Scans this device's active FROST share holdings and, when changed or when a new sibling
     * finishes linking, broadcasts an authenticated [CeremonyCustodyPayloadV1]
     * (`kind = DeviceCeremonyLeadership.CUSTODY_SYNC_KIND`) over the private MLS Device Group so
     * every linked sibling resolves ceremony leadership from identical inputs.
     */
    suspend fun syncCeremonyLeadership(flushOutbox: Boolean = true): Boolean {
        engine.ensureRestored()
        val (queued, shouldFlush) = mutex.withLock {
            if (!engine.isActive) return@withLock false to false
            ensurePendingOutboundAppEventsLoadedLocked()
            val enqueued = maybeEnqueueCeremonyLeadershipLocked(clock())
            if (outboundAppEventsDirty) {
                persistPendingOutboundAppEventsLocked()
            }
            enqueued to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        if (flushOutbox && shouldFlush) {
            flushDeviceGroupOutboxInternal()
        }
        return queued
    }

    /**
     * Sets (or clears) an explicit anchor `deviceSlot` override for ceremony leadership and
     * replicates the bounded logical-version LWW update across all linked siblings over the
     * private MLS Device Group.
     */
    suspend fun setCeremonyAnchorSlot(anchorSlot: HexKey?, flushOutbox: Boolean = true): Boolean {
        engine.ensureRestored()
        val normalizedAnchor = anchorSlot?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (normalizedAnchor != null) {
            require(CeremonyCustodyPayloadV1.isValidHex64(normalizedAnchor)) {
                "Invalid ceremony anchor slot: $anchorSlot"
            }
        }
        val (updated, shouldFlush) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val stores = deviceStores ?: error("Device group stores unavailable")
            val trust = groups.trust()
            check(trust.trustsDeviceGroup && !trust.unlinked) { "No trusted device group" }
            val ownSlot = trust.ownSlot.lowercase()
            val now = clock()
            stores.updateCeremonyLeadership { latest ->
                check(latest.anchorVersion < CeremonyCustodyPayloadV1.MAX_ANCHOR_VERSION) {
                    "Ceremony anchor version limit reached"
                }
                val expectedStateSeq = maxOf(latest.localStateSeq, latest.reportedStateSeqBySlot[ownSlot] ?: 0L) + 1L
                latest.copy(
                    anchorSlot = normalizedAnchor,
                    anchorVersion = latest.anchorVersion + 1L,
                    anchorSetBySlot = ownSlot,
                    localAnchorPendingStateSeq = expectedStateSeq,
                    lastPublishedFingerprint = null,
                    lastPublishedStateFingerprint = null,
                )
            }
            ensurePendingOutboundAppEventsLoadedLocked()
            val enqueued = maybeEnqueueCeremonyLeadershipLocked(now)
            if (outboundAppEventsDirty) {
                persistPendingOutboundAppEventsLocked()
            }
            enqueued to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        if (flushOutbox && shouldFlush) {
            flushDeviceGroupOutboxInternal()
        }
        return updated
    }

    /**
     * Enqueues a [DeviceCeremonyLeadership.CUSTODY_SYNC_KIND] app event when this device's active
     * share generations, non-holder attestations, anchor policy, or roster `madeSlots` have changed
     * since the last published snapshot.
     *
     * Crash-safety: persists `selfYieldedGenerations` before enqueueing and persists
     * `pendingOutboundAppEvents` BEFORE saving `lastPublishedFingerprint` so a crash between writes
     * can never strand an unsent custody update or lose a monotonic non-holder commitment.
     *
     * Must be called under [mutex] and OUTSIDE `engine.withStateTransition`.
     */
    private suspend fun maybeEnqueueCeremonyLeadershipLocked(now: Long): Boolean {
        val stores = deviceStores ?: return false
        if (!engine.isActive) return false
        val snapshot = engine.withStateTransition {
            val deviceGroupId = groups.deviceGroupNostrId() ?: return@withStateTransition null
            val trust = groups.trust()
            if (!trust.trustsDeviceGroup || trust.unlinked) return@withStateTransition null
            val deviceGroup = engine.groupManager.getGroup(deviceGroupId) ?: return@withStateTransition null
            val deviceView = deviceGroup.view()
            val roster = DeviceRosterRules.rosterOf(deviceView.extensions) ?: return@withStateTransition null
            val ownLeaf = deviceView.leafNode(deviceView.myLeafIndex) ?: return@withStateTransition null
            if (DeviceTagV1.read(ownLeaf, roster, deviceGroup.cipherSuite) != DeviceTagV1.Claim.Device(trust.ownSlot)) {
                return@withStateTransition null
            }
            val madeSlots = (0 until deviceView.leafCount).mapNotNullTo(HashSet()) { idx ->
                deviceView.leafNode(idx)?.let {
                    (DeviceTagV1.read(it, roster, deviceGroup.cipherSuite) as? DeviceTagV1.Claim.Device)?.slot?.lowercase()
                }
            }
            val rosterSlots = roster.devices
                .filter { it.status != DeviceStatusV1.LEAVING && it.status != DeviceStatusV1.MOVED }
                .mapTo(HashSet()) { it.slot.lowercase() }
            Triple(deviceGroupId, trust.ownSlot.lowercase(), madeSlots to rosterSlots)
        } ?: return false
        val (deviceGroupId, ownSlot, slotSets) = snapshot
        val (madeSlots, rosterSlots) = slotSets
        val current = DeviceCeremonyLeadership.pruneDepartedSlots(stores.loadCeremonyLeadership(), rosterSlots)
        val siblingHoldings = current.reportedHoldingsBySlot.filterKeys { !it.equals(ownSlot, ignoreCase = true) }
        val localShares = DeviceCeremonyLeadership.localShareSnapshot(
            database = database,
            userPublicKey = manager.signer.pubKey,
            knownSiblingHoldings = siblingHoldings,
        )
        val nextSelfYielded = current.selfYieldedGenerations.toMutableMap()
        localShares.nonHolderGenerations.forEach { (keyId, gen) ->
            val existing = nextSelfYielded[keyId]
            if (existing == null || gen < existing) {
                nextSelfYielded[keyId] = gen
            }
        }
        val nextSelfYieldRank = current.selfYieldRankByKey.toMutableMap()
        localShares.nonHolderGenerations.forEach { (keyId, nonHolderGen) ->
            var minRank = maxOf(1, nextSelfYieldRank[keyId] ?: 1)
            siblingHoldings.forEach { (siblingSlot, genByKey) ->
                if (genByKey[keyId] == nonHolderGen) {
                    val siblingYielded = current.reportedYieldedBySlot[siblingSlot]?.get(keyId)?.let { it in 0..nonHolderGen } == true
                    val holderRank = if (siblingYielded) {
                        maxOf(1, current.reportedYieldRankBySlot[siblingSlot]?.get(keyId) ?: 1)
                    } else {
                        0
                    }
                    minRank = maxOf(minRank, holderRank + 1)
                }
            }
            nextSelfYieldRank[keyId] = minRank
        }
        val snapshotPinned = current.pinnedDkgLeaderBySession
        val activePinnedForWire = linkedMapOf<HexKey, PinnedDkgLeader>()
        for ((sessionId, pin) in snapshotPinned) {
            val isTerminal = DeviceCeremonyLeadership.isTerminalCeremonySession(database, sessionId, stores.ownerPublicKey) == true
            if (!isTerminal && activePinnedForWire.size < CeremonyCustodyPayloadV1.MAX_HELD_KEYS) {
                activePinnedForWire[sessionId] = pin
            }
        }
        val currentRosterEpoch = manager.groupManager.getGroup(deviceGroupId)?.epoch ?: 0L
        val stateFingerprintRaw = buildString {
            append(ownSlot).append('|')
            append(currentRosterEpoch).append('|')
            append(localShares.heldGenerations.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }).append('|')
            append(localShares.nonHolderGenerations.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }).append('|')
            append(nextSelfYielded.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }).append('|')
            append(nextSelfYieldRank.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }).append('|')
            append(current.anchorSlot.orEmpty()).append('|')
            append(current.anchorVersion).append('|')
            append(current.anchorSetBySlot.orEmpty()).append('|')
            append(
                activePinnedForWire.entries
                    .sortedBy { it.key }
                    .joinToString(",") { "${it.key}:${it.value.slot}:${it.value.anchorVersion}" },
            ).append('|')
            append(madeSlots.sorted().joinToString(","))
        }
        val stateFingerprint = sha256(stateFingerprintRaw.encodeToByteArray()).toHexKey()
        val observedStateSeqBySlot = current.reportedStateSeqBySlot
            .filterKeys { slot ->
                !slot.equals(ownSlot, ignoreCase = true) &&
                    slot.lowercase() in rosterSlots &&
                    (
                        current.hasReportedRetractedYield(slot) ||
                            (
                                current.anchorVersion > 0L && (
                                    current.anchorSetBySlot.equals(slot, ignoreCase = true) ||
                                        current.anchorSlot.equals(slot, ignoreCase = true)
                                    )
                                )
                        )
            }
            .filterValues { it > 0L }
        val ackFingerprint = observedStateSeqBySlot.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}:${it.value}" }
        val fingerprint = sha256("$stateFingerprint||$ackFingerprint".encodeToByteArray()).toHexKey()
        if (fingerprint == current.lastPublishedFingerprint) {
            return false
        }
        val logicalKey = "ceremony-custody"
        if (!canEnqueueOutboundAppEventLocked(logicalKey)) {
            return false
        }
        val nextSeq = maxOf(current.localSeq, current.reportedSeqBySlot[ownSlot] ?: 0L) + 1L
        val contentChanged = stateFingerprint != current.lastPublishedStateFingerprint ||
            localShares.heldGenerations.keys.any { it !in current.localHeldSinceStateSeq }
        val nextStateSeq = if (contentChanged) {
            maxOf(current.localStateSeq, current.reportedStateSeqBySlot[ownSlot] ?: 0L) + 1L
        } else {
            current.localStateSeq
        }
        val prevOwnHoldings = current.reportedHoldingsBySlot[ownSlot].orEmpty()
        val nextLocalHeldSince = linkedMapOf<HexKey, Long>()
        localShares.heldGenerations.forEach { (keyId, heldGen) ->
            val existingSince = current.localHeldSinceStateSeq[keyId]
            nextLocalHeldSince[keyId] = if (existingSince == null || prevOwnHoldings[keyId] != heldGen) {
                nextStateSeq
            } else {
                existingSince
            }
        }
        // Monotonic sequence burn + self-yield/rank commitment: atomically persist `localSeq = nextSeq`,
        // `localStateSeq = nextStateSeq`, `localHeldSinceStateSeq`, `selfYieldedGenerations`, and
        // `selfYieldRankByKey` under `ceremonyLeadershipMutex` BEFORE enqueueing/publishing the
        // outbound custody event (preserving any concurrently committed `pinnedDkgLeaderBySession`
        // and keeping `lastPublishedFingerprint` / `lastPublishedStateFingerprint` unchanged until
        // after outbox persistence). If the final config save fails after queueing, retries advance
        // to `nextSeq + 1` instead of reusing `nextSeq` and getting dropped by siblings as stale.
        stores.updateCeremonyLeadership { latest ->
            val mergedYielded = latest.selfYieldedGenerations.toMutableMap()
            nextSelfYielded.forEach { (keyId, gen) ->
                val existing = mergedYielded[keyId]
                if (existing == null || gen < existing) mergedYielded[keyId] = gen
            }
            val mergedRanks = latest.selfYieldRankByKey.toMutableMap()
            nextSelfYieldRank.forEach { (keyId, rank) ->
                val existing = mergedRanks[keyId]
                if (existing == null || rank > existing) mergedRanks[keyId] = rank
            }
            val adjustedAnchorPending = if (
                latest.localAnchorPendingStateSeq > 0L &&
                latest.anchorSetBySlot.equals(ownSlot, ignoreCase = true) &&
                latest.localAnchorPendingStateSeq > nextStateSeq
            ) {
                nextStateSeq
            } else {
                latest.localAnchorPendingStateSeq
            }
            val nextObservedEpoch = if (currentRosterEpoch > 0L) currentRosterEpoch else latest.observedRosterEpoch
            val nextObservedEpochSince = if (currentRosterEpoch > 0L && latest.observedRosterEpoch != currentRosterEpoch) {
                kotlin.time.Clock.System.now().epochSeconds
            } else {
                latest.observedRosterEpochSinceEpochSeconds
            }
            latest.copy(
                observedRosterEpoch = nextObservedEpoch,
                observedRosterEpochSinceEpochSeconds = nextObservedEpochSince,
                localSeq = maxOf(latest.localSeq, nextSeq),
                localStateSeq = maxOf(latest.localStateSeq, nextStateSeq),
                localAnchorPendingStateSeq = adjustedAnchorPending,
                localHeldSinceStateSeq = nextLocalHeldSince,
                selfYieldedGenerations = mergedYielded,
                selfYieldRankByKey = mergedRanks,
            )
        }
        val payload = CeremonyCustodyPayloadV1(
            seq = nextSeq,
            heldGenerations = localShares.heldGenerations,
            nonHolderGenerations = localShares.nonHolderGenerations,
            anchorSlot = current.anchorSlot,
            anchorVersion = current.anchorVersion,
            anchorSetBySlot = current.anchorSetBySlot,
            yieldedGenerations = nextSelfYielded,
            yieldRanks = nextSelfYieldRank,
            pinnedDkgLeaders = activePinnedForWire,
            stateSeq = nextStateSeq,
            observedStateSeqBySlot = observedStateSeqBySlot,
            rosterEpoch = currentRosterEpoch,
        )
        val signedEvent = engine.withStateTransition {
            val rumor = RumorAssembler.assembleRumor<Event>(
                pubKey = manager.signer.pubKey,
                ev = eventTemplate<Event>(
                    kind = DeviceCeremonyLeadership.CUSTODY_SYNC_KIND,
                    description = payload.encode(),
                    createdAt = now,
                ) {},
            )
            manager.buildGroupMessage(deviceGroupId, rumor).signedEvent
        }
        if (!enqueueOutboundAppEventLocked(logicalKey, signedEvent)) {
            return false
        }
        // Crash-safe ordering: durably persist the queued outbound event BEFORE advancing
        // `lastPublishedFingerprint` in the ceremony_leadership blob.
        persistPendingOutboundAppEventsLocked()
        beforeFinalCeremonyLeadershipSaveForTest?.invoke()
        stores.updateCeremonyLeadership { latest ->
            val pruned = DeviceCeremonyLeadership.pruneDepartedSlots(latest, rosterSlots)
            val nextHoldings = pruned.reportedHoldingsBySlot.toMutableMap()
            if (localShares.heldGenerations.isEmpty()) {
                nextHoldings.remove(ownSlot)
            } else {
                nextHoldings[ownSlot] = localShares.heldGenerations
            }
            val nextNonHolders = pruned.reportedNonHolderBySlot.toMutableMap()
            if (localShares.nonHolderGenerations.isEmpty()) {
                nextNonHolders.remove(ownSlot)
            } else {
                nextNonHolders[ownSlot] = localShares.nonHolderGenerations
            }
            val mergedYielded = pruned.selfYieldedGenerations.toMutableMap()
            nextSelfYielded.forEach { (keyId, gen) ->
                val existing = mergedYielded[keyId]
                if (existing == null || gen < existing) mergedYielded[keyId] = gen
            }
            val mergedRanks = pruned.selfYieldRankByKey.toMutableMap()
            nextSelfYieldRank.forEach { (keyId, rank) ->
                val existing = mergedRanks[keyId]
                if (existing == null || rank > existing) mergedRanks[keyId] = rank
            }
            val nextYieldedBySlot = pruned.reportedYieldedBySlot.toMutableMap()
            if (mergedYielded.isNotEmpty()) {
                nextYieldedBySlot[ownSlot] = mergedYielded
            }
            val nextYieldRankBySlot = pruned.reportedYieldRankBySlot.toMutableMap()
            if (mergedRanks.isNotEmpty()) {
                nextYieldRankBySlot[ownSlot] = mergedRanks
            }
            val nextSeqs = pruned.reportedSeqBySlot.toMutableMap()
            nextSeqs[ownSlot] = maxOf(nextSeqs[ownSlot] ?: 0L, nextSeq)
            val nextStateSeqs = pruned.reportedStateSeqBySlot.toMutableMap()
            if (nextStateSeq > 0L) {
                nextStateSeqs[ownSlot] = maxOf(nextStateSeqs[ownSlot] ?: 0L, nextStateSeq)
            }
            // If a concurrent DKG pin committed between the snapshot read and this final save,
            // preserve that pin and keep `lastPublishedFingerprint` dirty so the next sync
            // immediately replicates the new pin.
            val pinsUnchanged = pruned.pinnedDkgLeaderBySession == snapshotPinned
            pruned.copy(
                reportedHoldingsBySlot = nextHoldings,
                reportedNonHolderBySlot = nextNonHolders,
                reportedYieldedBySlot = nextYieldedBySlot,
                reportedYieldRankBySlot = nextYieldRankBySlot,
                selfYieldedGenerations = mergedYielded,
                selfYieldRankByKey = mergedRanks,
                reportedSeqBySlot = nextSeqs,
                reportedStateSeqBySlot = nextStateSeqs,
                localSeq = maxOf(pruned.localSeq, nextSeq),
                localStateSeq = maxOf(pruned.localStateSeq, nextStateSeq),
                localHeldSinceStateSeq = nextLocalHeldSince,
                lastPublishedFingerprint = if (pinsUnchanged) fingerprint else pruned.lastPublishedFingerprint,
                lastPublishedStateFingerprint = if (pinsUnchanged) stateFingerprint else pruned.lastPublishedStateFingerprint,
            )
        }
        return true
    }

    /** Removes a sibling device from the device group (thin-device / default path). */
    suspend fun removeDevice(slot: HexKey): Boolean = removeDevice(slot, DeviceUnlinkReason.THIN_DEVICE)

    /**
     * Removes a sibling device from the device group with explicit D4-C unlink semantics.
     *
     * When [slot] holds FROST shares in 1+ keyed rooms, [reason] determines whether affected rooms
     * are flagged as `URGENT_COMPROMISED` (`LOST_OR_COMPROMISED`) or `RECOMMENDED_RETIRED`
     * (`RETIRED_AND_WIPED`). Any remote signing auto-approval permission or pending confirmation
     * for [slot] is revoked immediately.
     */
    suspend fun removeDevice(slot: HexKey, reason: DeviceUnlinkReason): Boolean {
        engine.ensureRestored()
        val (result, shouldFlushOutbox) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val trust = groups.trust()
            check(slot != trust.ownSlot) { "Cannot remove this device from itself" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            val now = clock()
            val removedLabel = groups.roster()?.device(slot)?.label?.ifBlank { null } ?: slot.take(8)
            val custodyBefore = loadFrostCustodyStateLocked()
            val flaggedCustody = DeviceGroupFrostCustody.flagUnlinkedCustodian(
                state = custodyBefore,
                removedSlot = slot,
                removedDeviceLabel = removedLabel,
                reason = reason,
                now = now,
            )
            val remoteBefore = loadFrostRemoteSigningStateLocked()
            val revokedRemote = DeviceGroupRemoteSigning.revokeSlotPermissions(remoteBefore, slot)
            // Persist rotation obligations and revoke remote-signing permissions BEFORE committing
            // MLS removal so a crash right after applyStaged can never lose urgent follow-through.
            val preCommitCustody = custodyBefore.copy(rotationObligations = flaggedCustody.rotationObligations)
            val persistedPreCommit = preCommitCustody != custodyBefore || revokedRemote != remoteBefore
            if (persistedPreCommit) {
                saveFrostCustodyAndRemoteSigningStateLocked(preCommitCustody, revokedRemote)
            }
            pendingRemovalSlots += slot
            try {
                val applied = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                    val staged = groups.stageRemoveDevice(slot, now)
                    applyStagedWithoutSignerLocked(staged)
                }
                if (applied.event != null) {
                    pendingRemovalSlots -= slot
                    if (flaggedCustody != preCommitCustody) {
                        saveFrostCustodyStateLocked(flaggedCustody)
                    }
                } else {
                    pendingRemovalSlots -= slot
                    val stillLinked = groups.roster()?.device(slot)?.let {
                        it.status == DeviceStatusV1.ACTIVE || it.status == DeviceStatusV1.INACTIVE
                    } == true && groups.trust().removalDecisions.none { it.slot.equals(slot, ignoreCase = true) }
                    if (persistedPreCommit && stillLinked && preCommitCustody != custodyBefore) {
                        saveFrostCustodyStateLocked(custodyBefore)
                    }
                }
                refreshSnapshotLocked()
                (applied.event != null) to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
            } catch (t: Throwable) {
                pendingRemovalSlots -= slot
                val stillLinked = runCatching {
                    groups.roster()?.device(slot)?.let {
                        it.status == DeviceStatusV1.ACTIVE || it.status == DeviceStatusV1.INACTIVE
                    } == true && groups.trust().removalDecisions.none { it.slot.equals(slot, ignoreCase = true) }
                }.getOrDefault(false)
                if (persistedPreCommit && stillLinked && preCommitCustody != custodyBefore) {
                    runCatching { saveFrostCustodyStateLocked(custodyBefore) }
                }
                refreshSnapshotLocked()
                throw t
            }
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        if (result) {
            engine.scheduleDeviceGroupRoomSyncPump(this)
        }
        return result
    }

    /** Advertises this device's active FROST share custody (`frost-custody-v1`) inside the Device Group. */
    suspend fun advertiseFrostCustody(force: Boolean = false): Boolean {
        engine.ensureRestored()
        val (enqueued, shouldFlush) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            ensurePendingOutboundAppEventsLoadedLocked()
            val now = clock()
            val deviceGroupId = groups.deviceGroupNostrId() ?: return@withLock false to false
            val ownSlot = groups.trust().ownSlot
            val prepared = prepareLocalFrostCustodyAdvertisementLocked(ownSlot, now, force = force)
                ?: return@withLock false to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
            val (nextCustodyState, ad) = prepared
            val custodyKey = "frost-custody:${ownSlot.lowercase()}"
            val previousEntry = pendingOutboundAppEvents[custodyKey]
            val previousDirty = outboundAppEventsDirty
            val queued = engine.withStateTransition {
                if (!canEnqueueOutboundAppEventLocked(custodyKey)) return@withStateTransition false
                val rumor = RumorAssembler.assembleRumor<Event>(
                    pubKey = manager.signer.pubKey,
                    ev = eventTemplate<Event>(
                        kind = DeviceGroupFrostCustody.FROST_CUSTODY_KIND,
                        description = DeviceGroupFrostCustody.encodeAdvertisement(ad),
                        createdAt = now,
                    ) {},
                )
                enqueueOutboundAppEventLocked(custodyKey, manager.buildGroupMessage(deviceGroupId, rumor).signedEvent)
            }
            if (queued) {
                try {
                    persistPendingOutboundAppEventsWithFrostCustodyLocked(nextCustodyState)
                } catch (t: Throwable) {
                    if (previousEntry == null) {
                        pendingOutboundAppEvents.remove(custodyKey)
                    } else {
                        pendingOutboundAppEvents[custodyKey] = previousEntry
                    }
                    outboundAppEventsDirty = previousDirty
                    throw t
                }
            }
            refreshSnapshotLocked()
            queued to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        if (shouldFlush) {
            flushDeviceGroupOutboxInternal()
        }
        return enqueued
    }

    /**
     * Sends an authenticated `frost-remote-sign-v1` intent from this linked thin device to the
     * custodian anchor slot holding the FROST share for [dkgSessionId].
     */
    suspend fun requestRemoteFrostSigning(
        sessionId: String,
        chatRoomId: String,
        dkgSessionId: String,
        orderedItemEventIds: List<HexKey>,
        decision: RemoteFrostSigningDecision,
        ttlSeconds: Long = DeviceGroupRemoteSigning.DEFAULT_TTL_SECONDS,
    ): RemoteSigningRequestItem {
        engine.ensureRestored()
        val (record, shouldFlush) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            ensurePendingOutboundAppEventsLoadedLocked()
            val now = clock()
            val deviceGroupId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            val ownSlot = groups.trust().ownSlot.lowercase()
            val roster = groups.roster() ?: error("Device roster unavailable")
            val custody = loadFrostCustodyStateLocked()
            val custodyRecord = custody.records[dkgSessionId]
                ?: error("No FROST custody anchor is known for ceremony $dkgSessionId")
            check(ownSlot !in custodyRecord.custodians) {
                "This device already holds the FROST signing share locally; approve directly"
            }
            val candidateSlots = custodyRecord.custodians
                .filter { it != ownSlot }
                .mapNotNull { slot -> roster.device(slot)?.let { entry -> slot to entry } }
                .filter { (_, entry) -> entry.status == DeviceStatusV1.ACTIVE || entry.status == DeviceStatusV1.INACTIVE }
            val lastActivityBySlot = candidateSlots.associate { (slot, _) -> slot to groups.lastActivity(slot) }
            val (anchorSlot, anchorEntry) = candidateSlots
                .sortedWith(
                    compareByDescending<Pair<HexKey, DeviceEntryV1>> { (_, entry) ->
                        entry.status == DeviceStatusV1.ACTIVE
                    }.thenByDescending { (slot, entry) ->
                        DeviceGroupRemoteSigning.isAnchorOnline(entry, lastActivityBySlot[slot], now)
                    }.thenByDescending { (slot, _) -> lastActivityBySlot[slot] ?: 0L },
                )
                .firstOrNull()
                ?: error("No active or reachable FROST custody anchor found in the device roster")

            val remoteState = loadFrostRemoteSigningStateLocked()
            val created = DeviceGroupRemoteSigning.createOutboundIntent(
                state = remoteState,
                ownSlot = ownSlot,
                targetCustodianSlot = anchorSlot,
                targetDeviceLabel = anchorEntry.label,
                targetEntry = anchorEntry,
                targetLastActivityAt = lastActivityBySlot[anchorSlot],
                sessionId = sessionId,
                chatRoomId = chatRoomId,
                dkgSessionId = dkgSessionId,
                orderedItemEventIds = orderedItemEventIds,
                decision = decision,
                now = now,
                ttlSeconds = ttlSeconds,
            )
            val logicalKey = "frost-remote-intent:${created.record.requestId}"
            val previousEntry = pendingOutboundAppEvents[logicalKey]
            val previousDirty = outboundAppEventsDirty
            val queued = engine.withStateTransition {
                if (!canEnqueueOutboundAppEventLocked(logicalKey)) return@withStateTransition false
                val rumor = RumorAssembler.assembleRumor<Event>(
                    pubKey = manager.signer.pubKey,
                    ev = eventTemplate<Event>(
                        kind = DeviceGroupRemoteSigning.FROST_REMOTE_SIGN_KIND,
                        description = DeviceGroupRemoteSigning.encodeIntent(created.wireIntent),
                        createdAt = now,
                    ) {},
                )
                enqueueOutboundAppEventLocked(logicalKey, manager.buildGroupMessage(deviceGroupId, rumor).signedEvent)
            }
            check(queued) { "Outbound device-group app event queue is full; try again shortly" }
            try {
                persistPendingOutboundAppEventsWithFrostRemoteSigningLocked(created.nextState)
            } catch (t: Throwable) {
                if (previousEntry == null) {
                    pendingOutboundAppEvents.remove(logicalKey)
                } else {
                    pendingOutboundAppEvents[logicalKey] = previousEntry
                }
                outboundAppEventsDirty = previousDirty
                throw t
            }
            refreshSnapshotLocked()
            created.record to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        if (shouldFlush) {
            flushDeviceGroupOutboxInternal()
        }
        return record
    }

    /**
     * Enables or disables automatic execution of authenticated `frost-remote-sign-v1` intents from
     * [siblingSlot] on this Custody Anchor. Stored strictly locally (never writable remotely).
     */
    suspend fun setAllowRemoteFrostApproval(siblingSlot: HexKey, allowed: Boolean): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val ownSlot = groups.trust().ownSlot.lowercase()
            val normalizedSibling = siblingSlot.lowercase()
            if (normalizedSibling == ownSlot || !DeviceGroupHistoryPolicy.isHex64(normalizedSibling)) {
                return@withLock false
            }
            if (allowed) {
                val roster = groups.roster() ?: return@withLock false
                val entry = roster.device(normalizedSibling) ?: return@withLock false
                if (entry.status != DeviceStatusV1.ACTIVE && entry.status != DeviceStatusV1.INACTIVE) {
                    return@withLock false
                }
            }
            val current = loadFrostRemoteSigningStateLocked()
            val updated = DeviceGroupRemoteSigning.setAllowRemoteApproval(current, normalizedSibling, allowed)
            saveFrostRemoteSigningStateLocked(updated)
            refreshSnapshotLocked()
            true
        }
    }

    /**
     * Locally confirms a queued `frost-remote-sign-v1` intent on the Custody Anchor, re-validating
     * all security invariants before signing and broadcasting the resulting outcome to the Device Group.
     */
    suspend fun confirmPendingRemoteFrostSigning(requestId: HexKey): RemoteFrostSigningStatus? {
        engine.ensureRestored()
        val (status, shouldFlush) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            ensurePendingOutboundAppEventsLoadedLocked()
            val now = clock()
            val deviceGroupId = groups.deviceGroupNostrId() ?: return@withLock null to false
            val trust = groups.trust()
            val roster = groups.roster() ?: return@withLock null to false
            val current = loadFrostRemoteSigningStateLocked()
            val liveTaggedLeafSlots = liveTaggedLeafSlotsLocked(deviceGroupId, roster)
            val result = DeviceGroupRemoteSigning.confirmPendingIntent(
                database = database,
                ownerPublicKey = manager.signer.pubKey,
                state = current,
                requestId = requestId,
                roster = roster,
                liveTaggedLeafSlots = liveTaggedLeafSlots,
                removalDecisionSlots = trust.removalDecisions.mapTo(HashSet()) { it.slot.lowercase() },
                pendingRemovalSlots = pendingRemovalSlots.mapTo(HashSet()) { it.lowercase() },
                ownSlot = trust.ownSlot,
                now = now,
                persistUpdatedState = { updated -> saveFrostRemoteSigningStateLocked(updated) },
            )
            val outcome = result.outcome ?: return@withLock null to false
            if (!enqueueRemoteSigningOutcomeLocked(deviceGroupId, outcome, now)) {
                logger.w("Outbound device-group queue full while broadcasting outcome for remote signing ${outcome.requestId.take(8)}…")
            }
            refreshSnapshotLocked()
            outcome.status to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        if (shouldFlush) {
            flushDeviceGroupOutboxInternal()
        }
        return status
    }

    /** Locally rejects a queued `frost-remote-sign-v1` intent on the Custody Anchor and broadcasts the refusal. */
    suspend fun rejectPendingRemoteFrostSigning(requestId: HexKey): Boolean {
        engine.ensureRestored()
        val (rejected, shouldFlush) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            ensurePendingOutboundAppEventsLoadedLocked()
            val now = clock()
            val deviceGroupId = groups.deviceGroupNostrId() ?: return@withLock false to false
            val ownSlot = groups.trust().ownSlot
            val current = loadFrostRemoteSigningStateLocked()
            val result = DeviceGroupRemoteSigning.rejectPendingIntent(
                state = current,
                requestId = requestId,
                ownSlot = ownSlot,
                now = now,
            )
            val outcome = result.outcome ?: return@withLock false to false
            if (!enqueueRemoteSigningOutcomeLocked(deviceGroupId, outcome, now)) {
                logger.w("Outbound device-group queue full; keeping pending remote signing rejection ${outcome.requestId.take(8)}… queued")
                return@withLock false to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
            }
            saveFrostRemoteSigningStateLocked(result.nextState)
            refreshSnapshotLocked()
            true to (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty())
        }
        if (shouldFlush) {
            flushDeviceGroupOutboxInternal()
        }
        return rejected
    }

    /** Dismisses a queued FROST Share Refresh obligation (e.g. calm reminder after retiring a wiped device). */
    suspend fun dismissShareRotationObligation(dkgSessionId: String): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val current = loadFrostCustodyStateLocked()
            val (next, removed) = DeviceGroupFrostCustody.dismissRotationObligation(current, dkgSessionId)
            if (removed) {
                saveFrostCustodyStateLocked(next)
                refreshSnapshotLocked()
            }
            removed
        }
    }

    private suspend fun loadFrostCustodyStateLocked(): FrostCustodyStoreState =
        deviceStores?.loadFrostCustodyState() ?: inMemoryFrostCustodyState

    private suspend fun saveFrostCustodyStateLocked(state: FrostCustodyStoreState) {
        val stores = deviceStores
        if (stores != null) {
            stores.saveFrostCustodyState(state)
        } else {
            inMemoryFrostCustodyState = state
        }
    }

    private suspend fun loadFrostRemoteSigningStateLocked(): FrostRemoteSigningStoreState =
        deviceStores?.loadFrostRemoteSigningState() ?: inMemoryFrostRemoteSigningState

    private suspend fun saveFrostRemoteSigningStateLocked(state: FrostRemoteSigningStoreState) {
        val stores = deviceStores
        if (stores != null) {
            stores.saveFrostRemoteSigningState(state)
        } else {
            inMemoryFrostRemoteSigningState = state
        }
    }

    private suspend fun prepareLocalFrostCustodyAdvertisementLocked(
        ownSlot: HexKey,
        now: Long,
        force: Boolean,
    ): Pair<FrostCustodyStoreState, DeviceGroupFrostCustody.WireCustodyAdvertisement>? {
        val localHoldings = DeviceGroupFrostCustody.scanLocalShareHoldings(database, manager.signer.pubKey)
        val current = loadFrostCustodyStateLocked()
        val (reconciled, changed) = DeviceGroupFrostCustody.reconcileLocalHoldings(
            state = current,
            ownSlot = ownSlot,
            localHoldings = localHoldings,
            now = now,
        )
        if (changed) {
            saveFrostCustodyStateLocked(reconciled)
        }
        // Only advertise if this device holds local shares, previously advertised shares, or forced.
        val hasOwnRecords = reconciled.records.values.any { ownSlot.lowercase() in it.custodians }
        if (!force && !hasOwnRecords && reconciled.ownRevision == 0L) {
            return null
        }
        val rosterSlots = groups.roster()?.devices
            ?.filter { it.status == DeviceStatusV1.ACTIVE || it.status == DeviceStatusV1.INACTIVE }
            ?.mapTo(HashSet()) { it.slot.lowercase() }
            .orEmpty()
        val (nextState, ad) = DeviceGroupFrostCustody.buildAdvertisementIfChanged(
            state = reconciled,
            ownSlot = ownSlot,
            now = now,
            rosterSlots = rosterSlots,
            force = force,
        )
        return ad?.let { nextState to it }
    }

    private suspend fun liveTaggedLeafSlotsLocked(
        deviceGroupId: HexKey,
        roster: DeviceRosterV1,
    ): Set<HexKey> = engine.withStateTransition {
        val group = engine.groupManager.getGroup(deviceGroupId) ?: return@withStateTransition emptySet()
        val view = group.view()
        val suite = group.cipherSuite
        val liveSlots = HashSet<HexKey>()
        for (idx in 0 until view.leafCount) {
            val leaf = view.leafNode(idx) ?: continue
            val claim = DeviceTagV1.read(leaf, roster, suite) as? DeviceTagV1.Claim.Device ?: continue
            liveSlots += claim.slot.lowercase()
        }
        liveSlots
    }

    private suspend fun enqueueRemoteSigningOutcomeLocked(
        deviceGroupId: HexKey,
        outcome: DeviceGroupRemoteSigning.ParsedWirePayload.Outcome,
        now: Long,
    ): Boolean {
        val logicalKey = "frost-remote-outcome:${outcome.requestId}:${outcome.status.name}"
        val queued = engine.withStateTransition {
            if (!canEnqueueOutboundAppEventLocked(logicalKey)) return@withStateTransition false
            val rumor = RumorAssembler.assembleRumor<Event>(
                pubKey = manager.signer.pubKey,
                ev = eventTemplate<Event>(
                    kind = DeviceGroupRemoteSigning.FROST_REMOTE_SIGN_KIND,
                    description = DeviceGroupRemoteSigning.encodeOutcome(outcome),
                    createdAt = now,
                ) {},
            )
            enqueueOutboundAppEventLocked(logicalKey, manager.buildGroupMessage(deviceGroupId, rumor).signedEvent)
        }
        if (queued) {
            persistPendingOutboundAppEventsLocked()
        }
        return queued
    }

    private suspend fun handleFrostAppEventOutsideStateTransitionLocked(
        deferred: DeferredFrostAppEvent,
    ) {
        val now = clock()
        when (deferred.inner.kind) {
            DeviceGroupFrostCustody.FROST_CUSTODY_KIND -> {
                val ad = DeviceGroupFrostCustody.parseAdvertisement(deferred.inner.content) ?: return
                val current = loadFrostCustodyStateLocked()
                val updated = DeviceGroupFrostCustody.applyInboundAdvertisement(
                    state = current,
                    advertisement = ad,
                    authenticatedSenderSlot = deferred.senderSlot,
                    roster = deferred.roster,
                    ownSlot = deferred.ownSlot,
                    now = now,
                ) ?: return
                saveFrostCustodyStateLocked(updated)
            }

            DeviceGroupRemoteSigning.FROST_REMOTE_SIGN_KIND -> {
                when (val payload = DeviceGroupRemoteSigning.parseWirePayload(deferred.inner.content)) {
                    is DeviceGroupRemoteSigning.ParsedWirePayload.Intent -> {
                        val current = loadFrostRemoteSigningStateLocked()
                        val result = DeviceGroupRemoteSigning.handleInboundIntent(
                            database = database,
                            ownerPublicKey = manager.signer.pubKey,
                            state = current,
                            intent = payload,
                            authenticatedSenderSlot = deferred.senderSlot,
                            senderHasLiveLeaf = true,
                            roster = deferred.roster,
                            removalDecisionSlots = deferred.removalDecisionSlots,
                            pendingRemovalSlots = pendingRemovalSlots.mapTo(HashSet()) { it.lowercase() },
                            ownSlot = deferred.ownSlot,
                            now = now,
                            persistBeforeExecution = { nextState -> saveFrostRemoteSigningStateLocked(nextState) },
                        )
                        if (result.nextState != current) {
                            saveFrostRemoteSigningStateLocked(result.nextState)
                        }
                        result.outcome?.let { outcome ->
                            enqueueRemoteSigningOutcomeLocked(deferred.groupId, outcome, now)
                        }
                    }

                    is DeviceGroupRemoteSigning.ParsedWirePayload.Outcome -> {
                        val current = loadFrostRemoteSigningStateLocked()
                        val updated = DeviceGroupRemoteSigning.applyInboundOutcome(
                            state = current,
                            outcome = payload,
                            authenticatedSenderSlot = deferred.senderSlot,
                            ownSlot = deferred.ownSlot,
                        ) ?: return
                        saveFrostRemoteSigningStateLocked(updated)
                    }

                    null -> Unit
                }
            }
        }
    }

    /** Clears only this profile's local device-group link copy without disturbing other profiles. */
    suspend fun completeLocalUnlink(): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val stores = deviceStores
            if (stores != null) {
                stores.loadPendingLinkWelcomes().forEach { pending ->
                    stores.removePendingLinkWelcome(pending.eventId)
                }
                clearPendingInboundLinkWelcomesLocked()
                stores.clearWorkAndHistory()
            }
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                groups.resetLocalCopy()
                stores?.clearEpochLeafSlots()
                stores?.sweepWorkAndHistoryAfterReset()
                stores?.markLocalResetCompleteInScrubFence()
                epochLeafSlots.clear()
                epochLeafSlotsGroupId = null
                epochLeafSlotsLoaded = false
                epochLeafSlotsDirty = false
                pendingEvictedGroupReloadId = null
            }
            transientIncompleteHistoryChats.clear()
            deprioritizedOutboxEventIds.clear()
            newDevice = null
            existing = null
            publications.clear()
            pendingPairingMessages.clear()
            pendingPairingWraps.clear()
            pendingPairingOutboundMeta.clear()
            pendingNewDeviceLinkedConfirm.clear()
            pendingApprovals.clear()
            inFlightApprovalSessions.clear()
            pendingPairingContinuationsLoaded = false
            signerBackoffByBucket.clear()
            lastSignerFailureKindForTest = null
            incomingPrompts.clear()
            pendingRemovalSlots.clear()
            stores?.clearPendingPairingApprovals()
            stores?.clearPendingPairingOutbound()
            stores?.clearPendingSiblingWelcomes()
            stores?.clearPendingAppEvents()
            stores?.clearPendingSiblingAdds()
            stores?.clearPendingOutboundAppEvents()
            stores?.clearPendingSignedStateWork()
            stores?.clearInventoryRevisions()
            stores?.clearFrostCustodyState()
            stores?.clearFrostRemoteSigningState()
            inMemoryPendingSiblingWelcomes.clear()
            inMemoryPendingAppEvents.clear()
            inMemoryFrostCustodyState = FrostCustodyStoreState()
            inMemoryFrostRemoteSigningState = FrostRemoteSigningStoreState()
            pendingOutboundAppEvents.clear()
            deprioritizedOutboundAppEventIds.clear()
            pendingOutboundAppEventsLoaded = false
            outboundAppEventsDirty = false
            lastKeyPackageRequestAt.clear()
            lastSignedStateRequestAt.clear()
            lastSignedStateResponseAt.clear()
            lastInventoryRevision.clear()
            inventoryRevisionsLoaded = false
            lastInventoryFingerprint.clear()
            keyPackageFetchRequested.clear()
            linkedSessionId = null
            newDevicePhase = NewDevicePairingPhase.Idle
            refreshSnapshotLocked()
        }
    }

    /** Retries any durably retained inbound device-link Welcomes after engine startup. */
    suspend fun flushPendingInboundLinkWelcomes(flushOutbox: Boolean = true) {
        flushPendingInboundLinkWelcomesOutsideMutex()
        val hasOutbox = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            refreshSnapshotLocked()
            groups.peekOutbox().isNotEmpty()
        }
        if (flushOutbox && hasOutbox) {
            flushDeviceGroupOutboxInternal()
        }
    }

    /** Retries any durably persisted device-link Welcomes whose Add commits have applied. */
    suspend fun flushPendingWelcomes() = mutex.withLock {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        flushPendingWelcomesLocked()
        refreshSnapshotLocked()
    }

    /** Retries any durably persisted non-sibling device-group app events whose dispatch was interrupted. */
    suspend fun flushPendingAppEvents() {
        drainDeferredKeyPackageRequestsOutsideLocks()
        drainPendingKeyPackageAppEventsOutsideLocks()
        flushNonSignerPendingAppEvents()
    }

    /**
     * Startup-restore variant of [flushPendingAppEvents] that replays non-signer local app events
     * immediately without blocking `MarmotEngine.ensureRestored()` on remote-signer `kind:450`
     * RPCs. Returns `true` if deferred KeyPackage requests remain for background retry.
     */
    internal suspend fun flushPendingAppEventsForRestore(): Boolean {
        flushNonSignerPendingAppEvents()
        return mutex.withLock {
            if (!engine.isActive) return@withLock false
            (deviceStores?.work?.load()?.pendingKeyPackageRequests?.isNotEmpty() == true) ||
                hasPendingKeyPackageAppEventsLocked()
        }
    }

    private suspend fun flushNonSignerPendingAppEvents() {
        mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            try {
                if (retryPendingAppEventsLocked()) {
                    engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
                }
                refreshSnapshotLocked()
                if (hasPendingContinuationsLocked()) {
                    engine.schedulePendingDeviceGroupContinuationDrain()
                }
            } catch (e: CancellationException) {
                if (engine.isActive) {
                    engine.schedulePendingDeviceGroupContinuationDrain()
                }
                throw e
            }
        }
    }

    /** Retries any durably persisted sibling Welcomes (`kind:461`) whose materialization was interrupted. */
    suspend fun flushPendingSiblingWelcomes() = mutex.withLock {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        try {
            retryPendingSiblingWelcomesLocked(fromReplay = true)
            refreshSnapshotLocked()
            if (hasPendingContinuationsLocked()) {
                engine.schedulePendingDeviceGroupContinuationDrain()
            }
        } catch (e: CancellationException) {
            if (engine.isActive) {
                engine.schedulePendingDeviceGroupContinuationDrain()
            }
            throw e
        }
    }

    internal suspend fun drainPendingContinuations(): Boolean {
        if (!engine.isActive) return false
        drainDeferredKeyPackageRequestsOutsideLocks()
        drainPendingKeyPackageAppEventsOutsideLocks()
        val (hasRemaining, hasOutbound) = mutex.withLock {
            if (!engine.isActive) return@withLock false to false
            engine.evictRejectedMaterializations()
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
            }
            retryPendingSiblingWelcomesLocked(fromReplay = false)
            groups.deviceGroupNostrId()?.let { deviceGroupId ->
                drainPendingSignedStateWorkLocked(deviceGroupId, clock())
            }
            refreshSnapshotLocked()
            val remaining = hasPendingContinuationsLocked()
            val outbound = groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()
            remaining to outbound
        }
        if (hasOutbound) {
            scheduleOutboxRetry()
        }
        return hasRemaining
    }

    private suspend fun hasPendingAppEventsLocked(): Boolean {
        if (inMemoryPendingAppEvents.isNotEmpty()) return true
        val stores = deviceStores ?: return false
        return try {
            stores.loadPendingAppEvents().isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (_: Throwable) {
            true
        }
    }

    private suspend fun hasPendingContinuationsLocked(): Boolean {
        if (inMemoryPendingAppEvents.isNotEmpty() || inMemoryPendingSiblingWelcomes.isNotEmpty()) {
            return true
        }
        val stores = deviceStores ?: return false
        return try {
            stores.loadPendingAppEvents().isNotEmpty() ||
                stores.loadPendingSiblingWelcomes().isNotEmpty() ||
                stores.loadPendingSignedStateWork().isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (_: Throwable) {
            true
        }
    }

    /** Completes a pending post-Welcome first Commit if the device group is ready to stage it. */
    internal suspend fun completePendingFirstCommit(flushOutbox: Boolean = true) {
        val (hasOutbox, linked) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            completePendingFirstCommitLocked()
            refreshSnapshotLocked()
            (groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()) to (groups.deviceGroupNostrId() != null)
        }
        if (flushOutbox && hasOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        if (linked) {
            engine.scheduleDeviceGroupRoomSyncPump(this)
        }
    }

    /** Publishes durable upstream device-group outbox entries outside [mutex] and acks only relay-OK'd ones. */
    suspend fun flushDeviceGroupOutbox() {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        flushDeviceGroupOutboxInternal()
    }

    /** Waits for any in-flight router operation, outbox flush, and retry job to exit. */
    internal suspend fun awaitIdle() {
        outboundRoomSyncMutex.withLock {
            mutex.withLock {}
        }
        val flushJob = outboxFlushLock.withLock { activeOutboxFlushJob }
        flushJob?.join()
        val retryJob = outboxRetryLock.withLock { outboxRetryJob }
        retryJob?.join()
    }

    /** Handles pairing and a reserved device-link Welcome; ordinary wraps return false. */
    suspend fun onGiftWrap(wrap: GiftWrapEvent): Boolean =
        onGiftWrapOutcome(wrap) != DeviceGroupRouteOutcome.NOT_HIDDEN

    internal suspend fun onGiftWrapOutcome(wrap: GiftWrapEvent): DeviceGroupRouteOutcome =
        onGiftWrapRoute(wrap).outcome

    internal suspend fun onGiftWrapRoute(wrap: GiftWrapEvent): DeviceGroupGiftWrapRouteResult {
        engine.ensureRestored()
        val unwrapBucket = "unwrap:${wrap.id.lowercase()}"
        val preCheck = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            if (wrap.recipientKeys().none { it.equals(manager.signer.pubKey, ignoreCase = true) }) {
                DeviceGroupRouteOutcome.NOT_HIDDEN
            } else if (isBackgroundSignerCoolingDownLocked(unwrapBucket, clock())) {
                DeviceGroupRouteOutcome.DEFER_RETRY
            } else {
                null
            }
        }
        if (preCheck != null) return DeviceGroupGiftWrapRouteResult(preCheck)

        // Single-pass unwrap OUTSIDE mutex so slow/offline NIP-46 signers never block router or MLS locks.
        val inspection = DeviceGroupDelivery.unwrapGiftWrapSinglePass(
            wrap = wrap,
            signer = manager.signer,
            timeoutMs = signerBackgroundTimeoutMs,
        )

        return when (inspection) {
            DeviceGroupDelivery.GiftWrapInspection.NotForUsOrInvalid ->
                DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.NOT_HIDDEN)
            is DeviceGroupDelivery.GiftWrapInspection.Ordinary -> {
                mutex.withLock {
                    if (engine.isActive && unwrapBucket in signerBackoffByBucket) {
                        clearSignerBackoffLocked(unwrapBucket)
                    }
                }
                DeviceGroupGiftWrapRouteResult(
                    outcome = DeviceGroupRouteOutcome.NOT_HIDDEN,
                    ordinarySeal = inspection.seal,
                    ordinaryRumor = inspection.rumor,
                )
            }
            is DeviceGroupDelivery.GiftWrapInspection.SignerFailed -> {
                mutex.withLock {
                    if (engine.isActive) {
                        recordSignerFailureLocked(unwrapBucket, inspection.kind, clock())
                        logger.w(
                            "Deferring gift wrap ${wrap.id.take(8)}… after remote signer ${inspection.kind}: ${inspection.cause.message}",
                        )
                    }
                }
                DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.DEFER_RETRY)
            }
            is DeviceGroupDelivery.GiftWrapInspection.Pairing -> {
                val followUps = mutex.withLock {
                    check(engine.isActive) { "The profile's Marmot engine has been retired" }
                    try {
                        ensurePendingPairingContinuationsLoadedLocked()
                        clearSignerBackoffLocked(unwrapBucket)
                        engine.evictRejectedMaterializations()
                        onPairingLocked(inspection.received.message, inspection.received.createdAt).also {
                            refreshSnapshotLocked()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Failed persisting durable pairing continuation for ${wrap.id.take(8)}…; deferring sync ack: ${t.message}", t)
                        return DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.DEFER_RETRY)
                    }
                }
                executePairingFollowUps(followUps)
                val shouldFlushOutbox = mutex.withLock {
                    if (!engine.isActive) {
                        false
                    } else {
                        refreshSnapshotLocked()
                        groups.peekOutbox().isNotEmpty()
                    }
                }
                if (shouldFlushOutbox) {
                    flushDeviceGroupOutboxInternal()
                }
                DeviceGroupGiftWrapRouteResult(DeviceGroupRouteOutcome.CONSUMED)
            }
            is DeviceGroupDelivery.GiftWrapInspection.Welcome -> {
                val (outcome, shouldFlushOutbox) = mutex.withLock {
                    check(engine.isActive) { "The profile's Marmot engine has been retired" }
                    clearSignerBackoffLocked(unwrapBucket)
                    engine.evictRejectedMaterializations()
                    val outcome = processUnwrappedWelcomeLocked(
                        wrap = wrap,
                        unwrapped = inspection.envelope,
                        fromPendingReplay = false,
                    ).also { outcome ->
                        if (outcome != DeviceGroupRouteOutcome.NOT_HIDDEN) {
                            refreshSnapshotLocked()
                        }
                    }
                    outcome to (outcome != DeviceGroupRouteOutcome.NOT_HIDDEN && groups.peekOutbox().isNotEmpty())
                }
                if (shouldFlushOutbox) {
                    flushDeviceGroupOutboxInternal()
                }
                DeviceGroupGiftWrapRouteResult(outcome)
            }
        }
    }

    private suspend fun executePairingFollowUps(followUps: PairingFollowUps) {
        for ((cancel, publishRelays) in followUps.bestEffortCancels) {
            if (!engine.isActive) return
            wrapAndPublishBestEffortCancel(cancel, publishRelays, clock())
        }
        for ((sessionId, phase) in followUps.wrapsToSend) {
            if (!engine.isActive) return
            wrapAndPublishPendingPairing(sessionId, phase, interactive = false)
        }
        followUps.approvalToRun?.let { approval ->
            if (!engine.isActive) return
            approvePendingLink(approval, interactive = false)
        }
    }

    private suspend fun processUnwrappedWelcomeLocked(
        wrap: GiftWrapEvent,
        unwrapped: DeviceGroupDelivery.UnwrappedWelcome,
        fromPendingReplay: Boolean,
    ): DeviceGroupRouteOutcome = when (unwrapped) {
        is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> {
            val welcome = unwrapped.welcome
            val reserved = groups.isReservedForLink(welcome.keyPackageEventId())
            val confirmedGroup = welcome.nostrGroupId()?.let { groups.isOwnDeviceGroup(it) } == true
            if (!reserved && !confirmedGroup) {
                DeviceGroupRouteOutcome.NOT_HIDDEN
            } else {
                val trust = groups.trust()
                val pending = if (reserved) trust.pendingLink else null
                val activeSessionId = newDevice?.sessionId ?: trust.pendingLink?.link?.sessionId
                val welcomeBytes = if (pending != null) {
                    runCatching { Base64.decode(welcome.welcomeBase64()) }.getOrNull()
                } else {
                    null
                }
                val bundle = pending?.let {
                    runCatching { it.link.keyPackageRef.hexToByteArray() }.getOrNull()
                        ?.let { refBytes -> manager.keyPackageRotationManager.findBundleByRef(refBytes) }
                }
                if (pending != null) cleanupOrphanedPendingLinkGroupLocked(pending)
                handleDeviceLinkWelcomeResultLocked(
                    result = engine.ingestWelcomeWithMaterializationRecovery(welcome),
                    activeSessionId = activeSessionId,
                    wrap = wrap,
                    pending = pending,
                    welcomeBytes = welcomeBytes,
                    bundle = bundle,
                    fromPendingReplay = fromPendingReplay,
                )
            }
        }
        is DeviceGroupDelivery.UnwrappedWelcome.Pq -> {
            val target = manager.inboundProcessor
                .pqWelcomeTarget(unwrapped.rumor, manager.signer.pubKey)
                .getOrNull()
            if (target == null) {
                DeviceGroupRouteOutcome.NOT_HIDDEN
            } else {
                val (bundle, payload) = target
                val ref = bundle.keyPackage.reference()
                val refHex = ref.toHexKey()
                val eventId = manager.keyPackageRotationManager.eventIdForRef(ref)
                val trust = groups.trust()
                val reserved = eventId != null && groups.isReservedForLink(eventId)
                val alreadyLinked = trust.linkedKeyPackageRef == refHex || trust.move?.linkedKeyPackageRef == refHex
                if (!reserved && !alreadyLinked) {
                    DeviceGroupRouteOutcome.NOT_HIDDEN
                } else if (alreadyLinked && !reserved) {
                    val relinked = reconcileAuthoritativeRelinkSafelyLocked()
                    if (relinked) {
                        completePendingFirstCommitLocked()
                        if (trust.pendingLink == null) clearPendingInboundLinkWelcomesLocked()
                    }
                    DeviceGroupRouteOutcome.CONSUMED
                } else {
                    val pending = trust.pendingLink
                    val activeSessionId = newDevice?.sessionId ?: pending?.link?.sessionId
                    if (pending != null) cleanupOrphanedPendingLinkGroupLocked(pending)
                    val pqResult = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                        try {
                            withContext(
                                SiblingRoomMaterializer.JoinTimestampContext(
                                    Instant.fromEpochSeconds(unwrapped.rumor.createdAt),
                                ) + RoutedMlsGroupStateStore.WelcomeMaterializationContext(),
                            ) {
                                manager.ingestPqWelcome(unwrapped.rumor)
                            }
                        } finally {
                            withContext(NonCancellable) {
                                engine.evictRejectedMaterializations()
                            }
                        }
                    }
                    handleDeviceLinkWelcomeResultLocked(
                        result = pqResult,
                        activeSessionId = activeSessionId,
                        wrap = wrap,
                        pending = pending,
                        welcomeBytes = payload.mlsWelcome,
                        bundle = bundle,
                        fromPendingReplay = fromPendingReplay,
                    )
                }
            }
        }
    }

    private suspend fun handleDeviceLinkWelcomeResultLocked(
        result: MarmotIngestResult,
        activeSessionId: HexKey?,
        wrap: GiftWrapEvent,
        pending: DeviceGroupTrust.PendingLink?,
        welcomeBytes: ByteArray?,
        bundle: KeyPackageBundle?,
        fromPendingReplay: Boolean,
    ): DeviceGroupRouteOutcome = when (result) {
        is MarmotIngestResult.JoinedGroup -> {
            reconcileAuthoritativeRelinkSafelyLocked()
            newDevice = null
            linkedSessionId = activeSessionId
            newDevicePhase = NewDevicePairingPhase.FinishingFirstCommit(activeSessionId)
            completePendingFirstCommitLocked()
            clearPendingInboundLinkWelcomesLocked()
            DeviceGroupRouteOutcome.CONSUMED
        }
        is MarmotIngestResult.Failure -> {
            val canRetry = pending != null &&
                clock() < pending.waitUntil &&
                welcomeBytes != null &&
                bundle != null &&
                DeviceGroupRoutingGuard.isValidPendingLinkWelcome(welcomeBytes, bundle, pending.link)
            if (!canRetry || pending == null) {
                logger.w("Device-link Welcome failed closed: ${result.message}")
                DeviceGroupRouteOutcome.CONSUMED
            } else {
                cleanupOrphanedPendingLinkGroupLocked(pending)
                if (fromPendingReplay) {
                    logger.w("Retrying retained device-link Welcome later after failure: ${result.message}")
                    DeviceGroupRouteOutcome.DEFER_RETRY
                } else {
                    val stores = deviceStores
                    if (stores == null) {
                        logger.w("Deferring device-link Welcome without local store after retryable failure: ${result.message}")
                        DeviceGroupRouteOutcome.DEFER_RETRY
                    } else {
                        try {
                            stores.savePendingInboundLinkWelcome(
                                PendingInboundLinkWelcome(
                                    eventId = wrap.id,
                                    keyPackageRef = pending.link.keyPackageRef,
                                    expiresAt = pending.waitUntil,
                                    eventJson = wrap.toJson(),
                                ),
                            )
                            logger.w("Retained device-link Welcome ${wrap.id.take(8)}… after retryable failure: ${result.message}")
                            armFallbackRetryPumpLocked()
                            DeviceGroupRouteOutcome.CONSUMED
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w("Failed to retain device-link Welcome after retryable failure; deferring sync ack: ${t.message}", t)
                            DeviceGroupRouteOutcome.DEFER_RETRY
                        }
                    }
                }
            }
        }
        else -> {
            completePendingFirstCommitLocked()
            DeviceGroupRouteOutcome.CONSUMED
        }
    }

    /**
     * Rolls back an orphaned MLS group adopted by `joinLinkWelcome` when persisting trust (or
     * recovering after a crash between `adoptJoinedDeviceGroup` and `saveTrust`) left `pendingLink`
     * open and `trustedNostrGroupId` unset, so replay can re-adopt cleanly without hitting
     * `Group <nostrGroupId> already exists`.
     */
    private suspend fun cleanupOrphanedPendingLinkGroupLocked(pending: DeviceGroupTrust.PendingLink) {
        engine.withStateTransition {
            val trust = groups.trust()
            val protectedIds = setOfNotNull(
                trust.trustedNostrGroupId?.lowercase(),
                trust.move?.nostrGroupId?.lowercase(),
            )
            val targetMlsGroupId = pending.link.deviceGroupId.lowercase()
            for (nostrGroupId in manager.groupManager.activeGroupIds()) {
                if (nostrGroupId.lowercase() in protectedIds) continue
                val mlsGroupId = manager.groupManager.getGroup(nostrGroupId)?.groupId?.toHexKey()?.lowercase()
                if (mlsGroupId != targetMlsGroupId) continue
                val isOrdinaryRoom = database.chatRoomDao().exists(database.marmotRoutingDao().chatRoomIdFor(nostrGroupId))
                if (isOrdinaryRoom) continue
                runCatching {
                    manager.groupManager.removeGroupState(nostrGroupId)
                    manager.subscriptionManager.unsubscribeGroup(nostrGroupId)
                }.onFailure { t ->
                    if (t is CancellationException) throw t
                    if (t is mobi.giza.compose.security.DatabaseStateRollbackException) throw t
                    logger.w("Failed to clean up orphaned partial-join device group ${nostrGroupId.take(8)}…: ${t.message}", t)
                }
            }
        }
    }

    private suspend fun flushPendingInboundLinkWelcomesOutsideMutex() {
        val stores = deviceStores ?: return
        val candidates = mutex.withLock {
            if (!engine.isActive) return
            val pending = stores.loadPendingInboundLinkWelcomes()
            if (pending.isEmpty()) return
            val now = clock()
            val valid = ArrayList<Pair<PendingInboundLinkWelcome, GiftWrapEvent>>(pending.size)
            for (entry in pending) {
                val trustPending = groups.trust().pendingLink
                if (trustPending == null || entry.keyPackageRef != trustPending.link.keyPackageRef || now >= entry.expiresAt) {
                    stores.removePendingInboundLinkWelcome(entry.eventId)
                    continue
                }
                val wrap = runCatching { Event.fromJson(entry.eventJson) as? GiftWrapEvent }.getOrNull()
                if (wrap == null) {
                    stores.removePendingInboundLinkWelcome(entry.eventId)
                    continue
                }
                valid += entry to wrap
            }
            valid
        }
        for ((entry, wrap) in candidates) {
            if (!engine.isActive) return
            val bucket = "unwrap:${entry.eventId.lowercase()}"
            val coolingDown = mutex.withLock {
                if (!engine.isActive) return
                isBackgroundSignerCoolingDownLocked(bucket, clock())
            }
            if (coolingDown) continue

            val inspection = DeviceGroupDelivery.unwrapGiftWrapSinglePass(
                wrap = wrap,
                signer = manager.signer,
                timeoutMs = signerBackgroundTimeoutMs,
            )
            when (inspection) {
                is DeviceGroupDelivery.GiftWrapInspection.SignerFailed -> {
                    // Retain the pending inbound Welcome intact in deviceStores and back off.
                    mutex.withLock {
                        if (engine.isActive) {
                            recordSignerFailureLocked(bucket, inspection.kind, clock())
                            logger.w(
                                "Retaining pending device-link Welcome ${entry.eventId.take(8)}… after remote signer ${inspection.kind}: ${inspection.cause.message}",
                            )
                        }
                    }
                }
                is DeviceGroupDelivery.GiftWrapInspection.Welcome -> {
                    mutex.withLock {
                        if (!engine.isActive) return
                        clearSignerBackoffLocked(bucket)
                        val trustPending = groups.trust().pendingLink
                        if (trustPending == null || entry.keyPackageRef != trustPending.link.keyPackageRef) {
                            stores.removePendingInboundLinkWelcome(entry.eventId)
                        } else {
                            val outcome = processUnwrappedWelcomeLocked(
                                wrap = wrap,
                                unwrapped = inspection.envelope,
                                fromPendingReplay = true,
                            )
                            if (outcome != DeviceGroupRouteOutcome.DEFER_RETRY || groups.trust().pendingLink == null) {
                                stores.removePendingInboundLinkWelcome(entry.eventId)
                            }
                        }
                    }
                }
                is DeviceGroupDelivery.GiftWrapInspection.Pairing,
                DeviceGroupDelivery.GiftWrapInspection.NotForUsOrInvalid,
                is DeviceGroupDelivery.GiftWrapInspection.Ordinary,
                -> {
                    // PendingInboundLinkWelcome rows are only saved after validating a genuine pending-link
                    // Welcome. Retain the durable copy with backoff rather than deleting it or dispatching
                    // an unexpected message if a remote signer returns wrong/malformed plaintext during
                    // replay; expiry/cancellation cleans it up.
                    mutex.withLock {
                        if (engine.isActive) {
                            recordSignerFailureLocked(bucket, RemoteSignerFailureKind.UNAVAILABLE, clock())
                            logger.w(
                                "Retaining pending device-link Welcome ${entry.eventId.take(8)}… after unexpected replay unwrap outcome",
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun clearPendingInboundLinkWelcomesLocked() {
        val stores = deviceStores ?: return
        runCatching { stores.clearPendingInboundLinkWelcomes() }
            .onFailure { t ->
                if (t is CancellationException) throw t
                if (t is mobi.giza.compose.security.DatabaseStateRollbackException) throw t
                logger.w("Failed to clear pending inbound link Welcomes: ${t.message}", t)
            }
    }

    /** Handles hidden kind:445 traffic before ordinary indexing, with no generic-storage fallback. */
    suspend fun onGroupEvent(event: GroupEvent): Boolean =
        onGroupEventOutcome(event) == DeviceGroupRouteOutcome.CONSUMED

    internal suspend fun onGroupEventOutcome(event: GroupEvent): DeviceGroupRouteOutcome {
        engine.ensureRestored()
        var shouldFlushOutbox = false
        var triggerRoomSyncPump = false
        val outcome = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            engine.evictRejectedMaterializations()
            val groupId = event.groupId() ?: return@withLock DeviceGroupRouteOutcome.NOT_HIDDEN
            if (!groups.isOwnDeviceGroup(groupId)) return@withLock DeviceGroupRouteOutcome.NOT_HIDDEN
            // If an earlier work-store persistence failed, flush it durably BEFORE ingesting again
            // (so a duplicate kind:445 redelivery can never silently mark volatile work as processed).
            if (deviceStores?.hasPendingWorkSaveFailure() == true) {
                deviceStores.flushPendingWorkSaveIfNeeded()
            }
            deviceStores?.clearWorkSaveFailure()
            var eventResult: GroupEventResult? = null
            if (!manager.isOwnEcho(event.id) && !manager.isTerminallyIngested(event.id)) {
                val stores = deviceStores
                val estimatedPayloadBytes = event.content.encodeToByteArray().size
                val hasCapacity = stores == null || (
                    stores.hasPendingSiblingWelcomeCapacityFor(estimatedPayloadBytes) &&
                        stores.hasPendingAppEventCapacityFor(estimatedPayloadBytes)
                    )
                if (!hasCapacity && !isNonApplicationGroupEventLocked(groupId, event)) {
                    if (retryPendingAppEventsLocked(onlyGroupId = groupId)) {
                        engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
                    }
                    retryPendingSiblingWelcomesLocked(onlyGroupId = groupId, fromReplay = false)
                    val stillNoCapacity = stores != null && (
                        !stores.hasPendingSiblingWelcomeCapacityFor(estimatedPayloadBytes) ||
                            !stores.hasPendingAppEventCapacityFor(estimatedPayloadBytes)
                        )
                    if (stillNoCapacity) {
                        logger.w("Deferring hidden group event ${event.id.take(8)}…: pending device-group continuation storage at capacity")
                        refreshSnapshotLocked()
                        return@withLock DeviceGroupRouteOutcome.DEFER_RETRY
                    }
                }
                if (!recordCurrentEpochLeafSlotsLocked(groupId)) {
                    logger.w("Deferring hidden group event ${event.id.take(8)}…: epoch leaf-slot history could not be hydrated")
                    refreshSnapshotLocked()
                    return@withLock DeviceGroupRouteOutcome.DEFER_RETRY
                }
                val hasGroupAndRoster = engine.withStateTransition {
                    engine.groupManager.getGroup(groupId) != null && groups.roster() != null
                }
                if (!hasGroupAndRoster && !isNonApplicationGroupEventLocked(groupId, event)) {
                    logger.w("Deferring hidden group event ${event.id.take(8)}…: device group or roster unavailable for sender authentication")
                    refreshSnapshotLocked()
                    return@withLock DeviceGroupRouteOutcome.DEFER_RETRY
                }
                var capturedSiblingWelcome: PendingSiblingWelcome? = null
                var capturedAppEvent: PendingDeviceGroupAppEvent? = null
                val result = try {
                    engine.processDeviceGroupEvent(event, rewoundClock = clock()) { appMsg ->
                        if (!groups.isTrustedDeviceGroup(appMsg.groupId)) {
                            throw IllegalStateException("Untrusted device group ${appMsg.groupId} during hidden event ingest")
                        }
                        val readyForSenderAuth = engine.groupManager.getGroup(appMsg.groupId) != null && groups.roster() != null
                        if (!readyForSenderAuth) {
                            throw IllegalStateException("Missing device group or roster for ${appMsg.groupId} during hidden event ingest")
                        }
                        val inner = appMsg.innerEvent ?: Event.fromJsonOrNull(appMsg.innerEventJson)
                            ?: return@processDeviceGroupEvent false
                        if (inner.kind == MarmotDeviceGroupKinds.SIBLING_WELCOME) {
                            val senderSlot = authenticateSenderSlotLocked(
                                groupId = appMsg.groupId,
                                senderLeafIndex = appMsg.senderLeafIndex,
                                epoch = appMsg.epoch,
                            ) ?: return@processDeviceGroupEvent false
                            val sw = SiblingWelcome.parse(inner.content) ?: return@processDeviceGroupEvent false
                            val ownSlot = groups.trust().ownSlot
                            if (!sw.to.equals(ownSlot, ignoreCase = true) || !sw.from.equals(senderSlot, ignoreCase = true)) {
                                return@processDeviceGroupEvent false
                            }
                            val key = "${appMsg.groupId.lowercase()}:${inner.id.ifBlank { "${appMsg.epoch}:${appMsg.senderLeafIndex}:${event.id}" }}"
                            val entry = PendingSiblingWelcome(
                                key = key,
                                groupId = appMsg.groupId.lowercase(),
                                senderSlot = senderSlot,
                                innerEventJson = appMsg.innerEventJson,
                                senderLeafIndex = appMsg.senderLeafIndex,
                                epoch = appMsg.epoch,
                                createdAt = inner.createdAt,
                            )
                            capturedSiblingWelcome = entry
                            if (stores != null) {
                                stores.savePendingSiblingWelcome(entry)
                            } else {
                                inMemoryPendingSiblingWelcomes[entry.key] = entry
                            }
                            true
                        } else {
                            if (inner.kind == MarmotDeviceGroupKinds.HEARTBEAT &&
                                engine.groupManager.getGroup(appMsg.groupId)?.let { it.epoch != appMsg.epoch } == true
                            ) {
                                return@processDeviceGroupEvent false
                            }
                            val senderSlot = authenticateSenderSlotLocked(
                                groupId = appMsg.groupId,
                                senderLeafIndex = appMsg.senderLeafIndex,
                                epoch = appMsg.epoch,
                            ) ?: return@processDeviceGroupEvent false
                            val key = "${appMsg.groupId.lowercase()}:${inner.id.ifBlank { "${appMsg.epoch}:${appMsg.senderLeafIndex}:${event.id}" }}"
                            val entry = PendingDeviceGroupAppEvent(
                                key = key,
                                groupId = appMsg.groupId.lowercase(),
                                senderSlot = senderSlot,
                                innerEventJson = appMsg.innerEventJson,
                                senderLeafIndex = appMsg.senderLeafIndex,
                                epoch = appMsg.epoch,
                                createdAt = inner.createdAt,
                            )
                            capturedAppEvent = entry
                            if (stores != null) {
                                stores.savePendingAppEvent(entry)
                            } else {
                                inMemoryPendingAppEvents[entry.key] = entry
                            }
                            true
                        }
                    }
                } catch (e: CancellationException) {
                    capturedSiblingWelcome?.let { pending ->
                        inMemoryPendingSiblingWelcomes[pending.key] = pending
                    }
                    capturedAppEvent?.let { pending ->
                        inMemoryPendingAppEvents[pending.key] = pending
                    }
                    if (capturedSiblingWelcome != null || capturedAppEvent != null) {
                        engine.schedulePendingDeviceGroupContinuationDrain()
                    }
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    capturedSiblingWelcome?.let { pending ->
                        inMemoryPendingSiblingWelcomes[pending.key] = pending
                    }
                    capturedAppEvent?.let { pending ->
                        inMemoryPendingAppEvents[pending.key] = pending
                    }
                    throw e
                } catch (t: Throwable) {
                    capturedSiblingWelcome?.let { pending ->
                        inMemoryPendingSiblingWelcomes[pending.key] = pending
                    }
                    capturedAppEvent?.let { pending ->
                        inMemoryPendingAppEvents[pending.key] = pending
                    }
                    if (capturedSiblingWelcome != null || capturedAppEvent != null) {
                        engine.schedulePendingDeviceGroupContinuationDrain()
                    }
                    logger.w("Deferring hidden group event ${event.id.take(8)}…: ${t.message}", t)
                    refreshSnapshotLocked()
                    return@withLock DeviceGroupRouteOutcome.DEFER_RETRY
                }
                eventResult = result
                val persistedSiblingAtomically = capturedSiblingWelcome != null && stores != null
                val persistedAppEventAtomically = capturedAppEvent != null && stores != null
                when (result) {
                    is GroupEventResult.ApplicationMessage -> {
                        val siblingEntry = capturedSiblingWelcome
                        val appEntry = capturedAppEvent
                        if (siblingEntry != null) {
                            dispatchSiblingWelcomeLocked(siblingEntry, alreadyPersisted = persistedSiblingAtomically)
                        } else if (appEntry != null) {
                            val innerKind = runCatching { Event.fromJsonOrNull(appEntry.innerEventJson)?.kind }.getOrNull()
                            if (innerKind == MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_REQUEST ||
                                innerKind == MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_HAND_OFF ||
                                innerKind == MarmotDeviceGroupKinds.LINK_CHAT_INVENTORY
                            ) {
                                triggerRoomSyncPump = true
                            }
                            dispatchPendingAppEventLocked(appEntry, alreadyPersisted = persistedAppEventAtomically)
                        }
                    }
                    is GroupEventResult.CommitProcessed -> {
                        triggerRoomSyncPump = true
                        engine.withStateTransition {
                            manager.recordRetentionForCurrentEpoch(result.groupId)
                            manager.syncGroupSystemRows(result.groupId, leavers = result.departedBySelfRemove)
                        }
                        recordCurrentEpochLeafSlotsLocked(result.groupId)
                        retryPendingAppEventsLocked(onlyGroupId = result.groupId)
                    }
                    is GroupEventResult.Duplicate -> {
                        retryPendingAppEventsLocked(onlyGroupId = result.groupId)
                        retryPendingSiblingWelcomesLocked(onlyGroupId = result.groupId, fromReplay = true)
                        if (stores != null && (
                                inMemoryPendingSiblingWelcomes.values.any { it.groupId.equals(result.groupId, ignoreCase = true) } ||
                                    inMemoryPendingAppEvents.values.any { it.groupId.equals(result.groupId, ignoreCase = true) }
                                )
                        ) {
                            refreshSnapshotLocked()
                            if (hasPendingContinuationsLocked()) {
                                engine.schedulePendingDeviceGroupContinuationDrain()
                            }
                            return@withLock DeviceGroupRouteOutcome.DEFER_RETRY
                        }
                    }
                    is GroupEventResult.Error -> {
                        logger.w("Hidden group event failed closed: ${result.message}")
                    }
                    else -> Unit
                }
                engine.withStateTransition { refreshGroupsWithoutSignerLocked() }
                recordCurrentEpochLeafSlotsLocked(groupId)
                if (manager.inboundProcessor.openConvergencePasses().isNotEmpty()) {
                    engine.settleLater()
                }
                beforePeekOutboxInOnGroupEventHookForTest?.invoke()
                shouldFlushOutbox = groups.peekOutbox().isNotEmpty()
            }
            deviceStores?.consumeWorkSaveFailure()?.let { failure ->
                engine.scheduleHistoryRecoveryPump(this)
                throw failure
            }
            var recoveryError = false
            if (eventResult !is GroupEventResult.Error) {
                val now = clock()
                recoveryError = importPendingHistoryLocked(now) || recoveryError
                recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
                recoveryError = deliverOwedHistoryLocked(now) || recoveryError
                recoveryError = flushPendingHistoryDeliveriesLocked(now) || recoveryError
            }
            shouldFlushOutbox = shouldFlushOutbox || groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()
            refreshSnapshotLocked(historyRecoveryError = recoveryError)
            if (hasPendingContinuationsLocked()) {
                engine.schedulePendingDeviceGroupContinuationDrain()
            }
            if (_state.value.historyStatus.hasPendingWork) {
                engine.scheduleHistoryRecoveryPump(this)
            }
            if (triggerRoomSyncPump && groups.deviceGroupNostrId() != null) {
                engine.scheduleDeviceGroupRoomSyncPump(this)
            }
            DeviceGroupRouteOutcome.CONSUMED
        }
        if (outcome == DeviceGroupRouteOutcome.CONSUMED && engine.isActive) {
            val handledKpEvents = drainPendingKeyPackageAppEventsOutsideLocks(onlyGroupId = event.groupId())
            val handledDeferredKp = drainDeferredKeyPackageRequestsOutsideLocks()
            if (handledKpEvents || handledDeferredKp) {
                shouldFlushOutbox = true
            }
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return outcome
    }

    private fun isNonApplicationGroupEventLocked(
        groupId: HexKey,
        event: GroupEvent,
    ): Boolean {
        val group = engine.groupManager.getGroup(groupId) ?: return false
        val outerKeys = listOf(group.exporterSecret()) + engine.groupManager.retainedExporterSecrets(groupId)
        val mlsBytes = outerKeys.firstNotNullOfOrNull { key ->
            runCatching { GroupEventEncryption.decrypt(event.encryptedContent(), key) }.getOrNull()
        } ?: return false
        return runCatching {
            val message = MlsMessage.decodeTls(TlsReader(mlsBytes))
            when (message.wireFormat) {
                WireFormat.PUBLIC_MESSAGE -> true
                WireFormat.PRIVATE_MESSAGE ->
                    PrivateMessage.decodeTls(TlsReader(message.payload)).contentType != ContentType.APPLICATION
                else -> false
            }
        }.getOrDefault(false)
    }

    private suspend fun hydrateEpochLeafSlotsLocked(): Boolean {
        if (epochLeafSlotsLoaded) return true
        val persisted = try {
            deviceStores?.loadEpochLeafSlots()
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed to load epoch leaf-slot map; deferring until hydration succeeds: ${t.message}", t)
            return false
        }
        if (persisted != null) {
            epochLeafSlotsGroupId = persisted.first.lowercase()
            epochLeafSlots.clear()
            epochLeafSlots.putAll(
                persisted.second.entries
                    .sortedBy { it.key }
                    .associate { it.key to it.value },
            )
        }
        epochLeafSlotsLoaded = true
        return true
    }

    private suspend fun persistEpochLeafSlotsBestEffortLocked(
        clear: Boolean,
        groupId: HexKey? = null,
    ) {
        val stores = deviceStores ?: run {
            epochLeafSlotsDirty = false
            return
        }
        try {
            if (clear) {
                stores.clearEpochLeafSlots()
            } else {
                stores.saveEpochLeafSlots(checkNotNull(groupId), epochLeafSlots)
            }
            epochLeafSlotsDirty = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            epochLeafSlotsDirty = true
            logger.w("Failed to persist epoch leaf-slot map; retaining in memory: ${t.message}", t)
        }
    }

    private suspend fun recordCurrentEpochLeafSlotsLocked(groupId: HexKey): Boolean = engine.withStateTransition {
        if (!hydrateEpochLeafSlotsLocked()) return@withStateTransition false
        val normalized = groupId.lowercase()
        val trustedId = groups.deviceGroupNostrId()?.lowercase()
        if (trustedId != null && trustedId != normalized) {
            if (epochLeafSlots.isNotEmpty() || epochLeafSlotsGroupId != trustedId || epochLeafSlotsDirty) {
                epochLeafSlots.clear()
                epochLeafSlotsGroupId = trustedId
                persistEpochLeafSlotsBestEffortLocked(clear = true)
            }
            return@withStateTransition true
        }
        var changed = false
        if (epochLeafSlotsGroupId != null && epochLeafSlotsGroupId != normalized) {
            epochLeafSlots.clear()
            changed = true
        }
        if (epochLeafSlotsGroupId != normalized) {
            epochLeafSlotsGroupId = normalized
            changed = true
        }
        val group = engine.groupManager.getGroup(groupId) ?: return@withStateTransition true
        val roster = groups.roster() ?: return@withStateTransition true
        val view = group.view()
        val map = hashMapOf<Int, HexKey>()
        val suite = group.cipherSuite
        for (i in 0 until view.leafCount) {
            val leaf = view.leafNode(i) ?: continue
            (DeviceTagV1.read(leaf, roster, suite) as? DeviceTagV1.Claim.Device)?.let { claim ->
                map[i] = claim.slot.lowercase()
            }
        }
        if (epochLeafSlots[group.epoch] != map) {
            epochLeafSlots[group.epoch] = map
            changed = true
        }
        while (epochLeafSlots.size > MAX_RETAINED_EPOCH_LEAF_SLOTS) {
            val oldest = epochLeafSlots.keys.firstOrNull() ?: break
            epochLeafSlots.remove(oldest)
            changed = true
        }
        if (changed || epochLeafSlotsDirty) {
            persistEpochLeafSlotsBestEffortLocked(clear = false, groupId = normalized)
        }
        true
    }

    private suspend fun authenticateSenderSlotLocked(
        groupId: HexKey,
        senderLeafIndex: Int,
        epoch: Long,
    ): HexKey? = engine.withStateTransition {
        if (!hydrateEpochLeafSlotsLocked()) return@withStateTransition null
        val group = engine.groupManager.getGroup(groupId) ?: return@withStateTransition null
        val roster = groups.roster() ?: return@withStateTransition null
        val slot = if (epoch == group.epoch) {
            val leaf = group.view().leafNode(senderLeafIndex) ?: return@withStateTransition null
            (DeviceTagV1.read(leaf, roster, group.cipherSuite) as? DeviceTagV1.Claim.Device)?.slot
        } else {
            epochLeafSlots[epoch]?.get(senderLeafIndex)
        }?.lowercase() ?: return@withStateTransition null
        val ownSlot = groups.trust().ownSlot.lowercase()
        if (slot == ownSlot || roster.device(slot) == null) return@withStateTransition null
        slot
    }

    private suspend fun consumeIssuedKeyPackageLocked(
        kpStore: com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackageStore?,
        ref: HexKey,
    ) {
        val stores = deviceStores
        if (stores != null) {
            stores.consumeIssuedKeyPackage(ref)
            return
        }
        if (kpStore == null) return
        val current = kpStore.load() ?: PrivateKeyPackages()
        val remaining = current.issued.filterNot { it.ref == ref }
        if (remaining.size != current.issued.size) {
            kpStore.save(current.copy(issued = remaining))
        }
    }

    private inline fun <reified T : Throwable> Throwable?.findCausal(): T? {
        var current = this
        var steps = 0
        while (current != null && steps < 32) {
            if (current is T) return current
            val next = current.cause
            if (next === current) break
            current = next
            steps++
        }
        return null
    }

    private suspend fun dispatchPendingAppEventLocked(
        entry: PendingDeviceGroupAppEvent,
        alreadyPersisted: Boolean = false,
    ) {
        val stores = deviceStores
        if (!alreadyPersisted && stores != null) {
            try {
                stores.savePendingAppEvent(entry)
                inMemoryPendingAppEvents.remove(entry.key)
            } catch (e: CancellationException) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                inMemoryPendingAppEvents[entry.key] = entry
                logger.w("Failed to persist device-group app event continuation; retaining in memory: ${t.message}", t)
                return
            }
        }

        suspend fun dropPending() {
            if (stores != null) {
                stores.removePendingAppEvent(entry.key)
            }
            inMemoryPendingAppEvents.remove(entry.key)
        }

        var deferredFrostEvent: DeferredFrostAppEvent? = null
        var pendingCustodyMerge: Triple<HexKey, CeremonyCustodyPayloadV1, Set<HexKey>>? = null
        val outcome = try {
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                if (!groups.isTrustedDeviceGroup(entry.groupId)) {
                    return@withStateTransition AppEventDispatchOutcome.DROP
                }
                val group = engine.groupManager.getGroup(entry.groupId)
                    ?: return@withStateTransition AppEventDispatchOutcome.KEEP
                val roster = groups.roster()
                    ?: return@withStateTransition AppEventDispatchOutcome.KEEP
                val inner = Event.fromJsonOrNull(entry.innerEventJson)
                    ?: return@withStateTransition AppEventDispatchOutcome.DROP
                if (inner.kind == MarmotDeviceGroupKinds.HEARTBEAT && entry.epoch != group.epoch) {
                    return@withStateTransition AppEventDispatchOutcome.DROP
                }
                val senderSlot = entry.senderSlot.lowercase().ifBlank {
                    if (!hydrateEpochLeafSlotsLocked()) {
                        return@withStateTransition AppEventDispatchOutcome.KEEP
                    }
                    authenticateSenderSlotLocked(entry.groupId, entry.senderLeafIndex, entry.epoch)
                        .orEmpty()
                        .lowercase()
                }
                val trust = groups.trust()
                if (senderSlot.isEmpty() || senderSlot == trust.ownSlot.lowercase() || roster.device(senderSlot) == null) {
                    return@withStateTransition AppEventDispatchOutcome.DROP
                }
                val view = group.view()
                val suite = group.cipherSuite
                val currentLeafIndex = (0 until view.leafCount).firstOrNull { idx ->
                    val leaf = view.leafNode(idx) ?: return@firstOrNull false
                    (DeviceTagV1.read(leaf, roster, suite) as? DeviceTagV1.Claim.Device)?.slot.equals(senderSlot, ignoreCase = true)
                }
                if (currentLeafIndex == null) {
                    if (entry.epoch == group.epoch) {
                        return@withStateTransition AppEventDispatchOutcome.DROP
                    }
                    logger.w(
                        "Retaining historical device-group app event ${entry.key}: sender ${senderSlot.take(8)}… has no live tagged leaf at epoch ${group.epoch}",
                    )
                    return@withStateTransition AppEventDispatchOutcome.KEEP
                }
                val isKeyPackageRequest = inner.kind == MarmotDeviceGroupKinds.PRIVATE_KEY_PACKAGE_REQUEST
                if (isKeyPackageRequest && stores != null) {
                    // Handled lock-free outside DeviceGroupRouter.mutex and stateTransitionMutex by
                    // drainPendingKeyPackageAppEventsOutsideLocks() so kind:450 remote signing never holds locks.
                    return@withStateTransition AppEventDispatchOutcome.KEEP
                }
                val signerBucket = KEY_PACKAGE_ISSUE_SIGNER_BUCKET
                if (isKeyPackageRequest && isBackgroundSignerCoolingDownLocked(signerBucket, clock())) {
                    return@withStateTransition AppEventDispatchOutcome.KEEP
                }
                if (inner.kind == DeviceCeremonyLeadership.CUSTODY_SYNC_KIND) {
                    val senderEntry = roster.device(senderSlot)
                    val removalDecisions = groups.trust().removalDecisions.mapTo(HashSet()) { it.slot.lowercase() }
                    val senderEligible = senderEntry != null &&
                        senderEntry.status != DeviceStatusV1.LEAVING &&
                        senderEntry.status != DeviceStatusV1.MOVED &&
                        senderSlot !in removalDecisions
                    if (!senderEligible) {
                        return@withStateTransition AppEventDispatchOutcome.DROP
                    }
                    val payload = CeremonyCustodyPayloadV1.decodeOrNull(inner.content)
                        ?: return@withStateTransition AppEventDispatchOutcome.DROP
                    val rosterSlots = roster.devices
                        .filter { it.status != DeviceStatusV1.LEAVING && it.status != DeviceStatusV1.MOVED && it.slot.lowercase() !in removalDecisions }
                        .mapTo(HashSet()) { it.slot.lowercase() }
                    pendingCustodyMerge = Triple(senderSlot, payload, rosterSlots)
                    return@withStateTransition AppEventDispatchOutcome.DROP
                }
                beforeAppEventDispatchForTest?.invoke(entry)
                if (DeviceGroupSignedStateBridge.isSignedStateKind(inner.kind)) {
                    return@withStateTransition dispatchSignedStateAppEventLocked(
                        deviceGroupId = entry.groupId,
                        senderSlot = senderSlot,
                        inner = inner,
                        entryCreatedAt = entry.createdAt,
                        now = clock(),
                    )
                }
                if (inner.kind == DeviceGroupFrostCustody.FROST_CUSTODY_KIND ||
                    inner.kind == DeviceGroupRemoteSigning.FROST_REMOTE_SIGN_KIND
                ) {
                    deferredFrostEvent = DeferredFrostAppEvent(
                        groupId = entry.groupId,
                        inner = inner,
                        senderSlot = senderSlot,
                        roster = roster,
                        ownSlot = trust.ownSlot,
                        removalDecisionSlots = trust.removalDecisions.mapTo(HashSet()) { it.slot.lowercase() },
                    )
                    return@withStateTransition AppEventDispatchOutcome.DROP
                }
                try {
                    DeviceGroupDelivery.withSignerTimeout(
                        timeoutMs = if (isKeyPackageRequest) signerBackgroundTimeoutMs else 0L,
                        operation = "device-group app event kind=${inner.kind}",
                    ) {
                        groups.onAppEvent(
                            entry.groupId,
                            entry.innerEventJson,
                            currentLeafIndex,
                            group.epoch,
                            now = clock(),
                        )
                    }
                    if (isKeyPackageRequest) {
                        clearSignerBackoffLocked(signerBucket)
                    }
                } finally {
                    withContext(NonCancellable) {
                        engine.evictRejectedMaterializations()
                    }
                }
                if (deviceStores?.hasPendingWorkSaveFailure() == true) {
                    AppEventDispatchOutcome.KEEP
                } else {
                    AppEventDispatchOutcome.DROP
                }
            }
        } catch (e: CancellationException) {
            engine.schedulePendingDeviceGroupContinuationDrain()
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (e: mobi.giza.compose.exceptions.MarmotConvergencePendingException) {
            logger.w("Deferring device-group app event continuation ${entry.key} while convergence reset is pending: ${e.message}")
            engine.schedulePendingDeviceGroupContinuationDrain()
            return
        } catch (t: Throwable) {
            val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
            if (failureKind != null) {
                recordSignerFailureLocked(KEY_PACKAGE_ISSUE_SIGNER_BUCKET, failureKind, clock())
                logger.w("Deferring device-group app event continuation ${entry.key} after remote signer $failureKind: ${t.message}")
            } else {
                logger.w("Device-group app event dispatch failed; retaining continuation ${entry.key}: ${t.message}", t)
            }
            return
        }

        if (deferredFrostEvent != null) {
            try {
                handleFrostAppEventOutsideStateTransitionLocked(checkNotNull(deferredFrostEvent))
            } catch (e: CancellationException) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("FROST device-group app event dispatch failed; retaining continuation ${entry.key}: ${t.message}", t)
                return
            }
        }

        if (pendingCustodyMerge != null && stores != null) {
            val (senderSlot, payload, rosterSlots) = pendingCustodyMerge!!
            try {
                val ownSlot = groups.trust().ownSlot
                val terminalPinnedSessions = if (payload.pinnedDkgLeaders.isNotEmpty()) {
                    stores.loadCeremonyLeadership().pinnedDkgLeaderBySession.keys.filterTo(HashSet()) { sessionId ->
                        DeviceCeremonyLeadership.isTerminalCeremonySession(database, sessionId, stores.ownerPublicKey) == true
                    }
                } else {
                    emptySet()
                }
                var changed = false
                stores.updateCeremonyLeadership { latest ->
                    val merged = DeviceCeremonyLeadership.mergeRemoteCustody(
                        current = latest,
                        senderSlot = senderSlot,
                        payload = payload,
                        rosterSlots = rosterSlots,
                        ownSlot = ownSlot,
                        terminalPinnedSessions = terminalPinnedSessions,
                    )
                    changed = merged != latest
                    merged
                }
                if (changed) {
                    // If a sibling advertised a key generation that this device does not hold,
                    // immediately enqueue our generation-pinned non-holder attestation so custody
                    // converges in one round-trip without blocking leadership.
                    ensurePendingOutboundAppEventsLoadedLocked()
                    val enqueuedReply = maybeEnqueueCeremonyLeadershipLocked(clock())
                    if (outboundAppEventsDirty) {
                        persistPendingOutboundAppEventsLocked()
                    }
                    if (enqueuedReply) {
                        engine.scheduleDeviceGroupRoomSyncPump()
                    }
                }
            } catch (e: CancellationException) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed persisting ceremony custody sync from ${senderSlot.take(8)}…; retaining continuation: ${t.message}", t)
                return
            }
        }

        if (outcome == AppEventDispatchOutcome.DROP) {
            try {
                dropPending()
            } catch (e: CancellationException) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to remove completed device-group app event continuation ${entry.key}: ${t.message}", t)
            }
        }
    }

    private suspend fun retryPendingAppEventsLocked(onlyGroupId: HexKey? = null): Boolean {
        val stores = deviceStores
        val persistedEntries = stores?.loadPendingAppEvents().orEmpty()
        val persistedKeys = persistedEntries.mapTo(HashSet()) { it.key }
        val merged = linkedMapOf<String, Pair<PendingDeviceGroupAppEvent, Boolean>>()
        persistedEntries.forEach { entry ->
            merged[entry.key] = entry to true
        }
        inMemoryPendingAppEvents.values.forEach { entry ->
            if (entry.key !in persistedKeys) {
                merged[entry.key] = entry to false
            }
        }
        if (merged.isEmpty()) return false
        var dispatched = false
        for ((entry, alreadyPersisted) in merged.values) {
            if (onlyGroupId != null && !entry.groupId.equals(onlyGroupId, ignoreCase = true)) continue
            dispatched = true
            dispatchPendingAppEventLocked(entry, alreadyPersisted = alreadyPersisted)
        }
        return dispatched
    }

    private suspend fun dispatchSiblingWelcomeLocked(
        entry: PendingSiblingWelcome,
        alreadyPersisted: Boolean = false,
    ) {
        val stores = deviceStores
        if (!alreadyPersisted && stores != null) {
            try {
                stores.savePendingSiblingWelcome(entry)
                inMemoryPendingSiblingWelcomes.remove(entry.key)
            } catch (e: CancellationException) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                inMemoryPendingSiblingWelcomes[entry.key] = entry
                logger.w("Failed to persist sibling Welcome continuation; retaining in memory: ${t.message}", t)
                return
            }
        }

        suspend fun dropPending() {
            if (stores != null) {
                stores.removePendingSiblingWelcome(entry.key)
            }
            inMemoryPendingSiblingWelcomes.remove(entry.key)
        }

        if (!groups.isTrustedDeviceGroup(entry.groupId)) {
            dropPending()
            return
        }
        val trust = groups.trust()
        val roster = groups.roster() ?: return
        if (entry.senderSlot.equals(trust.ownSlot, ignoreCase = true) || roster.device(entry.senderSlot) == null) {
            dropPending()
            return
        }
        val inner = Event.fromJsonOrNull(entry.innerEventJson)
        val sw = inner?.let { SiblingWelcome.parse(it.content) }
        if (sw == null || !sw.to.equals(trust.ownSlot, ignoreCase = true) || !sw.from.equals(entry.senderSlot, ignoreCase = true)) {
            dropPending()
            return
        }

        val kpStore = stores?.privateKeyPackages ?: manager.deviceGroupConfig?.privateKeyPackageStore
        val kps = kpStore?.load() ?: PrivateKeyPackages()
        val issued = kps.issued.firstOrNull {
            it.ref == sw.keyPackageRef && it.toSlot.equals(entry.senderSlot, ignoreCase = true)
        }
        if (issued == null) {
            dropPending()
            return
        }
        val bundle = try {
            KeyPackageBundleCodec.decode(issued.bundle)
        } catch (t: IllegalArgumentException) {
            logger.w("Quarantining sibling Welcome ${entry.key} with corrupt issued KeyPackage bundle: ${t.message}")
            dropPending()
            return
        }
        val joinedAt = try {
            Instant.fromEpochSeconds(entry.createdAt)
        } catch (t: IllegalArgumentException) {
            logger.w("Quarantining sibling Welcome ${entry.key} with out-of-range timestamp ${entry.createdAt}: ${t.message}")
            dropPending()
            return
        }

        val welcomeCtx = RoutedMlsGroupStateStore.WelcomeMaterializationContext()
        var evicted = emptySet<String>()
        val joinResult = try {
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                try {
                    withContext(
                        SiblingRoomMaterializer.JoinTimestampContext(joinedAt) +
                            welcomeCtx,
                    ) {
                        manager.joinSiblingWelcome(sw.welcome, bundle)
                    }
                } finally {
                    withContext(NonCancellable) {
                        evicted = engine.evictRejectedMaterializations()
                    }
                }
            }
        } catch (e: CancellationException) {
            engine.schedulePendingDeviceGroupContinuationDrain()
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Sibling Welcome failed closed: ${t.message}", t)
            return
        }
        if (joinResult is WelcomeResult.Error) {
            joinResult.cause.findCausal<CancellationException>()?.let {
                engine.schedulePendingDeviceGroupContinuationDrain()
                throw it
            }
            joinResult.cause.findCausal<mobi.giza.compose.security.DatabaseStateRollbackException>()?.let { throw it }
        }
        if (welcomeCtx.permanentlyRefused) {
            logger.w("Quarantining permanently refused sibling Welcome ${entry.key}")
            dropPending()
            return
        }
        if (evicted.isNotEmpty()) return

        val routedStore = engine.store as? RoutedMlsGroupStateStore
        when (joinResult) {
            is WelcomeResult.Joined -> {
                if (routedStore != null && !routedStore.activeOwnRoomExists(joinResult.nostrGroupId)) return
                try {
                    beforeSiblingWelcomeFollowThroughForTest?.invoke(entry, false)
                    sw.invitationGeneration?.let {
                        engine.withStateTransition {
                            groups.onChatAdmitted(joinResult.nostrGroupId, inheritedGeneration = it, founded = false)
                        }
                    }
                    val pendingSignedStateRoomId = recordSignedStateRequestIfMissingLocked(
                        deviceGroupId = entry.groupId,
                        routingId = joinResult.nostrGroupId,
                        senderSlot = entry.senderSlot,
                        now = clock(),
                    )
                    consumeIssuedKeyPackageLocked(kpStore, issued.ref)
                    dropPending()
                    if (pendingSignedStateRoomId != null) {
                        drainSignedStateBestEffortLocked(entry.groupId, clock())
                    }
                } catch (e: CancellationException) {
                    engine.schedulePendingDeviceGroupContinuationDrain()
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Sibling Welcome post-join follow-through failed; retaining continuation: ${t.message}", t)
                }
            }
            is WelcomeResult.AlreadyJoined -> {
                if (routedStore != null && !routedStore.activeOwnRoomExists(joinResult.nostrGroupId)) return
                try {
                    beforeSiblingWelcomeFollowThroughForTest?.invoke(entry, true)
                    engine.withStateTransition {
                        manager.publishGate.clearGate(joinResult.nostrGroupId)
                        manager.subscriptionManager.subscribeGroup(joinResult.nostrGroupId)
                        manager.recordRetentionForCurrentEpoch(joinResult.nostrGroupId)
                        manager.syncGroupSystemRows(joinResult.nostrGroupId)
                        sw.invitationGeneration?.let {
                            groups.onChatAdmitted(joinResult.nostrGroupId, inheritedGeneration = it, founded = false)
                        }
                    }
                    val pendingSignedStateRoomId = recordSignedStateRequestIfMissingLocked(
                        deviceGroupId = entry.groupId,
                        routingId = joinResult.nostrGroupId,
                        senderSlot = entry.senderSlot,
                        now = clock(),
                    )
                    consumeIssuedKeyPackageLocked(kpStore, issued.ref)
                    dropPending()
                    if (pendingSignedStateRoomId != null) {
                        drainSignedStateBestEffortLocked(entry.groupId, clock())
                    }
                } catch (e: CancellationException) {
                    engine.schedulePendingDeviceGroupContinuationDrain()
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Sibling Welcome AlreadyJoined recovery failed; retaining continuation: ${t.message}", t)
                }
            }
            is WelcomeResult.HeldForPqKeyConfirmation -> {
                logger.d("Sibling Welcome held for PQ key confirmation; retaining continuation")
            }
            is WelcomeResult.Error -> {
                val cause = joinResult.cause
                val retryablePqHold =
                    cause is PeerPqKeyUnconfirmedException ||
                        cause is AccountPqSeedUnavailableException
                if (welcomeCtx.enteredStorePersist || retryablePqHold) {
                    logger.w("Sibling Welcome join hit retryable error; retaining continuation: ${joinResult.message}")
                } else {
                    logger.w("Quarantining permanently invalid sibling Welcome ${entry.key}: ${joinResult.message}")
                    dropPending()
                }
            }
        }
    }

    private suspend fun retryPendingSiblingWelcomesLocked(
        onlyGroupId: HexKey? = null,
        @Suppress("UNUSED_PARAMETER") fromReplay: Boolean,
    ) {
        val stores = deviceStores
        val persistedEntries = stores?.loadPendingSiblingWelcomes().orEmpty()
        val persistedKeys = persistedEntries.mapTo(HashSet()) { it.key }
        val merged = linkedMapOf<String, Pair<PendingSiblingWelcome, Boolean>>()
        persistedEntries.forEach { entry ->
            merged[entry.key] = entry to true
        }
        inMemoryPendingSiblingWelcomes.values.forEach { entry ->
            if (entry.key !in persistedKeys) {
                merged[entry.key] = entry to false
            }
        }
        if (merged.isEmpty()) return
        for ((entry, alreadyPersisted) in merged.values) {
            if (onlyGroupId != null && !entry.groupId.equals(onlyGroupId, ignoreCase = true)) continue
            dispatchSiblingWelcomeLocked(entry, alreadyPersisted = alreadyPersisted)
        }
    }

    /** Arms a single-flight engine-scoped backoff retry loop until the outbox drains. */
    internal fun scheduleOutboxRetry() {
        val shouldStart = outboxRetryLock.withLock {
            if (!engine.isActive) {
                false
            } else if (outboxRetryActive) {
                outboxRetryRearmRequested = true
                false
            } else {
                outboxRetryActive = true
                outboxRetryRearmRequested = false
                true
            }
        }
        if (!shouldStart) return
        val launched = engine.launchEngineTask {
            var backoffMs = outboxRetryInitialDelayMs.coerceAtLeast(1L)
            var abnormalExit = false
            try {
                while (engine.isActive) {
                    delay(backoffMs)
                    if (!engine.isActive) break
                    outboxRetryLock.withLock { outboxRetryRearmRequested = false }
                    val result = flushDeviceGroupOutboxInternal()
                    if (!result.hasRemainder) {
                        val shouldBreak = outboxRetryLock.withLock { !outboxRetryRearmRequested }
                        if (shouldBreak) break
                        backoffMs = outboxRetryInitialDelayMs.coerceAtLeast(1L)
                        continue
                    }
                    backoffMs = if (result.madeProgress) {
                        outboxRetryInitialDelayMs.coerceAtLeast(1L)
                    } else {
                        (backoffMs * 2).coerceAtMost(outboxRetryMaxDelayMs.coerceAtLeast(1L))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                abnormalExit = true
                logger.w("Device-group outbox retry loop failed; rescheduling: ${t.message}", t)
            } finally {
                val currentJob = currentCoroutineContext()[Job]
                val shouldRelaunch = outboxRetryLock.withLock {
                    if (outboxRetryJob === currentJob) {
                        outboxRetryJob = null
                    }
                    outboxRetryActive = false
                    val rearm = outboxRetryRearmRequested || abnormalExit
                    outboxRetryRearmRequested = false
                    rearm && engine.isActive
                }
                if (shouldRelaunch) {
                    scheduleOutboxRetry()
                }
            }
        }
        if (launched == null) {
            outboxRetryLock.withLock {
                outboxRetryActive = false
                outboxRetryJob = null
                outboxRetryRearmRequested = false
            }
        } else {
            outboxRetryLock.withLock {
                if (outboxRetryActive && launched.isActive) {
                    outboxRetryJob = launched
                }
            }
        }
    }

    private suspend fun flushDeviceGroupOutboxInternal(): OutboxFlushResult {
        if (!engine.isActive) return OutboxFlushResult(madeProgress = false, hasRemainder = false)
        val callerStart = TimeSource.Monotonic.markNow()
        val callerBudgetMs = outboxFlushBudgetMs.coerceAtLeast(1L)

        val leader: Deferred<OutboxFlushResult> = outboxFlushLock.withLock {
            val existing = activeOutboxFlushJob
            if (existing != null && existing.isActive) {
                existing
            } else {
                val created = engine.asyncEngineTask {
                    try {
                        runSingleOutboxFlush()
                    } finally {
                        val selfJob = currentCoroutineContext()[Job]
                        outboxFlushLock.withLock {
                            if (activeOutboxFlushJob === selfJob) {
                                activeOutboxFlushJob = null
                            }
                        }
                    }
                }
                if (created != null) {
                    activeOutboxFlushJob = created
                }
                created
            }
        } ?: return OutboxFlushResult(madeProgress = false, hasRemainder = false)

        val remainingWaitMs = (callerBudgetMs - callerStart.elapsedNow().inWholeMilliseconds)
            .coerceAtLeast(0L) + OUTBOX_SETTLE_GRACE_MS
        val result = withTimeoutOrNull(remainingWaitMs) {
            try {
                leader.await()
            } catch (e: CancellationException) {
                if (!engine.isActive) {
                    OutboxFlushResult(madeProgress = false, hasRemainder = false)
                } else {
                    throw e
                }
            }
        }
        if (result == null) {
            scheduleOutboxRetry()
            return OutboxFlushResult(madeProgress = false, hasRemainder = true)
        }
        return result
    }

    private suspend fun runSingleOutboxFlush(): OutboxFlushResult {
        val started = TimeSource.Monotonic.markNow()
        val budgetMs = outboxFlushBudgetMs.coerceAtLeast(1L)
        val failedThisRun = hashSetOf<HexKey>()
        val targetFailureCounts = hashMapOf<Set<NormalizedRelayUrl>, Int>()
        var madeProgress = false
        var outboxBudgetExhausted = false

        try {
            while (engine.isActive) {
                if (started.elapsedNow().inWholeMilliseconds >= budgetMs) break
                val batch = mutex.withLock {
                    if (!engine.isActive) {
                        emptyList()
                    } else {
                        val allEntries = groups.peekOutbox()
                        if (allEntries.isEmpty()) {
                            deprioritizedOutboxEventIds.clear()
                            emptyList()
                        } else {
                            val currentIds = allEntries.mapTo(HashSet(allEntries.size)) { it.signedEvent.id }
                            deprioritizedOutboxEventIds.retainAll(currentIds)
                            val persistedRelays = deviceStores?.loadOutboxRelays().orEmpty()
                            val ordered = ArrayList<OutboundGroupEvent>(allEntries.size).apply {
                                for (entry in allEntries) {
                                    if (entry.signedEvent.id !in deprioritizedOutboxEventIds) add(entry)
                                }
                                for (entry in allEntries) {
                                    if (entry.signedEvent.id in deprioritizedOutboxEventIds) add(entry)
                                }
                            }
                            val selected = ArrayList<Pair<OutboundGroupEvent, Set<NormalizedRelayUrl>>>(MAX_OUTBOX_BATCH_SIZE)
                            for (entry in ordered) {
                                if (entry.signedEvent.id in failedThisRun) continue
                                val targets = relaysForOutboundGroupEventLocked(entry, persistedRelays)
                                if (targets.isEmpty()) {
                                    failedThisRun += entry.signedEvent.id
                                    continue
                                }
                                if ((targetFailureCounts[targets] ?: 0) >= TARGET_SUPPRESSION_THRESHOLD) continue
                                selected += entry to targets
                                if (selected.size >= MAX_OUTBOX_BATCH_SIZE) break
                            }
                            selected
                        }
                    }
                }
                if (batch.isEmpty()) break

                val ackedIds = ArrayList<HexKey>(batch.size)
                val newlyDeprioritized = ArrayList<HexKey>()
                var budgetExhausted = false
                for ((entry, targets) in batch) {
                    if (!engine.isActive) break
                    if ((targetFailureCounts[targets] ?: 0) >= TARGET_SUPPRESSION_THRESHOLD) continue
                    val remainingMs = budgetMs - started.elapsedNow().inWholeMilliseconds
                    if (remainingMs <= 0L) {
                        budgetExhausted = true
                        break
                    }
                    val published: Boolean? = withTimeoutOrNull(remainingMs) {
                        try {
                            publisher.publish(entry.signedEvent, targets)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w("Failed publishing device-group outbox event ${entry.signedEvent.id.take(8)}: ${t.message}", t)
                            false
                        }
                    }
                    when (published) {
                        true -> {
                            ackedIds += entry.signedEvent.id
                            targetFailureCounts.remove(targets)
                        }
                        null -> {
                            failedThisRun += entry.signedEvent.id
                            newlyDeprioritized += entry.signedEvent.id
                            targetFailureCounts[targets] = TARGET_SUPPRESSION_THRESHOLD
                            budgetExhausted = true
                            break
                        }
                        false -> {
                            failedThisRun += entry.signedEvent.id
                            newlyDeprioritized += entry.signedEvent.id
                            targetFailureCounts[targets] = (targetFailureCounts[targets] ?: 0) + 1
                            logger.w("Device-group outbox event ${entry.signedEvent.id.take(8)} was not acknowledged")
                        }
                    }
                }

                mutex.withLock {
                    if (!engine.isActive) return OutboxFlushResult(madeProgress = madeProgress, hasRemainder = false)
                    deprioritizedOutboxEventIds.addAll(newlyDeprioritized)
                    if (ackedIds.isNotEmpty()) {
                        deprioritizedOutboxEventIds.removeAll(ackedIds.toSet())
                        groups.ackOutbox(ackedIds)
                        refreshGroupsWithoutSignerLocked()
                        val hasDeferredKpWork = siblingTopUpDeferredForCapacity ||
                            (deviceStores?.work?.load()?.pendingKeyPackageRequests?.isNotEmpty() == true) ||
                            hasPendingKeyPackageAppEventsLocked() ||
                            (KEY_PACKAGE_ISSUE_SIGNER_BUCKET in signerBackoffByBucket)
                        if (hasDeferredKpWork) {
                            armFallbackRetryPumpLocked(earliestRemoteSignerRetryDelayMsLocked(clock()) ?: 1L)
                        }
                        madeProgress = true
                    }
                }
                if (budgetExhausted) {
                    outboxBudgetExhausted = true
                }
                if (budgetExhausted || ackedIds.isEmpty()) break
            }

            while (engine.isActive && !outboxBudgetExhausted) {
                val (appBatch, appTargets) = mutex.withLock {
                    if (!engine.isActive) {
                        emptyList<GroupEvent>() to emptySet()
                    } else {
                        ensurePendingOutboundAppEventsLoadedLocked()
                        val allEntries = pendingOutboundAppEvents.values
                        if (allEntries.isEmpty()) {
                            deprioritizedOutboundAppEventIds.clear()
                            emptyList<GroupEvent>() to emptySet()
                        } else {
                            val currentIds = allEntries.mapTo(HashSet(allEntries.size)) { it.signedEvent.id }
                            deprioritizedOutboundAppEventIds.retainAll(currentIds)
                            val ordered = ArrayList<GroupEvent>(allEntries.size).apply {
                                for (entry in allEntries) {
                                    if (entry.signedEvent.id !in deprioritizedOutboundAppEventIds) add(entry.signedEvent)
                                }
                                for (entry in allEntries) {
                                    if (entry.signedEvent.id in deprioritizedOutboundAppEventIds) add(entry.signedEvent)
                                }
                            }
                            val selected = ordered
                                .filter { it.id !in failedThisRun }
                                .take(MAX_OUTBOX_BATCH_SIZE)
                            selected to if (selected.isEmpty()) emptySet() else relays()
                        }
                    }
                }
                if (appBatch.isEmpty()) break
                if (appTargets.isEmpty()) {
                    failedThisRun.addAll(appBatch.map { it.id })
                    break
                }
                val ackedAppIds = ArrayList<HexKey>(appBatch.size)
                val newlyDeprioritizedAppIds = ArrayList<HexKey>()
                for (entry in appBatch) {
                    if (!engine.isActive) break
                    val remainingMs = budgetMs - started.elapsedNow().inWholeMilliseconds
                    if (remainingMs <= 0L) {
                        outboxBudgetExhausted = true
                        break
                    }
                    val published = withTimeoutOrNull(remainingMs) {
                        try {
                            publisher.publish(entry, appTargets)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w("Failed publishing device-group app event ${entry.id.take(8)}: ${t.message}", t)
                            false
                        }
                    }
                    when (published) {
                        true -> ackedAppIds += entry.id
                        null -> {
                            failedThisRun += entry.id
                            newlyDeprioritizedAppIds += entry.id
                            outboxBudgetExhausted = true
                            break
                        }
                        false -> {
                            failedThisRun += entry.id
                            newlyDeprioritizedAppIds += entry.id
                            logger.w("Device-group app event ${entry.id.take(8)} was not acknowledged")
                        }
                    }
                }
                mutex.withLock {
                    if (!engine.isActive) return OutboxFlushResult(madeProgress = madeProgress, hasRemainder = false)
                    deprioritizedOutboundAppEventIds.addAll(newlyDeprioritizedAppIds)
                    if (ackedAppIds.isNotEmpty()) {
                        deprioritizedOutboundAppEventIds.removeAll(ackedAppIds.toSet())
                        val ackedSet = ackedAppIds.mapTo(HashSet()) { it.lowercase() }
                        val ackedEntries = ArrayList<PendingOutboundAppEvent>()
                        val iter = pendingOutboundAppEvents.entries.iterator()
                        while (iter.hasNext()) {
                            val pending = iter.next().value
                            if (pending.signedEvent.id.lowercase() in ackedSet) {
                                ackedEntries += pending
                                iter.remove()
                            }
                        }
                        if (ackedEntries.isNotEmpty()) {
                            engine.withStateTransition {
                                ackedEntries.forEach { pending ->
                                    when (pending.ackKind) {
                                        DeviceGroupStores.OUTBOUND_APP_ACK_HEARTBEAT -> {
                                            groups.heartbeatSent(pending.ackTimestamp)
                                        }
                                        DeviceGroupStores.OUTBOUND_APP_ACK_PQ_SEED -> {
                                            groups.accountPqSeedSent(pending.ackSlot, pending.ackTimestamp)
                                        }
                                    }
                                }
                                refreshGroupsWithoutSignerLocked()
                            }
                            persistPendingOutboundAppEventsLocked()
                            val hasDeferredKpWork = siblingTopUpDeferredForCapacity ||
                                (deviceStores?.work?.load()?.pendingKeyPackageRequests?.isNotEmpty() == true) ||
                                hasPendingKeyPackageAppEventsLocked() ||
                                (KEY_PACKAGE_ISSUE_SIGNER_BUCKET in signerBackoffByBucket)
                            if (hasDeferredKpWork) {
                                armFallbackRetryPumpLocked(earliestRemoteSignerRetryDelayMsLocked(clock()) ?: 1L)
                            }
                        }
                        madeProgress = true
                    }
                }
                if (ackedAppIds.isEmpty()) break
            }

            val (hasRemainder, hasPendingContinuations) = mutex.withLock {
                if (!engine.isActive) {
                    false to false
                } else {
                    if (madeProgress) {
                        refreshSnapshotLocked()
                    }
                    val rem = groups.peekOutbox().isNotEmpty() || pendingOutboundAppEvents.isNotEmpty()
                    val cont = madeProgress && hasPendingContinuationsLocked()
                    rem to cont
                }
            }
            if (hasRemainder) {
                scheduleOutboxRetry()
            }
            if (hasPendingContinuations) {
                engine.schedulePendingDeviceGroupContinuationDrain()
                engine.scheduleDeviceGroupRoomSyncPump(this)
            }
            return OutboxFlushResult(madeProgress = madeProgress, hasRemainder = hasRemainder)
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Device-group outbox flush failed; scheduling retry: ${t.message}", t)
            scheduleOutboxRetry()
            return OutboxFlushResult(madeProgress = madeProgress, hasRemainder = true)
        }
    }

    private suspend fun relaysForOutboundGroupEventLocked(
        entry: OutboundGroupEvent,
        persistedRelays: Map<String, List<String>>,
    ): Set<NormalizedRelayUrl> {
        val persisted = persistedRelays[entry.signedEvent.id.lowercase()]
            .orEmpty()
            .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }
            .toSet()
        if (persisted.isNotEmpty()) return persisted

        val liveGroupRelays = manager.groupManager.getGroup(entry.nostrGroupId)
            ?.roomRelays()
            .orEmpty()
            .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }
            .toSet()
        if (liveGroupRelays.isNotEmpty()) return liveGroupRelays

        val isOwnDeviceGroup = groups.deviceGroupNostrId()
            ?.equals(entry.nostrGroupId, ignoreCase = true) == true
        if (isOwnDeviceGroup) return relays()

        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(entry.nostrGroupId)
        return database.chatRoomDao()
            .findChatRoomById(chatRoomId)
            ?.chatRoom
            ?.announcedRoomRelays()
            .orEmpty()
            .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }
            .toSet()
    }

    private suspend fun onPairingLocked(message: PairingMessage, createdAt: Long): PairingFollowUps {
        val now = clock()
        newDevice?.takeIf { it.sessionId == message.sessionId }?.let { session ->
            return when (val event = session.receive(message, now)) {
                is NewDevicePairing.Event.Reveal -> {
                    queuePendingPairingMessageLocked(session.sessionId, PairingPhase.REVEAL, event.reveal, now)
                    val emojis = session.code(now)?.map(SasEmojiSymbol::of).orEmpty()
                    newDevicePhase = NewDevicePairingPhase.Comparing(
                        sessionId = session.sessionId,
                        emojis = emojis,
                        otherDeviceConfirmed = false,
                        revealPendingAck = true,
                    )
                    PairingFollowUps(wrapsToSend = listOf(session.sessionId to PairingPhase.REVEAL))
                }
                NewDevicePairing.Event.PeerConfirmed -> {
                    val current = newDevicePhase
                    if (current is NewDevicePairingPhase.Comparing && current.sessionId == session.sessionId) {
                        newDevicePhase = current.copy(otherDeviceConfirmed = true)
                    }
                    PairingFollowUps()
                }
                is NewDevicePairing.Event.Linked -> {
                    pendingNewDeviceLinkedConfirm[session.sessionId] = event.link to event.confirm
                    queuePendingPairingMessageLocked(session.sessionId, PairingPhase.CONFIRM_NEW, event.confirm, now)
                    groups.recordLink(event.link, now)
                    pendingNewDeviceLinkedConfirm.remove(session.sessionId)
                    newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(
                        sessionId = session.sessionId,
                        confirmPendingAck = true,
                    )
                    PairingFollowUps(wrapsToSend = listOf(session.sessionId to PairingPhase.CONFIRM_NEW))
                }
                is NewDevicePairing.Event.Ended -> {
                    clearSessionPairingStateLocked(session.sessionId)
                    groups.cancelLink(session.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    val cancels = event.cancel?.let { listOf(it to relays()) }.orEmpty()
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.of(event.reason))
                    newDevice = null
                    PairingFollowUps(bestEffortCancels = cancels)
                }
                else -> {
                    val pendingLinked = pendingNewDeviceLinkedConfirm[session.sessionId]
                    if (pendingLinked != null) {
                        queuePendingPairingMessageLocked(session.sessionId, PairingPhase.CONFIRM_NEW, pendingLinked.second, now)
                        groups.recordLink(pendingLinked.first, now)
                        pendingNewDeviceLinkedConfirm.remove(session.sessionId)
                        newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(
                            sessionId = session.sessionId,
                            confirmPendingAck = true,
                        )
                        PairingFollowUps(wrapsToSend = listOf(session.sessionId to PairingPhase.CONFIRM_NEW))
                    } else {
                        PairingFollowUps()
                    }
                }
            }
        }
        val trust = groups.trust()
        if ((trust.unlinked || trust.pendingLink != null || newDevice != null) && message is PairingMessage.Request) {
            return PairingFollowUps()
        }
        val pairing = existing()
        return when (val event = pairing.receive(message, createdAt, now)) {
            is ExistingDevicePairing.Event.Requested -> {
                val request = message as PairingMessage.Request
                if (isOwnOrKnownDeviceRequestLocked(request)) {
                    pairing.cancel(event.sessionId)
                    return PairingFollowUps()
                }
                incomingPrompts[event.sessionId] = IncomingPrompt(
                    sessionId = event.sessionId,
                    keyPackageEventId = request.keyPackageEventId,
                    keyPackageRef = request.keyPackageRef,
                    requestedAt = createdAt,
                    state = if (event.competing) {
                        IncomingLinkRequestState.CompetingRequests
                    } else {
                        IncomingLinkRequestState.Preparing
                    },
                )
                if (event.competing) {
                    markCompetingPromptsLocked(now)
                    PairingFollowUps()
                } else {
                    if (prepareAnswerPairingLocked(event.sessionId) == AnswerPrepResult.NEEDS_SEND) {
                        PairingFollowUps(wrapsToSend = listOf(event.sessionId to PairingPhase.ANSWER))
                    } else {
                        PairingFollowUps()
                    }
                }
            }
            is ExistingDevicePairing.Event.CodeReady -> {
                val emojis = pairing.code(event.sessionId, now)?.map(SasEmojiSymbol::of)
                if (emojis != null) {
                    incomingPrompts[event.sessionId]?.state = IncomingLinkRequestState.Comparing(
                        emojis = emojis,
                        canApprove = pairing.canOfferLink(event.sessionId, now),
                    )
                }
                PairingFollowUps()
            }
            is ExistingDevicePairing.Event.Linked -> {
                val approvedLabel = incomingPrompts[event.link.sessionId]?.approvedLabel ?: DEFAULT_NEW_DEVICE_LABEL
                val pendingApproval = PendingApproval(
                    event = event,
                    expiresAt = now + PENDING_APPROVAL_TTL_SECS,
                    approvedLabel = approvedLabel,
                )
                persistPendingPairingApprovalLocked(pendingApproval)
                PairingFollowUps(approvalToRun = pendingApproval)
            }
            is ExistingDevicePairing.Event.Ended -> {
                clearSessionPairingStateLocked(event.sessionId)
                val cancels = event.cancel?.let { listOf(it to relays()) }.orEmpty()
                incomingPrompts[event.sessionId]?.state =
                    IncomingLinkRequestState.Ended(DeviceLinkEndReason.of(event.reason))
                reconcileLivePromptsAfterChangeLocked(now)
                PairingFollowUps(bestEffortCancels = cancels)
            }
            else -> {
                if (message is PairingMessage.Confirm) {
                    val linked = pairing.linked(message.sessionId)
                    if (linked != null &&
                        message.sessionId !in pendingApprovals &&
                        message.sessionId in publications
                    ) {
                        val approvedLabel = incomingPrompts[linked.sessionId]?.approvedLabel ?: DEFAULT_NEW_DEVICE_LABEL
                        val pendingApproval = PendingApproval(
                            event = ExistingDevicePairing.Event.Linked(linked),
                            expiresAt = now + PENDING_APPROVAL_TTL_SECS,
                            approvedLabel = approvedLabel,
                        )
                        persistPendingPairingApprovalLocked(pendingApproval)
                        return PairingFollowUps(approvalToRun = pendingApproval)
                    }
                }
                PairingFollowUps()
            }
        }
    }

    private suspend fun isOwnOrKnownDeviceRequestLocked(request: PairingMessage.Request): Boolean {
        val trust = groups.trust()
        if (trust.linkedKeyPackageRef == request.keyPackageRef) return true
        val refBytes = runCatching { request.keyPackageRef.hexToByteArray() }.getOrNull()
        if (refBytes != null && manager.keyPackageRotationManager.findBundleByRef(refBytes) != null) return true
        val wire = database.nostrEventDao().getNostrEventById(request.keyPackageEventId) ?: return false
        val slot = wire.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return false
        return slot == trust.ownSlot || groups.roster()?.device(slot) != null
    }

    private fun markCompetingPromptsLocked(now: Long) {
        val liveIds = existing?.liveRequests(now)?.map { it.sessionId }?.toSet().orEmpty()
        incomingPrompts.forEach { (id, prompt) ->
            if (id in liveIds &&
                prompt.state !is IncomingLinkRequestState.Ended &&
                prompt.state !is IncomingLinkRequestState.Linked &&
                prompt.state !is IncomingLinkRequestState.WaitingForFirstCommit
            ) {
                prompt.state = IncomingLinkRequestState.CompetingRequests
            }
        }
    }

    private fun reconcileLivePromptsAfterChangeLocked(now: Long) {
        val pairing = existing ?: return
        val competing = pairing.competingRequests(now)
        if (competing) {
            markCompetingPromptsLocked(now)
            return
        }
        val liveMap = pairing.liveRequests(now).associateBy { it.sessionId }
        incomingPrompts.forEach { (id, prompt) ->
            if (id !in liveMap) return@forEach
            when (prompt.state) {
                IncomingLinkRequestState.CompetingRequests -> {
                    val code = pairing.code(id, now)?.map(SasEmojiSymbol::of)
                    prompt.state = if (code != null) {
                        IncomingLinkRequestState.Comparing(code, pairing.canOfferLink(id, now))
                    } else if (liveMap[id]?.answered == true) {
                        IncomingLinkRequestState.Preparing
                    } else {
                        IncomingLinkRequestState.Preparing
                    }
                }
                is IncomingLinkRequestState.Comparing -> {
                    val code = pairing.code(id, now)?.map(SasEmojiSymbol::of)
                    if (code != null) {
                        prompt.state = IncomingLinkRequestState.Comparing(code, pairing.canOfferLink(id, now))
                    }
                }
                else -> Unit
            }
        }
    }

    private data class StagedApprovalContext(
        val staged: MarmotDeviceGroupManager.Staged,
        val newDeviceSlot: HexKey,
        val epochBefore: Long?,
        val minEpoch: Long,
        val relaySet: Set<NormalizedRelayUrl>,
        val wrapNow: Long,
        var wrappedWelcome: WelcomeDelivery? = null,
        var persistedWelcomeEventId: String? = null,
    )

    private suspend fun isDeviceGroupApprovalUnresolvedLocked(groupId: HexKey?): Boolean {
        if (groupId == null) return false
        val convergenceOpen = !engine.inbound.convergenceStatus(groupId).allowsOutboundWork
        if (convergenceOpen) return true
        return engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            !engine.gate.canPrepareLocalCommit(groupId)
        }
    }

    /**
     * Stages a confirmed link under [mutex]/[stateTransitionMutex], wraps the Welcome OUTSIDE
     * both locks with bounded timeout, and applies the staged commit only after Welcome wrapping
     * succeeds. Guarded by per-session single-flight ([inFlightApprovalSessions]) so concurrent
     * ingress/UI/pump triggers never double-sign or emit duplicate Welcomes. On remote-signer,
     * transient staging/persistence, open-convergence, or unconfirmed-commit failures, [approval]
     * (plus any persisted [PendingLinkWelcome] and staged context) stays retained for retry.
     */
    private suspend fun approvePendingLink(
        approval: PendingApproval,
        interactive: Boolean,
    ): Boolean {
        val event = approval.event
        val sessionId = event.link.sessionId
        val bucket = "approve:$sessionId"

        val acquiredSingleFlight = mutex.withLock {
            if (!engine.isActive) return false
            if (sessionId !in pendingApprovals) return true
            if (!inFlightApprovalSessions.add(sessionId)) {
                armFallbackRetryPumpLocked()
                false
            } else {
                true
            }
        }
        if (!acquiredSingleFlight) return false

        try {
            var expiredCancel: Triple<PairingMessage, Set<NormalizedRelayUrl>, Long>? = null
            val stagedCtx = try {
                mutex.withLock {
                    if (!engine.isActive) return false
                    if (sessionId !in pendingApprovals) return true
                    val now = clock()
                    val publication = publications[sessionId] ?: error("Confirmed link has no validated KeyPackage")
                    val existingGroupId = approval.cachedStaged?.staged?.nostrGroupId ?: groups.deviceGroupNostrId()
                    if (existingGroupId != null) {
                        val hasPendingObligation = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                            manager.retryPendingPublishObligations(onlyGroupId = existingGroupId)
                            !engine.gate.canPrepareLocalCommit(existingGroupId)
                        }
                        val convergenceOpen = !engine.inbound.convergenceStatus(existingGroupId).allowsOutboundWork
                        val inRoster = groups.roster()?.device(publication.newDeviceSlot) != null
                        if (inRoster && !convergenceOpen) {
                            removePendingPairingApprovalLocked(sessionId)
                            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForFirstCommit
                            if (deviceStores != null) {
                                flushPendingWelcomesLocked()
                            }
                            refreshSnapshotLocked()
                            return true
                        }
                        if (hasPendingObligation || convergenceOpen) {
                            // An Add publish obligation (PublishOutcome.UNKNOWN) or convergence window
                            // is still unresolved: NEVER expire, restage, or delete PendingLinkWelcome.
                            armFallbackRetryPumpLocked()
                            refreshSnapshotLocked()
                            return false
                        }
                    }
                    if (groups.roster()?.device(publication.newDeviceSlot) != null) {
                        removePendingPairingApprovalLocked(sessionId)
                        incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForFirstCommit
                        if (deviceStores != null) {
                            flushPendingWelcomesLocked()
                        }
                        refreshSnapshotLocked()
                        return true
                    }
                    if (now >= approval.expiresAt) {
                        val staleWelcomeId = approval.cachedStaged?.persistedWelcomeEventId ?: approval.persistedWelcomeEventId
                        if (staleWelcomeId != null) {
                            deviceStores?.removePendingLinkWelcome(staleWelcomeId)
                        }
                        pendingApprovals.remove(sessionId)
                        clearSessionPairingStateLocked(sessionId)
                        val cancel = existing?.cancel(sessionId) ?: PairingMessage.Cancel(sessionId, CancelReason.TIMEOUT)
                        expiredCancel = Triple(cancel, relays(), now)
                        incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.TIMED_OUT)
                        refreshSnapshotLocked()
                        return@withLock null
                    }
                    if (!interactive && isBackgroundSignerCoolingDownLocked(bucket, now)) {
                        return false
                    }
                    val cached = approval.cachedStaged
                    val relaySet = relays()
                    if (cached != null && manager.groupManager.getGroup(cached.staged.nostrGroupId)?.epoch == cached.epochBefore) {
                        cached.copy(relaySet = relaySet, wrapNow = now).also {
                            approval.cachedStaged = it
                        }
                    } else {
                        // Settled non-membership (authoritative supersession or cold restart before
                        // commit submission): remove any stale prior Welcome bound to this approval
                        // before staging a fresh Add commit.
                        val supersededWelcomeId = cached?.persistedWelcomeEventId ?: approval.persistedWelcomeEventId
                        if (supersededWelcomeId != null) {
                            deviceStores?.removePendingLinkWelcome(supersededWelcomeId)
                            approval.persistedWelcomeEventId = null
                            persistPendingPairingApprovalLocked(approval)
                        }
                        approval.cachedStaged = null
                        val newDeviceSlot = publication.newDeviceSlot
                        val prompt = incomingPrompts[sessionId]
                        val newDeviceLabel = prompt?.approvedLabel ?: approval.approvedLabel
                        val ownDeviceLabel = boundedDeviceLabel(defaultDeviceLabel()).ifBlank { "Device" }
                        val staged = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                            groups.approve(
                                link = event.link,
                                keyPackageMessage = publication.keyPackageBytes,
                                newDeviceSlot = newDeviceSlot,
                                label = newDeviceLabel,
                                now = now,
                                ownLabel = ownDeviceLabel,
                            )
                        }
                        val epochBefore = manager.groupManager.getGroup(staged.nostrGroupId)?.epoch
                        val minEpoch = if (staged.isFounding) 0L else (epochBefore ?: 0L) + 1L
                        StagedApprovalContext(
                            staged = staged,
                            newDeviceSlot = newDeviceSlot,
                            epochBefore = epochBefore,
                            minEpoch = minEpoch,
                            relaySet = relaySet,
                            wrapNow = now,
                        ).also { approval.cachedStaged = it }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
                val isPermanentValidationError = failureKind == null && (
                    t is IllegalArgumentException ||
                        t is PairingException
                    )
                mutex.withLock {
                    if (engine.isActive) {
                        if (failureKind != null) {
                            recordSignerFailureLocked(bucket, failureKind, clock())
                            logger.w("Deferring device-link approval staging after remote signer $failureKind: ${t.message}")
                        } else if (isPermanentValidationError) {
                            removePendingPairingApprovalLocked(sessionId)
                            logger.w("Approving confirmed device link rejected by validation: ${t.message}", t)
                            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.LINK_FAILED)
                        } else {
                            logger.w("Deferring device-link approval staging after transient failure: ${t.message}", t)
                            armFallbackRetryPumpLocked()
                        }
                        refreshSnapshotLocked()
                    }
                }
                return false
            }
            if (stagedCtx == null) {
                expiredCancel?.let { (cancel, publishRelays, cancelNow) ->
                    wrapAndPublishBestEffortCancel(cancel, publishRelays, cancelNow)
                }
                return false
            }

            // Wrap Welcome OUTSIDE mutex & stateTransitionMutex with bounded timeout so signer failure
            // leaves MLS & trust state strictly untouched. Reuse cached wrappedWelcome across retries
            // for the same staged epoch to avoid duplicate remote-signer prompts or duplicate rows.
            val staged = stagedCtx.staged
            val keyPackageEventId = staged.linkKeyPackageEventId
            val wrappedWelcome = stagedCtx.wrappedWelcome ?: if (staged.welcomeBytes != null && keyPackageEventId != null) {
                try {
                    DeviceGroupDelivery.withSignerTimeout(signerBackgroundTimeoutMs, "wrap device-link welcome") {
                        DeviceGroupDelivery.wrapWelcome(
                            welcomeBytes = checkNotNull(staged.welcomeBytes),
                            recipientPubKey = manager.signer.pubKey,
                            keyPackageEventId = keyPackageEventId,
                            relays = stagedCtx.relaySet.toList(),
                            nostrGroupId = staged.nostrGroupId,
                            signer = manager.signer,
                            createdAt = stagedCtx.wrapNow,
                        )
                    }.also { wrapped ->
                        stagedCtx.wrappedWelcome = wrapped
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    val failureKind = DeviceGroupDelivery.classifyRemoteSignerFailure(t)
                    val isPermanentValidationError = failureKind == null && t is IllegalArgumentException
                    mutex.withLock {
                        if (engine.isActive) {
                            if (failureKind != null) {
                                recordSignerFailureLocked(bucket, failureKind, clock())
                                logger.w(
                                    "Deferring device-link Welcome wrap for ${sessionId.take(8)}… after remote signer $failureKind; MLS state untouched: ${t.message}",
                                )
                            } else if (isPermanentValidationError) {
                                removePendingPairingApprovalLocked(sessionId)
                                logger.w("Wrapping device-link Welcome rejected by validation: ${t.message}", t)
                                incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.LINK_FAILED)
                            } else {
                                logger.w("Deferring device-link Welcome wrap for ${sessionId.take(8)}… after transient failure: ${t.message}", t)
                                armFallbackRetryPumpLocked()
                            }
                            refreshSnapshotLocked()
                        }
                    }
                    return false
                }
            } else {
                null
            }

            return try {
                mutex.withLock {
                    if (!engine.isActive) return false
                    if (sessionId !in pendingApprovals) return false
                    approval.cachedStaged?.wrappedWelcome = wrappedWelcome
                    val convergenceOpenNow = !engine.inbound.convergenceStatus(staged.nostrGroupId).allowsOutboundWork
                    if (groups.roster()?.device(stagedCtx.newDeviceSlot) != null) {
                        if (convergenceOpenNow) {
                            armFallbackRetryPumpLocked()
                            refreshSnapshotLocked()
                            return false
                        }
                        removePendingPairingApprovalLocked(sessionId)
                        incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForFirstCommit
                        if (deviceStores != null) {
                            flushPendingWelcomesLocked()
                        }
                        refreshSnapshotLocked()
                        return true
                    }
                    if (convergenceOpenNow) {
                        armFallbackRetryPumpLocked()
                        refreshSnapshotLocked()
                        return false
                    }
                    // Guard against concurrent epoch drift while waiting on the remote signer.
                    val drifted = manager.groupManager.getGroup(staged.nostrGroupId)?.epoch != stagedCtx.epochBefore
                    if (drifted) {
                        val supersededWelcomeId = stagedCtx.persistedWelcomeEventId ?: approval.persistedWelcomeEventId
                        if (supersededWelcomeId != null && !isDeviceGroupApprovalUnresolvedLocked(staged.nostrGroupId)) {
                            deviceStores?.removePendingLinkWelcome(supersededWelcomeId)
                            approval.persistedWelcomeEventId = null
                            persistPendingPairingApprovalLocked(approval)
                        }
                        approval.cachedStaged = null
                        logger.w("Device-group state changed while wrapping Welcome for ${sessionId.take(8)}…; retrying on next tick")
                        armFallbackRetryPumpLocked()
                        return false
                    }
                    clearSignerBackoffLocked(bucket)
                    if (wrappedWelcome != null && deviceStores != null && stagedCtx.persistedWelcomeEventId != wrappedWelcome.giftWrapEvent.id) {
                        val expiresAt = DisappearingMessages.expirationOf(wrappedWelcome.giftWrapEvent.tags, clock()) ?: (clock() + 1)
                        val priorWelcomeId = approval.persistedWelcomeEventId
                        try {
                            // Bind the Welcome ID on the durable approval shard BEFORE saving the
                            // PendingLinkWelcome row so cold restart before applyStaged can scrub
                            // this exact stale row if no obligation or roster entry proves submission.
                            approval.persistedWelcomeEventId = wrappedWelcome.giftWrapEvent.id
                            persistPendingPairingApprovalLocked(approval)
                            deviceStores.savePendingLinkWelcome(
                                PendingLinkWelcome(
                                    eventId = wrappedWelcome.giftWrapEvent.id,
                                    nostrGroupId = staged.nostrGroupId,
                                    minEpoch = stagedCtx.minEpoch,
                                    relays = stagedCtx.relaySet.map { it.url },
                                    expiresAt = expiresAt,
                                    eventJson = wrappedWelcome.giftWrapEvent.toJson(),
                                ),
                            )
                            stagedCtx.persistedWelcomeEventId = wrappedWelcome.giftWrapEvent.id
                            approval.cachedStaged?.persistedWelcomeEventId = wrappedWelcome.giftWrapEvent.id
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            approval.persistedWelcomeEventId = priorWelcomeId
                            logger.w(
                                "Failed persisting device-link Welcome for ${sessionId.take(8)}…; retaining approval for retry: ${t.message}",
                                t,
                            )
                            armFallbackRetryPumpLocked()
                            refreshSnapshotLocked()
                            return false
                        }
                    }
                    val applied = try {
                        engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                            applyStagedWithoutSignerLocked(staged).also {
                                if (staged.isFounding) {
                                    reconcileAuthoritativeRelinkSafelyLocked()
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        val stores = deviceStores
                        val inRoster = try {
                            groups.roster()?.device(stagedCtx.newDeviceSlot) != null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (_: Throwable) {
                            false
                        }
                        val convergenceSettled = engine.inbound.convergenceStatus(staged.nostrGroupId).allowsOutboundWork
                        if (inRoster && convergenceSettled) {
                            logger.w(
                                "Applying approved device link threw after ${stagedCtx.newDeviceSlot.take(8)}… joined roster; flushing retained Welcome: ${t.message}",
                                t,
                            )
                            removePendingPairingApprovalLocked(sessionId)
                            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForFirstCommit
                            if (stores != null) {
                                flushPendingWelcomesLocked()
                            }
                            refreshSnapshotLocked()
                            return true
                        }
                        // Retain PendingApproval, cachedStaged, and PendingLinkWelcome on ambiguous
                        // failure so any in-flight PublishOutcome.UNKNOWN obligation can still complete
                        // and flush the durable Welcome once the commit becomes canonical.
                        logger.w(
                            "Applying approved device link failed ambiguously for ${sessionId.take(8)}…; retaining staged context and Welcome for retry: ${t.message}",
                            t,
                        )
                        armFallbackRetryPumpLocked()
                        refreshSnapshotLocked()
                        return false
                    }
                    if (!staged.isFounding && applied.event == null) {
                        // PublishOutcome.UNKNOWN (no relay ack yet): retain PendingApproval,
                        // cachedStaged, and durable PendingLinkWelcome so obligation retry can install
                        // the roster entry and flush the Welcome once canonical.
                        logger.w("Device-link commit for ${sessionId.take(8)}… was not confirmed yet; retaining approval, staged context, and Welcome for retry")
                        armFallbackRetryPumpLocked()
                        refreshSnapshotLocked()
                        return false
                    }
                    val canonicalSettled = staged.isFounding || (
                        engine.inbound.convergenceStatus(staged.nostrGroupId).allowsOutboundWork &&
                            groups.roster()?.device(stagedCtx.newDeviceSlot) != null
                        )
                    if (!canonicalSettled) {
                        // Convergence is still open or Add commit is not yet canonical in the roster:
                        // retain approval and Welcome until convergence settles.
                        logger.w("Device-link commit for ${sessionId.take(8)}… awaits convergence settlement before flushing Welcome")
                        armFallbackRetryPumpLocked()
                        refreshSnapshotLocked()
                        return false
                    }
                    removePendingPairingApprovalLocked(sessionId)
                    incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForFirstCommit
                    if (deviceStores != null) {
                        flushPendingWelcomesLocked()
                    } else if (wrappedWelcome != null) {
                        if (!publisher.publish(wrappedWelcome.giftWrapEvent, stagedCtx.relaySet)) {
                            logger.w("Device-link Welcome was not acknowledged")
                        }
                    }
                    refreshSnapshotLocked()
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                mutex.withLock {
                    if (engine.isActive) {
                        logger.w("Applying approved device link failed for ${sessionId.take(8)}…; retaining approval and Welcome for retry: ${t.message}", t)
                        armFallbackRetryPumpLocked()
                        refreshSnapshotLocked()
                    }
                }
                false
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    inFlightApprovalSessions.remove(sessionId)
                }
            }
        }
    }

    private suspend fun flushPendingWelcomesLocked() {
        val stores = deviceStores ?: return
        ensurePendingPairingContinuationsLoadedLocked()
        val pending = stores.loadPendingLinkWelcomes()
        if (pending.isEmpty()) return
        val now = clock()
        var anyDeferred = false
        for (entry in pending) {
            val unresolved = isDeviceGroupApprovalUnresolvedLocked(entry.nostrGroupId)
            if (now >= entry.expiresAt) {
                if (unresolved) {
                    anyDeferred = true
                    continue
                }
                stores.removePendingLinkWelcome(entry.eventId)
                continue
            }
            if (unresolved) {
                anyDeferred = true
                continue
            }
            val boundApproval = pendingApprovals.values.firstOrNull {
                val id = it.cachedStaged?.persistedWelcomeEventId ?: it.persistedWelcomeEventId
                id.equals(entry.eventId, ignoreCase = true)
            }
            if (boundApproval != null) {
                val boundSlot = boundApproval.cachedStaged?.newDeviceSlot
                    ?: publications[boundApproval.event.link.sessionId]?.newDeviceSlot
                val inRoster = boundSlot != null && try {
                    groups.roster()?.device(boundSlot) != null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (!inRoster) {
                    anyDeferred = true
                    continue
                }
            }
            val group = manager.groupManager.getGroup(entry.nostrGroupId)
            if (group == null || group.epoch < entry.minEpoch) continue
            val targets = entry.relays.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }.toSet().ifEmpty { relays() }
            val event = Event.fromJson(entry.eventJson)
            if (publisher.publish(event, targets)) {
                stores.removePendingLinkWelcome(entry.eventId)
            } else {
                anyDeferred = true
                logger.w("Device-link Welcome ${entry.eventId.take(8)} was not acknowledged")
            }
        }
        if (anyDeferred) {
            armFallbackRetryPumpLocked()
        }
    }

    private suspend fun finishPendingUnlinkResetLocked(stores: DeviceGroupStores) {
        engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            groups.resetLocalCopy()
            stores.clearEpochLeafSlots()
            stores.sweepWorkAndHistoryAfterReset()
            stores.markLocalResetCompleteInScrubFence()
            epochLeafSlots.clear()
            epochLeafSlotsGroupId = null
            epochLeafSlotsLoaded = false
            epochLeafSlotsDirty = false
            transientIncompleteHistoryChats.clear()
            pendingEvictedGroupReloadId = null
        }
        inMemoryFrostCustodyState = FrostCustodyStoreState()
        inMemoryFrostRemoteSigningState = FrostRemoteSigningStoreState()
    }

    private suspend fun reconcileAuthoritativeRelinkLocked(): Boolean {
        val stores = deviceStores ?: return true
        val phase = stores.currentUnlinkScrubPhase() ?: return true
        if (phase == DeviceGroupStores.UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET) {
            // Local unlink reset did not finish before restart/replay: NEVER delete the fence
            // and NEVER allow an old already-linked replay to reopen the pre-unlink incarnation.
            finishPendingUnlinkResetLocked(stores)
            return false
        }
        return engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            val trust = groups.trust()
            val groupId = groups.deviceGroupNostrId()
            if (
                trust.trustsDeviceGroup &&
                !trust.unlinked &&
                groupId != null &&
                (manager.groupManager.getGroup(groupId) != null || stores.mls.load(groupId) != null)
            ) {
                stores.completeRelinkTransition()
                true
            } else {
                false
            }
        }
    }

    private suspend fun reconcileAuthoritativeRelinkSafelyLocked(): Boolean = try {
        reconcileAuthoritativeRelinkLocked()
    } catch (e: CancellationException) {
        if (engine.isActive) {
            engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
        }
        throw e
    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
        throw e
    } catch (t: Throwable) {
        logger.w("Authoritative relink transition failed; scheduling retry: ${t.message}", t)
        engine.scheduleHistoryRecoveryPump(this)
        false
    }

    private suspend fun retryRelinkCompletionIfPendingLocked(): Boolean {
        val stores = deviceStores ?: return false
        val phase = try {
            stores.currentUnlinkScrubPhase()
        } catch (e: CancellationException) {
            if (engine.isActive) {
                engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
            }
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Checking unlink scrub phase failed: ${t.message}", t)
            return true
        } ?: return false
        if (phase == DeviceGroupStores.UnlinkScrubPhase.SCRUB_PENDING_LOCAL_RESET) {
            return try {
                finishPendingUnlinkResetLocked(stores)
                false
            } catch (e: CancellationException) {
                if (engine.isActive) {
                    engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
                }
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Finishing pending local unlink reset failed: ${t.message}", t)
                true
            }
        }
        val hasAuthoritativeGroup = try {
            val trust = groups.trust()
            val groupId = groups.deviceGroupNostrId()
            trust.trustsDeviceGroup &&
                !trust.unlinked &&
                groupId != null &&
                (manager.groupManager.getGroup(groupId) != null || stores.mls.load(groupId) != null)
        } catch (e: CancellationException) {
            if (engine.isActive) {
                engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
            }
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Checking authoritative relink state failed: ${t.message}", t)
            return true
        }
        if (!hasAuthoritativeGroup) return false
        return try {
            !reconcileAuthoritativeRelinkLocked()
        } catch (e: CancellationException) {
            if (engine.isActive) {
                engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
            }
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Retrying authoritative relink completion failed: ${t.message}", t)
            true
        }
    }

    private suspend fun ensureDeviceGroupLoadedLocked(): Boolean {
        val stores = deviceStores ?: return true
        var activePendingTarget = pendingEvictedGroupReloadId
        return try {
            if (activePendingTarget == null) {
                val trust = groups.trust()
                if (!trust.trustsDeviceGroup || trust.unlinked) return true
                if (stores.isWorkScrubbedUntilRelink()) return true
                val currentTrustedId = trust.trustedNostrGroupId ?: return true
                if (manager.groupManager.getGroup(currentTrustedId) != null) return true
                val hasDurable = stores.mls.load(currentTrustedId) != null
                if (!hasDurable) return true
                activePendingTarget = currentTrustedId.lowercase()
                pendingEvictedGroupReloadId = activePendingTarget
            }
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                when (engine.restoreTrustedDeviceGroupLocked(activePendingTarget)) {
                    MarmotEngine.DeviceGroupReloadResult.READY -> {
                        pendingEvictedGroupReloadId = null
                        true
                    }
                    MarmotEngine.DeviceGroupReloadResult.STALE_TARGET -> {
                        // Obsolete pending ID or trust replaced: clear old pending target, then check
                        // whether the newly trusted generation itself needs loading.
                        pendingEvictedGroupReloadId = null
                        val freshTrust = groups.trust()
                        val freshId = freshTrust.trustedNostrGroupId
                        val needsFreshReload = freshTrust.trustsDeviceGroup &&
                            !freshTrust.unlinked &&
                            !stores.isWorkScrubbedUntilRelink() &&
                            freshId != null &&
                            manager.groupManager.getGroup(freshId) == null &&
                            stores.mls.load(freshId) != null
                        if (!needsFreshReload) {
                            true
                        } else {
                            val normalizedFreshId = freshId.lowercase()
                            pendingEvictedGroupReloadId = normalizedFreshId
                            when (engine.restoreTrustedDeviceGroupLocked(normalizedFreshId)) {
                                MarmotEngine.DeviceGroupReloadResult.READY,
                                MarmotEngine.DeviceGroupReloadResult.STALE_TARGET,
                                -> {
                                    pendingEvictedGroupReloadId = null
                                    true
                                }
                                MarmotEngine.DeviceGroupReloadResult.RETRY_FAILED -> false
                            }
                        }
                    }
                    MarmotEngine.DeviceGroupReloadResult.RETRY_FAILED -> false
                }
            }
        } catch (e: CancellationException) {
            if (engine.isActive) {
                engine.scheduleHistoryRecoveryPump(this, callerJob = currentCoroutineContext()[Job])
            }
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w(
                "Reloading evicted device group ${(activePendingTarget ?: "trusted").take(8)}… failed; will retry: ${t.message}",
                t,
            )
            false
        }
    }

    private suspend fun completePendingFirstCommitLocked() {
        engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            if (!groups.firstCommitDue()) return@withStateTransition
            val groupId = groups.deviceGroupNostrId() ?: return@withStateTransition
            if (!engine.gate.canPrepareLocalCommit(groupId)) return@withStateTransition
            applyStagedWithoutSignerLocked(groups.stageFirstCommit())
        }
    }

    private sealed interface OwedPrepareResult {
        data object Drop : OwedPrepareResult
        data object Defer : OwedPrepareResult
        data object CapacityDeferred : OwedPrepareResult
        data class Prepared(
            val deviceGroupId: HexKey,
            val rumors: List<Event>,
            val truncated: Boolean,
        ) : OwedPrepareResult
    }

    private sealed interface OwedCommitOutcome {
        data object Committed : OwedCommitOutcome
        data object Defer : OwedCommitOutcome
        data object CapacityDeferred : OwedCommitOutcome
        data object Scrubbed : OwedCommitOutcome
    }

    private suspend fun evictInMemoryDeviceGroupLocked(deviceGroupId: HexKey) {
        pendingEvictedGroupReloadId = deviceGroupId.lowercase()
        withContext(RoutedMlsGroupStateStore.InMemoryEvictionContext(deviceGroupId)) {
            runCatching { manager.groupManager.removeGroupState(deviceGroupId) }
        }
    }

    private suspend fun finishCommittedHistoryAdoptionLocked(
        deviceGroupId: HexKey,
        stagedRatchet: OwnSenderRatchet,
        committedMessageIds: List<String>,
        owedChat: String,
        truncated: Boolean,
    ) {
        val applied = manager.groupManager.getGroup(deviceGroupId)
            ?.restoreOwnSenderRatchet(stagedRatchet) == true
        if (!applied) {
            evictInMemoryDeviceGroupLocked(deviceGroupId)
            error("Failed to apply committed staged sender ratchet for ${deviceGroupId.take(8)}…")
        }
        committedMessageIds.forEach { msgId ->
            runCatching { manager.inboundProcessor.markMessageProcessed(msgId) }
        }
        val normalizedChat = owedChat.lowercase()
        if (truncated) {
            transientIncompleteHistoryChats += normalizedChat
        } else {
            transientIncompleteHistoryChats -= normalizedChat
        }
    }

    private suspend fun reconcileFailedOwedCommitLocked(
        stores: DeviceGroupStores,
        deviceGroupId: HexKey,
        owed: DeviceGroupWork.OwedHistory,
        stagedRatchet: OwnSenderRatchet,
        stagedRatchetBytes: ByteArray,
        baselineRatchetBytes: ByteArray?,
        firstDeliveryEventId: String,
        committedMessageIds: List<String>,
        preparedTruncated: Boolean,
    ): OwedCommitOutcome {
        val durable = stores.inspectOwedCommitDurableOutcome(deviceGroupId, firstDeliveryEventId)
        if (durable.readable && durable.ratchetBytes != null && durable.ratchetBytes.contentEquals(stagedRatchetBytes)) {
            stores.recordOwedConsumedInProcess(owed)
            finishCommittedHistoryAdoptionLocked(
                deviceGroupId = deviceGroupId,
                stagedRatchet = stagedRatchet,
                committedMessageIds = committedMessageIds,
                owedChat = owed.chat,
                truncated = preparedTruncated,
            )
            return OwedCommitOutcome.Committed
        }
        val ratchetMatchesBaseline = if (baselineRatchetBytes == null) {
            durable.ratchetBytes == null
        } else {
            durable.ratchetBytes != null && durable.ratchetBytes.contentEquals(baselineRatchetBytes)
        }
        if (!durable.readable || durable.hasPendingDelivery || !ratchetMatchesBaseline) {
            evictInMemoryDeviceGroupLocked(deviceGroupId)
        }
        return OwedCommitOutcome.Defer
    }

    private suspend fun ownLeafTaggedLocked(): Boolean {
        val nostrId = groups.deviceGroupNostrId() ?: return false
        val group = manager.groupManager.getGroup(nostrId) ?: return false
        val view = group.view()
        val leaf = view.leafNode(view.myLeafIndex) ?: return false
        val roster = groups.roster() ?: return false
        return DeviceTagV1.read(leaf, roster, group.cipherSuite) == DeviceTagV1.Claim.Device(groups.trust().ownSlot)
    }

    private suspend fun prepareOwedRumorsLocked(
        owed: DeviceGroupWork.OwedHistory,
        roster: DeviceRosterV1,
        now: Long,
        relayUrls: List<String>,
        remainingSlots: Int,
        remainingBytes: Long,
    ): OwedPrepareResult {
        val deviceGroupId = groups.deviceGroupNostrId() ?: return OwedPrepareResult.Defer
        val deviceGroup = manager.groupManager.getGroup(deviceGroupId) ?: return OwedPrepareResult.Defer
        val suite = deviceGroup.cipherSuite
        val ownSlot = groups.trust().ownSlot
        val entry = roster.device(owed.slot)
        val historyKey = entry?.historyKey?.takeIf { HistoryKeys.fits(it, suite) }?.hexToByteArray()
        val group = manager.groupManager.getGroup(owed.chat)
        val chat = group?.groupId?.toHexKey()
        if (
            entry == null ||
            !entry.bringHistory ||
            historyKey == null ||
            chat == null ||
            !isValidHistoryChatId(chat)
        ) {
            return OwedPrepareResult.Drop
        }
        return try {
            beforeLoadHistoryForExportHookForTest?.invoke(owed.chat)
            val epochs = strictHistoryStore?.loadEpochs(owed.chat) ?: manager.storedEpochs(owed.chat)
            val expiries = strictHistoryStore?.loadExpiries(owed.chat) ?: manager.messageExpiries(owed.chat)
            val storedMessages = strictHistoryStore?.loadMessages(owed.chat) ?: manager.loadStoredMessages(owed.chat)
            val events = storedMessages
                .mapNotNull { json ->
                    val event = Event.fromJsonOrNull(json) ?: return@mapNotNull null
                    val epoch = epochs[event.id] ?: return@mapNotNull null
                    if (MarmotDeviceGroupKinds.isDeviceGroupKind(event.kind) ||
                        DeviceGroupSignedStateBridge.isSignedStateKind(event.kind) ||
                        event.kind == DeviceCeremonyLeadership.CUSTODY_SYNC_KIND
                    ) {
                        return@mapNotNull null
                    }
                    val expiry = expiries[event.id]
                    if (expiry != null && expiry <= now) return@mapNotNull null
                    val attKeys = attachmentKeysOfLocked(owed.chat, event)
                    HistoryEvent(
                        event = event,
                        epoch = epoch,
                        retention = expiry?.let { (it - event.createdAt).coerceAtLeast(1L) } ?: 0L,
                        grant = null,
                        keys = attKeys,
                    )
                }
                .distinctBy { it.event.id }
                .sortedBy { it.position }

            val allInputIds = events.mapTo(HashSet()) { it.event.id.lowercase() }
            val inline = if (events.isEmpty()) {
                emptyList()
            } else {
                HistoryBundles.split(chat, events, HistoryBundles.inlineMaxPlaintext(suite))
            }
            val selectedInline = inline.takeLast(MarmotDeviceGroupManager.MAX_HISTORY_BUNDLES)
            val inlineContents = ArrayList<String>(selectedInline.size)
            val inlinePlaintexts = ArrayList<String>(selectedInline.size)
            for (plaintext in selectedInline) {
                val (key, ciphertext) = HistoryBundles.encrypt(plaintext.encodeToByteArray())
                val sealed = HistoryDelivery.seal(
                    historyKey,
                    ownSlot,
                    owed.slot,
                    chat,
                    key,
                    HistoryDelivery.hash(ciphertext),
                    suite,
                )
                val content = HistoryDelivery(ownSlot, owed.slot, chat, sealed, ciphertext, null).content()
                if (content.encodeToByteArray().size > HistoryDelivery.MAX_CONTENT_BYTES) continue
                inlineContents += content
                inlinePlaintexts += plaintext
            }
            val inlineHasOmissions = inline.size > MarmotDeviceGroupManager.MAX_HISTORY_BUNDLES ||
                inlinePlaintexts.size < selectedInline.size ||
                includedEventIdsOf(inlinePlaintexts, chat, now).size < allInputIds.size

            val uploader = groups.historyBlobUploader
            val bundleContents = ArrayList<String>()
            val truncated: Boolean
            if (!inlineHasOmissions || uploader == null) {
                truncated = inlineHasOmissions
                bundleContents += inlineContents
            } else {
                val blossomBundles = HistoryBundles.split(chat, events, MarmotDeviceGroupManager.BLOSSOM_BUNDLE_MAX_PLAINTEXT)
                val selectedBlossom = blossomBundles.takeLast(MarmotDeviceGroupManager.MAX_HISTORY_BUNDLES)
                if (selectedBlossom.size > remainingSlots) {
                    return OwedPrepareResult.CapacityDeferred
                }
                val blossomPlaintexts = ArrayList<String>(selectedBlossom.size)
                for (plaintext in selectedBlossom) {
                    val (key, ciphertext) = HistoryBundles.encrypt(plaintext.encodeToByteArray())
                    val hash = HistoryDelivery.hash(ciphertext)
                    val servers = try {
                        uploader(ciphertext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Blossom history upload failed for ${owed.chat.take(8)}…: ${t.message}", t)
                        null
                    }?.filter { HistoryDelivery.isServerUrl(it) }
                        ?.distinct()
                        ?.take(HistoryDelivery.MAX_SERVERS)
                    if (servers.isNullOrEmpty()) return OwedPrepareResult.Defer
                    val sealed = HistoryDelivery.seal(historyKey, ownSlot, owed.slot, chat, key, hash, suite)
                    bundleContents += HistoryDelivery(ownSlot, owed.slot, chat, sealed, null, servers).content()
                    blossomPlaintexts += plaintext
                }
                truncated = blossomBundles.size > MarmotDeviceGroupManager.MAX_HISTORY_BUNDLES ||
                    includedEventIdsOf(blossomPlaintexts, chat, now).size < allInputIds.size
            }
            if (events.isNotEmpty() && bundleContents.isEmpty()) {
                logger.w("No exportable deliveries produced for non-empty history of ${owed.chat.take(8)}…; marking incomplete and deferring")
                deviceStores?.markHistoryIncomplete(owed.chat, true)
                transientIncompleteHistoryChats += owed.chat.lowercase()
                return OwedPrepareResult.Defer
            }
            if (bundleContents.size > remainingSlots) {
                return OwedPrepareResult.CapacityDeferred
            }
            val rumors = bundleContents.map { content -> buildHistoryDeliveryRumor(content, now) }
            val estimatedBytes = rumors.sumOf { rumor ->
                estimatePendingHistoryDeliveryBytes(
                    appPayloadBytes = MarmotAppEvent.fromEvent(rumor).encodeToPayload().size,
                    relayUrls = relayUrls,
                )
            }
            if (estimatedBytes > remainingBytes) {
                return OwedPrepareResult.CapacityDeferred
            }
            OwedPrepareResult.Prepared(
                deviceGroupId = deviceGroupId,
                rumors = rumors,
                truncated = truncated,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Preparing owed history for ${owed.chat.take(8)}… failed; leaving owed intact: ${t.message}", t)
            OwedPrepareResult.Defer
        }
    }

    private fun includedEventIdsOf(
        plaintexts: List<String>,
        chatMlsGroupId: HexKey,
        now: Long,
    ): Set<String> {
        val ids = HashSet<String>()
        for (plaintext in plaintexts) {
            val parsed = HistoryBundles.parse(plaintext, chatMlsGroupId, now) ?: continue
            parsed.events.forEach { item -> ids += item.event.id.lowercase() }
        }
        return ids
    }

    private fun buildHistoryDeliveryRumor(content: String, now: Long): Event {
        val pubKey = manager.signer.pubKey.lowercase()
        val id = EventHasher.hashId(pubKey, now, HistoryDelivery.KIND, emptyArray(), content)
        return Event(
            id = id,
            pubKey = pubKey,
            createdAt = now,
            kind = HistoryDelivery.KIND,
            tags = emptyArray(),
            content = content,
            sig = "",
        )
    }

    private fun estimatePendingHistoryDeliveryBytes(
        appPayloadBytes: Int,
        relayUrls: List<String>,
    ): Long {
        val mlsBound = appPayloadBytes.toLong() + 2048L
        val nip44PaddedBound = mlsBound + maxOf(32L, mlsBound / 4L)
        val base64Bound = ((nip44PaddedBound + 99L + 2L) / 3L) * 4L
        val outerEventJsonBound = base64Bound + 512L
        val relayBytes = relayUrls.sumOf { 2L + it.encodeToByteArray().size.toLong() }
        return 150L + relayBytes + outerEventJsonBound
    }

    private suspend fun attachmentKeysOfLocked(
        nostrGroupId: HexKey,
        event: Event,
    ): List<HistoryAttachmentKey> {
        val references = HistoryBundles.mediaReferences(event)
        if (references.isEmpty()) return emptyList()
        val secret = manager.mediaSecretForMessage(nostrGroupId, event.id)
        return references.mapNotNull { reference ->
            val hash = reference.ciphertextSha256.toHexKey()
            val key = secret?.let { EncryptedMediaV2.fileKeyOf(it, reference) }
                ?: groups.importedFileKey(nostrGroupId, hash)
                ?: deviceStores?.loadOverflowAttachmentKey(nostrGroupId, hash)
                ?: return@mapNotNull null
            HistoryAttachmentKey(hash, key.toHexKey())
        }
    }

    private class StagedMlsGroupStateStore(
        nostrGroupId: String,
        initialStateBytes: ByteArray,
        initialSenderRatchet: ByteArray?,
    ) : MlsGroupStateStore {
        private val groupId = nostrGroupId.lowercase()
        private var stateBytes: ByteArray? = initialStateBytes.copyOf()
        private var senderRatchetBytes: ByteArray? = initialSenderRatchet?.copyOf()
        private var retainedEpochs: List<ByteArray> = emptyList()

        override suspend fun save(nostrGroupId: String, state: ByteArray) {
            if (nostrGroupId.equals(groupId, ignoreCase = true)) {
                stateBytes = state.copyOf()
            }
        }

        override suspend fun load(nostrGroupId: String): ByteArray? =
            if (nostrGroupId.equals(groupId, ignoreCase = true)) stateBytes?.copyOf() else null

        override suspend fun delete(nostrGroupId: String) {
            if (nostrGroupId.equals(groupId, ignoreCase = true)) {
                stateBytes = null
                senderRatchetBytes = null
                retainedEpochs = emptyList()
            }
        }

        override suspend fun listGroups(): List<String> =
            if (stateBytes != null) listOf(groupId) else emptyList()

        override suspend fun saveRetainedEpochs(nostrGroupId: String, retainedSecrets: List<ByteArray>) {
            if (nostrGroupId.equals(groupId, ignoreCase = true)) {
                retainedEpochs = retainedSecrets.map { it.copyOf() }
            }
        }

        override suspend fun loadRetainedEpochs(nostrGroupId: String): List<ByteArray> =
            if (nostrGroupId.equals(groupId, ignoreCase = true)) retainedEpochs.map { it.copyOf() } else emptyList()

        override suspend fun saveSenderRatchet(nostrGroupId: String, state: ByteArray): Boolean {
            if (!nostrGroupId.equals(groupId, ignoreCase = true)) return false
            senderRatchetBytes = state.copyOf()
            return true
        }

        override suspend fun loadSenderRatchet(nostrGroupId: String): ByteArray? =
            if (nostrGroupId.equals(groupId, ignoreCase = true)) senderRatchetBytes?.copyOf() else null
    }

    private fun isValidHistoryChatId(chat: String): Boolean =
        chat.length in 2..512 &&
            chat.length % 2 == 0 &&
            chat.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /**
     * Builds and atomically commits owed history one owed entry at a time against actual
     * remaining outbound queue capacity so >256-bundle multi-room backlogs drain in bounded
     * chunks without ever stalling, evicting, or losing owed entries on build errors/cancellation.
     *
     * Returns `true` if a transient failure occurred (signaling the recovery pump to retry).
     */
    private suspend fun deliverOwedHistoryLocked(now: Long): Boolean {
        val stores = deviceStores
        if (stores == null) {
            val targets = relays()
            val built = try {
                groups.historyDeliveries(now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Building owed history deliveries failed: ${t.message}", t)
                return true
            }
            for (outbound in built) {
                if (!publisher.publish(outbound.signedEvent, targets)) {
                    logger.w("History delivery ${outbound.signedEvent.id.take(8)}… was not acknowledged")
                }
            }
            return false
        }

        if (stores.isWorkScrubbedUntilRelink()) return false
        try {
            stores.flushPendingWorkSaveIfNeeded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Flushing prior failed device-group work save failed: ${t.message}", t)
            return true
        }

        val owedList = try {
            stores.work.load()?.owed.orEmpty().filterNot { stores.isOwedConsumedInProcess(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Loading owed history failed: ${t.message}", t)
            return true
        }
        if (owedList.isEmpty()) return false

        if (!ensureDeviceGroupLoadedLocked()) return true
        val roster = groups.roster() ?: return (pendingEvictedGroupReloadId != null)
        if (!ownLeafTaggedLocked()) return (pendingEvictedGroupReloadId != null)

        val targets = relays()
        val relayUrls = targets.map { it.url }
        val expiresAt = now + HistoryDelivery.LIFETIME_SECS
        var hadTransientError = false

        for (owed in owedList) {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            if (now >= owed.owedAt + HistoryDelivery.LIFETIME_SECS) {
                try {
                    stores.commitOwedHistoryDeliveriesAtomically(owed, emptyList())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Removing expired owed history failed: ${t.message}", t)
                    hadTransientError = true
                    break
                }
                continue
            }

            val capacity = try {
                stores.pendingHistoryCapacity()
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Checking pending history capacity failed: ${t.message}", t)
                return true
            }
            val remainingSlots = DeviceGroupStores.MAX_PENDING_HISTORY_DELIVERIES - capacity.count
            val remainingBytes = DeviceGroupStores.MAX_PENDING_HISTORY_TOTAL_BYTES - capacity.totalBytes
            if (remainingSlots <= 0 || remainingBytes <= 0L) {
                logger.w("Pending history delivery queue is at capacity; deferring remaining owed history")
                break
            }

            when (
                val prepared = prepareOwedRumorsLocked(
                    owed = owed,
                    roster = roster,
                    now = now,
                    relayUrls = relayUrls,
                    remainingSlots = remainingSlots,
                    remainingBytes = remainingBytes,
                )
            ) {
                OwedPrepareResult.Drop -> {
                    if (stores.isWorkScrubbedUntilRelink()) return false
                    try {
                        stores.commitOwedHistoryDeliveriesAtomically(owed, emptyList())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        if (stores.isWorkScrubbedUntilRelink()) return false
                        logger.w("Dropping ineligible owed history failed: ${t.message}", t)
                        hadTransientError = true
                        break
                    }
                }
                OwedPrepareResult.Defer -> {
                    hadTransientError = true
                }
                OwedPrepareResult.CapacityDeferred -> {
                    logger.w("Remaining pending history queue capacity (slots=$remainingSlots, bytes=$remainingBytes) cannot fit ${owed.chat.take(8)}…; deferring without advancing MLS ratchet")
                    break
                }
                is OwedPrepareResult.Prepared -> {
                    if (prepared.rumors.isEmpty()) {
                        if (stores.isWorkScrubbedUntilRelink()) return false
                        try {
                            stores.commitOwedHistoryDeliveriesAtomically(
                                owed = owed,
                                deliveries = emptyList(),
                                truncated = prepared.truncated,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                            throw e
                        } catch (t: Throwable) {
                            if (stores.isWorkScrubbedUntilRelink()) return false
                            logger.w("Atomic commit of empty owed history for ${owed.chat.take(8)}… failed: ${t.message}", t)
                            hadTransientError = true
                            break
                        }
                        kotlinx.coroutines.withContext(NonCancellable) {
                            val normalizedChat = owed.chat.lowercase()
                            if (prepared.truncated) {
                                transientIncompleteHistoryChats += normalizedChat
                            } else {
                                transientIncompleteHistoryChats -= normalizedChat
                            }
                        }
                        continue
                    }
                    val deviceGroupId = prepared.deviceGroupId
                    val commitOutcome = try {
                        engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                            if (stores.isWorkScrubbedUntilRelink()) {
                                return@withStateTransition OwedCommitOutcome.Scrubbed
                            }
                            if (
                                manager.publishGate.outboundGate(deviceGroupId)?.blocksOutbound == true ||
                                manager.publishGate.pendingFor(deviceGroupId).isNotEmpty() ||
                                !manager.inboundProcessor.convergenceStatus(deviceGroupId).allowsOutboundWork
                            ) {
                                return@withStateTransition OwedCommitOutcome.Defer
                            }
                            val lifecycle = manager.lifecycle(deviceGroupId)
                            if (lifecycle == GroupLifecycleState.DISBANDED || lifecycle == GroupLifecycleState.UNRECOVERABLE) {
                                return@withStateTransition OwedCommitOutcome.Defer
                            }
                            val liveGroup = manager.groupManager.getGroup(deviceGroupId)
                                ?: return@withStateTransition OwedCommitOutcome.Defer
                            if (liveGroup.reInitPending != null) {
                                return@withStateTransition OwedCommitOutcome.Defer
                            }
                            val liveState = manager.groupManager.snapshot(deviceGroupId)
                                ?: return@withStateTransition OwedCommitOutcome.Defer
                            val baselineStateBytes = stores.mls.load(deviceGroupId)
                                ?: return@withStateTransition OwedCommitOutcome.Defer
                            val baselineState = runCatching { MlsGroupState.decodeTls(baselineStateBytes) }.getOrNull()
                                ?: return@withStateTransition OwedCommitOutcome.Defer
                            if (
                                baselineState.groupContext.epoch != liveGroup.epoch ||
                                !baselineState.groupContext.groupId.contentEquals(liveState.groupContext.groupId) ||
                                !baselineState.groupContext.treeHash.contentEquals(liveState.groupContext.treeHash) ||
                                !baselineState.groupContext.confirmedTranscriptHash.contentEquals(liveState.groupContext.confirmedTranscriptHash)
                            ) {
                                return@withStateTransition OwedCommitOutcome.Defer
                            }
                            val initialRatchet = liveGroup.exportOwnSenderRatchet()
                            val baselineRatchetBytes = stores.mls.loadSenderRatchet(deviceGroupId)
                            val initialRatchetBytes = initialRatchet?.encodeTls()
                            val ratchetParityOk = if (baselineRatchetBytes == null) {
                                initialRatchetBytes == null
                            } else {
                                initialRatchetBytes != null && baselineRatchetBytes.contentEquals(initialRatchetBytes)
                            }
                            if (!ratchetParityOk) {
                                return@withStateTransition OwedCommitOutcome.Defer
                            }
                            val expectedEpoch = liveGroup.epoch
                            val expectedAppGen = initialRatchet?.applicationGeneration ?: 0
                            val expectedHandshakeGen = initialRatchet?.handshakeGeneration ?: 0

                            val stagingStore = StagedMlsGroupStateStore(
                                nostrGroupId = deviceGroupId,
                                initialStateBytes = liveState.encodeTls(),
                                initialSenderRatchet = initialRatchetBytes,
                            )
                            val stagedGroupManager = MlsGroupManager(stagingStore)
                            stagedGroupManager.restoreAll()
                            val stagedOutbound = MarmotOutboundProcessor(stagedGroupManager)
                            val committedMessageIds = ArrayList<String>(prepared.rumors.size)
                            val deliveries = prepared.rumors.mapIndexed { idx, rumor ->
                                beforeBuildHistoryDeliveryHookForTest?.invoke(idx, rumor)
                                val outbound = stagedOutbound.buildGroupEvent(deviceGroupId, rumor)
                                committedMessageIds += outbound.marmotMessageId
                                PendingHistoryDelivery(
                                    eventId = outbound.signedEvent.id,
                                    chatNostrGroupId = owed.chat,
                                    relays = relayUrls,
                                    expiresAt = expiresAt,
                                    eventJson = outbound.signedEvent.toJson(),
                                )
                            }
                            val encodedBytes = stores.estimatePendingHistoryDeliveriesBytes(deliveries)
                            if (deliveries.size > remainingSlots || encodedBytes > remainingBytes) {
                                return@withStateTransition OwedCommitOutcome.CapacityDeferred
                            }
                            val stagedRatchet = checkNotNull(stagedGroupManager.getGroup(deviceGroupId)?.exportOwnSenderRatchet()) {
                                "Missing staged own sender ratchet for ${deviceGroupId.take(8)}…"
                            }
                            val stagedRatchetBytes = stagedRatchet.encodeTls()
                            val currentLiveGroup = manager.groupManager.getGroup(deviceGroupId)
                                ?: return@withStateTransition OwedCommitOutcome.Defer
                            val currentRatchet = currentLiveGroup.exportOwnSenderRatchet()
                            if (
                                currentLiveGroup.epoch != expectedEpoch ||
                                (currentRatchet?.applicationGeneration ?: 0) != expectedAppGen ||
                                (currentRatchet?.handshakeGeneration ?: 0) != expectedHandshakeGen
                            ) {
                                return@withStateTransition OwedCommitOutcome.Defer
                            }
                            val firstDeliveryEventId = deliveries.first().eventId.lowercase()
                            var sqlCommitReturned = false
                            try {
                                stores.commitOwedHistoryDeliveriesAtomically(
                                    owed = owed,
                                    deliveries = deliveries,
                                    truncated = prepared.truncated,
                                    deviceGroupId = deviceGroupId,
                                    senderRatchetBytes = stagedRatchetBytes,
                                    expectedStateBytes = baselineStateBytes,
                                    expectedSenderRatchetBytes = baselineRatchetBytes,
                                    requireBaselineRatchet = true,
                                    expectedRatchetEpoch = expectedEpoch,
                                    expectedApplicationGeneration = expectedAppGen,
                                    expectedHandshakeGeneration = expectedHandshakeGen,
                                )
                                sqlCommitReturned = true
                                kotlinx.coroutines.withContext(NonCancellable) {
                                    finishCommittedHistoryAdoptionLocked(
                                        deviceGroupId = deviceGroupId,
                                        stagedRatchet = stagedRatchet,
                                        committedMessageIds = committedMessageIds,
                                        owedChat = owed.chat,
                                        truncated = prepared.truncated,
                                    )
                                }
                                OwedCommitOutcome.Committed
                            } catch (t: Throwable) {
                                if (!sqlCommitReturned) {
                                    val reconciledOutcome = kotlinx.coroutines.withContext(NonCancellable) {
                                        reconcileFailedOwedCommitLocked(
                                            stores = stores,
                                            deviceGroupId = deviceGroupId,
                                            owed = owed,
                                            stagedRatchet = stagedRatchet,
                                            stagedRatchetBytes = stagedRatchetBytes,
                                            baselineRatchetBytes = baselineRatchetBytes,
                                            firstDeliveryEventId = firstDeliveryEventId,
                                            committedMessageIds = committedMessageIds,
                                            preparedTruncated = prepared.truncated,
                                        )
                                    }
                                    if (reconciledOutcome == OwedCommitOutcome.Committed) {
                                        if (t is CancellationException || t is mobi.giza.compose.security.DatabaseStateRollbackException) {
                                            throw t
                                        }
                                        logger.w(
                                            "Owed history SQLite commit succeeded before post-commit failure for ${owed.chat.take(8)}…; completed live ratchet adoption: ${t.message}",
                                            t,
                                        )
                                        return@withStateTransition OwedCommitOutcome.Committed
                                    }
                                }
                                throw t
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (e: PendingHistoryCapacityException) {
                        logger.w("Pending history queue capacity reached during commit; deferring remaining owed: ${e.message}")
                        break
                    } catch (t: Throwable) {
                        if (stores.isWorkScrubbedUntilRelink()) return false
                        if (pendingEvictedGroupReloadId != null) {
                            ensureDeviceGroupLoadedLocked()
                        }
                        logger.w("Staged build/atomic commit of owed history for ${owed.chat.take(8)}… failed: ${t.message}", t)
                        hadTransientError = true
                        break
                    }
                    when (commitOutcome) {
                        OwedCommitOutcome.Committed -> Unit
                        OwedCommitOutcome.Scrubbed -> return false
                        OwedCommitOutcome.Defer -> {
                            hadTransientError = true
                            break
                        }
                        OwedCommitOutcome.CapacityDeferred -> {
                            logger.w("Remaining pending history queue capacity (slots=$remainingSlots, bytes=$remainingBytes) cannot fit deliveries for ${owed.chat.take(8)}…; deferring")
                            break
                        }
                    }
                }
            }
        }
        return hadTransientError
    }

    private suspend fun flushPendingHistoryDeliveriesLocked(now: Long): Boolean {
        val stores = deviceStores ?: return false
        val pending = try {
            stores.loadPendingHistoryDeliveries()
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Loading pending history deliveries failed: ${t.message}", t)
            return true
        }
        if (pending.isEmpty()) return false
        var hadTransientError = false
        for (entry in pending) {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            if (now >= entry.expiresAt) {
                try {
                    stores.removePendingHistoryDelivery(entry.eventId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Removing expired pending history delivery failed: ${t.message}", t)
                    hadTransientError = true
                }
                continue
            }
            val targets = entry.relays.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }.toSet().ifEmpty { relays() }
            val event = runCatching { Event.fromJson(entry.eventJson) }.getOrNull()
            if (event == null) {
                stores.removePendingHistoryDelivery(entry.eventId)
                continue
            }
            val ack = try {
                publisher.publish(event, targets)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Publishing pending history delivery ${entry.eventId.take(8)}… failed: ${t.message}", t)
                hadTransientError = true
                false
            }
            if (ack) {
                try {
                    stores.removePendingHistoryDelivery(entry.eventId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Removing acknowledged pending history delivery failed: ${t.message}", t)
                    hadTransientError = true
                }
            } else {
                logger.w("Pending history delivery ${entry.eventId.take(8)}… was not acknowledged")
            }
        }
        return hadTransientError
    }

    private suspend fun importPendingHistoryLocked(now: Long): Boolean {
        val stores = deviceStores
        if (stores?.isWorkScrubbedUntilRelink() == true) return false
        // Defer all kept & overflow imports whenever the roster is missing so transient
        // missing-roster states never prune recoverable history deliveries.
        val roster = groups.roster() ?: return false
        return try {
            groups.importKeptHistory(now, fetch = groups.historyBlobFetcher != null)
            groups.drainImportedHistory()
            importKeptOverflowDeliveriesLocked(now, roster)
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Importing kept history deliveries failed: ${t.message}", t)
            true
        }
    }

    private suspend fun importKeptOverflowDeliveriesLocked(
        now: Long,
        roster: DeviceRosterV1,
    ): Boolean {
        val stores = deviceStores ?: return false
        val overflow = stores.loadKeptHistoryOverflow()
        if (overflow.isEmpty()) return false
        val fetcher = groups.historyBlobFetcher
        var hadTransientError = false
        for (entry in overflow) {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val hashHex = entry.hash.toHexKey()
            val delivery = HistoryDelivery.parse(entry.content)
            if (delivery == null || now >= entry.readAt + HistoryDelivery.LIFETIME_SECS || roster.device(delivery.from) == null) {
                stores.removeKeptHistoryOverflow(hashHex)
                continue
            }
            val nostrId = manager.groupManager.activeGroupIds().firstOrNull { id ->
                manager.groupManager.getGroup(id)?.groupId?.toHexKey().equals(delivery.chat, ignoreCase = true)
            } ?: continue
            val ciphertext = delivery.bundle ?: if (fetcher != null) {
                var fetched: ByteArray? = null
                for (server in delivery.blossom.orEmpty()) {
                    val bytes = try {
                        fetcher(HistoryDelivery.blobUrl(server, entry.hash), MAX_OVERFLOW_BUNDLE_CIPHERTEXT)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                        throw e
                    } catch (t: Throwable) {
                        logger.w("Fetching overflow history blob from $server failed: ${t.message}", t)
                        null
                    }
                    if (bytes != null && bytes.size <= MAX_OVERFLOW_BUNDLE_CIPHERTEXT && HistoryDelivery.hash(bytes).contentEquals(entry.hash)) {
                        fetched = bytes
                        break
                    }
                }
                fetched
            } else {
                null
            } ?: continue
            if (!HistoryDelivery.hash(ciphertext).contentEquals(entry.hash)) {
                if (delivery.bundle != null) {
                    stores.removeKeptHistoryOverflow(hashHex)
                }
                continue
            }
            val plaintext = HistoryBundles.decrypt(ciphertext, entry.key)
            val bundle = plaintext?.let { HistoryBundles.parse(it.decodeToString(), delivery.chat, now) }
            if (bundle == null) {
                stores.removeKeptHistoryOverflow(hashHex)
                continue
            }
            val groupRetentionSecs = manager.groupManager.getGroup(nostrId)?.retentionSeconds()?.takeIf { it > 0L }
            try {
                check(engine.isActive) { "The profile's Marmot engine has been retired" }
                engine.beforeHistoryImportHookForTest?.invoke(nostrId, bundle.events.map { it.event })
                val newAttachmentKeys = bundle.events.flatMap { item ->
                    item.keys.map { k -> DeviceGroupWork.AttachmentKey(nostrId, k.ciphertextSha256, k.fileKey) }
                }
                if (newAttachmentKeys.isNotEmpty()) {
                    stores.recordOverflowAttachmentKeys(newAttachmentKeys)
                }
                MarmotHistoryImporter.importHistoryEventsBatch(
                    database = database,
                    ownerPublicKey = manager.signer.pubKey,
                    nostrGroupId = nostrId,
                    historyEvents = bundle.events,
                    importedAt = Instant.fromEpochSeconds(now),
                    retentionSeconds = groupRetentionSecs,
                    deviceStores = stores,
                )
                bundle.events.forEach { item ->
                    strictHistoryStore?.recordEpoch(nostrId, item.event.id, item.epoch)
                        ?: stores.recordHistoryEventMeta(nostrId, item.event.id, epoch = item.epoch)
                    val retentionExpirySecs = when (val itemRetention = item.retention) {
                        0L -> null
                        null -> groupRetentionSecs?.let { secs ->
                            val sum = item.event.createdAt + secs
                            if (sum > item.event.createdAt) sum else Long.MAX_VALUE
                        }
                        else -> if (itemRetention > 0L) {
                            val sum = item.event.createdAt + itemRetention
                            if (sum > item.event.createdAt) sum else Long.MAX_VALUE
                        } else {
                            null
                        }
                    }
                    if (retentionExpirySecs != null) {
                        strictHistoryStore?.recordExpiry(nostrId, item.event.id, retentionExpirySecs)
                            ?: stores.recordHistoryEventMeta(nostrId, item.event.id, expiresAt = retentionExpirySecs)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Overflow history import deferred for ${nostrId.take(8)}…: ${t.message}", t)
                hadTransientError = true
                continue
            }
            stores.removeKeptHistoryOverflow(hashHex)
        }
        return hadTransientError
    }

    private suspend fun computeHistoryStatusLocked(hadRecoveryError: Boolean = false): DeviceGroupHistoryStatus {
        val stores = deviceStores
        if (stores?.isWorkScrubbedUntilRelink() == true) {
            val pendingRelink = runCatching {
                stores.hasPendingRelinkCompletion(groups.trust())
            }.getOrDefault(false)
            return DeviceGroupHistoryStatus(
                hasRecoveryError = hadRecoveryError || pendingRelink || pendingEvictedGroupReloadId != null,
            )
        }
        var readFailed = hadRecoveryError || pendingEvictedGroupReloadId != null
        val storedWork = if (stores == null) {
            null
        } else {
            try {
                stores.work.load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to read device-group work for history status: ${t.message}", t)
                readFailed = true
                null
            }
        }
        val overflowKept = if (stores == null) {
            emptyList()
        } else {
            try {
                stores.loadKeptHistoryOverflow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to read kept history overflow for history status: ${t.message}", t)
                readFailed = true
                emptyList()
            }
        }
        val pendingOutbound = if (stores == null) {
            0
        } else {
            try {
                stores.pendingHistoryCapacity().count
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to read pending history capacity for history status: ${t.message}", t)
                readFailed = true
                0
            }
        }
        val pendingWorkRetry = if (stores?.hasPendingWorkSaveFailure() == true) 1 else 0
        val incomplete = linkedSetOf<HexKey>()
        incomplete += transientIncompleteHistoryChats
        if (stores != null) {
            try {
                incomplete += stores.loadIncompleteHistoryGroups()
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to read incomplete history groups: ${t.message}", t)
                readFailed = true
            }
        }
        if (groups.historyBlobFetcher == null) {
            val allKept = storedWork?.kept.orEmpty() + overflowKept
            for (kept in allKept) {
                val parsed = HistoryDelivery.parse(kept.content) ?: continue
                if (parsed.blossom != null) {
                    val matchedNostrId = manager.groupManager.activeGroupIds().firstOrNull { id ->
                        manager.groupManager.getGroup(id)?.groupId?.toHexKey().equals(parsed.chat, ignoreCase = true)
                    }
                    incomplete += (matchedNostrId ?: parsed.chat).lowercase()
                }
            }
        }
        val owedCount = if (stores != null && !readFailed) {
            storedWork?.owed?.count { !stores.isOwedConsumedInProcess(it) } ?: 0
        } else {
            maxOf(
                (groups.owedHistoryCount() - (stores?.consumedOwedCount() ?: 0)).coerceAtLeast(0),
                storedWork?.owed?.size ?: 0,
            )
        }
        val keptCount = if (stores != null && !readFailed) {
            (storedWork?.kept?.size ?: 0) + overflowKept.size
        } else {
            maxOf(groups.keptHistoryCount(), storedWork?.kept?.size ?: 0) + overflowKept.size
        }
        return DeviceGroupHistoryStatus(
            owedHistoryCount = owedCount,
            keptDeliveryCount = keptCount,
            pendingOutboundDeliveryCount = pendingOutbound.coerceAtLeast(pendingWorkRetry),
            incompleteHistoryChatIds = incomplete,
            hasRecoveryError = readFailed,
        )
    }

    companion object {
        private const val MAX_OVERFLOW_BUNDLE_CIPHERTEXT = 8L * 1024L * 1024L + 16L
        internal const val MAX_M9_PENDING_SIBLING_ADD_AGE_SECONDS: Long = 7L * 24L * 60L * 60L

        internal fun estimateInventoryPages(listedChatCount: Int): Int {
            val pageSize = LinkChatInventory.PAGE_SIZE.toLong()
            return ((listedChatCount.toLong().coerceAtLeast(0L) + pageSize - 1L) / pageSize)
                .coerceAtLeast(1L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }
    }

    private enum class PersistedMlsRoomClassification {
        DEVICE_GROUP,
        LEGACY_PROFILE,
        DISBANDED,
        ACCOUNT_DEVICES_ENABLED,
        ACCOUNT_DEVICES_NOT_ENABLED,
    }

    private data class CachedRoomMlsState(
        val stateHashHex: String,
        val classification: PersistedMlsRoomClassification,
    )

    private fun classifyMlsExtensions(extensions: List<Extension>): PersistedMlsRoomClassification {
        if (DeviceRosterRules.rosterOf(extensions) != null) {
            return PersistedMlsRoomClassification.DEVICE_GROUP
        }
        val marmotState = runCatching { MarmotGroupState.fromExtensions(extensions) }.getOrNull()
        return when {
            marmotState == null || !marmotState.isCurrentProfile -> PersistedMlsRoomClassification.LEGACY_PROFILE
            marmotState.isDisbanded -> PersistedMlsRoomClassification.DISBANDED
            AccountDevicesV1.isRequired(extensions) -> PersistedMlsRoomClassification.ACCOUNT_DEVICES_ENABLED
            else -> PersistedMlsRoomClassification.ACCOUNT_DEVICES_NOT_ENABLED
        }
    }

    private fun resolveUnsyncedRoomTitle(local: LocalChatRoom): Pair<String, Boolean> {
        val room = local.chatRoom
        val subject = room.subject
        if (!subject.isNullOrBlank()) {
            return subject to local.isNotesToSelf
        }
        if (local.isNotesToSelf) {
            return "" to true
        }
        val participantTitle = local.accountParticipants
            .filter { !it.participant.participantPublicKey.equals(room.userPublicKey, ignoreCase = true) }
            .joinToString(", ") { participant ->
                participant.profile?.humanReadableNameOrPubkey()
                    ?: participant.participant.participantPublicKey.take(12)
            }
        return if (participantTitle.isNotBlank()) {
            participantTitle to false
        } else {
            room.id.take(12) to false
        }
    }

    private suspend fun buildChatSyncSummaryLocked(
        deviceGroupId: HexKey?,
        trustedDeviceGroupId: HexKey?,
        isLinked: Boolean,
        previousSummary: DeviceChatSyncSummary,
    ): DeviceChatSyncSummary = withContext(Dispatchers.Default) {
        val remaining = if (isLinked) groups.remainingExpectedChats()?.coerceAtLeast(0L) else null
        val rooms = try {
            beforeReadChatRoomsForSummaryHookForTest?.invoke()
            database.chatRoomDao().getChatRoomListByUserPublicKey(manager.signer.pubKey.lowercase())
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Failed to read chat rooms for chat sync summary; retaining prior summary: ${t.message}", t)
            return@withContext previousSummary.copy(remainingExpectedChats = remaining)
        }
        val knownDeviceGroupIds = listOfNotNull(deviceGroupId, trustedDeviceGroupId)
        var syncedCount = 0
        val unsynced = mutableListOf<UnsyncedChatSyncItem>()
        val seenPersistedRoomIds = HashSet<String>()
        for (local in rooms) {
            val room = local.chatRoom
            if (knownDeviceGroupIds.any { id ->
                room.id.equals(id, ignoreCase = true) ||
                    local.routingIds.any { it.equals(id, ignoreCase = true) }
                }
            ) {
                continue
            }
            val mlsClassification = if (room.mlsGroupState != null) {
                val liveExtensions = manager.groupManager.getGroup(local.routingId)?.view()?.extensions
                if (liveExtensions != null) {
                    chatSyncDecodedCache.remove(room.id)
                    classifyMlsExtensions(liveExtensions)
                } else {
                    seenPersistedRoomIds += room.id
                    val stateHashHex = HistoryDelivery.hash(room.mlsGroupState.encodeToByteArray()).toHexKey()
                    val cached = chatSyncDecodedCache[room.id]
                    if (cached != null && cached.stateHashHex == stateHashHex) {
                        cached.classification
                    } else {
                        persistedChatSyncDecodeCountForTest++
                        val decodedExtensions = runCatching {
                            MlsGroupState.decodeTls(room.mlsGroupState.hexToByteArray()).groupContext.extensions
                        }.getOrNull()
                        val computed = if (decodedExtensions != null) {
                            classifyMlsExtensions(decodedExtensions)
                        } else {
                            PersistedMlsRoomClassification.LEGACY_PROFILE
                        }
                        chatSyncDecodedCache[room.id] = CachedRoomMlsState(stateHashHex, computed)
                        computed
                    }
                }
            } else {
                null
            }
            if (mlsClassification == PersistedMlsRoomClassification.DEVICE_GROUP) {
                continue
            }
            when {
                room.leftGroupAt != null -> {
                    val (title, isNotesToSelf) = resolveUnsyncedRoomTitle(local)
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.CLOSED_OR_LEFT, isNotesToSelf)
                }
                room.mlsGroupState == null -> {
                    val (title, isNotesToSelf) = resolveUnsyncedRoomTitle(local)
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.NON_MLS_NIP17, isNotesToSelf)
                }
                mlsClassification == PersistedMlsRoomClassification.LEGACY_PROFILE -> {
                    val (title, isNotesToSelf) = resolveUnsyncedRoomTitle(local)
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.LEGACY_PROFILE, isNotesToSelf)
                }
                mlsClassification == PersistedMlsRoomClassification.DISBANDED -> {
                    val (title, isNotesToSelf) = resolveUnsyncedRoomTitle(local)
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.CLOSED_OR_LEFT, isNotesToSelf)
                }
                mlsClassification == PersistedMlsRoomClassification.ACCOUNT_DEVICES_ENABLED -> syncedCount++
                else -> {
                    val (title, isNotesToSelf) = resolveUnsyncedRoomTitle(local)
                    unsynced += UnsyncedChatSyncItem(
                        room.id,
                        title,
                        UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED,
                        isNotesToSelf,
                    )
                }
            }
        }
        chatSyncDecodedCache.keys.retainAll(seenPersistedRoomIds)
        DeviceChatSyncSummary(
            syncedChatCount = syncedCount,
            remainingExpectedChats = remaining,
            unsyncedChats = unsynced,
        )
    }

    private suspend fun refreshSnapshotLocked(historyRecoveryError: Boolean = false): Boolean {
        val previous = _state.value
        return try {
            readStateHookForTest?.invoke()
            val now = clock()
            val trust = groups.trust()
            val roster = groups.roster()
            val firstCommitDue = groups.firstCommitDue()
            val deviceGroupId = groups.deviceGroupNostrId()
            deviceGroupId?.let { recordCurrentEpochLeafSlotsLocked(it) }
            val lifecycle = deviceGroupId?.let { engine.gate.lifecycle(it) }
            if (trust.trustsDeviceGroup && !trust.unlinked && roster == null) {
                _state.value = previous.copy(
                    readError = DeviceGroupReadError.MISSING_ROSTER,
                    newDevicePairing = resolveNewDevicePhaseLocked(trust, deviceGroupId, firstCommitDue, lifecycle, now),
                    incomingRequests = resolveIncomingRequestsLocked(trust, emptySet(), now),
                    competingRequests = existing?.competingRequests(now) == true,
                )
                return false
            }

            val madeSlots = if (deviceGroupId != null) {
                groups.claims(deviceGroupId).mapNotNullTo(HashSet()) {
                    (it as? DeviceTagV1.Claim.Device)?.slot
                }
            } else {
                emptySet()
            }
            val decisions = trust.removalDecisions.mapTo(HashSet()) { it.slot }
            val initialFrostCustodyState = loadFrostCustodyStateLocked()
            val localHoldings = DeviceGroupFrostCustody.scanLocalShareHoldings(database, manager.signer.pubKey)
            val (reconciledCustody, _) = DeviceGroupFrostCustody.reconcileLocalHoldings(
                state = initialFrostCustodyState,
                ownSlot = trust.ownSlot,
                localHoldings = localHoldings,
                now = now,
            )
            val frostCustodyState = if (roster != null) {
                DeviceGroupFrostCustody.pruneDepartedSlots(
                    state = reconciledCustody,
                    rosterSlots = roster.devices.mapTo(HashSet()) { it.slot.lowercase() },
                    now = now,
                )
            } else {
                reconciledCustody
            }
            if (frostCustodyState != initialFrostCustodyState) {
                saveFrostCustodyStateLocked(frostCustodyState)
            }
            val remoteSigningState = DeviceGroupRemoteSigning.pruneExpiredRecords(
                loadFrostRemoteSigningStateLocked(),
                now,
            )
            val items = mutableListOf<LinkedDeviceItem>()
            if (roster != null) {
                pendingRemovalSlots.retainAll { s -> roster.device(s) != null }
                for (entry in roster.devices) {
                    val lastActiveAt = groups.lastActivity(entry.slot)
                    val isOwn = entry.slot == trust.ownSlot
                    val isBeingRemoved = entry.status == DeviceStatusV1.LEAVING ||
                        entry.slot in decisions ||
                        entry.slot in pendingRemovalSlots
                    val isMade = entry.slot in madeSlots && entry.tagSignatureKey != null
                    val status = when {
                        isBeingRemoved -> DeviceRosterStatus.BEING_REMOVED
                        entry.status == DeviceStatusV1.MOVED -> DeviceRosterStatus.MOVED
                        !isMade -> DeviceRosterStatus.FINISHING_LINK
                        entry.status == DeviceStatusV1.INACTIVE -> DeviceRosterStatus.INACTIVE
                        else -> DeviceRosterStatus.ACTIVE
                    }
                    items += LinkedDeviceItem(
                        slot = entry.slot,
                        label = entry.label,
                        client = entry.client,
                        platform = entry.platform,
                        linkedAt = entry.linkedAt,
                        lastActiveAt = lastActiveAt,
                        status = status,
                        keepWhileInactive = entry.keepWhileInactive,
                        isThisDevice = isOwn,
                        canRemove = !isOwn && isMade && !isBeingRemoved,
                        bringHistory = entry.bringHistory,
                        frostCustodyRooms = DeviceGroupFrostCustody.roomsForSlot(frostCustodyState, entry.slot),
                        allowRemoteFrostApproval = !isOwn &&
                            entry.slot.lowercase() in remoteSigningState.allowRemoteApprovalFromSlots,
                    )
                }
            }
            val thisDevice = items.firstOrNull { it.isThisDevice && it.status != DeviceRosterStatus.BEING_REMOVED }
            val beingRemoved = items.filter { it.status == DeviceRosterStatus.BEING_REMOVED }
            val others = items.filter { !it.isThisDevice && it.status != DeviceRosterStatus.BEING_REMOVED }
            val resolvedOutboundRemoteRequests = remoteSigningState.outboundIntents.map { record ->
                val anchorEntry = roster?.device(record.targetCustodianSlot)
                val anchorLastActivity = groups.lastActivity(record.targetCustodianSlot)
                val resolvedStatus = DeviceGroupRemoteSigning.resolveThinDeviceStatus(
                    record = record,
                    anchorEntry = anchorEntry,
                    anchorLastActivityAt = anchorLastActivity,
                    now = now,
                )
                val resolvedLabel = anchorEntry?.label?.takeIf { it.isNotBlank() } ?: record.targetDeviceLabel
                val resolvedDetail = when {
                    resolvedStatus == RemoteFrostSigningStatus.ANCHOR_OFFLINE ->
                        "Anchor offline — waiting for $resolvedLabel"
                    resolvedStatus == RemoteFrostSigningStatus.EXPIRED && record.statusDetail == null ->
                        "Request expired before $resolvedLabel responded"
                    else -> record.statusDetail
                }
                record.copy(
                    targetDeviceLabel = resolvedLabel,
                    status = resolvedStatus,
                    statusDetail = resolvedDetail,
                )
            }
            val sortedRotations = frostCustodyState.rotationObligations.values.sortedWith(
                compareByDescending<FrostShareRotationObligation> {
                    it.urgency == FrostRotationUrgency.URGENT_COMPROMISED
                }.thenByDescending { it.flaggedAt },
            )

            val groupStable = deviceGroupId != null && lifecycle == GroupLifecycleState.STABLE
            val fullyLinked = trust.trustsDeviceGroup && !trust.unlinked && !firstCommitDue && groupStable

            val resolvedNewDevicePhase = resolveNewDevicePhaseLocked(trust, deviceGroupId, firstCommitDue, lifecycle, now)
            newDevicePhase = resolvedNewDevicePhase
            val historyStatus = computeHistoryStatusLocked(hadRecoveryError = historyRecoveryError)
            val chatSyncSummary = buildChatSyncSummaryLocked(
                deviceGroupId = deviceGroupId,
                trustedDeviceGroupId = trust.trustedNostrGroupId,
                isLinked = fullyLinked,
                previousSummary = previous.chatSyncSummary,
            )
            _state.value = DeviceGroupSnapshot(
                ownerPublicKey = manager.signer.pubKey,
                ownSlot = trust.ownSlot,
                isLinked = fullyLinked,
                isUnlinked = trust.unlinked,
                isFirstCommitPending = trust.trustsDeviceGroup && !trust.unlinked && (firstCommitDue || !groupStable),
                thisDevice = thisDevice,
                otherDevices = others,
                beingRemovedDevices = beingRemoved,
                newDevicePairing = resolvedNewDevicePhase,
                incomingRequests = resolveIncomingRequestsLocked(trust, madeSlots, now),
                competingRequests = existing?.competingRequests(now) == true,
                hasLoadedSuccessfully = true,
                readError = null,
                historyStatus = historyStatus,
                chatSyncSummary = chatSyncSummary,
                frostCustodyRooms = DeviceGroupFrostCustody.allRoomSummaries(frostCustodyState),
                pendingShareRotations = sortedRotations,
                pendingAnchorRemoteApprovals = remoteSigningState.pendingAnchorConfirmations,
                outboundRemoteSigningRequests = resolvedOutboundRemoteRequests,
            )
            if (manager.inboundProcessor.openConvergencePasses().isNotEmpty()) {
                engine.settleLater()
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Device-group state read failed; retaining prior state: ${t.message}", t)
            _state.value = previous.copy(
                readError = if (engine.isActive) DeviceGroupReadError.STATE_READ_FAILED else DeviceGroupReadError.ENGINE_RETIRED,
            )
            false
        }
    }

    private fun resolveNewDevicePhaseLocked(
        trust: DeviceGroupTrust,
        deviceGroupId: HexKey?,
        firstCommitDue: Boolean,
        lifecycle: GroupLifecycleState?,
        now: Long,
    ): NewDevicePairingPhase {
        val current = newDevicePhase
        val groupStable = deviceGroupId != null && lifecycle == GroupLifecycleState.STABLE
        if (trust.trustsDeviceGroup && !trust.unlinked) {
            if (firstCommitDue || !groupStable) {
                return NewDevicePairingPhase.FinishingFirstCommit(
                    (current as? NewDevicePairingPhase.FinishingFirstCommit)?.sessionId ?: linkedSessionId,
                )
            }
            if (current is NewDevicePairingPhase.FinishingFirstCommit ||
                current is NewDevicePairingPhase.WaitingForWelcome ||
                current is NewDevicePairingPhase.Linked
            ) {
                val sid = when (current) {
                    is NewDevicePairingPhase.FinishingFirstCommit -> current.sessionId
                    is NewDevicePairingPhase.WaitingForWelcome -> current.sessionId
                    is NewDevicePairingPhase.Linked -> current.sessionId
                    else -> linkedSessionId
                }
                return NewDevicePairingPhase.Linked(sid)
            }
        }
        if (trust.pendingLink != null && current !is NewDevicePairingPhase.Ended) {
            val sid = trust.pendingLink!!.link.sessionId
            return NewDevicePairingPhase.WaitingForWelcome(
                sessionId = sid,
                confirmPendingAck = hasPendingPairingLocked(sid, PairingPhase.CONFIRM_NEW),
            )
        }
        val session = newDevice
        if (session != null && current is NewDevicePairingPhase.WaitingForAnswer && current.sessionId == session.sessionId) {
            return current.copy(requestPendingAck = hasPendingPairingLocked(session.sessionId, PairingPhase.REQUEST))
        }
        if (session != null && current is NewDevicePairingPhase.Comparing) {
            val emojis = session.code(now)?.map(SasEmojiSymbol::of) ?: current.emojis
            return current.copy(
                emojis = emojis,
                revealPendingAck = hasPendingPairingLocked(session.sessionId, PairingPhase.REVEAL),
            )
        }
        return current
    }

    private fun hasPendingPairingLocked(sessionId: HexKey, phase: PairingPhase): Boolean {
        val key = sessionId to phase
        return key in pendingPairingWraps || key in pendingPairingMessages
    }

    private fun resolveIncomingRequestsLocked(
        trust: DeviceGroupTrust,
        madeSlots: Set<HexKey>,
        now: Long,
    ): List<IncomingLinkRequestItem> {
        val pairing = existing
        val competing = pairing?.competingRequests(now) == true
        return incomingPrompts.values.map { prompt ->
            val resolvedState = when (val state = prompt.state) {
                is IncomingLinkRequestState.WaitingForFirstCommit,
                is IncomingLinkRequestState.Linked -> {
                    val approval = prompt.slot?.let { s -> trust.approvals.firstOrNull { it.slot == s } }
                    when {
                        approval?.outcome == DeviceGroupTrust.Outcome.MADE ||
                            (prompt.slot != null && prompt.slot in madeSlots) -> IncomingLinkRequestState.Linked
                        approval?.outcome == DeviceGroupTrust.Outcome.FAILED ->
                            IncomingLinkRequestState.Ended(DeviceLinkEndReason.LINK_FAILED)
                        else -> IncomingLinkRequestState.WaitingForFirstCommit
                    }
                }
                is IncomingLinkRequestState.WaitingForNewDeviceConfirm ->
                    IncomingLinkRequestState.WaitingForNewDeviceConfirm(
                        confirmPendingAck = hasPendingPairingLocked(prompt.sessionId, PairingPhase.CONFIRM_EXISTING),
                    )
                is IncomingLinkRequestState.Comparing -> {
                    val emojis = pairing?.code(prompt.sessionId, now)?.map(SasEmojiSymbol::of) ?: state.emojis
                    val canApprove = !competing && (pairing?.canOfferLink(prompt.sessionId, now) == true)
                    if (competing) {
                        IncomingLinkRequestState.CompetingRequests
                    } else {
                        IncomingLinkRequestState.Comparing(emojis = emojis, canApprove = canApprove)
                    }
                }
                IncomingLinkRequestState.Preparing,
                IncomingLinkRequestState.CompetingRequests ->
                    if (competing) IncomingLinkRequestState.CompetingRequests else state
                else -> state
            }
            prompt.state = resolvedState
            IncomingLinkRequestItem(
                sessionId = prompt.sessionId,
                slot = prompt.slot,
                requestedAt = prompt.requestedAt,
                state = resolvedState,
            )
        }
    }

    private fun boundedDeviceLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.encodeToByteArray().size <= DeviceRosterV1.TEXT_MAX_BYTES) return trimmed
        var end = trimmed.length
        while (end > 0) {
            var candidateEnd = end - 1
            if (candidateEnd > 0 && trimmed[candidateEnd - 1].isHighSurrogate()) {
                candidateEnd--
            }
            val candidate = trimmed.substring(0, candidateEnd)
            if (candidate.encodeToByteArray().size <= DeviceRosterV1.TEXT_MAX_BYTES) {
                return candidate.trimEnd()
            }
            end = candidateEnd
        }
        return ""
    }
}
