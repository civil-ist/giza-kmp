package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.displayUrl
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Normalizes a relay URL into a canonical comparison key (stripping trailing slashes and case
 * differences) without throwing on malformed input.
 */
internal fun normalizedRelayComparisonKey(relayURL: String): String =
    runCatching { NormalizedRelayUrl(relayURL).displayUrl() }
        .getOrElse { relayURL.trim().trimEnd('/').lowercase() }

/**
 * Bounded in-session retry policy for `BroadcastNostrEventRequest` rows that ended in
 * [BroadcastStatus.FAILED] (for example, a transient relay write stall or socket timeout).
 *
 * - Never selects non-`failed` rows (leaves `processing`, `published`, and terminal `rejected` alone).
 * - Only retries rows whose target relay is currently connected (or just reconnected).
 * - Applies exponential backoff (`30s, 60s, 120s, 240s, 480s, 600s`) on periodic sweeps and a short
 *   cooldown (`5s`) on reconnect transitions so a flapping socket cannot hammer a relay.
 * - Caps retries per request ID per session at [maxAttempts] and preserves attempt counts while a
 *   retried row is temporarily in `pending`/`processing`.
 */
class FailedBroadcastRetryTracker(
    private val maxAttempts: Int = MAX_IN_SESSION_RETRIES,
    private val baseDelay: Duration = BASE_RETRY_DELAY,
    private val maxDelay: Duration = MAX_RETRY_DELAY,
    private val reconnectCooldown: Duration = RECONNECT_COOLDOWN,
    private val maxTrackedIds: Int = MAX_TRACKED_IDS,
) {
    companion object {
        const val MAX_IN_SESSION_RETRIES = 6
        val BASE_RETRY_DELAY: Duration = 30.seconds
        val MAX_RETRY_DELAY: Duration = 600.seconds
        val RECONNECT_COOLDOWN: Duration = 5.seconds
        const val MAX_TRACKED_IDS = 1_024
    }

    private val attemptsById = LinkedHashMap<Long, Int>()

    /** Forget retry history for a request that reached a terminal state (`published` / `rejected`). */
    fun clear(requestId: Long) {
        attemptsById.remove(requestId)
    }

    /** Reset all per-session attempt state (e.g., on identity switch). */
    fun reset() {
        attemptsById.clear()
    }

    fun attemptCount(requestId: Long): Int = attemptsById[requestId] ?: 0

    fun backoffForAttempt(attemptIndex: Int): Duration {
        val clampedShift = attemptIndex.coerceIn(0, 10)
        val candidate = baseDelay * (1 shl clampedShift)
        return if (candidate > maxDelay) maxDelay else candidate
    }

    fun selectIdsToRequeue(
        failedRequests: List<BroadcastNostrEventRequest>,
        connectedRelays: Set<String>,
        reconnectedRelays: Set<String> = emptySet(),
        now: Instant,
    ): List<Long> {
        if (failedRequests.isEmpty()) return emptyList()

        val normalizedConnected = connectedRelays.mapTo(HashSet(connectedRelays.size)) {
            normalizedRelayComparisonKey(it)
        }
        val normalizedReconnected = reconnectedRelays.mapTo(HashSet(reconnectedRelays.size)) {
            normalizedRelayComparisonKey(it)
        }

        val selected = mutableListOf<Long>()
        for (request in failedRequests) {
            if (request.status != BroadcastStatus.FAILED) continue
            val relayKey = normalizedRelayComparisonKey(request.relayURL)
            val isReconnected = relayKey in normalizedReconnected
            if (!isReconnected && relayKey !in normalizedConnected) continue

            val attempts = attemptsById[request.id] ?: 0
            if (attempts >= maxAttempts) continue

            val requiredDelay = if (isReconnected) {
                reconnectCooldown
            } else {
                backoffForAttempt(attempts)
            }
            if (now < request.updatedAt + requiredDelay) continue

            attemptsById.remove(request.id)
            attemptsById[request.id] = attempts + 1
            evictOldestIfNeeded()
            selected.add(request.id)
        }
        return selected
    }

    private fun evictOldestIfNeeded() {
        while (attemptsById.size > maxTrackedIds) {
            val oldest = attemptsById.entries.firstOrNull()?.key ?: break
            attemptsById.remove(oldest)
        }
    }
}
