package mobi.giza.compose.nostr.media

import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.dao.TorrentCleanupDao
import mobi.giza.compose.database.model.TorrentCleanup

/**
 * The engine's record of what it may be running, in [TorrentCleanup]. docs/p2p-media-webtorrent.md, D9.
 *
 * A torrent is entered as it starts, due only after [AttachmentSweeper.ORPHAN_AGE_SECONDS] so a
 * send or fetch has time to record the attachment that wants it. It leaves once a stop succeeds.
 * A stop that fails, or is cancelled, leaves it due at once, for the sweeper. With no [store] it
 * records nothing, which is what tests without a database get.
 */
class TorrentLedger(
    private val store: TorrentCleanupDao?,
    private val now: () -> Instant,
) {
    suspend fun started(infoHashHex: String) {
        val store = store ?: return
        val at = now()
        store.upsert(TorrentCleanup(infoHashHex.lowercase(), createdAt = at, nextAttemptAt = Instant.fromEpochSeconds(at.epochSeconds + AttachmentSweeper.ORPHAN_AGE_SECONDS)))
    }

    /** Runs [stop] for [infoHashHex], and forgets the torrent only if it returned. */
    suspend fun <T> stopping(infoHashHex: String, stop: suspend () -> T): T {
        val result = try {
            stop()
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                runCatching {
                    val at = now()
                    store?.upsert(TorrentCleanup(infoHashHex.lowercase(), createdAt = at, nextAttemptAt = at))
                }
            }
            throw e
        }
        store?.delete(infoHashHex.lowercase())
        return result
    }

    /** The session closed, and every torrent with it. */
    suspend fun allStopped() {
        runCatching { store?.deleteAll() }.onFailure { if (it is CancellationException) throw it }
    }
}
