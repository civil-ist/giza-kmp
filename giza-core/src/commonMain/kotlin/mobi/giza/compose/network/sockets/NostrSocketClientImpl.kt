package mobi.giza.compose.network.sockets

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import mobi.giza.compose.nostr.RelayUrlSecurity
import okio.Buffer
import okio.GzipSink
import okio.Inflater
import okio.InflaterSource
import okio.buffer
import okio.use
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class, ExperimentalAtomicApi::class)
internal class NostrSocketClientImpl(
    wssUrl: String,
    private val httpClient: HttpClient,
    private val incomingCompressionEnabled: Boolean = false,
    private val onSocketConnectionOpened: SocketConnectionOpenedCallback? = null,
    private val onSocketConnectionClosed: SocketConnectionClosedCallback? = null,
    private val onSocketConnectionReopened: SocketConnectionReopenedCallback? = null,
    private val inboundByteBudget: RelayInboundByteBudget = RelayInboundByteBudget.shared,
    inboundDispatchContext: CoroutineContext = Dispatchers.IO,
    private val inboundBudgetAcquireTimeout: Duration? = DEFAULT_INBOUND_BUDGET_ACQUIRE_TIMEOUT,
    private val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
) : NostrSocketClient {

    val logger = Logger.withTag("NostrSocketClientImpl")

    companion object {
        /** Wait before the first reconnect attempt; doubles per failure up to [MAX_RECONNECT_DELAY]. */
        private val INITIAL_RECONNECT_DELAY = 1.seconds

        private val MAX_RECONNECT_DELAY = 60.seconds

        /** Fraction of the delay added at random. See [reconnectDelay]. */
        private const val RECONNECT_JITTER = 0.25

        /** Maximum accepted single WebSocket frame size from or to a relay (512 KiB). */
        internal const val MAX_FRAME_BYTES: Long = 512L * 1024

        /** Maximum accepted decompressed payload size for negotiated zlib binary frames (1 MiB). */
        internal const val MAX_DECOMPRESSED_BYTES: Long = 1024L * 1024

        /**
         * Maximum time a socket reader waits for [RelayInboundByteBudget] capacity before dropping
         * the frame, preventing a stalled collector on another relay from indefinitely wedging
         * this socket's WebSocket read loop (and ping/pong/close handling).
         */
        internal val DEFAULT_INBOUND_BUDGET_ACQUIRE_TIMEOUT: Duration = 5.seconds

        /** Maximum time [openSession] waits for a WebSocket handshake before failing closed. */
        internal val DEFAULT_CONNECT_TIMEOUT: Duration = 10.seconds

        /** Above this character length, log a compact summary rather than allocating chunked log strings. */
        private const val MAX_LOGGED_FRAME_CHARS: Int = 64_000

        /**
         * Maximum time [close] waits for an in-flight [sendMESSAGE] holding [sendMutex] (or a
         * graceful WebSocket close handshake) before force-cancelling the captured session's
         * outgoing channel to unblock teardown and [RelayPool.reconnectAll].
         */
        private const val CLOSE_SEND_BARRIER_TIMEOUT_MS: Long = 250L
    }

    /** Outcome of a connect attempt, so the caller can tell a first connect from a repair. */
    private enum class ConnectOutcome { ALREADY_CONNECTED, OPENED, REOPENED, ABORTED_CLOSED }

    private data class QueuedInboundMessage(
        val message: NostrIncomingMessage,
        val lease: RelayInboundByteBudget.Lease,
    )

    private data class CloseSnapshot(
        val session: WebSocketSession?,
        val receiverJob: Job?,
        val reconnectJob: Job?,
        val dispatcherJob: Job?,
        val drained: List<QueuedInboundMessage>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inboundDispatchScope = CoroutineScope(SupervisorJob() + inboundDispatchContext)

    /**
     * Strict lock hierarchy: [lifecycleMutex] -> [wsMutex] -> [sendMutex] / [queueMutex].
     * [lifecycleMutex] serializes full [close] teardown (including joining old receiver/dispatcher
     * jobs) against [ensureSocketConnectionOrThrow] and automatic reconnects.
     * [sendMutex] serializes the final retirement check + frame write against [close] teardown.
     */
    private val lifecycleMutex = Mutex()
    private val wsMutex = Mutex()
    private val sendMutex = Mutex()
    @Volatile
    private var activeConnectJob: Job? = null
    @Volatile
    private var activeSendJob: Job? = null
    private val pendingCloseCount = AtomicInt(0)
    @Volatile
    private var wsSession: WebSocketSession? = null
    private var wsReceiverJob: Job? = null
    @Volatile
    private var reconnectJob: Job? = null

    /** Consecutive failed reconnect attempts; reset the moment a session is established. */
    private var reconnectAttempts = 0

    /**
     * True once a session has been established, so the next one is a RE-connection and
     * the pool owes it a subscription replay.
     */
    private var hasConnected = false

    /**
     * Set by [close], cleared by the next caller-driven connect. A socket the client
     * deliberately closed must stay closed — otherwise `closePool` would be answered by
     * every socket in it politely reconnecting.
     */
    @Volatile
    private var closedByClient = false

    /**
     * Set permanently when this client is evicted or removed from a [RelayPool]. Unlike
     * [closedByClient], this flag is never cleared by [ensureSocketConnectionOrThrow], preventing
     * a racing in-flight publish from reopening a removed socket (M3).
     */
    @Volatile
    private var retiredByPool = false

    @Volatile
    override var autoReconnect: Boolean = false

    override fun markRetired() {
        retiredByPool = true
        closedByClient = true
        autoReconnect = false
        // Synchronously abort any in-flight send, close outgoing, and cancel any live session /
        // reconnect so a removed relay cannot enqueue or emit a frame even before async close() runs.
        val cause = CancellationException("Relay $socketUrl was removed from pool")
        reconnectJob?.cancel()
        activeConnectJob?.cancel(cause)
        activeSendJob?.cancel(cause)
        wsSession?.let { session ->
            runCatching { session.outgoing.close(cause) }
            session.cancel(cause)
        }
    }

    override val socketUrl = wssUrl.cleanWebSocketUrl()

    /** Unique key for this socket's slice of [inboundByteBudget]. */
    internal val budgetRelayKey: String = "$socketUrl#${Uuid.generateV4()}"

    /** Test hook invoked right after acquiring a budget lease and before queuing it. */
    internal var afterBudgetAcquireForTest: (suspend () -> Unit)? = null

    /** Test hook invoked inside an abnormally exiting inbound dispatcher's `finally` cleanup. */
    internal var beforeDispatcherFinallyCleanupForTest: (suspend (Long) -> Unit)? = null

    /** Test hook invoked after creating and registering a LAZY dispatcher and before calling `start()`. */
    internal var beforeDispatcherStartForTest: (suspend (Long) -> Unit)? = null

    /** Optional test opener replacing `httpClient.webSocketSession(urlString)` for deterministic lifecycle tests. */
    internal var sessionOpenerForTest: (suspend (String) -> WebSocketSession)? = null

    /** Optional test override for automatic reconnect delay. */
    internal var reconnectDelayOverrideForTest: Duration? = null

    /** Optional test hook invoked in automatic reconnect after checking `!closedByClient` and before connecting. */
    internal var beforeReconnectAttemptForTest: (suspend () -> Unit)? = null

    /** Optional test hook invoked inside [close] right before joining the cancelled receiver job. */
    internal var beforeReceiverJoinForTest: (suspend () -> Unit)? = null

    /** Optional test hook invoked inside [connectInternal] under [wsMutex] before clearing [closedByClient] and publishing [activeConnectJob]. */
    internal var beforeConnectLockedWorkForTest: (suspend () -> Unit)? = null

    /** Optional test hook invoked inside [close] right after reading/cancelling [activeConnectJob], passing whether it was null. */
    internal var afterCancelConnectInCloseForTest: ((observedNullConnectJob: Boolean) -> Unit)? = null

    /** Monotonic session epoch bumped on every open/drop/close to fence stale receivers from enqueuing pre-close frames. */
    @Volatile
    private var connectionEpoch: Long = 0L

    private val queueMutex = Mutex()
    private val pendingInbound = ArrayDeque<QueuedInboundMessage>()
    private var dispatcherRunning: Boolean = false
    private var inboundDispatcherGeneration: Long = 0L
    private var inboundDispatcherJob: Job? = null

    /**
     * Real rendezvous [MutableSharedFlow] exposed via [asSharedFlow] so downstream
     * `SharedFlow.onSubscription` (such as `RelayPool.sendEventAndAwaitOk`) receives native
     * `SubscribedFlowCollector` dispatch unchanged. All per-relay count/byte buffering lives in
     * [pendingInbound] under [inboundByteBudget].
     */
    private val _incomingMessages = MutableSharedFlow<NostrIncomingMessage>(
        replay = 0,
        extraBufferCapacity = 0,
    )
    override val incomingMessages: SharedFlow<NostrIncomingMessage> = _incomingMessages.asSharedFlow()

    internal fun currentConnectionEpochForTest(): Long = connectionEpoch

    internal fun isSessionActiveForTest(): Boolean = isSessionActive()

    internal fun isClosedByClientForTest(): Boolean = closedByClient

    /**
     * Joins the current inbound dispatcher. It releases each message's lease only after
     * `emit` has handed the message to collectors, so a collector seeing a message does not
     * mean its bytes are back in [inboundByteBudget]; the dispatcher finishing does.
     */
    internal suspend fun joinInboundDispatcherForTest() {
        queueMutex.withLock { inboundDispatcherJob }?.join()
    }

    internal suspend fun attemptReconnectForTest(): Boolean =
        connectInternal(isReconnect = true) != ConnectOutcome.ABORTED_CLOSED

    internal fun reopenForTest() {
        connectionEpoch += 1L
        closedByClient = false
    }

    private suspend fun drainInboundQueue(generation: Long) {
        var exitedCleanly = false
        try {
            while (true) {
                val next: QueuedInboundMessage = queueMutex.withLock {
                    if (closedByClient || generation != inboundDispatcherGeneration || pendingInbound.isEmpty()) {
                        if (generation == inboundDispatcherGeneration) {
                            dispatcherRunning = false
                        }
                        exitedCleanly = true
                        return
                    }
                    pendingInbound.removeFirst()
                }
                try {
                    if (!closedByClient && generation == inboundDispatcherGeneration && _incomingMessages.subscriptionCount.value > 0) {
                        _incomingMessages.emit(next.message)
                    }
                } finally {
                    next.lease.release()
                }
            }
        } finally {
            if (!exitedCleanly) {
                withContext(NonCancellable) {
                    beforeDispatcherFinallyCleanupForTest?.invoke(generation)
                    clearPendingInboundQueueForGeneration(generation)
                }
            }
        }
    }

    private suspend fun clearPendingInboundQueueForGeneration(generation: Long) {
        withContext(NonCancellable) {
            val drained = queueMutex.withLock {
                if (generation != inboundDispatcherGeneration) return@withLock emptyList()
                dispatcherRunning = false
                buildList(pendingInbound.size) {
                    while (pendingInbound.isNotEmpty()) add(pendingInbound.removeFirst())
                }
            }
            for (item in drained) {
                item.lease.release()
            }
        }
    }

    override suspend fun ensureSocketConnectionOrThrow() {
        if (retiredByPool) {
            throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
        }
        if (isSessionActive()) return
        connectInternal(isReconnect = false)
    }

    private suspend fun connectInternal(isReconnect: Boolean): ConnectOutcome {
        val outcome = lifecycleMutex.withLock {
            wsMutex.withLock {
                beforeConnectLockedWorkForTest?.invoke()
                if (retiredByPool) {
                    if (isReconnect) {
                        return@withLock ConnectOutcome.ABORTED_CLOSED
                    }
                    throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
                }
                if (isReconnect) {
                    if (!autoReconnect || closedByClient) {
                        return@withLock ConnectOutcome.ABORTED_CLOSED
                    }
                } else {
                    // Asking for the socket is asking for it to stay up: clear the flag close()
                    // set so a drop after this point reconnects again.
                    closedByClient = false
                }

                if (isSessionActive()) {
                    if (isReconnect) {
                        reconnectJob = null
                    }
                    ConnectOutcome.ALREADY_CONNECTED
                } else {
                    coroutineScope {
                        // Isolate childConnectJob under coroutineScope and complete() rather than
                        // cancel() it in finally: FlowCoroutine.childCancelled (used by debounce)
                        // cancels the outer flow on any non-ChildCancelledException, including
                        // JobCancellationException from a child SupervisorJob.cancel().
                        val childConnectJob = SupervisorJob(coroutineContext[Job])
                        activeConnectJob = childConnectJob
                        try {
                            // Dekker fence: close() increments pendingCloseCount (and markRetired()
                            // sets retiredByPool/closedByClient) BEFORE reading activeConnectJob; we
                            // publish activeConnectJob BEFORE rechecking pendingCloseCount,
                            // retiredByPool, and closedByClient. Because pendingCloseCount is never
                            // cleared by connectInternal() and stays > 0 until close() exits
                            // lifecycleMutex, a concurrent close() can never miss activeConnectJob
                            // and wedge behind a stalled openSession().
                            if (pendingCloseCount.load() > 0 || retiredByPool || closedByClient) {
                                if (isReconnect) {
                                    return@coroutineScope ConnectOutcome.ABORTED_CLOSED
                                }
                                throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl closed while connecting")
                            }
                            withContext(childConnectJob) {
                                val openedSession = openSession(isReconnect = isReconnect)
                                    ?: return@withContext ConnectOutcome.ABORTED_CLOSED
                                wsSession = openedSession
                                // Assigned BEFORE the post-connect handshake below, because sendMESSAGE
                                // writes to `wsSession` rather than to the session it was handed — the
                                // compression REQ used to go to the previous (usually null) session and
                                // was silently dropped.
                                if (incomingCompressionEnabled) {
                                    val id = Uuid.generateV4().toHexDashString()
                                    sendMESSAGE(
                                        text = """["REQ","$id",{"cache":["set_primal_protocol",{"compression":"zlib"}]}]""",
                                        ensureSessionBeforeSend = false,
                                    )
                                }

                                if (isReconnect) {
                                    reconnectJob = null
                                } else {
                                    reconnectJob?.cancel()
                                    reconnectJob = null
                                }

                                val reopened = hasConnected
                                hasConnected = true
                                reconnectAttempts = 0
                                if (reopened) ConnectOutcome.REOPENED else ConnectOutcome.OPENED
                            }
                        } catch (e: CancellationException) {
                            if (!coroutineContext.isActive) {
                                throw e
                            }
                            // activeConnectJob was cancelled by close() or markRetired() while holding
                            // lifecycleMutex; release the lock cleanly without cancelling caller's scope.
                            wsSession?.let { session ->
                                wsSession = null
                                wsReceiverJob?.cancel()
                                wsReceiverJob = null
                                withContext(NonCancellable) {
                                    closeSessionBounded(session, "Closed while connecting.")
                                }
                            }
                            if (isReconnect) {
                                ConnectOutcome.ABORTED_CLOSED
                            } else {
                                throw mobi.giza.compose.exceptions.NetworkException(
                                    message = "Relay $socketUrl closed while connecting",
                                    cause = e,
                                )
                            }
                        } finally {
                            if (activeConnectJob === childConnectJob) {
                                activeConnectJob = null
                            }
                            childConnectJob.complete()
                        }
                    }
                }
            }
        }

        if (outcome == ConnectOutcome.ALREADY_CONNECTED || outcome == ConnectOutcome.ABORTED_CLOSED) {
            return outcome
        }
        if (retiredByPool) {
            if (!isReconnect) {
                throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
            }
            return ConnectOutcome.ABORTED_CLOSED
        }

        // Fired outside the locks. A callback that turns around and sends or closes on this
        // socket would otherwise queue behind a mutex the caller still holds.
        onSocketConnectionOpened?.invoke(socketUrl)
        if (outcome == ConnectOutcome.REOPENED) onSocketConnectionReopened?.invoke(socketUrl)
        return outcome
    }

    private fun isSessionActive() = wsSession?.isActive == true

    /** Opens a session and starts its receiver. Call with [lifecycleMutex] and [wsMutex] held. */
    private suspend fun openSession(isReconnect: Boolean): WebSocketSession? {
        if (!RelayUrlSecurity.isAllowedRelayUrl(socketUrl)) {
            val error = IllegalArgumentException("Insecure or invalid relay URL rejected: $socketUrl")
            logger.w("NostrSocketClient::openSession($socketUrl) rejected.", error)
            onSocketConnectionClosed?.invoke(socketUrl, error)
            throw mobi.giza.compose.exceptions.NetworkException(cause = error)
        }
        return try {
            val sessionEpoch = ++connectionEpoch
            val opener = sessionOpenerForTest ?: { url -> httpClient.webSocketSession(urlString = url) }
            val openAttemptJob = currentCoroutineContext().job
            // 0 = connecting, 1 = opener returned, 2 = connect timeout fired
            val openState = AtomicInt(0)
            val watchdogJob = scope.launch {
                delay(connectTimeout)
                if (openState.compareAndSet(0, 2)) {
                    openAttemptJob.cancel(
                        CancellationException("Timed out connecting to $socketUrl after $connectTimeout")
                    )
                }
            }
            val opened = try {
                opener(socketUrl)
            } catch (error: CancellationException) {
                watchdogJob.cancel()
                if (openState.load() == 2 && !retiredByPool && !closedByClient) {
                    throw mobi.giza.compose.exceptions.NetworkException(
                        message = "Timed out connecting to $socketUrl after $connectTimeout",
                        cause = error,
                    )
                }
                throw error
            }
            val wonOpen = openState.compareAndSet(0, 1)
            watchdogJob.cancel()
            if (!wonOpen && !retiredByPool && !closedByClient) {
                withContext(NonCancellable) {
                    closeSessionBounded(opened, "Connect timed out.")
                    opened.cancel(CancellationException("Timed out connecting to $socketUrl after $connectTimeout"))
                }
                throw mobi.giza.compose.exceptions.NetworkException(
                    "Timed out connecting to $socketUrl after $connectTimeout"
                )
            }
            // Recheck retirement/closure immediately after the suspending opener returns so a
            // relay removed while connecting can never install a session or fire onOpened (M3).
            if (retiredByPool || closedByClient) {
                connectionEpoch += 1L
                withContext(NonCancellable) {
                    closeSessionBounded(opened, "Socket retired before open completed.")
                    opened.cancel(CancellationException("Relay $socketUrl closed before open completed"))
                }
                if (isReconnect) {
                    return null
                }
                throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
            }
            opened.apply { launchWebSocketReceiver(sessionEpoch) }
        } catch (error: CancellationException) {
            connectionEpoch += 1L
            wsReceiverJob?.cancel()
            wsReceiverJob = null
            wsSession = null
            throw error
        } catch (error: mobi.giza.compose.exceptions.NetworkException) {
            if (retiredByPool) {
                connectionEpoch += 1L
                wsReceiverJob?.cancel()
                wsReceiverJob = null
                wsSession = null
                throw error
            }
            logger.w("NostrSocketClient::openSession($socketUrl) failed.", error)
            connectionEpoch += 1L
            wsReceiverJob?.cancel()
            wsReceiverJob = null
            wsSession = null
            onSocketConnectionClosed?.invoke(socketUrl, error)
            scheduleReconnectLocked()
            throw error
        } catch (error: Exception) {
            logger.w("NostrSocketClient::openSession($socketUrl) failed.", error)
            connectionEpoch += 1L
            wsReceiverJob?.cancel()
            wsReceiverJob = null
            wsSession = null
            onSocketConnectionClosed?.invoke(socketUrl, error)
            scheduleReconnectLocked()
            throw mobi.giza.compose.exceptions.NetworkException(cause = error)
        }
    }

    private fun WebSocketSession.launchWebSocketReceiver(sessionEpoch: Long) {
        wsReceiverJob?.cancel()
        wsReceiverJob = scope.launch {
            receiveSocketMessages(sessionEpoch)
        }
    }

    private suspend fun WebSocketSession.receiveSocketMessages(sessionEpoch: Long) {
        var failure: Throwable? = null
        try {
            for (frame in incoming) {
                if (!handleIncomingFrame(frame, frameEpoch = sessionEpoch)) {
                    if (frame !is Frame.Close) {
                        failure = mobi.giza.compose.exceptions.NetworkException(
                            "Inbound byte budget timed out on $socketUrl; recycling session for subscription replay"
                        )
                    }
                    break
                }
            }
        } catch (error: CancellationException) {
            logger.w("NostrSocketClient::receiveSocketMessages() on $socketUrl cancelled.")
            throw error
        } catch (error: Exception) {
            logger.w("NostrSocketClient::receiveSocketMessages() on $socketUrl failed.", error)
            failure = error
        }

        onSessionLost(session = this, error = failure)
    }

    /**
     * Processes one incoming WebSocket frame, enforcing frame-size and decompression bounds.
     * Returns false when the session received a Close frame and should terminate.
     */
    internal suspend fun handleIncomingFrame(
        frame: Frame,
        frameEpoch: Long = connectionEpoch,
    ): Boolean {
        when (frame) {
            is Frame.Text -> {
                if (closedByClient || frameEpoch != connectionEpoch || _incomingMessages.subscriptionCount.value == 0) {
                    return true
                }
                if (frame.data.size.toLong() > MAX_FRAME_BYTES) {
                    logger.w { "Dropping oversized text frame (${frame.data.size} bytes) from $socketUrl" }
                    return true
                }
                // Reserve inbound budget BEFORE decoding UTF-16 String / JSON AST so 32 concurrent
                // socket readers cannot park holding unbudgeted multi-MiB Strings & JSON trees (M3).
                val accountedBytes = (frame.data.size.toLong() * 2L).coerceAtLeast(1L)
                val lease = acquireInboundLeaseOrNull(accountedBytes) ?: return false
                if (lease === OVERSIZED_SENTINEL_LEASE) return true
                var handedOff = false
                try {
                    val text = frame.readText()
                    logLargeText(text = text, url = socketUrl, incoming = true)
                    handedOff = enqueueParsedIncomingMessage(text = text, lease = lease, frameEpoch = frameEpoch)
                } finally {
                    if (!handedOff) {
                        lease.release()
                    }
                }
                return true
            }

            is Frame.Binary -> {
                if (closedByClient || frameEpoch != connectionEpoch || _incomingMessages.subscriptionCount.value == 0) {
                    return true
                }
                if (!incomingCompressionEnabled) {
                    logger.w {
                        "Dropping unexpected binary frame (${frame.data.size} bytes) from $socketUrl " +
                            "(compression not negotiated)"
                    }
                    return true
                }
                if (frame.data.size.toLong() > MAX_FRAME_BYTES) {
                    logger.w { "Dropping oversized binary frame (${frame.data.size} bytes) from $socketUrl" }
                    return true
                }
                val wireAccounted = (frame.data.size.toLong() * 2L).coerceAtLeast(1L)
                var activeLease = acquireInboundLeaseOrNull(wireAccounted) ?: return false
                if (activeLease === OVERSIZED_SENTINEL_LEASE) return true
                var handedOff = false
                try {
                    val decompressedMessage = runCatching { decompressMessage(frame.data) }
                        .getOrElse { err ->
                            logger.w("Dropping invalid or oversized compressed frame from $socketUrl: ${err.message}")
                            return true
                        }
                    val expandedAccounted = maxOf(wireAccounted, decompressedMessage.length.toLong() * 2L)
                    if (expandedAccounted > wireAccounted) {
                        activeLease.release()
                        val upgraded = acquireInboundLeaseOrNull(expandedAccounted) ?: return false
                        if (upgraded === OVERSIZED_SENTINEL_LEASE) return true
                        activeLease = upgraded
                    }
                    logLargeText(text = decompressedMessage, url = socketUrl, incoming = true)
                    handedOff = enqueueParsedIncomingMessage(
                        text = decompressedMessage,
                        lease = activeLease,
                        frameEpoch = frameEpoch,
                    )
                } finally {
                    if (!handedOff) {
                        activeLease.release()
                    }
                }
                return true
            }

            is Frame.Close -> {
                val closeReason = frame.readReason()
                logger.w { "WS $socketUrl closed. [${closeReason?.code}, ${closeReason?.message}]" }
                // Leave the teardown to onSessionLost. The relay closing us
                // is not the client closing us, so this still earns a reconnect.
                return false
            }

            else -> Unit
        }
        return true
    }

    /**
     * The single exit point for a session that ended without the client asking. Clears the
     * session, tells the pool, and arms the reconnect.
     *
     * NonCancellable because the receiver job is cancelled as part of a replacement connect,
     * and a cancelled cleanup would leave `wsSession` pointing at a dead socket.
     */
    private suspend fun onSessionLost(session: WebSocketSession, error: Throwable?) =
        withContext(NonCancellable) {
            val wasCurrent = wsMutex.withLock {
                // Identity check, not a null check: a reconnect may already have installed a
                // newer session, and clearing that one would drop a healthy socket.
                if (wsSession !== session) {
                    false
                } else {
                    wsSession = null
                    connectionEpoch += 1L
                    true
                }
            }

            if (!wasCurrent) return@withContext

            closeSessionBounded(session, "Session ended.")
            onSocketConnectionClosed?.invoke(socketUrl, error)
            scheduleReconnect()
        }

    /**
     * Sends a graceful WebSocket `Close` frame bounded by [CLOSE_SEND_BARRIER_TIMEOUT_MS]; if the
     * outgoing channel is saturated and the graceful close times out, closes `outgoing` and cancels
     * [session] so neither [close] nor [onSessionLost] (awaited via `receiverJob.join()`) can wedge.
     */
    private suspend fun closeSessionBounded(session: WebSocketSession, reasonText: String) {
        val closedGracefully = withTimeoutOrNull(CLOSE_SEND_BARRIER_TIMEOUT_MS) {
            try {
                session.close(
                    reason = CloseReason(
                        code = CloseReason.Codes.NORMAL,
                        message = reasonText,
                    ),
                )
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Already closed or broken transport; fall through cleanly.
                true
            }
        } != null
        if (!closedGracefully) {
            val cause = CancellationException("$reasonText (graceful close timed out)")
            runCatching { session.outgoing.close(cause) }
            session.cancel(cause)
        }
    }

    /**
     * Re-opens a dropped socket with exponential backoff, for as long as the pool says it
     * still wants one. Nothing in this app used to reconnect at all: a socket that failed
     * stayed failed, and the only reason that was survivable is that every subscription was
     * short and the next queued request opened a fresh socket on its way out.
     */
    private suspend fun scheduleReconnect() {
        wsMutex.withLock {
            scheduleReconnectLocked()
        }
    }

    /** Call with [wsMutex] held. */
    private fun scheduleReconnectLocked() {
        if (!autoReconnect || closedByClient || isSessionActive()) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            while (isActive && autoReconnect && !closedByClient) {
                val attempt = ++reconnectAttempts
                val wait = reconnectDelayOverrideForTest ?: reconnectDelay(
                    attempt = attempt,
                    initialDelay = INITIAL_RECONNECT_DELAY,
                    maxDelay = MAX_RECONNECT_DELAY,
                    jitterFraction = RECONNECT_JITTER,
                )
                logger.i { "Reconnecting to $socketUrl in $wait (attempt $attempt)" }
                delay(wait)

                if (!autoReconnect || closedByClient) return@launch
                beforeReconnectAttemptForTest?.invoke()

                val reconnected = runCatching { connectInternal(isReconnect = true) }
                val failure = reconnected.exceptionOrNull()
                if (failure is CancellationException) {
                    throw failure
                }
                val outcome = reconnected.getOrNull()
                if (outcome != null) {
                    if (outcome == ConnectOutcome.ABORTED_CLOSED) {
                        return@launch
                    }
                    logger.i { "Reconnected to $socketUrl after $attempt attempt(s)" }
                    return@launch
                }
            }
        }
    }

    override suspend fun close() {
        // Track active close() calls atomically BEFORE cancelling activeConnectJob so
        // connectInternal() (holding lifecycleMutex) can never clear closedByClient, publish
        // activeConnectJob, and miss a concurrent close() racing into lifecycleMutex.
        pendingCloseCount.incrementAndFetch()
        try {
            // Cancel any in-flight automatic reconnect or caller-driven connect immediately so a
            // stalled open holding lifecycleMutex unwinds promptly instead of wedging close().
            closedByClient = true
            reconnectJob?.cancel()
            val observedConnectJob = activeConnectJob
            observedConnectJob?.cancel(CancellationException("Closed by client."))
            afterCancelConnectInCloseForTest?.invoke(observedConnectJob == null)

            lifecycleMutex.withLock {
                val captured = withContext(NonCancellable) {
                    wsMutex.withLock {
                        closedByClient = true
                        connectionEpoch += 1L
                        val currentSession = wsSession
                        wsSession = null
                        val receiver = wsReceiverJob
                        wsReceiverJob = null
                        val reconnect = reconnectJob
                        reconnectJob = null
                        val (dispatcherJob, drained) = queueMutex.withLock {
                            inboundDispatcherGeneration += 1L
                            dispatcherRunning = false
                            val job = inboundDispatcherJob.also { inboundDispatcherJob = null }
                            val pending = buildList(pendingInbound.size) {
                                while (pendingInbound.isNotEmpty()) add(pendingInbound.removeFirst())
                            }
                            job to pending
                        }
                        CloseSnapshot(
                            session = currentSession,
                            receiverJob = receiver,
                            reconnectJob = reconnect,
                            dispatcherJob = dispatcherJob,
                            drained = drained,
                        )
                    }
                }

                captured.reconnectJob?.cancel()
                captured.receiverJob?.cancel()
                captured.dispatcherJob?.cancel()
                // Bounded barrier against any in-flight sendMESSAGE holding sendMutex.
                // If an active send is parked on a full SUSPEND-bounded outgoing channel, close
                // outgoing and cancel the captured session on timeout so close() and
                // RelayPool.reconnectAll() can never deadlock, then finish acquiring the barrier.
                var sessionForceCancelled = false
                withContext(NonCancellable) {
                    val acquiredQuickly = withTimeoutOrNull(CLOSE_SEND_BARRIER_TIMEOUT_MS) {
                        sendMutex.withLock {}
                        true
                    } != null
                    if (!acquiredQuickly) {
                        sessionForceCancelled = true
                        val cause = CancellationException("Closed by client while send queue was saturated.")
                        activeSendJob?.cancel(cause)
                        captured.session?.let { session ->
                            runCatching { session.outgoing.close(cause) }
                            session.cancel(cause)
                        }
                        sendMutex.withLock {}
                    }
                }

                withContext(NonCancellable) {
                    for (item in captured.drained) {
                        item.lease.release()
                    }
                }

                try {
                    // Join old receiver and dispatcher while holding lifecycleMutex (with wsMutex and
                    // queueMutex released) so no concurrent open/reconnect can interleave with teardown.
                    beforeReceiverJoinForTest?.invoke()
                    captured.receiverJob?.join()
                    captured.dispatcherJob?.join()
                } finally {
                    withContext(NonCancellable) {
                        if (!sessionForceCancelled) {
                            captured.session?.let { session ->
                                closeSessionBounded(session, "Closed by client.")
                            }
                        }
                    }
                }
            }
        } finally {
            pendingCloseCount.decrementAndFetch()
        }
    }

    /**
     * Enqueues a parsed message under [inboundByteBudget] (per-relay byte/count ceilings and
     * global byte ceiling) and drains it in wire order into [_incomingMessages].
     *
     * Hand-off from the acquired [RelayInboundByteBudget.Lease] to [pendingInbound] (or release
     * on drop/cancellation) is guaranteed leak-free via [NonCancellable] + `finally`.
     * Dispatchers are created [CoroutineStart.LAZY] and registered in [inboundDispatcherJob]
     * under [queueMutex] before [Job.start] so [close] can always observe and `cancelAndJoin`
     * every live dispatcher.
     */
    private val OVERSIZED_SENTINEL_LEASE = RelayInboundByteBudget.Lease(RelayInboundByteBudget(), "__oversized__", 0L)

    /**
     * Acquires an inbound [RelayInboundByteBudget.Lease] for [accountedBytes].
     * Returns `null` on budget timeout (signalling [receiveSocketMessages] to recycle the session
     * for subscription replay), or [OVERSIZED_SENTINEL_LEASE] when the message exceeds per-relay
     * or global byte limits and should be dropped without recycling the session.
     */
    private suspend fun acquireInboundLeaseOrNull(accountedBytes: Long): RelayInboundByteBudget.Lease? =
        when (val acquired = inboundByteBudget.acquireWithTimeout(budgetRelayKey, accountedBytes, inboundBudgetAcquireTimeout)) {
            is RelayInboundByteBudget.AcquireResult.Acquired -> acquired.lease
            RelayInboundByteBudget.AcquireResult.Oversized -> {
                logger.w {
                    "Dropping incoming message ($accountedBytes bytes) from $socketUrl: " +
                        "exceeds inbound byte budget (${inboundByteBudget.maxPerRelayBytes} B)"
                }
                OVERSIZED_SENTINEL_LEASE
            }
            RelayInboundByteBudget.AcquireResult.TimedOut -> {
                logger.w {
                    "Inbound byte budget timed out after $inboundBudgetAcquireTimeout for $socketUrl " +
                        "($accountedBytes bytes); recycling session so retained subscriptions replay"
                }
                null
            }
        }

    /**
     * Parses [text] after [lease] has already been reserved and hands `(parsed, lease)` to
     * [pendingInbound]. Returns `true` ONLY when ownership of [lease] was transferred into
     * [pendingInbound]; returns `false` whenever the caller's `finally` must release [lease].
     */
    private suspend fun enqueueParsedIncomingMessage(
        text: String,
        lease: RelayInboundByteBudget.Lease,
        frameEpoch: Long,
    ): Boolean {
        val parsed = text.parseIncomingMessage() ?: return false
        if (closedByClient || frameEpoch != connectionEpoch || _incomingMessages.subscriptionCount.value == 0) {
            return false
        }
        var handedOff = false
        afterBudgetAcquireForTest?.invoke()
        withContext(NonCancellable) {
            var jobToStart: Pair<Long, Job>? = null
            queueMutex.withLock {
                if (!closedByClient && frameEpoch == connectionEpoch && _incomingMessages.subscriptionCount.value > 0) {
                    pendingInbound.addLast(QueuedInboundMessage(parsed, lease))
                    handedOff = true
                    if (!dispatcherRunning) {
                        dispatcherRunning = true
                        val nextGen = ++inboundDispatcherGeneration
                        val job = inboundDispatchScope.launch(start = CoroutineStart.LAZY) {
                            drainInboundQueue(nextGen)
                        }
                        inboundDispatcherJob = job
                        jobToStart = nextGen to job
                    }
                }
            }
            jobToStart?.let { (gen, job) ->
                beforeDispatcherStartForTest?.invoke(gen)
                job.start()
            }
        }
        return handedOff
    }

    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) {
        val utf8Bytes = text.encodeToByteArray().size.toLong()
        if (utf8Bytes > MAX_FRAME_BYTES) {
            throw mobi.giza.compose.exceptions.NetworkException(
                "Refusing to send oversized WebSocket frame ($utf8Bytes bytes > $MAX_FRAME_BYTES B) to $socketUrl",
            )
        }
        if (retiredByPool) {
            if (ensureSessionBeforeSend) {
                throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
            }
            return
        }
        if (ensureSessionBeforeSend) {
            ensureSocketConnectionOrThrow()
        }
        logLargeText(text = text, url = socketUrl, incoming = false)
        sendMutex.withLock {
            if (retiredByPool) {
                if (ensureSessionBeforeSend) {
                    throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
                }
                return
            }
            val session = wsSession
            if (session == null || !session.isActive) {
                if (retiredByPool && ensureSessionBeforeSend) {
                    throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was removed from pool")
                }
                // Used to be a silent `?.` no-op, which is how a dropped socket could swallow
                // a send and leave the caller waiting on an answer to a message never sent.
                logger.w { "Dropping a send to $socketUrl: no session" }
                return
            }
            // SupervisorJob isolates non-cancellation session.send failures from the caller's
            // parent scope (e.g. sibling relay publishes in RelayPool.publishEvent) while still
            // propagating parent cancellation and allowing close()/markRetired() to abort a
            // suspended send cleanly. Isolate under coroutineScope + complete() so a normal exit
            // or close()-driven abort does not cancel an enclosing FlowCoroutine (e.g. debounce).
            coroutineScope {
                val childSendJob = SupervisorJob(coroutineContext[Job])
                activeSendJob = childSendJob
                try {
                    // Dekker fence matching markRetired()/close() against activeSendJob publication.
                    if (pendingCloseCount.load() > 0 || retiredByPool || closedByClient) {
                        throw mobi.giza.compose.exceptions.NetworkException("Relay $socketUrl was closed while sending")
                    }
                    withContext(childSendJob) {
                        session.send(Frame.Text(text = text))
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException && !coroutineContext.isActive) {
                        throw t
                    }
                    if (retiredByPool || closedByClient) {
                        throw mobi.giza.compose.exceptions.NetworkException(
                            message = "Relay $socketUrl was closed while sending",
                            cause = t,
                        )
                    }
                    throw t
                } finally {
                    if (activeSendJob === childSendJob) {
                        activeSendJob = null
                    }
                    childSendJob.complete()
                }
            }
        }
    }

    override suspend fun sendREQ(subscriptionId: String, data: JsonObject) {
        val reqMessage = data.buildNostrREQMessage(subscriptionId)
        return sendMESSAGE(text = reqMessage)
    }

    override suspend fun sendCOUNT(data: JsonObject): String {
        val subscriptionId: String = Uuid.generateV4().toHexDashString()
        val reqMessage = data.buildNostrCOUNTMessage(subscriptionId)
        sendMESSAGE(text = reqMessage)
        return subscriptionId
    }

    override suspend fun sendCLOSE(subscriptionId: String) =
        sendMESSAGE(text = subscriptionId.buildNostrCLOSEMessage(), ensureSessionBeforeSend = false)

    override suspend fun sendEVENT(signedEvent: JsonObject) = sendMESSAGE(text = signedEvent.buildNostrEVENTMessage())

    override suspend fun sendAUTH(signedEvent: JsonObject) = sendMESSAGE(text = signedEvent.buildNostrAUTHMessage())

    private fun logLargeText(
        text: String,
        url: String,
        incoming: Boolean,
    ) {
        val prefix = if (incoming) "<--" else "-->"
        if (text.length > MAX_LOGGED_FRAME_CHARS) {
            logger.d("$prefix <frame ${text.length} chars omitted> [$url]")
            return
        }
        val chunks = text.chunked(size = 3_500)
        val chunksCount = chunks.size
        chunks.forEachIndexed { index, chunk ->
            val suffix = if (index == chunksCount - 1) "[$url]" else ""
            logger.d(
                "$prefix $chunk $suffix",
            )
        }
    }

    @Suppress("unused")
    private fun compressMessage(message: String): ByteArray {
        val buffer = Buffer()
        GzipSink(buffer).buffer().use { sink ->
            sink.writeUtf8(message)
            sink.flush() // Ensure all data is written
        }
        return buffer.readByteArray()
    }

    internal fun decompressMessage(
        compressedMessage: ByteArray,
        maxBytes: Long = MAX_DECOMPRESSED_BYTES,
    ): String {
        val input = Buffer().write(compressedMessage)
        val output = Buffer()
        InflaterSource(input, Inflater(false)).use { inflaterSource ->
            val chunk = Buffer()
            var totalBytes = 0L
            while (true) {
                val bytesRead = inflaterSource.read(chunk, 8_192L)
                if (bytesRead == -1L) break
                totalBytes += bytesRead
                if (totalBytes > maxBytes) {
                    throw IllegalStateException("Decompressed relay frame exceeded limit of $maxBytes bytes")
                }
                output.write(chunk, bytesRead)
            }
        }
        return output.readUtf8()
    }

    private fun String.cleanWebSocketUrl(): String {
        val trimmed = trim()
        val upgraded = if (trimmed.startsWith("https://", ignoreCase = true)) {
            "wss://" + trimmed.substring(8)
        } else {
            trimmed
        }
        return if (upgraded.endsWith("/")) upgraded.dropLast(1) else upgraded
    }
}
