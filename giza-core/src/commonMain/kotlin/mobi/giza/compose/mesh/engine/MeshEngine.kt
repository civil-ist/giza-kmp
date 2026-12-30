package mobi.giza.compose.mesh.engine

import fr.acinq.bitcoin.Crypto
import mobi.giza.compose.mesh.noise.NoiseException
import mobi.giza.compose.mesh.noise.NoiseHandshake
import mobi.giza.compose.mesh.noise.NoiseKeyPair
import mobi.giza.compose.mesh.noise.NoiseSession
import mobi.giza.compose.mesh.wire.Announce
import mobi.giza.compose.mesh.wire.AuthenticatedPeerState
import mobi.giza.compose.mesh.wire.Fragment
import mobi.giza.compose.mesh.wire.FragmentReassembler
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.MeshPacket
import mobi.giza.compose.mesh.wire.MeshSigningKey
import mobi.giza.compose.mesh.wire.MeshWireException
import mobi.giza.compose.mesh.wire.MessageType
import mobi.giza.compose.mesh.wire.NoisePayloadType
import mobi.giza.compose.mesh.wire.PacketSigning
import mobi.giza.compose.mesh.wire.PaddingPolicy
import mobi.giza.compose.mesh.wire.PeerCapabilities
import mobi.giza.compose.mesh.wire.toLowerHex
import kotlin.random.Random

/** This device on the mesh: a Noise static key, an announce key, and the nickname it shows. */
class MeshIdentity(val noise: NoiseKeyPair, val signing: MeshSigningKey, val nickname: String, val giza: Boolean = true) {
    val peerId: MeshId = MeshId.ofNoiseKey(noise.publicKey)

    companion object {
        fun generate(nickname: String, giza: Boolean = true) =
            MeshIdentity(NoiseKeyPair.generate(), MeshSigningKey.generate(), nickname, giza)
    }
}

/** A peer as the mesh knows it: verified from a signed announce whose sender id derives from its key. */
class MeshPeer internal constructor(
    val peerId: MeshId,
    val nickname: String,
    noisePublicKey: ByteArray,
    signingPublicKey: ByteArray,
    /** It carries Giza's announce marker (D4). */
    val giza: Boolean,
    /** We hold a link to it, rather than hearing it relayed. */
    val direct: Boolean,
    val lastSeenMs: Long,
) {
    val noisePublicKey: ByteArray = noisePublicKey.copyOf()
    val signingPublicKey: ByteArray = signingPublicKey.copyOf()
}

/** What the layer above the engine is told. */
sealed interface MeshEvent {
    class PeerSeen(val peer: MeshPeer, val isNew: Boolean) : MeshEvent

    data class PeerLost(val peerId: MeshId) : MeshEvent

    /** A Noise session is up, and [remoteStatic]'s peer id is [peerId] (checked). */
    class SessionEstablished(val peerId: MeshId, remoteStatic: ByteArray) : MeshEvent {
        val remoteStatic: ByteArray = remoteStatic.copyOf()
    }

    /** The peer's `0x21`: its capabilities, proven by the session they arrived in. */
    class PeerStateProven(val peerId: MeshId, val state: AuthenticatedPeerState, val matchesAnnounce: Boolean) : MeshEvent

    /** A decrypted Noise plaintext other than `0x21`, split into its canonical type and body. */
    class PrivatePayload(val peerId: MeshId, val type: Int, body: ByteArray) : MeshEvent {
        val body: ByteArray = body.copyOf()
    }

    /** A signed public `0x02`, verified against the sender's announce key. */
    class PublicMessage(val peerId: MeshId, val nickname: String, payload: ByteArray, val timestampMs: Long) : MeshEvent {
        val payload: ByteArray = payload.copyOf()
    }

    /** A signed `0x53`, verified against the sender's announce key. A claim, never a proof (D13). */
    class SonarAnnounce(val peerId: MeshId, payload: ByteArray) : MeshEvent {
        val payload: ByteArray = payload.copyOf()
    }
}

class EngineOutput internal constructor(val commands: List<RadioCommand>, val events: List<MeshEvent>) {
    companion object {
        val EMPTY = EngineOutput(emptyList(), emptyList())
    }
}

