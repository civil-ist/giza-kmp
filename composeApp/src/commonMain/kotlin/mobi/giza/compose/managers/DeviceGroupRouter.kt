package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.client.MarmotIngestResult
import com.vitorpamplona.marmot.client.MarmotManager
import com.vitorpamplona.marmot.client.MarmotPublisher
import com.vitorpamplona.marmot.client.ingest
import com.vitorpamplona.marmot.client.ingestWelcome
import com.vitorpamplona.marmot.features.devicePairing.ExistingDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.NewDevicePairing
import com.vitorpamplona.marmot.features.devicePairing.PairingMessage
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.nostr.DisappearingMessages

/** Production-path pairing and hidden-event routing for one engine and one account. */
@OptIn(ExperimentalEncodingApi::class)
class DeviceGroupRouter(
    private val engine: MarmotEngine,
    private val database: GizaDatabase,
    private val publisher: MarmotPublisher,
    private val deviceStores: DeviceGroupStores? = null,
    private val clock: () -> Long = { TimeUtils.now() },
) {
    private val logger = Logger.withTag("DeviceGroupRouter")
    private val manager: MarmotManager = requireNotNull(engine.manager)
    private val groups = requireNotNull(manager.deviceGroups)
    private val mutex = Mutex()
    private var newDevice: NewDevicePairing? = null
    private var existing: ExistingDevicePairing? = null
    private val publications = mutableMapOf<HexKey, Publication>()
    private val pendingPairingWraps = mutableMapOf<Pair<HexKey, PairingPhase>, GiftWrapEvent>()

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

    private suspend fun relays(): Set<NormalizedRelayUrl> {
        val config = manager.deviceGroupConfig
        val configured = config?.relays.orEmpty() + config?.relayProvider?.invoke().orEmpty()
        return configured.mapNotNull { RelayUrlNormalizer.normalizeOrNull(it) }.toSet()
    }

    private suspend fun existing(): ExistingDevicePairing =
        existing ?: ExistingDevicePairing(manager.signer.pubKey, groups.trust().ownSlot).also { existing = it }

    private suspend fun publishRetained(sessionId: HexKey, phase: PairingPhase, message: PairingMessage): Boolean {
        val key = sessionId to phase
        val wrap = pendingPairingWraps[key]
            ?: DeviceGroupDelivery.wrapPairing(message, manager.signer, clock()).also { pendingPairingWraps[key] = it }
        val ack = publisher.publish(wrap, relays())
        if (ack) {
            pendingPairingWraps.remove(key)
        } else {
            logger.w("Pairing ${message.kind} was not acknowledged")
        }
        return ack
    }

    private suspend fun retryRetained(sessionId: HexKey, phase: PairingPhase): Boolean {
        val key = sessionId to phase
        val wrap = pendingPairingWraps[key] ?: return true
        val ack = publisher.publish(wrap, relays())
        if (ack) {
            pendingPairingWraps.remove(key)
        } else {
            logger.w("Pairing wrap ${wrap.id.take(8)} was not acknowledged")
        }
        return ack
    }

    /** Publishes this device's KeyPackage and starts one internal, explicitly confirmed pairing session. */
    suspend fun startPairing(): HexKey {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val relaySet = relays()
            check(relaySet.isNotEmpty()) { "No device-group relays configured" }
            val keyPackage = manager.generateKeyPackageEvent(relays = relaySet.toList())
            check(publisher.publish(keyPackage, relaySet)) { "The device KeyPackage was not acknowledged" }
            val bytes = Base64.decode(keyPackage.content)
            val ref = KeyPackageUtils.decodeKeyPackage(bytes).reference().toHexKey()
            val session = NewDevicePairing.start(manager.signer.pubKey, keyPackage.id, ref, clock())
            if (!publishRetained(session.sessionId, PairingPhase.REQUEST, session.requestMessage)) {
                pendingPairingWraps.remove(session.sessionId to PairingPhase.REQUEST)
                error("The pairing request was not acknowledged")
            }
            newDevice = session
            session.sessionId
        }
    }

    /** Answers a request only after its signed KeyPackage publication and decoded reference validate. */
    suspend fun answerPairing(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            answerPairingLocked(sessionId)
        }
    }

    private suspend fun answerPairingLocked(sessionId: HexKey): Boolean {
        if ((sessionId to PairingPhase.ANSWER) in pendingPairingWraps) {
            return retryRetained(sessionId, PairingPhase.ANSWER)
        }
        val request = existing().liveRequests(clock()).firstOrNull { it.sessionId == sessionId } ?: return false
        if (request.answered) return true
        val row = database.marmotKeyPackageDao().getMarmotKeyPackageById(request.keyPackageEventId) ?: return false
        if (row.publicKey != manager.signer.pubKey) return false
        val wire = database.nostrEventDao().getNostrEventById(request.keyPackageEventId) ?: return false
        if (wire.kind != KeyPackageEvent.KIND || wire.pubKey != manager.signer.pubKey) return false
        val slot = wire.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return false
        if (slot.length != 64 || slot.any { !it.isDigit() && it !in 'a'..'f' }) return false
        val decoded = KeyPackageUtils.decodeKeyPackage(row.tlsEncodedMarmotKeyPackage)
        if (decoded.reference().toHexKey() != request.keyPackageRef) return false
        val answer = existing().answer(
            sessionId,
            ExistingDevicePairing.PublishedKeyPackage(request.keyPackageEventId, request.keyPackageRef),
            clock(),
        )
        publications[sessionId] = Publication(row.tlsEncodedMarmotKeyPackage, slot)
        return publishRetained(sessionId, PairingPhase.ANSWER, answer)
    }

    /** Internal dogfood confirmation replacing the future Devices UI's SAS comparison. */
    suspend fun confirmNewDevice(): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val session = newDevice ?: return@withLock false
            if ((session.sessionId to PairingPhase.REVEAL) in pendingPairingWraps) {
                if (!retryRetained(session.sessionId, PairingPhase.REVEAL)) return@withLock false
            }
            if ((session.sessionId to PairingPhase.CONFIRM_NEW) in pendingPairingWraps) {
                return@withLock retryRetained(session.sessionId, PairingPhase.CONFIRM_NEW)
            }
            when (val confirmation = session.confirmMatch(clock())) {
                NewDevicePairing.Confirmation.Waiting -> false
                is NewDevicePairing.Confirmation.Linked -> {
                    groups.recordLink(confirmation.link, clock())
                    publishRetained(session.sessionId, PairingPhase.CONFIRM_NEW, confirmation.confirm)
                }
            }
        }
    }

    /** Internal dogfood confirmation for the existing device's matching SAS. */
    suspend fun confirmExistingDevice(sessionId: HexKey): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            if (!answerPairingLocked(sessionId)) return@withLock false
            if ((sessionId to PairingPhase.CONFIRM_EXISTING) in pendingPairingWraps) {
                return@withLock retryRetained(sessionId, PairingPhase.CONFIRM_EXISTING)
            }
            val (groupId, signatureKey) = groups.confirmTarget()
            val confirm = existing().confirmLink(sessionId, groupId, signatureKey, clock())
            publishRetained(sessionId, PairingPhase.CONFIRM_EXISTING, confirm)
        }
    }

    /** Retries any durably persisted device-link Welcomes whose Add commits have applied. */
    suspend fun flushPendingWelcomes() = mutex.withLock { flushPendingWelcomesLocked() }

    /** Completes a pending post-Welcome first Commit if the device group is ready to stage it. */
    internal suspend fun completePendingFirstCommit() = mutex.withLock { completePendingFirstCommitLocked() }

    /** Waits for any in-flight router operation to leave its critical section during retirement. */
    internal suspend fun awaitIdle() = mutex.withLock {}

    /** Handles pairing and a reserved device-link Welcome; ordinary wraps return false. */
    suspend fun onGiftWrap(wrap: GiftWrapEvent): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            DeviceGroupDelivery.unwrapPairing(wrap, manager.signer)?.let { received ->
                onPairing(received.message, received.createdAt)
                return@withLock true
            }
            val welcome = DeviceGroupDelivery.unwrapWelcome(wrap, manager.signer) ?: return@withLock false
            val reserved = groups.isReservedForLink(welcome.keyPackageEventId())
            val confirmedGroup = welcome.nostrGroupId()?.let { groups.isOwnDeviceGroup(it) } == true
            if (!reserved && !confirmedGroup) return@withLock false
            when (val result = manager.ingestWelcome(welcome)) {
                is MarmotIngestResult.JoinedGroup -> completePendingFirstCommitLocked()
                is MarmotIngestResult.Failure -> logger.w("Device-link Welcome failed closed: ${result.message}")
                else -> completePendingFirstCommitLocked()
            }
            true
        }
    }

    /** Handles hidden kind:445 traffic before ordinary indexing, with no generic-storage fallback. */
    suspend fun onGroupEvent(event: GroupEvent): Boolean {
        engine.ensureRestored()
        return mutex.withLock {
            check(engine.isActive) { "The profile's Marmot engine has been retired" }
            val groupId = event.groupId() ?: return@withLock false
            if (!groups.isOwnDeviceGroup(groupId)) return@withLock false
            when (val result = manager.ingest(event)) {
                is MarmotIngestResult.Failure -> logger.w("Hidden group event failed closed: ${result.message}")
                else -> Unit
            }
            true
        }
    }

    private suspend fun onPairing(message: PairingMessage, createdAt: Long) {
        newDevice?.takeIf { it.sessionId == message.sessionId }?.let { session ->
            when (val event = session.receive(message, clock())) {
                is NewDevicePairing.Event.Reveal -> publishRetained(session.sessionId, PairingPhase.REVEAL, event.reveal)
                is NewDevicePairing.Event.Linked -> {
                    groups.recordLink(event.link, clock())
                    publishRetained(session.sessionId, PairingPhase.CONFIRM_NEW, event.confirm)
                }
                is NewDevicePairing.Event.Ended -> {
                    pendingPairingWraps.keys.filter { it.first == session.sessionId }.forEach { pendingPairingWraps.remove(it) }
                    groups.cancelLink(session.sessionId)
                    event.cancel?.let { cancel ->
                        val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, clock())
                        if (!publisher.publish(wrap, relays())) logger.w("Pairing ${cancel.kind} was not acknowledged")
                    }
                }
                else -> Unit
            }
            return
        }
        when (val event = existing().receive(message, createdAt, clock())) {
            is ExistingDevicePairing.Event.Requested -> answerPairingLocked(event.sessionId)
            is ExistingDevicePairing.Event.Linked -> approve(event)
            is ExistingDevicePairing.Event.Ended -> {
                pendingPairingWraps.keys.filter { it.first == event.sessionId }.forEach { pendingPairingWraps.remove(it) }
                event.cancel?.let { cancel ->
                    val wrap = DeviceGroupDelivery.wrapPairing(cancel, manager.signer, clock())
                    if (!publisher.publish(wrap, relays())) logger.w("Pairing ${cancel.kind} was not acknowledged")
                }
            }
            else -> Unit
        }
    }

    private suspend fun approve(event: ExistingDevicePairing.Event.Linked) {
        val publication = publications[event.link.sessionId] ?: error("Confirmed link has no validated KeyPackage")
        val newDeviceSlot = publication.newDeviceSlot
        val staged = groups.approve(event.link, publication.keyPackageBytes, newDeviceSlot, "Device", clock())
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
}
