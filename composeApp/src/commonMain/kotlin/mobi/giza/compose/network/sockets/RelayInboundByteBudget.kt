package mobi.giza.compose.network.sockets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Shared aggregate-byte budget for buffered incoming relay messages across all active
 * [NostrSocketClientImpl] instances.
 *
 * Enforces both a per-relay ceiling (so one slow or flooding relay cannot starve other relays)
 * and a global ceiling across all relays combined. When either ceiling would be exceeded,
 * [acquire] suspends the socket reader — applying backpressure to Ktor's bounded incoming
 * WebSocket frame channel — until collectors consume buffered messages or cancel.
 */
internal class RelayInboundByteBudget(
    val maxPerRelayBytes: Long = DEFAULT_MAX_PER_RELAY_BYTES,
    val maxGlobalBytes: Long = DEFAULT_MAX_GLOBAL_BYTES,
) {
    companion object {
        /** Per-relay cap on in-flight buffered incoming messages (8 MiB). */
        const val DEFAULT_MAX_PER_RELAY_BYTES: Long = 8L * 1024 * 1024

        /** Aggregate cap on in-flight buffered incoming messages across all relays (24 MiB). */
        const val DEFAULT_MAX_GLOBAL_BYTES: Long = 24L * 1024 * 1024

        /** Process-wide shared budget used by production sockets. */
        val shared: RelayInboundByteBudget = RelayInboundByteBudget()
    }

    init {
        require(maxPerRelayBytes > 0L) { "maxPerRelayBytes must be positive" }
        require(maxGlobalBytes >= maxPerRelayBytes) { "maxGlobalBytes must be >= maxPerRelayBytes" }
    }

    private val mutex = Mutex()
    private var globalUsedBytes: Long = 0L
    private val perRelayUsedBytes = mutableMapOf<String, Long>()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    /**
     * Reserves [bytes] against both [relayKey]'s per-relay ceiling and the global ceiling,
     * suspending until capacity is available.
     *
     * Returns `false` without suspending if a single message exceeds [maxPerRelayBytes] or
     * [maxGlobalBytes], preventing deadlock on an impossible reservation.
     */
    suspend fun acquire(relayKey: String, bytes: Long): Boolean {
        if (bytes <= 0L) return true
        if (bytes > maxPerRelayBytes || bytes > maxGlobalBytes) return false

        while (true) {
            val signal: CompletableDeferred<Unit>? = mutex.withLock {
                val relayUsed = perRelayUsedBytes[relayKey] ?: 0L
                if (relayUsed + bytes <= maxPerRelayBytes && globalUsedBytes + bytes <= maxGlobalBytes) {
                    perRelayUsedBytes[relayKey] = relayUsed + bytes
                    globalUsedBytes += bytes
                    null
                } else {
                    CompletableDeferred<Unit>().also { waiters.addLast(it) }
                }
            }
            if (signal == null) return true
            try {
                signal.await()
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    mutex.withLock { waiters.remove(signal) }
                }
                throw e
            }
        }
    }

    /** Releases [bytes] previously reserved for [relayKey] and wakes waiting socket readers. */
    suspend fun release(relayKey: String, bytes: Long) {
        if (bytes <= 0L) return
        val toWake: List<CompletableDeferred<Unit>> = mutex.withLock {
            val currentRelay = perRelayUsedBytes[relayKey] ?: 0L
            val nextRelay = (currentRelay - bytes).coerceAtLeast(0L)
            if (nextRelay == 0L) {
                perRelayUsedBytes.remove(relayKey)
            } else {
                perRelayUsedBytes[relayKey] = nextRelay
            }
            globalUsedBytes = (globalUsedBytes - bytes).coerceAtLeast(0L)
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

    internal suspend fun currentGlobalBytes(): Long = mutex.withLock { globalUsedBytes }

    internal suspend fun currentRelayBytes(relayKey: String): Long = mutex.withLock {
        perRelayUsedBytes[relayKey] ?: 0L
    }
}
