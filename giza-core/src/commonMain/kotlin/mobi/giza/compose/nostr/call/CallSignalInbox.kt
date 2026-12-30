package mobi.giza.compose.nostr.call

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.calls.CallRoom
import mobi.giza.compose.calls.CallRooms

/**
 * Where call wraps arrive, between the live subscription that hears them and the call engine that
 * answers them. docs/p2p-voice-calls.md, D1.
 *
 * The subscription for kind 21059 (`live-peer-signal`) carries both a file's peer signals and a
 * call's, and cannot tell them apart without opening them, which takes the signer it does not
 * hold. So it hands every wrap to both inboxes, and each keeps what opens as its own. The buffer
 * is small and drops the oldest: a call wrap is only worth reading within seconds.
 */
object CallSignalInbox {
    private const val CAPACITY = 64
    private val logger = Logger.withTag("CallSignalInbox")

    private val wraps = Channel<Event>(CAPACITY, BufferOverflow.DROP_OLDEST)

    /** An ephemeral wrap from the live subscription, still sealed to this identity. */
    fun offerWrap(wrap: Event) {
        if (wraps.trySend(wrap).isFailure) logger.w { "offerWrap failed for wrap=${wrap.id.take(8)}" }
    }

    /** Hands every wrap that arrives to [receiver], until cancelled. */
    suspend fun forwardTo(receiver: CallSignalReceiver) {
        for (wrap in wraps) {
            runCatching { receiver.receive(wrap) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    logger.w(throwable = e) { "receive failed for wrap=${wrap.id.take(8)}" }
                }
        }
    }
}

/**
 * Opens call wraps for one identity and passes on what NIP-AC says a client may act on.
 * docs/p2p-voice-calls.md, D1 and Phase 0, and docs/p2p-group-calls.md, G5.
 *
 * - **Fresh only.** NIP-AC: an event older than [CallSignals.MAX_AGE_SECONDS] MUST be discarded.
 *   One from further ahead than [CallSignals.CLOCK_SLACK_SECONDS] is a clock nobody should ring for.
 * - **Once.** The same event arrives from every relay that carried it; the first is kept.
 * - **An offer for a new call rings only in a room [roomOf] finds for it**: the one-to-one
 *   conversation with the caller, or a group whose people the offer names (G4, G5). Giza rings
 *   for people the user has a chat with, where NIP-AC suggests people they follow. It also names
 *   at most [mobi.giza.compose.calls.CallRooms.MAX_MESH] people, and its caller starts at most
 *   [MAX_NEW_CALLS] calls in [RATE_WINDOW_SECONDS] -- NIP-AC's rate limit, so nobody can make a
 *   phone ring without pause.
 * - **An offer for the call under way is the call's own** ([isOngoing]): a member connecting to
 *   this person, passed on without a room. Everything else in a call -- answers, candidates,
 *   hangups -- is passed on whoever sent it, and the call engine drops what names no call of its
 *   own or comes from outside it. The user's own events always pass: another of their devices
 *   answered or declined.
 */
class CallSignalReceiver(
    private val signer: NostrSigner,
    private val now: () -> Long,
    private val roomOf: suspend (CallSignal) -> CallRoom?,
    private val deliver: suspend (CallSignal, CallRoom?) -> Unit,
    private val isOngoing: (callId: String) -> Boolean = { false },
    private val me: HexKey = signer.pubKey,
) {
    private val logger = Logger.withTag("CallSignalReceiver")
    private val mutex = Mutex()
    private val seen = LinkedHashMap<HexKey, Long>()

    /** The new calls each caller started lately: call id to when, for the rate limit. */
    private val started = mutableMapOf<HexKey, LinkedHashMap<String, Long>>()

    /** Whether [wrap] was a call event for this identity that was passed on. */
    suspend fun receive(wrap: Event): Boolean {
        val signal = CallSignalWraps.open(wrap, signer, me) ?: return false
        return receiveOpened(signal)
    }

    /** [signal], already opened: the checks [receive] makes after opening. */
    suspend fun receiveOpened(signal: CallSignal): Boolean {
        val at = now()
        val tag = "${signal.type}/${signal.callId.take(8)} from=${signal.sender.take(8)}"
        if (at - signal.createdAt > CallSignals.MAX_AGE_SECONDS || signal.createdAt - at > CallSignals.CLOCK_SLACK_SECONDS) {
            logger.d { "$tag dropped: stale or future createdAt=${signal.createdAt}" }
            return false
        }
        val fresh = mutex.withLock {
            seen.entries.removeAll { at - it.value > CallSignals.MAX_AGE_SECONDS + CallSignals.CLOCK_SLACK_SECONDS }
            if (signal.eventId in seen) {
                false
            } else {
                seen[signal.eventId] = at
                while (seen.size > MAX_SEEN) seen.remove(seen.keys.first())
                true
            }
        }
        if (!fresh) return false

        val fromSelf = signal.sender.equals(me, ignoreCase = true)
        var room: CallRoom? = null
        // A call holds MAX_MESH people, whether this offer starts one or joins one under way (G3).
        if (signal.type == CallSignal.Type.OFFER && !fromSelf && signal.groupMembers.size > CallRooms.MAX_MESH) {
            logger.d { "$tag dropped: names more people than a call holds" }
            return false
        }
        if (signal.type == CallSignal.Type.OFFER && !fromSelf && !isOngoing(signal.callId)) {
            if (!withinRate(signal.sender, signal.callId, at)) {
                logger.d { "$tag dropped: too many calls from one caller" }
                return false
            }
            room = roomOf(signal)
            if (room == null) {
                logger.d { "$tag dropped: no conversation of this identity's that it may ring in" }
                return false
            }
        }
        deliver(signal, room)
        return true
    }

    /** Whether [caller] may start [callId] now: a call already counted always may. */
    private suspend fun withinRate(caller: HexKey, callId: String, at: Long): Boolean = mutex.withLock {
        val calls = started.getOrPut(caller) { LinkedHashMap() }
        calls.entries.removeAll { at - it.value > RATE_WINDOW_SECONDS }
        if (callId in calls) return@withLock true
        if (calls.size >= MAX_NEW_CALLS) return@withLock false
        calls[callId] = at
        if (started.size > MAX_CALLERS) started.remove(started.keys.first())
        true
    }

    companion object {
        private const val MAX_SEEN = 512
        private const val MAX_CALLERS = 256

        /** How many new calls one caller may start within [RATE_WINDOW_SECONDS]. */
        const val MAX_NEW_CALLS = 3
        const val RATE_WINDOW_SECONDS = 30L
    }
}
