package mobi.giza.compose.bunker

import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequest
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestConnect
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetPublicKey
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestGetRelays
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestLogout
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip04Decrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip04Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Decrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestNip44Encrypt
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestPing
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSign
import com.vitorpamplona.quartz.nip46RemoteSigner.BunkerRequestSwitchRelays
import com.vitorpamplona.quartz.nip46RemoteSigner.server.BunkerRequestProcessor
import com.vitorpamplona.quartz.nip46RemoteSigner.server.Nip46ConnectDecision
import com.vitorpamplona.quartz.nip46RemoteSigner.server.Nip46RequestAuthorizer
import kotlin.coroutines.coroutineContext
import kotlin.time.Clock
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.extensions.toHex

/** Metadata recorded for a client paired with a group bunker. */
data class PairedBunkerClient(
    val clientPubKey: HexKey,
    val name: String? = null,
    val url: String? = null,
    val relays: Set<String> = emptySet(),
)

/**
 * NIP-46 request authorizer for a Giza FROST threshold group bunker.
 *
 * Security invariants:
 * - Fail-closed pairing with single-use secret rotation: new clients must present the
 *   current pairing secret via constant-time comparison on `connect`. Once paired, the
 *   secret rotates immediately so a copied/shoulder-surfed `bunker://` URI cannot pair
 *   another client, while already-paired clients reconnect cleanly via `"ack"`.
 * - Signing-only surface: all NIP-04 and NIP-44 ECDH encrypt/decrypt requests are rejected
 *   unconditionally (no threshold ECDH).
 * - Internal protocol protection: `sign_event` requests must pass [GroupBunkerPolicy.validate]
 *   (kind denylist, size bounds, and `created_at` drift bounds) before any FROST signing
 *   proposal is opened in the group room.
 * - Per-client sliding-window rate limit on `sign_event` proposals so a buggy or compromised
 *   paired application cannot flood admin approval queues.
 */
