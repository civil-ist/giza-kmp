package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.MarmotOutboundProcessor
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageRotationManager
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip00KeyPackages.buildCurrentProfileFrom
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.ConvergenceResolution
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.PrivateMessageCodec
import com.vitorpamplona.mls.framing.PublicMessage
import com.vitorpamplona.mls.framing.SenderType
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.messages.Commit
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.schedule.SecretTree
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageRelayListEvent
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import com.vitorpamplona.quartz.nipC7Chats.ChatEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mobi.giza.compose.extensions.QuartzLogRedaction
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.parseEventQuietlyOrNull
import mobi.giza.compose.managers.GIZA_ORDINARY_SUPPORTED_COMPONENTS
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.RetainedEpochAppGuard
import mobi.giza.compose.managers.applicationSenderIdentity
import mobi.giza.compose.managers.WelcomeBundleMatch
import mobi.giza.compose.managers.retentionSeconds
import mobi.giza.compose.managers.roomDescription
import mobi.giza.compose.managers.roomId
import mobi.giza.compose.managers.roomName
import mobi.giza.compose.managers.roomRelays
import mobi.giza.compose.managers.routingId
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceEvents
import mobi.giza.compose.nostr.frost.OwnCommitEvent

@Serializable
data class BridgeApprovalPrompt(
    @SerialName("request_id") val requestId: String,
    val command: String,
    val reason: String = "",
    val choices: List<String> = listOf("once", "session", "always", "deny"),
    @SerialName("expires_at") val expiresAt: Long? = null,
)

@Serializable
data class BridgeApprovalReply(
    @SerialName("request_id") val requestId: String,
    val choice: String,
    @SerialName("target_pubkey") val targetPubkey: String,
    @SerialName("prompt_event_id") val promptEventId: String? = null,
    @SerialName("command_hash") val commandHash: String? = null,
)

data class BridgeSentMessage(
    val groupEvent: GroupEvent,
    val rumorId: HexKey,
)

@Serializable
data class BridgeInboundMessage(
    val type: String = "message",
    val profile: String,
    @SerialName("room_id") val roomId: String,
    @SerialName("routing_id") val routingId: String,
    @SerialName("is_dm") val isDm: Boolean,
    @SerialName("sender_pubkey") val senderPubkey: String,
    @SerialName("event_id") val eventId: String,
    @SerialName("created_at") val createdAt: Long,
    val text: String,
    @SerialName("thread_root_event_id") val threadRootEventId: String? = null,
    @SerialName("reply_to_event_id") val replyToEventId: String? = null,
    @SerialName("notice_kind") val noticeKind: String? = null,
    @SerialName("is_mentioned") val isMentioned: Boolean = false,
    @SerialName("approval_reply") val approvalReply: BridgeApprovalReply? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
) {
    override fun toString(): String =
        "BridgeInboundMessage(profile=$profile, roomId=${roomId.take(8)}…, eventId=${eventId.take(8)}…, " +
            "sender=${senderPubkey.take(8)}…, createdAt=$createdAt, expiresAt=$expiresAt, " +
            "hasApproval=${approvalReply != null}, text=<redacted len=${text.length}>)"
}

@Serializable
data class BridgeJoinedRoomStatus(
    @SerialName("room_id") val roomId: String,
    @SerialName("routing_id") val routingId: String,
    val epoch: Long,
    val governed: Boolean,
    val members: Int,
)

@Serializable
data class BridgeProfileStatus(
    val profile: String,
    val pubkey: String,
    @SerialName("connected_relays") val connectedRelays: Int,
    @SerialName("key_package_valid") val keyPackageValid: Boolean,
    @SerialName("joined_rooms") val joinedRooms: List<BridgeJoinedRoomStatus>,
)

/**
 * Headless Giza Marmot v2 engine for a single Hermes agent profile.
 *
 * Uses Giza's exact `marmot-kmp` engine + `GovernanceGate` from `:giza-marmot-core`, so
 * bare commits in governed rooms are dropped, `30373`/`30370` group-signed commits and
 * `30371` exempt commits advance the agent's MLS epoch in lockstep with Giza clients,
 * and Welcomes are gated strictly on `allowedUsersHex` + `allowedGroupsHex`.
 */
