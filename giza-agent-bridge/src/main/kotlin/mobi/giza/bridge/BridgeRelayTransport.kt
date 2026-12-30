package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.utils.TimeUtils
import mobi.giza.compose.extensions.parseEventQuietlyOrNull
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.ChannelOverflow
import io.ktor.websocket.ChannelOverflowException
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class BridgeSubscriptionFilter(
    val kinds: List<Int>,
    val pTags: List<HexKey> = emptyList(),
    val hTags: List<HexKey> = emptyList(),
    val since: Long? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("kinds", buildJsonArray { kinds.forEach { add(JsonPrimitive(it)) } })
        if (pTags.isNotEmpty()) put("#p", buildJsonArray { pTags.forEach { add(JsonPrimitive(it)) } })
        if (hTags.isNotEmpty()) put("#h", buildJsonArray { hTags.forEach { add(JsonPrimitive(it)) } })
        if (since != null) put("since", since)
    }

    fun matches(event: Event): Boolean {
        if (kinds.isNotEmpty() && event.kind !in kinds) return false
        if (since != null && event.createdAt < since) return false
        if (pTags.isNotEmpty()) {
            val expectedP = pTags.map { it.lowercase() }.toSet()
            val hasP = event.tags.any { it.size >= 2 && it[0] == "p" && it[1].lowercase() in expectedP }
            if (!hasP) return false
        }
        if (hTags.isNotEmpty()) {
            val expectedH = hTags.map { it.lowercase() }.toSet()
            val hasH = event.tags.any { it.size >= 2 && it[0] == "h" && it[1].lowercase() in expectedH }
            if (!hasH) return false
        }
        return true
    }
}

/**
 * Per-relay delivery outcome classification for one published Nostr event.
 */
enum class BridgeRelayPublishStatus {
    /** Relay confirmed acceptance (`OK true` or `duplicate:`). */
    ACCEPTED,

    /**
     * Event frame may have reached the relay before we lost confirmation
     * (`ok-timeout`, `disconnected`, `send-failed`, `superseded`). Safe to retry
     * idempotently because the exact signed event ID is preserved.
     */
    AMBIGUOUS,

    /**
     * Relay was unreachable or failed transiently before rejecting the event
     * (`connect-timeout`, unrecovered `auth-required`, transport exception).
     */
    RETRYABLE_FAILURE,

    /** Relay explicitly rejected the event (`["OK", id, false, reason]`). Do not retry on this relay. */
    REJECTED,
}

data class BridgeRelayPublishResult(
    val relayUrl: String,
    val status: BridgeRelayPublishStatus,
    val reason: String = "",
)

/**
 * Detailed result of publishing one Nostr event across a set of relays.
 *
 * Preserves per-relay [relayResults] so mixed outcomes (for example, rejection on one
 * relay and timeout/disconnect on another, or acceptance on one relay and unreachable on
 * another) update the durable outbox strictly per relay, while distinguishing confirmed
 * acceptance ([acceptedCount]), ambiguous post-write outcomes ([timedOutCount],
 * [ambiguousCount] — including `ok-timeout`, `disconnected`, `send-failed`, and
 * `superseded`), and explicit per-relay rejection/failure reasons ([failureReasons]).
 */
data class BridgePublishOutcome(
    val acceptedCount: Int,
    val timedOutCount: Int = 0,
    val failureReasons: List<String> = emptyList(),
    val relayResults: List<BridgeRelayPublishResult> = emptyList(),
) {
    val acceptedRelays: List<String>
        get() = relayResults
            .filter { it.status == BridgeRelayPublishStatus.ACCEPTED }
            .map { it.relayUrl }

    val retryableRelays: List<String>
        get() = relayResults
            .filter {
                it.status == BridgeRelayPublishStatus.AMBIGUOUS ||
                    it.status == BridgeRelayPublishStatus.RETRYABLE_FAILURE
            }
            .map { it.relayUrl }

    val rejectedRelays: List<String>
        get() = relayResults
            .filter { it.status == BridgeRelayPublishStatus.REJECTED }
            .map { it.relayUrl }

    val ambiguousCount: Int
        get() = if (relayResults.isNotEmpty()) {
            relayResults.count { it.status == BridgeRelayPublishStatus.AMBIGUOUS }
        } else {
            timedOutCount
        }

    /** True when at least one relay had an ambiguous post-write outcome (`ok-timeout`, `disconnected`, etc.). */
    val hasAmbiguousDelivery: Boolean
        get() = timedOutCount > 0 || ambiguousCount > 0
}

/**
 * Minimal Nostr relay transport seam for `giza-agent-bridge`, allowing deterministic
 * in-memory relay tests alongside the production Ktor CIO WebSocket client.
 */
interface BridgeNostrTransport {
    fun connectedRelayCount(): Int
    suspend fun ensureRelays(relays: Collection<String>)
    suspend fun publish(
        event: Event,
        relays: Collection<String>,
        signer: NostrSigner? = null,
    ): Int
    suspend fun publishWithOutcome(
        event: Event,
        relays: Collection<String>,
        signer: NostrSigner? = null,
    ): BridgePublishOutcome = BridgePublishOutcome(acceptedCount = publish(event, relays, signer))
    suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        signer: NostrSigner? = null,
        onReconnect: (suspend () -> Unit)? = null,
        onEvent: suspend (Event) -> Unit,
    )
    suspend fun removeSubscription(subscriptionId: String) {}
    suspend fun awaitSubscriptionCatchUp(subscriptionId: String, timeoutMs: Long = 5_000L): Boolean = true
    suspend fun close()
}

/**
 * Ordered, bounded per-subscription event dispatcher with explicit gap detection and
 * drain-then-reconnect catch-up.
 *
 * Keeps the WebSocket receive loop responsive to NIP-42 `AUTH` and NIP-01 `OK` frames while
 * guaranteeing ordered protocol events (MLS commits, DKG/FROST messages) are NEVER silently
 * skipped: once [capacity] is exhausted, the dispatcher latches [overflowed], refuses any
 * post-gap events (preventing out-of-order application), and triggers [onOverflow] so the
 * relay session closes, waits for [awaitDrainedAndReset], and reconnects to replay the stream.
 */
