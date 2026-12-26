package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Normalizes a relay URL into a scheme-preserving canonical comparison key (lowercasing scheme
 * and host, canonicalizing default ports and redundant trailing slashes, upgrading `https://` to
 * `wss://`, and keeping `ws://` distinct from `wss://`) without throwing on malformed input.
 */
internal fun normalizedRelayComparisonKey(relayURL: String): String {
    val trimmed = relayURL.trim()
    if (trimmed.isEmpty()) return ""
    val schemeUpgraded = if (trimmed.startsWith("https://", ignoreCase = true)) {
        "wss://" + trimmed.substring(8)
    } else {
        trimmed
    }
    val collapsedTrailingSlashes = collapseRedundantTrailingSlashes(schemeUpgraded)
    val normalized = RelayUrlNormalizer.normalizeOrNull(collapsedTrailingSlashes)?.url
    if (normalized != null) {
        return normalized.trimEnd('/')
    }
    return collapsedTrailingSlashes.lowercase().trimEnd('/')
}

private fun collapseRedundantTrailingSlashes(url: String): String {
    val schemeIdx = url.indexOf("://")
    if (schemeIdx < 0) return url.trimEnd('/')
    val afterScheme = schemeIdx + 3
    if (afterScheme >= url.length) return url
    val queryOrFragment = url.indexOfAny(charArrayOf('?', '#'), startIndex = afterScheme)
    if (queryOrFragment >= 0) return url
    return url.trimEnd('/')
}

/**
 * Bounded in-session retry policy for `BroadcastNostrEventRequest` rows that ended in
 * [BroadcastStatus.FAILED] (for example, a transient relay write stall or socket timeout).
 *
 * - Never selects non-`failed` rows (leaves `processing`, `published`, and terminal `rejected` alone).
 * - Only retries rows whose target relay is currently connected (or just reconnected).
 * - Applies exponential backoff (`30s, 60s, 120s, 240s, 480s, 600s`) on periodic sweeps and a short
 *   cooldown (`5s`) on reconnect transitions so a flapping socket cannot hammer a relay.
 * - Caps retries per request ID per session at [maxAttempts], preserves attempt counts while a
 *   retried row is in `pending`/`processing` (including long backlogs or app suspension via
 *   [inFlightRequestIds]), clears entries explicitly on terminal transitions, and fails closed at
 *   [maxTrackedIds] instead of evicting exhausted entries and restarting their retry budget.
 */