/**
 * The bitchat mesh, as one deterministic state machine (D9): radio events in, radio commands and app
 * events out. It keeps no clocks and no timers; every entry point takes `nowMs` from a monotonic
 * clock, and the wall clock that stamps packets is injected. It is not thread-safe: the runtime calls
 * it from one place, under one lock.
 *
 * It owns links and their liveness, dial gating, announces and their verification and pinning, the
 * peer table, Noise sessions per peer with queued sends, deduplication, TTL relaying within a budget,
 * and fragmenting and reassembly. What a Noise plaintext *means* is the layer above's business.
 *
 * Timings and sizes are Sonar's on-device-proven values (`mesh_engine.rs`), named in [MeshConfig].
 */
class MeshEngine(
    private val identity: MeshIdentity,
    private val config: MeshConfig = MeshConfig(),
    private val wallClockMs: () -> Long,
    private val random: Random = Random.Default,
) {
    private class Link(val handle: String, val device: String?, val upMs: Long) {
        var lastRxMs: Long = upMs
        var peerId: MeshId? = null
        var relayWindowStartMs: Long = upMs
        var relayedInWindow: Int = 0
    }

    private class PeerRecord(
        val peerId: MeshId,
        var nickname: String,
        val noisePublicKey: ByteArray,
        val signingPublicKey: ByteArray,
        var giza: Boolean,
        var lastSeenMs: Long,
    )

    private class Security {
        var handshake: NoiseHandshake? = null
        var handshakeStartedMs: Long = 0
        var session: NoiseSession? = null
        var stateSent: Boolean = false
        var lastRehandshakeMs: Long? = null
        val pending = ArrayDeque<ByteArray>()
    }

    private class Dial(val startedMs: Long)

    private val links = LinkedHashMap<String, Link>()
    private val peers = LinkedHashMap<MeshId, PeerRecord>()
    private val security = HashMap<MeshId, Security>()
    private val pinnedSigningKeys = LinkedHashMap<MeshId, ByteArray>()
    private val dials = HashMap<String, Dial>()
    private val backoffUntil = HashMap<String, Long>()
    private val seen = LinkedHashSet<String>()
    private val reassembler = FragmentReassembler()
    private var lastTickMs: Long? = null
    private var lastHeartbeatMs: Long? = null

    val peerId: MeshId get() = identity.peerId

    // ── Queries ──

    fun peers(): List<MeshPeer> = peers.values.map(::snapshot)

    fun peer(peerId: MeshId): MeshPeer? = peers[peerId]?.let(::snapshot)

    fun hasSession(peerId: MeshId): Boolean = security[peerId]?.session != null

    val linkCount: Int get() = links.size

    private fun snapshot(p: PeerRecord) = MeshPeer(
        p.peerId, p.nickname, p.noisePublicKey, p.signingPublicKey, p.giza,
        direct = links.values.any { it.peerId == p.peerId }, lastSeenMs = p.lastSeenMs,
    )

    // ── Radio events ──

    fun onRadioEvent(event: RadioEvent, nowMs: Long): EngineOutput = Out().apply {
        when (event) {
            is RadioEvent.Discovered -> discovered(event.device, nowMs)
            is RadioEvent.DialFailed -> {
                dials.remove(event.device)
                backoffUntil[event.device] = nowMs + config.redialBackoffMs
            }
            is RadioEvent.LinkUp -> linkUp(event, nowMs)
            is RadioEvent.LinkDown -> linkDown(event.link)
            is RadioEvent.Received -> received(event.link, event.bytes, nowMs)
        }
    }.build()

    private fun Out.discovered(device: String, nowMs: Long) {
        if (device in dials || links.values.any { it.device == device }) return
        if ((backoffUntil[device] ?: Long.MIN_VALUE) > nowMs) return
        if (links.size + dials.size >= config.maxLinks) return
        dials[device] = Dial(nowMs)
        command(RadioCommand.Dial(device))
    }

    private fun Out.linkUp(event: RadioEvent.LinkUp, nowMs: Long) {
        event.device?.let { dials.remove(it) }
        if (links.size >= config.maxLinks * 2) {
            command(RadioCommand.Disconnect(event.link))
            return
        }
        links[event.link] = Link(event.link, event.device, nowMs)
        // The first notifications are easy to lose while roles settle: announce in a short burst.
        val announce = signedAnnounce()
        for (delay in config.announceBurstMs) command(RadioCommand.Write(event.link, announce, delay))
    }

    private fun Out.linkDown(handle: String) {
        val link = links.remove(handle) ?: return
        val peer = link.peerId ?: return
        if (links.values.none { it.peerId == peer }) peers[peer]?.let { event(MeshEvent.PeerSeen(snapshot(it), isNew = false)) }
    }

    private fun Out.received(handle: String, bytes: ByteArray, nowMs: Long) {
        val link = links[handle] ?: return
        link.lastRxMs = nowMs
        val packet = MeshPacket.decodeOrNull(bytes) ?: return
        if (packet.senderId == identity.peerId) return
        if (!firstSighting(packet)) return
        if (packet.type == MessageType.FRAGMENT) {
            relay(packet, link, nowMs)
            if (isForUs(packet)) {
                val fragment = Fragment.decodePayload(packet.payload) ?: return
                val whole = reassembler.add(packet.senderId, fragment, nowMs) ?: return
                val original = MeshPacket.decodeOrNull(whole) ?: return
                if (original.senderId == packet.senderId) handleLocally(original, link, nowMs)
            }
            return
        }
        relay(packet, link, nowMs)
        if (isForUs(packet)) handleLocally(packet, link, nowMs)
    }

    private fun isForUs(p: MeshPacket) =
        p.recipientId == null || p.recipientId == MeshId.BROADCAST || p.recipientId == identity.peerId

    /** Records a packet's identity: its canonical bytes, which relays do not change. */
    private fun firstSighting(packet: MeshPacket): Boolean {
        val key = try {
            Crypto.sha256(packet.copy(ttl = 0, isRsr = false).encodeUnpadded()).copyOf(16).toLowerHex()
        } catch (_: MeshWireException) {
            return false
        }
        if (key in seen) return false
        seen += key
        if (seen.size > config.seenCapacity) seen.remove(seen.first())
        return true
    }

    private fun Out.relay(packet: MeshPacket, arrival: Link, nowMs: Long) {
        if (packet.ttl <= 1 || packet.recipientId == identity.peerId) return
        if (packet.type == MessageType.REQUEST_SYNC) return // neighbour-only
        // An unsigned LEAVE is believed only from the neighbour it names, so passing one on would
        // only carry someone's forgery further. Peers further off time out instead.
        if (packet.type == MessageType.LEAVE) return
        if (nowMs - arrival.relayWindowStartMs >= 1_000) {
            arrival.relayWindowStartMs = nowMs
            arrival.relayedInWindow = 0
        }
        if (arrival.relayedInWindow >= config.relayBudgetPerSecond) return
        arrival.relayedInWindow++
        val relayed = try {
            packet.copy(ttl = packet.ttl - 1).encode(PaddingPolicy.NOISE_ONLY)
        } catch (_: MeshWireException) {
            return
        }
        // A directed packet whose recipient we hold a link to goes only there.
        val targets = packet.recipientId?.takeIf { it != MeshId.BROADCAST }
            ?.let { r -> links.values.filter { it.peerId == r && it !== arrival } }
            ?.ifEmpty { null }
            ?: links.values.filter { it !== arrival }
        for (t in targets) command(RadioCommand.Write(t.handle, relayed))
    }

    // ── Local handling ──

    private fun Out.handleLocally(packet: MeshPacket, link: Link, nowMs: Long) {
        when (packet.type) {
            MessageType.ANNOUNCE -> announce(packet, link, nowMs)
            MessageType.LEAVE -> peers[packet.senderId]?.takeIf { leavesOwnLink(packet, link) || verifiedBy(packet) != null }?.let {
                peers.remove(it.peerId)
                security.remove(it.peerId)
                event(MeshEvent.PeerLost(it.peerId))
            }
            MessageType.NOISE_HANDSHAKE -> if (packet.recipientId == identity.peerId) handshake(packet.senderId, packet.payload, nowMs)
            MessageType.NOISE_ENCRYPTED -> if (packet.recipientId == identity.peerId) encrypted(packet.senderId, packet.payload, nowMs)
            MessageType.MESSAGE -> verifiedBy(packet)?.let {
                event(MeshEvent.PublicMessage(it.peerId, it.nickname, packet.payload, packet.timestamp))
            }
            MessageType.SONAR_ANNOUNCE -> verifiedBy(packet)?.let { event(MeshEvent.SonarAnnounce(it.peerId, packet.payload)) }
        }
    }

    /**
     * A LEAVE is unsigned in stock bitchat, so it counts only as the word of the neighbour on [link]
     * about itself: a direct packet, from the peer that link announced. Anyone else could name anyone.
     */
    private fun leavesOwnLink(packet: MeshPacket, link: Link): Boolean =
        packet.ttl == config.defaultTtl && link.peerId == packet.senderId

    /** The known peer whose pinned announce key signed [packet], or null. */
    private fun verifiedBy(packet: MeshPacket): PeerRecord? {
        val peer = peers[packet.senderId] ?: return null
        return peer.takeIf { PacketSigning.verify(packet, it.signingPublicKey) }
    }

    private fun Out.announce(packet: MeshPacket, link: Link, nowMs: Long) {
        val a = try {
            Announce.decode(packet.payload)
        } catch (_: MeshWireException) {
            return
        }
        if (!a.derivesTo(packet.senderId)) return
        if (a.signingPublicKey.size != 32 || !PacketSigning.verify(packet, a.signingPublicKey)) return
        // Trust on first use, per sender id: a later announce with another key is an impersonation.
        val pinned = pinnedSigningKeys[packet.senderId]
        if (pinned != null && !pinned.contentEquals(a.signingPublicKey)) return
        if (pinned == null) {
            if (pinnedSigningKeys.size >= config.identityCapacity) evictIdentity(nowMs) ?: return
            pinnedSigningKeys[packet.senderId] = a.signingPublicKey
        }
        val direct = packet.ttl == config.defaultTtl
        if (direct) {
            link.peerId = packet.senderId
        }
        val existing = peers[packet.senderId]
        val record = existing ?: PeerRecord(packet.senderId, a.nickname, a.noisePublicKey, a.signingPublicKey, a.isGiza, nowMs)
        record.nickname = a.nickname
        record.giza = a.isGiza
        record.lastSeenMs = nowMs
        peers[packet.senderId] = record
        event(MeshEvent.PeerSeen(snapshot(record), isNew = existing == null))
    }

    /** Frees the identity least recently seen and not seen within the protect window; null if all are live. */
    private fun evictIdentity(nowMs: Long): Unit? {
        val victim = pinnedSigningKeys.keys.minByOrNull { peers[it]?.lastSeenMs ?: Long.MIN_VALUE } ?: return null
        val seenAt = peers[victim]?.lastSeenMs ?: Long.MIN_VALUE
        if (seenAt != Long.MIN_VALUE && nowMs - seenAt < config.identityProtectMs) return null
        pinnedSigningKeys.remove(victim)
        peers.remove(victim)
        security.remove(victim)
        return Unit
    }

    // ── Noise ──

    /**
     * Sends a Noise plaintext (`[type][body]`) to [peerId], handshaking first if needed. Queued sends
     * are bounded; false when the queue is full, the peer is unknown, or no link is up.
     */
    fun sendPrivate(peerId: MeshId, plaintext: ByteArray, nowMs: Long): Pair<Boolean, EngineOutput> {
        val out = Out()
        if (peerId == identity.peerId || peerId !in peers) return false to out.build()
        // With no link up nothing would be written, and a caller that took true for "handed over"
        // would mark it sent: say no, so it stays queued above.
        if (links.isEmpty()) return false to out.build()
        val sec = security.getOrPut(peerId) { Security() }
        val session = sec.session
        if (session != null && !session.needsRekey) {
            out.sendEncrypted(peerId, session, plaintext)
            return true to out.build()
        }
        if (sec.pending.size >= config.maxPendingPerPeer) return false to out.build()
        sec.pending.addLast(plaintext.copyOf())
        if (sec.handshake == null || session?.needsRekey == true) out.startHandshake(peerId, sec, nowMs)
        return true to out.build()
    }

    /** Starts a session with [peerId] if there is none and none is under way. */
    fun openSession(peerId: MeshId, nowMs: Long): EngineOutput = Out().apply {
        if (peerId == identity.peerId || peerId !in peers) return@apply
        val sec = security.getOrPut(peerId) { Security() }
        if (sec.session == null && sec.handshake == null) startHandshake(peerId, sec, nowMs)
    }.build()

    private fun Out.startHandshake(peerId: MeshId, sec: Security, nowMs: Long) {
        val hs = NoiseHandshake.initiator(identity.noise)
        sec.handshake = hs
        sec.handshakeStartedMs = nowMs
        sendDirected(MessageType.NOISE_HANDSHAKE, peerId, hs.writeMessage())
    }

    private fun Out.handshake(from: MeshId, message: ByteArray, nowMs: Long) {
        val sec = securityFor(from) ?: return
        val current = sec.handshake
        val isMessageOne = message.size == HANDSHAKE_MESSAGE_ONE_BYTES
        try {
            when {
                current == null || (!current.isInitiator && isMessageOne) -> {
                    // A fresh message 1, or the peer restarted: answer as responder. An established
                    // session stays in use until the new one completes and checks out.
                    if (!isMessageOne) return
                    respond(from, sec, message, nowMs)
                }
                current.isInitiator && isMessageOne -> {
                    // Both sides dialled at once: the lower peer id keeps the initiator role.
                    if (identity.peerId.hex < from.hex) return
                    respond(from, sec, message, nowMs)
                }
                current.isInitiator -> {
                    current.readMessage(message)
                    sendDirected(MessageType.NOISE_HANDSHAKE, from, current.writeMessage())
                    complete(from, sec, current)
                }
                else -> {
                    current.readMessage(message)
                    complete(from, sec, current)
                }
            }
        } catch (_: NoiseException) {
            sec.handshake = null
        } catch (_: IllegalArgumentException) {
            // NoiseHandshake maps its own; this is the backstop, because one escaping exception here
            // would end the runtime's only radio collector and leave the mesh deaf.
            sec.handshake = null
        }
    }

    /**
     * The session state for [from], made only for a peer whose signed announce we hold: random sender
     * ids addressed to us would otherwise each leave an entry that nothing sweeps.
     */
    private fun securityFor(from: MeshId): Security? =
        security[from] ?: if (from in peers) Security().also { security[from] = it } else null

    private fun Out.respond(from: MeshId, sec: Security, message: ByteArray, nowMs: Long) {
        val hs = NoiseHandshake.responder(identity.noise)
        hs.readMessage(message)
        sec.handshake = hs
        sec.handshakeStartedMs = nowMs
        sendDirected(MessageType.NOISE_HANDSHAKE, from, hs.writeMessage())
    }

    private fun Out.complete(peerId: MeshId, sec: Security, hs: NoiseHandshake) {
        sec.handshake = null
        val session = hs.finish()
        // Spec §6: the authenticated key must derive to the id the handshake came from, and match
        // the key that id announced.
        if (MeshId.ofNoiseKey(session.remoteStatic) != peerId) return
        val announced = peers[peerId]?.noisePublicKey
        if (announced != null && !announced.contentEquals(session.remoteStatic)) return
        sec.session = session
        sec.stateSent = false
        event(MeshEvent.SessionEstablished(peerId, session.remoteStatic))
        sendPeerState(peerId, sec)
        while (sec.pending.isNotEmpty()) sendEncrypted(peerId, session, sec.pending.removeFirst())
    }

    private fun Out.sendPeerState(peerId: MeshId, sec: Security) {
        val session = sec.session ?: return
        if (sec.stateSent) return
        sec.stateSent = true
        val state = AuthenticatedPeerState(config.capabilities, identity.signing.publicKey).encode()
        sendEncrypted(peerId, session, NoisePayloadType.frame(NoisePayloadType.AUTHENTICATED_PEER_STATE, state))
    }

    private fun Out.encrypted(from: MeshId, ciphertext: ByteArray, nowMs: Long) {
        val sec = securityFor(from) ?: return
        val session = sec.session
        if (session == null) {
            // The peer holds a session we lost (we restarted): offer a new one, at most every retry window.
            val last = sec.lastRehandshakeMs
            if (sec.handshake == null && (last == null || nowMs - last >= config.handshakeRetryMs)) {
                sec.lastRehandshakeMs = nowMs
                startHandshake(from, sec, nowMs)
            }
            return
        }
        val plaintext = try {
            session.decrypt(ciphertext)
        } catch (_: NoiseException) {
            return
        }
        val (type, body) = NoisePayloadType.split(plaintext) ?: return
        if (type == NoisePayloadType.AUTHENTICATED_PEER_STATE) {
            val state = try {
                AuthenticatedPeerState.decode(body)
            } catch (_: MeshWireException) {
                return
            }
            val announced = peers[from]?.signingPublicKey
            event(MeshEvent.PeerStateProven(from, state, announced?.contentEquals(state.signingPublicKey) == true))
            sendPeerState(from, sec) // echo once when theirs arrived first
            return
        }
        event(MeshEvent.PrivatePayload(from, type, body))
    }

    private fun Out.sendEncrypted(peerId: MeshId, session: NoiseSession, plaintext: ByteArray) {
        sendDirected(MessageType.NOISE_ENCRYPTED, peerId, session.encrypt(plaintext))
    }

    private fun Out.sendDirected(type: Int, to: MeshId, payload: ByteArray) {
        transmit(
            MeshPacket(type = type, ttl = config.defaultTtl, timestamp = wallClockMs(), senderId = identity.peerId, recipientId = to, payload = payload),
            preferredPeer = to,
        )
    }

    // ── Public sends ──

    /** Broadcasts a signed public message (`0x02`) to everyone in range. False when no link is up. */
    fun broadcast(payload: ByteArray): Pair<Boolean, EngineOutput> {
        if (links.isEmpty()) return false to EngineOutput.EMPTY
        val out = Out()
        val packet = MeshPacket(type = MessageType.MESSAGE, ttl = config.defaultTtl, timestamp = wallClockMs(), senderId = identity.peerId, payload = payload)
        out.transmit(PacketSigning.sign(packet, identity.signing), preferredPeer = null)
        return true to out.build()
    }

    /** Broadcasts a signed frame of another type, such as Sonar's `0x53` (D13). */
    fun broadcastSigned(type: Int, payload: ByteArray): EngineOutput {
        if (links.isEmpty()) return EngineOutput.EMPTY
        val out = Out()
        val packet = MeshPacket(type = type, ttl = config.defaultTtl, timestamp = wallClockMs(), senderId = identity.peerId, payload = payload)
        out.transmit(PacketSigning.sign(packet, identity.signing), preferredPeer = null)
        return out.build()
    }

    private fun signedAnnounce(): ByteArray {
        val base = Announce(identity.nickname, identity.noise.publicKey, identity.signing.publicKey, capabilities = config.capabilities)
        val announce = if (identity.giza) base.withGizaMarker() else base
        val packet = MeshPacket(
            type = MessageType.ANNOUNCE, ttl = config.defaultTtl, timestamp = wallClockMs(),
            senderId = identity.peerId, payload = announce.encode(),
        )
        return PacketSigning.sign(packet, identity.signing).encode(PaddingPolicy.NOISE_ONLY)
    }

    /**
     * Writes [packet] to the link that reaches [preferredPeer] directly, or to every link. A frame
     * bigger than one reliable write goes as fragments of its encoded bytes.
     */
    private fun Out.transmit(packet: MeshPacket, preferredPeer: MeshId?) {
        val targets = preferredPeer?.let { p -> links.values.filter { it.peerId == p } }?.ifEmpty { null } ?: links.values.toList()
        if (targets.isEmpty()) return
        val encoded = packet.encode(PaddingPolicy.NOISE_ONLY)
        firstSighting(packet) // our own frame, echoed back by a relay, is not handled twice
        val frames = if (encoded.size <= config.maxWriteBytes) {
            listOf(encoded)
        } else {
            val id = MeshId(random.nextBytes(MeshId.SIZE))
            val pieces = Fragment.split(encoded, id, packet.type, config.fragmentChunkSize) ?: return
            pieces.map { f ->
                MeshPacket(
                    version = packet.version, type = MessageType.FRAGMENT, ttl = packet.ttl, timestamp = packet.timestamp,
                    senderId = packet.senderId, recipientId = packet.recipientId, payload = f.encodePayload(),
                ).encode(PaddingPolicy.NOISE_ONLY)
            }
        }
        for (t in targets) for (f in frames) command(RadioCommand.Write(t.handle, f))
    }

    // ── Time ──

    /**
     * Housekeeping, called every [MeshConfig.tickMs] or so: heartbeat announces, stale links culled,
     * half-open handshakes retried, dials timed out, fragments and peers swept. A tick far later than
     * expected means this process was frozen, not that every link died: liveness is re-seeded then.
     */
    fun onTick(nowMs: Long): EngineOutput = Out().apply {
        val previous = lastTickMs
        lastTickMs = nowMs
        if (previous != null && nowMs - previous > config.resumeGapMs) {
            links.values.forEach { it.lastRxMs = nowMs }
        }
        val lastBeat = lastHeartbeatMs
        if ((lastBeat == null || nowMs - lastBeat >= config.heartbeatMs) && links.isNotEmpty()) {
            lastHeartbeatMs = nowMs
            val announce = signedAnnounce()
            links.values.forEach { command(RadioCommand.Write(it.handle, announce)) }
        }
        for (link in links.values.toList()) {
            val stale = nowMs - link.lastRxMs >= config.linkStaleMs
            val silent = link.peerId == null && nowMs - link.upMs >= config.announceTimeoutMs
            if (stale || silent) {
                command(RadioCommand.Disconnect(link.handle))
                link.device?.let { backoffUntil[it] = nowMs + config.redialBackoffMs }
                linkDown(link.handle)
            }
        }
        dials.entries.removeAll { (device, d) ->
            (nowMs - d.startedMs >= config.connectEstablishMs).also { if (it) backoffUntil[device] = nowMs + config.redialBackoffMs }
        }
        backoffUntil.entries.removeAll { it.value <= nowMs }
        for ((peerId, sec) in security) {
            val hs = sec.handshake ?: continue
            if (nowMs - sec.handshakeStartedMs < config.handshakeRetryMs) continue
            sec.handshake = null
            if (hs.isInitiator && sec.pending.isNotEmpty()) startHandshake(peerId, sec, nowMs)
        }
        reassembler.sweep(nowMs)
        for (p in peers.values.toList()) {
            val linked = links.values.any { it.peerId == p.peerId }
            if (!linked && nowMs - p.lastSeenMs >= config.peerStaleMs) {
                peers.remove(p.peerId)
                security.remove(p.peerId)
                event(MeshEvent.PeerLost(p.peerId))
            }
        }
    }.build()

    private class Out {
        private val commands = ArrayList<RadioCommand>()
        private val events = ArrayList<MeshEvent>()
        fun command(c: RadioCommand) {
            commands += c
        }
        fun event(e: MeshEvent) {
            events += e
        }
        fun build() = if (commands.isEmpty() && events.isEmpty()) EngineOutput.EMPTY else EngineOutput(commands, events)
    }

    private companion object {
        /** XX message 1 is a bare ephemeral key: bitchat's payloads are empty. */
        const val HANDSHAKE_MESSAGE_ONE_BYTES = 32
    }
}

