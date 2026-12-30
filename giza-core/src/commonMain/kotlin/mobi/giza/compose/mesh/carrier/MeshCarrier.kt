package mobi.giza.compose.mesh.carrier

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MeshHandoff
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.mesh.identity.MeshBinding
import mobi.giza.compose.mesh.identity.MeshPeerDirectory
import mobi.giza.compose.mesh.wire.MeshId
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * What may come in over the mesh (D7), decided apart from the database so it can be tested: a carried
 * event is accepted from any linked Giza peer only when it parses and verifies, is a gift wrap to the
 * active identity or a group event for one of its groups, fits the cap, and has not expired.
 */
object MeshInboundPolicy {
    sealed interface Verdict {
        class Accepted(val event: NostrEvent) : Verdict

        data class Refused(val reason: String) : Verdict
    }

    suspend fun judge(json: String, activePublicKey: HexKey, nowSeconds: Long, isOurGroup: suspend (HexKey) -> Boolean): Verdict {
        if (json.encodeToByteArray().size > GizaPayload.MAX_EVENT_JSON_BYTES) return Verdict.Refused("oversized")
        val event = runCatching { Event.fromJson(json) }.getOrNull() ?: return Verdict.Refused("not an event")
        val expiration = event.tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
        if (expiration != null && expiration <= nowSeconds) return Verdict.Refused("expired")
        when (event.kind) {
            GiftWrapEvent.KIND -> {
                val to = event.tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1].lowercase() }
                if (to != listOf(activePublicKey.lowercase())) return Verdict.Refused("not addressed to us")
            }
            GroupEvent.KIND -> {
                val group = event.tags.firstOrNull { it.size >= 2 && it[0] == "h" }?.get(1) ?: return Verdict.Refused("no group")
                if (!isOurGroup(group)) return Verdict.Refused("not our group")
            }
            else -> return Verdict.Refused("kind not carried")
        }
        // Verifies id and signature; null for a forgery.
        val verified = NostrEvent.fromEvent(event) ?: return Verdict.Refused("does not verify")
        return Verdict.Accepted(verified)
    }
}

/** What the carrier needs from the runtime: a Noise send to a peer, under the engine's lock. */
fun interface MeshSender {
    suspend fun sendPrivate(peerId: MeshId, plaintext: ByteArray): Boolean
}

/**
 * Carries Giza's events over the mesh (D5–D8): sends what [MeshHandoff] rows owe to a bound peer,
 * saves what arrives through the same path a relay's events take, answers with a stored-ack once it
 * is held, and turns an ack from the addressee's device into delivered.
 */