internal class BridgeSubscriptionDispatcher(
    private val scope: CoroutineScope,
    capacity: Int,
    private val onEvent: suspend (Event) -> Unit,
    private val onOverflow: () -> Unit,
) {
    private val logger = Logger.withTag("BridgeSubscriptionDispatcher")
    private val channel = Channel<Event>(capacity = capacity)
    private val stateLock = Any()
    private var pendingCount: Int = 0
    private var overflowed: Boolean = false
    private var closed: Boolean = false
    private var overflowEpoch: Long = 0L
    private var overflowActionPending: Boolean = false
    private var activeRecoveryEpoch: Long = -1L
    private var activeRecoveryCompletion: CompletableDeferred<Unit>? = null
    private var drainedSignal: CompletableDeferred<Unit> = CompletableDeferred<Unit>().apply { complete(Unit) }

    internal var beforeEnqueueCommitForTest: (() -> Unit)? = null
    internal var beforePeerWaiterRecheckForTest: ((Long) -> Unit)? = null
    internal var onRecoveryOwnerAcquiredForTest: ((Long) -> Unit)? = null
    internal var onPeerWaiterRegisteredForTest: ((Long) -> Unit)? = null

    private val workerJob: Job = scope.launch {
        for (event in channel) {
            try {
                onEvent(event)
            } catch (err: Exception) {
                logger.e("Error handling dispatched event ${event.id.take(8)}…", err)
            } finally {
                val signalToComplete = synchronized(stateLock) {
                    pendingCount -= 1
                    if (closed || (pendingCount == 0 && !overflowActionPending)) drainedSignal else null
                }
                signalToComplete?.complete(Unit)
            }
        }
    }

    private fun runOverflowCallbackOutsideLock(triggeredEpoch: Long) {
        try {
            onOverflow()
        } finally {
            val signalToComplete = synchronized(stateLock) {
                if (overflowEpoch == triggeredEpoch) {
                    overflowActionPending = false
                    if (closed || pendingCount == 0) drainedSignal else null
                } else {
                    null
                }
            }
            signalToComplete?.complete(Unit)
        }
    }

    /**
     * Attempts to enqueue [event] in FIFO order. Linearizes overflow/epoch/session validation,
     * `channel.trySend`, and `pendingCount` acquisition under [stateLock] (invoking [onOverflow]
     * strictly outside the lock) so a producer that entered before an overflow/drain/reset cycle
     * can never enqueue a stale pre-reset event after the latch clears.
     */
    fun tryEnqueue(
        event: Event,
        isSessionActive: () -> Boolean = { true },
    ): Boolean {
        val entryEpoch = synchronized(stateLock) {
            if (closed || overflowed || !isSessionActive()) return false
            overflowEpoch
        }
        beforeEnqueueCommitForTest?.invoke()
        var triggeredEpoch: Long? = null
        val enqueued = synchronized(stateLock) {
            if (closed || overflowed || overflowEpoch != entryEpoch || !isSessionActive()) {
                false
            } else {
                val sent = channel.trySend(event)
                if (sent.isSuccess) {
                    pendingCount += 1
                    if (drainedSignal.isCompleted) {
                        drainedSignal = CompletableDeferred()
                    }
                    true
                } else {
                    if (!overflowed) {
                        overflowed = true
                        overflowEpoch += 1
                        overflowActionPending = true
                        triggeredEpoch = overflowEpoch
                    }
                    false
                }
            }
        }
        triggeredEpoch?.let { runOverflowCallbackOutsideLock(it) }
        return enqueued
    }

    fun isOverflowed(): Boolean = synchronized(stateLock) { overflowed }

    fun isClosed(): Boolean = synchronized(stateLock) { closed }

    fun currentOverflowEpochOrNull(): Long? = synchronized(stateLock) {
        if (!closed && overflowed) overflowEpoch else null
    }

    /**
     * Latches this subscription into gap-recovery overflow mode (for example when Ktor's
     * bounded WebSocket incoming channel overflows on any relay sharing this subscription),
     * refusing all further post-gap events from peer relays and invoking [onOverflow] once
     * (outside [stateLock]) to close every peer relay session for coordinated drain-then-reconnect.
     */
    fun triggerOverflow() {
        val triggeredEpoch: Long? = synchronized(stateLock) {
            if (!closed && !overflowed) {
                overflowed = true
                overflowEpoch += 1
                overflowActionPending = true
                overflowEpoch
            } else {
                null
            }
        }
        triggeredEpoch?.let { runOverflowCallbackOutsideLock(it) }
    }

    /**
     * Coordinates single-owner drain-and-reset fenced to [expectedEpoch] (captured when recovery
     * begins). Only one recovery owner per overflow generation clears `overflowed = false`—and
     * only once `pendingCount == 0 && !overflowActionPending && overflowEpoch == token`—while
     * peer relay loops await that owner's completion. A stale drainer from an older epoch can
     * never clear a newer overflow generation's latch, and closing the dispatcher terminates all
     * waiters immediately without resetting overflow state or admitting further events.
     */
    suspend fun awaitDrainedAndReset(expectedEpoch: Long? = null) {
        val token = expectedEpoch ?: synchronized(stateLock) {
            if (closed) return
            if (overflowed) overflowEpoch else null
        }
        if (token == null) {
            // Non-overflow drain wait: wait until currently queued events finish (or dispatcher
            // closes) without ever clearing an overflow latch.
            while (true) {
                val signal = synchronized(stateLock) {
                    if (closed || pendingCount == 0) {
                        null
                    } else {
                        if (drainedSignal.isCompleted) {
                            drainedSignal = CompletableDeferred()
                        }
                        drainedSignal
                    }
                }
                if (signal == null) return
                signal.await()
            }
        }
        while (true) {
            val (isOwner, completion) = synchronized(stateLock) {
                if (closed || !overflowed || overflowEpoch != token) {
                    return
                }
                if (activeRecoveryEpoch == token && activeRecoveryCompletion != null) {
                    false to activeRecoveryCompletion!!
                } else {
                    val created = CompletableDeferred<Unit>()
                    activeRecoveryEpoch = token
                    activeRecoveryCompletion = created
                    true to created
                }
            }
            if (!isOwner) {
                onPeerWaiterRegisteredForTest?.invoke(token)
                completion.await()
                beforePeerWaiterRecheckForTest?.invoke(token)
                continue
            }
            try {
                onRecoveryOwnerAcquiredForTest?.invoke(token)
                while (true) {
                    val signal = synchronized(stateLock) {
                        if (closed || !overflowed || overflowEpoch != token) {
                            null
                        } else if (pendingCount == 0 && !overflowActionPending) {
                            overflowed = false
                            null
                        } else {
                            if (drainedSignal.isCompleted) {
                                drainedSignal = CompletableDeferred()
                            }
                            drainedSignal
                        }
                    }
                    if (signal == null) return
                    signal.await()
                }
            } finally {
                val toComplete = synchronized(stateLock) {
                    if (activeRecoveryEpoch == token && activeRecoveryCompletion === completion) {
                        activeRecoveryEpoch = -1L
                        activeRecoveryCompletion = null
                        completion
                    } else {
                        null
                    }
                }
                toComplete?.complete(Unit)
            }
        }
    }

    fun close() {
        val (drainToComplete, recoveryToComplete) = synchronized(stateLock) {
            if (closed) {
                null to null
            } else {
                closed = true
                overflowActionPending = false
                val drain = drainedSignal
                val recovery = activeRecoveryCompletion
                activeRecoveryEpoch = -1L
                activeRecoveryCompletion = null
                drain to recovery
            }
        }
        channel.close()
        workerJob.cancel()
        drainToComplete?.complete(Unit)
        recoveryToComplete?.complete(Unit)
    }
}

