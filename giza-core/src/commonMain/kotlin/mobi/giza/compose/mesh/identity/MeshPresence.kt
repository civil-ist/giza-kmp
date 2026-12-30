package mobi.giza.compose.mesh.identity

import com.vitorpamplona.quartz.nip01Core.core.Event
import mobi.giza.compose.mesh.carrier.GizaPayload
import mobi.giza.compose.mesh.engine.EngineOutput
import mobi.giza.compose.mesh.engine.MeshEngine
import mobi.giza.compose.mesh.engine.MeshEvent
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.NoisePayloadType
import kotlin.random.Random

/**
 * Who is nearby (D4), driven by the engine's events:
 *
 * 1. a peer whose announce carries Giza's marker gets a session; nobody else does, so a stock phone
 *    is never sent a `0x47`;
 * 2. once the session is up, each side sends its presence tags;
 * 3. a side that recognises the other in those tags sends its binding, so an npub is only ever
 *    revealed to someone who already knew it;
 * 4. a binding that verifies against the matched npubs and the session's key fills [directory].
 *
 * Not thread-safe: called with the engine, under the engine's lock.
 */
class MeshPresence(
    private val ourNoiseStatic: ByteArray,
    private val directory: MeshPeerDirectory,
    /** Who this identity talks with, read fresh for each match. */
    private val tagger: () -> PresenceTagger,
    /** The groups behind the tagger, to name the npubs a group match allows. */
    private val groups: () -> List<GroupCandidate>,
    /** Today's binding for [ourNoiseStatic], or null when none could be signed. */
    private val binding: () -> Event?,
    private val random: Random = Random.Default,
) {
    private class PeerState(var giza: Boolean) {
        var remoteStatic: ByteArray? = null
        var tagsSent = false
        var match: PresenceMatch? = null
        var bindingSent = false
        var pendingBinding: String? = null
    }

    private val peers = HashMap<MeshId, PeerState>()

    /** Handles one engine event; returns what the engine produced in answer, for the radio. */
    fun onEvent(event: MeshEvent, engine: MeshEngine, nowMs: Long, nowSeconds: Long): List<EngineOutput> {
        val out = ArrayList<EngineOutput>()
        when (event) {
            is MeshEvent.PeerSeen -> {
                val state = peers.getOrPut(event.peer.peerId) { PeerState(event.peer.giza) }
                state.giza = event.peer.giza
                if (event.peer.giza && !engine.hasSession(event.peer.peerId)) out += engine.openSession(event.peer.peerId, nowMs)
            }
            is MeshEvent.PeerLost -> {
                peers.remove(event.peerId)
                directory.forget(event.peerId)
            }
            is MeshEvent.SessionEstablished -> {
                val state = peers.getOrPut(event.peerId) { PeerState(engine.peer(event.peerId)?.giza == true) }
                // A new session (a restart, a re-handshake) starts the exchange again.
                state.remoteStatic = event.remoteStatic
                state.tagsSent = false
                state.bindingSent = false
                state.match = null
                directory.forget(event.peerId)
                if (state.giza) out += sendTags(event.peerId, state, engine, nowMs, nowSeconds)
            }
            is MeshEvent.PrivatePayload -> if (event.type == NoisePayloadType.GIZA) {
                val state = peers[event.peerId]?.takeIf { it.giza && it.remoteStatic != null } ?: return out
                when (val payload = GizaPayload.decode(event.body)) {
                    is GizaPayload.Tags -> out += onTags(event.peerId, state, payload, engine, nowMs, nowSeconds)
                    is GizaPayload.Binding -> {
                        state.pendingBinding = payload.json
                        tryBind(event.peerId, state, nowSeconds)
                    }
                    else -> Unit // carried events and acks are Phase 4's
                }
            }
            else -> Unit
        }
        return out
    }

    private fun sendTags(peerId: MeshId, state: PeerState, engine: MeshEngine, nowMs: Long, nowSeconds: Long): List<EngineOutput> {
        if (state.tagsSent) return emptyList()
        state.tagsSent = true
        val tags = tagger().ours(ourNoiseStatic, nowSeconds, random)
        return listOf(engine.sendPrivate(peerId, GizaPayload.Tags(tags).toPlaintext(), nowMs).second)
    }

    private fun onTags(
        peerId: MeshId,
        state: PeerState,
        payload: GizaPayload.Tags,
        engine: MeshEngine,
        nowMs: Long,
        nowSeconds: Long,
    ): List<EngineOutput> {
        val out = ArrayList<EngineOutput>()
        out += sendTags(peerId, state, engine, nowMs, nowSeconds)
        val match = tagger().match(payload.tags, state.remoteStatic!!, nowSeconds)
        if (match.isEmpty) return out
        state.match = match
        if (!state.bindingSent) {
            binding()?.let { b ->
                state.bindingSent = true
                out += engine.sendPrivate(peerId, GizaPayload.Binding(b.toJson()).toPlaintext(), nowMs).second
            }
        }
        tryBind(peerId, state, nowSeconds)
        return out
    }

    private fun tryBind(peerId: MeshId, state: PeerState, nowSeconds: Long) {
        val json = state.pendingBinding ?: return
        val match = state.match ?: return // wait for their tags: a binding alone proves nothing we asked for
        state.pendingBinding = null
        val event = runCatching { Event.fromJson(json) }.getOrNull() ?: return
        val npub = MeshBinding.verify(event, state.remoteStatic!!, match.acceptable(groups()), nowSeconds) ?: return
        directory.bind(BoundPeer(npub, peerId, MeshBinding.expiresAt(event) ?: return))
    }
}
