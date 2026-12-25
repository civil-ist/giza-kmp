package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.OutboundGroupEvent
import com.vitorpamplona.marmot.appComponents.DeviceEntryV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterUpdateV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterV1
import com.vitorpamplona.marmot.appComponents.DeviceStatusV1
import com.vitorpamplona.marmot.appComponents.DeviceTagV1
import com.vitorpamplona.marmot.appComponents.RosterOperationV1
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.AccountPqSeedUnavailableException
import com.vitorpamplona.marmot.appComponents.accountIdentityProof.PeerPqKeyUnconfirmedException
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.WelcomeResult
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingestPqWelcome
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupKinds
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupManager
import com.vitorpamplona.marmot.features.deviceGroup.PrivateKeyPackages
import com.vitorpamplona.marmot.features.deviceGroup.SiblingWelcome
import com.vitorpamplona.marmot.features.devicePairing.CancelReason
import com.vitorpamplona.marmot.features.devicePairing.ExistingDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.NewDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.PairingEndReason
import com.vitorpamplona.marmot.features.devicePairing.PairingError
import com.vitorpamplona.marmot.features.devicePairing.PairingException
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.GroupLifecycleState
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.messages.KeyPackageBundleCodec
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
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
    private val pendingPairingWraps = mutableMapOf<Pair<HexKey, PairingPhase>, GiftWrapEvent>()
    private val incomingPrompts = linkedMapOf<HexKey, IncomingPrompt>()
    private val keyPackageFetchRequested = hashSetOf<HexKey>()
    private val pendingRemovalSlots = hashSetOf<HexKey>()
    private val inMemoryPendingSiblingWelcomes = linkedMapOf<String, PendingSiblingWelcome>()
    private val inMemoryPendingAppEvents = linkedMapOf<String, PendingDeviceGroupAppEvent>()
    private val epochLeafSlots = linkedMapOf<Long, Map<Int, HexKey>>()
    private var epochLeafSlotsGroupId: HexKey? = null
    private var epochLeafSlotsLoaded = false
    private var epochLeafSlotsDirty = false
    private var newDevicePhase: NewDevicePairingPhase = NewDevicePairingPhase.Idle
    private var linkedSessionId: HexKey? = null
    private val _state = MutableStateFlow(DeviceGroupSnapshot(ownerPublicKey = manager.signer.pubKey))
    val state: StateFlow<DeviceGroupSnapshot> = _state.asStateFlow()

    internal var outboxFlushBudgetMs: Long = DEFAULT_OUTBOX_FLUSH_BUDGET_MS
    internal var outboxRetryInitialDelayMs: Long = OUTBOX_RETRY_INITIAL_DELAY_MS
    internal var outboxRetryMaxDelayMs: Long = OUTBOX_RETRY_MAX_DELAY_MS
    internal var readStateHookForTest: (suspend () -> Unit)? = null
    internal var keyPackageFetchHookForTest: (suspend (HexKey) -> Unit)? = null
    internal var beforeRequestAdmissionHookForTest: (suspend () -> Unit)? = null
    internal var beforePeekOutboxInOnGroupEventHookForTest: (suspend () -> Unit)? = null
    internal var beforeAppEventDispatchForTest: (suspend (PendingDeviceGroupAppEvent) -> Unit)? = null
    internal var beforeSiblingWelcomeFollowThroughForTest: (suspend (PendingSiblingWelcome, Boolean) -> Unit)? = null

    private data class OutboxFlushResult(
        val madeProgress: Boolean,
        val hasRemainder: Boolean,
    )

    private enum class AppEventDispatchOutcome {
        DROP,
        KEEP,
    }

    private enum class PairingPhase {
        REQUEST,
        ANSWER,
        REVEAL,
        CONFIRM_EXISTING,
        CONFIRM_NEW,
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

    private suspend fun publishRetained(sessionId: HexKey, phase: PairingPhase, message: PairingMessage): Boolean {
        val key = sessionId to phase
        val wrap = pendingPairingWraps[key]
            ?: DeviceGroupDelivery.wrapPairing(message, manager.signer, clock()).also { pendingPairingWraps[key] = it }
        return publishPreparedWrap(sessionId, phase, wrap, relays(), "Pairing ${message.kind}")
    }

    private suspend fun retryRetained(sessionId: HexKey, phase: PairingPhase): Boolean {
        val key = sessionId to phase
        val wrap = pendingPairingWraps[key] ?: return true
        return publishPreparedWrap(sessionId, phase, wrap, relays(), "Pairing wrap ${wrap.id.take(8)}")
    }

    /** Publishes this device's KeyPackage and starts one internal, explicitly confirmed pairing session. */
    suspend fun startPairing(): HexKey {
        engine.ensureRestored()
        return mutex.withLock {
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
                return@withLock currentSession.sessionId
            }
            val relaySet = relays()
            check(relaySet.isNotEmpty()) { "No device-group relays configured" }
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val keyPackage = manager.generateKeyPackageEvent(relays = relaySet.toList())
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            check(publisher.publish(keyPackage, relaySet)) { "The device KeyPackage was not acknowledged" }
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val bytes = Base64.decode(keyPackage.content)
            val ref = KeyPackageUtils.decodeKeyPackage(bytes).reference().toHexKey()
            val now = clock()
            val session = NewDevicePairing.start(manager.signer.pubKey, keyPackage.id, ref, now)
            // Build wrap before mutating session state so wrap-construction failures never stall newDevice.
            val requestWrap = DeviceGroupDelivery.wrapPairing(session.requestMessage, manager.signer, now)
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
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            answerPairingLocked(sessionId).also { refreshSnapshotLocked() }
        }
    }

    private suspend fun answerPairingLocked(sessionId: HexKey): Boolean {
        if ((sessionId to PairingPhase.ANSWER) in pendingPairingWraps) {
            return retryRetained(sessionId, PairingPhase.ANSWER)
        }
        val now = clock()
        val request = existing().liveRequests(now).firstOrNull { it.sessionId == sessionId } ?: return false
        if (request.answered) return true
        val prompt = incomingPrompts[sessionId]
        val row = database.marmotKeyPackageDao().getMarmotKeyPackageById(request.keyPackageEventId)
        val wire = database.nostrEventDao().getNostrEventById(request.keyPackageEventId)
        if (row == null || wire == null) {
            enqueueKeyPackageFetchIfNeeded(request.keyPackageEventId)
            return false
        }
        if (row.publicKey != manager.signer.pubKey ||
            wire.kind != KeyPackageEvent.KIND ||
            wire.pubKey != manager.signer.pubKey
        ) {
            cancelInvalidIncomingPromptLocked(sessionId, DeviceLinkEndReason.CANNOT_LINK)
            return false
        }
        val slot = wire.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
        if (slot == null || slot.length != 64 || slot.any { !it.isDigit() && it !in 'a'..'f' }) {
            cancelInvalidIncomingPromptLocked(sessionId, DeviceLinkEndReason.CANNOT_LINK)
            return false
        }
        val decoded = runCatching { KeyPackageUtils.decodeKeyPackage(row.tlsEncodedMarmotKeyPackage) }.getOrNull()
        if (decoded == null || decoded.reference().toHexKey() != request.keyPackageRef) {
            cancelInvalidIncomingPromptLocked(sessionId, DeviceLinkEndReason.CANNOT_LINK)
            return false
        }
        val trust = groups.trust()
        val roster = groups.roster()
        if (slot == trust.ownSlot || roster?.device(slot) != null) {
            // Own request echo or device already in roster: remove without counting as competing.
            existing().cancel(sessionId)
            incomingPrompts.remove(sessionId)
            return false
        }
        prompt?.slot = slot
        return try {
            val answer = existing().answer(
                sessionId,
                ExistingDevicePairing.PublishedKeyPackage(request.keyPackageEventId, request.keyPackageRef),
                now,
            )
            publications[sessionId] = Publication(row.tlsEncodedMarmotKeyPackage, slot)
            publishRetained(sessionId, PairingPhase.ANSWER, answer)
        } catch (e: PairingException) {
            applyPairingExceptionToPromptLocked(sessionId, e, now)
            false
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

    private fun cancelInvalidIncomingPromptLocked(sessionId: HexKey, reason: DeviceLinkEndReason) {
        existing?.cancel(sessionId)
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
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice ?: return@withLock false.also { refreshSnapshotLocked() }
            if ((session.sessionId to PairingPhase.REVEAL) in pendingPairingWraps) {
                if (!retryRetained(session.sessionId, PairingPhase.REVEAL)) {
                    refreshSnapshotLocked()
                    return@withLock false
                }
            }
            if ((session.sessionId to PairingPhase.CONFIRM_NEW) in pendingPairingWraps) {
                return@withLock retryRetained(session.sessionId, PairingPhase.CONFIRM_NEW).also { ack ->
                    if (ack) newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(session.sessionId, confirmPendingAck = false)
                    refreshSnapshotLocked()
                }
            }
            if (newDevicePhase is NewDevicePairingPhase.WaitingForOtherDevice) {
                refreshSnapshotLocked()
                return@withLock false
            }
            if (newDevicePhase is NewDevicePairingPhase.WaitingForWelcome ||
                newDevicePhase is NewDevicePairingPhase.FinishingFirstCommit ||
                newDevicePhase is NewDevicePairingPhase.Linked
            ) {
                refreshSnapshotLocked()
                return@withLock true
            }
            val now = clock()
            try {
                when (val confirmation = session.confirmMatch(now)) {
                    NewDevicePairing.Confirmation.Waiting -> {
                        newDevicePhase = NewDevicePairingPhase.WaitingForOtherDevice(session.sessionId)
                        refreshSnapshotLocked()
                        false
                    }
                    is NewDevicePairing.Confirmation.Linked -> {
                        groups.recordLink(confirmation.link, now)
                        val ack = publishRetained(session.sessionId, PairingPhase.CONFIRM_NEW, confirmation.confirm)
                        newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(session.sessionId, confirmPendingAck = !ack)
                        refreshSnapshotLocked()
                        ack
                    }
                }
            } catch (e: PairingException) {
                if (e.error == PairingError.EXPIRED) {
                    session.expire(now)?.let { cancel ->
                        val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, now)
                        publisher.publish(wrap, relays())
                    }
                    groups.cancelLink(session.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    newDevice = null
                }
                refreshSnapshotLocked()
                false
            }
        }
    }

    /** Rejects a mismatched SAS code on the new device and sends Cancel(MISMATCHED_CODE). */
    suspend fun rejectNewDeviceSas(): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice ?: return@withLock false
            val now = clock()
            val cancel = try {
                session.rejectMatch(now)
            } catch (_: PairingException) {
                session.cancel()
            }
            pendingPairingWraps.keys.filter { it.first == session.sessionId }.forEach { pendingPairingWraps.remove(it) }
            groups.cancelLink(session.sessionId)
            clearPendingInboundLinkWelcomesLocked()
            val ack = cancel?.let {
                val wrap = DeviceGroupDelivery.wrapPairing(it, manager.signer, now)
                publisher.publish(wrap, relays())
            } ?: true
            newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.CODES_DIFFER)
            newDevice = null
            refreshSnapshotLocked()
            ack
        }
    }

    /** Cancels an active or persisted pending link on the new device. */
    suspend fun cancelNewDevicePairing(): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice
            val trustPending = groups.trust().pendingLink?.link
            val sessionId = session?.sessionId ?: trustPending?.sessionId
            var ack = true
            if (session != null) {
                pendingPairingWraps.keys.filter { it.first == session.sessionId }.forEach { pendingPairingWraps.remove(it) }
                val cancel = session.cancel()
                if (cancel != null) {
                    val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, clock())
                    ack = publisher.publish(wrap, relays())
                }
                newDevice = null
            }
            if (sessionId != null) {
                groups.cancelLink(sessionId)
                clearPendingInboundLinkWelcomesLocked()
            }
            newDevicePhase = NewDevicePairingPhase.Ended(sessionId, DeviceLinkEndReason.CANCELLED)
            refreshSnapshotLocked()
            ack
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
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            if (!answerPairingLocked(sessionId)) {
                refreshSnapshotLocked()
                return@withLock false
            }
            if ((sessionId to PairingPhase.CONFIRM_EXISTING) in pendingPairingWraps) {
                return@withLock retryRetained(sessionId, PairingPhase.CONFIRM_EXISTING).also { ack ->
                    incomingPrompts[sessionId]?.state = IncomingLinkRequestState.WaitingForNewDeviceConfirm(confirmPendingAck = !ack)
                    refreshSnapshotLocked()
                }
            }
            val currentPrompt = incomingPrompts[sessionId]
            if (currentPrompt?.state is IncomingLinkRequestState.WaitingForNewDeviceConfirm ||
                currentPrompt?.state is IncomingLinkRequestState.WaitingForFirstCommit ||
                currentPrompt?.state is IncomingLinkRequestState.Linked
            ) {
                refreshSnapshotLocked()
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
            val resolvedLabel = boundedDeviceLabel(label).ifBlank { DEFAULT_NEW_DEVICE_LABEL }
            currentPrompt?.approvedLabel = resolvedLabel
            try {
                val (groupId, signatureKey) = groups.confirmTarget()
                val confirm = pairing.confirmLink(sessionId, groupId, signatureKey, now)
                val ack = publishRetained(sessionId, PairingPhase.CONFIRM_EXISTING, confirm)
                currentPrompt?.state = IncomingLinkRequestState.WaitingForNewDeviceConfirm(confirmPendingAck = !ack)
                refreshSnapshotLocked()
                ack
            } catch (e: PairingException) {
                applyPairingExceptionToPromptLocked(sessionId, e, now)
                refreshSnapshotLocked()
                false
            }
        }
    }

    /** Rejects an incoming pairing session due to SAS code mismatch on the existing device. */
    suspend fun rejectIncomingPairing(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val pairing = existing()
            val now = clock()
            pendingPairingWraps.keys.filter { it.first == sessionId }.forEach { pendingPairingWraps.remove(it) }
            val cancel = try {
                pairing.rejectLink(sessionId, now)
            } catch (_: PairingException) {
                pairing.cancel(sessionId)
            }
            val ack = cancel?.let {
                val wrap = DeviceGroupDelivery.wrapPairing(it, manager.signer, now)
                publisher.publish(wrap, relays())
            } ?: true
            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(
                if (cancel?.reason == CancelReason.MISMATCHED_CODE) {
                    DeviceLinkEndReason.CODES_DIFFER
                } else {
                    DeviceLinkEndReason.CANCELLED
                },
            )
            reconcileLivePromptsAfterChangeLocked(now)
            refreshSnapshotLocked()
            ack
        }
    }

    /** Declines/dismisses an incoming pairing request on the existing device. */
    suspend fun declineIncomingPairing(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val pairing = existing()
            val now = clock()
            pendingPairingWraps.keys.filter { it.first == sessionId }.forEach { pendingPairingWraps.remove(it) }
            val cancel = pairing.cancel(sessionId)
            val ack = cancel?.let {
                val wrap = DeviceGroupDelivery.wrapPairing(it, manager.signer, now)
                publisher.publish(wrap, relays())
            } ?: true
            incomingPrompts[sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.DECLINED)
            reconcileLivePromptsAfterChangeLocked(now)
            refreshSnapshotLocked()
            ack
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
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            engine.evictRejectedMaterializations()
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { groups.refresh() }
            }
            refreshSnapshotLocked().also {
                if (hasPendingContinuationsLocked()) {
                    engine.schedulePendingDeviceGroupContinuationDrain()
                }
            }
        }
    }

    /** Periodic maintenance: expires timed-out sessions/links, retries pending wraps/Welcomes/first commit. */
    suspend fun tick() {
        engine.ensureRestored()
        val shouldFlushOutbox = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            engine.evictRejectedMaterializations()
            val now = clock()
            // Retry retained outbound pairing wraps.
            pendingPairingWraps.keys.toList().forEach { (sessionId, phase) ->
                retryRetained(sessionId, phase)
            }
            newDevice?.let { session ->
                session.expire(now)?.let { cancel ->
                    pendingPairingWraps.keys.filter { it.first == session.sessionId }.forEach { pendingPairingWraps.remove(it) }
                    val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, now)
                    if (!publisher.publish(wrap, relays())) logger.w("Pairing ${cancel.kind} was not acknowledged")
                    groups.cancelLink(session.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    newDevice = null
                } ?: run {
                    if (session.endReason() == PairingEndReason.Timeout) {
                        groups.cancelLink(session.sessionId)
                        clearPendingInboundLinkWelcomesLocked()
                        newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                        newDevice = null
                    }
                }
            }
            val pairing = existing()
            pairing.expire(now).forEach { cancel ->
                pendingPairingWraps.keys.filter { it.first == cancel.sessionId }.forEach { pendingPairingWraps.remove(it) }
                val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, now)
                if (!publisher.publish(wrap, relays())) logger.w("Pairing ${cancel.kind} was not acknowledged")
                incomingPrompts[cancel.sessionId]?.state = IncomingLinkRequestState.Ended(DeviceLinkEndReason.TIMED_OUT)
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
                    answerPairingLocked(req.sessionId)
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
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                groups.checkLinkDeadlines(now)?.let { staged ->
                    groups.applyStaged(staged)
                }
            }
            groups.deviceGroupNostrId()?.let { groupId ->
                engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                    manager.retryPendingPublishObligations(onlyGroupId = groupId)
                }
            }
            flushPendingInboundLinkWelcomesLocked()
            flushPendingWelcomesLocked()
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { groups.refresh() }
            }
            retryPendingSiblingWelcomesLocked(fromReplay = false)
            completePendingFirstCommitLocked()
            refreshSnapshotLocked()
            groups.peekOutbox().isNotEmpty()
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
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
                groups.applyStaged(staged)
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
                groups.applyStaged(MarmotDeviceGroupManager.Staged(nostrId, staged))
            }
            refreshSnapshotLocked()
            (applied.event != null) to groups.peekOutbox().isNotEmpty()
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return result
    }

    /** Removes a sibling device from the device group (Phase 2: roster/device-group removal only). */
    suspend fun removeDevice(slot: HexKey): Boolean {
        engine.ensureRestored()
        val (result, shouldFlushOutbox) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val trust = groups.trust()
            check(slot != trust.ownSlot) { "Cannot remove this device from itself" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            pendingRemovalSlots += slot
            try {
                val applied = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                    val staged = groups.stageRemoveDevice(slot, clock())
                    groups.applyStaged(staged)
                }
                if (applied.event != null) {
                    pendingRemovalSlots -= slot
                }
                refreshSnapshotLocked()
                (applied.event != null) to groups.peekOutbox().isNotEmpty()
            } catch (t: Throwable) {
                pendingRemovalSlots -= slot
                refreshSnapshotLocked()
                throw t
            }
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return result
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
            }
            engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
                groups.resetLocalCopy()
                stores?.clearEpochLeafSlots()
                epochLeafSlots.clear()
                epochLeafSlotsGroupId = null
                epochLeafSlotsLoaded = false
                epochLeafSlotsDirty = false
            }
            deprioritizedOutboxEventIds.clear()
            newDevice = null
            existing = null
            publications.clear()
            pendingPairingWraps.clear()
            incomingPrompts.clear()
            pendingRemovalSlots.clear()
            stores?.clearPendingSiblingWelcomes()
            stores?.clearPendingAppEvents()
            inMemoryPendingSiblingWelcomes.clear()
            inMemoryPendingAppEvents.clear()
            keyPackageFetchRequested.clear()
            linkedSessionId = null
            newDevicePhase = NewDevicePairingPhase.Idle
            refreshSnapshotLocked()
        }
    }

    /** Retries any durably retained inbound device-link Welcomes after engine startup. */
    suspend fun flushPendingInboundLinkWelcomes(flushOutbox: Boolean = true) {
        val hasOutbox = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            flushPendingInboundLinkWelcomesLocked()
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
    suspend fun flushPendingAppEvents() = mutex.withLock {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        try {
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { groups.refresh() }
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
        return mutex.withLock {
            if (!engine.isActive) return@withLock false
            engine.evictRejectedMaterializations()
            if (retryPendingAppEventsLocked()) {
                engine.withStateTransition { groups.refresh() }
            }
            retryPendingSiblingWelcomesLocked(fromReplay = false)
            refreshSnapshotLocked()
            hasPendingContinuationsLocked()
        }
    }

    private suspend fun hasPendingContinuationsLocked(): Boolean {
        if (inMemoryPendingAppEvents.isNotEmpty() || inMemoryPendingSiblingWelcomes.isNotEmpty()) {
            return true
        }
        val stores = deviceStores ?: return false
        return try {
            stores.loadPendingAppEvents().isNotEmpty() || stores.loadPendingSiblingWelcomes().isNotEmpty()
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
        val hasOutbox = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            completePendingFirstCommitLocked()
            refreshSnapshotLocked()
            groups.peekOutbox().isNotEmpty()
        }
        if (flushOutbox && hasOutbox) {
            flushDeviceGroupOutboxInternal()
        }
    }

    /** Publishes durable upstream device-group outbox entries outside [mutex] and acks only relay-OK'd ones. */
    suspend fun flushDeviceGroupOutbox() {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        flushDeviceGroupOutboxInternal()
    }

    /** Waits for any in-flight router operation, outbox flush, and retry job to exit. */
    internal suspend fun awaitIdle() {
        mutex.withLock {}
        val flushJob = outboxFlushLock.withLock { activeOutboxFlushJob }
        flushJob?.join()
        val retryJob = outboxRetryLock.withLock { outboxRetryJob }
        retryJob?.join()
    }

    /** Handles pairing and a reserved device-link Welcome; ordinary wraps return false. */
    suspend fun onGiftWrap(wrap: GiftWrapEvent): Boolean =
        onGiftWrapOutcome(wrap) != DeviceGroupRouteOutcome.NOT_HIDDEN

    internal suspend fun onGiftWrapOutcome(wrap: GiftWrapEvent): DeviceGroupRouteOutcome {
        engine.ensureRestored()
        val (outcome, shouldFlushOutbox) = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            engine.evictRejectedMaterializations()
            val outcome = processGiftWrapLocked(wrap, fromPendingReplay = false).also { outcome ->
                if (outcome != DeviceGroupRouteOutcome.NOT_HIDDEN) {
                    refreshSnapshotLocked()
                }
            }
            outcome to (outcome != DeviceGroupRouteOutcome.NOT_HIDDEN && groups.peekOutbox().isNotEmpty())
        }
        if (shouldFlushOutbox) {
            flushDeviceGroupOutboxInternal()
        }
        return outcome
    }

    private suspend fun processGiftWrapLocked(
        wrap: GiftWrapEvent,
        fromPendingReplay: Boolean,
    ): DeviceGroupRouteOutcome {
        DeviceGroupDelivery.unwrapPairing(wrap, manager.signer)?.let { received ->
            onPairing(received.message, received.createdAt)
            return DeviceGroupRouteOutcome.CONSUMED
        }
        return when (val unwrapped = DeviceGroupDelivery.unwrapWelcomeEnvelope(wrap, manager.signer)) {
            null -> DeviceGroupRouteOutcome.NOT_HIDDEN
            is DeviceGroupDelivery.UnwrappedWelcome.Legacy -> {
                val welcome = unwrapped.welcome
                val reserved = groups.isReservedForLink(welcome.keyPackageEventId())
                val confirmedGroup = welcome.nostrGroupId()?.let { groups.isOwnDeviceGroup(it) } == true
                if (!reserved && !confirmedGroup) return DeviceGroupRouteOutcome.NOT_HIDDEN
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
            is DeviceGroupDelivery.UnwrappedWelcome.Pq -> {
                val (bundle, payload) = manager.inboundProcessor
                    .pqWelcomeTarget(unwrapped.rumor, manager.signer.pubKey)
                    .getOrNull() ?: return DeviceGroupRouteOutcome.NOT_HIDDEN
                val ref = bundle.keyPackage.reference()
                val refHex = ref.toHexKey()
                val eventId = manager.keyPackageRotationManager.eventIdForRef(ref)
                val trust = groups.trust()
                val reserved = eventId != null && groups.isReservedForLink(eventId)
                val alreadyLinked = trust.linkedKeyPackageRef == refHex || trust.move?.linkedKeyPackageRef == refHex
                if (!reserved && !alreadyLinked) return DeviceGroupRouteOutcome.NOT_HIDDEN
                if (alreadyLinked && !reserved) {
                    completePendingFirstCommitLocked()
                    if (trust.pendingLink == null) clearPendingInboundLinkWelcomesLocked()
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

    private suspend fun flushPendingInboundLinkWelcomesLocked() {
        val stores = deviceStores ?: return
        val pending = stores.loadPendingInboundLinkWelcomes()
        if (pending.isEmpty()) return
        val now = clock()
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
            val outcome = processGiftWrapLocked(wrap, fromPendingReplay = true)
            if (outcome != DeviceGroupRouteOutcome.DEFER_RETRY || groups.trust().pendingLink == null) {
                stores.removePendingInboundLinkWelcome(entry.eventId)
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
        val outcome = mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            engine.evictRejectedMaterializations()
            val groupId = event.groupId() ?: return@withLock DeviceGroupRouteOutcome.NOT_HIDDEN
            if (!groups.isOwnDeviceGroup(groupId)) return@withLock DeviceGroupRouteOutcome.NOT_HIDDEN
            if (!manager.isOwnEcho(event.id) && !manager.isTerminallyIngested(event.id)) {
                val stores = deviceStores
                val estimatedPayloadBytes = event.content.encodeToByteArray().size
                val hasCapacity = stores == null || (
                    stores.hasPendingSiblingWelcomeCapacityFor(estimatedPayloadBytes) &&
                        stores.hasPendingAppEventCapacityFor(estimatedPayloadBytes)
                    )
                if (!hasCapacity && !isNonApplicationGroupEventLocked(groupId, event)) {
                    if (retryPendingAppEventsLocked(onlyGroupId = groupId)) {
                        engine.withStateTransition { groups.refresh() }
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
                val persistedSiblingAtomically = capturedSiblingWelcome != null && stores != null
                val persistedAppEventAtomically = capturedAppEvent != null && stores != null
                when (result) {
                    is GroupEventResult.ApplicationMessage -> {
                        val siblingEntry = capturedSiblingWelcome
                        val appEntry = capturedAppEvent
                        if (siblingEntry != null) {
                            dispatchSiblingWelcomeLocked(siblingEntry, alreadyPersisted = persistedSiblingAtomically)
                        } else if (appEntry != null) {
                            dispatchPendingAppEventLocked(appEntry, alreadyPersisted = persistedAppEventAtomically)
                        }
                    }
                    is GroupEventResult.CommitProcessed -> {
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
                engine.withStateTransition { groups.refresh() }
                recordCurrentEpochLeafSlotsLocked(groupId)
                if (manager.inboundProcessor.openConvergencePasses().isNotEmpty()) {
                    engine.settleLater()
                }
                beforePeekOutboxInOnGroupEventHookForTest?.invoke()
                shouldFlushOutbox = groups.peekOutbox().isNotEmpty()
            }
            refreshSnapshotLocked()
            if (hasPendingContinuationsLocked()) {
                engine.schedulePendingDeviceGroupContinuationDrain()
            }
            DeviceGroupRouteOutcome.CONSUMED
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
                if (senderSlot.isEmpty() || senderSlot == groups.trust().ownSlot.lowercase() || roster.device(senderSlot) == null) {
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
                beforeAppEventDispatchForTest?.invoke(entry)
                try {
                    groups.onAppEvent(
                        entry.groupId,
                        entry.innerEventJson,
                        currentLeafIndex,
                        group.epoch,
                        now = clock(),
                    )
                } finally {
                    withContext(NonCancellable) {
                        engine.evictRejectedMaterializations()
                    }
                }
                AppEventDispatchOutcome.DROP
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
            logger.w("Device-group app event dispatch failed; retaining continuation ${entry.key}: ${t.message}", t)
            return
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
                    consumeIssuedKeyPackageLocked(kpStore, issued.ref)
                    dropPending()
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
                    consumeIssuedKeyPackageLocked(kpStore, issued.ref)
                    dropPending()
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
                        groups.refresh()
                        madeProgress = true
                    }
                }
                if (budgetExhausted || ackedIds.isEmpty()) break
            }

            val hasRemainder = mutex.withLock {
                if (!engine.isActive) {
                    false
                } else {
                    if (madeProgress) {
                        refreshSnapshotLocked()
                    }
                    groups.peekOutbox().isNotEmpty()
                }
            }
            if (hasRemainder) {
                scheduleOutboxRetry()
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

    private suspend fun onPairing(message: PairingMessage, createdAt: Long) {
        val now = clock()
        newDevice?.takeIf { it.sessionId == message.sessionId }?.let { session ->
            when (val event = session.receive(message, now)) {
                is NewDevicePairing.Event.Reveal -> {
                    val ack = publishRetained(session.sessionId, PairingPhase.REVEAL, event.reveal)
                    val emojis = session.code(now)?.map(SasEmojiSymbol::of).orEmpty()
                    newDevicePhase = NewDevicePairingPhase.Comparing(
                        sessionId = session.sessionId,
                        emojis = emojis,
                        otherDeviceConfirmed = false,
                        revealPendingAck = !ack,
                    )
                }
                NewDevicePairing.Event.PeerConfirmed -> {
                    val current = newDevicePhase
                    if (current is NewDevicePairingPhase.Comparing && current.sessionId == session.sessionId) {
                        newDevicePhase = current.copy(otherDeviceConfirmed = true)
                    }
                }
                is NewDevicePairing.Event.Linked -> {
                    groups.recordLink(event.link, now)
                    val ack = publishRetained(session.sessionId, PairingPhase.CONFIRM_NEW, event.confirm)
                    newDevicePhase = NewDevicePairingPhase.WaitingForWelcome(
                        sessionId = session.sessionId,
                        confirmPendingAck = !ack,
                    )
                }
                is NewDevicePairing.Event.Ended -> {
                    pendingPairingWraps.keys.filter { it.first == session.sessionId }.forEach { pendingPairingWraps.remove(it) }
                    groups.cancelLink(session.sessionId)
                    clearPendingInboundLinkWelcomesLocked()
                    event.cancel?.let { cancel ->
                        val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, now)
                        if (!publisher.publish(wrap, relays())) logger.w("Pairing ${cancel.kind} was not acknowledged")
                    }
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.of(event.reason))
                    newDevice = null
                }
                else -> Unit
            }
            return
        }
        val trust = groups.trust()
        if ((trust.unlinked || trust.pendingLink != null || newDevice != null) && message is PairingMessage.Request) {
            return
        }
        val pairing = existing()
        when (val event = pairing.receive(message, createdAt, now)) {
            is ExistingDevicePairing.Event.Requested -> {
                val request = message as PairingMessage.Request
                if (isOwnOrKnownDeviceRequestLocked(request)) {
                    pairing.cancel(event.sessionId)
                    return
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
                } else {
                    answerPairingLocked(event.sessionId)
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
            }
            is ExistingDevicePairing.Event.Linked -> {
                try {
                    approve(event)
                    incomingPrompts[event.link.sessionId]?.state = IncomingLinkRequestState.WaitingForFirstCommit
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Approving confirmed device link failed: ${t.message}", t)
                    incomingPrompts[event.link.sessionId]?.state =
                        IncomingLinkRequestState.Ended(DeviceLinkEndReason.LINK_FAILED)
                }
            }
            is ExistingDevicePairing.Event.Ended -> {
                pendingPairingWraps.keys.filter { it.first == event.sessionId }.forEach { pendingPairingWraps.remove(it) }
                event.cancel?.let { cancel ->
                    val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, now)
                    if (!publisher.publish(wrap, relays())) logger.w("Pairing ${cancel.kind} was not acknowledged")
                }
                incomingPrompts[event.sessionId]?.state =
                    IncomingLinkRequestState.Ended(DeviceLinkEndReason.of(event.reason))
                reconcileLivePromptsAfterChangeLocked(now)
            }
            else -> Unit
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

    private suspend fun approve(event: ExistingDevicePairing.Event.Linked) {
        val publication = publications[event.link.sessionId] ?: error("Confirmed link has no validated KeyPackage")
        val newDeviceSlot = publication.newDeviceSlot
        val prompt = incomingPrompts[event.link.sessionId]
        val newDeviceLabel = prompt?.approvedLabel ?: DEFAULT_NEW_DEVICE_LABEL
        val ownDeviceLabel = boundedDeviceLabel(defaultDeviceLabel()).ifBlank { "Device" }
        val staged = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            groups.approve(
                link = event.link,
                keyPackageMessage = publication.keyPackageBytes,
                newDeviceSlot = newDeviceSlot,
                label = newDeviceLabel,
                now = clock(),
                ownLabel = ownDeviceLabel,
            )
        }
        val epochBefore = manager.groupManager.getGroup(staged.nostrGroupId)?.epoch
        val minEpoch = if (staged.isFounding) 0L else (epochBefore ?: 0L) + 1L
        val keyPackageEventId = staged.linkKeyPackageEventId
        val relaySet = relays()
        val wrappedWelcome = if (staged.welcomeBytes != null && keyPackageEventId != null) {
            DeviceGroupDelivery.wrapWelcome(
                welcomeBytes = checkNotNull(staged.welcomeBytes),
                recipientPubKey = manager.signer.pubKey,
                keyPackageEventId = keyPackageEventId,
                relays = relaySet.toList(),
                nostrGroupId = staged.nostrGroupId,
                signer = manager.signer,
                createdAt = clock(),
            )
        } else {
            null
        }
        if (wrappedWelcome != null && deviceStores != null) {
            val expiresAt = DisappearingMessages.expirationOf(wrappedWelcome.giftWrapEvent.tags, clock()) ?: (clock() + 1)
            deviceStores.savePendingLinkWelcome(
                PendingLinkWelcome(
                    eventId = wrappedWelcome.giftWrapEvent.id,
                    nostrGroupId = staged.nostrGroupId,
                    minEpoch = minEpoch,
                    relays = relaySet.map { it.url },
                    expiresAt = expiresAt,
                    eventJson = wrappedWelcome.giftWrapEvent.toJson(),
                ),
            )
        }
        val applied = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) { groups.applyStaged(staged) }
        if (deviceStores != null) {
            flushPendingWelcomesLocked()
        } else if (applied.welcome != null && wrappedWelcome != null) {
            if (!publisher.publish(wrappedWelcome.giftWrapEvent, relaySet)) {
                logger.w("Device-link Welcome was not acknowledged")
            }
        }
    }

    private suspend fun flushPendingWelcomesLocked() {
        val stores = deviceStores ?: return
        val pending = stores.loadPendingLinkWelcomes()
        if (pending.isEmpty()) return
        val now = clock()
        for (entry in pending) {
            if (now >= entry.expiresAt) {
                stores.removePendingLinkWelcome(entry.eventId)
                continue
            }
            val group = manager.groupManager.getGroup(entry.nostrGroupId)
            if (group == null || group.epoch < entry.minEpoch) continue
            val targets = entry.relays.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }.toSet().ifEmpty { relays() }
            val event = Event.fromJson(entry.eventJson)
            if (publisher.publish(event, targets)) {
                stores.removePendingLinkWelcome(entry.eventId)
            } else {
                logger.w("Device-link Welcome ${entry.eventId.take(8)} was not acknowledged")
            }
        }
    }

    private suspend fun completePendingFirstCommitLocked() {
        engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            if (!groups.firstCommitDue()) return@withStateTransition
            val groupId = groups.deviceGroupNostrId() ?: return@withStateTransition
            if (!engine.gate.canPrepareLocalCommit(groupId)) return@withStateTransition
            groups.applyStaged(groups.stageFirstCommit())
        }
    }

    private suspend fun refreshSnapshotLocked(): Boolean {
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
                    )
                }
            }
            val thisDevice = items.firstOrNull { it.isThisDevice && it.status != DeviceRosterStatus.BEING_REMOVED }
            val beingRemoved = items.filter { it.status == DeviceRosterStatus.BEING_REMOVED }
            val others = items.filter { !it.isThisDevice && it.status != DeviceRosterStatus.BEING_REMOVED }

            val groupStable = deviceGroupId != null && lifecycle == GroupLifecycleState.STABLE
            val fullyLinked = trust.trustsDeviceGroup && !trust.unlinked && !firstCommitDue && groupStable

            val resolvedNewDevicePhase = resolveNewDevicePhaseLocked(trust, deviceGroupId, firstCommitDue, lifecycle, now)
            newDevicePhase = resolvedNewDevicePhase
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
            )
            if (manager.inboundProcessor.openConvergencePasses().isNotEmpty()) {
                engine.settleLater()
            }
            true
        } catch (e: CancellationException) {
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
                confirmPendingAck = (sid to PairingPhase.CONFIRM_NEW) in pendingPairingWraps,
            )
        }
        val session = newDevice
        if (session != null && current is NewDevicePairingPhase.WaitingForAnswer && current.sessionId == session.sessionId) {
            return current.copy(requestPendingAck = (session.sessionId to PairingPhase.REQUEST) in pendingPairingWraps)
        }
        if (session != null && current is NewDevicePairingPhase.Comparing) {
            val emojis = session.code(now)?.map(SasEmojiSymbol::of) ?: current.emojis
            return current.copy(
                emojis = emojis,
                revealPendingAck = (session.sessionId to PairingPhase.REVEAL) in pendingPairingWraps,
            )
        }
        return current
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
                        confirmPendingAck = (prompt.sessionId to PairingPhase.CONFIRM_EXISTING) in pendingPairingWraps,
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
