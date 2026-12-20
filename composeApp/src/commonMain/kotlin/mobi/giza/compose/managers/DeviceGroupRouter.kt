package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.MarmotInboundProcessor
import com.vitorpamplona.marmot.OutboundGroupEvent
import com.vitorpamplona.marmot.MarmotMissingProposalException
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.DeviceEntryV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterUpdateV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterV1
import com.vitorpamplona.marmot.appComponents.DeviceStatusV1
import com.vitorpamplona.marmot.appComponents.DeviceTagV1
import com.vitorpamplona.marmot.appComponents.MarmotGroupState
import com.vitorpamplona.marmot.appComponents.RosterOperationV1
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingest
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.accountSync.InvitationGeneration
import com.vitorpamplona.marmot.features.deviceGroup.DeviceGroupTrust
import com.vitorpamplona.marmot.features.deviceGroup.MarmotDeviceGroupManager
import com.vitorpamplona.marmot.features.devicePairing.CancelReason
import com.vitorpamplona.marmot.features.devicePairing.ExistingDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.NewDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.PairingEndReason
import com.vitorpamplona.marmot.features.devicePairing.PairingError
import com.vitorpamplona.marmot.features.devicePairing.PairingException
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.protocolCore.GroupLifecycleState
import com.vitorpamplona.mls.group.MlsGroupState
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.getPlatform
import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.KeyPackageByIdSync
import mobi.giza.compose.nostr.MarmotProfile

