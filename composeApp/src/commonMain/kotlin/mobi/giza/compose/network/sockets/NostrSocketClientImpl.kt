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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import mobi.giza.compose.nostr.RelayUrlSecurity
import okio.Buffer
import okio.GzipSink
import okio.Inflater
import okio.InflaterSource
import okio.buffer
import okio.use
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
internal class NostrSocketClientImpl(
    wssUrl: String,
    private val httpClient: HttpClient,
    private val incomingCompressionEnabled: Boolean = false,
    private val onSocketConnectionOpened: SocketConnectionOpenedCallback? = null,
    private val onSocketConnectionClosed: SocketConnectionClosedCallback? = null,
    private val onSocketConnectionReopened: SocketConnectionReopenedCallback? = null,
    private val inboundByteBudget: RelayInboundByteBudget = RelayInboundByteBudget.shared,
) : NostrSocketClient {

    val logger = Logger.withTag("NostrSocketClientImpl")

    companion object {
        /** Wait before the first reconnect attempt; doubles per failure up to [MAX_RECONNECT_DELAY]. */
        private val INITIAL_RECONNECT_DELAY = 1.seconds

        private val MAX_RECONNECT_DELAY = 60.seconds

        /** Fraction of the delay added at random. See [reconnectDelay]. */
        private const val RECONNECT_JITTER = 0.25

        /**
         * How many parsed messages a collector may lag behind before the socket reader waits
         * for it, in addition to the byte ceilings enforced by [RelayInboundByteBudget].
         */
        private const val INBOUND_BUFFER = 64

        /** Maximum accepted single WebSocket frame size from a relay (2 MiB). */
        internal const val MAX_FRAME_BYTES: Long = 2L * 1024 * 1024

        /** Maximum accepted decompressed payload size for negotiated zlib binary frames (4 MiB). */
        internal const val MAX_DECOMPRESSED_BYTES: Long = 4L * 1024 * 1024
    }

    /** Outcome of a connect attempt, so the caller can tell a first connect from a repair. */
    private enum class ConnectOutcome { ALREADY_CONNECTED, OPENED, REOPENED }

    private data class BufferedIncomingMessage(
        val seq: Long,
        val message: NostrIncomingMessage,
    )

    private data class InFlightReservation(
        val seq: Long,
        val bytes: Long,
    )

    private class CollectorCursor(var lastCompletedSeq: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wsMutex = Mutex()
    private var wsSession: WebSocketSession? = null
    private var wsReceiverJob: Job? = null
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

    @Volatile
    override var autoReconnect: Boolean = false

    override val socketUrl = wssUrl.cleanWebSocketUrl()

    /** Unique key for this socket's slice of [inboundByteBudget]. */
    internal val budgetRelayKey: String = "$socketUrl#${Uuid.generateV4()}"

    private val accountingMutex = Mutex()
    private var nextSeq: Long = 0L
    private val activeCollectors = mutableSetOf<CollectorCursor>()
    private val inFlight = ArrayDeque<InFlightReservation>()

    /**
     * Buffered on purpose, with both count ([INBOUND_BUFFER]) and aggregate-byte
     * ([RelayInboundByteBudget]) ceilings. Messages are emitted inline on the reader in wire
     * order; every active collector tracks its last completed sequence so bytes are released
     * as soon as all active collectors have moved past a message (or cancelled).
     */
    private val _incomingEnvelopes = MutableSharedFlow<BufferedIncomingMessage>(
        extraBufferCapacity = INBOUND_BUFFER,
    )

    override val incomingMessages: SharedFlow<NostrIncomingMessage> = object : SharedFlow<NostrIncomingMessage> {
        override val replayCache: List<NostrIncomingMessage> = emptyList()

        override suspend fun collect(collector: FlowCollector<NostrIncomingMessage>): Nothing {
            var cursor: CollectorCursor? = null
            try {
                _incomingEnvelopes
                    .onSubscription {
                        cursor = registerCollector()
                    }
                    .collect { envelope ->
                        try {
                            collector.emit(envelope.message)
                        } finally {
                            cursor?.let { markCollectorConsumed(it, envelope.seq) }
                        }
                    }
            } finally {
                cursor?.let { unregisterCollector(it) }
            }
        }
    }

    private suspend fun registerCollector(): CollectorCursor = accountingMutex.withLock {
        CollectorCursor(lastCompletedSeq = nextSeq).also { activeCollectors.add(it) }
    }

    private suspend fun markCollectorConsumed(cursor: CollectorCursor, seq: Long) {
        withContext(NonCancellable) {
            val released = accountingMutex.withLock {
                if (seq > cursor.lastCompletedSeq) {
                    cursor.lastCompletedSeq = seq
                }
                drainCompletedReservationsLocked()
            }
            if (released > 0L) {
                inboundByteBudget.release(budgetRelayKey, released)
            }
        }
    }

    private suspend fun unregisterCollector(cursor: CollectorCursor) {
        withContext(NonCancellable) {
            val released = accountingMutex.withLock {
                activeCollectors.remove(cursor)
                drainCompletedReservationsLocked()
            }
            if (released > 0L) {
                inboundByteBudget.release(budgetRelayKey, released)
            }
        }
    }

    private suspend fun cancelReservation(seq: Long) {
        withContext(NonCancellable) {
            val released = accountingMutex.withLock {
                val iterator = inFlight.iterator()
                var bytes = 0L
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.seq == seq) {
                        bytes = entry.bytes
                        iterator.remove()
                        break
                    }
                }
                bytes
            }
            if (released > 0L) {
                inboundByteBudget.release(budgetRelayKey, released)
            }
        }
    }

    /** Caller must hold [accountingMutex]. */
    private fun drainCompletedReservationsLocked(): Long {
        if (inFlight.isEmpty()) return 0L
        val minCompletedSeq = activeCollectors.minOfOrNull { it.lastCompletedSeq } ?: nextSeq
        var released = 0L
        while (inFlight.isNotEmpty() && inFlight.first().seq <= minCompletedSeq) {
            released += inFlight.removeFirst().bytes
        }
        return released
    }

    override suspend fun ensureSocketConnectionOrThrow() {
        if (isSessionActive()) return

        val outcome = wsMutex.withLock {
            // Asking for the socket is asking for it to stay up: clear the flag close()
            // set so a drop after this point reconnects again.
            closedByClient = false

            if (isSessionActive()) {
                ConnectOutcome.ALREADY_CONNECTED
            } else {
                wsSession = openSession()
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

                val reopened = hasConnected
                hasConnected = true
                reconnectAttempts = 0
                if (reopened) ConnectOutcome.REOPENED else ConnectOutcome.OPENED
            }
        }

        if (outcome == ConnectOutcome.ALREADY_CONNECTED) return

        // Fired outside the lock. A callback that turns around and sends on this socket
        // would otherwise queue behind a mutex the caller still holds.
        onSocketConnectionOpened?.invoke(socketUrl)
        if (outcome == ConnectOutcome.REOPENED) onSocketConnectionReopened?.invoke(socketUrl)
    }

    private fun isSessionActive() = wsSession?.isActive == true

    /** Opens a session and starts its receiver. Call with [wsMutex] held. */
    private suspend fun openSession(): WebSocketSession {
        if (!RelayUrlSecurity.isAllowedRelayUrl(socketUrl)) {
            val error = IllegalArgumentException("Insecure or invalid relay URL rejected: $socketUrl")
            logger.w("NostrSocketClient::openSession($socketUrl) rejected.", error)
            onSocketConnectionClosed?.invoke(socketUrl, error)
            throw mobi.giza.compose.exceptions.NetworkException(cause = error)
        }
        return try {
            httpClient.webSocketSession(urlString = socketUrl).apply { launchWebSocketReceiver() }
        } catch (error: Exception) {
            logger.w("NostrSocketClient::openSession($socketUrl) failed.", error)
            wsReceiverJob?.cancel()
            wsReceiverJob = null
            wsSession = null
            onSocketConnectionClosed?.invoke(socketUrl, error)
            scheduleReconnect()
            throw mobi.giza.compose.exceptions.NetworkException(cause = error)
        }
    }

    private fun WebSocketSession.launchWebSocketReceiver() {
        wsReceiverJob?.cancel()
        wsReceiverJob = scope.launch {
            receiveSocketMessages()
        }
    }

    private suspend fun WebSocketSession.receiveSocketMessages() {
        var failure: Throwable? = null
        try {
            for (frame in incoming) {
                if (!handleIncomingFrame(frame)) break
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
    internal suspend fun handleIncomingFrame(frame: Frame): Boolean {
        when (frame) {
            is Frame.Text -> {
                if (frame.data.size.toLong() > MAX_FRAME_BYTES) {
                    logger.w { "Dropping oversized text frame (${frame.data.size} bytes) from $socketUrl" }
                    return true
                }
                val text = frame.readText()
                logLargeText(text = text, url = socketUrl, incoming = true)
                emitIncomingMessage(text = text, wireBytes = frame.data.size.toLong())
            }

            is Frame.Binary -> {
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
                val decompressedMessage = runCatching { decompressMessage(frame.data) }
                    .getOrElse { err ->
                        logger.w("Dropping invalid or oversized compressed frame from $socketUrl: ${err.message}")
                        return true
                    }
                logLargeText(text = decompressedMessage, url = socketUrl, incoming = true)
                emitIncomingMessage(text = decompressedMessage, wireBytes = frame.data.size.toLong())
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
                    true
                }
            }

            if (!wasCurrent) return@withContext

            runCatching {
                session.close(
                    reason = CloseReason(
                        code = CloseReason.Codes.NORMAL,
                        message = "Session ended.",
                    ),
                )
            }
            onSocketConnectionClosed?.invoke(socketUrl, error)
            scheduleReconnect()
        }

    /**
     * Re-opens a dropped socket with exponential backoff, for as long as the pool says it
     * still wants one. Nothing in this app used to reconnect at all: a socket that failed
     * stayed failed, and the only reason that was survivable is that every subscription was
     * short and the next queued request opened a fresh socket on its way out.
     */
    private fun scheduleReconnect() {
        if (!autoReconnect || closedByClient) return
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            while (isActive && autoReconnect && !closedByClient) {
                val attempt = ++reconnectAttempts
                val wait = reconnectDelay(
                    attempt = attempt,
                    initialDelay = INITIAL_RECONNECT_DELAY,
                    maxDelay = MAX_RECONNECT_DELAY,
                    jitterFraction = RECONNECT_JITTER,
                )
                logger.i { "Reconnecting to $socketUrl in $wait (attempt $attempt)" }
                delay(wait)

                if (!autoReconnect || closedByClient) return@launch

                val reconnected = runCatching { ensureSocketConnectionOrThrow() }
                if (reconnected.isSuccess) {
                    logger.i { "Reconnected to $socketUrl after $attempt attempt(s)" }
                    return@launch
                }
            }
        }
    }

    override suspend fun close() {
        val session = wsMutex.withLock {
            closedByClient = true
            val current = wsSession
            wsSession = null
            wsReceiverJob?.cancel()
            wsReceiverJob = null
            current
        }

        reconnectJob?.cancel()
        reconnectJob = null

        runCatching {
            session?.close(
                reason = CloseReason(
                    code = CloseReason.Codes.NORMAL,
                    message = "Closed by client.",
                ),
            )
        }
    }

    /**
     * Emits inline, on the reader, so messages reach collectors in the order the relay sent
     * them. Reserves the message's memory footprint against [inboundByteBudget] (both per-relay
     * and global ceilings) before buffering; bytes are released as soon as all active collectors
     * have finished processing the message or cancelled.
     */
    private suspend fun emitIncomingMessage(text: String, wireBytes: Long) {
        val parsed = text.parseIncomingMessage() ?: return
        val hasSubscribers = accountingMutex.withLock { activeCollectors.isNotEmpty() }
        if (!hasSubscribers) return

        // Account for both wire bytes and in-memory UTF-16 string size without allocating a copy.
        val accountedBytes = maxOf(wireBytes, text.length.toLong() * 2L).coerceAtLeast(1L)
        if (!inboundByteBudget.acquire(budgetRelayKey, accountedBytes)) {
            logger.w {
                "Dropping incoming message ($accountedBytes bytes) from $socketUrl: " +
                    "exceeds inbound byte budget (${inboundByteBudget.maxPerRelayBytes} B)"
            }
            return
        }

        val seq: Long? = accountingMutex.withLock {
            if (activeCollectors.isEmpty()) {
                null
            } else {
                val assigned = ++nextSeq
                inFlight.addLast(InFlightReservation(assigned, accountedBytes))
                assigned
            }
        }
        if (seq == null) {
            withContext(NonCancellable) {
                inboundByteBudget.release(budgetRelayKey, accountedBytes)
            }
            return
        }

        try {
            _incomingEnvelopes.emit(BufferedIncomingMessage(seq, parsed))
        } catch (t: Throwable) {
            cancelReservation(seq)
            throw t
        }
    }

    override suspend fun sendMESSAGE(text: String, ensureSessionBeforeSend: Boolean) {
        if (ensureSessionBeforeSend) {
            ensureSocketConnectionOrThrow()
        }
        logLargeText(text = text, url = socketUrl, incoming = false)
        val session = wsSession
        if (session == null) {
            // Used to be a silent `?.` no-op, which is how a dropped socket could swallow
            // a send and leave the caller waiting on an answer to a message never sent.
            logger.w { "Dropping a send to $socketUrl: no session" }
            return
        }
        session.send(Frame.Text(text = text))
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

    override suspend fun sendCLOSE(subscriptionId: String) = sendMESSAGE(text = subscriptionId.buildNostrCLOSEMessage())

    override suspend fun sendEVENT(signedEvent: JsonObject) = sendMESSAGE(text = signedEvent.buildNostrEVENTMessage())

    override suspend fun sendAUTH(signedEvent: JsonObject) = sendMESSAGE(text = signedEvent.buildNostrAUTHMessage())

    private fun logLargeText(
        text: String,
        url: String,
        incoming: Boolean,
    ) {
        val chunks = text.chunked(size = 3_500)
        val chunksCount = chunks.size
        chunks.forEachIndexed { index, chunk ->
            val prefix = if (incoming) "<--" else "-->"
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
