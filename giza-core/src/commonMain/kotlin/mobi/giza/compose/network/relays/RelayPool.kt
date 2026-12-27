package mobi.giza.compose.network.relays

import androidx.annotation.VisibleForTesting
import mobi.giza.compose.network.dto.toRelayDTO
import mobi.giza.compose.network.sockets.filterByEventId
import mobi.giza.compose.network.sockets.filterBySubscriptionId
import mobi.giza.compose.network.sockets.completeOnSubscriptionEnd
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.OptimizedJsonMapper
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.CloseCmd
import com.vitorpamplona.quartz.nip01Core.relay.commands.toRelay.ReqCmd
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip77Negentropy.NegCloseCmd
import com.vitorpamplona.quartz.nip77Negentropy.NegMsgCmd
import com.vitorpamplona.quartz.nip77Negentropy.NegOpenCmd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.timeout
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import mobi.giza.compose.nostr.normalizedRelayComparisonKey
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * As seen in Primal
 *
 * https://github.com/PrimalHQ/primal-android-app/blob/8a912053131764c39711cd0dc5012645498c9a4f/app/src/main/kotlin/net/primal/android/networking/relays/RelayPool.kt
 */
class RelayPool(
    private val nostrSocketClientFactory: mobi.giza.compose.network.sockets.NostrSocketClientFactory,
    private val cachingImportRepository: mobi.giza.compose.repository.CachingImportRepository,
    /**
     * Where this pool's own fire-and-forget work runs: status updates, the socket closes that
     * a relay-list change triggers, and the subscription replay a reconnect triggers.
     * Injectable so a test can drive that work deterministically rather than racing it.
     */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /**
     * Supplies the active Nostr signer (local or NIP-46 remote) for answering NIP-42 AUTH
     * challenges (`kind:22242`). Null disables automatic AUTH responses.
     */
    private val activeSignerProvider: () -> NostrSigner? = { null },
    /**
     * Hard upper bound on simultaneous relay socket clients retained in this pool. When adding
     * a new relay would exceed this cap, idle LRU sockets without retained live subscriptions or
     * active in-flight publishes are closed and evicted first; if all slots are pinned, the new
     * relay is rejected cleanly instead of growing memory unboundedly (M3).
     */
    private val maxSocketClients: Int = DEFAULT_MAX_SOCKET_CLIENTS,
) {
    val logger = Logger.withTag("RelayPool")

    companion object {
        const val PUBLISH_TIMEOUT = 30_000
        const val NIP42_AUTH_KIND = 22242
        const val DEFAULT_MAX_SOCKET_CLIENTS = 32
    }

    init {
        require(maxSocketClients > 0) { "maxSocketClients must be positive" }
    }

    val relays: MutableSet<mobi.giza.compose.network.dto.RelayDTO> = mutableSetOf()

    private val relayMutex = Mutex()
    private val authMutex = Mutex()
    private val authCollectorJobs = mutableMapOf<String, Job>()
    private val latestChallengeByRelay = mutableMapOf<String, String>()
    private val attemptedAuthByRelay = mutableMapOf<String, Pair<String, String>>()
    private val pendingAuthEventIds = mutableMapOf<String, String>()

    /** Monotonic LRU access counter and active in-flight publish/negentropy pins, guarded by [relayMutex]. */
    private var accessSeq: Long = 0L
    private val lastAccessSeqByRelay = mutableMapOf<String, Long>()
    private val activePublishCountsByRelay = mutableMapOf<String, Int>()
    private val activeNegentropySubsByRelay = mutableMapOf<String, MutableSet<String>>()

    /**
     * The REQ text of every subscription still believed to be open, keyed by normalized
     * relay url and then by subscription id, so a socket that comes back can be handed
     * its subscriptions again.
     *
     * Only plain REQs live here. A negentropy exchange is stateful — NEG-OPEN carries a
     * fingerprint of the local set and each round depends on the last — so replaying one
     * mid-exchange would reconcile against a conversation the relay is no longer having.
     * An interrupted negentropy request is abandoned and re-queued instead.
     */
    private val retainedRequests = mutableMapOf<String, MutableMap<String, String>>()

    private val retainedRequestsMutex = Mutex()

    @VisibleForTesting
    var socketClients = setOf<mobi.giza.compose.network.sockets.NostrSocketClient>()

    private val _relayPoolStatus = MutableStateFlow(mapOf<String, Boolean>())
    val relayPoolStatus = _relayPoolStatus.asStateFlow()
    private fun updateRelayStatus(url: String, connected: Boolean) {
        _relayPoolStatus.getAndUpdate {
            it.toMutableMap().apply { this[url] = connected }
        }
    }

    private val onSocketConnectionOpenedCallback: mobi.giza.compose.network.sockets.SocketConnectionOpenedCallback = { url ->
        updateRelayStatus(url = url, connected = true)
    }

    private val onSocketConnectionClosedCallback: mobi.giza.compose.network.sockets.SocketConnectionClosedCallback = { url, _ ->
        updateRelayStatus(url = url, connected = false)
        val key = normalizedRelayComparisonKey(url)
        scope.launch {
            authMutex.withLock {
                latestChallengeByRelay.remove(key)
                attemptedAuthByRelay.remove(key)
                pendingAuthEventIds.entries.removeAll { it.value == key }
            }
        }
    }

    private val onSocketConnectionReopenedCallback: mobi.giza.compose.network.sockets.SocketConnectionReopenedCallback = { url ->
        scope.launch { replayRetainedRequests(url) }
    }

    fun changeRelays(relays: List<mobi.giza.compose.network.dto.RelayDTO>) {
        val boundedRelays = relays
            .distinctBy { normalizedRelayComparisonKey(it.url) }
            .take(maxSocketClients)
        if (boundedRelays.size < relays.size) {
            logger.w("Capping changeRelays from ${relays.size} to maxSocketClients=$maxSocketClients")
        }
        val existingRelayKeys = socketClients.map { normalizedRelayComparisonKey(it.socketUrl) }.toSet()
        val newRelayKeys = boundedRelays.map { normalizedRelayComparisonKey(it.url) }.toSet()

        val toAddSocketClients = boundedRelays
            .filter { normalizedRelayComparisonKey(it.url) !in existingRelayKeys }
            .mapAsNostrSocketClient()
        val toRemoveSocketClients = socketClients.filter {
            normalizedRelayComparisonKey(it.socketUrl) !in newRelayKeys
        }

        val newSocketClients = socketClients.toMutableSet().apply {
            removeAll(toRemoveSocketClients)
            addAll(toAddSocketClients)
        }

        socketClients = newSocketClients
        toRemoveSocketClients.forEach { client ->
            client.markRetired()
            lastAccessSeqByRelay.remove(normalizedRelayComparisonKey(client.socketUrl))
            updateRelayStatus(url = client.socketUrl, connected = false)
            detachAuthHandler(client.socketUrl)
            scope.launch { client.close() }
        }
        newSocketClients.forEach { client ->
            lastAccessSeqByRelay[normalizedRelayComparisonKey(client.socketUrl)] = ++accessSeq
        }
        forgetRetainedRequests(toRemoveSocketClients.map { it.socketUrl })
        this.relays.clear()
        this.relays.addAll(boundedRelays)
    }

    fun removeRelays(relays: Set<mobi.giza.compose.network.dto.RelayDTO>) {
        val relayKeys = relays.map { normalizedRelayComparisonKey(it.url) }.toSet()

        val toRemoveSocketClients = socketClients.filter {
            normalizedRelayComparisonKey(it.socketUrl) in relayKeys
        }

        val newSocketClients = socketClients.toMutableSet().apply {
            removeAll(toRemoveSocketClients)
        }

        socketClients = newSocketClients
        toRemoveSocketClients.forEach { client ->
            client.markRetired()
            lastAccessSeqByRelay.remove(normalizedRelayComparisonKey(client.socketUrl))
            updateRelayStatus(url = client.socketUrl, connected = false)
            detachAuthHandler(client.socketUrl)
            scope.launch { client.close() }
        }
        forgetRetainedRequests(toRemoveSocketClients.map { it.socketUrl })
        this.relays.removeAll { normalizedRelayComparisonKey(it.url) in relayKeys }
    }

    /**
     * Removes only those relays in [relays] that currently have no retained live or one-shot
     * subscriptions, so updating user relays never retires a socket serving active DM/room traffic.
     */
    suspend fun removeUnpinnedRelays(relays: Set<mobi.giza.compose.network.dto.RelayDTO>) {
        if (relays.isEmpty()) return
        relayMutex.withLock {
            val pinnedKeys = retainedRequestsMutex.withLock { retainedRequests.keys.toSet() }
            val removable = relays.filterTo(HashSet()) {
                normalizedRelayComparisonKey(it.url) !in pinnedKeys
            }
            if (removable.isNotEmpty()) {
                removeRelays(removable)
            }
        }
    }

    suspend fun addRelaysIfMissing(relays: Set<mobi.giza.compose.network.dto.RelayDTO>) {
        if (relays.isEmpty()) return
        relayMutex.withLock {
            addRelaysIfMissingLocked(relays)
        }
    }

    /** Must be called while holding [relayMutex]. */
    private suspend fun addRelaysIfMissingLocked(relays: Set<mobi.giza.compose.network.dto.RelayDTO>) {
        if (relays.isEmpty()) return
        val requestedByKey = linkedMapOf<String, mobi.giza.compose.network.dto.RelayDTO>()
        for (relay in relays) {
            val key = normalizedRelayComparisonKey(relay.url)
            if (key.isNotEmpty() && key !in requestedByKey) {
                requestedByKey[key] = relay
            }
        }
        if (requestedByKey.isEmpty()) return

        val existingKeys = socketClients.mapTo(HashSet(socketClients.size)) {
            normalizedRelayComparisonKey(it.socketUrl)
        }
        // Refresh LRU timestamps for already-present relays being touched by this operation.
        for (key in requestedByKey.keys) {
            if (key in existingKeys) {
                lastAccessSeqByRelay[key] = ++accessSeq
            }
        }

        val candidatesToAdd = requestedByKey.entries
            .filter { (key, _) -> key !in existingKeys }
            .map { it.value }
        if (candidatesToAdd.isEmpty()) return

        val workingClients = socketClients.toMutableSet()
        val evictedClients = mutableListOf<mobi.giza.compose.network.sockets.NostrSocketClient>()

        val overflow = (workingClients.size + candidatesToAdd.size) - maxSocketClients
        if (overflow > 0) {
            val pinnedRetainedKeys = retainedRequestsMutex.withLock { retainedRequests.keys.toSet() }
            val pinnedPublishKeys = activePublishCountsByRelay.filterValues { it > 0 }.keys
            val pinnedNegentropyKeys = activeNegentropySubsByRelay.filterValues { it.isNotEmpty() }.keys
            val evictable = workingClients
                .filter { client ->
                    val key = normalizedRelayComparisonKey(client.socketUrl)
                    key !in requestedByKey &&
                        key !in pinnedRetainedKeys &&
                        key !in pinnedPublishKeys &&
                        key !in pinnedNegentropyKeys
                }
                .sortedBy { client -> lastAccessSeqByRelay[normalizedRelayComparisonKey(client.socketUrl)] ?: 0L }

            val toEvict = evictable.take(overflow)
            if (toEvict.isNotEmpty()) {
                workingClients.removeAll(toEvict.toSet())
                evictedClients.addAll(toEvict)
                val evictedKeys = toEvict.mapTo(HashSet(toEvict.size)) {
                    normalizedRelayComparisonKey(it.socketUrl)
                }
                evictedKeys.forEach { lastAccessSeqByRelay.remove(it) }
                this.relays.removeAll { normalizedRelayComparisonKey(it.url) in evictedKeys }
            }
        }

        val availableSlots = (maxSocketClients - workingClients.size).coerceAtLeast(0)
        val admittedRelays = candidatesToAdd.take(availableSlots)
        if (admittedRelays.size < candidatesToAdd.size) {
            val droppedCount = candidatesToAdd.size - admittedRelays.size
            logger.w(
                "RelayPool at maxSocketClients=$maxSocketClients with all remaining slots pinned; " +
                    "refusing to add $droppedCount relay(s)"
            )
        }

        val toAddSocketClients = admittedRelays.mapAsNostrSocketClient()
        if (toAddSocketClients.isNotEmpty() || evictedClients.isNotEmpty()) {
            workingClients.addAll(toAddSocketClients)
            toAddSocketClients.forEach { client ->
                lastAccessSeqByRelay[normalizedRelayComparisonKey(client.socketUrl)] = ++accessSeq
            }
            logger.d("newSocketClients: ${workingClients.map { it.socketUrl }}")

            socketClients = workingClients
            this.relays.addAll(admittedRelays)

            evictedClients.forEach { client ->
                client.markRetired()
                updateRelayStatus(url = client.socketUrl, connected = false)
                detachAuthHandler(client.socketUrl)
                scope.launch { client.close() }
            }
            if (evictedClients.isNotEmpty()) {
                forgetRetainedRequests(evictedClients.map { it.socketUrl })
            }
        }
    }

    fun closePool() {
        val clientsToClose = socketClients
        socketClients = emptySet()
        clientsToClose.forEach { client ->
            client.markRetired()
            updateRelayStatus(url = client.socketUrl, connected = false)
            detachAuthHandler(client.socketUrl)
            scope.launch { client.close() }
        }
        forgetRetainedRequests(clientsToClose.map { it.socketUrl })
        relays.clear()
        lastAccessSeqByRelay.clear()
    }

    fun hasRelays() = relays.isNotEmpty()

    /**
     * Tears every socket down concurrently (Phase 1) and asynchronously reopens relays that still
     * carry retained subscriptions (Phase 2).
     *
     * For coming back from the background, where trusting an old connection is the mistake: a
     * socket that was open when the OS suspended the process may appear connected while dead.
     * Phase 1 clears those stale sessions concurrently so one unreachable relay never stalls
     * callers (such as [mobi.giza.compose.managers.LiveSubscriptionManager]) before they open or
     * resume subscriptions on healthy relays.
     */
    suspend fun reconnectAll() {
        val clients = socketClients.toList()
        if (clients.isEmpty()) return

        // Phase 1: Tear down all existing sessions concurrently so zombie sockets from OS
        // suspension close cleanly without waiting sequentially on dead or slow relays.
        coroutineScope {
            clients.forEach { client ->
                launch {
                    updateRelayStatus(url = client.socketUrl, connected = false)
                    runCatching { client.close() }
                }
            }
        }

        // Phase 2: Re-open only relays currently carrying retained subscriptions, concurrently on
        // the pool scope so a dead or blackholed relay never blocks callers or healthy relays.
        val retainedKeys = retainedRequestsMutex.withLock { retainedRequests.keys.toSet() }
        clients.forEach { client ->
            if (normalizedRelayComparisonKey(client.socketUrl) in retainedKeys) {
                scope.launch {
                    runCatching { client.ensureSocketConnectionOrThrow() }
                        .onFailure { logger.w(throwable = it) { "Could not re-open ${client.socketUrl}" } }
                }
            }
        }
    }

    suspend fun tryConnectingToRelay(url: String) {
        runCatching {
            socketClients.find { it.socketUrl == url }?.ensureSocketConnectionOrThrow()
        }
    }

    private fun socketClientFor(relayUrl: String): mobi.giza.compose.network.sockets.NostrSocketClient? {
        val wanted = normalizedRelayComparisonKey(relayUrl)

        return socketClients.find { normalizedRelayComparisonKey(it.socketUrl) == wanted }
    }

    /**
     * Remembers a subscription so it can be re-sent if this relay's socket comes back,
     * and tells the socket it is now worth reconnecting. Updates both the retained map
     * and `autoReconnect` atomically under [retainedRequestsMutex] so a concurrent
     * [releaseRequest] cannot disable reconnects for a newly retained subscription.
     */
    private suspend fun retainRequest(relayUrl: String, subId: String, message: String) {
        val key = normalizedRelayComparisonKey(relayUrl)

        retainedRequestsMutex.withLock {
            retainedRequests.getOrPut(key) { mutableMapOf() }[subId] = message
            socketClientFor(relayUrl)?.autoReconnect = true
        }
    }

    /**
     * Forgets a subscription that has been closed. Once a relay is carrying none of ours,
     * its socket stops reconnecting on its own: keeping a socket alive for a relay we have
     * nothing open on is battery spent on nothing.
     */
    private suspend fun releaseRequest(relayUrl: String, subId: String) {
        val key = normalizedRelayComparisonKey(relayUrl)

        retainedRequestsMutex.withLock {
            val forRelay = retainedRequests[key]
            forRelay?.remove(subId)
            if (forRelay.isNullOrEmpty()) {
                retainedRequests.remove(key)
                socketClientFor(relayUrl)?.autoReconnect = false
            }
        }
    }

    private fun forgetRetainedRequests(relayUrls: List<String>) {
        if (relayUrls.isEmpty()) return

        val keys = relayUrls.map { normalizedRelayComparisonKey(it) }
        scope.launch {
            retainedRequestsMutex.withLock {
                keys.forEach { retainedRequests.remove(it) }
            }
        }
    }

    /**
     * Hands a relay back the subscriptions it was serving before its socket dropped.
     *
     * Only ever called for a RE-connection. A relay answers a repeated REQ on the same
     * subscription id by replacing the filter, so this is a send rather than a
     * close-and-reopen, and the collector already attached to the socket's message flow
     * simply starts receiving again.
     */
    private suspend fun replayRetainedRequests(relayUrl: String) {
        val key = normalizedRelayComparisonKey(relayUrl)
        val messages = retainedRequestsMutex.withLock { retainedRequests[key]?.toMap() }

        if (messages.isNullOrEmpty()) return

        val nostrSocketClient = socketClientFor(relayUrl)
        if (nostrSocketClient == null) {
            logger.w("Cannot replay ${messages.size} subscription(s): $relayUrl has no socket")
            return
        }

        logger.i("Replaying ${messages.size} subscription(s) on $relayUrl: ${messages.keys}")
        messages.forEach { (subId, message) ->
            runCatching { nostrSocketClient.sendMESSAGE(message) }
                .onFailure { logger.w(throwable = it) { "Failed to replay $subId on $relayUrl" } }
        }
    }

    /**
     * Re-evaluates any NIP-42 AUTH challenges already received on open sockets — for instance,
     * when a socket connected during app startup before the user unlocked their signing identity.
     */
    fun authenticatePendingRelays() {
        scope.launch {
            val pending = authMutex.withLock { latestChallengeByRelay.toMap() }
            pending.forEach { (key, challenge) ->
                val client = socketClients.find { normalizedRelayComparisonKey(it.socketUrl) == key }
                    ?: return@forEach
                scope.launch { attemptNip42Auth(client, key, challenge) }
            }
        }
    }

    private fun attachAuthHandler(client: mobi.giza.compose.network.sockets.NostrSocketClient) {
        val key = normalizedRelayComparisonKey(client.socketUrl)
        val job = scope.launch {
            client.incomingMessages.collect { message ->
                when (message) {
                    is mobi.giza.compose.network.sockets.NostrIncomingMessage.AuthMessage -> {
                        authMutex.withLock { latestChallengeByRelay[key] = message.challenge }
                        scope.launch { attemptNip42Auth(client, key, message.challenge) }
                    }

                    is mobi.giza.compose.network.sockets.NostrIncomingMessage.OkMessage -> {
                        val matchedRelay = authMutex.withLock { pendingAuthEventIds.remove(message.eventId) }
                        if (matchedRelay == key) {
                            if (message.success) {
                                logger.i("NIP-42 authenticated on ${client.socketUrl}; replaying retained subscriptions")
                                scope.launch { replayRetainedRequests(client.socketUrl) }
                            } else {
                                authMutex.withLock { attemptedAuthByRelay.remove(key) }
                                logger.w("NIP-42 AUTH rejected by ${client.socketUrl}: ${message.message}")
                            }
                        }
                    }

                    is mobi.giza.compose.network.sockets.NostrIncomingMessage.ClosedMessage -> {
                        if (message.message?.contains("auth-required", ignoreCase = true) == true) {
                            val retryChallenge = authMutex.withLock {
                                if (attemptedAuthByRelay[key] == null) latestChallengeByRelay[key] else null
                            }
                            if (retryChallenge != null) {
                                scope.launch { attemptNip42Auth(client, key, retryChallenge) }
                            }
                        }
                    }

                    else -> Unit
                }
            }
        }
        scope.launch {
            authMutex.withLock {
                authCollectorJobs.put(key, job)?.cancel()
            }
        }
    }

    private fun detachAuthHandler(relayUrl: String) {
        val key = normalizedRelayComparisonKey(relayUrl)
        scope.launch {
            authMutex.withLock {
                authCollectorJobs.remove(key)?.cancel()
                latestChallengeByRelay.remove(key)
                attemptedAuthByRelay.remove(key)
                pendingAuthEventIds.entries.removeAll { it.value == key }
            }
        }
    }

    private suspend fun attemptNip42Auth(
        client: mobi.giza.compose.network.sockets.NostrSocketClient,
        key: String,
        challenge: String,
    ) {
        val signer = activeSignerProvider() ?: return
        val attemptKey = signer.pubKey to challenge
        val shouldAttempt = authMutex.withLock {
            if (attemptedAuthByRelay[key] == attemptKey) {
                false
            } else {
                attemptedAuthByRelay[key] = attemptKey
                true
            }
        }
        if (!shouldAttempt) return

        val template = EventTemplate<Event>(
            createdAt = Clock.System.now().epochSeconds,
            kind = NIP42_AUTH_KIND,
            tags = arrayOf(
                arrayOf("relay", client.socketUrl),
                arrayOf("challenge", challenge),
            ),
            content = "",
        )
        val signed = runCatching { signer.sign(template) }
            .onFailure { err ->
                authMutex.withLock { attemptedAuthByRelay.remove(key) }
                logger.w(throwable = err) { "Failed to sign NIP-42 AUTH for ${client.socketUrl}" }
            }
            .getOrNull() ?: return

        authMutex.withLock { pendingAuthEventIds[signed.id] = key }
        val payload = Json.parseToJsonElement(signed.toJson()).jsonObject
        runCatching { client.sendAUTH(payload) }
            .onSuccess { logger.i("Sent NIP-42 AUTH ${signed.id.take(8)}… to ${client.socketUrl}") }
            .onFailure { err ->
                authMutex.withLock {
                    pendingAuthEventIds.remove(signed.id)
                    attemptedAuthByRelay.remove(key)
                }
                logger.w(throwable = err) { "Failed to send NIP-42 AUTH to ${client.socketUrl}" }
            }
    }

    private fun List<mobi.giza.compose.network.dto.RelayDTO>.mapAsNostrSocketClient() =
        this.map {
            nostrSocketClientFactory.create(
                wssUrl = it.url,
                onSocketConnectionOpened = onSocketConnectionOpenedCallback,
                onSocketConnectionClosed = onSocketConnectionClosedCallback,
                onSocketConnectionReopened = onSocketConnectionReopenedCallback,
            ).also { client -> attachAuthHandler(client) }
        }

    @Throws(mobi.giza.compose.exceptions.NostrPublishException::class, kotlin.coroutines.cancellation.CancellationException::class)
    suspend fun publishEvent(
        nostrEvent: mobi.giza.compose.database.model.NostrEvent,
        relays: Set<mobi.giza.compose.network.dto.RelayDTO> = emptySet(),
        wrapSocketSend: (suspend (suspend () -> Unit) -> Unit)? = null,
    ): Flow<NostrPublishResult> {
        // Before any socket is opened for a host kind that stays on the device.
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(nostrEvent.kind, "the relay pool")
        return handlePublishEventToRelays(
            targetRelays = relays,
            nostrEvent = nostrEvent,
            wrapSocketSend = wrapSocketSend,
        )
    }

    suspend fun query(reqCommand: ReqCmd, relayUrl: String): Flow<mobi.giza.compose.network.sockets.NostrIncomingMessage> {
        val filterRequest = OptimizedJsonMapper.toJson(reqCommand)
        // Atomically admit, look up, and retain under relayMutex so concurrent LRU eviction
        // cannot drop this socket between admission and subscription retention (M3).
        val nostrSocketClient = relayMutex.withLock {
            addRelaysIfMissingLocked(
                setOf(
                    NormalizedRelayUrl(relayUrl).url.toRelayDTO()
                )
            )
            socketClientFor(relayUrl)?.also {
                // Retained BEFORE the send, so a socket that dies between here and the relay's
                // first answer still gets the REQ replayed when it comes back. Released by
                // closeQuery, which every pump calls from a NonCancellable finally.
                retainRequest(relayUrl = relayUrl, subId = reqCommand.subId, message = filterRequest)
            }
        }

        logger.d("socketClients: ${socketClients.map { it.socketUrl }}")

        if (nostrSocketClient == null) {
            throw mobi.giza.compose.exceptions.NetworkException("$relayUrl is not connected")
        }

        return coroutineScope {
            val eventFlow =  nostrSocketClient.queryAsFlow(reqCommand.subId)
            with(nostrSocketClient) {
                sendMESSAGE(filterRequest)
            }
            eventFlow
        }
    }

    /**
     * Opens a subscription that is meant to stay open, and returns a flow that never
     * completes on its own.
     *
     * The difference from [query] is the absence of `completeOnSubscriptionEnd`. For a
     * one-shot request EOSE is the end — it is what finishes the collector, frees the
     * subscription slot and triggers the CLOSE. For a live subscription EOSE is only the
     * boundary between the stored history and the live tail, and the relay owes us nothing
     * further to mark the end. The flow therefore ends when, and only when, the caller
     * stops collecting it.
     *
     * The returned flow is attached to the socket CLIENT's message flow, not to a session,
     * so it survives a drop: the socket reconnects, [replayRetainedRequests] re-sends this
     * REQ, and the same collector starts receiving again without anything being rebuilt.
     */
    @OptIn(FlowPreview::class)
    suspend fun openLiveSubscription(reqCommand: ReqCmd, relayUrl: String): Flow<mobi.giza.compose.network.sockets.NostrIncomingMessage> {
        val filterRequest = OptimizedJsonMapper.toJson(reqCommand)
        val nostrSocketClient = relayMutex.withLock {
            addRelaysIfMissingLocked(
                setOf(
                    NormalizedRelayUrl(relayUrl).url.toRelayDTO()
                )
            )
            socketClientFor(relayUrl)?.also {
                retainRequest(relayUrl = relayUrl, subId = reqCommand.subId, message = filterRequest)
            }
        } ?: throw mobi.giza.compose.exceptions.NetworkException("$relayUrl is not connected")

        // Attach the collector to the rendezvous SharedFlow BEFORE sending the REQ frame so fast
        // initial EVENT/EOSE/CLOSED responses are never dropped before collection starts.
        return channelFlow {
            val subscribed = CompletableDeferred<Unit>()
            val collectorJob = launch {
                nostrSocketClient.incomingMessages
                    .onSubscription { subscribed.complete(Unit) }
                    .filterBySubscriptionId(id = reqCommand.subId)
                    .collect { message ->
                        send(message)
                    }
            }
            try {
                subscribed.await()
                nostrSocketClient.sendMESSAGE(filterRequest)
                collectorJob.join()
            } catch (t: Throwable) {
                collectorJob.cancel()
                throw t
            }
        }
    }

    /**
     * Narrows or widens a live subscription in place.
     *
     * A relay answers a repeated REQ on an existing subscription id by replacing that
     * subscription's filter, so this never closes anything: the collector opened by
     * [openLiveSubscription] keeps running and simply starts matching the new filter.
     * Re-retained too, so a reconnect replays the new filter rather than the old one.
     */
    suspend fun updateLiveSubscription(reqCommand: ReqCmd, relayUrl: String) {
        val filterRequest = OptimizedJsonMapper.toJson(reqCommand)

        // Retained first, and unconditionally. Recording the new filter is what matters: if
        // the send below cannot happen the reconnect replays this, whereas a throw here would
        // leave the OLD filter retained and a reconnect would restore a subscription the
        // caller has already moved on from.
        retainRequest(relayUrl = relayUrl, subId = reqCommand.subId, message = filterRequest)

        val nostrSocketClient = socketClientFor(relayUrl)
        if (nostrSocketClient == null) {
            logger.w("No socket for $relayUrl; ${reqCommand.subId} will be sent when one opens")
            return
        }

        runCatching { nostrSocketClient.sendMESSAGE(filterRequest) }
            .onFailure { logger.w(throwable = it) { "Failed to update ${reqCommand.subId} on $relayUrl; retained for reconnect" } }
    }

    /** Ends a live subscription: forgets the retained REQ and tells the relay to stop. */
    suspend fun closeLiveSubscription(subId: String, relayUrl: String) =
        closeQuery(CloseCmd(subId = subId), relayUrl)

    suspend fun negentropySync(negOpenCmd: NegOpenCmd, relayUrl: String): Flow<mobi.giza.compose.network.sockets.NostrIncomingMessage> {
        val relayKey = normalizedRelayComparisonKey(relayUrl)
        val nostrSocketClient = relayMutex.withLock {
            addRelaysIfMissingLocked(setOf(NormalizedRelayUrl(relayUrl).url.toRelayDTO()))
            val client = socketClientFor(relayUrl)
            if (client != null && relayKey.isNotEmpty()) {
                activeNegentropySubsByRelay.getOrPut(relayKey) { mutableSetOf() }.add(negOpenCmd.subId)
            }
            client
        }

        logger.d("socketClients: ${socketClients.map { it.socketUrl }}")
        val negentropySyncRequest = OptimizedJsonMapper.toJson(negOpenCmd)

        if (nostrSocketClient == null) {
            throw mobi.giza.compose.exceptions.NetworkException("$relayUrl is not connected")
        }
        return try {
            coroutineScope {
                val eventFlow = nostrSocketClient.queryAsFlow(negOpenCmd.subId).onCompletion {
                    withContext(NonCancellable) {
                        releaseNegentropyPin(relayKey, negOpenCmd.subId)
                    }
                }
                with(nostrSocketClient) {
                    sendMESSAGE(negentropySyncRequest)
                }
                eventFlow
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                releaseNegentropyPin(relayKey, negOpenCmd.subId)
            }
            throw t
        }
    }

    private suspend fun releaseNegentropyPin(relayKey: String, subId: String) {
        if (relayKey.isEmpty()) return
        relayMutex.withLock {
            val subs = activeNegentropySubsByRelay[relayKey] ?: return@withLock
            subs.remove(subId)
            if (subs.isEmpty()) {
                activeNegentropySubsByRelay.remove(relayKey)
            }
        }
    }

    /**
     * Sends the next round of a negentropy exchange. The relay answers on the same
     * subscription, so the caller keeps collecting the flow it already opened with
     * [negentropySync] rather than opening a new one.
     */
    suspend fun sendNegentropyMessage(negMsgCmd: NegMsgCmd, relayUrl: String) {
        val nostrSocketClient = socketClientFor(relayUrl)
            ?: throw mobi.giza.compose.exceptions.NetworkException("$relayUrl is not connected")

        nostrSocketClient.sendMESSAGE(OptimizedJsonMapper.toJson(negMsgCmd))
    }

    suspend fun closeQuery(closeCmd: CloseCmd, relayUrl: String) {
        releaseRequest(relayUrl = relayUrl, subId = closeCmd.subId)

        // Never allocate or reopen a socket client just to send CLOSE to a relay that is no
        // longer in the pool or already closed (M3).
        val nostrSocketClient = socketClientFor(relayUrl) ?: return

        val closeSubscription = OptimizedJsonMapper.toJson(closeCmd)
        coroutineScope {
            with(nostrSocketClient) {
                sendMESSAGE(closeSubscription, ensureSessionBeforeSend = false)
            }
        }
    }

    suspend fun closeNegentropySync(negCloseCmd: NegCloseCmd, relayUrl: String) {
        releaseNegentropyPin(normalizedRelayComparisonKey(relayUrl), negCloseCmd.subId)
        val nostrSocketClient = socketClientFor(relayUrl) ?: return

        val closeNegentropySubscription = OptimizedJsonMapper.toJson(negCloseCmd)
        coroutineScope {
            with(nostrSocketClient) {
                sendMESSAGE(closeNegentropySubscription, ensureSessionBeforeSend = false)
            }
        }
    }

    private fun Flow<mobi.giza.compose.network.sockets.NostrIncomingMessage>.transformWhileEventsAreIncoming() =
        transformWhile {
            emit(it)
            it is mobi.giza.compose.network.sockets.NostrIncomingMessage.EventMessage || it is mobi.giza.compose.network.sockets.NostrIncomingMessage.EventsMessage
        }

    @OptIn(FlowPreview::class)
    private suspend fun mobi.giza.compose.network.sockets.NostrSocketClient.queryAsFlow(subscriptionId: String): Flow<mobi.giza.compose.network.sockets.NostrIncomingMessage> {
        return this.incomingMessages
            .filterBySubscriptionId(id = subscriptionId)
            // The socket's incomingMessages is a hot flow, so a filtered view of it
            // never completes on its own. Ending it at EOSE/CLOSED/NEG-ERR is what
            // lets a caller's collector finish, its subscription slot be released,
            // and the relay-side subscription actually be closed.
            .completeOnSubscriptionEnd(id = subscriptionId)
    }

    private data class PinnedPublishTargets(
        val pinnedClients: List<Pair<String, mobi.giza.compose.network.sockets.NostrSocketClient>>,
        val missingUrls: List<String>,
    )

    /**
     * Atomically resolves target relays, admits missing relays within [maxSocketClients], and
     * increments [activePublishCountsByRelay] under [relayMutex] BEFORE releasing the lock so
     * concurrent LRU eviction can never close a client between lookup and publish collection (M3).
     */
    private suspend fun acquireAndPinForPublish(
        targetRelays: Set<mobi.giza.compose.network.dto.RelayDTO>,
    ): PinnedPublishTargets = relayMutex.withLock {
        val requestedKeys = targetRelays.map { normalizedRelayComparisonKey(it.url) }.filter { it.isNotEmpty() }.toSet()
        val selectedClients: List<mobi.giza.compose.network.sockets.NostrSocketClient>
        val missingUrls: List<String>
        if (targetRelays.isEmpty()) {
            logger.w("Empty Relays")
            selectedClients = socketClients.toList()
            missingUrls = emptyList()
        } else {
            logger.d("Add Relays: $targetRelays")
            addRelaysIfMissingLocked(targetRelays)
            selectedClients = socketClients.filter {
                normalizedRelayComparisonKey(it.socketUrl) in requestedKeys
            }
            val presentKeys = selectedClients.mapTo(HashSet(selectedClients.size)) {
                normalizedRelayComparisonKey(it.socketUrl)
            }
            missingUrls = targetRelays
                .filter { normalizedRelayComparisonKey(it.url) !in presentKeys }
                .map { it.url }
            logger.d("filteredSocketClients: ${selectedClients.map { it.socketUrl }}")
        }

        val pinned = selectedClients.map { client ->
            val key = normalizedRelayComparisonKey(client.socketUrl)
            activePublishCountsByRelay[key] = (activePublishCountsByRelay[key] ?: 0) + 1
            lastAccessSeqByRelay[key] = ++accessSeq
            key to client
        }
        PinnedPublishTargets(pinnedClients = pinned, missingUrls = missingUrls)
    }

    private suspend fun releasePublishPins(relayKeys: List<String>) {
        if (relayKeys.isEmpty()) return
        withContext(NonCancellable) {
            relayMutex.withLock {
                for (relayKey in relayKeys) {
                    val remaining = (activePublishCountsByRelay[relayKey] ?: 1) - 1
                    if (remaining <= 0) {
                        activePublishCountsByRelay.remove(relayKey)
                    } else {
                        activePublishCountsByRelay[relayKey] = remaining
                    }
                }
            }
        }
    }

    /**
     * Structured cold [channelFlow] for relay publish attempts: target sockets are resolved and
     * pinned atomically at collection time under [relayMutex] (preventing eviction/reopen races, M3),
     * and every per-relay connect/send/OK coroutine is a child of the collector's [ProducerScope],
     * so caller timeouts (`withTimeout`, `.timeout()`), `.take(1)`, or identity switches immediately
     * cancel in-flight socket work instead of leaking detached coroutines on [scope] (M12).
     */
    @OptIn(FlowPreview::class)
    private fun handlePublishEventToRelays(
        targetRelays: Set<mobi.giza.compose.network.dto.RelayDTO>,
        nostrEvent: mobi.giza.compose.database.model.NostrEvent,
        wrapSocketSend: (suspend (suspend () -> Unit) -> Unit)? = null,
    ): Flow<NostrPublishResult> = channelFlow {
        val targets = acquireAndPinForPublish(targetRelays)
        val pinnedKeys = targets.pinnedClients.map { it.first }
        try {
            for (missingUrl in targets.missingUrls) {
                send(
                    NostrPublishResult(
                        error = mobi.giza.compose.exceptions.NetworkException("Relay pool capacity reached for $missingUrl"),
                        relayUrl = missingUrl,
                    )
                )
            }
            coroutineScope {
                for ((_, nostrSocketClient) in targets.pinnedClients) {
                    launch {
                        // Revalidate pool membership right before connecting so an explicit
                        // changeRelays/removeRelays/closePool never gets reopened as a zombie socket.
                        if (socketClients.none { it === nostrSocketClient }) {
                            send(
                                NostrPublishResult(
                                    error = mobi.giza.compose.exceptions.NetworkException("Relay ${nostrSocketClient.socketUrl} was removed from pool"),
                                    relayUrl = nostrSocketClient.socketUrl,
                                )
                            )
                            return@launch
                        }
                        with(nostrSocketClient) {
                            val sendEventResult = try {
                                ensureSocketConnectionOrThrow()
                                Result.success(sendEventAndAwaitOk(nostrEvent, wrapSocketSend))
                            } catch (e: CancellationException) {
                                // Propagate caller cancellation immediately, while surfacing an inner
                                // per-relay PUBLISH_TIMEOUT expiry as a per-relay error result.
                                if (!currentCoroutineContext().isActive) throw e
                                Result.failure(e)
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                            sendEventResult.getOrNull()?.let {
                                // A relay that answers ["OK", id, false, reason] has REJECTED the event.
                                // Surfacing it as an error keeps the caller from recording a receipt for
                                // an event that was never stored, and preserves the relay's reason.
                                val rejection = if (!it.success) {
                                    logger.w { "relay $socketUrl rejected ${nostrEvent.id}: ${it.message}" }
                                    mobi.giza.compose.exceptions.NostrPublishException(
                                        message = it.message ?: "rejected by $socketUrl"
                                    )
                                } else {
                                    null
                                }
                                send(
                                    NostrPublishResult(
                                        result = it,
                                        error = rejection,
                                        relayUrl = nostrSocketClient.socketUrl
                                    )
                                )
                            }
                            sendEventResult.exceptionOrNull()?.let {
                                logger.w(throwable = it) { "sendEVENT failed to $socketUrl" }
                                send(
                                    NostrPublishResult(
                                        error = it,
                                        relayUrl = nostrSocketClient.socketUrl
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } finally {
            releasePublishPins(pinnedKeys)
        }
    }

    @FlowPreview
    private suspend fun mobi.giza.compose.network.sockets.NostrSocketClient.sendEventAndAwaitOk(
        nostrEvent: mobi.giza.compose.database.model.NostrEvent,
        wrapSocketSend: (suspend (suspend () -> Unit) -> Unit)? = null,
    ): mobi.giza.compose.network.sockets.NostrIncomingMessage.OkMessage = coroutineScope {
        // Register the OK waiter on the hot SharedFlow BEFORE sending the EVENT frame so a
        // synchronous or low-latency relay OK is never missed.
        val subscribed = CompletableDeferred<Unit>()
        val okDeferred = async {
            incomingMessages
                .onSubscription { subscribed.complete(Unit) }
                .filterByEventId(id = nostrEvent.id)
                .filterIsInstance<mobi.giza.compose.network.sockets.NostrIncomingMessage.OkMessage>()
                .timeout(PUBLISH_TIMEOUT.milliseconds)
                .first()
        }
        try {
            subscribed.await()
            val doSend: suspend () -> Unit = { sendEVENT(nostrEvent.toNostrJsonObject()) }
            if (wrapSocketSend != null) wrapSocketSend(doSend) else doSend()
            okDeferred.await()
        } catch (t: Throwable) {
            okDeferred.cancel()
            throw t
        }
    }

    private fun NostrPublishResult.isSuccessful(): Boolean {
        return result is mobi.giza.compose.network.sockets.NostrIncomingMessage.OkMessage && result.success
    }
}