class GroupBunkerAuthorizer(
    initialSecret: String,
    private val maxPairedClients: Int = 8,
    private val rotateSecretOnPair: Boolean = true,
    private val secretGenerator: () -> String = { RandomInstance.bytes(16).toHex() },
    private val onSecretRotated: ((String) -> Unit)? = null,
    private val maxSignRequestsPerWindow: Int = DEFAULT_MAX_SIGN_REQUESTS_PER_WINDOW,
    private val rateLimitWindowMs: Long = DEFAULT_RATE_LIMIT_WINDOW_MS,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val onClientRevoked: suspend (clientPubKey: HexKey?) -> Unit = {},
) : Nip46RequestAuthorizer {

    private val mutex = Mutex()
    private var currentSecret: String = initialSecret
    private val _pairedClients = MutableStateFlow<Set<HexKey>>(emptySet())
    val pairedClients: StateFlow<Set<HexKey>> = _pairedClients.asStateFlow()
    private val _pairedClientDetails = MutableStateFlow<List<PairedBunkerClient>>(emptyList())
    val pairedClientDetails: StateFlow<List<PairedBunkerClient>> = _pairedClientDetails.asStateFlow()

    // Per-client sliding window of accepted `sign_event` timestamps (epoch ms).
    private val signTimestamps = mutableMapOf<HexKey, ArrayDeque<Long>>()

    private data class PendingSignRequester(
        val clientPubKey: HexKey,
        val requestId: String,
        val authorizationGeneration: Long,
        val job: Job?,
        val recordedAtMs: Long,
    )

    private data class ConsumedSignRequest(
        val requestId: String,
        val clientPubKey: HexKey,
        val authorizationGeneration: Long,
    )

    private data class OutstandingRequest(val requestId: String, val clientPubKey: HexKey)

    // Correlates `authorize(clientPubKey, BunkerRequestSign)` to the subsequent `NostrSigner.sign(...)`
    // call running in the same coroutine so post-quorum checks remain scoped to the requester.
    private val pendingSignRequesters = mutableMapOf<String, ArrayDeque<PendingSignRequester>>()
    private val consumedSignRequests = mutableMapOf<Job, ConsumedSignRequest>()
    private val outstandingRequests = mutableSetOf<OutstandingRequest>()
    private val authorizationGenerations = MutableStateFlow<Map<HexKey, Long>>(emptyMap())
    private var nextAuthorizationGeneration = 0L

    internal fun authorizationGeneration(clientPubKey: HexKey): Long? =
        authorizationGenerations.value[clientPubKey.lowercase()]

    internal suspend fun responseCorrelation(): GroupBunkerResponseCorrelation? {
        val callerJob = coroutineContext[Job] ?: return null
        return mutex.withLock {
            consumedSignRequests[callerJob]?.let {
                GroupBunkerResponseCorrelation(it.requestId, it.clientPubKey, it.authorizationGeneration)
            }
        }
    }

    internal suspend fun discardResponseCorrelation(callerJob: Job?) {
        if (callerJob == null) return
        mutex.withLock {
            val consumed = consumedSignRequests.remove(callerJob)
            val pending = pendingSignRequesters.values.firstNotNullOfOrNull { queue ->
                queue.firstOrNull { it.job === callerJob }
            }
            val requestId = consumed?.requestId ?: pending?.requestId
            val client = consumed?.clientPubKey ?: pending?.clientPubKey
            pendingSignRequesters.values.forEach { queue -> queue.removeAll { it.job === callerJob } }
            if (requestId != null && client != null) {
                outstandingRequests.remove(OutstandingRequest(requestId, client))
            }
        }
    }

    internal suspend fun completeResponse(correlation: GroupBunkerResponseCorrelation) {
        mutex.withLock {
            consumedSignRequests.entries.removeAll {
                it.value.requestId == correlation.requestId &&
                    it.value.clientPubKey == correlation.clientPubKey.lowercase()
            }
            pendingSignRequesters.values.forEach { queue ->
                queue.removeAll {
                    it.requestId == correlation.requestId &&
                        it.clientPubKey == correlation.clientPubKey.lowercase()
                }
            }
            outstandingRequests.remove(
                OutstandingRequest(correlation.requestId, correlation.clientPubKey.lowercase()),
            )
        }
    }

    override suspend fun isPaired(clientPubKey: HexKey): Boolean =
        clientPubKey.lowercase() in _pairedClients.value

    fun hasPairedClients(): Boolean = _pairedClients.value.isNotEmpty()

    suspend fun currentPairingSecret(): String = mutex.withLock { currentSecret }

    override suspend fun onConnect(
        clientPubKey: HexKey,
        request: BunkerRequestConnect,
    ): Nip46ConnectDecision {
        var rotatedTo: String? = null
        val decision = mutex.withLock {
            val normalized = clientPubKey.lowercase()
            val current = _pairedClients.value
            // Already-paired clients keep reconnecting cleanly even after the pairing
            // secret rotated for future pairings.
            if (normalized in current) {
                return@withLock Nip46ConnectDecision.Accept(BunkerRequestProcessor.ACK)
            }
            val providedSecret = request.secret
            if (currentSecret.isBlank() || providedSecret == null || !constantTimeEquals(currentSecret, providedSecret)) {
                return@withLock Nip46ConnectDecision.Reject("Invalid or missing bunker pairing secret")
            }
            if (current.size >= maxPairedClients) {
                return@withLock Nip46ConnectDecision.Reject("Maximum connected clients reached for this group bunker")
            }
            _pairedClients.update { it + normalized }
            upsertClientDetailLocked(PairedBunkerClient(clientPubKey = normalized))
            authorizationGenerations.update { it + (normalized to nextAuthorizationGeneration) }
            nextAuthorizationGeneration++
            if (rotateSecretOnPair) {
                val fresh = secretGenerator()
                if (fresh.isNotBlank()) {
                    currentSecret = fresh
                    rotatedTo = fresh
                }
            }
            Nip46ConnectDecision.Accept(BunkerRequestProcessor.ACK)
        }
        rotatedTo?.let { onSecretRotated?.invoke(it) }
        return decision
    }

    /**
     * Pairs an external app via client-initiated `nostrconnect://` approval without rotating
     * the bunker's own `bunker://` pairing secret.
     */
    suspend fun pairClientInitiated(client: PairedBunkerClient): Result<Long> = mutex.withLock {
        val normalized = client.clientPubKey.lowercase()
        val current = _pairedClients.value
        val existingGeneration = authorizationGenerations.value[normalized]
        if (normalized !in current && current.size >= maxPairedClients) {
            return@withLock Result.failure(
                IllegalStateException("Maximum connected clients reached for this group bunker"),
            )
        }
        val generation = if (existingGeneration != null) {
            existingGeneration
        } else {
            val next = nextAuthorizationGeneration
            nextAuthorizationGeneration++
            authorizationGenerations.update { it + (normalized to next) }
            next
        }
        _pairedClients.update { it + normalized }
        upsertClientDetailLocked(client.copy(clientPubKey = normalized))
        Result.success(generation)
    }

    private fun upsertClientDetailLocked(detail: PairedBunkerClient) {
        _pairedClientDetails.update { list ->
            val filtered = list.filterNot { it.clientPubKey == detail.clientPubKey }
            filtered + detail
        }
    }

    override suspend fun authorize(
        clientPubKey: HexKey,
        request: BunkerRequest,
    ): Boolean {
        val normalized = clientPubKey.lowercase()
        if (normalized !in _pairedClients.value) return false
        return when (request) {
            is BunkerRequestPing,
            is BunkerRequestGetPublicKey,
            is BunkerRequestGetRelays,
            is BunkerRequestSwitchRelays,
            is BunkerRequestLogout -> true

            is BunkerRequestSign -> {
                val nowSeconds = nowMillis() / 1000L
                val policyOk = GroupBunkerPolicy.validate(
                    template = request.event,
                    nowEpochSeconds = nowSeconds,
                ) is GroupBunkerPolicy.Decision.Allowed
                if (!policyOk) return false
                val callerJob = coroutineContext[Job]
                val fingerprint = signRequestFingerprint(
                    createdAt = request.event.createdAt,
                    kind = request.event.kind,
                    tags = request.event.tags,
                    content = request.event.content,
                )
                claimSignBudgetAndRecordRequester(normalized, request.id, fingerprint, callerJob)
            }

            // Threshold group bunker intentionally refuses all ECDH operations.
            is BunkerRequestNip04Encrypt,
            is BunkerRequestNip04Decrypt,
            is BunkerRequestNip44Encrypt,
            is BunkerRequestNip44Decrypt -> false

            else -> false
        }
    }

    private suspend fun claimSignBudgetAndRecordRequester(
        normalizedClient: HexKey,
        requestId: String,
        fingerprint: String,
        callerJob: Job?,
    ): Boolean = mutex.withLock {
        if (normalizedClient !in _pairedClients.value) return false
        val generation = authorizationGenerations.value[normalizedClient] ?: return false
        val outstanding = OutstandingRequest(requestId, normalizedClient)
        if (!outstandingRequests.add(outstanding)) return false
        if (maxSignRequestsPerWindow <= 0) {
            outstandingRequests.remove(outstanding)
            return false
        }
        val now = nowMillis()
        val cutoff = now - rateLimitWindowMs
        pruneExpiredPendingLocked(cutoff)
        val window = signTimestamps.getOrPut(normalizedClient) { ArrayDeque() }
        while (window.isNotEmpty() && window.first() < cutoff) {
            window.removeFirst()
        }
        if (window.size >= maxSignRequestsPerWindow) {
            outstandingRequests.remove(outstanding)
            return false
        }
        window.addLast(now)
        val queue = pendingSignRequesters.getOrPut(fingerprint) { ArrayDeque() }
        queue.addLast(
            PendingSignRequester(
                clientPubKey = normalizedClient,
                requestId = requestId,
                authorizationGeneration = generation,
                job = callerJob,
                recordedAtMs = now,
            ),
        )
        true
    }

    /**
     * Consumes and returns the paired client pubkey recorded by [authorize] for the signing
     * template matching `(createdAt, kind, tags, content)` in the current coroutine's [Job].
     */
    suspend fun consumePendingSignClient(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ): HexKey? {
        val callerJob = coroutineContext[Job]
        return mutex.withLock {
            val cutoff = nowMillis() - rateLimitWindowMs
            pruneExpiredPendingLocked(cutoff)
            val fingerprint = signRequestFingerprint(createdAt, kind, tags, content)
            val queue = pendingSignRequesters[fingerprint] ?: return@withLock null
            val matched = if (callerJob != null) {
                val iter = queue.iterator()
                var found: PendingSignRequester? = null
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.job === callerJob) {
                        iter.remove()
                        found = entry
                        break
                    }
                }
                found
            } else {
                queue.removeFirstOrNull()
            }
            if (queue.isEmpty()) {
                pendingSignRequesters.remove(fingerprint)
            }
            if (matched != null && callerJob != null) {
                consumedSignRequests[callerJob] = ConsumedSignRequest(
                    matched.requestId,
                    matched.clientPubKey,
                    matched.authorizationGeneration,
                )
            }
            matched?.clientPubKey
        }
    }

    private fun pruneExpiredPendingLocked(cutoffMs: Long) {
        val mapIter = pendingSignRequesters.entries.iterator()
        while (mapIter.hasNext()) {
            val (_, queue) = mapIter.next()
            while (queue.isNotEmpty() && queue.first().recordedAtMs < cutoffMs) {
                val expired = queue.removeFirst()
                outstandingRequests.remove(OutstandingRequest(expired.requestId, expired.clientPubKey))
            }
            if (queue.isEmpty()) {
                mapIter.remove()
            }
        }
    }

    private fun signRequestFingerprint(
        createdAt: Long,
        kind: Int,
        tags: Array<Array<String>>,
        content: String,
    ): String = EventHasher.hashId("0".repeat(64), createdAt, kind, tags, content)

    override suspend fun onLogout(clientPubKey: HexKey) {
        revokeClient(clientPubKey)
    }

    suspend fun revokeClient(clientPubKey: HexKey) {
        val normalized = clientPubKey.lowercase()
        mutex.withLock {
            _pairedClients.update { it - normalized }
            _pairedClientDetails.update { list -> list.filterNot { it.clientPubKey == normalized } }
            signTimestamps.remove(normalized)
            val mapIter = pendingSignRequesters.entries.iterator()
            while (mapIter.hasNext()) {
                val (_, queue) = mapIter.next()
                queue.filter { it.clientPubKey == normalized }.forEach {
                    outstandingRequests.remove(OutstandingRequest(it.requestId, it.clientPubKey))
                }
                queue.removeAll { it.clientPubKey == normalized }
                if (queue.isEmpty()) mapIter.remove()
            }
            consumedSignRequests.entries.removeAll { it.value.clientPubKey == normalized }
            outstandingRequests.removeAll { it.clientPubKey == normalized }
            authorizationGenerations.update { it - normalized }
        }
        onClientRevoked(normalized)
    }

    suspend fun revokeAll() {
        mutex.withLock {
            _pairedClients.value = emptySet()
            _pairedClientDetails.value = emptyList()
            signTimestamps.clear()
            pendingSignRequesters.values.forEach { queue ->
                queue.forEach {
                    outstandingRequests.remove(OutstandingRequest(it.requestId, it.clientPubKey))
                }
            }
            pendingSignRequesters.clear()
            consumedSignRequests.clear()
            outstandingRequests.clear()
            authorizationGenerations.value = emptyMap()
        }
        onClientRevoked(null)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.encodeToByteArray()
        val bBytes = b.encodeToByteArray()
        val maxLen = maxOf(aBytes.size, bBytes.size)
        var diff = aBytes.size xor bBytes.size
        for (i in 0 until maxLen) {
            val ab = if (i < aBytes.size) aBytes[i].toInt() else 0
            val bb = if (i < bBytes.size) bBytes[i].toInt() else 0
            diff = diff or (ab xor bb)
        }
        return diff == 0
    }

    companion object {
        const val DEFAULT_MAX_SIGN_REQUESTS_PER_WINDOW = 10
        const val DEFAULT_RATE_LIMIT_WINDOW_MS = 60_000L
    }
}