class MeshCarrier(
    private val database: GizaDatabase,
    private val repository: DatabaseNostrRepository,
    private val directory: MeshPeerDirectory,
    private val sender: MeshSender,
    private val activeKeyPair: () -> KeyPair?,
    private val now: () -> Instant,
    /** This phone's gateway (D10), or null where it has no way to publish. */
    private val gateway: MeshGateway? = null,
) {
    /** Bound peers that offered to publish for this phone (D10). */
    private val gatewayPeers = HashSet<MeshId>()

    /** Event and gateway pairs already handed over, oldest first, so the oldest go past [MAX_REMEMBERED]. */
    private val uplinked = LinkedHashSet<String>()
    private val logger = Logger.withTag("MeshCarrier")
    private val inboundWindows = HashMap<MeshId, ArrayDeque<Long>>()

    /**
     * Sends what is owed to [npub] to each of [peers]. A row handed to a session is sent again only
     * after [RESEND_AFTER], so a relink retries without a busy link repeating itself. One row that
     * fails is logged and passed over: it never holds up the rows behind it.
     */
    suspend fun deliverOwed(npub: HexKey, peers: Set<MeshId>) {
        if (peers.isEmpty()) return
        val at = now()
        for (handoff in database.meshHandoffDao().owedTo(npub, at, at - RESEND_AFTER)) {
            isolated(handoff) { deliverOne(handoff, npub, peers, at) }
        }
    }

    private suspend fun deliverOne(handoff: MeshHandoff, npub: HexKey, peers: Set<MeshId>, at: Instant) {
        val json = carriable(handoff, npub) ?: return
        val plaintext = GizaPayload.CarriedEvent(json).toPlaintext()
        var sent = false
        val allowed = repository.guardMeshSend(handoff.nostrEventId) {
            for (peer in peers) sent = sender.sendPrivate(peer, plaintext) || sent
        }
        when {
            // Revoked for good (a link preview its author opted out of): it will never go, so it
            // must not sit in the owed window and keep newer rows out of it.
            !allowed -> database.meshHandoffDao().delete(handoff.nostrEventId, npub)
            sent -> database.meshHandoffDao().markSent(handoff.nostrEventId, npub, at)
        }
    }

    /**
     * The event's JSON, or null. One that is gone, or past [GizaPayload.MAX_EVENT_JSON_BYTES] so that
     * no peer would take it, can never travel: its handoff goes rather than sitting at the head of the
     * queue.
     */
    private suspend fun carriable(handoff: MeshHandoff, npub: HexKey): String? {
        val event = database.nostrEventDao().getNostrEventById(handoff.nostrEventId)
        if (event == null) {
            database.meshHandoffDao().delete(handoff.nostrEventId, npub)
            return null
        }
        val json = event.toEvent().toJson()
        if (json.encodeToByteArray().size <= GizaPayload.MAX_EVENT_JSON_BYTES) return json
        database.meshHandoffDao().delete(handoff.nostrEventId, npub)
        return null
    }

    private suspend fun isolated(handoff: MeshHandoff, block: suspend () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logger.w(t) { "could not hand ${handoff.nostrEventId.take(8)}… to the mesh" }
        }
    }

    /** Sends what is owed to everyone the directory can reach right now. */
    suspend fun deliverAllOwed() {
        val nowSeconds = now().epochSeconds
        for ((npub, _) in directory.byNpub.value) deliverOwed(npub, directory.peersOf(npub, nowSeconds))
    }

    suspend fun onPayload(peerId: MeshId, payload: GizaPayload) {
        when (payload) {
            is GizaPayload.CarriedEvent -> onCarriedEvent(peerId, payload.json)
            is GizaPayload.StoredAck -> onStoredAck(peerId, payload.eventId.toHexKey())
            GizaPayload.GatewayOffer -> if (directory.npubOf(peerId, now().epochSeconds) != null) gatewayPeers += peerId
            is GizaPayload.Uplink -> gateway?.onUplink(
                from = peerId.hex,
                fromBoundPeer = directory.npubOf(peerId, now().epochSeconds) != null,
                json = payload.json,
                relays = payload.relays,
            )?.let { logger.d { "uplink from $peerId: $it" } }
            else -> Unit
        }
    }

    /**
     * Hands events whose relay leg is stuck to a nearby contact who offered to publish them (D10):
     * owed to someone, with relay rows of which none has published for [STUCK_AFTER]. Each event goes
     * to each gateway once; never to a gateway that is the event's own addressee, which already has it.
     */
    suspend fun uplinkStuck() {
        val at = now()
        val nowSeconds = at.epochSeconds
        val gateways = gatewayPeers.filter { directory.npubOf(it, nowSeconds) != null }.toSet()
        if (gateways.isEmpty()) return
        val owedTo = database.meshHandoffDao().allOwed(at)
        for (handoff in owedTo) isolated(handoff) {
            val rows = database.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(handoff.nostrEventId)
            if (rows.isEmpty() || rows.any { it.status == mobi.giza.compose.database.model.BroadcastStatus.PUBLISHED }) return@isolated
            if (at - rows.minOf { it.createdAt } < STUCK_AFTER) return@isolated
            val json = carriable(handoff, handoff.recipientPublicKey) ?: return@isolated
            val payload = GizaPayload.Uplink(json, rows.map { it.relayURL }.distinct()).toPlaintext()
            val allowed = repository.guardMeshSend(handoff.nostrEventId) {
                for (gatewayPeer in gateways) {
                    if (directory.npubOf(gatewayPeer, nowSeconds) == handoff.recipientPublicKey) continue
                    val pair = handoff.nostrEventId + gatewayPeer.hex
                    if (pair in uplinked) continue
                    // Remembered only once it went: a handover with no link, or a full queue, is tried again.
                    if (sender.sendPrivate(gatewayPeer, payload)) remember(uplinked, pair)
                }
            }
            if (!allowed) database.meshHandoffDao().delete(handoff.nostrEventId, handoff.recipientPublicKey)
        }
    }

    private suspend fun onCarriedEvent(peerId: MeshId, json: String) {
        val keyPair = activeKeyPair() ?: return
        if (!withinBudget(peerId)) return
        val me = keyPair.pubKey.toHexKey()
        val verdict = MeshInboundPolicy.judge(json, me, now().epochSeconds) { isOurGroup(it, me) }
        val event = when (verdict) {
            is MeshInboundPolicy.Verdict.Accepted -> verdict.event
            is MeshInboundPolicy.Verdict.Refused -> {
                logger.d { "Refused a carried event from $peerId: ${verdict.reason}" }
                return
            }
        }
        if (repository.saveMeshNostrEvent(event, peerId, keyPair)) {
            sender.sendPrivate(peerId, GizaPayload.StoredAck(event.id.hexToByteArray()).toPlaintext())
        }
    }

    /**
     * An ack counts only from a peer bound to the npub the event was owed to: anyone else could claim
     * to have stored anything. It then confirms that recipient, as any other evidence does (D8).
     */
    private suspend fun onStoredAck(peerId: MeshId, eventId: HexKey) {
        val at = now()
        val npub = directory.npubOf(peerId, at.epochSeconds) ?: return
        val handoff = database.meshHandoffDao().get(eventId, npub) ?: return
        if (database.meshHandoffDao().markDelivered(eventId, npub, peerId.hex, at) == 0) return
        handoff.chatMessageId?.let { chatMessageId ->
            database.chatMessageRecipientDao().confirm(chatMessageId, npub, at, eventId, ACK_EVIDENCE_KIND)
        }
    }

    private suspend fun isOurGroup(routingId: HexKey, me: HexKey): Boolean {
        val chatRoomId = database.marmotRoutingDao().chatRoomIdFor(routingId)
        val room = database.chatRoomDao().getChatRoomByIdIncludingDeleted(chatRoomId) ?: return false
        return room.mlsGroupState != null && room.leftGroupAt == null && room.deletedAt == null &&
            room.userPublicKey.equals(me, ignoreCase = true)
    }

    private fun withinBudget(peerId: MeshId): Boolean {
        val nowMs = now().toEpochMilliseconds()
        if (inboundWindows.size > MAX_REMEMBERED) inboundWindows.entries.removeAll { it.value.isEmpty() || nowMs - it.value.last() > 60_000 }
        val window = inboundWindows.getOrPut(peerId) { ArrayDeque() }
        while (window.isNotEmpty() && nowMs - window.first() > 60_000) window.removeFirst()
        if (window.size >= INBOUND_EVENTS_PER_MINUTE) return false
        window.addLast(nowMs)
        return true
    }

    private fun remember(set: LinkedHashSet<String>, value: String) {
        set += value
        if (set.size > MAX_REMEMBERED) set.remove(set.first())
    }

    /** Housekeeping: what can no longer be delivered goes. */
    suspend fun sweep() {
        database.meshHandoffDao().deleteExpired(now())
    }

    companion object {
        val RESEND_AFTER = 2.minutes

        /** How long a relay leg may fail before a gateway is asked (D10). */
        val STUCK_AFTER = 1.minutes
        const val INBOUND_EVENTS_PER_MINUTE = 60

        /** How many handovers and per-peer windows a long run keeps before forgetting the oldest. */
        const val MAX_REMEMBERED = 4_096

        /**
         * The `confirmedByKind` a mesh stored-ack writes: the kind of the binding that named the
         * peer whose device acknowledged it. The message info sheet words it.
         */
        const val ACK_EVIDENCE_KIND: Int = MeshBinding.KIND
    }
}