class BridgeProfileEngine(
    val config: BridgeProfileConfig,
    private val transport: BridgeNostrTransport,
    private val onInboundMessage: suspend (BridgeInboundMessage) -> Boolean,
    private val onFrostNotification: suspend (BridgeFrostNotification) -> Unit = {},
    private val maxPendingApprovalDeliveries: Int = BridgeMlsStateStore.MAX_PENDING_APPROVAL_DELIVERIES,
    private val maxPendingOutboundChat: Int = BridgeMlsStateStore.MAX_PENDING_OUTBOUND_CHAT,
    private val maxPendingOutboundProtocol: Int = BridgeMlsStateStore.MAX_PENDING_OUTBOUND_PROTOCOL,
) {
    private val logger = Logger.withTag("BridgeProfileEngine[${config.name}]")
    private val keyPair = KeyPair(privKey = config.privateKeyHex.hexToByteArray())
    val signer = NostrSignerInternal(keyPair)
    val pubkeyHex: HexKey = signer.pubKey.lowercase()
    private val hostPublicKeyHex: HexKey =
        BridgeFrostProtocol.deriveHostPublicKey(config.privateKeyHex.hexToByteArray()).value.toByteArray().toHexKey()

    val stateStore: BridgeMlsStateStore
    val frostStore: BridgeFrostStore
    val historyStore: BridgeMessageHistoryStore
    val groupManager: MlsGroupManager
    val inbound: MarmotInboundProcessor
    val outbound: MarmotOutboundProcessor
    private val stateDirLock: BridgeProcessLock

    init {
        QuartzLogRedaction.install()
        val acquiredLock = BridgeProcessLock.tryAcquire(
            lockPath = config.stateDir.resolve(STATE_LOCK_FILE_NAME),
            ownerLabel = "Bridge profile '${config.name}' state",
            rejectSymlinkParent = true,
        )
        val canonicalStateDir = acquiredLock.canonicalParentDir
        var openedHistory: BridgeMessageHistoryStore? = null
        try {
            val initializedStateStore = BridgeMlsStateStore(
                stateDir = canonicalStateDir,
                ownerPubkey = pubkeyHex,
                quarantineSiblingStateFiles = listOf(
                    canonicalStateDir.resolve("frost-state.json"),
                    canonicalStateDir.resolve(BridgeMessageHistoryStore.LEGACY_HISTORY_FILE_NAME),
                    canonicalStateDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME),
                ),
            )
            val initializedFrostStore = BridgeFrostStore(
                stateDir = canonicalStateDir,
                ownerPubkey = pubkeyHex,
                ownerHostPubkey = hostPublicKeyHex,
                quarantineSiblingStateFiles = listOf(
                    canonicalStateDir.resolve(BridgeMessageHistoryStore.LEGACY_HISTORY_FILE_NAME),
                    canonicalStateDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME),
                ),
            )
            val initializedHistoryStore = BridgeMessageHistoryStore(
                stateDir = canonicalStateDir,
                ownerPubkey = pubkeyHex,
            )
            openedHistory = initializedHistoryStore
            val initializedGroupManager = MlsGroupManager(initializedStateStore, GIZA_ORDINARY_SUPPORTED_COMPONENTS)
            stateDirLock = acquiredLock
            stateStore = initializedStateStore
            frostStore = initializedFrostStore
            historyStore = initializedHistoryStore
            groupManager = initializedGroupManager
            inbound = MarmotInboundProcessor(
                initializedGroupManager,
                KeyPackageRotationManager(supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS),
            )
            outbound = MarmotOutboundProcessor(initializedGroupManager)
        } catch (t: Throwable) {
            runCatching { openedHistory?.close() }
            runCatching { acquiredLock.close() }
            throw t
        }
    }

    internal var afterSendCommitBeforePublishForTest: (suspend () -> Unit)? = null
    internal var beforeLeafRefreshPublishForTest: (suspend (StoredPendingLeafRefresh) -> Unit)? = null
    internal var leafRefreshRetryDelayMs: Long = LEAF_REFRESH_RETRY_DELAY_MS
    internal var leafRefreshCatchUpTimeoutMs: Long = DEFAULT_LEAF_REFRESH_CATCH_UP_TIMEOUT_MS
    internal var leafRefreshStaggerSlotMs: Long = DEFAULT_LEAF_REFRESH_STAGGER_SLOT_MS
    internal var convergenceSettlePollMsForTest: Long = CONVERGENCE_SETTLE_POLL_MS

    private val mutex = Mutex()
    private val inboundFlushMutex = Mutex()
    private val outboundFlushMutex = Mutex()
    private val leafRefreshMutex = Mutex()
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var convergenceSettlerJob: Job? = null
    private val sideEffectLock = Any()
    private val activeSideEffects = LinkedHashSet<Job>()
    private val engineInstanceId: Long = ENGINE_INSTANCE_COUNTER.incrementAndGet()
    internal val giftWrapSubscriptionId: String = "giza:gw:${config.name}:$engineInstanceId"
    internal val groupsSubscriptionId: String = "giza:grp:${config.name}:$engineInstanceId"
    private var restored = false
    @Volatile
    private var stopped = false
    private val pendingOutboundPublishes = mutableListOf<Pair<Event, List<String>>>()
    private val pendingFrostNotifications = mutableListOf<BridgeFrostNotification>()

    val frostEngine = BridgeFrostEngine(
        profileName = config.name,
        pubkeyHex = pubkeyHex,
        privateKeyBytes = config.privateKeyHex.hexToByteArray(),
        allowedUsersHex = config.allowedUsersHex,
        store = frostStore,
        sendRumor = { transportKind, chatRoomId, recipients, kind, tags, content ->
            queueFrostRumorLocked(transportKind, chatRoomId, recipients, kind, tags, content)
        },
        publishSignedEvent = { signedEvent ->
            enqueueDurablePublishesLocked(listOf(signedEvent), config.relays, isProtocolEvent = true)
        },
        publishSignedEvents = { signedEvents ->
            enqueueDurablePublishesLocked(signedEvents, config.relays, isProtocolEvent = true)
        },
        publishFrostSignedEvents = { frostSessionId, signedEvents ->
            enqueueDurablePublishesLocked(
                events = signedEvents,
                relays = config.relays,
                isProtocolEvent = true,
                ceremonyFrostSessionId = frostSessionId,
            )
        },
        onNotify = { note ->
            pendingFrostNotifications += note
        },
    )
    private val mentionRegex = Regex("(?i)(^|\\s)@${Regex.escape(config.name)}(\\b|:|,|\\s|$)")
    private val nip27ProfileRegex = Regex(
        "nostr:(?:npub1|nprofile1)[023456789acdefghjklmnpqrstuvwxyz]+",
        RegexOption.IGNORE_CASE,
    )

    private fun mentionsSelf(innerEvent: Event): Boolean {
        if (innerEvent.tags.any { it.size >= 2 && it[0] == "p" && it[1].equals(pubkeyHex, ignoreCase = true) }) {
            return true
        }
        val hasNip27Mention = nip27ProfileRegex.findAll(innerEvent.content).any { match ->
            when (val entity = runCatching { Nip19Parser.parseAll(match.value).firstOrNull() }.getOrNull()) {
                is NPub -> entity.hex.equals(pubkeyHex, ignoreCase = true)
                is NProfile -> entity.hex.equals(pubkeyHex, ignoreCase = true)
                else -> false
            }
        }
        if (hasNip27Mention) return true
        return mentionRegex.containsMatchIn(innerEvent.content)
    }

    suspend fun prepareStart(): Pair<BridgeProfileStatus, List<Event>> = mutex.withLock {
        check(!stopped) { "Profile engine ${config.name} has been stopped" }
        ensureRestoredLocked()
        // Drop legacy unbound ceremony-capable / unclassified outbound rows (and any unsettled
        // approval prompts they carry) AND purge expired disappearing-message outbound plaintext
        // BEFORE installing relay subscriptions so inbound approval replies cannot race ahead of
        // flushPendingPublishes() cleanup (H1/M5).
        purgeLegacyUnboundOutboundRowsLocked()
        stateStore.purgeExpiredOutboundHistory(TimeUtils.now())
        val events = mutableListOf<Event>()
        events += buildProfileMetadataEventsLocked()
        ensureActiveKeyPackageEventLocked()?.let { events += it }
        refreshSubscriptionsLocked()
        statusLocked() to events
    }

    private fun purgeLegacyUnboundOutboundRowsLocked() {
        val pending = stateStore.pendingPublishes()
        if (pending.isEmpty()) return
        for (item in pending) {
            if (item.ceremonyDkgSessionId != null || item.ceremonyFrostSessionId != null) continue
            val ev = parseEventQuietlyOrNull(item.eventJson)
            if (ev == null) {
                // Fail closed on crash: remove the unsettled live prompt FIRST, then delete the
                // outbound recovery marker so an interruption can never leave a live prompt behind.
                item.approvalPrompt?.let { stateStore.removeUnsettledApprovalPrompt(it.promptEventId) }
                stateStore.removePendingPublish(item.eventId)
                continue
            }
            val isLegacyUnclassifiedGroupEvent =
                ev.kind == GroupEvent.KIND &&
                    item.outboundSchemaVersion < StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED
            val isCeremonyCapableRow = ev.kind == GiftWrapEvent.KIND ||
                ev.kind in BridgeFrostProtocol.PUBLIC_PUBLISH_KINDS ||
                (ev.kind == GroupEvent.KIND && (item.isProtocolEvent || isLegacyUnclassifiedGroupEvent))
            if (isCeremonyCapableRow) {
                logger.w(
                    "Purging unbound legacy ceremony-capable event ${item.eventId.take(8)}… before startup " +
                        "(kind=${ev.kind}, protocol=${item.isProtocolEvent}, schema=${item.outboundSchemaVersion})",
                )
                item.approvalPrompt?.let { stateStore.removeUnsettledApprovalPrompt(it.promptEventId) }
                stateStore.removePendingPublish(item.eventId)
            }
        }
    }

    private suspend fun <T> withActiveSideEffectOrDefault(default: T, block: suspend () -> T): T {
        if (stopped) return default
        return coroutineScope {
            val deferred = async(start = CoroutineStart.LAZY) { block() }
            val registered = synchronized(sideEffectLock) {
                if (stopped) {
                    false
                } else {
                    activeSideEffects += deferred
                    true
                }
            }
            if (!registered) {
                deferred.cancel()
                return@coroutineScope default
            }
            try {
                deferred.await()
            } catch (e: CancellationException) {
                if (stopped) return@coroutineScope default
                throw e
            } finally {
                synchronized(sideEffectLock) { activeSideEffects -= deferred }
            }
        }
    }

    private suspend fun <T> withActiveSideEffectOrThrow(block: suspend () -> T): T {
        check(!stopped) { "Profile engine ${config.name} has been stopped" }
        return coroutineScope {
            val deferred = async(start = CoroutineStart.LAZY) { block() }
            val registered = synchronized(sideEffectLock) {
                if (stopped) {
                    false
                } else {
                    activeSideEffects += deferred
                    true
                }
            }
            if (!registered) {
                deferred.cancel()
                throw IllegalStateException("Profile engine ${config.name} has been stopped")
            }
            try {
                deferred.await()
            } catch (e: CancellationException) {
                if (stopped) throw IllegalStateException("Profile engine ${config.name} has been stopped", e)
                throw e
            } finally {
                synchronized(sideEffectLock) { activeSideEffects -= deferred }
            }
        }
    }

    @Volatile
    private var historyStoreClosed: Boolean = false

    suspend fun stop() {
        var closeFailure: Throwable? = null
        val newlyStopped = mutex.withLock {
            val stoppingNow = synchronized(sideEffectLock) {
                if (stopped) {
                    false
                } else {
                    stopped = true
                    convergenceSettlerJob?.cancel()
                    convergenceSettlerJob = null
                    pendingOutboundPublishes.clear()
                    pendingFrostNotifications.clear()
                    true
                }
            }
            engineScope.cancel()
            if (!historyStoreClosed) {
                try {
                    historyStore.close()
                    historyStoreClosed = true
                } catch (t: Throwable) {
                    closeFailure = t
                }
            }
            stoppingNow
        }
        if (newlyStopped) {
            // Cancel and join every in-flight publish / delivery side effect completely before returning
            // so a stopped engine can never publish or notify after stop() returns, even when a relay
            // connect/OK timeout exceeds a fixed wait window.
            while (true) {
                val inFlight = synchronized(sideEffectLock) { activeSideEffects.toList() }
                if (inFlight.isEmpty()) break
                inFlight.forEach { it.cancel() }
                inFlight.forEach { it.join() }
            }
            transport.removeSubscription(giftWrapSubscriptionId)
            transport.removeSubscription(groupsSubscriptionId)
            logger.i("Stopped profile engine ${config.name} (#$engineInstanceId)")
        }
        if (historyStoreClosed && synchronized(sideEffectLock) { activeSideEffects.isEmpty() }) {
            stateDirLock.close()
        }
        closeFailure?.let { throw it }
    }

    internal fun releaseStateLockForCrashTest() {
        runCatching {
            if (!historyStoreClosed) {
                historyStore.close()
                historyStoreClosed = true
            }
        }
        runCatching { stateDirLock.close() }
    }

    suspend fun publishEvents(events: List<Event>) {
        withActiveSideEffectOrDefault(Unit) {
            for (ev in events) {
                if (stopped) return@withActiveSideEffectOrDefault
                val accepted = transport.publish(ev, config.relays, signer = signer)
                if (accepted <= 0) {
                    logger.w("Startup publish of kind=${ev.kind} ${ev.id.take(8)}… was not accepted by any relay")
                }
            }
        }
        flushPendingPublishes()
        refreshOwnLeafCapabilities(awaitCatchUpAndStagger = true)
        flushPendingInboundDeliveries()
    }

    /**
     * Replays any persisted inbound chat / settled-approval deliveries that were durably recorded
     * before a previous engine stopped, while no matching subscriber was connected, or while
     * delivery failed, removing each entry only after [onInboundMessage] affirmatively reports
     * subscriber acceptance (returns `true`).
     */
    suspend fun flushPendingInboundDeliveries(): Int = withActiveSideEffectOrDefault(0) {
        inboundFlushMutex.withLock {
            val persisted = mutex.withLock {
                if (stopped) return@withLock emptyList()
                stateStore.purgeExpiredInboundDeliveries(TimeUtils.now())
                stateStore.pendingInboundDeliveries()
            }
            var deliveredCount = 0
            val deliveredBatch = mutableListOf<HexKey>()
            suspend fun commitDeliveredBatch() {
                if (deliveredBatch.isEmpty()) return
                val toRemove = deliveredBatch.toList()
                deliveredBatch.clear()
                mutex.withLock {
                    if (!stopped) stateStore.removePendingInboundDeliveries(toRemove)
                }
            }
            for (delivery in persisted) {
                if (stopped) break
                // Re-check disappearing-message expiry right before IPC emission so an entry
                // that expired while waiting on earlier subscriber ACKs is purged and never replayed (M5).
                if (delivery.approvalReply == null &&
                    delivery.expiresAt != null &&
                    delivery.expiresAt <= TimeUtils.now()
                ) {
                    deliveredBatch += delivery.eventId
                    if (deliveredBatch.size >= OUTBOX_COMMIT_BATCH_SIZE) {
                        commitDeliveredBatch()
                    }
                    continue
                }
                val accepted = onInboundMessage(delivery)
                if (!accepted) {
                    logger.d(
                        "Retaining pending inbound delivery ${delivery.eventId.take(8)}… " +
                            "until a matching subscriber accepts it",
                    )
                    break
                }
                deliveredBatch += delivery.eventId
                deliveredCount += 1
                // Commit settled approvals immediately and batch ordinary chat removals to avoid
                // rewriting inbound-delivery-state.json on every message during large drains.
                if (delivery.approvalReply != null || deliveredBatch.size >= OUTBOX_COMMIT_BATCH_SIZE) {
                    commitDeliveredBatch()
                }
            }
            commitDeliveredBatch()
            deliveredCount
        }
    }

    /**
     * Replays any persisted protocol events (chat, DKG/FROST rumors, signed FROST events, KeyPackages)
     * whose previous relay publication failed transiently, was ambiguous, or was interrupted before
     * relay acceptance. Updates remaining target relays strictly per relay so neither already-accepted
     * nor definitively rejecting relays are retried.
     */
    suspend fun flushPendingPublishes(): Int = withActiveSideEffectOrDefault(0) {
        val (acceptedEvents, resumedPublishes, resumedNotes) = outboundFlushMutex.withLock {
            val persisted = mutex.withLock {
                if (stopped) return@withLock emptyList()
                // Purge expired disappearing-message outbound recovery rows before replaying.
                stateStore.purgeExpiredOutboundHistory(TimeUtils.now())
                // Flush protocol/governance events ahead of ordinary chat during outage recovery.
                stateStore.pendingPublishes().sortedByDescending { stateStore.isEffectiveProtocolEvent(it) }
            }
            var accepted = 0
            for (item in persisted) {
                if (stopped) break
                val ev = parseEventQuietlyOrNull(item.eventJson)
                if (ev == null) {
                    mutex.withLock {
                        if (!stopped) {
                            item.approvalPrompt?.let { stateStore.removeUnsettledApprovalPrompt(it.promptEventId) }
                            stateStore.removePendingPublish(item.eventId)
                        }
                    }
                    continue
                }
                if ((ev.kind == KeyPackageEvent.KIND || ev.kind == BridgePrReviewAttestation.KIND) &&
                    !ev.pubKey.equals(pubkeyHex, ignoreCase = true)
                ) {
                    logger.w(
                        "Dropping queued kind=${ev.kind} event ${item.eventId.take(8)}…: " +
                            "author ${ev.pubKey.take(8)}… does not match current profile identity ${pubkeyHex.take(8)}…",
                    )
                    mutex.withLock { if (!stopped) stateStore.removePendingPublish(item.eventId) }
                    continue
                }
                if (ev.kind == GiftWrapEvent.KIND) {
                    val recipient = ev.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.lowercase()
                    if (recipient != null && recipient != pubkeyHex && recipient !in config.allowedUsersHex) {
                        logger.w(
                            "Dropping queued NIP-17 gift wrap ${item.eventId.take(8)}…: " +
                                "recipient ${recipient.take(8)}… is no longer allowlisted",
                        )
                        mutex.withLock { if (!stopped) stateStore.removePendingPublish(item.eventId) }
                        continue
                    }
                }
                val isLegacyUnclassifiedGroupEvent =
                    ev.kind == GroupEvent.KIND &&
                        item.outboundSchemaVersion < StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED
                val isCeremonyCapableRow = ev.kind == GiftWrapEvent.KIND ||
                    ev.kind in BridgeFrostProtocol.PUBLIC_PUBLISH_KINDS ||
                    (ev.kind == GroupEvent.KIND && (item.isProtocolEvent || isLegacyUnclassifiedGroupEvent))
                if (item.ceremonyDkgSessionId != null || item.ceremonyFrostSessionId != null) {
                    val ceremonyViolation = mutex.withLock {
                        if (stopped) {
                            "stopped"
                        } else {
                            item.ceremonyDkgSessionId?.let { frostEngine.dkgSessionAuthorizationError(it) }
                                ?: item.ceremonyFrostSessionId?.let { frostEngine.frostSessionAuthorizationError(it) }
                        }
                    }
                    if (ceremonyViolation != null) {
                        if (!stopped) {
                            logger.w(
                                "Dropping queued ceremony event ${item.eventId.take(8)}… (kind=${ev.kind}): " +
                                    ceremonyViolation,
                            )
                            mutex.withLock { if (!stopped) stateStore.removePendingPublish(item.eventId) }
                        }
                        continue
                    }
                } else if (isCeremonyCapableRow) {
                    // Fail closed on legacy unbound ceremony-capable protocol rows (MARMOT
                    // ceremony ciphertexts — including pre-`is_protocol_event` kind:445 rows
                    // lacking `outbound_schema_version >= 2` — NIP-17 wraps, and public FROST
                    // outputs) because session-wide identity/host-key/coordinator/participant
                    // authorization cannot be proven without an explicit persisted ceremony binding.
                    logger.w(
                        "Dropping unbound legacy ceremony-capable event ${item.eventId.take(8)}… " +
                            "(kind=${ev.kind}, protocol=${item.isProtocolEvent}, " +
                            "schema=${item.outboundSchemaVersion}): missing ceremony session binding",
                    )
                    mutex.withLock {
                        if (!stopped) {
                            if (item.approvalPrompt != null) {
                                stateStore.removeUnsettledApprovalPrompt(item.approvalPrompt.promptEventId)
                            }
                            stateStore.removePendingPublish(item.eventId)
                        }
                    }
                    continue
                }
                if (ev.kind == BridgePrReviewAttestation.KIND &&
                    !BridgePrReviewAttestation.isAuthorizedForReplay(ev, config.prReviewAllowedRepos)
                ) {
                    logger.w(
                        "Dropping queued kind:31981 PR review ${item.eventId.take(8)}…: " +
                            "repository is no longer authorized in pr_review_allowed_repos",
                    )
                    mutex.withLock { if (!stopped) stateStore.removePendingPublish(item.eventId) }
                    continue
                }
                val relays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                    requestedRelays = item.relays,
                    fallbackRelays = config.relays,
                    maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                )
                if (relays.isEmpty()) {
                    logger.w(
                        "Skipping deferred publish ${item.eventId.take(8)}… (kind=${ev.kind}): " +
                            "all requested target relays were rejected by relay URL policy",
                    )
                    continue
                }
                // Reconcile any embedded approval prompt BEFORE publishing/removing the outbox row
                // so a prior prompt-write failure can never publish a dangling approval prompt or
                // destroy its only recovery copy during an in-process flush.
                if (item.approvalPrompt != null) {
                    val promptReady = try {
                        mutex.withLock {
                            if (stopped) {
                                false
                            } else {
                                stateStore.ensureApprovalPromptPersisted(item.approvalPrompt)
                                true
                            }
                        }
                    } catch (err: Throwable) {
                        logger.w(
                            "Deferring replay of approval event ${item.eventId.take(8)}…: " +
                                "failed to persist live approval prompt (${err.message})",
                        )
                        false
                    }
                    if (!promptReady) continue
                }
                val outcome = transport.publishWithOutcome(ev, relays, signer = signer)
                val remaining = resolveRemainingRetryRelays(relays, outcome, retainOnOpaqueZero = true)
                var historyRecordFailed = false
                mutex.withLock {
                    if (!stopped) {
                        // Persist history BEFORE removing/updating the outbox row so a crash or
                        // history I/O failure retains the outbox recovery copy for the next retry
                        // (`historyStore.record` is idempotent by event_id).
                        if (outcome.acceptedCount > 0 && item.historyMessage != null) {
                            val activeRoomIds = stateStore.allRooms().mapTo(HashSet()) { it.roomId }
                            try {
                                historyStore.record(
                                    message = item.historyMessage,
                                    activeRoomIds = activeRoomIds,
                                    nowEpochSec = TimeUtils.now(),
                                )
                            } catch (err: Throwable) {
                                historyRecordFailed = true
                                logger.w(
                                    "Retaining outbox row ${item.eventId.take(8)}… after history persistence failure " +
                                        "(${err::class.simpleName ?: "Exception"})",
                                )
                            }
                        }
                        if (!historyRecordFailed) {
                            if (outcome.acceptedCount <= 0 && remaining.isEmpty() && item.approvalPrompt != null) {
                                stateStore.removeUnsettledApprovalPrompt(item.approvalPrompt.promptEventId)
                            }
                            stateStore.updatePendingPublishRelays(item.eventId, remaining)
                            stateStore.purgeExpiredOutboundHistory(TimeUtils.now())
                        }
                    }
                }
                if (historyRecordFailed) {
                    continue
                }
                if (outcome.acceptedCount > 0) {
                    accepted += 1
                } else if (remaining.isNotEmpty()) {
                    logger.w(
                        "Deferred durable publish ${item.eventId.take(8)}… (kind=${ev.kind}) " +
                            "still pending on ${remaining.size} relay(s)",
                    )
                } else {
                    logger.w(
                        "Deferred durable publish ${item.eventId.take(8)}… (kind=${ev.kind}) " +
                            "was definitively rejected by all target relays; removed from outbox",
                    )
                }
            }
            // Resume any deferred DKG/FROST ceremonies after EVERY completed flush pass whenever
            // protocol outbox capacity is available — including empty-outbox restarts and
            // rejection-only drains where accepted == 0.
            val (nextPublishes, nextNotes) = if (!stopped) {
                mutex.withLock {
                    if (stopped || stateStore.pendingProtocolPublishCount() >= maxPendingOutboundProtocol) {
                        emptyList<Pair<Event, List<String>>>() to emptyList<BridgeFrostNotification>()
                    } else {
                        ensureRestoredLocked()
                        frostEngine.resumePendingCeremonies()
                        drainOutboundPublishesLocked() to drainFrostNotificationsLocked()
                    }
                }
            } else {
                emptyList<Pair<Event, List<String>>>() to emptyList<BridgeFrostNotification>()
            }
            Triple(accepted, nextPublishes, nextNotes)
        }
        if (resumedPublishes.isNotEmpty() || resumedNotes.isNotEmpty()) {
            flushSideEffects(resumedPublishes, resumedNotes)
        }
        acceptedEvents
    }

    suspend fun start(): BridgeProfileStatus {
        val (status, toPublish) = prepareStart()
        publishEvents(toPublish)
        return status
    }

    suspend fun status(): BridgeProfileStatus = mutex.withLock {
        ensureRestoredLocked()
        statusLocked()
    }

    suspend fun listRooms(localNamesByPubkey: Map<HexKey, String> = emptyMap()): List<BridgeRoomDirectoryEntry> =
        mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val normalizedNames = localNamesByPubkey.entries.associate { (k, v) -> k.lowercase() to v }
            stateStore.allRooms().mapNotNull { mapping ->
                val group = groupManager.getGroup(mapping.routingId) ?: return@mapNotNull null
                val memberPubkeys = group.members()
                    .mapNotNull { group.memberIdentityHex(it.first)?.lowercase() }
                    .distinct()
                    .sorted()
                BridgeRoomDirectoryEntry(
                    roomId = mapping.roomId,
                    routingId = mapping.routingId,
                    name = group.roomName(),
                    description = group.roomDescription(),
                    isDm = mapping.isDm,
                    epoch = group.epoch,
                    governed = GovernanceGate.isGoverned(group),
                    relays = mapping.relays,
                    memberCount = memberPubkeys.size,
                    members = memberPubkeys.map { pk ->
                        BridgeRoomMemberInfo(
                            pubkey = pk,
                            name = normalizedNames[pk] ?: if (pk == pubkeyHex) config.name else null,
                        )
                    },
                )
            }
        }

    suspend fun listMessages(
        roomId: HexKey,
        threadRootEventId: HexKey? = null,
        since: Long? = null,
        limit: Int = BridgeMessageHistoryStore.DEFAULT_QUERY_LIMIT,
        includeNotices: Boolean = true,
    ): BridgeMessageHistoryQueryResult = mutex.withLock {
        check(!stopped) { "Profile engine ${config.name} has been stopped" }
        ensureRestoredLocked()
        val normalizedRoomId = normalizeHex64OrNull(roomId)
            ?: throw IllegalArgumentException("room_id must be a 64-char hex room ID")
        val mapping = stateStore.roomByRoomId(normalizedRoomId)
            ?: throw IllegalArgumentException("Profile ${config.name} has not joined room $normalizedRoomId")
        val normalizedThreadRoot = threadRootEventId?.takeIf { it.isNotBlank() }?.let { raw ->
            normalizeHex64OrNull(raw)
                ?: throw IllegalArgumentException("thread_root_event_id must be a 64-char hex event ID")
        }
        historyStore.query(
            roomId = mapping.roomId,
            threadRootEventId = normalizedThreadRoot,
            since = since,
            limit = limit,
            includeNotices = includeNotices,
        )
    }

    suspend fun publishPrReview(request: BridgePrReviewRequest): BridgePublishedPrReview = withActiveSideEffectOrThrow {
        val (signedEvent, dTag, targetRelays) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val now = TimeUtils.now()
            val (template, builtDTag) = BridgePrReviewAttestation.buildEventTemplate(
                reviewerName = config.name,
                allowedRepos = config.prReviewAllowedRepos,
                request = request,
                createdAt = now,
            )
            val resolvedRelays = if (request.relays.isNotEmpty()) {
                BridgeRelayUrlPolicy.sanitizeRelayUrls(
                    rawRelays = request.relays,
                    maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                )
            } else {
                BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                    requestedRelays = emptyList(),
                    fallbackRelays = config.relays,
                    maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                )
            }
            if (resolvedRelays.isEmpty()) {
                throw IllegalArgumentException("All requested relays were rejected by relay URL policy")
            }
            val pendingProtocol = stateStore.pendingProtocolPublishCount()
            if (pendingProtocol >= maxPendingOutboundProtocol) {
                throw BridgeOutboundOutboxFullException(
                    "Pending outbound protocol outbox at capacity " +
                        "(pending=$pendingProtocol, limit=$maxPendingOutboundProtocol); " +
                        "drain pending publishes before publishing PR review attestations",
                )
            }
            val signed: Event = signer.sign(template)
            stateStore.enqueuePendingPublish(
                StoredOutboundPublish(
                    eventId = signed.id,
                    eventJson = signed.toJson(),
                    relays = resolvedRelays,
                    isProtocolEvent = true,
                    outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                ),
            )
            Triple(signed, builtDTag, resolvedRelays)
        }
        val publishInvoked = AtomicBoolean(false)
        val outcome = try {
            currentCoroutineContext().ensureActive()
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            publishInvoked.set(true)
            transport.publishWithOutcome(signedEvent, targetRelays, signer = signer)
        } catch (err: Throwable) {
            if (!publishInvoked.get()) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (!stopped) {
                            stateStore.removePendingPublish(signedEvent.id)
                        }
                    }
                }
            }
            throw err
        }
        val remainingRelays = resolveRemainingRetryRelays(targetRelays, outcome, retainOnOpaqueZero = false)
        mutex.withLock {
            if (!stopped) stateStore.updatePendingPublishRelays(signedEvent.id, remainingRelays)
        }
        if (outcome.acceptedCount <= 0) {
            if (remainingRelays.isNotEmpty()) {
                if (outcome.timedOutCount > 0) {
                    throw IllegalStateException(
                        "Relay publish timed out waiting for OK for PR review ${signedEvent.id.take(8)}… " +
                            "(ok-timeout; queued for idempotent retry)",
                    )
                }
                val detail = outcome.failureReasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
                val suffix = if (detail != null) "; $detail" else ""
                throw IllegalStateException(
                    "Relay publish delivery ambiguous or unreachable for PR review ${signedEvent.id.take(8)}… " +
                        "(queued for idempotent retry$suffix)",
                )
            }
            val detail = outcome.failureReasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
            throw IllegalStateException(
                if (detail != null) {
                    "Relay rejected or did not accept PR review ${signedEvent.id.take(8)}… ($detail)"
                } else {
                    "Relay rejected or did not accept PR review ${signedEvent.id.take(8)}…"
                },
            )
        }
        if (remainingRelays.isNotEmpty()) {
            logger.w(
                "PR review ${signedEvent.id.take(8)}… accepted by ${outcome.acceptedCount} relay(s); " +
                    "retained in durable outbox for ${remainingRelays.size} remaining relay(s)",
            )
        }
        BridgePublishedPrReview(
            signedEvent = signedEvent,
            dTag = dTag,
            acceptedRelays = outcome.acceptedCount,
            queuedRetryRelays = remainingRelays.size,
        )
    }

    private suspend fun ensureRestoredLocked() {
        if (restored) return
        groupManager.restoreAll()
        groupManager.activeGroupIds().forEach { routingId ->
            inbound.trackGroup(routingId)
        }
        if (inbound.openConvergencePasses().isNotEmpty()) {
            scheduleConvergenceSettlerLocked()
        }
        restored = true
    }

    private fun statusLocked(): BridgeProfileStatus {
        val rooms = stateStore.allRooms().mapNotNull { mapping ->
            val group = groupManager.getGroup(mapping.routingId) ?: return@mapNotNull null
            BridgeJoinedRoomStatus(
                roomId = mapping.roomId,
                routingId = mapping.routingId,
                epoch = group.epoch,
                governed = GovernanceGate.isGoverned(group),
                members = group.members().size,
            )
        }
        return BridgeProfileStatus(
            profile = config.name,
            pubkey = pubkeyHex,
            connectedRelays = transport.connectedRelayCount(),
            keyPackageValid = stateStore.activeBundle()?.matchesOwner(pubkeyHex) == true,
            joinedRooms = rooms,
        )
    }

    private suspend fun buildProfileMetadataEventsLocked(): List<Event> {
        val now = TimeUtils.now()
        val metadataContent = buildJsonObject {
            put("name", config.name)
            put("display_name", config.name)
        }.toString()
        val metadataEvent = signer.sign(
            EventTemplate<Event>(
                createdAt = now,
                kind = MetadataEvent.KIND,
                tags = emptyArray(),
                content = metadataContent,
            )
        )

        val relayListTags = config.relays.map { arrayOf("r", it) }.toTypedArray()
        val relayListEvent = signer.sign(
            EventTemplate<Event>(
                createdAt = now,
                kind = AdvertisedRelayListEvent.KIND,
                tags = relayListTags,
                content = "",
            )
        )

        val dmRelayTags = config.relays.map { arrayOf("relay", it) }.toTypedArray()
        val dmRelayListEvent = signer.sign(
            EventTemplate<Event>(
                createdAt = now,
                kind = DmRelayListEvent.KIND,
                tags = dmRelayTags,
                content = "",
            )
        )

        val kpRelayListEvent = signer.sign(
            EventTemplate<Event>(
                createdAt = now,
                kind = KeyPackageRelayListEvent.KIND,
                tags = dmRelayTags,
                content = "",
            )
        )
        return listOf(metadataEvent, relayListEvent, dmRelayListEvent, kpRelayListEvent)
    }

    private data class PlannedLeafRefreshPublish(
        val mapping: StoredRoomMapping,
        val relays: List<String>,
        val outerEvent: Event,
        val pending: StoredPendingLeafRefresh,
    )

    private suspend fun settlePendingLeafRefreshLocked(
        routingId: HexKey,
        pending: StoredPendingLeafRefresh,
    ): Boolean {
        val priorState = runCatching { MlsGroupState.decodeTls(pending.priorStateHex.hexToByteArray()) }.getOrNull()
        val pendingState = runCatching { MlsGroupState.decodeTls(pending.pendingStateHex.hexToByteArray()) }.getOrNull()
        val framedCommitBytes = runCatching { pending.framedCommitHex.hexToByteArray() }.getOrNull()
        if (priorState == null || pendingState == null || framedCommitBytes == null) {
            logger.w("Removing corrupt pending leaf refresh record for ${routingId.take(8)}…")
            stateStore.removePendingLeafRefresh(routingId)
            return false
        }
        val liveState = groupManager.getGroup(routingId)?.saveState()
        if (liveState != null &&
            liveState.groupContext.toTlsBytes().contentEquals(pendingState.groupContext.toTlsBytes())
        ) {
            inbound.recordLocalCommit(routingId, framedCommitBytes, pending.sourceEpoch, priorState)
            stateStore.removePendingLeafRefresh(routingId)
            return true
        }
        val installed = groupManager.installStateIfAt(routingId, priorState, pendingState)
        if (installed) {
            stateStore.save(routingId, pendingState.encodeTls())
            inbound.recordLocalCommit(routingId, framedCommitBytes, pending.sourceEpoch, priorState)
        } else {
            inbound.offerOwnCommit(routingId, framedCommitBytes, pending.sourceEpoch, pendingState)
            groupManager.readGroup(routingId) { it.saveState().encodeTls() }?.let { stateStore.save(routingId, it) }
        }
        stateStore.removePendingLeafRefresh(routingId)
        return installed
    }

    /**
     * Upgrades this profile's own MLS leaf in any joined current-profile room whose leaf lacks
     * required components in [GIZA_ORDINARY_SUPPORTED_COMPONENTS] (e.g., `0x800d`).
     *
     * Governed rooms wrap the exempt `stageLeafRefresh` commit in an [OwnCommitEvent] (`kind:30371`)
     * verified with [GovernanceGate.admit]; ungoverned rooms publish a bare `GroupEvent` commit.
     * Crash-atomic: persists [StoredPendingLeafRefresh] (including exact `outerEventJson`) plus any
     * bumped sender ratchet before publishing, and settles via `installStateIfAt` / `offerOwnCommit`
     * on relay acceptance or fast echo without ever double-committing on the same epoch.
     */
    private suspend fun settleDueConvergenceLocked(): List<ConvergenceResolution> {
        val resolutions = inbound.settleDueConvergence()
        for (resolution in resolutions) {
            groupManager.readGroup(resolution.groupId) { it.saveState().encodeTls() }
                ?.let { stateStore.save(resolution.groupId, it) }
        }
        return resolutions
    }

    private fun scheduleConvergenceSettlerLocked() {
        if (stopped) return
        synchronized(sideEffectLock) {
            if (stopped || convergenceSettlerJob?.isActive == true) return
            convergenceSettlerJob = engineScope.launch {
                try {
                    while (!stopped) {
                        delay(convergenceSettlePollMsForTest.coerceAtLeast(1L))
                        val keepGoing = mutex.withLock {
                            if (stopped) return@withLock false
                            settleDueConvergenceLocked()
                            inbound.openConvergencePasses().isNotEmpty()
                        }
                        if (!keepGoing) break
                    }
                } catch (_: CancellationException) {
                    // Normal shutdown cancellation.
                } finally {
                    synchronized(sideEffectLock) {
                        convergenceSettlerJob = null
                    }
                }
            }
        }
    }

    internal suspend fun settleConvergenceNowForTest(routingId: HexKey): ConvergenceResolution? =
        mutex.withLock {
            if (stopped) return@withLock null
            ensureRestoredLocked()
            val resolution = inbound.resolveConvergence(routingId.lowercase())
            if (resolution != null) {
                groupManager.readGroup(resolution.groupId) { it.saveState().encodeTls() }
                    ?.let { stateStore.save(resolution.groupId, it) }
            }
            resolution
        }

    private suspend fun admitGovernedEnvelopeLocked(
        routingId: HexKey,
        roomId: HexKey,
        currentGroup: MlsGroup,
        envelope: Event,
    ): Result<GroupEvent> {
        val liveResult = GovernanceGate.admit(currentGroup, roomId, envelope)
        if (liveResult.isSuccess) return liveResult

        val targetEpoch = GovernanceEvents.epochOf(envelope)
        if (targetEpoch != null && targetEpoch < currentGroup.epoch) {
            val windowBytes = groupManager.loadConvergenceWindow(routingId)
            val matchingStates = windowBytes?.let { retainedConvergenceStates(it) }
                .orEmpty()
                .filter { it.groupContext.epoch == targetEpoch }
            val retainedResult = matchingStates.firstNotNullOfOrNull { state ->
                val parentGroup = runCatching { MlsGroup.restore(state, MarmotGroupPolicy) }.getOrNull()
                    ?: return@firstNotNullOfOrNull null
                if (!GovernanceGate.isGoverned(parentGroup)) return@firstNotNullOfOrNull null
                GovernanceGate.admit(parentGroup, roomId, envelope).takeIf { it.isSuccess }
            }
            if (retainedResult != null) return retainedResult
        }
        return liveResult
    }

    private fun retainedConvergenceStates(bytes: ByteArray): List<MlsGroupState> = runCatching {
        val reader = TlsReader(bytes)
        val version = reader.readUint8()
        if (version !in 1..4) return@runCatching emptyList()
        val stateCount = reader.readUint16()
        List(stateCount) { MlsGroupState.decodeTls(reader.readOpaqueVarInt()) }
    }.getOrDefault(emptyList())

    internal fun leafRefreshStaggerDelayMs(pubkey: HexKey = pubkeyHex): Long {
        val slot = (sha256Hex(pubkey.lowercase()).take(8).toLong(16) % LEAF_REFRESH_STAGGER_SLOTS)
        return slot * leafRefreshStaggerSlotMs.coerceAtLeast(0L)
    }

    suspend fun refreshOwnLeafCapabilities(awaitCatchUpAndStagger: Boolean = false): Int = withActiveSideEffectOrDefault(0) {
        leafRefreshMutex.withLock {
            if (awaitCatchUpAndStagger) {
                val (needsRefresh, hasPendingRefresh) = mutex.withLock {
                    if (stopped) return@withLock false to false
                    ensureRestoredLocked()
                    var pending = false
                    var missing = false
                    for (mapping in stateStore.allRooms()) {
                        if (stateStore.pendingLeafRefresh(mapping.routingId) != null) {
                            pending = true
                        }
                        val group = groupManager.getGroup(mapping.routingId) ?: continue
                        val isMember = group.members().any {
                            it.first == group.leafIndex &&
                                group.memberIdentityHex(it.first)?.equals(pubkeyHex, ignoreCase = true) == true
                        }
                        if (!isMember) continue
                        val gs = group.currentGroupState()
                        if (!gs.isCurrentProfile || gs.isDisbanded) continue
                        if (groupManager.ownLeafMissingComponents(mapping.routingId).isNotEmpty()) {
                            missing = true
                        }
                    }
                    (pending || missing) to pending
                }
                if (!needsRefresh) return@withLock 0
                transport.awaitSubscriptionCatchUp(groupsSubscriptionId, leafRefreshCatchUpTimeoutMs)
                if (!hasPendingRefresh) {
                    val staggerMs = leafRefreshStaggerDelayMs()
                    if (staggerMs > 0L) {
                        delay(staggerMs)
                    }
                }
            }
            var totalRefreshed = 0
            for (pass in 0 until MAX_LEAF_REFRESH_PASSES) {
                if (stopped) break
                val planned = mutex.withLock {
                    if (stopped) return@withLock emptyList()
                    ensureRestoredLocked()
                    settleDueConvergenceLocked()
                    val batch = mutableListOf<PlannedLeafRefreshPublish>()
                    for (mapping in stateStore.allRooms()) {
                        if (stopped) break
                        val routingId = mapping.routingId
                        val group = groupManager.getGroup(routingId)
                        val targetRelays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                            requestedRelays = mapping.relays,
                            fallbackRelays = config.relays,
                            maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                        )
                        val existingPending = stateStore.pendingLeafRefresh(routingId)
                        if (existingPending != null) {
                            if (group == null) {
                                stateStore.removePendingLeafRefresh(routingId)
                                continue
                            }
                            if (group.epoch > existingPending.sourceEpoch) {
                                settlePendingLeafRefreshLocked(routingId, existingPending)
                            } else if (group.epoch < existingPending.sourceEpoch) {
                                stateStore.removePendingLeafRefresh(routingId)
                            } else {
                                val replayEvent = parseEventQuietlyOrNull(existingPending.outerEventJson)
                                if (replayEvent == null || targetRelays.isEmpty()) {
                                    if (replayEvent == null) {
                                        stateStore.removePendingLeafRefresh(routingId)
                                    }
                                    continue
                                }
                                batch += PlannedLeafRefreshPublish(
                                    mapping = mapping,
                                    relays = targetRelays,
                                    outerEvent = replayEvent,
                                    pending = existingPending,
                                )
                                continue
                            }
                        }
                        val liveGroup = groupManager.getGroup(routingId) ?: continue
                        val isMember = liveGroup.members().any {
                            it.first == liveGroup.leafIndex &&
                                liveGroup.memberIdentityHex(it.first)?.equals(pubkeyHex, ignoreCase = true) == true
                        }
                        if (!isMember) continue
                        val groupState = liveGroup.currentGroupState()
                        if (!groupState.isCurrentProfile || groupState.isDisbanded) continue
                        if (groupManager.ownLeafMissingComponents(routingId).isEmpty()) continue
                        if (!inbound.convergenceStatus(routingId).allowsOutboundWork) continue
                        if (targetRelays.isEmpty()) continue

                        val governed = GovernanceGate.isGoverned(liveGroup)
                        if (governed && liveGroup.saveState().pendingProposals.isNotEmpty()) {
                            logger.w(
                                "Skipping exempt leaf refresh for room ${mapping.roomId.take(8)}…: " +
                                    "pending proposal pool is non-empty",
                            )
                            continue
                        }
                        val sourceEpoch = liveGroup.epoch
                        val staged = try {
                            groupManager.stageLeafRefresh(routingId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.w(
                                "Skipping leaf refresh for room ${mapping.roomId.take(8)}…: ${t.message}",
                            )
                            continue
                        }
                        if (governed && !isValidExemptLeafRefresh(liveGroup, staged)) {
                            logger.w(
                                "Refusing local exempt leaf refresh for room ${mapping.roomId.take(8)}…: " +
                                    "staged commit failed exempt invariant validation",
                            )
                            continue
                        }
                        val commitEvent: GroupEvent = NostrSignerInternal(KeyPair()).sign(
                            GroupEvent.build(
                                encryptedContentBase64 = GroupEventEncryption.encrypt(
                                    staged.result.framedCommitBytes,
                                    staged.result.preCommitExporterSecret,
                                ),
                                nostrGroupId = routingId,
                            ),
                        )
                        val built = if (governed) {
                            val now = TimeUtils.now()
                            val ownTags = OwnCommitEvent.assembleTags(mapping.roomId, sourceEpoch)
                            val ownApp = MarmotAppEvent.build(
                                pubKey = pubkeyHex,
                                kind = OwnCommitEvent.KIND,
                                content = commitEvent.toJson(),
                                createdAt = now,
                                tags = ownTags,
                            )
                            stateStore.beginStagedOutboundRatchet()
                            try {
                                val outer = outbound.buildAppEvent(routingId, ownApp).signedEvent
                                val encodedGroup = groupManager.readGroup(routingId) { it.saveState().encodeTls() }
                                val pending = StoredPendingLeafRefresh(
                                    routingId = routingId,
                                    roomId = mapping.roomId,
                                    sourceEpoch = sourceEpoch,
                                    outerEventId = outer.id,
                                    outerEventJson = outer.toJson(),
                                    innerCommitEventId = commitEvent.id,
                                    framedCommitHex = staged.result.framedCommitBytes.toHexKey(),
                                    priorStateHex = staged.priorState.encodeTls().toHexKey(),
                                    pendingStateHex = staged.pendingState.encodeTls().toHexKey(),
                                )
                                stateStore.saveGroupStateAndPendingLeafRefresh(
                                    nostrGroupId = routingId,
                                    groupState = encodedGroup,
                                    pending = pending,
                                )
                                outer to pending
                            } finally {
                                stateStore.discardStagedOutboundRatchet()
                            }
                        } else {
                            val pending = StoredPendingLeafRefresh(
                                routingId = routingId,
                                roomId = mapping.roomId,
                                sourceEpoch = sourceEpoch,
                                outerEventId = commitEvent.id,
                                outerEventJson = commitEvent.toJson(),
                                innerCommitEventId = commitEvent.id,
                                framedCommitHex = staged.result.framedCommitBytes.toHexKey(),
                                priorStateHex = staged.priorState.encodeTls().toHexKey(),
                                pendingStateHex = staged.pendingState.encodeTls().toHexKey(),
                            )
                            stateStore.saveGroupStateAndPendingLeafRefresh(
                                nostrGroupId = routingId,
                                groupState = null,
                                pending = pending,
                            )
                            commitEvent to pending
                        }
                        batch += PlannedLeafRefreshPublish(
                            mapping = mapping,
                            relays = targetRelays,
                            outerEvent = built.first,
                            pending = built.second,
                        )
                    }
                    batch
                }
                if (planned.isEmpty()) break

                var shouldRetryPass = false
                for (item in planned) {
                    if (stopped) break
                    beforeLeafRefreshPublishForTest?.invoke(item.pending)
                    val outcome = transport.publishWithOutcome(item.outerEvent, item.relays, signer = signer)
                    mutex.withLock {
                        if (stopped) return@withLock
                        val currentPending = stateStore.pendingLeafRefresh(item.mapping.routingId)
                        if (currentPending == null || currentPending.outerEventId != item.pending.outerEventId) {
                            totalRefreshed += 1
                            return@withLock
                        }
                        if (outcome.acceptedCount > 0) {
                            val installed = settlePendingLeafRefreshLocked(item.mapping.routingId, item.pending)
                            if (installed) {
                                totalRefreshed += 1
                            } else if (groupManager.ownLeafMissingComponents(item.mapping.routingId).isNotEmpty()) {
                                shouldRetryPass = true
                            }
                            logger.i(
                                "Published exempt leaf capability refresh ${item.outerEvent.id.take(8)}… " +
                                    "for room ${item.mapping.roomId.take(8)}… (installed=$installed)",
                            )
                        } else {
                            val remaining = resolveRemainingRetryRelays(
                                attemptedRelays = item.relays,
                                outcome = outcome,
                                retainOnOpaqueZero = true,
                            )
                            if (remaining.isEmpty()) {
                                logger.w(
                                    "Leaf capability refresh ${item.outerEvent.id.take(8)}… for room " +
                                        "${item.mapping.roomId.take(8)}… definitively rejected; clearing pending record",
                                )
                                stateStore.removePendingLeafRefresh(item.mapping.routingId)
                            } else {
                                logger.w(
                                    "Retaining pending leaf capability refresh ${item.outerEvent.id.take(8)}… " +
                                        "for room ${item.mapping.roomId.take(8)}… until echo or reconnect",
                                )
                            }
                        }
                    }
                }
                if (!shouldRetryPass) break
                if (pass + 1 < MAX_LEAF_REFRESH_PASSES) {
                    delay(leafRefreshRetryDelayMs)
                }
            }
            totalRefreshed
        }
    }

    /**
     * Ensures this agent has an unconsumed current-profile `kind:30443` KeyPackage published
     * on its configured relays. Returns the signed `KeyPackageEvent` if newly published.
     */
    suspend fun ensureActiveKeyPackage(forceRotate: Boolean = false): KeyPackageEvent? = withActiveSideEffectOrThrow {
        val (newlyCreated, toPublish) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val pair = ensureActiveKeyPackagePairLocked(forceRotate = forceRotate)
            pair
        }
        if (toPublish != null) {
            currentCoroutineContext().ensureActive()
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            transport.publish(toPublish, config.relays, signer = signer)
        }
        newlyCreated
    }

    private suspend fun ensureActiveKeyPackageEventLocked(forceRotate: Boolean = false): Event? =
        ensureActiveKeyPackagePairLocked(forceRotate = forceRotate).second

    private suspend fun ensureActiveKeyPackageLocked(forceRotate: Boolean = false): KeyPackageEvent? {
        val (newlyCreated, toPublish) = ensureActiveKeyPackagePairLocked(forceRotate = forceRotate)
        if (toPublish != null) {
            enqueueDurablePublishesLocked(listOf(toPublish), config.relays, isProtocolEvent = true)
        }
        return newlyCreated
    }

    private suspend fun ensureActiveKeyPackagePairLocked(forceRotate: Boolean = false): Pair<KeyPackageEvent?, Event?> {
        val removedMismatched = stateStore.removeMismatchedBundles(pubkeyHex)
        if (removedMismatched > 0) {
            logger.w(
                "Removed $removedMismatched persisted KeyPackage bundle(s) whose author or MLS identity " +
                    "did not match current profile pubkey ${pubkeyHex.take(8)}…",
            )
        }
        val existing = if (!forceRotate) stateStore.activeBundle() else null
        if (existing != null && existing.signedEventJson != null && existing.matchesOwner(pubkeyHex)) {
            val existingEvent = parseEventQuietlyOrNull(existing.signedEventJson)
            if (existingEvent != null &&
                existingEvent.kind == KeyPackageEvent.KIND &&
                existingEvent.pubKey.equals(pubkeyHex, ignoreCase = true) &&
                existingEvent.verify()
            ) {
                if (hasRequiredOrdinaryComponents(existing.keyPackageTlsHex)) {
                    logger.i("Queued active KeyPackage ${existingEvent.id.take(8)}… (slot ${existing.dTag}) for publish")
                    return null to existingEvent
                }
                logger.i(
                    "Rotating active KeyPackage ${existingEvent.id.take(8)}… (slot ${existing.dTag}): " +
                        "missing required ordinary component(s) $GIZA_ORDINARY_SUPPORTED_COMPONENTS",
                )
            }
        }
        val now = TimeUtils.now()
        val bundle = CurrentProfileGroupFactory.createKeyPackage(
            signer = signer,
            supportedComponents = GIZA_ORDINARY_SUPPORTED_COMPONENTS,
        )
        val dTag = stateStore.allBundles().lastOrNull { it.matchesOwner(pubkeyHex) }?.dTag
            ?: KeyPackageUtils.generateRandomDTag()
        val latestSlotCreatedAt = stateStore.allBundles()
            .filter { it.matchesOwner(pubkeyHex) && it.dTag == dTag }
            .maxOfOrNull { it.createdAt }
        val createdAt = latestSlotCreatedAt?.let { maxOf(now, it + 1L) } ?: now
        val template = KeyPackageEvent.buildCurrentProfileFrom(
            keyPackage = bundle.keyPackage,
            dTagSlot = dTag,
            clientName = "giza-hermes-bridge",
            createdAt = createdAt,
        )
        val signedEvent: KeyPackageEvent = signer.sign(template)
        stateStore.saveBundle(
            StoredKeyPackageBundle(
                eventId = signedEvent.id,
                dTag = dTag,
                keyPackageTlsHex = bundle.keyPackage.toTlsBytes().toHexKey(),
                initPrivateKeyHex = bundle.initPrivateKey.toHexKey(),
                encryptionPrivateKeyHex = bundle.encryptionPrivateKey.toHexKey(),
                signaturePrivateKeyHex = bundle.signaturePrivateKey.toHexKey(),
                createdAt = createdAt,
                consumed = false,
                signedEventJson = signedEvent.toJson(),
                ownerPubkey = pubkeyHex,
            )
        )
        logger.i("Created current-profile KeyPackage ${signedEvent.id.take(8)}… (slot $dTag)")
        return signedEvent to signedEvent
    }

    private suspend fun refreshSubscriptionsLocked() {
        val rawRelays = LinkedHashSet<String>().apply {
            addAll(config.relays)
            stateStore.allRooms().forEach { addAll(it.relays) }
        }
        val allRelays = BridgeRelayUrlPolicy.sanitizeRelayUrls(
            rawRelays = rawRelays,
            maxCount = BridgeRelayUrlPolicy.MAX_SUBSCRIPTION_RELAYS,
        )
        if (allRelays.isEmpty()) {
            logger.w("Skipping subscription refresh for ${config.name}: no relay URLs permitted by policy")
            return
        }
        // Keep restricted kind:1059 gift wraps in their own REQ so NIP-42 relays (e.g. wok)
        // always trigger AUTH challenges instead of silently dropping kind:1059 inside a
        // mixed REQ alongside unrestricted kind:445 filters.
        transport.updateSubscription(
            subscriptionId = giftWrapSubscriptionId,
            relays = allRelays,
            filters = listOf(
                BridgeSubscriptionFilter(kinds = listOf(GiftWrapEvent.KIND), pTags = listOf(pubkeyHex)),
            ),
            signer = signer,
            onReconnect = {
                flushPendingPublishes()
                refreshOwnLeafCapabilities(awaitCatchUpAndStagger = true)
            },
        ) { event ->
            handleRelayEvent(event)
        }
        val routingIds = stateStore.allRooms().map { it.routingId }.distinct()
        if (routingIds.isNotEmpty()) {
            transport.updateSubscription(
                subscriptionId = groupsSubscriptionId,
                relays = allRelays,
                filters = listOf(
                    BridgeSubscriptionFilter(kinds = listOf(GroupEvent.KIND), hTags = routingIds),
                ),
                signer = signer,
            ) { event ->
                handleRelayEvent(event)
            }
        }
    }

    suspend fun handleRelayEvent(event: Event) {
        if (stopped) return
        when (event.kind) {
            GiftWrapEvent.KIND -> handleGiftWrap(event)
            GroupEvent.KIND -> {
                val groupEvent = event as? GroupEvent ?: GroupEvent(
                    id = event.id,
                    pubKey = event.pubKey,
                    createdAt = event.createdAt,
                    tags = event.tags,
                    content = event.content,
                    sig = event.sig,
                )
                handleGroupEvent(groupEvent, authorized = false)
            }
        }
    }

    /**
     * Unwraps a NIP-59 gift wrap (`kind:1059 -> kind:13 -> rumor`), dispatching:
     * - `kind:444` Marmot Welcomes (gated on `allowedUsersHex` + `allowedGroupsHex`),
     * - `30310..30316` ChillDKG ritual rumors (gated on allowlisted coordinator / active participants),
     * - `30320..30325, 30330` FROST signing rumors (for ceremonies held by this profile).
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun handleGiftWrap(wrapEvent: Event): StoredRoomMapping? {
        if (stopped) return null
        val (mapping, toPublish, notes) = mutex.withLock {
            if (stopped) return null
            ensureRestoredLocked()
            val joined = processGiftWrapLocked(wrapEvent)
            Triple(joined, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        return mapping
    }

    private fun isKnownFrostPeerLocked(pubkey: HexKey): Boolean {
        val lower = pubkey.lowercase()
        return lower in config.allowedUsersHex || lower == pubkeyHex
    }

    private fun markGiftWrapProcessedLocked(wrapEvent: Event, seal: Event? = null, rumor: Event? = null) {
        stateStore.markEventProcessed(wrapEvent.id)
        seal?.let { stateStore.markEventProcessed(it.id) }
        rumor?.let { stateStore.markEventProcessed(it.id) }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun processGiftWrapLocked(wrapEvent: Event): StoredRoomMapping? {
        if (wrapEvent.kind != GiftWrapEvent.KIND) return null
        if (!wrapEvent.verify()) {
            logger.w("Dropping gift wrap with invalid outer signature ${wrapEvent.id.take(8)}…")
            return null
        }
        val now = TimeUtils.now()
        if (!isNip40NotExpired(wrapEvent.tags, now)) {
            logger.w("Dropping expired or malformed-expiry gift wrap ${wrapEvent.id.take(8)}…")
            stateStore.markEventProcessed(wrapEvent.id)
            return null
        }
        if (stateStore.hasProcessedEvent(wrapEvent.id)) return null

        val sealJson = runCatching { signer.nip44Decrypt(wrapEvent.content, wrapEvent.pubKey) }.getOrNull()
            ?: return null
        val seal = parseEventQuietlyOrNull(sealJson) ?: return null
        if (seal.kind != SealEvent.KIND || !seal.verify()) {
            logger.w("Dropping gift wrap with invalid seal ${wrapEvent.id.take(8)}…")
            return null
        }
        if (stateStore.hasProcessedEvent(seal.id)) {
            stateStore.markEventProcessed(wrapEvent.id)
            return null
        }

        val senderPubkey = seal.pubKey.lowercase()
        val rumorJson = runCatching { signer.nip44Decrypt(seal.content, seal.pubKey) }.getOrNull()
            ?: return null
        val rumor = parseEventQuietlyOrNull(rumorJson) ?: return null
        if (!rumor.pubKey.equals(senderPubkey, ignoreCase = true)) {
            logger.w("Refusing gift wrap whose rumor pubkey disagrees with seal")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }
        if (stateStore.hasProcessedEvent(rumor.id)) {
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }
        if (!isNip40NotExpired(rumor.tags, now)) {
            logger.w("Dropping expired or malformed-expiry gift-wrapped rumor ${rumor.id.take(8)}… (kind=${rumor.kind})")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }

        if (BridgeFrostProtocol.isDkgKind(rumor.kind)) {
            if (!isProtocolRumorFresh(rumor, CEREMONY_EXPIRY_FLOOR_SECONDS, now)) {
                logger.w("Dropping stale NIP-17 DKG rumor ${rumor.id.take(8)}…")
                markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
                return null
            }
            if (!isKnownFrostPeerLocked(senderPubkey)) {
                logger.w("Refusing NIP-17 DKG rumor from unauthorized sender ${senderPubkey.take(8)}…")
                markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
                return null
            }
            val participants = BridgeFrostProtocol.parseParticipantsFromPTags(rumor).sorted()
            val nip17RoomId = participants.joinToString(":")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            frostEngine.handleDkgRumor(BridgeFrostTransportKind.NIP17, nip17RoomId, rumor)
            return null
        }

        if (BridgeFrostProtocol.isFrostKind(rumor.kind)) {
            if (!isProtocolRumorFresh(rumor, SIGNING_EXPIRY_FLOOR_SECONDS, now)) {
                logger.w("Dropping stale NIP-17 FROST rumor ${rumor.id.take(8)}…")
                markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
                return null
            }
            if (!isKnownFrostPeerLocked(senderPubkey)) {
                logger.w("Refusing NIP-17 FROST rumor from unauthorized sender ${senderPubkey.take(8)}…")
                markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
                return null
            }
            val participants = BridgeFrostProtocol.parseParticipantsFromPTags(rumor).sorted()
            val nip17RoomId = participants.joinToString(":")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            frostEngine.handleFrostRumor(BridgeFrostTransportKind.NIP17, nip17RoomId, rumor)
            return null
        }

        if (senderPubkey !in config.allowedUsersHex) {
            logger.w("Refusing Welcome from unauthorized inviter ${senderPubkey.take(8)}…")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }
        if (rumor.kind != WelcomeEvent.KIND) return null

        val welcomeEvent = WelcomeEvent(
            id = rumor.id,
            pubKey = rumor.pubKey,
            createdAt = rumor.createdAt,
            tags = rumor.tags,
            content = rumor.content,
            sig = "",
        )
        val welcomeBytes = runCatching { Base64.decode(welcomeEvent.welcomeBase64()) }.getOrNull()
            ?: return null

        val unconsumedBundles = stateStore.unconsumedBundles().filter { it.matchesOwner(pubkeyHex) }
        val matchedBundle = WelcomeBundleMatch.select(
            welcomeBytes = welcomeBytes,
            candidates = unconsumedBundles,
            keyPackageBytesOf = { it.keyPackageTlsHex.hexToByteArray() },
        ) ?: welcomeEvent.keyPackageEventId()?.let { refId ->
            unconsumedBundles.firstOrNull { it.eventId == refId }
        } ?: run {
            logger.w("No matching unconsumed KeyPackageBundle for Welcome ${welcomeEvent.id.take(8)}…")
            return null
        }

        val group = MlsGroup.processWelcome(
            welcomeBytes = welcomeBytes,
            bundle = KeyPackageBundle(
                keyPackage = KeyPackageUtils.decodeKeyPackage(matchedBundle.keyPackageTlsHex.hexToByteArray()),
                initPrivateKey = matchedBundle.initPrivateKeyHex.hexToByteArray(),
                encryptionPrivateKey = matchedBundle.encryptionPrivateKeyHex.hexToByteArray(),
                signaturePrivateKey = matchedBundle.signaturePrivateKeyHex.hexToByteArray(),
            ),
            policy = MarmotGroupPolicy,
        )

        val roomId = group.roomId().lowercase()
        val routingId = group.routingId().lowercase()
        if (stateStore.roomByRoutingId(routingId) != null ||
            groupManager.getGroup(routingId) != null ||
            stateStore.roomByRoomId(roomId) != null
        ) {
            logger.w("Refusing Welcome replay for already-active room ${roomId.take(8)}… (routing=${routingId.take(8)}…)")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }

        val isGoverned = GovernanceGate.isGoverned(group)
        val members = group.members().mapNotNull { group.memberIdentityHex(it.first)?.lowercase() }.toSet()
        val isDm = !isGoverned && members.size == 2 && members.contains(pubkeyHex) &&
            members.any { it != pubkeyHex && it in config.allowedUsersHex }

        val allowedByCompletedDkg = frostStore.findCompletedDkgForRoom(roomId) != null
        if (!isDm && roomId !in config.allowedGroupsHex && !allowedByCompletedDkg) {
            logger.w("Refusing Welcome into unallowlisted group ${roomId.take(8)}… (governed=$isGoverned)")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }

        val rawRoomRelays = group.roomRelays()
        val roomRelays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
            requestedRelays = rawRoomRelays,
            fallbackRelays = config.relays,
            maxCount = BridgeRelayUrlPolicy.MAX_ROOM_RELAYS,
        )
        if (roomRelays.isEmpty()) {
            logger.w("Refusing Welcome into room ${roomId.take(8)}…: all declared room relays were rejected by relay URL policy")
            markGiftWrapProcessedLocked(wrapEvent, seal, rumor)
            return null
        }
        val mapping = StoredRoomMapping(
            routingId = routingId,
            roomId = roomId,
            isDm = isDm,
            relays = roomRelays,
        )
        stateStore.saveRoomMapping(mapping)
        stateStore.save(routingId, group.saveState().encodeTls())
        groupManager.adoptGroup(routingId, group)
        inbound.trackGroup(routingId)
        stateStore.markBundleConsumed(matchedBundle.eventId)
        markGiftWrapProcessedLocked(wrapEvent, seal, rumor)

        // Immediately publish a replacement current-profile KeyPackage for future invites.
        ensureActiveKeyPackageLocked(forceRotate = true)
        refreshSubscriptionsLocked()
        logger.i("Joined room ${roomId.take(8)}… (routing=${routingId.take(8)}…, governed=$isGoverned, isDm=$isDm)")
        return mapping
    }

    suspend fun handleGroupEvent(groupEvent: GroupEvent, authorized: Boolean = false): GroupEventResult? {
        if (stopped) return null
        val (result, toPublish, notes) = mutex.withLock {
            if (stopped) return null
            ensureRestoredLocked()
            val res = processGroupEventLocked(groupEvent, authorized = authorized)
            Triple(res, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        flushPendingInboundDeliveries()
        return result
    }

    private suspend fun processGroupEventLocked(
        groupEvent: GroupEvent,
        authorized: Boolean,
    ): GroupEventResult? {
        val routingId = groupEvent.groupId()?.lowercase() ?: return null
        val mapping = stateStore.roomByRoutingId(routingId) ?: return null
        val group = groupManager.getGroup(routingId) ?: return null
        settleDueConvergenceLocked()

        val pendingRefresh = stateStore.pendingLeafRefresh(routingId)
        if (pendingRefresh != null &&
            (groupEvent.id.equals(pendingRefresh.outerEventId, ignoreCase = true) ||
                groupEvent.id.equals(pendingRefresh.innerCommitEventId, ignoreCase = true))
        ) {
            logger.i("Settling pending leaf refresh ${pendingRefresh.outerEventId.take(8)}… on relay echo for room ${mapping.roomId.take(8)}…")
            settlePendingLeafRefreshLocked(routingId, pendingRefresh)
            return null
        }

        // In a governed room, bare commits are dropped before MLS sees them (Giza R2).
        if (!authorized && GovernanceGate.isGoverned(group)) {
            val outerKeys = listOf(group.exporterSecret()) + groupManager.retainedExporterSecrets(routingId)
            if (GovernanceGate.isBareCommit(groupEvent, outerKeys)) {
                logger.w("Dropped bare commit ${groupEvent.id.take(8)}… in governed room ${mapping.roomId.take(8)}…")
                return null
            }
        }

        val result = RetainedEpochAppGuard.processGroupEventVerified(groupManager, inbound, groupEvent)
        if (result is GroupEventResult.CommitProcessed ||
            result is GroupEventResult.CommitPending ||
            inbound.openConvergencePasses().isNotEmpty()
        ) {
            scheduleConvergenceSettlerLocked()
        }
        if (result is GroupEventResult.ApplicationMessage) {
            val encoded = groupManager.readGroup(result.groupId) { it.saveState().encodeTls() }
            if (encoded != null) stateStore.save(result.groupId, encoded)

            val currentGroup = groupManager.getGroup(routingId) ?: group
            val senderIdentity = currentGroup.applicationSenderIdentity(result)?.lowercase() ?: return result
            val innerEvent = MarmotAppEvent.decodeOrNull(result.innerEventJson)?.let { app ->
                Event(app.id, app.pubKey, app.createdAt, app.kind, app.tags, app.content, "")
            } ?: parseEventQuietlyOrNull(result.innerEventJson) ?: return result

            // MIP-03 author binding: inner pubkey must match the MLS-authenticated leaf.
            if (!innerEvent.pubKey.equals(senderIdentity, ignoreCase = true)) {
                logger.w("Dropping inner event with author mismatch (inner=${innerEvent.pubKey.take(8)} vs leaf=${senderIdentity.take(8)})")
                return result
            }

            when (innerEvent.kind) {
                GovernanceCarrierEvent.KIND -> {
                    val statement = GovernanceCarrierEvent.statementOf(innerEvent) ?: return result
                    val admitted = admitGovernedEnvelopeLocked(routingId, mapping.roomId, currentGroup, statement)
                    admitted.fold(
                        onSuccess = { innerCommit ->
                            logger.i("Admitted governed commit ${innerCommit.id.take(8)}… in room ${mapping.roomId.take(8)}…")
                            processGroupEventLocked(innerCommit, authorized = true)
                        },
                        onFailure = { err ->
                            logger.w("Refused governed commit in ${mapping.roomId.take(8)}…: ${err.message}")
                        },
                    )
                }

                OwnCommitEvent.KIND -> {
                    val admitted = admitGovernedEnvelopeLocked(routingId, mapping.roomId, currentGroup, innerEvent)
                    admitted.fold(
                        onSuccess = { innerCommit ->
                            logger.i("Admitted exempt own-commit ${innerCommit.id.take(8)}… in room ${mapping.roomId.take(8)}…")
                            processGroupEventLocked(innerCommit, authorized = true)
                        },
                        onFailure = { err ->
                            logger.w("Refused own-commit in ${mapping.roomId.take(8)}…: ${err.message}")
                        },
                    )
                }

                ChatEvent.KIND -> {
                    if (senderIdentity == pubkeyHex) return result
                    if (senderIdentity !in config.allowedUsersHex) {
                        logger.d("Ignoring chat message from non-allowlisted sender ${senderIdentity.take(8)}…")
                        return result
                    }
                    if (stateStore.hasProcessedEvent(innerEvent.id)) {
                        logger.d("Ignoring duplicate chat inner event ${innerEvent.id.take(8)}…")
                        return result
                    }
                    val now = TimeUtils.now()
                    if (!isNip40NotExpired(groupEvent.tags, now) || !isNip40NotExpired(innerEvent.tags, now)) {
                        logger.w("Dropping expired or malformed-expiry chat message ${innerEvent.id.take(8)}…")
                        stateStore.markEventProcessed(innerEvent.id)
                        return result
                    }
                    val effectiveExpiresAt = computeEffectiveChatExpiration(
                        outerTags = groupEvent.tags,
                        innerTags = innerEvent.tags,
                        createdAt = innerEvent.createdAt,
                        retentionSeconds = currentGroup.retentionSeconds(),
                    )
                    if (effectiveExpiresAt != null && effectiveExpiresAt <= now) {
                        logger.d("Dropping retention-expired chat message ${innerEvent.id.take(8)}…")
                        stateStore.markEventProcessed(innerEvent.id)
                        return result
                    }
                    val replyToParse = parseReplyToEventId(innerEvent.tags)
                    val replyToEventId = (replyToParse as? ReplyToParseResult.Single)?.eventId
                    val mentioned = mentionsSelf(innerEvent)
                    val threadRootEventId = extractThreadRootEventId(innerEvent.tags)
                    val noticeKind = extractNoticeKind(innerEvent.tags)
                    fun buildInboundMessage(approvalReply: BridgeApprovalReply?): BridgeInboundMessage =
                        BridgeInboundMessage(
                            profile = config.name,
                            roomId = mapping.roomId,
                            routingId = routingId,
                            isDm = mapping.isDm,
                            senderPubkey = senderIdentity,
                            eventId = innerEvent.id,
                            createdAt = innerEvent.createdAt,
                            text = innerEvent.content,
                            threadRootEventId = threadRootEventId,
                            replyToEventId = replyToEventId,
                            noticeKind = noticeKind,
                            isMentioned = mentioned,
                            approvalReply = approvalReply,
                            expiresAt = if (approvalReply == null) effectiveExpiresAt else null,
                        )
                    when {
                        hasApprovalReplyTag(innerEvent.tags) -> {
                            // Any event carrying the structured approval reply tag MUST parse cleanly
                            // and settle atomically — never fall through to mention or text delivery.
                            val rawApprovalReply = extractApprovalReply(innerEvent.tags)
                            if (rawApprovalReply == null) {
                                logger.w("Dropping malformed structured approval reply ${innerEvent.id.take(8)}…")
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            if (!rawApprovalReply.targetPubkey.equals(pubkeyHex, ignoreCase = true)) {
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            val promptEventId = rawApprovalReply.promptEventId
                            if (promptEventId == null) {
                                logger.w("Dropping approval reply ${innerEvent.id.take(8)}… missing unambiguous prompt event reference")
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            val settled = stateStore.trySettleAndRecordApprovalDelivery(
                                roomId = mapping.roomId,
                                agentPubkey = pubkeyHex,
                                requestId = rawApprovalReply.requestId,
                                promptEventId = promptEventId,
                                choice = rawApprovalReply.choice,
                                deciderPubkey = senderIdentity,
                                replyEventId = innerEvent.id,
                                nowEpochSec = now,
                                replyCreatedAt = innerEvent.createdAt,
                                buildDelivery = { settledPrompt ->
                                    buildInboundMessage(rawApprovalReply.copy(commandHash = settledPrompt.commandHash))
                                },
                            )
                            if (settled == null) {
                                logger.w(
                                    "Dropping invalid, expired, unoffered, or already-settled approval reply " +
                                        "${innerEvent.id.take(8)}… for request ${rawApprovalReply.requestId}"
                                )
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                        }

                        isTextApprovalCommand(innerEvent.content) -> {
                            // Route text `/approve` / `/deny` commands through the same validated
                            // atomic settlement path with strict single-agent targeting and tri-state
                            // e/reply validation; never forward an unsettled text approval.
                            val parsedText = parseTextApprovalDecision(innerEvent.content)
                            if (parsedText == null) {
                                logger.w("Dropping malformed text approval command ${innerEvent.id.take(8)}…")
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            if (replyToParse is ReplyToParseResult.InvalidOrAmbiguous) {
                                logger.w("Dropping text approval ${innerEvent.id.take(8)}… with malformed or ambiguous e/reply reference")
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            val targetPubkeyParse = parseTargetPubkey(innerEvent.tags)
                            when (targetPubkeyParse) {
                                is TargetPubkeyParseResult.InvalidOrAmbiguous -> {
                                    logger.w("Dropping text approval ${innerEvent.id.take(8)}… with malformed or multiple p tags")
                                    stateStore.markEventProcessed(innerEvent.id)
                                    return result
                                }
                                is TargetPubkeyParseResult.Single -> {
                                    if (!targetPubkeyParse.pubkey.equals(pubkeyHex, ignoreCase = true)) {
                                        stateStore.markEventProcessed(innerEvent.id)
                                        return result
                                    }
                                }
                                is TargetPubkeyParseResult.Absent -> {
                                    // Without a single `p` tag addressing this agent, require an
                                    // unambiguous `e/reply` cryptographically bound to this agent's
                                    // promptEventId so untargeted replies cannot settle multiple agents.
                                    if (replyToParse !is ReplyToParseResult.Single) {
                                        logger.w("Dropping untargeted text approval ${innerEvent.id.take(8)}… lacking single p tag or e/reply")
                                        stateStore.markEventProcessed(innerEvent.id)
                                        return result
                                    }
                                }
                            }
                            val targetPrompt = stateStore.findActiveApprovalPrompt(
                                roomId = mapping.roomId,
                                agentPubkey = pubkeyHex,
                                promptEventId = replyToEventId,
                                requestId = parsedText.requestId,
                                nowEpochSec = now,
                            )
                            if (targetPrompt == null) {
                                logger.w("Dropping text approval ${innerEvent.id.take(8)}… with no unambiguous active prompt")
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            val settled = stateStore.trySettleAndRecordApprovalDelivery(
                                roomId = mapping.roomId,
                                agentPubkey = pubkeyHex,
                                requestId = targetPrompt.requestId,
                                promptEventId = targetPrompt.promptEventId,
                                choice = parsedText.choice,
                                deciderPubkey = senderIdentity,
                                replyEventId = innerEvent.id,
                                nowEpochSec = now,
                                replyCreatedAt = innerEvent.createdAt,
                                buildDelivery = { settledPrompt ->
                                    buildInboundMessage(
                                        BridgeApprovalReply(
                                            requestId = settledPrompt.requestId,
                                            choice = parsedText.choice,
                                            targetPubkey = pubkeyHex,
                                            promptEventId = settledPrompt.promptEventId,
                                            commandHash = settledPrompt.commandHash,
                                        ),
                                    )
                                },
                            )
                            if (settled == null) {
                                logger.w(
                                    "Dropping invalid, expired, unoffered, or already-settled text approval " +
                                        "${innerEvent.id.take(8)}… for request ${targetPrompt.requestId}"
                                )
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                        }

                        else -> {
                            val activeRoomIds = stateStore.allRooms().mapTo(HashSet()) { it.roomId }
                            historyStore.record(
                                message = BridgeStoredMessage(
                                    roomId = mapping.roomId,
                                    routingId = routingId,
                                    isDm = mapping.isDm,
                                    eventId = innerEvent.id,
                                    senderPubkey = senderIdentity,
                                    createdAt = innerEvent.createdAt,
                                    text = innerEvent.content,
                                    threadRootEventId = threadRootEventId,
                                    replyToEventId = replyToEventId,
                                    noticeKind = noticeKind,
                                    isMentioned = mentioned,
                                    expiresAt = effectiveExpiresAt,
                                ),
                                activeRoomIds = activeRoomIds,
                                nowEpochSec = now,
                            )
                            if (!mapping.isDm && config.requireMention && !mentioned) {
                                stateStore.markEventProcessed(innerEvent.id)
                                return result
                            }
                            stateStore.recordInboundDelivery(innerEvent.id, buildInboundMessage(null), nowEpochSec = now)
                        }
                    }
                }

                else -> {
                    val now = TimeUtils.now()
                    if (BridgeFrostProtocol.isDkgKind(innerEvent.kind)) {
                        if (senderIdentity != pubkeyHex && senderIdentity !in config.allowedUsersHex) {
                            logger.w("Dropping Marmot DKG rumor ${innerEvent.id.take(8)}… from non-allowlisted sender ${senderIdentity.take(8)}…")
                            return result
                        }
                        if (!isProtocolRumorFresh(innerEvent, CEREMONY_EXPIRY_FLOOR_SECONDS, now)) {
                            logger.w("Dropping expired or malformed-expiry Marmot DKG rumor ${innerEvent.id.take(8)}…")
                            return result
                        }
                        frostEngine.handleDkgRumor(BridgeFrostTransportKind.MARMOT, mapping.roomId, innerEvent)
                    } else if (BridgeFrostProtocol.isFrostKind(innerEvent.kind)) {
                        if (senderIdentity != pubkeyHex && senderIdentity !in config.allowedUsersHex) {
                            logger.w("Dropping Marmot FROST rumor ${innerEvent.id.take(8)}… from non-allowlisted sender ${senderIdentity.take(8)}…")
                            return result
                        }
                        if (!isProtocolRumorFresh(innerEvent, SIGNING_EXPIRY_FLOOR_SECONDS, now)) {
                            logger.w("Dropping expired or malformed-expiry Marmot FROST rumor ${innerEvent.id.take(8)}…")
                            return result
                        }
                        frostEngine.handleFrostRumor(BridgeFrostTransportKind.MARMOT, mapping.roomId, innerEvent)
                    }
                }
            }
        }
        return result
    }

    suspend fun proposeDkg(
        transportKind: BridgeFrostTransportKind,
        chatRoomId: String,
        threshold: Int,
        participantPubkeys: Set<HexKey>,
        subject: String? = null,
        parentChatRoomId: String? = null,
    ): StoredDkgSession {
        val (session, toPublish, notes) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val s = frostEngine.proposeDkg(
                transport = transportKind,
                chatRoomId = chatRoomId,
                threshold = threshold,
                participantPubkeys = participantPubkeys,
                subject = subject,
                parentChatRoomId = parentChatRoomId,
            )
            Triple(s, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        return session
    }

    suspend fun approveDkg(sessionId: String): StoredDkgSession {
        val (session, toPublish, notes) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val s = frostEngine.approveDkg(sessionId)
            Triple(s, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        return session
    }

    suspend fun listDkgSessions(): List<StoredDkgSession> = mutex.withLock {
        check(!stopped) { "Profile engine ${config.name} has been stopped" }
        frostStore.allDkg()
    }

    suspend fun proposeFrostSigning(
        transportKind: BridgeFrostTransportKind,
        chatRoomId: String,
        dkgSessionId: String? = null,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long = TimeUtils.now(),
    ): StoredFrostSession {
        val (session, toPublish, notes) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val s = frostEngine.proposeFrostSigning(
                transport = transportKind,
                chatRoomId = chatRoomId,
                dkgSessionId = dkgSessionId,
                kind = kind,
                tags = tags,
                content = content,
                createdAt = createdAt,
            )
            Triple(s, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        return session
    }

    suspend fun approveFrostSigning(sessionId: String): StoredFrostSession {
        val (session, toPublish, notes) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val s = frostEngine.approveFrostSigning(sessionId)
            Triple(s, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        return session
    }

    suspend fun declineFrostSigning(sessionId: String, reason: String): StoredFrostSession {
        val (session, toPublish, notes) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val s = frostEngine.declineFrostSigning(sessionId, reason)
            Triple(s, drainOutboundPublishesLocked(), drainFrostNotificationsLocked())
        }
        flushSideEffects(toPublish, notes)
        return session
    }

    suspend fun listFrostSessions(): List<StoredFrostSession> = mutex.withLock {
        check(!stopped) { "Profile engine ${config.name} has been stopped" }
        frostStore.allFrost()
    }

    private fun enqueueDurablePublishesLocked(
        events: List<Event>,
        relays: List<String>,
        isProtocolEvent: Boolean = true,
        ceremonyDkgSessionId: String? = null,
        ceremonyFrostSessionId: String? = null,
    ) {
        if (events.isEmpty()) return
        val targetRelays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
            requestedRelays = relays,
            fallbackRelays = config.relays,
            maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
        )
        if (targetRelays.isEmpty()) {
            throw IllegalStateException("All requested target relays were rejected by relay URL policy")
        }
        if (isProtocolEvent) {
            val pendingProtocol = stateStore.pendingProtocolPublishCount()
            if (pendingProtocol + events.size > maxPendingOutboundProtocol) {
                throw BridgeOutboundOutboxFullException(
                    "Pending outbound protocol outbox at capacity " +
                        "(pending=$pendingProtocol, needed=${events.size}, limit=$maxPendingOutboundProtocol); " +
                        "drain pending publishes before queueing new protocol events",
                )
            }
        } else {
            val pendingChat = stateStore.pendingChatPublishCount()
            if (pendingChat + events.size > maxPendingOutboundChat) {
                throw BridgeOutboundOutboxFullException(
                    "Pending outbound chat outbox at capacity " +
                        "(pending=$pendingChat, needed=${events.size}, limit=$maxPendingOutboundChat); " +
                        "drain pending publishes before sending new messages",
                )
            }
        }
        val batchItems = events.map { event ->
            StoredOutboundPublish(
                eventId = event.id,
                eventJson = event.toJson(),
                relays = targetRelays,
                isProtocolEvent = isProtocolEvent,
                ceremonyDkgSessionId = ceremonyDkgSessionId,
                ceremonyFrostSessionId = ceremonyFrostSessionId,
                outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
            )
        }
        stateStore.enqueuePendingPublishes(batchItems)
        for (event in events) {
            pendingOutboundPublishes += event to targetRelays
        }
    }

    private suspend fun queueFrostRumorLocked(
        transportKind: BridgeFrostTransportKind,
        chatRoomId: String,
        recipients: List<HexKey>,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ) {
        val now = TimeUtils.now()
        val isDkg = BridgeFrostProtocol.isDkgKind(kind)
        val ceremonyDkgSessionId = if (isDkg) BridgeFrostProtocol.parseDkgSessionId(tags) else null
        val ceremonyFrostSessionId = if (BridgeFrostProtocol.isFrostKind(kind)) BridgeFrostProtocol.parseFrostSessionId(tags) else null
        val floorSeconds = if (isDkg) {
            CEREMONY_EXPIRY_FLOOR_SECONDS
        } else {
            SIGNING_EXPIRY_FLOOR_SECONDS
        }
        val (stampedTags, rumorExpiry) = ensureExpirationTag(tags, now, floorSeconds)
        val rumor = RumorAssembler.assembleRumor(
            pubKey = pubkeyHex,
            ev = EventTemplate(
                createdAt = now,
                kind = kind,
                tags = stampedTags,
                content = content,
            ),
        )
        when (transportKind) {
            BridgeFrostTransportKind.MARMOT -> {
                val mapping = stateStore.roomByRoomId(chatRoomId)
                    ?: throw IllegalStateException("Profile ${config.name} has not joined Marmot room $chatRoomId")
                val targetRelays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                    requestedRelays = mapping.relays,
                    fallbackRelays = config.relays,
                    maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                )
                if (targetRelays.isEmpty()) {
                    throw IllegalStateException(
                        "All configured relays for room ${mapping.roomId} were rejected by relay URL policy",
                    )
                }
                val pendingProtocol = stateStore.pendingProtocolPublishCount()
                if (pendingProtocol >= maxPendingOutboundProtocol) {
                    throw BridgeOutboundOutboxFullException(
                        "Pending outbound protocol outbox at capacity " +
                            "(pending=$pendingProtocol, limit=$maxPendingOutboundProtocol); " +
                            "drain pending publishes before queueing new protocol events",
                    )
                }
                val plainTextBytes = MarmotAppEvent.fromEvent(rumor).encodeToPayload()
                stateStore.beginStagedOutboundRatchet()
                val groupEvent = try {
                    val built = outbound.buildGroupEventFromBytes(mapping.routingId, plainTextBytes).signedEvent
                    val encoded = groupManager.readGroup(mapping.routingId) { it.saveState().encodeTls() }
                    stateStore.saveGroupStateAndEnqueuePendingPublish(
                        nostrGroupId = mapping.routingId,
                        groupState = encoded,
                        item = StoredOutboundPublish(
                            eventId = built.id,
                            eventJson = built.toJson(),
                            relays = targetRelays,
                            isProtocolEvent = true,
                            ceremonyDkgSessionId = ceremonyDkgSessionId,
                            ceremonyFrostSessionId = ceremonyFrostSessionId,
                            outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                        ),
                    )
                    built
                } finally {
                    stateStore.discardStagedOutboundRatchet()
                }
                pendingOutboundPublishes += groupEvent to targetRelays
            }

            BridgeFrostTransportKind.NIP17 -> {
                val distinctRecipients = recipients.distinct()
                if (distinctRecipients.isEmpty()) return
                val targetRelays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                    requestedRelays = config.relays,
                    fallbackRelays = config.relays,
                    maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                )
                if (targetRelays.isEmpty()) {
                    throw IllegalStateException("All configured profile relays were rejected by relay URL policy")
                }
                // Preflight capacity for the ENTIRE recipient batch before building or persisting
                // any gift wrap so multi-recipient NIP-17 broadcasts are all-or-nothing.
                val pendingProtocol = stateStore.pendingProtocolPublishCount()
                if (pendingProtocol + distinctRecipients.size > maxPendingOutboundProtocol) {
                    throw BridgeOutboundOutboxFullException(
                        "Pending outbound protocol outbox at capacity " +
                            "(pending=$pendingProtocol, needed=${distinctRecipients.size}, limit=$maxPendingOutboundProtocol); " +
                            "drain pending publishes before queueing new protocol events",
                    )
                }
                val rumorJson = rumor.toJson()
                val wrapExpiry = rumorExpiry + WRAP_EXPIRY_SLACK_SECONDS
                val wraps = ArrayList<Event>(distinctRecipients.size)
                for (recipient in distinctRecipients) {
                    val encryptedRumor = signer.nip44Encrypt(rumorJson, recipient)
                    val seal: SealEvent = signer.sign(
                        EventTemplate(
                            createdAt = now,
                            kind = SealEvent.KIND,
                            tags = emptyArray(),
                            content = encryptedRumor,
                        ),
                    )
                    val wrapperSigner = NostrSignerInternal(KeyPair())
                    val encryptedSeal = wrapperSigner.nip44Encrypt(seal.toJson(), recipient)
                    val wrap: GiftWrapEvent = wrapperSigner.sign(
                        EventTemplate(
                            createdAt = now,
                            kind = GiftWrapEvent.KIND,
                            tags = arrayOf(
                                arrayOf("p", recipient),
                                arrayOf(EXPIRATION_TAG_NAME, wrapExpiry.toString()),
                            ),
                            content = encryptedSeal,
                        ),
                    )
                    wraps += wrap
                }
                enqueueDurablePublishesLocked(
                    events = wraps,
                    relays = targetRelays,
                    isProtocolEvent = true,
                    ceremonyDkgSessionId = ceremonyDkgSessionId,
                    ceremonyFrostSessionId = ceremonyFrostSessionId,
                )
            }
        }
    }

    private fun drainOutboundPublishesLocked(): List<Pair<Event, List<String>>> {
        if (pendingOutboundPublishes.isEmpty()) return emptyList()
        val copy = pendingOutboundPublishes.toList()
        pendingOutboundPublishes.clear()
        return copy
    }

    private fun drainFrostNotificationsLocked(): List<BridgeFrostNotification> {
        if (pendingFrostNotifications.isEmpty()) return emptyList()
        val copy = pendingFrostNotifications.toList()
        pendingFrostNotifications.clear()
        return copy
    }

    private suspend fun flushSideEffects(
        toPublish: List<Pair<Event, List<String>>>,
        notes: List<BridgeFrostNotification>,
    ) {
        withActiveSideEffectOrDefault(Unit) {
            var currentPublishes = toPublish
            var currentNotes = notes
            while (!stopped) {
                var drainedAny = false
                for ((ev, rawRelays) in currentPublishes) {
                    if (stopped) return@withActiveSideEffectOrDefault
                    val relays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                        requestedRelays = rawRelays,
                        fallbackRelays = config.relays,
                        maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
                    )
                    if (relays.isEmpty()) {
                        logger.w(
                            "Skipping publish of ${ev.id.take(8)}… (kind=${ev.kind}): " +
                                "all requested target relays were rejected by relay URL policy",
                        )
                        continue
                    }
                    val outcome = transport.publishWithOutcome(ev, relays, signer = signer)
                    val remaining = resolveRemainingRetryRelays(relays, outcome, retainOnOpaqueZero = true)
                    mutex.withLock {
                        if (!stopped) {
                            stateStore.updatePendingPublishRelays(ev.id, remaining)
                            if (remaining.isEmpty()) drainedAny = true
                        }
                    }
                    if (remaining.isNotEmpty()) {
                        logger.w(
                            "Event ${ev.id.take(8)}… (kind=${ev.kind}) retained in durable outbox for " +
                                "${remaining.size} relay(s)",
                        )
                    }
                }
                for (note in currentNotes) {
                    if (stopped) return@withActiveSideEffectOrDefault
                    onFrostNotification(note)
                }
                if (stopped || !drainedAny) break
                val (nextPublishes, nextNotes) = mutex.withLock {
                    if (stopped || stateStore.pendingProtocolPublishCount() >= maxPendingOutboundProtocol) {
                        emptyList<Pair<Event, List<String>>>() to emptyList<BridgeFrostNotification>()
                    } else {
                        ensureRestoredLocked()
                        frostEngine.resumePendingCeremonies()
                        drainOutboundPublishesLocked() to drainFrostNotificationsLocked()
                    }
                }
                if (nextPublishes.isEmpty() && nextNotes.isEmpty()) break
                currentPublishes = nextPublishes
                currentNotes = nextNotes
            }
        }
    }

    suspend fun sendMessage(
        roomId: HexKey,
        text: String,
        threadRootEventId: HexKey? = null,
        noticeKind: String? = null,
        approval: BridgeApprovalPrompt? = null,
    ): GroupEvent = sendMessageWithReceipt(
        roomId = roomId,
        text = text,
        threadRootEventId = threadRootEventId,
        noticeKind = noticeKind,
        approval = approval,
    ).groupEvent

    suspend fun sendMessageWithReceipt(
        roomId: HexKey,
        text: String,
        threadRootEventId: HexKey? = null,
        noticeKind: String? = null,
        approval: BridgeApprovalPrompt? = null,
    ): BridgeSentMessage = withActiveSideEffectOrThrow {
        var createdPromptId: HexKey? = null
        val (sent, relays, sentHistoryRecord) = mutex.withLock {
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            ensureRestoredLocked()
            val mapping = stateStore.roomByRoomId(roomId)
                ?: throw IllegalArgumentException("Profile ${config.name} has not joined room $roomId")
            val normalizedThreadRoot = threadRootEventId?.takeIf { it.isNotBlank() }?.let { raw ->
                normalizeHex64OrNull(raw)
                    ?: throw IllegalArgumentException("thread_root_event_id must be a 64-char hex event ID")
            }
            val normalizedNoticeKind = noticeKind?.takeIf { it.isNotBlank() }?.let { raw ->
                normalizeNoticeKindOrNull(raw)
                    ?: throw IllegalArgumentException("notice_kind must be one of ${VALID_NOTICE_KINDS.joinToString()}")
            }
            if (normalizedNoticeKind != null && approval != null) {
                throw IllegalArgumentException("notice_kind and approval cannot both be set on the same message")
            }
            val now = TimeUtils.now()
            val normalizedApproval = approval?.let { validateApprovalPrompt(it) }
            val effectiveApprovalExpiry = normalizedApproval?.let { req ->
                val exp = req.expiresAt ?: safeAddEpochSeconds(now, DEFAULT_APPROVAL_TTL_SECONDS)
                if (exp <= now) {
                    throw IllegalArgumentException("approval.expires_at must be in the future")
                }
                val maxExp = safeAddEpochSeconds(now, MAX_APPROVAL_TTL_SECONDS).coerceAtMost(Long.MAX_VALUE - 1L)
                val clampedExp = exp.coerceAtMost(maxExp)
                val pendingApprovals = stateStore.pendingApprovalDeliveryCount()
                val activePrompts = stateStore.activeApprovalPromptCount(now)
                if (pendingApprovals + activePrompts >= maxPendingApprovalDeliveries) {
                    throw IllegalStateException(
                        "Pending approval outbox at capacity " +
                            "(pending=$pendingApprovals, active=$activePrompts, " +
                            "limit=$maxPendingApprovalDeliveries); drain pending approvals before requesting new ones",
                    )
                }
                clampedExp
            }
            val targetRelays = BridgeRelayUrlPolicy.resolveAllowedRelaysOrDefault(
                requestedRelays = mapping.relays,
                fallbackRelays = config.relays,
                maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
            )
            if (targetRelays.isEmpty()) {
                throw IllegalStateException(
                    "All configured relays for room ${mapping.roomId} were rejected by relay URL policy",
                )
            }
            val pendingChat = stateStore.pendingChatPublishCount()
            if (pendingChat >= maxPendingOutboundChat) {
                throw BridgeOutboundOutboxFullException(
                    "Pending outbound chat outbox at capacity " +
                        "(pending=$pendingChat, limit=$maxPendingOutboundChat); " +
                        "drain pending publishes before sending new messages",
                )
            }
            val roomRetentionSec = groupManager.getGroup(mapping.routingId)?.retentionSeconds()?.takeIf { it > 0L }
            val retentionExpiry = roomRetentionSec?.let { safeAddEpochSeconds(now, it) }
            val tagList = ArrayList<Array<String>>(9)
            if (normalizedThreadRoot != null) {
                tagList += arrayOf("e", normalizedThreadRoot, "", "root")
            }
            if (normalizedNoticeKind != null) {
                tagList += arrayOf(NOTICE_TAG_NAME, normalizedNoticeKind)
            }
            if (retentionExpiry != null) {
                tagList += arrayOf(EXPIRATION_TAG_NAME, retentionExpiry.toString())
            }
            if (normalizedApproval != null && effectiveApprovalExpiry != null) {
                tagList += arrayOf(APPROVAL_TAG_NAME, normalizedApproval.requestId)
                tagList += arrayOf(APPROVAL_CHOICES_TAG_NAME, normalizedApproval.choices.joinToString(","))
                tagList += arrayOf(APPROVAL_REASON_TAG_NAME, normalizedApproval.reason)
                tagList += arrayOf(APPROVAL_COMMAND_TAG_NAME, normalizedApproval.command)
                tagList += arrayOf(APPROVAL_EXPIRES_TAG_NAME, effectiveApprovalExpiry.toString())
            }
            val tags: Array<Array<String>> = tagList.toTypedArray()
            val rumor = RumorAssembler.assembleRumor(
                pubKey = pubkeyHex,
                ev = EventTemplate(
                    createdAt = now,
                    kind = ChatEvent.KIND,
                    tags = tags,
                    content = text,
                ),
            )
            val pendingApprovalPrompt = if (normalizedApproval != null && effectiveApprovalExpiry != null) {
                StoredApprovalPrompt(
                    roomId = mapping.roomId,
                    agentPubkey = pubkeyHex,
                    requestId = normalizedApproval.requestId,
                    promptEventId = rumor.id.lowercase(),
                    commandHash = sha256Hex(normalizedApproval.command),
                    choices = normalizedApproval.choices,
                    createdAt = now,
                    expiresAt = effectiveApprovalExpiry,
                )
            } else {
                null
            }
            // Stage sender-ratchet updates inside buildGroupEventFromBytes and commit the advanced
            // sender ratchet, MLS group state, exact signed outbound ciphertext, and embedded
            // approval-prompt/history recovery metadata in ONE atomic durable write to bridge-state.json.
            val plainTextBytes = MarmotAppEvent.fromEvent(rumor).encodeToPayload()
            stateStore.beginStagedOutboundRatchet()
            val (built, historyRecord) = try {
                val signed = outbound.buildGroupEventFromBytes(mapping.routingId, plainTextBytes).signedEvent
                val effectiveOutboundExpiry = computeEffectiveChatExpiration(
                    outerTags = signed.tags,
                    innerTags = rumor.tags,
                    createdAt = now,
                    retentionSeconds = roomRetentionSec,
                )
                val record = if (pendingApprovalPrompt == null) {
                    BridgeStoredMessage(
                        roomId = mapping.roomId,
                        routingId = mapping.routingId,
                        isDm = mapping.isDm,
                        eventId = rumor.id,
                        senderPubkey = pubkeyHex,
                        createdAt = now,
                        text = text,
                        threadRootEventId = normalizedThreadRoot,
                        replyToEventId = null,
                        noticeKind = normalizedNoticeKind,
                        isMentioned = false,
                        expiresAt = effectiveOutboundExpiry,
                    )
                } else {
                    null
                }
                val encoded = groupManager.readGroup(mapping.routingId) { it.saveState().encodeTls() }
                stateStore.saveGroupStateAndEnqueuePendingPublish(
                    nostrGroupId = mapping.routingId,
                    groupState = encoded,
                    item = StoredOutboundPublish(
                        eventId = signed.id,
                        eventJson = signed.toJson(),
                        relays = targetRelays,
                        approvalPrompt = pendingApprovalPrompt,
                        isProtocolEvent = false,
                        historyMessage = record,
                        outboundSchemaVersion = StoredOutboundPublish.OUTBOUND_SCHEMA_VERSION_CLASSIFIED,
                    ),
                )
                signed to record
            } finally {
                stateStore.discardStagedOutboundRatchet()
            }
            if (pendingApprovalPrompt != null) {
                stateStore.saveApprovalPrompt(pendingApprovalPrompt, nowEpochSec = now)
                createdPromptId = pendingApprovalPrompt.promptEventId
            }
            Triple(BridgeSentMessage(groupEvent = built, rumorId = rumor.id), targetRelays, historyRecord)
        }
        val publishInvoked = AtomicBoolean(false)
        val outcome = try {
            afterSendCommitBeforePublishForTest?.invoke()
            currentCoroutineContext().ensureActive()
            check(!stopped) { "Profile engine ${config.name} has been stopped" }
            publishInvoked.set(true)
            transport.publishWithOutcome(sent.groupEvent, relays, signer = signer)
        } catch (err: Throwable) {
            if (!publishInvoked.get() && createdPromptId != null) {
                // Pre-send caller cancellation of an approval request removes both the unpublished
                // prompt and its outbox row so it neither consumes approval capacity nor publishes
                // later. Never mutate shared disk state once `stopped` is set (reload/stop fence):
                // the entire send is tracked in `activeSideEffects`, so `stop()` waits for us to
                // exit cleanly without overwriting replacement-engine state.
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (!stopped) {
                            stateStore.removeUnsettledApprovalPrompt(createdPromptId)
                            stateStore.removePendingPublish(sent.groupEvent.id)
                        }
                    }
                }
            }
            throw err
        }
        val remainingRelays = resolveRemainingRetryRelays(relays, outcome, retainOnOpaqueZero = false)
        mutex.withLock {
            if (!stopped) {
                // Record history BEFORE deleting/updating the outbox row so a crash or history
                // write failure retains the outbox recovery copy for idempotent replay.
                val postPublishNow = TimeUtils.now()
                if (outcome.acceptedCount > 0 && sentHistoryRecord != null) {
                    val activeRoomIds = stateStore.allRooms().mapTo(HashSet()) { it.roomId }
                    historyStore.record(
                        message = sentHistoryRecord,
                        activeRoomIds = activeRoomIds,
                        nowEpochSec = postPublishNow,
                    )
                }
                if (outcome.acceptedCount <= 0 && remainingRelays.isEmpty() && createdPromptId != null) {
                    stateStore.removeUnsettledApprovalPrompt(createdPromptId)
                }
                stateStore.updatePendingPublishRelays(sent.groupEvent.id, remainingRelays)
                stateStore.purgeExpiredOutboundHistory(postPublishNow)
            }
        }
        if (outcome.acceptedCount <= 0) {
            if (remainingRelays.isNotEmpty()) {
                if (outcome.timedOutCount > 0) {
                    throw IllegalStateException(
                        "Relay publish timed out waiting for OK for message ${sent.groupEvent.id.take(8)}… " +
                            "(ok-timeout; queued for idempotent retry)",
                    )
                }
                val detail = outcome.failureReasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
                val suffix = if (detail != null) "; $detail" else ""
                throw IllegalStateException(
                    "Relay publish delivery ambiguous or unreachable for message ${sent.groupEvent.id.take(8)}… " +
                        "(queued for idempotent retry$suffix)",
                )
            }
            if (createdPromptId != null) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (!stopped) {
                            stateStore.removeUnsettledApprovalPrompt(createdPromptId)
                        }
                    }
                }
            }
            val detail = outcome.failureReasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
            throw IllegalStateException(
                if (detail != null) {
                    "Relay rejected or did not accept message ${sent.groupEvent.id.take(8)}… ($detail)"
                } else {
                    "Relay rejected or did not accept message ${sent.groupEvent.id.take(8)}…"
                },
            )
        }
        if (remainingRelays.isNotEmpty()) {
            logger.w(
                "Message ${sent.groupEvent.id.take(8)}… accepted by ${outcome.acceptedCount} relay(s); " +
                    "retained in durable outbox for ${remainingRelays.size} remaining relay(s)",
            )
        }
        sent
    }

    companion object {
        internal const val STATE_LOCK_FILE_NAME: String = ".bridge-state.lock"
        private val ENGINE_INSTANCE_COUNTER = AtomicLong(0L)
        internal fun resolveRemainingRetryRelays(
            attemptedRelays: List<String>,
            outcome: BridgePublishOutcome,
            retainOnOpaqueZero: Boolean,
        ): List<String> {
            if (outcome.relayResults.isNotEmpty()) {
                return outcome.retryableRelays.distinct()
            }
            if (outcome.acceptedCount > 0) return emptyList()
            if (outcome.hasAmbiguousDelivery) return attemptedRelays.distinct()
            if (outcome.failureReasons.isNotEmpty()) return emptyList()
            return if (retainOnOpaqueZero) attemptedRelays.distinct() else emptyList()
        }
        private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val APPROVAL_REQUEST_ID_REGEX = Regex("^[A-Za-z0-9._:-]{1,128}$")
        private const val MAX_APPROVAL_COMMAND_CHARS = 16_384
        private const val MAX_APPROVAL_REASON_CHARS = 512
        internal const val DEFAULT_APPROVAL_TTL_SECONDS = 300L
        internal const val MAX_APPROVAL_TTL_SECONDS = BridgeMlsStateStore.MAX_SETTLED_TOMBSTONE_RETENTION_SECONDS
        private const val OUTBOX_COMMIT_BATCH_SIZE = 32
        private const val MAX_LEAF_REFRESH_PASSES = 3
        private const val LEAF_REFRESH_RETRY_DELAY_MS = 1_100L
        private const val DEFAULT_LEAF_REFRESH_CATCH_UP_TIMEOUT_MS = 5_000L
        private const val DEFAULT_LEAF_REFRESH_STAGGER_SLOT_MS = 1_500L
        private const val LEAF_REFRESH_STAGGER_SLOTS = 8
        private const val CONVERGENCE_SETTLE_POLL_MS = 1_100L

        internal fun hasRequiredOrdinaryComponents(keyPackageTlsHex: String): Boolean = runCatching {
            val kp = KeyPackageUtils.decodeKeyPackage(keyPackageTlsHex.hexToByteArray())
            AccountDevicesV1.advertised(kp.leafNode.extensions).containsAll(GIZA_ORDINARY_SUPPORTED_COMPONENTS)
        }.getOrDefault(false)

        private fun isValidExemptLeafRefresh(
            live: MlsGroup,
            staged: MlsGroupManager.StagedCommit,
        ): Boolean {
            if (staged.priorState.pendingProposals.isNotEmpty()) return false
            if (staged.result.welcomeBytes != null) return false
            if (!GovernanceGate.isValidFramedCommit(
                    priorState = staged.priorState,
                    framedCommitBytes = staged.result.framedCommitBytes,
                    preCommitExporterSecret = staged.result.preCommitExporterSecret,
                    pendingState = staged.pendingState,
                )
            ) {
                return false
            }
            if (!hasEmptyCommitProposals(staged.priorState, staged.result.framedCommitBytes)) {
                return false
            }
            val afterGroup = runCatching { MlsGroup.restore(staged.pendingState, MarmotGroupPolicy) }.getOrNull() ?: return false
            if (afterGroup.epoch != live.epoch + 1L) return false
            if (afterGroup.view().extensions != live.view().extensions) return false
            val beforeMembers = live.members().mapNotNull { live.memberIdentityHex(it.first)?.lowercase() }.toSet()
            val postMembers = afterGroup.members().mapNotNull { afterGroup.memberIdentityHex(it.first)?.lowercase() }.toSet()
            if (beforeMembers != postMembers) return false
            val beforeAdmins = MarmotGroupPolicy.adminIdentitiesIn(live.extensions).map { it.lowercase() }.toSet()
            val postAdmins = MarmotGroupPolicy.adminIdentitiesIn(afterGroup.extensions).map { it.lowercase() }.toSet()
            if (beforeAdmins != postAdmins) return false
            if (!postMembers.containsAll(postAdmins)) return false
            val floor = GovernanceGate.minimumAdmins(live) ?: 1
            return postAdmins.size >= floor
        }

        private fun hasEmptyCommitProposals(
            priorState: MlsGroupState,
            framedCommitBytes: ByteArray,
        ): Boolean = runCatching {
            val topReader = TlsReader(framedCommitBytes)
            val message = MlsMessage.decodeTls(topReader)
            if (topReader.hasRemaining) return@runCatching false
            val commit = when (message.wireFormat) {
                WireFormat.PUBLIC_MESSAGE -> {
                    val pubReader = TlsReader(message.payload)
                    val pub = PublicMessage.decodeTls(pubReader)
                    if (pubReader.hasRemaining || pub.contentType != ContentType.COMMIT) return@runCatching false
                    if (pub.sender.senderType != SenderType.MEMBER) return@runCatching false
                    val commitReader = TlsReader(pub.content)
                    Commit.decodeTls(commitReader).also {
                        if (commitReader.hasRemaining) return@runCatching false
                    }
                }
                WireFormat.PRIVATE_MESSAGE -> {
                    val privReader = TlsReader(message.payload)
                    val priv = PrivateMessage.decodeTls(privReader)
                    if (privReader.hasRemaining || priv.contentType != ContentType.COMMIT) return@runCatching false
                    val beforeGroup = MlsGroup.restore(priorState, MarmotGroupPolicy)
                    val suite = beforeGroup.cipherSuite
                    val senderData = PrivateMessageCodec.openSenderData(priv, priorState.epochSecrets.senderDataSecret, suite)
                    val secretTree = SecretTree(priorState.encryptionSecret, beforeGroup.view().leafCount, suite = suite)
                    val keyNonce = secretTree.handshakeKeyNonceForGeneration(senderData.leafIndex, senderData.generation)
                    val opened = PrivateMessageCodec.openContent(priv, senderData, keyNonce, suite)
                    if (opened.content.contentType != ContentType.COMMIT) return@runCatching false
                    if (opened.content.sender.senderType != SenderType.MEMBER) return@runCatching false
                    opened.content.commit()
                }
                else -> return@runCatching false
            }
            commit.proposals.isEmpty()
        }.getOrDefault(false)

        internal const val EXPIRATION_TAG_NAME = "expiration"
        internal const val SIGNING_EXPIRY_FLOOR_SECONDS = 24 * 60 * 60L
        internal const val CEREMONY_EXPIRY_FLOOR_SECONDS = 7 * 24 * 60 * 60L
        internal const val WRAP_EXPIRY_SLACK_SECONDS = 2 * 24 * 60 * 60L

        internal fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.encodeToByteArray())
                .toHexKey()

        internal fun ensureExpirationTag(
            tags: Array<Array<String>>,
            nowEpochSec: Long,
            floorSeconds: Long,
        ): Pair<Array<Array<String>>, Long> {
            val minExpiry = nowEpochSec + floorSeconds
            val existing = tags.firstOrNull { it.size >= 2 && it[0] == EXPIRATION_TAG_NAME }
                ?.get(1)?.trim()?.toLongOrNull()
            if (existing != null && existing >= minExpiry) {
                return tags to existing
            }
            val cleaned = tags.filterNot { it.isNotEmpty() && it[0] == EXPIRATION_TAG_NAME }
            val updated = (cleaned + listOf(arrayOf(EXPIRATION_TAG_NAME, minExpiry.toString()))).toTypedArray()
            return updated to minExpiry
        }

        internal fun isNip40NotExpired(tags: Array<Array<String>>, nowEpochSec: Long): Boolean {
            for (tag in tags) {
                if (tag.isNotEmpty() && tag[0] == EXPIRATION_TAG_NAME) {
                    if (tag.size < 2) return false
                    val expiry = tag[1].trim().toLongOrNull() ?: return false
                    if (expiry <= 0L || expiry <= nowEpochSec) return false
                }
            }
            return true
        }

        internal fun extractNip40ExpirationOrNull(tags: Array<Array<String>>): Long? {
            var earliest: Long? = null
            for (tag in tags) {
                if (tag.size >= 2 && tag[0] == EXPIRATION_TAG_NAME) {
                    val expiry = tag[1].trim().toLongOrNull()?.takeIf { it > 0L } ?: continue
                    earliest = if (earliest == null) expiry else minOf(earliest, expiry)
                }
            }
            return earliest
        }

        internal fun safeAddEpochSeconds(baseEpochSec: Long, deltaSeconds: Long): Long =
            runCatching { Math.addExact(baseEpochSec, deltaSeconds) }.getOrDefault(Long.MAX_VALUE)

        internal fun computeEffectiveChatExpiration(
            outerTags: Array<Array<String>>,
            innerTags: Array<Array<String>>,
            createdAt: Long,
            retentionSeconds: Long?,
        ): Long? {
            val outerExpiry = extractNip40ExpirationOrNull(outerTags)
            val innerExpiry = extractNip40ExpirationOrNull(innerTags)
            val retentionExpiry = retentionSeconds?.takeIf { it > 0L }?.let {
                safeAddEpochSeconds(createdAt, it)
            }
            return listOfNotNull(outerExpiry, innerExpiry, retentionExpiry).minOrNull()
        }

        internal fun isProtocolRumorFresh(rumor: Event, floorSeconds: Long, nowEpochSec: Long): Boolean {
            if (!isNip40NotExpired(rumor.tags, nowEpochSec)) return false
            val hasExplicitExpiry = rumor.tags.any { it.size >= 2 && it[0] == EXPIRATION_TAG_NAME }
            if (!hasExplicitExpiry && rumor.createdAt + floorSeconds <= nowEpochSec) {
                return false
            }
            return true
        }

        internal const val NOTICE_TAG_NAME = "giza-notice"
        internal val VALID_NOTICE_KINDS = setOf("lifecycle", "progress", "warning")

        internal const val APPROVAL_TAG_NAME = "giza-approval"
        internal const val APPROVAL_CHOICES_TAG_NAME = "giza-approval-choices"
        internal const val APPROVAL_REASON_TAG_NAME = "giza-approval-reason"
        internal const val APPROVAL_COMMAND_TAG_NAME = "giza-approval-command"
        internal const val APPROVAL_EXPIRES_TAG_NAME = "giza-approval-expires"
        internal const val APPROVAL_REPLY_TAG_NAME = "giza-approval-reply"
        internal val VALID_APPROVAL_CHOICES = listOf("once", "session", "always", "deny")
        private val VALID_APPROVAL_CHOICE_SET = VALID_APPROVAL_CHOICES.toSet()

        internal fun normalizeHex64OrNull(value: String?): HexKey? =
            value?.trim()?.takeIf { HEX_64_REGEX.matches(it) }?.lowercase()

        internal fun normalizeNoticeKindOrNull(value: String?): String? =
            value?.trim()?.lowercase()?.takeIf { it in VALID_NOTICE_KINDS }

        internal fun extractNoticeKind(tags: Array<Array<String>>): String? {
            for (tag in tags) {
                if (tag.size >= 2 && tag[0] == NOTICE_TAG_NAME) {
                    val normalized = normalizeNoticeKindOrNull(tag[1])
                    if (normalized != null) return normalized
                }
            }
            return null
        }

        internal fun validateApprovalPrompt(raw: BridgeApprovalPrompt): BridgeApprovalPrompt {
            val requestId = raw.requestId.trim()
            if (!APPROVAL_REQUEST_ID_REGEX.matches(requestId)) {
                throw IllegalArgumentException("approval.request_id must match [A-Za-z0-9._:-]{1,128}")
            }
            val command = raw.command
            if (command.isBlank() || command.length > MAX_APPROVAL_COMMAND_CHARS) {
                throw IllegalArgumentException("approval.command must be 1..$MAX_APPROVAL_COMMAND_CHARS characters")
            }
            val reason = raw.reason.trim()
            if (reason.length > MAX_APPROVAL_REASON_CHARS) {
                throw IllegalArgumentException("approval.reason must be at most $MAX_APPROVAL_REASON_CHARS characters")
            }
            val normalizedChoices = raw.choices
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (normalizedChoices.isEmpty() || normalizedChoices.any { it !in VALID_APPROVAL_CHOICE_SET }) {
                throw IllegalArgumentException("approval.choices must be a non-empty subset of ${VALID_APPROVAL_CHOICES.joinToString()}")
            }
            if ("deny" !in normalizedChoices) {
                throw IllegalArgumentException("approval.choices must include deny")
            }
            val expiresAt = raw.expiresAt
            if (expiresAt != null && expiresAt <= 0L) {
                throw IllegalArgumentException("approval.expires_at must be a positive unix timestamp")
            }
            return BridgeApprovalPrompt(
                requestId = requestId,
                command = command,
                reason = reason,
                choices = normalizedChoices,
                expiresAt = expiresAt,
            )
        }

        internal fun extractThreadRootEventId(tags: Array<Array<String>>): HexKey? {
            for (tag in tags) {
                if (tag.size >= 4 && tag[0] == "e" && tag[3] == "root") {
                    val normalized = normalizeHex64OrNull(tag[1])
                    if (normalized != null) return normalized
                }
            }
            return null
        }

        internal sealed interface ReplyToParseResult {
            data object Absent : ReplyToParseResult
            data class Single(val eventId: HexKey) : ReplyToParseResult
            data object InvalidOrAmbiguous : ReplyToParseResult
        }

        internal sealed interface TargetPubkeyParseResult {
            data object Absent : TargetPubkeyParseResult
            data class Single(val pubkey: HexKey) : TargetPubkeyParseResult
            data object InvalidOrAmbiguous : TargetPubkeyParseResult
        }

        /**
         * Parses `e/reply` references as a tri-state result so callers distinguish absent tags
         * from malformed or multi-target `e/reply` references and fail closed on the latter.
         */
        internal fun parseReplyToEventId(tags: Array<Array<String>>): ReplyToParseResult {
            val replyIds = LinkedHashSet<HexKey>()
            for (tag in tags) {
                if (tag.size >= 4 && tag[0] == "e" && tag[3] == "reply") {
                    val normalized = normalizeHex64OrNull(tag[1]) ?: return ReplyToParseResult.InvalidOrAmbiguous
                    replyIds += normalized
                }
            }
            return when (replyIds.size) {
                0 -> ReplyToParseResult.Absent
                1 -> ReplyToParseResult.Single(replyIds.single())
                else -> ReplyToParseResult.InvalidOrAmbiguous
            }
        }

        internal fun parseTargetPubkey(tags: Array<Array<String>>): TargetPubkeyParseResult {
            val pubkeys = LinkedHashSet<HexKey>()
            for (tag in tags) {
                if (tag.isNotEmpty() && tag[0] == "p") {
                    if (tag.size < 2) return TargetPubkeyParseResult.InvalidOrAmbiguous
                    val normalized = normalizeHex64OrNull(tag[1]) ?: return TargetPubkeyParseResult.InvalidOrAmbiguous
                    pubkeys += normalized
                }
            }
            return when (pubkeys.size) {
                0 -> TargetPubkeyParseResult.Absent
                1 -> TargetPubkeyParseResult.Single(pubkeys.single())
                else -> TargetPubkeyParseResult.InvalidOrAmbiguous
            }
        }

        /**
         * Returns the single unambiguous `e/reply` event ID, or null if absent, malformed, or
         * if multiple distinct `e/reply` references appear (matching Compose `AgentApprovals`).
         */
        internal fun extractReplyToEventId(tags: Array<Array<String>>): HexKey? =
            (parseReplyToEventId(tags) as? ReplyToParseResult.Single)?.eventId

        internal fun hasApprovalReplyTag(tags: Array<Array<String>>): Boolean =
            tags.any { it.isNotEmpty() && it[0] == APPROVAL_REPLY_TAG_NAME }

        internal fun extractApprovalReply(
            tags: Array<Array<String>>,
            replyToEventId: HexKey? = extractReplyToEventId(tags),
        ): BridgeApprovalReply? {
            var requestId: String? = null
            var choice: String? = null
            var replyTagCount = 0
            for (tag in tags) {
                if (tag.isNotEmpty() && tag[0] == APPROVAL_REPLY_TAG_NAME) {
                    replyTagCount++
                    if (replyTagCount > 1 || tag.size < 3) return null
                    val candidateId = tag[1].trim()
                    val candidateChoice = tag[2].trim().lowercase()
                    if (!APPROVAL_REQUEST_ID_REGEX.matches(candidateId) || candidateChoice !in VALID_APPROVAL_CHOICE_SET) {
                        return null
                    }
                    requestId = candidateId
                    choice = candidateChoice
                }
            }
            val resolvedId = requestId ?: return null
            val resolvedChoice = choice ?: return null
            val singleTarget = (parseTargetPubkey(tags) as? TargetPubkeyParseResult.Single)?.pubkey ?: return null
            val replyParse = parseReplyToEventId(tags)
            if (replyParse is ReplyToParseResult.InvalidOrAmbiguous) return null
            val resolvedPromptId = (replyParse as? ReplyToParseResult.Single)?.eventId ?: replyToEventId
            return BridgeApprovalReply(
                requestId = resolvedId,
                choice = resolvedChoice,
                targetPubkey = singleTarget,
                promptEventId = resolvedPromptId,
            )
        }

        internal data class ParsedTextApproval(
            val choice: String,
            val requestId: String?,
        )

        internal fun isTextApprovalCommand(text: String): Boolean {
            val first = text.trim().split(Regex("\\s+"), limit = 2).firstOrNull()?.lowercase() ?: return false
            return first == "/approve" || first == "/deny"
        }

        /**
         * Strictly parses `/approve [request_id] [once|session|always]` or `/deny [request_id]`.
         * Rejects conflicting choices, extra arguments, or invalid request IDs so text approvals
         * go through the same validated settlement path as structured approval replies.
         */
        internal fun parseTextApprovalDecision(text: String): ParsedTextApproval? {
            val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            val cmd = tokens[0].lowercase()
            if (cmd != "/approve" && cmd != "/deny") return null
            val args = tokens.drop(1)
            if (cmd == "/deny") {
                val filtered = args.filterNot { it.equals("deny", ignoreCase = true) }
                if (filtered.size > 1) return null
                val requestId = filtered.firstOrNull()?.also {
                    if (!APPROVAL_REQUEST_ID_REGEX.matches(it)) return null
                }
                return ParsedTextApproval(choice = "deny", requestId = requestId)
            }
            var choice: String? = null
            var requestId: String? = null
            for (arg in args) {
                val lower = arg.lowercase()
                if (lower in VALID_APPROVAL_CHOICE_SET) {
                    if (lower == "deny" || choice != null) return null
                    choice = lower
                } else {
                    if (requestId != null || !APPROVAL_REQUEST_ID_REGEX.matches(arg)) return null
                    requestId = arg
                }
            }
            return ParsedTextApproval(choice = choice ?: "once", requestId = requestId)
        }
    }
}
