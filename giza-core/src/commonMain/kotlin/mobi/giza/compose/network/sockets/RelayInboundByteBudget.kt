package mobi.giza.compose.network.sockets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * Shared aggregate-byte and per-relay message-count budget for buffered incoming relay messages
 * across all active [NostrSocketClientImpl] instances.
 *
 * Enforces a per-relay byte ceiling, a per-relay message count ceiling, and a global byte ceiling
 * across all relays combined. When any ceiling would be exceeded, [acquire] suspends the socket
 * reader — applying backpressure to Ktor's bounded incoming WebSocket frame channel — until
 * collectors consume buffered messages, unsubscribe, or the socket closes.
 *
 * Every successful [acquire] returns a [Lease] whose [Lease.release] is guaranteed idempotent and
 * non-cancellable, preventing byte or slot leaks on coroutine cancellation.
 */
internal class RelayInboundByteBudget(
    val maxPerRelayBytes: Long = DEFAULT_MAX_PER_RELAY_BYTES,
    val maxGlobalBytes: Long = DEFAULT_MAX_GLOBAL_BYTES,
    val maxPerRelayMessages: Int = DEFAULT_MAX_PER_RELAY_MESSAGES,
) {
    companion object {
        /** Per-relay cap on in-flight buffered incoming messages (2 MiB). */
        const val DEFAULT_MAX_PER_RELAY_BYTES: Long = 2L * 1024 * 1024

        /** Aggregate cap on in-flight buffered incoming messages across all relays (16 MiB). */
        const val DEFAULT_MAX_GLOBAL_BYTES: Long = 16L * 1024 * 1024

        /** Per-relay count cap on buffered incoming messages. */
        const val DEFAULT_MAX_PER_RELAY_MESSAGES: Int = 32

        /** Process-wide shared budget used by production sockets. */
        val shared: RelayInboundByteBudget = RelayInboundByteBudget()
    }

    init {
        require(maxPerRelayBytes > 0L) { "maxPerRelayBytes must be positive" }
        require(maxGlobalBytes >= maxPerRelayBytes) { "maxGlobalBytes must be >= maxPerRelayBytes" }
        require(maxPerRelayMessages > 0) { "maxPerRelayMessages must be positive" }
    }

    /**
     * An acquired slice of [RelayInboundByteBudget]. [release] is idempotent and non-cancellable.
     */
    internal class Lease internal constructor(
        private val budget: RelayInboundByteBudget,
        val relayKey: String,
        val bytes: Long,
    ) {
        private var released: Boolean = false

        internal fun markReleasedLocked(): Boolean {
            if (released) return false
            released = true
            return true
        }

        suspend fun release() {
            budget.releaseLease(this)
        }
    }

    private val mutex = Mutex()
    private var globalUsedBytes: Long = 0L
    private val perRelayUsedBytes = mutableMapOf<String, Long>()
    private val perRelayMessageCounts = mutableMapOf<String, Int>()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    internal sealed class AcquireResult {
        internal data class Acquired(val lease: Lease) : AcquireResult()
        internal data object Oversized : AcquireResult()
        internal data object TimedOut : AcquireResult()
    }

    /**
     * Reserves [bytes] and one message slot against [relayKey]'s per-relay ceilings and the
     * global byte ceiling, suspending until capacity is available.
     *
     * Returns `null` without suspending if a single message exceeds [maxPerRelayBytes] or
     * [maxGlobalBytes], preventing deadlock on an impossible reservation.
     */
    suspend fun acquire(relayKey: String, bytes: Long): Lease? =
        (acquireWithTimeout(relayKey, bytes, timeout = null) as? AcquireResult.Acquired)?.lease

    /**
     * Bounded variant of [acquire]: waits at most [timeout] for capacity before returning
     * [AcquireResult.TimedOut] (removing the waiter under [NonCancellable] so stalled collectors
     * on other relays cannot indefinitely block this socket's reader loop).
     */
    suspend fun acquireWithTimeout(
        relayKey: String,
        bytes: Long,
        timeout: Duration?,
    ): AcquireResult {
        val reservedBytes = bytes.coerceAtLeast(1L)
        if (reservedBytes > maxPerRelayBytes || reservedBytes > maxGlobalBytes) {
            return AcquireResult.Oversized
        }

        var lateAcquiredLease: Lease? = null
        val acquired: Lease? = try {
            if (timeout != null) {
                withTimeoutOrNull(timeout) {
                    acquireLoop(relayKey, reservedBytes) { lease ->
                        lateAcquiredLease = lease
                    }
                }
            } else {
                acquireLoop(relayKey, reservedBytes) { lease ->
                    lateAcquiredLease = lease
                }
            }
        } catch (e: CancellationException) {
            // Release any lease reserved inside mutex.withLock right before external cancellation.
            lateAcquiredLease?.release()
            throw e
        }
        if (acquired != null) return AcquireResult.Acquired(acquired)
        // Guard against the cancellation race where acquireLoop reserved a Lease just as
        // withTimeoutOrNull expired: release any late-acquired lease so global bytes never leak.
        lateAcquiredLease?.release()
        return AcquireResult.TimedOut
    }

    private suspend fun acquireLoop(
        relayKey: String,
        reservedBytes: Long,
        onAcquiredLocked: (Lease) -> Unit,
    ): Lease {
        while (true) {
            var lease: Lease? = null
            var signal: CompletableDeferred<Unit>? = null
            mutex.withLock {
                val relayUsed = perRelayUsedBytes[relayKey] ?: 0L
                val relayCount = perRelayMessageCounts[relayKey] ?: 0
                if (
                    relayCount < maxPerRelayMessages &&
                    relayUsed + reservedBytes <= maxPerRelayBytes &&
                    globalUsedBytes + reservedBytes <= maxGlobalBytes
                ) {
                    perRelayUsedBytes[relayKey] = relayUsed + reservedBytes
                    perRelayMessageCounts[relayKey] = relayCount + 1
                    globalUsedBytes += reservedBytes
                    val created = Lease(this, relayKey, reservedBytes)
                    onAcquiredLocked(created)
                    lease = created
                } else {
                    signal = CompletableDeferred<Unit>().also { waiters.addLast(it) }
                }
            }
            if (lease != null) return lease
            val waitSignal = signal!!
            try {
                waitSignal.await()
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    mutex.withLock { waiters.remove(waitSignal) }
                }
                throw e
            }
        }
    }

    internal suspend fun releaseLease(lease: Lease) {
        withContext(NonCancellable) {
            val toWake: List<CompletableDeferred<Unit>> = mutex.withLock {
                if (!lease.markReleasedLocked()) return@withLock emptyList()
                val currentRelay = perRelayUsedBytes[lease.relayKey] ?: 0L
                val nextRelay = (currentRelay - lease.bytes).coerceAtLeast(0L)
                if (nextRelay == 0L) {
                    perRelayUsedBytes.remove(lease.relayKey)
                } else {
                    perRelayUsedBytes[lease.relayKey] = nextRelay
                }
                val currentCount = perRelayMessageCounts[lease.relayKey] ?: 0
                val nextCount = (currentCount - 1).coerceAtLeast(0)
                if (nextCount == 0) {
                    perRelayMessageCounts.remove(lease.relayKey)
                } else {
                    perRelayMessageCounts[lease.relayKey] = nextCount
                }
                globalUsedBytes = (globalUsedBytes - lease.bytes).coerceAtLeast(0L)
                if (waiters.isEmpty()) {
                    emptyList()
                } else {
                    buildList(waiters.size) {
                        while (waiters.isNotEmpty()) add(waiters.removeFirst())
                    }
                }
            }
            for (waiter in toWake) {
                waiter.complete(Unit)
            }
        }
    }

    internal suspend fun currentGlobalBytes(): Long = mutex.withLock { globalUsedBytes }

    internal suspend fun currentRelayBytes(relayKey: String): Long = mutex.withLock {
        perRelayUsedBytes[relayKey] ?: 0L
    }
}