/**
 * The engine's numbers. Defaults are Sonar's, proven on devices against stock iOS and Android; the
 * comments say why each is what it is.
 */
data class MeshConfig(
    val defaultTtl: Int = 7,
    /** Outbound dials in flight plus links held; inbound links may take it to twice this. */
    val maxLinks: Int = 4,
    val connectEstablishMs: Long = 5_000,
    /** A link that has not announced a verifiable peer by then is not a bitchat peer. */
    val announceTimeoutMs: Long = 6_000,
    val redialBackoffMs: Long = 30_000,
    val handshakeRetryMs: Long = 8_000,
    /** A healthy link carries something at least every ~30 s; 90 s of silence is a dead link. */
    val linkStaleMs: Long = 90_000,
    val tickMs: Long = 15_000,
    val heartbeatMs: Long = 30_000,
    val resumeGapMs: Long = 45_000,
    /** A peer not heard of, and not linked, for this long is gone. */
    val peerStaleMs: Long = 180_000,
    /** iOS can acknowledge a 512-byte write it never surfaces: stay inside bitchat's 256-byte block. */
    val maxWriteBytes: Int = 256,
    /** The largest chunk whose fragment frame fits one 256-byte write, with an 8-byte margin. */
    val fragmentChunkSize: Int = 205,
    val announceBurstMs: List<Long> = listOf(0, 350, 1_200),
    val seenCapacity: Int = 4_096,
    val identityCapacity: Int = 4_096,
    val identityProtectMs: Long = 5 * 60 * 1_000,
    val maxPendingPerPeer: Int = 64,
    val relayBudgetPerSecond: Int = 50,
    /** Giza implements none of bitchat's capability bits, so it advertises none (spec §8.1). */
    val capabilities: PeerCapabilities = PeerCapabilities.NONE,
)