class KtorBridgeNostrTransport(
    private val scope: CoroutineScope,
    private val subscriptionQueueCapacity: Int = SUBSCRIPTION_QUEUE_CAPACITY,
    private val maxFrameBytes: Long = BridgeRelayUrlPolicy.MAX_FRAME_BYTES,
    private val maxPublishConcurrency: Int = BridgeRelayUrlPolicy.MAX_PUBLISH_CONCURRENCY,
    private val incomingChannelCapacity: Int = BridgeRelayUrlPolicy.WS_INCOMING_CHANNEL_CAPACITY,
    private val outgoingChannelCapacity: Int = BridgeRelayUrlPolicy.WS_OUTGOING_CHANNEL_CAPACITY,
) : BridgeNostrTransport {
    private val logger = Logger.withTag("KtorBridgeNostrTransport")
    private val json = Json { ignoreUnknownKeys = true }
    private val effectiveMaxPublishConcurrency = maxPublishConcurrency.coerceAtLeast(1)
    private val transportPublishSemaphore = Semaphore(effectiveMaxPublishConcurrency * 4)
    private val effectiveIncomingCapacity = incomingChannelCapacity.coerceAtLeast(1)
    private val effectiveOutgoingCapacity = outgoingChannelCapacity.coerceAtLeast(1)
    private val client = HttpClient(CIO) {
        install(WebSockets) {
            pingIntervalMillis = 30_000L
            maxFrameSize = maxFrameBytes
            channels {
                incoming = bounded(
                    capacity = effectiveIncomingCapacity,
                    onOverflow = ChannelOverflow.CLOSE,
                )
                outgoing = bounded(
                    capacity = effectiveOutgoingCapacity,
                    onOverflow = ChannelOverflow.SUSPEND,
                )
            }
        }
    }

    private data class RelayKey(
        val url: String,
        val authPubkey: String,
    )

    internal data class PublishAck(
        val accepted: Boolean,
        val message: String,
        val status: BridgeRelayPublishStatus = if (accepted) {
            BridgeRelayPublishStatus.ACCEPTED
        } else {
            BridgeRelayPublishStatus.REJECTED
        },
    )

    private data class SubscriptionSpec(
        val relays: Set<String>,
        val filters: List<BridgeSubscriptionFilter>,
        val authPubkey: String,
        val onReconnect: (suspend () -> Unit)?,
        val onEvent: suspend (Event) -> Unit,
    )

    private data class RelayLoopHandle(
        val generation: Long,
        val job: Job,
    )

    private class SubscriptionCatchUpState(
        initialExpectedRelays: Set<String>,
    ) {
        private val lock = Any()
        private val expectedRelays = initialExpectedRelays.toMutableSet()
        private val receivedRelays = mutableSetOf<String>()
        val signal = CompletableDeferred<Unit>().also {
            if (initialExpectedRelays.isEmpty()) it.complete(Unit)
        }

        fun recordEose(relayUrl: String) {
            val complete = synchronized(lock) {
                if (relayUrl !in expectedRelays) return
                receivedRelays += relayUrl
                receivedRelays.containsAll(expectedRelays)
            }
            if (complete) signal.complete(Unit)
        }

        fun markRelayPending(relayUrl: String) {
            synchronized(lock) {
                expectedRelays += relayUrl
                receivedRelays -= relayUrl
            }
        }
    }

    private val relayLifecycleMutex = Mutex()
    private val relayGenerationCounter = AtomicLong(0L)
    private val sessions = ConcurrentHashMap<RelayKey, DefaultClientWebSocketSession>()
    private val signersByKey = ConcurrentHashMap<RelayKey, NostrSigner>()
    private val readySignals = ConcurrentHashMap<RelayKey, CompletableDeferred<Boolean>>()
    private val authCompletedSignals = ConcurrentHashMap<RelayKey, CompletableDeferred<Boolean>>()
    private val latestChallenges = ConcurrentHashMap<RelayKey, String>()
    private val relayLoops = ConcurrentHashMap<RelayKey, RelayLoopHandle>()
    private val subscriptions = ConcurrentHashMap<String, SubscriptionSpec>()
    private val subscriptionDispatchers = ConcurrentHashMap<String, BridgeSubscriptionDispatcher>()
    private val subscriptionEoseStates = ConcurrentHashMap<String, SubscriptionCatchUpState>()
    private val sendLocks = ConcurrentHashMap<RelayKey, Mutex>()
    private val pendingAuthEvents = ConcurrentHashMap<String, RelayKey>()
    private val pendingPublishAcks = ConcurrentHashMap<Pair<RelayKey, String>, CompletableDeferred<PublishAck>>()
    internal var beforeHandleFrameForTest: (suspend () -> Unit)? = null

    override fun connectedRelayCount(): Int = sessions.keys.map { it.url }.distinct().size

    override suspend fun ensureRelays(relays: Collection<String>) {
        ensureRelaysFor(relays, signer = null)
    }

    private suspend fun ensureRelaysFor(relays: Collection<String>, signer: NostrSigner?) {
        val authPub = signer?.pubKey?.lowercase().orEmpty()
        val allowed = BridgeRelayUrlPolicy.sanitizeRelayUrls(
            rawRelays = relays,
            maxCount = BridgeRelayUrlPolicy.MAX_SUBSCRIPTION_RELAYS,
        )
        relayLifecycleMutex.withLock {
            for (url in allowed) {
                val key = RelayKey(url, authPub)
                if (signer != null) {
                    signersByKey[key] = signer
                }
                readySignals.computeIfAbsent(key) { CompletableDeferred() }
                val existing = relayLoops[key]
                if (existing == null || !existing.job.isActive) {
                    val generation = relayGenerationCounter.incrementAndGet()
                    // Use LAZY start so relayLoops[key] is visibly registered before maintainRelay
                    // executes its first generation check on any dispatcher thread.
                    val job = scope.launch(start = CoroutineStart.LAZY) { maintainRelay(key, generation) }
                    relayLoops[key] = RelayLoopHandle(generation, job)
                    job.start()
                }
            }
        }
    }

    private suspend fun awaitSessionForKey(
        key: RelayKey,
        signer: NostrSigner?,
        timeoutMs: Long = CONNECT_TIMEOUT_MS,
    ): DefaultClientWebSocketSession? {
        if (signer != null) {
            signersByKey[key] = signer
        }
        sessions[key]?.let { return it }
        ensureRelaysFor(listOf(key.url), signer = signer)
        val signal = readySignals.computeIfAbsent(key) { CompletableDeferred() }
        withTimeoutOrNull(timeoutMs) { signal.await() }
        return sessions[key]
    }

    private fun isChannelOverflowError(err: Throwable): Boolean =
        generateSequence<Throwable>(err) { it.cause }.any { it is ChannelOverflowException }

    private fun triggerSubscriptionOverflowFor(key: RelayKey, reason: String) {
        for ((subId, spec) in subscriptions) {
            if (key.url !in spec.relays || key.authPubkey != spec.authPubkey) continue
            val dispatcher = ensureDispatcher(subId)
            logger.w(
                "Latching subscription $subId into gap recovery ($reason on ${key.url}); " +
                    "closing peer relays and draining before reconnect",
            )
            dispatcher.triggerOverflow()
        }
    }

    private suspend fun drainOverflowedSubscriptionsFor(key: RelayKey): Boolean {
        var hadOverflow = false
        while (true) {
            currentCoroutineContext().ensureActive()
            var sawOverflowInPass = false
            for ((subId, spec) in subscriptions) {
                if (key.url !in spec.relays || key.authPubkey != spec.authPubkey) continue
                val dispatcher = subscriptionDispatchers[subId] ?: continue
                val overflowToken = dispatcher.currentOverflowEpochOrNull() ?: continue
                hadOverflow = true
                sawOverflowInPass = true
                logger.w(
                    "Waiting for saturated subscription $subId (epoch=$overflowToken) to drain " +
                        "before catch-up reconnect on ${key.url}",
                )
                dispatcher.awaitDrainedAndReset(expectedEpoch = overflowToken)
            }
            if (!sawOverflowInPass) break
        }
        return hadOverflow
    }

    private suspend fun maintainRelay(key: RelayKey, generation: Long) {
        var backoffMs = 1_000L
        while (currentCoroutineContext().isActive && relayLoops[key]?.generation == generation) {
            var session: DefaultClientWebSocketSession? = null
            var authSignal: CompletableDeferred<Boolean>? = null
            var skippedResubscribeBecauseDisplaced = false
            try {
                val opened = client.webSocketSession(key.url)
                if (relayLoops[key]?.generation != generation) {
                    runCatching { opened.close() }
                    return
                }
                session = opened
                val signal = CompletableDeferred<Boolean>()
                authSignal = signal
                authCompletedSignals[key] = signal
                latestChallenges.remove(key)
                sessions[key] = opened
                backoffMs = 1_000L
                val authLabel = if (key.authPubkey.isNotEmpty()) " (auth=${key.authPubkey.take(8)}…)" else ""
                logger.i("Connected to relay ${key.url}$authLabel")
                // Drain matching overflowed subscriptions after registering `sessions[key]` and
                // before issuing REQ so a relay waking from backoff cannot issue REQ into an
                // active overflow latch (and any newer overflow during drain displaces `opened`).
                val drainedOnConnect = drainOverflowedSubscriptionsFor(key)
                if (relayLoops[key]?.generation == generation && sessions[key] === opened) {
                    readySignals.computeIfAbsent(key) { CompletableDeferred() }.complete(true)
                    resubscribeRelay(key, opened)
                    for (frame in opened.incoming) {
                        if (relayLoops[key]?.generation != generation) break
                        if (sessions[key] !== opened) break
                        if (frame is Frame.Text) {
                            if (!isInboundFrameWithinLimit(frame.data.size.toLong())) {
                                logger.w("Dropping oversized WebSocket frame (${frame.data.size} bytes > $maxFrameBytes) from ${key.url}")
                                continue
                            }
                            beforeHandleFrameForTest?.invoke()
                            if (sessions[key] !== opened) break
                            handleRelayMessage(key, opened, frame.readText())
                        }
                    }
                } else if (drainedOnConnect) {
                    skippedResubscribeBecauseDisplaced = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isChannelOverflowError(e)) {
                    logger.w("Relay ${key.url} WebSocket incoming channel overflowed: ${e.message}")
                    triggerSubscriptionOverflowFor(key, "websocket-incoming-overflow")
                } else {
                    logger.w("Relay ${key.url} disconnected: ${e.message}")
                }
            } finally {
                session?.let { opened ->
                    sessions.remove(key, opened)
                    runCatching { opened.close() }
                }
                authSignal?.let { signal ->
                    authCompletedSignals.remove(key, signal)
                    signal.complete(false)
                }
                // Only mutate shared per-key state if this generation is still the active owner
                // so a cancelled old loop's teardown can never clobber a replacement session.
                if (relayLoops[key]?.generation == generation) {
                    readySignals[key] = CompletableDeferred()
                    latestChallenges.remove(key)
                    pendingAuthEvents.entries.removeIf { it.value == key }
                    val disconnectedAck = PublishAck(
                        accepted = false,
                        message = "disconnected",
                        status = BridgeRelayPublishStatus.AMBIGUOUS,
                    )
                    pendingPublishAcks.entries.removeIf { entry ->
                        if (entry.key.first == key) {
                            entry.value.complete(disconnectedAck)
                            true
                        } else {
                            false
                        }
                    }
                }
            }
            if (!currentCoroutineContext().isActive || relayLoops[key]?.generation != generation) break
            val recoveredFromOverflow = drainOverflowedSubscriptionsFor(key) || skippedResubscribeBecauseDisplaced
            if (recoveredFromOverflow) {
                backoffMs = 1_000L
            } else {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun resubscribeRelay(key: RelayKey, session: DefaultClientWebSocketSession) {
        val reconnectCallbacks = LinkedHashSet<suspend () -> Unit>()
        subscriptions.forEach { (subId, spec) ->
            if (sessions[key] !== session) return
            if (key.url in spec.relays && key.authPubkey == spec.authPubkey) {
                markSubscriptionRelayPending(subId, key.url)
                sendReq(key, session, subId, spec.filters)
                spec.onReconnect?.let { reconnectCallbacks += it }
            }
        }
        if (sessions[key] !== session) return
        reconnectCallbacks.forEach { callback ->
            scope.launch {
                runCatching { callback() }
                    .onFailure { logger.w("Reconnect hook failed on ${key.url}: ${it.message}") }
            }
        }
    }

    private suspend fun sendAuthForChallenge(
        key: RelayKey,
        session: DefaultClientWebSocketSession,
        challenge: String,
    ) {
        val signer = signersByKey[key] ?: return
        runCatching {
            val authEvent = signer.sign(
                EventTemplate<Event>(
                    createdAt = TimeUtils.now(),
                    kind = NIP42_AUTH_KIND,
                    tags = arrayOf(
                        arrayOf("relay", key.url),
                        arrayOf("challenge", challenge),
                    ),
                    content = "",
                ),
            )
            pendingAuthEvents[authEvent.id] = key
            val wire = buildJsonArray {
                add(JsonPrimitive("AUTH"))
                add(json.parseToJsonElement(authEvent.toJson()))
            }.toString()
            sendLocks.computeIfAbsent(key) { Mutex() }.withLock {
                session.send(Frame.Text(wire))
            }
            logger.i("Sent NIP-42 AUTH ${authEvent.id.take(8)}… to ${key.url} as ${key.authPubkey.take(8)}…")
        }.onFailure { err ->
            logger.w("NIP-42 AUTH failed for ${key.url}: ${err.message}")
        }
    }

    private fun closeRelaySessionsFor(relays: Collection<String>, authPubkey: String) {
        for (url in relays) {
            val key = RelayKey(url, authPubkey)
            // Remove synchronously so peer relay read loops stop dispatching immediately even
            // before the asynchronous WebSocket close frame finishes tearing down the socket.
            val session = sessions.remove(key) ?: continue
            scope.launch {
                runCatching {
                    session.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "subscription-backpressure"))
                }
            }
        }
    }

    private fun closeRelaySessionsForSubscription(subId: String) {
        val spec = subscriptions[subId] ?: return
        closeRelaySessionsFor(spec.relays, spec.authPubkey)
    }

    private fun ensureDispatcher(subId: String): BridgeSubscriptionDispatcher =
        subscriptionDispatchers.computeIfAbsent(subId) {
            lateinit var created: BridgeSubscriptionDispatcher
            created = BridgeSubscriptionDispatcher(
                scope = scope,
                capacity = subscriptionQueueCapacity,
                onEvent = { event ->
                    if (subscriptionDispatchers[subId] !== created) return@BridgeSubscriptionDispatcher
                    val spec = subscriptions[subId] ?: return@BridgeSubscriptionDispatcher
                    spec.onEvent(event)
                },
                onOverflow = {
                    if (subscriptionDispatchers[subId] !== created) return@BridgeSubscriptionDispatcher
                    logger.w("Subscription $subId saturated (capacity=$subscriptionQueueCapacity); closing relay session for lossless catch-up replay")
                    closeRelaySessionsForSubscription(subId)
                },
            )
            created
        }

    internal fun isInboundFrameWithinLimit(byteCount: Long): Boolean = byteCount in 0..maxFrameBytes

    internal fun maxFrameSizeBytes(): Long = maxFrameBytes

    internal fun incomingChannelCapacity(): Int = effectiveIncomingCapacity

    internal fun outgoingChannelCapacity(): Int = effectiveOutgoingCapacity

    internal fun isSubscriptionOverflowedForTest(subId: String): Boolean =
        subscriptionDispatchers[subId]?.isOverflowed() == true

    private suspend fun handleRelayMessage(key: RelayKey, session: DefaultClientWebSocketSession, raw: String) {
        // Fast check before UTF-8 re-encoding (UTF-8 is at most 3 bytes per UTF-16 code unit).
        if (raw.length.toLong() * 3L > maxFrameBytes &&
            !isInboundFrameWithinLimit(raw.toByteArray(Charsets.UTF_8).size.toLong())
        ) {
            logger.w("Dropping oversized relay payload (> $maxFrameBytes bytes) from ${key.url}")
            return
        }
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
        if (array.size < 2) return
        val verb = array[0].jsonPrimitive.contentOrNull ?: return
        when (verb) {
            "AUTH" -> {
                val challenge = array.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: return
                latestChallenges[key] = challenge
                val existingSignal = authCompletedSignals[key]
                if (existingSignal == null || (existingSignal.isCompleted && runCatching { !existingSignal.getCompleted() }.getOrDefault(false))) {
                    authCompletedSignals[key] = CompletableDeferred()
                }
                sendAuthForChallenge(key, session, challenge)
            }

            "OK" -> {
                val fullId = array.getOrNull(1)?.jsonPrimitive?.contentOrNull.orEmpty()
                val eventId = fullId.take(8).ifBlank { "?" }
                val accepted = array.getOrNull(2)?.jsonPrimitive?.booleanOrNull ?: false
                val msg = array.getOrNull(3)?.jsonPrimitive?.contentOrNull.orEmpty()
                val authKey = pendingAuthEvents.remove(fullId)
                if (authKey != null) {
                    val authSignal = authCompletedSignals.computeIfAbsent(authKey) { CompletableDeferred() }
                    authSignal.complete(accepted)
                    if (accepted) {
                        logger.i("Relay ${key.url} authenticated ${key.authPubkey.take(8)}…; resubscribing")
                        resubscribeRelay(key, session)
                    } else {
                        logger.w("Relay ${key.url} rejected NIP-42 AUTH $eventId…: $msg")
                    }
                    return
                }
                val ackStatus = classifyOkResponse(accepted = accepted, message = msg)
                pendingPublishAcks.remove(key to fullId)?.complete(PublishAck(accepted, msg, ackStatus))
                if (accepted) {
                    logger.i("Relay ${key.url} accepted event $eventId… ${if (msg.isNotBlank()) "($msg)" else ""}".trim())
                } else {
                    logger.w("Relay ${key.url} returned OK false ($ackStatus) for event $eventId…: $msg")
                }
            }

            "CLOSED" -> {
                val subId = array.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: "?"
                val msg = array.getOrNull(2)?.jsonPrimitive?.contentOrNull.orEmpty()
                logger.w("Relay ${key.url} CLOSED sub $subId: $msg")
            }

            "NOTICE" -> {
                val msg = array.getOrNull(1)?.jsonPrimitive?.contentOrNull.orEmpty()
                logger.w("Relay ${key.url} NOTICE: $msg")
            }

            "EOSE" -> {
                val subId = array.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: return
                recordSubscriptionEose(key, subId)
            }

            "EVENT" -> {
                if (array.size < 3) return
                val subId = array[1].jsonPrimitive.contentOrNull ?: return
                val eventJson = array[2].toString()
                val event = parseEventQuietlyOrNull(eventJson) ?: return
                dispatchBoundEvent(key, subId, event, session = session)
            }
        }
    }

    internal fun acceptIncomingEventForTest(
        relayUrl: String,
        authPubkey: String,
        subId: String,
        event: Event,
    ): Boolean = dispatchBoundEvent(
        RelayKey(relayUrl.trim().trimEnd('/'), authPubkey.lowercase()),
        subId,
        event,
        session = null,
    )

    private fun dispatchBoundEvent(
        key: RelayKey,
        subId: String,
        event: Event,
        session: DefaultClientWebSocketSession? = null,
    ): Boolean {
        val spec = subscriptions[subId] ?: return false
        if (key.url !in spec.relays || key.authPubkey != spec.authPubkey) {
            logger.w(
                "Dropping unbound EVENT ${event.id.take(8)}… for sub $subId from ${key.url} " +
                    "(auth=${key.authPubkey.take(8)}…)"
            )
            return false
        }
        if (spec.filters.none { it.matches(event) }) {
            logger.w(
                "Dropping filter-mismatched EVENT ${event.id.take(8)}… (kind=${event.kind}) " +
                    "for sub $subId from ${key.url}"
            )
            return false
        }
        val dispatcher = ensureDispatcher(subId)
        return dispatcher.tryEnqueue(event) { session == null || sessions[key] === session }
    }

    private suspend fun sendEventAndAwaitOk(
        key: RelayKey,
        session: DefaultClientWebSocketSession,
        eventId: String,
        wire: String,
    ): PublishAck {
        val ackDeferred = CompletableDeferred<PublishAck>()
        val ackKey = key to eventId
        pendingPublishAcks[ackKey]?.complete(
            PublishAck(false, "superseded", BridgeRelayPublishStatus.AMBIGUOUS),
        )
        pendingPublishAcks[ackKey] = ackDeferred
        val sent = runCatching {
            sendLocks.computeIfAbsent(key) { Mutex() }.withLock {
                session.send(Frame.Text(wire))
            }
        }.isSuccess
        if (!sent) {
            pendingPublishAcks.remove(ackKey, ackDeferred)
            return PublishAck(false, "send-failed", BridgeRelayPublishStatus.AMBIGUOUS)
        }
        val ack = withTimeoutOrNull(PUBLISH_OK_TIMEOUT_MS) { ackDeferred.await() }
        if (ack == null) {
            pendingPublishAcks.remove(ackKey, ackDeferred)
            return PublishAck(false, "ok-timeout", BridgeRelayPublishStatus.AMBIGUOUS)
        }
        return ack
    }

    private fun isAcceptedAck(ack: PublishAck): Boolean =
        ack.status == BridgeRelayPublishStatus.ACCEPTED ||
            ack.accepted ||
            ack.message.startsWith("duplicate:", ignoreCase = true)

    internal fun aggregatePublishOutcome(
        eventId: String,
        results: List<Pair<String, PublishAck>>,
    ): BridgePublishOutcome {
        var acceptedCount = 0
        var timedOutCount = 0
        val failureReasons = mutableListOf<String>()
        val relayResults = ArrayList<BridgeRelayPublishResult>(results.size)
        for ((url, ack) in results) {
            if (isAcceptedAck(ack)) {
                acceptedCount += 1
                relayResults += BridgeRelayPublishResult(
                    relayUrl = url,
                    status = BridgeRelayPublishStatus.ACCEPTED,
                    reason = ack.message,
                )
            } else {
                val status = if (ack.status == BridgeRelayPublishStatus.ACCEPTED) {
                    BridgeRelayPublishStatus.REJECTED
                } else {
                    ack.status
                }
                if (ack.message == "ok-timeout") {
                    timedOutCount += 1
                }
                val reason = ack.message.ifBlank { "rejected" }
                relayResults += BridgeRelayPublishResult(
                    relayUrl = url,
                    status = status,
                    reason = reason,
                )
                failureReasons += "$url: $reason"
                logger.w("Publish of ${eventId.take(8)}… to $url failed ($status): $reason")
            }
        }
        return BridgePublishOutcome(
            acceptedCount = acceptedCount,
            timedOutCount = timedOutCount,
            failureReasons = failureReasons,
            relayResults = relayResults,
        )
    }

    override suspend fun publishWithOutcome(
        event: Event,
        relays: Collection<String>,
        signer: NostrSigner?,
    ): BridgePublishOutcome {
        val validUrls = BridgeRelayUrlPolicy.sanitizeRelayUrls(
            rawRelays = relays,
            maxCount = BridgeRelayUrlPolicy.MAX_RELAYS_PER_PUBLISH,
        )
        if (validUrls.isEmpty()) {
            return BridgePublishOutcome(acceptedCount = 0, failureReasons = listOf("no-relays"))
        }
        val wire = buildJsonArray {
            add(JsonPrimitive("EVENT"))
            add(json.parseToJsonElement(event.toJson()))
        }.toString()
        val authPub = signer?.pubKey?.lowercase().orEmpty()
        // Bound both per-publish fan-out (so one profile's slow relays cannot starve another
        // profile's FROST/DKG traffic) and transport-wide concurrency across all profiles.
        val publishWaveSemaphore = Semaphore(effectiveMaxPublishConcurrency)
        val results = coroutineScope {
            validUrls.map { url ->
                async {
                    publishWaveSemaphore.withPermit {
                        transportPublishSemaphore.withPermit {
                            val ack = try {
                                val key = RelayKey(url, authPub)
                                val session = awaitSessionForKey(key, signer)
                                if (session == null) {
                                    PublishAck(false, "connect-timeout", BridgeRelayPublishStatus.RETRYABLE_FAILURE)
                                } else {
                                    var res = sendEventAndAwaitOk(key, session, event.id, wire)
                                    if (!isAcceptedAck(res) && signer != null && res.message.contains("auth-required", ignoreCase = true)) {
                                        val authSignal = authCompletedSignals.computeIfAbsent(key) { CompletableDeferred() }
                                        if (!authSignal.isCompleted) {
                                            latestChallenges[key]?.let { challenge ->
                                                sendAuthForChallenge(key, session, challenge)
                                            }
                                        }
                                        val authed = withTimeoutOrNull(AUTH_WAIT_TIMEOUT_MS) { authSignal.await() } == true
                                        if (authed) {
                                            val liveSession = sessions[key] ?: session
                                            res = sendEventAndAwaitOk(key, liveSession, event.id, wire)
                                        } else {
                                            res = PublishAck(
                                                accepted = false,
                                                message = res.message.ifBlank { "auth-required" },
                                                status = BridgeRelayPublishStatus.RETRYABLE_FAILURE,
                                            )
                                        }
                                    }
                                    res
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (err: Exception) {
                                PublishAck(
                                    accepted = false,
                                    message = err.message ?: "publish-error",
                                    status = BridgeRelayPublishStatus.RETRYABLE_FAILURE,
                                )
                            }
                            url to ack
                        }
                    }
                }
            }.awaitAll()
        }
        return aggregatePublishOutcome(event.id, results)
    }

    override suspend fun publish(
        event: Event,
        relays: Collection<String>,
        signer: NostrSigner?,
    ): Int = publishWithOutcome(event, relays, signer).acceptedCount

    override suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        signer: NostrSigner?,
        onReconnect: (suspend () -> Unit)?,
        onEvent: suspend (Event) -> Unit,
    ) {
        val normalized = BridgeRelayUrlPolicy.sanitizeRelayUrls(
            rawRelays = relays,
            maxCount = BridgeRelayUrlPolicy.MAX_SUBSCRIPTION_RELAYS,
        ).toSet()
        val authPub = signer?.pubKey?.lowercase().orEmpty()
        subscriptions[subscriptionId] = SubscriptionSpec(normalized, filters, authPub, onReconnect, onEvent)
        subscriptionEoseStates[subscriptionId] = SubscriptionCatchUpState(normalized)
        val dispatcher = ensureDispatcher(subscriptionId)
        ensureRelaysFor(normalized, signer = signer)
        // If this subscription is currently latched in overflow recovery, never issue direct REQs
        // onto already-connected relays (their replay would be dropped by the latched dispatcher).
        // Instead displace every session in the updated relay set so all loops join the existing
        // drain and issue REQ only after recovery resets.
        if (dispatcher.currentOverflowEpochOrNull() != null) {
            closeRelaySessionsFor(normalized, authPub)
            return
        }
        for (url in normalized) {
            val key = RelayKey(url, authPub)
            val session = sessions[key] ?: continue
            if (dispatcher.currentOverflowEpochOrNull() != null) {
                closeRelaySessionsFor(normalized, authPub)
                return
            }
            runCatching { sendReq(key, session, subscriptionId, filters) }
        }
        if (dispatcher.currentOverflowEpochOrNull() != null) {
            closeRelaySessionsFor(normalized, authPub)
        }
    }

    override suspend fun removeSubscription(subscriptionId: String) {
        val removed = subscriptions.remove(subscriptionId)
        subscriptionEoseStates.remove(subscriptionId)?.signal?.cancel()
        subscriptionDispatchers.remove(subscriptionId)?.close()
        if (removed == null) return
        val closeWire = buildJsonArray {
            add(JsonPrimitive("CLOSE"))
            add(JsonPrimitive(subscriptionId))
        }.toString()
        for (url in removed.relays) {
            val key = RelayKey(url, removed.authPubkey)
            val session = sessions[key]
            if (session != null) {
                runCatching {
                    sendLocks.computeIfAbsent(key) { Mutex() }.withLock {
                        if (!subscriptions.containsKey(subscriptionId)) {
                            session.send(Frame.Text(closeWire))
                        }
                    }
                }
            }
            relayLifecycleMutex.withLock {
                val stillUsed = subscriptions.values.any { spec ->
                    key.url in spec.relays && key.authPubkey == spec.authPubkey
                }
                if (!stillUsed) {
                    val removedHandle = relayLoops.remove(key)
                    sessions.remove(key)?.let { runCatching { it.close() } }
                    removedHandle?.job?.cancel()
                    if (removedHandle != null) {
                        withTimeoutOrNull(2_000L) { removedHandle.job.join() }
                    }
                    if (!relayLoops.containsKey(key)) {
                        signersByKey.remove(key)
                        readySignals.remove(key)
                        authCompletedSignals.remove(key)?.complete(false)
                        latestChallenges.remove(key)
                        sendLocks.remove(key)
                        pendingAuthEvents.entries.removeIf { it.value == key }
                        val disconnectedAck = PublishAck(
                            accepted = false,
                            message = "disconnected",
                            status = BridgeRelayPublishStatus.AMBIGUOUS,
                        )
                        pendingPublishAcks.entries.removeIf { entry ->
                            if (entry.key.first == key) {
                                entry.value.complete(disconnectedAck)
                                true
                            } else {
                                false
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun sendReq(
        key: RelayKey,
        session: DefaultClientWebSocketSession,
        subId: String,
        filters: List<BridgeSubscriptionFilter>,
    ) {
        if (filters.isEmpty()) return
        val req = buildJsonArray {
            add(JsonPrimitive("REQ"))
            add(JsonPrimitive(subId))
            filters.forEach { add(it.toJson()) }
        }.toString()
        sendLocks.computeIfAbsent(key) { Mutex() }.withLock {
            session.send(Frame.Text(req))
        }
    }

    override suspend fun awaitSubscriptionCatchUp(subscriptionId: String, timeoutMs: Long): Boolean {
        val state = subscriptionEoseStates[subscriptionId] ?: return true
        return withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            state.signal.await()
            subscriptionDispatchers[subscriptionId]?.awaitDrainedAndReset()
            true
        } ?: false
    }

    private fun markSubscriptionRelayPending(subscriptionId: String, relayUrl: String) {
        subscriptionEoseStates.compute(subscriptionId) { _, existing ->
            if (existing == null || existing.signal.isCompleted || existing.signal.isCancelled) {
                SubscriptionCatchUpState(setOf(relayUrl))
            } else {
                existing.markRelayPending(relayUrl)
                existing
            }
        }
    }

    private fun recordSubscriptionEose(key: RelayKey, subscriptionId: String) {
        val spec = subscriptions[subscriptionId] ?: return
        if (key.url in spec.relays && key.authPubkey == spec.authPubkey) {
            subscriptionEoseStates[subscriptionId]?.recordEose(key.url)
        }
    }

    internal fun registerSubscriptionForTest(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        authPubkey: String,
        onEvent: suspend (Event) -> Unit,
    ) {
        val normalized = relays.map { it.trim().trimEnd('/') }.toSet()
        subscriptions[subscriptionId] = SubscriptionSpec(normalized, filters, authPubkey.lowercase(), null, onEvent)
        subscriptionEoseStates[subscriptionId] = SubscriptionCatchUpState(normalized)
        ensureDispatcher(subscriptionId)
    }

    internal fun acceptIncomingEoseForTest(
        relayUrl: String,
        authPubkey: String,
        subId: String,
    ) {
        recordSubscriptionEose(RelayKey(relayUrl.trim().trimEnd('/'), authPubkey.lowercase()), subId)
    }

    override suspend fun close() {
        relayLoops.values.forEach { it.job.cancel() }
        relayLoops.clear()
        subscriptionEoseStates.values.forEach { it.signal.cancel() }
        subscriptionEoseStates.clear()
        subscriptionDispatchers.values.forEach { it.close() }
        subscriptionDispatchers.clear()
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        client.close()
    }

    companion object {
        private const val NIP42_AUTH_KIND = 22242
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val PUBLISH_OK_TIMEOUT_MS = 25_000L
        private const val AUTH_WAIT_TIMEOUT_MS = 5_000L
        private const val SUBSCRIPTION_QUEUE_CAPACITY = 2048
        private val TERMINAL_OK_FALSE_PREFIXES = listOf(
            "blocked:",
            "invalid:",
            "pow:",
            "replaced:",
            "restricted:",
        )

        /**
         * Classifies a NIP-01 `OK` response conservatively so transient or unknown relay
         * refusals (e.g., `rate-limited:`, `error:`, `auth-required:`, blank/custom strings)
         * retain the exact signed event in the durable outbox for same-ID retry rather than
         * deleting protocol ciphertext. Only explicit known-terminal NIP-01 prefixes are
         * treated as permanent [BridgeRelayPublishStatus.REJECTED].
         */
        internal fun classifyOkResponse(accepted: Boolean, message: String): BridgeRelayPublishStatus {
            val trimmed = message.trim()
            if (accepted || trimmed.startsWith("duplicate:", ignoreCase = true)) {
                return BridgeRelayPublishStatus.ACCEPTED
            }
            if (TERMINAL_OK_FALSE_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }) {
                return BridgeRelayPublishStatus.REJECTED
            }
            return BridgeRelayPublishStatus.RETRYABLE_FAILURE
        }
    }
}