/** Production-path pairing and hidden-event routing for one engine and one account. */
@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRouter(
    private val engine: MarmotEngine,
    private val database: GizaDatabase,
    private val publisher: MarmotPublisher,
    private val deviceStores: DeviceGroupStores? = null,
    private val defaultDeviceLabel: () -> String = { getPlatform().defaultDeviceLabel },
    private val baseClock: () -> Long = { TimeUtils.now() },
) {
    internal var clockForTest: (() -> Long)? = null
    private fun clock(): Long = clockForTest?.invoke() ?: baseClock()
    private val logger = Logger.withTag("DeviceGroupRouter")
    private val manager: MarmotManager = requireNotNull(engine.manager)
    private val groups = requireNotNull(manager.deviceGroups)
    private val mutex = Mutex()
    private var newDevice: NewDevicePairing? = null
    private var existing: ExistingDevicePairing? = null
    private val publications = mutableMapOf<HexKey, Publication>()
    private val pendingPairingWraps = mutableMapOf<Pair<HexKey, PairingPhase>, GiftWrapEvent>()
    private val incomingPrompts = linkedMapOf<HexKey, IncomingPrompt>()
    private val keyPackageFetchRequested = hashSetOf<HexKey>()
    private val pendingRemovalSlots = hashSetOf<HexKey>()
    private val inventorySent = hashSetOf<HexKey>()
    private val inFlightInventorySlots = hashMapOf<HexKey, MutableSet<HexKey>>()
    private val unpersistedOutbox = linkedMapOf<HexKey, PendingDeviceGroupEvent>()
    private val unpersistedCriticalOutbox = linkedMapOf<HexKey, PendingDeviceGroupEvent>()
    private val catchupStateInMemory = linkedMapOf<HexKey, DeviceGroupCatchupState>()
    private val dispatchedInThisSessionIds = hashSetOf<String>()
    private val pendingRoomAdmissionsInMemory = linkedMapOf<HexKey, PendingRoomAdmission>()
    private val keyPackageRequestedAt = hashMapOf<HexKey, Long>()
    private var initialBroadcastDone = false
    private var lastRetagAt = 0L
    private var newDevicePhase: NewDevicePairingPhase = NewDevicePairingPhase.Idle
    private var linkedSessionId: HexKey? = null
    private val _state = MutableStateFlow(DeviceGroupSnapshot(ownerPublicKey = manager.signer.pubKey))
    val state: StateFlow<DeviceGroupSnapshot> = _state.asStateFlow()

    enum class GroupEventIngressResult {
        NOT_DEVICE_GROUP,
        HANDLED,
        RETRY_LATER,
    }

    private data class HiddenIngestOutcome(
        val result: MarmotIngestResult,
        val retryable: Boolean,
        val transientStorageOrMls: Boolean,
        val outerAuthenticated: Boolean,
        val appliedInMls: Boolean,
    )

    internal data class PendingAdmissionReservation(
        val routingId: HexKey,
        val alreadyPending: Boolean,
    )

    internal var readStateHookForTest: (suspend () -> Unit)? = null
    internal var keyPackageFetchHookForTest: (suspend (HexKey) -> Unit)? = null
    internal var beforeRequestAdmissionHookForTest: (suspend () -> Unit)? = null
    internal var beforeCriticalOutboxPersistHookForTest: (suspend () -> Unit)? = null
    internal var beforeRoomAdmittedPrepareHookForTest: (suspend () -> Unit)? = null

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
        label: String = defaultDeviceLabel(),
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
            val resolvedLabel = boundedDeviceLabel(label).ifBlank {
                boundedDeviceLabel(defaultDeviceLabel()).ifBlank { "Device" }
            }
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
            refreshSnapshotLocked()
        }
    }

    /** Periodic maintenance: expires timed-out sessions/links, retries pending wraps/Welcomes/first commit. */
    suspend fun tick() {
        engine.ensureRestored()
        // Pre-load ordinary MLS groups for any pending room admissions outside router.mutex lock order.
        val pendingAdmissionIds = runCatching {
            ((deviceStores?.loadPendingRoomAdmissions().orEmpty().map { it.routingId }) + pendingRoomAdmissionsInMemory.keys)
                .distinct()
        }.getOrDefault(emptyList())
        for (routingId in pendingAdmissionIds) {
            runCatching { engine.groupFor(routingId) }
        }
        mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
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
                    newDevicePhase = NewDevicePairingPhase.Ended(session.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    newDevice = null
                } ?: run {
                    if (session.endReason() == PairingEndReason.Timeout) {
                        groups.cancelLink(session.sessionId)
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
                    if (newDevicePhase is NewDevicePairingPhase.WaitingForWelcome ||
                        newDevicePhase is NewDevicePairingPhase.WaitingForOtherDevice
                    ) {
                        newDevicePhase = NewDevicePairingPhase.Ended(pending.link.sessionId, DeviceLinkEndReason.TIMED_OUT)
                    }
                }
            }
            groups.checkLinkDeadlines(now)?.let { staged ->
                groups.applyStaged(staged)
            }
            runStepLocked("retryPublishObligations") {
                retryManagerJsonObligationsLocked()
            }
            runStepLocked("flushPendingOutbox") {
                flushPendingOutboxLocked()
            }
            runStepLocked("replayPendingRoomAdmissions") {
                replayPendingRoomAdmissionsLocked()
            }
            runStepLocked("dispatchPendingCatchupSync") {
                dispatchPendingCatchupSyncLocked(now)
            }
            flushPendingWelcomesLocked()
            completePendingFirstCommitLocked()
            runStepLocked("evictRejectedMaterializations") {
                evictRejectedMaterializationsLocked()
            }
            groups.refresh()
            runLinkedDeviceMaintenanceLocked(now = now, includePeriodic = true)
            runStepLocked("evictRejectedMaterializations") {
                evictRejectedMaterializationsLocked()
            }
            refreshSnapshotLocked()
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
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            val staged = groups.stageRename(slot, trimmed) ?: return@withLock true.also { refreshSnapshotLocked() }
            val applied = groups.applyStaged(staged)
            refreshSnapshotLocked()
            applied.event != null
        }
    }

    /** Toggles `keepWhileInactive` for [slot] via a roster update Commit. */
    suspend fun setKeepWhileInactive(slot: HexKey, keepWhileInactive: Boolean): Boolean =
        updateDeviceFlag(slot, DeviceEntryV1.KEEP_WHILE_INACTIVE, keepWhileInactive)

    /** Toggles `addToAllChats` for [slot] via a roster update Commit. */
    suspend fun setAddToAllChats(slot: HexKey, addToAllChats: Boolean): Boolean {
        val applied = updateDeviceFlag(slot, DeviceEntryV1.ADD_TO_ALL_CHATS, addToAllChats)
        if (applied && addToAllChats) {
            mutex.withLock {
                if (engine.isActive) {
                    runLinkedDeviceMaintenanceLocked(now = clock(), includePeriodic = false)
                    refreshSnapshotLocked()
                }
            }
        }
        return applied
    }

    private suspend fun updateDeviceFlag(slot: HexKey, flag: Int, enabled: Boolean): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            val roster = checkNotNull(groups.roster()) { "Device roster is unavailable" }
            val entry = checkNotNull(roster.device(slot)) { "The roster does not list that device" }
            val nextSettings = if (enabled) {
                entry.settings or flag
            } else {
                entry.settings and flag.inv()
            }
            if (nextSettings == entry.settings) {
                refreshSnapshotLocked()
                return@withLock true
            }
            val renameId = RandomInstance.bytes(DeviceRosterV1.RENAME_ID_SIZE).toHexKey()
            val updated = entry.copy(settings = nextSettings, renameId = renameId)
            val update = DeviceRosterUpdateV1.of(listOf(RosterOperationV1.SetDevice(updated))).encode()
            val staged = manager.groupManager.stageAppDataUpdate(nostrId, DeviceRosterV1.COMPONENT_ID, update)
            val applied = groups.applyStaged(MarmotDeviceGroupManager.Staged(nostrId, staged))
            refreshSnapshotLocked()
            applied.event != null
        }
    }

    /** Removes a sibling device from the device group and strips its leaves from `0x800d` chats. */
    suspend fun removeDevice(slot: HexKey): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val trust = groups.trust()
            check(slot != trust.ownSlot) { "Cannot remove this device from itself" }
            val nostrId = groups.deviceGroupNostrId() ?: error("No trusted device group")
            check(engine.gate.canPrepareLocalCommit(nostrId)) {
                "Another device-group change is waiting for relay confirmation"
            }
            pendingRemovalSlots += slot
            try {
                val staged = groups.stageRemoveDevice(slot, clock())
                val applied = groups.applyStaged(staged)
                if (applied.event != null) {
                    pendingRemovalSlots -= slot
                    runStepLocked("remove gone devices from chats") {
                        groups.removeGoneDevicesFromChats()
                    }
                }
                refreshSnapshotLocked()
                applied.event != null
            } catch (t: Throwable) {
                pendingRemovalSlots -= slot
                refreshSnapshotLocked()
                throw t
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
                stores.clearPendingOutboxEvents()
            }
            groups.resetLocalCopy()
            newDevice = null
            existing = null
            publications.clear()
            pendingPairingWraps.clear()
            incomingPrompts.clear()
            pendingRemovalSlots.clear()
            keyPackageFetchRequested.clear()
            inventorySent.clear()
            inFlightInventorySlots.clear()
            unpersistedOutbox.clear()
            unpersistedCriticalOutbox.clear()
            catchupStateInMemory.clear()
            dispatchedInThisSessionIds.clear()
            pendingRoomAdmissionsInMemory.clear()
            keyPackageRequestedAt.clear()
            initialBroadcastDone = false
            lastRetagAt = 0L
            linkedSessionId = null
            newDevicePhase = NewDevicePairingPhase.Idle
            refreshSnapshotLocked()
        }
    }

    /** Records invitation generation when this device creates or joins an ordinary room. */
    suspend fun onRoomAdmitted(routingId: HexKey, founded: Boolean) {
        if (!engine.isActive) return
        // Fast path when already restored and recorded with no pending obligation: zero writes.
        val alreadyRecordedCleanly = mutex.withLock {
            if (!engine.isActive) return@withLock true
            manager.groupManager.getGroup(routingId) != null &&
                isRoomAdmissionAlreadyRecordedLocked(routingId, founded) &&
                !hasPendingRoomAdmissionLocked(routingId)
        }
        if (alreadyRecordedCleanly) return

        // Reserve durable admission BEFORE ensureRestored/groupFor or onChatAdmitted when stores
        // exist; fail closed rather than relying on an unpersisted in-memory marker.
        mutex.withLock {
            if (!engine.isActive) return@withLock
            if (manager.groupManager.getGroup(routingId) != null &&
                isRoomAdmissionAlreadyRecordedLocked(routingId, founded)
            ) {
                clearPendingRoomAdmissionLocked(routingId, allowDuringDrain = true)
                return@withLock
            }
            val durablyRecorded = recordPendingRoomAdmissionLocked(routingId, founded, allowDuringDrain = true)
            if (deviceStores != null && !durablyRecorded) {
                throw IllegalStateException("Pending device-group room admission storage unavailable or full for $routingId")
            }
        }
        runCatching {
            beforeRoomAdmittedPrepareHookForTest?.invoke()
            engine.ensureRestored()
            engine.groupFor(routingId)
        }.onFailure { t ->
            if (t is CancellationException) throw t
            logger.w("Device-group step 'onRoomAdmitted.prepare' failed: ${t.message}", t)
            return
        }
        mutex.withLock {
            if (!engine.isActive) return@withLock
            var cleared = false
            runStepLocked("onRoomAdmitted") {
                if (isRoomAdmissionAlreadyRecordedLocked(routingId, founded)) {
                    clearPendingRoomAdmissionLocked(routingId, allowDuringDrain = true)
                    cleared = true
                    return@runStepLocked
                }
                val trust = groups.trust()
                if (trust.trustsDeviceGroup && !trust.unlinked &&
                    !ensureCriticalOutboxCapacityLocked(1, ESTIMATED_CRITICAL_EVENT_BYTES)
                ) {
                    logger.w("Deferring onRoomAdmitted for $routingId: critical device-group outbox capacity unavailable")
                    return@runStepLocked
                }
                val preAdmitRelays = snapshotOrdinaryGroupRelaysLocked()
                groups.onChatAdmitted(routingId, founded = founded)
                val persisted = persistOutboxEventsOnlyLocked(
                    events = groups.drainOutbox(),
                    critical = true,
                    capturedRelays = preAdmitRelays,
                    allowDuringDrain = true,
                )
                if (persisted && unpersistedCriticalOutbox.isEmpty()) {
                    clearPendingRoomAdmissionLocked(routingId, allowDuringDrain = true)
                    cleared = true
                }
            }
            if (!cleared) {
                val retained = recordPendingRoomAdmissionLocked(routingId, founded, allowDuringDrain = true)
                if (deviceStores != null && !retained) {
                    logger.w("Durable retention of pending room admission failed after step error for $routingId")
                }
            }
            runStepLocked("onRoomAdmitted.flush") {
                flushPendingOutboxLocked()
            }
            runStepLocked("evictRejectedMaterializations") {
                evictRejectedMaterializationsLocked()
            }
            refreshSnapshotLocked()
        }
    }

    /**
     * Durably reserves a pending room-admission marker BEFORE a DB/MLS transaction commits so a full
     * or unavailable durable store fails closed without leaving half-committed room/invite state.
     */
    internal suspend fun reservePendingRoomAdmission(
        routingId: HexKey,
        founded: Boolean,
    ): PendingAdmissionReservation? {
        if (!engine.isActive) return null
        return mutex.withLock {
            if (!engine.isActive) return@withLock null
            val normalized = routingId.lowercase()
            val alreadyPending = hasPendingRoomAdmissionLocked(normalized)
            val durablyRecorded = recordPendingRoomAdmissionLocked(normalized, founded, allowDuringDrain = true)
            if (deviceStores != null && !durablyRecorded) {
                throw IllegalStateException("Pending device-group room admission storage unavailable or full for $routingId")
            }
            PendingAdmissionReservation(routingId = normalized, alreadyPending = alreadyPending)
        }
    }

    /** Releases a newly reserved room-admission marker when its preceding DB transaction rolled back. */
    internal suspend fun releaseReservedRoomAdmissionOnRollback(reservation: PendingAdmissionReservation?) {
        if (reservation == null || reservation.alreadyPending || !engine.isActive) return
        withContext(NonCancellable) {
            mutex.withLock {
                if (engine.isActive) {
                    clearPendingRoomAdmissionLocked(reservation.routingId, allowDuringDrain = true)
                }
            }
        }
    }

    /**
     * Completes a pre-reserved room admission after its DB/MLS transaction has already committed.
     * Any post-commit failure leaves the durable reservation in place for `tick()` retry rather than
     * throwing back into an already-committed caller (such as `inviteMember`'s failure-banner handler).
     */
    internal suspend fun completeReservedRoomAdmission(routingId: HexKey, founded: Boolean) {
        runCatching { onRoomAdmitted(routingId, founded = founded) }
            .onFailure { t ->
                if (t is CancellationException) throw t
                logger.w("Post-commit room admission follow-up deferred for $routingId: ${t.message}", t)
            }
    }

    /** Records an invitation-generation decline before this device leaves a room. */
    suspend fun beforeRoomLeave(routingId: HexKey) {
        if (!engine.isActive) return
        runCatching {
            engine.ensureRestored()
            engine.groupFor(routingId)
        }.onFailure { t ->
            if (t is CancellationException) throw t
            logger.w("Device-group step 'beforeRoomLeave.prepare' failed: ${t.message}", t)
            return
        }
        mutex.withLock {
            if (!engine.isActive) return@withLock
            val trust = groups.trust()
            if (trust.trustsDeviceGroup && !trust.unlinked) {
                if (hasPendingRoomAdmissionLocked(routingId)) {
                    if (!replayPendingRoomAdmissionsLocked(onlyRoutingId = routingId)) {
                        throw IllegalStateException(
                            "Pending room admission replay for $routingId blocked by critical outbox capacity; aborting room leave",
                        )
                    }
                }
                if (!ensureCriticalOutboxCapacityLocked(1, ESTIMATED_CRITICAL_EVENT_BYTES)) {
                    throw IllegalStateException("Critical device-group outbox capacity unavailable; aborting room leave for $routingId")
                }
                val preLeaveRelays = snapshotOrdinaryGroupRelaysLocked()
                val leaveEvents = groups.recordLeave(routingId, clock())
                persistOutboxEventsOnlyLocked(
                    events = leaveEvents,
                    critical = true,
                    capturedRelays = preLeaveRelays,
                    allowDuringDrain = true,
                    throwOnFailure = true,
                )
                runStepLocked("beforeRoomLeave.drainOutbox") {
                    persistOutboxEventsOnlyLocked(
                        events = groups.drainOutbox(),
                        critical = true,
                        capturedRelays = preLeaveRelays,
                        allowDuringDrain = true,
                    )
                }
                runStepLocked("beforeRoomLeave.flush") {
                    flushPendingOutboxLocked()
                }
            }
            refreshSnapshotLocked()
        }
    }

    /** Retries any durably persisted device-link Welcomes whose Add commits have applied. */
    suspend fun flushPendingWelcomes() = mutex.withLock {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        flushPendingWelcomesLocked()
        refreshSnapshotLocked()
    }

    /** Completes a pending post-Welcome first Commit if the device group is ready to stage it. */
    internal suspend fun completePendingFirstCommit() = mutex.withLock {
        check(engine.isActive) { "The profile's Marmot engine has been retired" }
        completePendingFirstCommitLocked()
        refreshSnapshotLocked()
    }

    /** Waits for any in-flight router operation to leave its critical section during retirement. */
    internal suspend fun awaitIdle() = mutex.withLock {}

    /** Handles pairing and a reserved device-link Welcome; ordinary wraps return false. */
    suspend fun onGiftWrap(wrap: GiftWrapEvent): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            DeviceGroupDelivery.unwrapPairing(wrap, manager.signer)?.let { received ->
                onPairing(received.message, received.createdAt)
                refreshSnapshotLocked()
                return@withLock true
            }
            val welcome = DeviceGroupDelivery.unwrapWelcome(wrap, manager.signer) ?: return@withLock false
            val reserved = groups.isReservedForLink(welcome.keyPackageEventId())
            val confirmedGroup = welcome.nostrGroupId()?.let { groups.isOwnDeviceGroup(it) } == true
            if (!reserved && !confirmedGroup) return@withLock false
            val activeSessionId = newDevice?.sessionId ?: groups.trust().pendingLink?.link?.sessionId
            try {
                when (val result = manager.ingestWelcome(welcome)) {
                    is MarmotIngestResult.JoinedGroup -> {
                        newDevice = null
                        linkedSessionId = activeSessionId
                        newDevicePhase = NewDevicePairingPhase.FinishingFirstCommit(activeSessionId)
                        completePendingFirstCommitLocked()
                    }
                    is MarmotIngestResult.Failure -> {
                        logger.w("Device-link Welcome failed closed: ${result.message}")
                    }
                    else -> {
                        completePendingFirstCommitLocked()
                    }
                }
            } finally {
                runStepLocked("evictRejectedMaterializations") {
                    evictRejectedMaterializationsLocked()
                }
                refreshSnapshotLocked()
            }
            true
        }
    }

    /** Handles hidden kind:445 traffic before ordinary indexing, with no generic-storage fallback. */
    suspend fun onGroupEvent(event: GroupEvent): Boolean =
        onGroupEventIngress(event) != GroupEventIngressResult.NOT_DEVICE_GROUP

    /**
     * Routes a hidden kind:445 event, distinguishing non-device-group traffic from processed vs
     * retry-later hidden events so sync does not fall through to generic indexing and retryable
     * arrivals record durable catch-up retry state instead of local untrusted ciphertext queues.
     */
    suspend fun onGroupEventIngress(event: GroupEvent): GroupEventIngressResult {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val groupId = event.groupId() ?: return@withLock GroupEventIngressResult.NOT_DEVICE_GROUP
            if (!groups.isOwnDeviceGroup(groupId)) return@withLock GroupEventIngressResult.NOT_DEVICE_GROUP
            val now = clock()
            val (neededSlots, neededBytes) = requiredCriticalBudgetLocked(groupId, event)
            if (!ensureCriticalOutboxCapacityLocked(neededSlots, neededBytes)) {
                recordRetryableCatchupLocked(
                    groupId = groupId,
                    eventId = event.id,
                    eventCreatedAt = event.createdAt,
                    now = now,
                    countsAsAttemptFailure = false,
                    outerAuthenticated = false,
                    allowDuringDrain = true,
                )
                refreshSnapshotLocked()
                return@withLock GroupEventIngressResult.RETRY_LATER
            }
            val existingCatchup = loadCatchupStateLocked(groupId)
            val existingTarget = existingCatchup?.let { st ->
                st.unresolvedEvents.firstOrNull { it.eventId == event.id }
                    ?: st.exhaustedEvents.firstOrNull { it.eventId == event.id }
            }
            val hadUnappliedFailure = existingTarget != null && !existingTarget.appliedInMls
            val outcome = ingestHiddenGroupEventLocked(event, bypassPoisonedDedup = hadUnappliedFailure)
            if (outcome.retryable) {
                recordRetryableCatchupLocked(
                    groupId = groupId,
                    eventId = event.id,
                    eventCreatedAt = event.createdAt,
                    now = now,
                    countsAsAttemptFailure = outcome.transientStorageOrMls,
                    outerAuthenticated = outcome.outerAuthenticated,
                    appliedInMls = outcome.appliedInMls,
                    allowDuringDrain = true,
                )
                refreshSnapshotLocked()
                return@withLock GroupEventIngressResult.RETRY_LATER
            }
            runPostIngestMaintenanceLocked()
            val isAlreadyMergedIgnored =
                outcome.result is MarmotIngestResult.Ignored && outcome.result.reason == "already merged"
            val acceptedEvent = outcome.result is MarmotIngestResult.Commit ||
                outcome.result is MarmotIngestResult.ProposalStaged ||
                outcome.result is MarmotIngestResult.Message ||
                outcome.result is MarmotIngestResult.JoinedGroup ||
                (outcome.result is MarmotIngestResult.Ignored &&
                    outcome.result.reason in ACCEPTED_IGNORED_REASONS &&
                    (!isAlreadyMergedIgnored || !hadUnappliedFailure))
            var shouldDispatchFollowup = false
            if (acceptedEvent) {
                val epochUnlocked = outcome.result is MarmotIngestResult.Commit ||
                    outcome.result is MarmotIngestResult.ProposalStaged
                val currentEpoch = if (epochUnlocked) currentDeviceGroupEpochLocked() else null
                val boundedTs = event.createdAt.coerceIn(0L, now.coerceAtLeast(0L))
                updateCatchupStateLocked(groupId, allowDuringDrain = true) { prev ->
                    val settledCursor = maxOf(prev?.settledCursorCreatedAt ?: 0L, boundedTs)
                    val remainingUnresolved = prev?.unresolvedEvents?.filterNot { it.eventId == event.id }.orEmpty()
                    val remainingExhausted = prev?.exhaustedEvents?.filterNot { it.eventId == event.id }.orEmpty()
                    if (epochUnlocked) {
                        val (rearmed, evictedMin) = appendBoundedCatchupTargets(
                            existing = remainingUnresolved,
                            incoming = remainingExhausted,
                            maxSize = DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS,
                        )
                        val rearmedFallback = if (rearmed.isNotEmpty()) {
                            listOfNotNull(prev?.fallbackSince, evictedMin).minOrNull()
                        } else {
                            null
                        }
                        if (rearmed.isNotEmpty()) {
                            shouldDispatchFollowup = true
                        }
                        DeviceGroupCatchupState(
                            groupId = groupId.lowercase(),
                            settledCursorCreatedAt = settledCursor,
                            fallbackSince = rearmedFallback,
                            retryNeeded = rearmed.isNotEmpty(),
                            epochAtArm = currentEpoch,
                            consecutiveFailures = 0,
                            nextRetryAt = 0L,
                            dispatchedAt = prev?.dispatchedAt ?: 0L,
                            activeRequestIds = prev?.activeRequestIds.orEmpty(),
                            unresolvedEvents = rearmed,
                            exhaustedEvents = emptyList(),
                        )
                    } else if (prev != null) {
                        val doneNow = remainingUnresolved.isEmpty() && prev.activeRequestIds.isEmpty()
                        prev.copy(
                            settledCursorCreatedAt = settledCursor,
                            fallbackSince = if (doneNow && remainingExhausted.isEmpty()) null else prev.fallbackSince,
                            retryNeeded = if (doneNow) false else prev.retryNeeded,
                            consecutiveFailures = if (doneNow) 0 else prev.consecutiveFailures,
                            nextRetryAt = if (doneNow) 0L else prev.nextRetryAt,
                            unresolvedEvents = remainingUnresolved,
                            exhaustedEvents = remainingExhausted,
                        )
                    } else {
                        DeviceGroupCatchupState(
                            groupId = groupId.lowercase(),
                            settledCursorCreatedAt = settledCursor,
                        )
                    }
                }
            } else {
                // Terminal non-accepted outcome (e.g. malformed inner MLS payload): remove from
                // unresolved/exhausted sets without advancing settledCursorCreatedAt.
                updateCatchupStateLocked(groupId, allowDuringDrain = true) { prev ->
                    if (prev == null) return@updateCatchupStateLocked null
                    val remainingUnresolved = prev.unresolvedEvents.filterNot { it.eventId == event.id }
                    val remainingExhausted = prev.exhaustedEvents.filterNot { it.eventId == event.id }
                    val doneNow = remainingUnresolved.isEmpty() && prev.activeRequestIds.isEmpty()
                    prev.copy(
                        fallbackSince = if (doneNow && remainingExhausted.isEmpty()) null else prev.fallbackSince,
                        retryNeeded = if (doneNow) false else prev.retryNeeded,
                        consecutiveFailures = if (doneNow) 0 else prev.consecutiveFailures,
                        nextRetryAt = if (doneNow) 0L else prev.nextRetryAt,
                        unresolvedEvents = remainingUnresolved,
                        exhaustedEvents = remainingExhausted,
                    )
                }
            }
            if (shouldDispatchFollowup) {
                runStepLocked("dispatchPendingCatchupSync") {
                    dispatchPendingCatchupSyncLocked(clock(), forceImmediate = true)
                }
            }
            refreshSnapshotLocked()
            GroupEventIngressResult.HANDLED
        }
    }

    private suspend fun currentDeviceGroupEpochLocked(): Long? =
        groups.deviceGroupNostrId()?.let { gid ->
            runCatching { manager.groupManager.currentEpoch(gid) }.getOrNull()
        }

    private fun clampCatchupSince(eventCreatedAt: Long, now: Long): Long {
        val floor = (now - MAX_CATCHUP_LOOKBACK_SECS).coerceAtLeast(0L)
        return eventCreatedAt.coerceIn(floor, now.coerceAtLeast(floor))
    }

    private fun appendBoundedCatchupTargets(
        existing: List<PendingCatchupTarget>,
        incoming: List<PendingCatchupTarget>,
        maxSize: Int = DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS,
    ): Pair<List<PendingCatchupTarget>, Long?> {
        val mergedById = linkedMapOf<String, PendingCatchupTarget>()
        fun mergeInto(target: PendingCatchupTarget) {
            val prev = mergedById.remove(target.eventId)
            val combined = if (prev == null) {
                target
            } else {
                PendingCatchupTarget(
                    eventId = target.eventId,
                    createdAt = minOf(prev.createdAt, target.createdAt),
                    capacityDeferred = prev.capacityDeferred || target.capacityDeferred,
                    outerAuthenticated = prev.outerAuthenticated || target.outerAuthenticated,
                    appliedInMls = prev.appliedInMls || target.appliedInMls,
                )
            }
            mergedById[target.eventId] = combined
        }
        existing.forEach(::mergeInto)
        incoming.forEach(::mergeInto)
        val merged = mergedById.values.toMutableList()
        if (merged.size <= maxSize) return merged to null

        fun isPriority(t: PendingCatchupTarget): Boolean =
            t.capacityDeferred || t.outerAuthenticated || t.appliedInMls

        var evictedMinCreatedAt: Long? = null
        // Evict oldest unauthenticated/non-capacity-deferred targets first so spam cannot push
        // authenticated, MLS-applied, or capacity-deferred targets out of the bounded set.
        val iterator = merged.iterator()
        while (merged.size > maxSize && iterator.hasNext()) {
            val candidate = iterator.next()
            if (!isPriority(candidate)) {
                evictedMinCreatedAt = evictedMinCreatedAt?.let { minOf(it, candidate.createdAt) } ?: candidate.createdAt
                iterator.remove()
            }
        }
        while (merged.size > maxSize && merged.isNotEmpty()) {
            val dropped = merged.removeAt(0)
            evictedMinCreatedAt = evictedMinCreatedAt?.let { minOf(it, dropped.createdAt) } ?: dropped.createdAt
        }
        return merged to evictedMinCreatedAt
    }

    private fun mergeCatchupStates(
        durable: DeviceGroupCatchupState?,
        inMemory: DeviceGroupCatchupState?,
    ): DeviceGroupCatchupState? {
        if (durable == null) return inMemory
        if (inMemory == null) return durable
        val mergedSettled = listOfNotNull(durable.settledCursorCreatedAt, inMemory.settledCursorCreatedAt).maxOrNull()
        val (mergedUnresolved, evictedUnresolvedMin) = appendBoundedCatchupTargets(
            existing = durable.unresolvedEvents,
            incoming = inMemory.unresolvedEvents,
        )
        val unresolvedIds = mergedUnresolved.mapTo(hashSetOf()) { it.eventId }
        val (mergedExhausted, evictedExhaustedMin) = appendBoundedCatchupTargets(
            existing = durable.exhaustedEvents.filterNot { it.eventId in unresolvedIds },
            incoming = inMemory.exhaustedEvents.filterNot { it.eventId in unresolvedIds },
        )
        val mergedFallback = listOfNotNull(
            durable.fallbackSince,
            inMemory.fallbackSince,
            evictedUnresolvedMin,
            evictedExhaustedMin,
        ).minOrNull()
        val mergedActive = (durable.activeRequestIds + inMemory.activeRequestIds)
            .distinct()
            .takeLast(DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS)
        return durable.copy(
            settledCursorCreatedAt = mergedSettled,
            fallbackSince = mergedFallback,
            retryNeeded = durable.retryNeeded || inMemory.retryNeeded,
            epochAtArm = inMemory.epochAtArm ?: durable.epochAtArm,
            consecutiveFailures = maxOf(durable.consecutiveFailures, inMemory.consecutiveFailures),
            nextRetryAt = maxOf(durable.nextRetryAt, inMemory.nextRetryAt),
            dispatchedAt = maxOf(durable.dispatchedAt, inMemory.dispatchedAt),
            activeRequestIds = mergedActive,
            unresolvedEvents = mergedUnresolved,
            exhaustedEvents = mergedExhausted,
        )
    }

    private suspend fun loadCatchupStateLocked(groupId: HexKey): DeviceGroupCatchupState? =
        loadAllCatchupStatesLocked()[groupId.lowercase()]

    private suspend fun updateCatchupStateLocked(
        groupId: HexKey,
        allowDuringDrain: Boolean = false,
        transform: (DeviceGroupCatchupState?) -> DeviceGroupCatchupState?,
    ): DeviceGroupCatchupState? {
        val normalized = groupId.lowercase()
        return withContext(NonCancellable) {
            val stores = deviceStores
            if (stores != null) {
                runCatching {
                    stores.updateCatchupState(normalized, allowDuringDrain = allowDuringDrain) { durable ->
                        transform(mergeCatchupStates(durable, catchupStateInMemory[normalized]))
                    }
                }.onSuccess {
                    catchupStateInMemory.remove(normalized)
                }.onFailure { t ->
                    logger.w("Failed to update catch-up state for $normalized: ${t.message}", t)
                    val updated = transform(catchupStateInMemory[normalized])?.copy(groupId = normalized)
                    if (updated == null) {
                        catchupStateInMemory.remove(normalized)
                    } else {
                        catchupStateInMemory[normalized] = updated
                    }
                }.getOrElse { catchupStateInMemory[normalized] }
            } else {
                val updated = transform(catchupStateInMemory[normalized])?.copy(groupId = normalized)
                if (updated == null) {
                    catchupStateInMemory.remove(normalized)
                } else {
                    catchupStateInMemory[normalized] = updated
                }
                updated
            }
        }
    }

    private suspend fun loadAllCatchupStatesLocked(): Map<HexKey, DeviceGroupCatchupState> {
        val merged = linkedMapOf<HexKey, DeviceGroupCatchupState>()
        deviceStores?.let { stores ->
            runCatching { stores.loadCatchupStates() }
                .onFailure { logger.w("Failed to load catch-up states: ${it.message}", it) }
                .getOrNull()
                ?.forEach { (gid, st) -> merged[gid.lowercase()] = st }
        }
        catchupStateInMemory.forEach { (gid, st) ->
            val key = gid.lowercase()
            merged[key] = mergeCatchupStates(merged[key], st) ?: st
        }
        return merged
    }

    private suspend fun recordRetryableCatchupLocked(
        groupId: HexKey,
        eventId: HexKey,
        eventCreatedAt: Long,
        now: Long,
        countsAsAttemptFailure: Boolean,
        outerAuthenticated: Boolean,
        appliedInMls: Boolean = false,
        allowDuringDrain: Boolean = false,
    ) {
        val normalized = groupId.lowercase()
        val clamped = clampCatchupSince(eventCreatedAt, now)
        val currentEpoch = currentDeviceGroupEpochLocked()
        updateCatchupStateLocked(normalized, allowDuringDrain = allowDuringDrain) { prev ->
            val sameEpoch = prev?.epochAtArm == currentEpoch
            val prevFailures = if (sameEpoch) (prev?.consecutiveFailures ?: 0) else 0
            val prevNextRetryAt = if (sameEpoch) (prev?.nextRetryAt ?: 0L) else 0L
            // Always preserve prior unresolved and exhausted targets across epoch boundaries; on
            // epoch change re-arm exhausted targets back into unresolved so recovery resumes cleanly.
            val prevUnresolved = if (sameEpoch) {
                prev?.unresolvedEvents.orEmpty()
            } else {
                appendBoundedCatchupTargets(
                    existing = prev?.unresolvedEvents.orEmpty(),
                    incoming = prev?.exhaustedEvents.orEmpty(),
                ).first
            }
            val prevExhausted = if (sameEpoch) prev?.exhaustedEvents.orEmpty() else emptyList()
            val prevActive = prev?.activeRequestIds.orEmpty()
            val prevDispatchedAt = if (sameEpoch) (prev?.dispatchedAt ?: 0L) else 0L

            val exhaustedEntry = if (sameEpoch) prevExhausted.firstOrNull { it.eventId == eventId } else null
            if (countsAsAttemptFailure && sameEpoch) {
                val unauthenticatedFloodSuppression = !outerAuthenticated && prevFailures >= MAX_CATCHUP_RETRIES
                if (now < prevNextRetryAt && (exhaustedEntry != null || unauthenticatedFloodSuppression)) {
                    val target = PendingCatchupTarget(
                        eventId = eventId,
                        createdAt = exhaustedEntry?.createdAt?.let { minOf(it, clamped) } ?: clamped,
                        capacityDeferred = exhaustedEntry?.capacityDeferred ?: false,
                        outerAuthenticated = (exhaustedEntry?.outerAuthenticated == true) || outerAuthenticated,
                        appliedInMls = (exhaustedEntry?.appliedInMls == true) || appliedInMls,
                    )
                    val (updatedExhausted, evictedExhaustedMin) = appendBoundedCatchupTargets(
                        existing = prevExhausted,
                        incoming = listOf(target),
                    )
                    return@updateCatchupStateLocked DeviceGroupCatchupState(
                        groupId = normalized,
                        settledCursorCreatedAt = prev?.settledCursorCreatedAt,
                        fallbackSince = listOfNotNull(prev?.fallbackSince, evictedExhaustedMin).minOrNull(),
                        retryNeeded = prevUnresolved.isNotEmpty(),
                        epochAtArm = currentEpoch,
                        consecutiveFailures = maxOf(prevFailures, MAX_CATCHUP_RETRIES),
                        nextRetryAt = prevNextRetryAt,
                        dispatchedAt = prevDispatchedAt,
                        activeRequestIds = prevActive,
                        unresolvedEvents = prevUnresolved,
                        exhaustedEvents = updatedExhausted,
                    )
                }
            }

            val resetAfterCooldown = sameEpoch && countsAsAttemptFailure && prevFailures >= MAX_CATCHUP_RETRIES && now >= prevNextRetryAt
            val nextFailures = when {
                !sameEpoch -> 0
                !countsAsAttemptFailure -> prevFailures
                resetAfterCooldown -> if (exhaustedEntry != null) MAX_CATCHUP_RETRIES - 1 else 0
                else -> prevFailures
            }
            val nextRetryTimer = when {
                !sameEpoch -> 0L
                !countsAsAttemptFailure -> prevNextRetryAt
                resetAfterCooldown -> now
                else -> prevNextRetryAt
            }
            val existingTarget = prevUnresolved.firstOrNull { it.eventId == eventId }
                ?: prevExhausted.firstOrNull { it.eventId == eventId }
            val updatedTarget = PendingCatchupTarget(
                eventId = eventId,
                createdAt = existingTarget?.createdAt?.let { minOf(it, clamped) } ?: clamped,
                capacityDeferred = !countsAsAttemptFailure || (existingTarget?.capacityDeferred == true),
                outerAuthenticated = (existingTarget?.outerAuthenticated == true) || outerAuthenticated,
                appliedInMls = (existingTarget?.appliedInMls == true) || appliedInMls,
            )
            val (nextUnresolved, evictedUnresolvedMin) = appendBoundedCatchupTargets(
                existing = prevUnresolved,
                incoming = listOf(updatedTarget),
            )
            val (epochCarryoverFallback) = if (!sameEpoch) {
                appendBoundedCatchupTargets(
                    existing = prev?.unresolvedEvents.orEmpty(),
                    incoming = prev?.exhaustedEvents.orEmpty(),
                ).second to Unit
            } else {
                null to Unit
            }
            val nextFallback = if (prev?.settledCursorCreatedAt == null) {
                listOfNotNull(prev?.fallbackSince, epochCarryoverFallback, evictedUnresolvedMin, clamped).minOrNull()
            } else {
                listOfNotNull(prev.fallbackSince, epochCarryoverFallback, evictedUnresolvedMin).minOrNull()
            }
            val nextExhausted = prevExhausted.filterNot { it.eventId == eventId }
            DeviceGroupCatchupState(
                groupId = normalized,
                settledCursorCreatedAt = prev?.settledCursorCreatedAt,
                fallbackSince = nextFallback,
                retryNeeded = true,
                epochAtArm = currentEpoch,
                consecutiveFailures = nextFailures,
                nextRetryAt = nextRetryTimer,
                dispatchedAt = prevDispatchedAt,
                activeRequestIds = prevActive,
                unresolvedEvents = nextUnresolved,
                exhaustedEvents = nextExhausted,
            )
        }
    }

    private suspend fun clearPendingCatchupSinceLocked(
        groupId: HexKey,
        allowDuringDrain: Boolean = false,
    ) {
        updateCatchupStateLocked(groupId, allowDuringDrain = allowDuringDrain) { null }
    }

    private fun requiredCriticalBudgetLocked(deviceGroupId: HexKey, event: GroupEvent): Pair<Int, Int> {
        val activeOrdinaryChats = manager.groupManager.activeGroupIds().count { !it.equals(deviceGroupId, ignoreCase = true) }
        val payloadBoundedChats = minOf(activeOrdinaryChats, (event.content.length / 64).coerceAtLeast(1))
        val maxSlots = deviceStores?.maxCriticalOutboxEvents
            ?: (DeviceGroupStores.MAX_CRITICAL_OUTBOX_EVENTS_PER_SHARD * DeviceGroupStores.MAX_CRITICAL_OUTBOX_SHARDS)
        val maxBytes = deviceStores?.maxCriticalOutboxBytes
            ?: (DeviceGroupStores.MAX_SNAPSHOT_BYTES * DeviceGroupStores.MAX_CRITICAL_OUTBOX_SHARDS)
        val neededSlots = (payloadBoundedChats + 4).coerceIn(4, maxSlots)
        val neededBytes = (neededSlots.toLong() * ESTIMATED_CRITICAL_EVENT_BYTES)
            .coerceAtMost(maxBytes.toLong())
            .toInt()
        return neededSlots to neededBytes
    }

    private fun isRetryablePostDecryptFailure(failure: MarmotIngestResult.Failure): Boolean {
        val cause = failure.cause
        if (cause is MarmotMissingProposalException ||
            cause?.let(MarmotMissingProposalException::isMissingProposal) == true
        ) {
            return true
        }
        return failure.message.contains("references unknown proposal", ignoreCase = true) ||
            failure.message.contains("references a proposal not received yet", ignoreCase = true) ||
            failure.message.contains("is ahead of local epoch", ignoreCase = true)
    }

    private fun isRetryableFailure(failure: MarmotIngestResult.Failure): Boolean {
        if (isRetryablePostDecryptFailure(failure)) return true
        val cause = failure.cause
        val causeName = cause?.let { it::class.simpleName }.orEmpty()
        val causeMsg = cause?.message.orEmpty()
        return causeName.contains("SQLite", ignoreCase = true) ||
            causeMsg.contains("sqlite", ignoreCase = true) ||
            causeMsg.contains("database is locked", ignoreCase = true)
    }

    private suspend fun replayPoisonedGroupEventLocked(event: GroupEvent): MarmotIngestResult {
        val freshInbound = MarmotInboundProcessor(manager.groupManager, manager.keyPackageRotationManager)
        val replayed = freshInbound.processGroupEvent(event)
        val mapped = when (replayed) {
            is GroupEventResult.CommitProcessed -> MarmotIngestResult.Commit(replayed)
            is GroupEventResult.ProposalStaged ->
                MarmotIngestResult.ProposalStaged(replayed.groupId, replayed.senderLeafIndex)
            is GroupEventResult.ApplicationMessage -> MarmotIngestResult.Message(replayed)
            is GroupEventResult.UndecryptableOuterLayer ->
                MarmotIngestResult.UndecryptableOuter(replayed.groupId, replayed.retainedEpochCount)
            is GroupEventResult.CommitPending -> MarmotIngestResult.Ignored("commit held for convergence")
            is GroupEventResult.AppMessageOnCandidateBranch ->
                MarmotIngestResult.Ignored("app message on a candidate branch")
            is GroupEventResult.Duplicate -> MarmotIngestResult.Ignored("already merged")
            is GroupEventResult.RefusedByLifecycle -> MarmotIngestResult.Ignored("refused by group lifecycle")
            is GroupEventResult.Error -> MarmotIngestResult.Failure(replayed.message, replayed.cause)
        }
        if (mapped is MarmotIngestResult.Commit ||
            mapped is MarmotIngestResult.ProposalStaged ||
            mapped is MarmotIngestResult.Message
        ) {
            groups.refresh()
        }
        return mapped
    }

    private suspend fun ingestHiddenGroupEventLocked(
        event: GroupEvent,
        bypassPoisonedDedup: Boolean = false,
    ): HiddenIngestOutcome {
        val preIngestRelays = snapshotOrdinaryGroupRelaysLocked()
        var criticalPersistOk = false
        val result = try {
            val initial = manager.ingest(event)
            val resolved = if (
                bypassPoisonedDedup &&
                initial is MarmotIngestResult.Ignored &&
                initial.reason == "already merged"
            ) {
                replayPoisonedGroupEventLocked(event)
            } else {
                initial
            }
            if (resolved is MarmotIngestResult.Failure) {
                logger.w("Hidden group event failed closed: ${resolved.message}")
            }
            resolved
        } finally {
            runStepLocked("drain outbox") {
                criticalPersistOk = persistOutboxEventsOnlyLocked(
                    events = groups.drainOutbox(),
                    critical = true,
                    capturedRelays = preIngestRelays,
                    allowDuringDrain = true,
                ) && unpersistedCriticalOutbox.isEmpty()
            }
            runStepLocked("evictRejectedMaterializations") {
                evictRejectedMaterializationsLocked()
            }
        }
        val isPoisonedDuplicate =
            bypassPoisonedDedup &&
                result is MarmotIngestResult.Ignored &&
                result.reason == "already merged"
        val transientMls = when (result) {
            is MarmotIngestResult.UndecryptableOuter -> true
            is MarmotIngestResult.Ignored ->
                isPoisonedDuplicate ||
                    result.reason == "commit held for convergence" ||
                    result.reason == "app message on a candidate branch"
            is MarmotIngestResult.Failure -> isRetryableFailure(result)
            else -> false
        }
        val appliedInMls = !transientMls && (
            result is MarmotIngestResult.Commit ||
                result is MarmotIngestResult.ProposalStaged ||
                result is MarmotIngestResult.Message ||
                result is MarmotIngestResult.JoinedGroup
            )
        val outerAuthenticated = appliedInMls ||
            (result is MarmotIngestResult.Ignored && !isPoisonedDuplicate &&
                (result.reason == "commit held for convergence" ||
                    result.reason == "app message on a candidate branch")) ||
            (result is MarmotIngestResult.Failure && isRetryablePostDecryptFailure(result))
        return HiddenIngestOutcome(
            result = result,
            retryable = !criticalPersistOk || transientMls,
            transientStorageOrMls = transientMls,
            outerAuthenticated = outerAuthenticated,
            appliedInMls = appliedInMls,
        )
    }

    private suspend fun runPostIngestMaintenanceLocked() {
        runStepLocked("flushPendingOutbox") {
            flushPendingOutboxLocked()
        }
        val now = clock()
        completePendingFirstCommitLocked()
        runLinkedDeviceMaintenanceLocked(now = now, includePeriodic = false)
        runStepLocked("evictRejectedMaterializations") {
            evictRejectedMaterializationsLocked()
        }
    }

    private fun catchupBackoffSecs(attemptNumber: Int): Long = when {
        attemptNumber <= 1 -> CATCHUP_BACKOFF_1_SECS
        attemptNumber == 2 -> CATCHUP_BACKOFF_2_SECS
        else -> CATCHUP_BACKOFF_3_SECS
    }

    private suspend fun dispatchPendingCatchupSyncLocked(now: Long, forceImmediate: Boolean = false) {
        val allStates = loadAllCatchupStatesLocked()
        if (allStates.values.none {
                it.retryNeeded ||
                    (it.exhaustedEvents.isNotEmpty() && (forceImmediate || now >= it.nextRetryAt))
            }
        ) {
            return
        }

        val reqDao = database.synchronizeNostrEventRequestDao()
        val trackedIds = allStates.values.flatMap { it.activeRequestIds }.distinct()
        val trackedById = HashMap<String, SynchronizeNostrEventRequest>(trackedIds.size)
        for (chunk in trackedIds.chunked(500)) {
            reqDao.getByIds(chunk).forEach { req -> trackedById[req.id] = req }
        }
        val targetRelays = relays().map { it.url }.distinct()
        val owner = manager.signer.pubKey.lowercase()
        val nowInstant = Instant.fromEpochSeconds(now)

        for ((groupId, initialState) in allStates) {
            var state = initialState
            if (!state.retryNeeded) {
                if (state.exhaustedEvents.isEmpty() || (!forceImmediate && now < state.nextRetryAt)) {
                    continue
                }
                if (!groups.isOwnDeviceGroup(groupId)) {
                    clearPendingCatchupSinceLocked(groupId, allowDuringDrain = true)
                    continue
                }
                val promoted = updateCatchupStateLocked(groupId, allowDuringDrain = true) { prev ->
                    val base = prev ?: state
                    val (rearmedUnresolved, evictedMin) = appendBoundedCatchupTargets(
                        existing = base.unresolvedEvents,
                        incoming = base.exhaustedEvents,
                        maxSize = DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS,
                    )
                    if (rearmedUnresolved.isEmpty()) return@updateCatchupStateLocked base
                    base.copy(
                        fallbackSince = listOfNotNull(base.fallbackSince, evictedMin).minOrNull(),
                        retryNeeded = true,
                        consecutiveFailures = MAX_CATCHUP_RETRIES - 1,
                        nextRetryAt = now,
                        activeRequestIds = emptyList(),
                        unresolvedEvents = rearmedUnresolved,
                        exhaustedEvents = emptyList(),
                    )
                } ?: continue
                if (!promoted.retryNeeded) continue
                state = promoted
            }
            if (!groups.isOwnDeviceGroup(groupId)) {
                clearPendingCatchupSinceLocked(groupId, allowDuringDrain = true)
                continue
            }

            // Reconcile any previously tracked active requests (including stale "sent" rows left
            // behind after crashes or dead sockets).
            var anyPending = false
            var anyLiveSent = false
            for (reqId in state.activeRequestIds) {
                val req = trackedById[reqId] ?: continue
                when (req.status) {
                    "pending" -> anyPending = true
                    "sent" -> {
                        val isOrphanedFromPriorSession = req.id !in dispatchedInThisSessionIds
                        val isStaleInSession = state.dispatchedAt > 0L && (now - state.dispatchedAt) >= STALE_SENT_TIMEOUT_SECS
                        if (isOrphanedFromPriorSession || isStaleInSession) {
                            reqDao.markCompleteIfSent(req.id, "complete", nowInstant)
                        } else {
                            anyLiveSent = true
                        }
                    }
                }
            }
            if (!forceImmediate && (anyPending || anyLiveSent)) {
                continue
            }

            // Only clear retry debt when no unresolved events remain and the tracked requests are done.
            if (state.activeRequestIds.isNotEmpty() && state.unresolvedEvents.isEmpty()) {
                updateCatchupStateLocked(groupId, allowDuringDrain = true) { prev ->
                    prev?.copy(
                        fallbackSince = if (prev.exhaustedEvents.isEmpty()) null else prev.fallbackSince,
                        retryNeeded = false,
                        consecutiveFailures = 0,
                        nextRetryAt = 0L,
                        dispatchedAt = 0L,
                        activeRequestIds = emptyList(),
                    )
                }
                continue
            }

            // Bounded retries: once the final attempt finished without resolving unresolvedEvents,
            // transition to cooldown and stop arming catch-up until epoch change or cooldown expiry.
            if (state.consecutiveFailures >= MAX_CATCHUP_RETRIES && state.activeRequestIds.isNotEmpty()) {
                val cooldownUntil = maxOf(state.nextRetryAt, now + EXHAUSTED_COOLDOWN_SECS)
                updateCatchupStateLocked(groupId, allowDuringDrain = true) { prev ->
                    prev?.let {
                        val (mergedExhausted, evictedExhaustedMin) = appendBoundedCatchupTargets(
                            existing = it.exhaustedEvents,
                            incoming = it.unresolvedEvents,
                            maxSize = DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS,
                        )
                        it.copy(
                            fallbackSince = listOfNotNull(it.fallbackSince, evictedExhaustedMin).minOrNull(),
                            retryNeeded = false,
                            nextRetryAt = cooldownUntil,
                            dispatchedAt = 0L,
                            activeRequestIds = emptyList(),
                            unresolvedEvents = emptyList(),
                            exhaustedEvents = mergedExhausted,
                        )
                    }
                }
                continue
            }

            if (targetRelays.isEmpty()) continue
            if (!forceImmediate && now < state.nextRetryAt) continue
            if (!ensureCriticalOutboxCapacityLocked(4, 4 * ESTIMATED_CRITICAL_EVENT_BYTES)) {
                break
            }

            val attemptNumber = (state.consecutiveFailures + 1).coerceAtMost(MAX_CATCHUP_RETRIES)
            val minAuth = state.unresolvedEvents
                .filter { it.outerAuthenticated || it.capacityDeferred }
                .minOfOrNull { it.createdAt }
            val minAll = state.unresolvedEvents.minOfOrNull { it.createdAt }
            val unauthFloor = (now - MAX_UNAUTH_ATTEMPT1_LOOKBACK_SECS).coerceAtLeast(0L)
            val boundedUnauthFallback = listOfNotNull(minAll, state.fallbackSince)
                .minOrNull()
                ?.coerceIn(unauthFloor, now.coerceAtLeast(unauthFloor))
                ?: now
            val baseCursor = when {
                state.consecutiveFailures == 0 ->
                    listOfNotNull(state.settledCursorCreatedAt, minAuth).minOrNull() ?: boundedUnauthFallback
                state.consecutiveFailures == 1 ->
                    listOfNotNull(state.settledCursorCreatedAt, minAll, state.fallbackSince).minOrNull() ?: now
                state.settledCursorCreatedAt == null ->
                    (now - MAX_CATCHUP_LOOKBACK_SECS).coerceAtLeast(0L)
                else ->
                    listOfNotNull(state.settledCursorCreatedAt, minAll, state.fallbackSince).minOrNull() ?: now
            }
            val effectiveSince = (baseCursor - CATCHUP_CLOCK_SKEW_SECS).coerceAtLeast(0L)
            val filter = SynchronizationFilter(
                kinds = arrayOf(GroupEvent.KIND),
                tags = mapOf("h" to listOf(groupId)),
                since = Instant.fromEpochSeconds(effectiveSince),
            )
            val newRequests = targetRelays.map { relayUrl ->
                SynchronizeNostrEventRequest(
                    purpose = DEVICE_GROUP_CATCHUP_PURPOSE,
                    status = "pending",
                    relayURL = relayUrl,
                    level = 0,
                    synchronizationFilters = arrayOf(filter),
                    ownerPublicKey = owner,
                    createdAt = nowInstant,
                    updatedAt = nowInstant,
                )
            }
            reqDao.insert(newRequests)
            val newIds = newRequests.map { it.id }
            dispatchedInThisSessionIds.addAll(newIds)
            val nextRetry = now + catchupBackoffSecs(attemptNumber)
            updateCatchupStateLocked(groupId, allowDuringDrain = true) { prev ->
                (prev ?: state).copy(
                    retryNeeded = true,
                    consecutiveFailures = attemptNumber,
                    nextRetryAt = nextRetry,
                    dispatchedAt = now,
                    activeRequestIds = newIds.takeLast(DeviceGroupStores.MAX_CATCHUP_TRACKED_IDS),
                )
            }
        }
    }

    private suspend fun recordPendingRoomAdmissionLocked(
        routingId: HexKey,
        founded: Boolean,
        allowDuringDrain: Boolean = false,
    ): Boolean {
        val entry = PendingRoomAdmission(routingId = routingId.lowercase(), founded = founded)
        return withContext(NonCancellable) {
            val stores = deviceStores
            if (stores == null) {
                val existing = pendingRoomAdmissionsInMemory[entry.routingId]
                pendingRoomAdmissionsInMemory[entry.routingId] = entry.copy(
                    founded = (existing?.founded == true) || entry.founded,
                )
                return@withContext true
            }
            val persisted = runCatching { stores.enqueuePendingRoomAdmission(entry, allowDuringDrain = allowDuringDrain) }
                .onFailure { logger.w("Failed to persist pending room admission for $routingId: ${it.message}", it) }
                .getOrDefault(false)
            if (persisted) {
                pendingRoomAdmissionsInMemory.remove(entry.routingId)
            }
            persisted
        }
    }

    private suspend fun clearPendingRoomAdmissionLocked(
        routingId: HexKey,
        allowDuringDrain: Boolean = false,
    ) {
        val normalized = routingId.lowercase()
        pendingRoomAdmissionsInMemory.remove(normalized)
        withContext(NonCancellable) {
            val stores = deviceStores
            if (stores != null) {
                runCatching { stores.removePendingRoomAdmission(normalized, allowDuringDrain = allowDuringDrain) }
                    .onFailure { logger.w("Failed to remove pending room admission for $normalized: ${it.message}", it) }
            }
        }
    }

    private suspend fun loadAllPendingRoomAdmissionsLocked(): List<PendingRoomAdmission> {
        val merged = linkedMapOf<HexKey, PendingRoomAdmission>()
        deviceStores?.loadPendingRoomAdmissions()?.forEach { entry ->
            val key = entry.routingId.lowercase()
            val prev = merged[key]
            merged[key] = PendingRoomAdmission(key, (prev?.founded == true) || entry.founded)
        }
        pendingRoomAdmissionsInMemory.values.forEach { entry ->
            val key = entry.routingId.lowercase()
            val prev = merged[key]
            merged[key] = PendingRoomAdmission(key, (prev?.founded == true) || entry.founded)
        }
        return merged.values.toList()
    }

    private suspend fun hasPendingRoomAdmissionLocked(routingId: HexKey): Boolean {
        val normalized = routingId.lowercase()
        if (normalized in pendingRoomAdmissionsInMemory) return true
        return deviceStores?.hasPendingRoomAdmission(normalized) == true
    }

    private suspend fun isRoomAdmissionAlreadyRecordedLocked(routingId: HexKey, founded: Boolean): Boolean {
        if (unpersistedCriticalOutbox.isNotEmpty()) return false
        val group = manager.groupManager.getGroup(routingId) ?: return false
        val mlsId = group.groupId.toHexKey()
        val syncState = deviceStores?.accountSync?.load() ?: return false
        val currentGen = InvitationGeneration.compute(
            manager.signer.pubKey.hexToByteArray(),
            group.saveState().groupContext.toTlsBytes(),
        ).toHexKey()
        return syncState.generations[mlsId] == currentGen &&
            (!founded || syncState.held("$mlsId/invite/$currentGen") != null)
    }

    private suspend fun replayPendingRoomAdmissionsLocked(onlyRoutingId: HexKey? = null): Boolean {
        val target = onlyRoutingId?.lowercase()
        val pending = loadAllPendingRoomAdmissionsLocked()
            .filter { target == null || it.routingId == target }
        if (pending.isEmpty()) return true
        val trust = groups.trust()
        for (entry in pending) {
            val loadedGroup = manager.groupManager.getGroup(entry.routingId) ?: run {
                val restored = runCatching { engine.groupFor(entry.routingId) }
                if (restored.isFailure) {
                    val t = restored.exceptionOrNull()
                    if (t is CancellationException) throw t
                    logger.w("Failed to restore room ${entry.routingId} for pending admission replay: ${t?.message}", t)
                    return false
                }
                restored.getOrNull()
            }
            if (loadedGroup == null) {
                clearPendingRoomAdmissionLocked(entry.routingId, allowDuringDrain = true)
                continue
            }
            if (isRoomAdmissionAlreadyRecordedLocked(entry.routingId, entry.founded)) {
                clearPendingRoomAdmissionLocked(entry.routingId, allowDuringDrain = true)
                continue
            }
            if (trust.trustsDeviceGroup && !trust.unlinked &&
                !ensureCriticalOutboxCapacityLocked(1, ESTIMATED_CRITICAL_EVENT_BYTES)
            ) {
                return false
            }
            val preAdmitRelays = snapshotOrdinaryGroupRelaysLocked()
            groups.onChatAdmitted(entry.routingId, founded = entry.founded)
            val persisted = persistOutboxEventsOnlyLocked(
                events = groups.drainOutbox(),
                critical = true,
                capturedRelays = preAdmitRelays,
                allowDuringDrain = true,
            )
            if (!persisted || unpersistedCriticalOutbox.isNotEmpty()) return false
            clearPendingRoomAdmissionLocked(entry.routingId, allowDuringDrain = true)
        }
        return true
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
        val newDeviceLabel = prompt?.approvedLabel
            ?: boundedDeviceLabel(defaultDeviceLabel()).ifBlank { "Device" }
        val ownDeviceLabel = boundedDeviceLabel(defaultDeviceLabel()).ifBlank { "Device" }
        val staged = groups.approve(
            link = event.link,
            keyPackageMessage = publication.keyPackageBytes,
            newDeviceSlot = newDeviceSlot,
            label = newDeviceLabel,
            now = clock(),
            ownLabel = ownDeviceLabel,
        )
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
        val applied = groups.applyStaged(staged)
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
        if (!groups.firstCommitDue()) return
        val groupId = groups.deviceGroupNostrId() ?: return
        if (!engine.gate.canPrepareLocalCommit(groupId)) return
        groups.applyStaged(groups.stageFirstCommit())
    }

    private suspend inline fun runStepLocked(name: String, crossinline block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.w("Device-group step '$name' failed: ${t.message}", t)
        }
    }

    private suspend fun retryManagerJsonObligationsLocked() {
        val grouped = engine.gate.allPending().groupBy { it.groupId }
        if (grouped.isEmpty()) return
        val signerKey = manager.signer.pubKey
        for ((groupId, obligations) in grouped) {
            val ownsGroup = groups.isOwnDeviceGroup(groupId) || runCatching {
                val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(groupId)
                database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom?.userPublicKey.equals(
                    signerKey,
                    ignoreCase = true,
                )
            }.getOrDefault(false)
            if (!ownsGroup) continue
            val allJsonEvents = obligations.all { obligation ->
                val bytes = obligation.outboundBytes
                bytes.isNotEmpty() &&
                    bytes[0] == '{'.code.toByte() &&
                    runCatching { Event.fromJson(bytes.decodeToString()) }.isSuccess
            }
            if (!allJsonEvents) continue
            manager.retryPendingPublishObligations(onlyGroupId = groupId)
        }
    }

    private suspend fun evictRejectedMaterializationsLocked() {
        val routedStore = engine.store as? RoutedMlsGroupStateStore ?: return
        val rejected = routedStore.snapshotRejectedMaterializations()
        if (rejected.isEmpty()) return
        val ownDeviceGroupId = groups.deviceGroupNostrId()?.lowercase()
        for ((routingId, expectedGeneration) in rejected) {
            if (ownDeviceGroupId != null && routingId.equals(ownDeviceGroupId, ignoreCase = true)) {
                routedStore.clearRejectedMaterialization(routingId, expectedGeneration = expectedGeneration)
                continue
            }
            val shouldSkip = try {
                routedStore.isStoredDeviceGroup(routingId) ||
                    database.chatRoomDao().exists(database.marmotRoutingDao().chatRoomIdFor(routingId))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to verify materialization status for $routingId: ${t.message}", t)
                continue
            }
            if (shouldSkip) {
                routedStore.clearRejectedMaterialization(routingId, expectedGeneration = expectedGeneration)
                continue
            }
            val evictionCtx = RoutedMlsGroupStateStore.RejectedEvictionContext(
                routingId = routingId,
                expectedGeneration = expectedGeneration,
            )
            try {
                withContext(evictionCtx) {
                    manager.groupManager.removeGroupState(routingId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Failed to evict unmaterialized group $routingId: ${t.message}", t)
                continue
            }
            if (evictionCtx.foundPersistedRoom) {
                try {
                    engine.groupFor(routingId)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Failed to re-adopt rematerialized room $routingId: ${t.message}", t)
                }
            }
        }
    }

    private suspend fun snapshotOrdinaryGroupRelaysLocked(): Map<HexKey, List<String>> {
        val ownDeviceGroupId = groups.deviceGroupNostrId()?.lowercase()
        val out = hashMapOf<HexKey, List<String>>()
        for (gid in manager.groupManager.activeGroupIds()) {
            val normalized = gid.lowercase()
            if (ownDeviceGroupId != null && normalized == ownDeviceGroupId) continue
            val relays = runCatching { manager.groupRelays(gid).map { it.url }.distinct() }.getOrNull().orEmpty()
            if (relays.isNotEmpty()) out[normalized] = relays
        }
        return out
    }

    private suspend fun persistUnpersistedOutboxLocked(allowDuringDrain: Boolean = false) {
        val stores = deviceStores ?: return
        if (unpersistedCriticalOutbox.isNotEmpty()) {
            val criticalRoom = stores.remainingCriticalOutboxCapacity()
            var remainingCriticalBytes = stores.remainingCriticalOutboxBytes()
            if (criticalRoom > 0 && remainingCriticalBytes > 0) {
                val criticalBatch = mutableListOf<PendingDeviceGroupEvent>()
                for (entry in unpersistedCriticalOutbox.values) {
                    if (criticalBatch.size >= criticalRoom) break
                    val entryBytes = DeviceGroupStores.estimatedEncodedEntryBytes(entry) +
                        DeviceGroupStores.OUTBOX_HEADER_BYTES
                    if (entryBytes > remainingCriticalBytes) break
                    criticalBatch += entry
                    remainingCriticalBytes -= entryBytes
                }
                if (criticalBatch.isNotEmpty()) {
                    stores.enqueuePendingCriticalOutboxEvents(criticalBatch, allowDuringDrain = allowDuringDrain)
                    criticalBatch.forEach { unpersistedCriticalOutbox.remove(it.eventId) }
                }
            }
        }
        if (unpersistedOutbox.isNotEmpty()) {
            val regularRoom = stores.remainingOutboxCapacity()
            val existingRegularBytes = stores.pendingOutboxSnapshotBytes()
            var remainingRegularBytes = (
                DeviceGroupStores.MAX_SNAPSHOT_BYTES -
                    if (existingRegularBytes == 0) DeviceGroupStores.OUTBOX_HEADER_BYTES else existingRegularBytes
                ).coerceAtLeast(0)
            if (regularRoom > 0 && remainingRegularBytes > 0) {
                val regularBatch = mutableListOf<PendingDeviceGroupEvent>()
                for (entry in unpersistedOutbox.values) {
                    if (regularBatch.size >= regularRoom) break
                    val entryBytes = DeviceGroupStores.estimatedEncodedEntryBytes(entry)
                    if (entryBytes > remainingRegularBytes) break
                    regularBatch += entry
                    remainingRegularBytes -= entryBytes
                }
                if (regularBatch.isNotEmpty()) {
                    stores.enqueuePendingOutboxEvents(regularBatch, allowDuringDrain = allowDuringDrain)
                    regularBatch.forEach { unpersistedOutbox.remove(it.eventId) }
                }
            }
        }
    }

    private suspend fun ensureCriticalOutboxCapacityLocked(
        requiredSlots: Int,
        estimatedAdditionalBytes: Int,
    ): Boolean {
        val stores = deviceStores ?: return true
        val clampedSlots = requiredSlots.coerceAtMost(stores.maxCriticalOutboxEvents)
        val clampedBytes = estimatedAdditionalBytes.coerceAtMost(stores.maxCriticalOutboxBytes)
        suspend fun hasRoom(): Boolean {
            val freeSlots = stores.remainingCriticalOutboxCapacity() - unpersistedCriticalOutbox.size
            if (freeSlots < clampedSlots) return false
            val pendingUnpersistedBytes = unpersistedCriticalOutbox.values.sumOf {
                DeviceGroupStores.estimatedEncodedEntryBytes(it) + DeviceGroupStores.OUTBOX_HEADER_BYTES
            }
            val freeBytes = stores.remainingCriticalOutboxBytes() - pendingUnpersistedBytes
            return freeBytes >= clampedBytes
        }
        if (hasRoom()) return true
        flushPendingOutboxLocked()
        return hasRoom()
    }

    private suspend fun persistOutboxEventsOnlyLocked(
        events: List<OutboundGroupEvent>,
        critical: Boolean = false,
        capturedRelays: Map<HexKey, List<String>> = emptyMap(),
        allowDuringDrain: Boolean = false,
        throwOnFailure: Boolean = false,
    ): Boolean {
        if (events.isEmpty()) return true
        val ownDeviceGroupId = groups.deviceGroupNostrId()?.lowercase()
        val criticalIds = mutableListOf<HexKey>()
        for (outbound in events) {
            val normalizedGid = outbound.nostrGroupId.lowercase()
            val isCritical = critical ||
                ownDeviceGroupId == null ||
                normalizedGid != ownDeviceGroupId
            val targetRelays = if (ownDeviceGroupId == null || normalizedGid != ownDeviceGroupId) {
                capturedRelays[normalizedGid]
                    ?: runCatching { manager.groupRelays(outbound.nostrGroupId).map { it.url }.distinct() }
                        .getOrNull()
                        .orEmpty()
            } else {
                emptyList()
            }
            val entry = PendingDeviceGroupEvent(
                eventId = outbound.signedEvent.id,
                nostrGroupId = normalizedGid,
                eventJson = outbound.signedEvent.toJson(),
                targetRelays = targetRelays,
            )
            if (isCritical) {
                unpersistedCriticalOutbox[entry.eventId] = entry
                unpersistedOutbox.remove(entry.eventId)
                criticalIds += entry.eventId
            } else if (entry.eventId !in unpersistedCriticalOutbox) {
                unpersistedOutbox[entry.eventId] = entry
            }
        }
        if (criticalIds.isNotEmpty()) {
            beforeCriticalOutboxPersistHookForTest?.invoke()
        }
        var persistThrew = false
        withContext(NonCancellable) {
            if (throwOnFailure) {
                persistUnpersistedOutboxLocked(allowDuringDrain = allowDuringDrain)
            } else {
                runCatching { persistUnpersistedOutboxLocked(allowDuringDrain = allowDuringDrain) }
                    .onFailure {
                        persistThrew = true
                        logger.w("Failed to persist device-group outbox batch: ${it.message}", it)
                    }
            }
        }
        if (throwOnFailure && deviceStores != null && criticalIds.any { it in unpersistedCriticalOutbox }) {
            error("Critical device-group outbox could not durably persist leave events")
        }
        return !persistThrew && (deviceStores == null || criticalIds.none { it in unpersistedCriticalOutbox })
    }

    private suspend fun persistAndFlushOutboxLocked(
        events: List<OutboundGroupEvent>,
        critical: Boolean = false,
        capturedRelays: Map<HexKey, List<String>> = emptyMap(),
    ): Boolean {
        persistOutboxEventsOnlyLocked(
            events = events,
            critical = critical,
            capturedRelays = capturedRelays,
        )
        return flushPendingOutboxLocked()
    }

    private suspend fun drainAndPersistOutboxLocked(
        critical: Boolean = false,
        capturedRelays: Map<HexKey, List<String>> = emptyMap(),
    ): Boolean = persistAndFlushOutboxLocked(
        events = groups.drainOutbox(),
        critical = critical,
        capturedRelays = capturedRelays,
    )

    private fun markInventoryEventAckedLocked(eventId: HexKey) {
        val iterator = inFlightInventorySlots.entries.iterator()
        while (iterator.hasNext()) {
            val (slot, ids) = iterator.next()
            if (ids.remove(eventId) && ids.isEmpty()) {
                inventorySent.add(slot)
                iterator.remove()
            }
        }
    }

    private fun clearDroppedInventoryEventLocked(eventId: HexKey) {
        val iterator = inFlightInventorySlots.entries.iterator()
        while (iterator.hasNext()) {
            val (_, ids) = iterator.next()
            if (eventId in ids) {
                iterator.remove()
            }
        }
    }

    private suspend fun hasOutboxBackpressureLocked(): Boolean {
        val stores = deviceStores
        val count = (stores?.pendingOutboxCount() ?: 0) + unpersistedOutbox.size
        if (count >= DeviceGroupStores.MAX_PENDING_OUTBOX_EVENTS) return true
        if (stores != null) {
            val existingBytes = stores.pendingOutboxSnapshotBytes()
            val pendingBytes = unpersistedOutbox.values.sumOf {
                DeviceGroupStores.estimatedEncodedEntryBytes(it)
            }
            val remainingBytes = DeviceGroupStores.MAX_SNAPSHOT_BYTES -
                (if (existingBytes == 0) DeviceGroupStores.OUTBOX_HEADER_BYTES else existingBytes) -
                pendingBytes
            if (remainingBytes < ESTIMATED_CRITICAL_EVENT_BYTES) return true
        }
        return false
    }

    private suspend fun flushPendingOutboxLocked(): Boolean {
        val stores = deviceStores
        val fallbackRelays = relays()
        if (fallbackRelays.isEmpty()) return false
        val ownDeviceGroupId = groups.deviceGroupNostrId()?.lowercase()
        val attemptedThisPass = hashSetOf<HexKey>()
        var allAccepted = true

        suspend fun removeEntry(entryId: HexKey, fromStore: Boolean, critical: Boolean) {
            if (fromStore && stores != null) {
                if (critical) {
                    stores.removePendingCriticalOutboxEvent(entryId, allowDuringDrain = true)
                } else {
                    stores.removePendingOutboxEvent(entryId, allowDuringDrain = true)
                }
            } else {
                if (critical) {
                    unpersistedCriticalOutbox.remove(entryId)
                } else {
                    unpersistedOutbox.remove(entryId)
                }
            }
        }

        suspend fun publishAndSettle(
            entries: List<PendingDeviceGroupEvent>,
            fromStore: Boolean,
            critical: Boolean,
        ) {
            for (entry in entries) {
                if (!attemptedThisPass.add(entry.eventId)) continue
                val event = runCatching { Event.fromJson(entry.eventJson) as? GroupEvent }.getOrNull()
                if (event == null) {
                    removeEntry(entry.eventId, fromStore = fromStore, critical = critical)
                    clearDroppedInventoryEventLocked(entry.eventId)
                    continue
                }
                val targetRelays = entry.targetRelays
                    .mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }
                    .toSet()
                    .ifEmpty {
                        entry.nostrGroupId
                            .takeIf { it != ownDeviceGroupId }
                            ?.let { groupId ->
                                runCatching { manager.groupRelays(groupId).toSet() }.getOrNull()?.takeIf { it.isNotEmpty() }
                            }
                            ?: fallbackRelays
                    }
                val ack = try {
                    publisher.publish(event, targetRelays)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Device-group outbound kind=${event.kind} publish failed: ${t.message}", t)
                    false
                }
                if (ack) {
                    removeEntry(entry.eventId, fromStore = fromStore, critical = critical)
                    markInventoryEventAckedLocked(entry.eventId)
                } else {
                    allAccepted = false
                }
            }
        }

        if (stores != null) {
            publishAndSettle(stores.loadPendingCriticalOutboxEvents(), fromStore = true, critical = true)
            publishAndSettle(stores.loadPendingOutboxEvents(), fromStore = true, critical = false)
            if (unpersistedCriticalOutbox.isNotEmpty() || unpersistedOutbox.isNotEmpty()) {
                withContext(NonCancellable) {
                    runCatching { persistUnpersistedOutboxLocked() }
                        .onFailure { logger.w("Failed to flush unpersisted outbox events: ${it.message}", it) }
                }
                publishAndSettle(stores.loadPendingCriticalOutboxEvents(), fromStore = true, critical = true)
                publishAndSettle(stores.loadPendingOutboxEvents(), fromStore = true, critical = false)
            }
        }
        if (unpersistedCriticalOutbox.isNotEmpty()) {
            publishAndSettle(unpersistedCriticalOutbox.values.toList(), fromStore = false, critical = true)
        }
        if (unpersistedOutbox.isNotEmpty()) {
            publishAndSettle(unpersistedOutbox.values.toList(), fromStore = false, critical = false)
        }
        val storesCriticalEmpty = stores?.loadPendingCriticalOutboxEvents()?.isEmpty() != false
        val storesRegularEmpty = stores?.loadPendingOutboxEvents()?.isEmpty() != false
        return allAccepted &&
            storesCriticalEmpty &&
            storesRegularEmpty &&
            unpersistedCriticalOutbox.isEmpty() &&
            unpersistedOutbox.isEmpty()
    }

    private suspend fun requestKeyPackagesWithCooldownLocked(slot: HexKey, now: Long) {
        val last = keyPackageRequestedAt[slot]
        if (last != null && now - last < KEY_PACKAGE_REQUEST_COOLDOWN_SECS) return
        keyPackageRequestedAt[slot] = now
        val req = groups.requestKeyPackages(slot, REQUESTED_KEY_PACKAGES, now)
        persistAndFlushOutboxLocked(listOf(req))
    }

    private suspend fun publishSiblingAddLocked(add: MarmotDeviceGroupManager.SiblingAdd, now: Long) {
        persistAndFlushOutboxLocked(add.deviceGroupEvents)
        for (missingSlot in add.missing) {
            requestKeyPackagesWithCooldownLocked(missingSlot, now)
        }
    }

    private suspend fun addNewDeviceToChatsAndReportLocked(now: Long) {
        val trust = groups.trust()
        for (approval in trust.approvals) {
            if (approval.outcome != DeviceGroupTrust.Outcome.MADE) continue
            val adds = groups.addNewDeviceToChats(approval.slot, now)
            adds.forEach { publishSiblingAddLocked(it, now) }
            if (groups.heldFrom(approval.slot, now) == 0) {
                requestKeyPackagesWithCooldownLocked(approval.slot, now)
            }
            if (approval.slot !in inventorySent && approval.slot !in inFlightInventorySlots) {
                val inventoryEvents = groups.chatInventory(approval.slot, now, now)
                if (inventoryEvents.isNotEmpty()) {
                    inFlightInventorySlots[approval.slot] = inventoryEvents.mapTo(linkedSetOf()) { it.signedEvent.id }
                    persistAndFlushOutboxLocked(inventoryEvents)
                }
            }
        }
    }

    private suspend fun runLinkedDeviceMaintenanceLocked(now: Long, includePeriodic: Boolean) {
        val trust = groups.trust()
        if (!trust.trustsDeviceGroup || trust.unlinked || groups.firstCommitDue()) return
        val hasPeerDevices = (groups.roster()?.devices?.size ?: 0) > 1
        val backpressured = hasOutboxBackpressureLocked()
        if (hasPeerDevices && !initialBroadcastDone && !backpressured) {
            initialBroadcastDone = true
            runStepLocked("initial broadcast") {
                persistAndFlushOutboxLocked(groups.broadcastDue(now, start = true))
            }
        }
        if (includePeriodic) {
            if (hasPeerDevices && !backpressured) {
                runStepLocked("heartbeat") {
                    groups.heartbeatDue(now)?.let { heartbeat ->
                        if (persistAndFlushOutboxLocked(listOf(heartbeat))) {
                            groups.heartbeatSent(now)
                        }
                    }
                }
            }
            runStepLocked("inactivity") {
                groups.stageInactivity(now)?.let { groups.applyStaged(it) }
            }
            runStepLocked("removed records") {
                groups.expireRemovedRecords(now)?.let { groups.applyStaged(it) }
            }
            runStepLocked("departures") {
                val gone = groups.pendingDepartures()
                gone.forEach { groups.applyStaged(groups.stageRemoveDevice(it, now)) }
            }
        }
        runStepLocked("removeGoneDevicesFromChats") {
            groups.removeGoneDevicesFromChats()
        }
        if (!backpressured) {
            runStepLocked("topUpSiblings") {
                persistAndFlushOutboxLocked(groups.topUpSiblings(now))
            }
            runStepLocked("addNewDeviceToChats") {
                addNewDeviceToChatsAndReportLocked(now)
            }
            runStepLocked("fillMissingChats") {
                val fill = groups.fillMissingChats(now)
                persistAndFlushOutboxLocked(fill.claims)
                fill.adds.forEach { publishSiblingAddLocked(it, now) }
            }
            runStepLocked("siblingWelcomeRepairs") {
                persistAndFlushOutboxLocked(groups.siblingWelcomeRepairs(now))
            }
        }
        runStepLocked("ownEntryRefresh") {
            groups.stageOwnEntryRefresh()?.let { groups.applyStaged(it) }
        }
        runStepLocked("editRecovery") {
            groups.stageEditRecovery()?.let { groups.applyStaged(it) }
        }
        if (includePeriodic) {
            if (lastRetagAt == 0L || now - lastRetagAt >= RETAG_INTERVAL_SECS) {
                lastRetagAt = now
                runStepLocked("retagOwnLeaves") {
                    groups.retagOwnLeaves()
                }
            }
            if (hasPeerDevices && !backpressured) {
                runStepLocked("periodic broadcast") {
                    persistAndFlushOutboxLocked(groups.broadcastDue(now))
                }
            }
        }
        // Phase 3b (historyDeliveries / importKeptHistory) intentionally stays disabled in Phase 3a.
        runStepLocked("drainOutbox") {
            drainAndPersistOutboxLocked()
        }
    }

    private suspend fun buildChatSyncSummaryLocked(deviceGroupId: HexKey?, isLinked: Boolean): DeviceChatSyncSummary {
        val rooms = database.chatRoomDao().getChatRoomListByUserPublicKey(manager.signer.pubKey.lowercase())
        var syncedCount = 0
        val unsynced = mutableListOf<UnsyncedChatSyncItem>()
        for (local in rooms) {
            val room = local.chatRoom
            if (deviceGroupId != null && (room.id.equals(deviceGroupId, ignoreCase = true) || local.routingIds.any { it.equals(deviceGroupId, ignoreCase = true) })) {
                continue
            }
            val title = room.subject?.takeIf { it.isNotBlank() } ?: room.id.take(12)
            when {
                room.deletedAt != null || room.leftGroupAt != null -> {
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.CLOSED_OR_LEFT)
                }
                room.mlsGroupState == null -> {
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.NON_MLS_NIP17)
                }
                room.marmotProfile() != MarmotProfile.CURRENT -> {
                    unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.LEGACY_PROFILE)
                }
                else -> {
                    val state = runCatching { MlsGroupState.decodeTls(room.mlsGroupState.hexToByteArray()) }.getOrNull()
                    if (state == null) {
                        unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.LEGACY_PROFILE)
                    } else {
                        val extensions = state.groupContext.extensions
                        val disbanded = runCatching { MarmotGroupState.fromExtensions(extensions).isDisbanded }.getOrDefault(false)
                        when {
                            disbanded -> unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.CLOSED_OR_LEFT)
                            AccountDevicesV1.isRequired(extensions) -> syncedCount++
                            else -> unsynced += UnsyncedChatSyncItem(room.id, title, UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED)
                        }
                    }
                }
            }
        }
        val remaining = if (isLinked) groups.remainingExpectedChats()?.coerceAtLeast(0L) else null
        return DeviceChatSyncSummary(
            syncedChatCount = syncedCount,
            remainingExpectedChats = remaining,
            unsyncedChats = unsynced,
        )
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
                        addToAllChats = entry.addToAllChats,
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
            val chatSyncSummary = buildChatSyncSummaryLocked(deviceGroupId, fullyLinked)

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
                chatSyncSummary = chatSyncSummary,
                hasLoadedSuccessfully = true,
                readError = null,
            )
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

    companion object {
        internal const val DEVICE_GROUP_CATCHUP_PURPOSE = "deviceGroupCatchup"
        private const val REQUESTED_KEY_PACKAGES = 10
        private const val RETAG_INTERVAL_SECS = 6 * 60 * 60L
        private const val KEY_PACKAGE_REQUEST_COOLDOWN_SECS = 120L
        private const val ESTIMATED_CRITICAL_EVENT_BYTES = 16 * 1024
        private const val MAX_UNAUTH_ATTEMPT1_LOOKBACK_SECS = 60 * 60L
        private const val MAX_CATCHUP_LOOKBACK_SECS = 7 * 24 * 60 * 60L
        private const val CATCHUP_CLOCK_SKEW_SECS = 5L
        private val ACCEPTED_IGNORED_REASONS = setOf(
            "already ingested",
            "own message",
            "device-group traffic",
            "already merged",
            "retired agent text stream start",
        )
        private const val MAX_CATCHUP_RETRIES = 3
        private const val CATCHUP_BACKOFF_1_SECS = 60L
        private const val CATCHUP_BACKOFF_2_SECS = 300L
        private const val CATCHUP_BACKOFF_3_SECS = 900L
        private const val STALE_SENT_TIMEOUT_SECS = 120L
        private const val EXHAUSTED_COOLDOWN_SECS = 900L
    }
}
