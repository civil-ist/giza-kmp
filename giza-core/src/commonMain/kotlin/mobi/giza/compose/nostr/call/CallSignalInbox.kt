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
 * docs/p2p-voice-calls.md, D1 and Phase 0.
 *
 * - **Fresh only.** NIP-AC: an event older than [CallSignals.MAX_AGE_SECONDS] MUST be discarded.
 *   One from further ahead than [CallSignals.CLOCK_SLACK_SECONDS] is a clock nobody should ring for.
 * - **Once.** The same event arrives from every relay that carried it; the first is kept.
 * - **An offer rings only if [mayRing] says so.** Giza rings for people the user has a chat with,
 *   where NIP-AC suggests people they follow. Everything else in a call -- answers, candidates,
 *   hangups -- is passed on whoever sent it, and the call engine drops what names no call of
 *   its own. The user's own events always pass: another of their devices answered or declined.
 */
class CallSignalReceiver(
    private val signer: NostrSigner,
    private val now: () -> Long,
    private val mayRing: suspend (caller: HexKey) -> Boolean,
    private val deliver: suspend (CallSignal) -> Unit,
    private val me: HexKey = signer.pubKey,
) {
    private val logger = Logger.withTag("CallSignalReceiver")
    private val mutex = Mutex()
    private val seen = LinkedHashMap<HexKey, Long>()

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
        if (signal.type == CallSignal.Type.OFFER && !fromSelf && !mayRing(signal.sender)) {
            logger.d { "$tag dropped: not someone who may ring this identity" }
            return false
        }
        deliver(signal)
        return true
    }

    private companion object {
        const val MAX_SEEN = 512
    }
}
