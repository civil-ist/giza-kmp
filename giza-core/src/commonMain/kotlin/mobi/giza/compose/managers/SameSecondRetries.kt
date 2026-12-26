package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.model.NegentropySynchronizeRequest

/**
 * Puts a crowded second's reconciliation that was cut off part-way back to pending within the run
 * ([NegentropySettlement]): it is the only record of the events past a relay's cap in that second,
 * and waiting for the next launch to put it back left them out of reach for the rest of the run.
 *
 * After a pause, which doubles with each try, and only [maxAttempts] times a run. A relay that
 * timed out or asked us to ease off is not answered by asking again straight away, and the row --
 * the oldest in the queue, which is read oldest first -- would be picked up ahead of everything
 * else. Past its tries the row stays `sent`, and the next launch puts it back.
 *
 * A pause cut short by the run ending puts the row back at once, as does a worker cancelled before
 * it ran ([releaseNow]), which costs no try: the relay had no part in it.
 */
internal class SameSecondRetries(
    private val reset: suspend (NegentropySynchronizeRequest) -> Boolean,
    private val delayFor: (attempt: Int) -> Duration = { attempt -> 30.seconds * (1 shl (attempt - 1)) },
    private val maxAttempts: Int = 3,
) {
    private val logger = Logger.withTag("SameSecondRetries")
    private val attempts = mutableMapOf<String, Int>()
    private val guard = Mutex()

    /** Back to pending after its pause; false once it has had its tries this run, or the write failed. */
    suspend fun retry(request: NegentropySynchronizeRequest): Boolean {
        val attempt = guard.withLock {
            val next = (attempts[request.id] ?: 0) + 1
            if (next > maxAttempts) return false
            attempts[request.id] = next
            next
        }
        try {
            delay(delayFor(attempt))
        } catch (e: CancellationException) {
            releaseNow(request)
            throw e
        }
        logger.i { "Reconciling the crowded second ${request.id.take(8)} again (try $attempt of $maxAttempts)" }
        return resetOrLog(request)
    }

    /** Back to pending now, for a worker that will not run it. */
    suspend fun releaseNow(request: NegentropySynchronizeRequest): Boolean =
        withContext(NonCancellable) { resetOrLog(request) }

    private suspend fun resetOrLog(request: NegentropySynchronizeRequest): Boolean {
        var last: Throwable? = null
        repeat(RESET_WRITES) {
            try {
                return reset(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: mobi.giza.compose.security.DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                last = t
            }
        }
        logger.w(last) { "Could not put ${request.id.take(8)} back to pending; the next launch will" }
        return false
    }

    private companion object {
        const val RESET_WRITES = 3
    }
}