class FailedBroadcastRetryTracker(
    private val maxAttempts: Int = MAX_IN_SESSION_RETRIES,
    private val baseDelay: Duration = BASE_RETRY_DELAY,
    private val maxDelay: Duration = MAX_RETRY_DELAY,
    private val reconnectCooldown: Duration = RECONNECT_COOLDOWN,
    private val maxTrackedIds: Int = MAX_TRACKED_IDS,
    private val staleEntryTtl: Duration = MAX_RETRY_DELAY * 2,
) {
    companion object {
        const val MAX_IN_SESSION_RETRIES = 6
        val BASE_RETRY_DELAY: Duration = 30.seconds
        val MAX_RETRY_DELAY: Duration = 600.seconds
        val RECONNECT_COOLDOWN: Duration = 5.seconds
        const val MAX_TRACKED_IDS = 1_024
    }

    private data class TrackedAttempt(
        val attempts: Int,
        val lastSeenAt: Instant,
    )

    private val attemptsById = LinkedHashMap<Long, TrackedAttempt>()

    /** Forget retry history for a request that reached a terminal state (`published` / `rejected`). */
    fun clear(requestId: Long) {
        attemptsById.remove(requestId)
    }

    /** Reset all per-session attempt state (for explicit database wipe or tests; never on profile switch). */
    fun reset() {
        attemptsById.clear()
    }

    fun attemptCount(requestId: Long): Int = attemptsById[requestId]?.attempts ?: 0

    fun backoffForAttempt(attemptIndex: Int): Duration {
        val clampedShift = attemptIndex.coerceIn(0, 10)
        val candidate = baseDelay * (1 shl clampedShift)
        return if (candidate > maxDelay) maxDelay else candidate
    }

    /**
     * Selects failed request IDs eligible for retry right now without mutating attempt counts
     * until [recordRequeued] confirms the database update succeeded.
     *
     * Pass [inFlightRequestIds] (`pending`/`processing` row IDs currently in the database) so a
     * retried row that spends longer than [staleEntryTtl] in flight never loses its retry count.
     */
    fun selectIdsToRequeue(
        failedRequests: List<BroadcastNostrEventRequest>,
        connectedRelays: Set<String>,
        reconnectedRelays: Set<String> = emptySet(),
        now: Instant,
        inFlightRequestIds: Set<Long> = emptySet(),
    ): List<Long> {
        val activeFailedIds = failedRequests
            .asSequence()
            .filter { it.status == BroadcastStatus.FAILED }
            .mapTo(HashSet(failedRequests.size)) { it.id }
        // Refresh last-seen timestamps for all currently failed OR in-flight rows so active,
        // retried, and exhausted rows stay pinned and never have their retry budget reset.
        for (id in activeFailedIds) {
            val tracked = attemptsById[id]
            if (tracked != null) {
                attemptsById[id] = tracked.copy(lastSeenAt = now)
            }
        }
        for (id in inFlightRequestIds) {
            val tracked = attemptsById[id]
            if (tracked != null) {
                attemptsById[id] = tracked.copy(lastSeenAt = now)
            }
        }
        // Only prune entries that are neither `failed` nor in-flight AND have remained absent
        // beyond `staleEntryTtl` (fallback cleanup if an explicit `clear()` notification was missed).
        val staleIterator = attemptsById.entries.iterator()
        while (staleIterator.hasNext()) {
            val (id, tracked) = staleIterator.next()
            if (id !in activeFailedIds && id !in inFlightRequestIds && now >= tracked.lastSeenAt + staleEntryTtl) {
                staleIterator.remove()
            }
        }

        if (failedRequests.isEmpty()) return emptyList()

        val normalizedConnected = connectedRelays.mapTo(HashSet(connectedRelays.size)) {
            normalizedRelayComparisonKey(it)
        }
        val normalizedReconnected = reconnectedRelays.mapTo(HashSet(reconnectedRelays.size)) {
            normalizedRelayComparisonKey(it)
        }

        val selected = mutableListOf<Long>()
        var projectedTrackedSize = attemptsById.size
        for (request in failedRequests) {
            if (request.status != BroadcastStatus.FAILED) continue
            val relayKey = normalizedRelayComparisonKey(request.relayURL)
            val isReconnected = relayKey in normalizedReconnected
            if (!isReconnected && relayKey !in normalizedConnected) continue

            val existing = attemptsById[request.id]
            if (existing == null && projectedTrackedSize >= maxTrackedIds) {
                // Fail closed at capacity rather than evicting exhausted rows and restarting
                // their retry budget.
                continue
            }

            val attempts = existing?.attempts ?: 0
            if (attempts >= maxAttempts) continue

            val requiredDelay = if (isReconnected) {
                reconnectCooldown
            } else {
                backoffForAttempt(attempts)
            }
            if (now < request.updatedAt + requiredDelay) continue

            if (existing == null) {
                projectedTrackedSize += 1
            }
            selected.add(request.id)
        }
        return selected
    }

    /** Records that [ids] were successfully requeued in the database. */
    fun recordRequeued(ids: Collection<Long>, now: Instant) {
        for (id in ids) {
            val existing = attemptsById[id]
            if (existing == null && attemptsById.size >= maxTrackedIds) continue
            val nextAttempts = (existing?.attempts ?: 0) + 1
            attemptsById[id] = TrackedAttempt(attempts = nextAttempts, lastSeenAt = now)
        }
    }
}
