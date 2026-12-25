package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Where peer signals arrive, between the places that hear them and the transfer engine that
 * answers them. docs/p2p-media-webtorrent.md, D4.
 *
 * Two places hear them, and neither may do the engine's work: the live subscription hears
 * ephemeral wraps (kind 21059) and holds no signer for a remote identity, and the gift-wrap
 * pipeline opens stored fallback wraps (kind 1059) inside a database transaction, where nothing
 * should wait on a socket. Both hand over and return; [forwardTo] drains them outside.
 *
 * One process-wide inbox, because one identity is active at a time and the database layer that
 * hears fallback wraps is built without the engine. So each opened signal carries the identity it
 * was opened for, and [forwardTo] hands an engine only its own: a signal queued for one profile
 * as the app switches to another is dropped, never answered with the other profile's addresses.
 * A sealed wrap needs no such mark, since only its recipient's signer opens it. The buffers are small and drop the oldest
 * signal: an offer is only worth answering within seconds, and a burst nobody is draining is
 * worth nothing later.
 */
object PeerSignalInbox {
    private const val CAPACITY = 64
    private val logger = Logger.withTag("PeerSignalInbox")

    private val wraps = Channel<Event>(CAPACITY, BufferOverflow.DROP_OLDEST)
    private class Addressed(val recipient: HexKey, val signal: PeerSignalWraps.Opened)

    private val opened = Channel<Addressed>(CAPACITY, BufferOverflow.DROP_OLDEST)

    /** An ephemeral wrap from the live subscription, still sealed. */
    fun offerWrap(wrap: Event) {
        val result = wraps.trySend(wrap)
        if (result.isFailure) logger.w { "offerWrap failed for wrap=${wrap.id.take(8)} kind=${wrap.kind}" }
    }

    /** A signal the gift-wrap pipeline already opened for [recipient], whose seal it checked. */
    fun offerOpened(recipient: HexKey, signal: PeerSignalWraps.Opened) {
        val result = opened.trySend(Addressed(recipient.lowercase(), signal))
        if (result.isFailure) logger.w { "offerOpened failed for recipient=${recipient.take(8)}" }
    }

    /** The next opened signal waiting, and who it was opened for, for a test with no engine draining the inbox. */
    internal fun pollOpened(): Pair<HexKey, PeerSignalWraps.Opened>? = opened.tryReceive().getOrNull()?.let { it.recipient to it.signal }

    /** Hands everything that arrives for [recipient] to [relay], until cancelled. */
    suspend fun forwardTo(relay: NostrPeerSignalRelay, recipient: HexKey): Unit = coroutineScope {
        val me = recipient.lowercase()
        launch {
            for (wrap in wraps) {
                runCatching { relay.receive(wrap) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        logger.w(throwable = e) { "relay.receive failed for wrap id=${wrap.id.take(8)} kind=${wrap.kind}" }
                    }
            }
        }
        launch {
            for (addressed in opened) {
                if (addressed.recipient != me) continue
                runCatching { relay.receiveOpened(addressed.signal) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        logger.w(throwable = e) { "relay.receiveOpened failed for infoHash=${addressed.signal.signal.infoHashHex.take(8)}" }
                    }
            }
        }
    }
}
