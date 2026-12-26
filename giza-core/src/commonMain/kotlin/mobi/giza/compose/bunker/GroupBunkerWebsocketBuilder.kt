package mobi.giza.compose.bunker

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebSocket
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebSocketListener
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebsocketBuilder
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.identity.remote.KtorWebsocketBuilder
import mobi.giza.compose.network.RemoteMediaPolicy
import mobi.giza.compose.network.createPlatformSafeWebSocketClient
import mobi.giza.compose.network.hasDisallowedSystemProxyForUrl
import mobi.giza.compose.network.platformClientPinsValidatedDns
import mobi.giza.compose.network.refreshPlatformNat64PrefixesIfStale
import mobi.giza.compose.network.resolvePublicRemoteMediaIps

/** Ktor transport with bounded queues plus connect-time DNS pinning / proxy / scheme guards. */
internal class GroupBunkerWebsocketBuilder(
    private val scope: CoroutineScope,
    httpClient: HttpClient? = null,
    private val outgoingCapacity: Int = KtorWebsocketBuilder.MAX_OUTGOING_QUEUE,
    private val allowInsecureRelaysForTest: Boolean = false,
    private val resolvePublicIps: suspend (String) -> List<String> = ::resolvePublicRemoteMediaIps,
    private val hasDisallowedSystemProxy: (String) -> Boolean = ::hasDisallowedSystemProxyForUrl,
    private val clientPinsValidatedDns: Boolean = platformClientPinsValidatedDns(),
    private val refreshNat64Prefixes: suspend () -> Unit = { refreshPlatformNat64PrefixesIfStale() },
    openSession: (suspend (NormalizedRelayUrl) -> DefaultWebSocketSession)? = null,
) : WebsocketBuilder {
    private val resolvedHttpClient: HttpClient by lazy {
        when {
            httpClient != null -> httpClient
            allowInsecureRelaysForTest -> KtorWebsocketBuilder.defaultRemoteSignerHttpClient
            resolvePublicIps === ::resolvePublicRemoteMediaIps -> defaultSafeWebSocketClient
            else -> createPlatformSafeWebSocketClient(resolvePublicIps)
        }
    }

    private val guardedOpenSession: suspend (NormalizedRelayUrl) -> DefaultWebSocketSession = { url ->
        validateSocketDestination(url)
        val opener = openSession ?: { target -> resolvedHttpClient.webSocketSession(urlString = target.url) }
        opener(url)
    }

    init {
        require(outgoingCapacity > 0) { "Outgoing queue capacity must be positive" }
    }

    private suspend fun validateSocketDestination(url: NormalizedRelayUrl) {
        if (allowInsecureRelaysForTest) return
        if (!url.url.startsWith("wss://", ignoreCase = true)) {
            throw IllegalArgumentException("Blocked non-wss bunker relay URL: ${url.url}")
        }
        val host = GroupBunkerManager.extractHost(url.url)
            ?: throw IllegalArgumentException("Blocked bunker relay URL with missing host: ${url.url}")
        if (RemoteMediaPolicy.isDisallowedOrUnverifiedRemoteMediaHost(host)) {
            throw IllegalArgumentException("Blocked bunker relay host: disallowed local or private address ($host)")
        }
        refreshNat64Prefixes()
        if (hasDisallowedSystemProxy(url.url)) {
            throw IllegalArgumentException("Blocked bunker relay host: disallowed system proxy for ${url.url}")
        }
        if (!clientPinsValidatedDns && !GroupBunkerManager.isAllowedNonPinnedRelayHost(host)) {
            throw IllegalArgumentException("Blocked non-allowlisted bunker relay host on platform without DNS pinning: $host")
        }
    }

    override fun build(url: NormalizedRelayUrl, out: WebSocketListener): WebSocket =
        GroupBunkerWebSocket(url, out, scope, outgoingCapacity, guardedOpenSession)

    companion object {
        private val defaultSafeWebSocketClient: HttpClient by lazy {
            createPlatformSafeWebSocketClient(::resolvePublicRemoteMediaIps)
        }
    }
}

@OptIn(ExperimentalAtomicApi::class)
private class GroupBunkerWebSocket(
    private val url: NormalizedRelayUrl,
    private val listener: WebSocketListener,
    private val scope: CoroutineScope,
    private val outgoingCapacity: Int,
    private val openSession: suspend (NormalizedRelayUrl) -> DefaultWebSocketSession,
) : WebSocket {
    private data class ConnectionState(
        val token: Any? = null,
        val isOpen: Boolean = false,
        val peerClosed: Boolean = false,
    )

    private val logger = Logger.withTag("GroupBunkerWebSocket")
    private val state = AtomicReference(ConnectionState())
    private val callbackMutex = Mutex()

    @Volatile
    private var connectionJob: Job? = null

    @Volatile
    private var outgoing: Channel<String>? = null

    override fun needsReconnect(): Boolean = connectionJob?.isActive != true

    override fun endedByPeer(): Boolean = state.load().peerClosed

    private fun updateState(update: (ConnectionState) -> ConnectionState) {
        while (true) {
            val current = state.load()
            if (state.compareAndSet(current, update(current))) return
        }
    }

    private fun updateCurrent(token: Any, update: (ConnectionState) -> ConnectionState) {
        while (true) {
            val current = state.load()
            if (current.token !== token) return
            if (state.compareAndSet(current, update(current))) return
        }
    }

    private suspend fun notifyCurrent(
        token: Any,
        update: ((ConnectionState) -> ConnectionState)? = null,
        callback: suspend WebSocketListener.() -> Unit,
    ) {
        if (update != null) updateCurrent(token, update)
        callbackMutex.withLock {
            if (state.load().token === token) listener.callback()
        }
    }

    private suspend fun reportFailure(token: Any, error: Throwable) {
        logger.w("Group bunker relay socket error on ${url.url}: ${error.message}")
        notifyCurrent(token) {
            onFailure(t = error, code = null, response = error.message)
        }
    }

    override fun connect() {
        if (connectionJob?.isActive == true) return
        val token = Any()
        val callbackLock = callbackMutex.tryLock()
        updateState { it.copy(token = token, isOpen = false, peerClosed = false) }
        if (callbackLock) callbackMutex.unlock()
        val sendChannel = Channel<String>(outgoingCapacity)
        outgoing = sendChannel
        connectionJob = scope.launch(Dispatchers.IO) {
            var session: DefaultWebSocketSession? = null
            val writerFailure = AtomicReference<Throwable?>(null)
            try {
                session = openSession(url)
                val activeSession = session
                coroutineScope {
                    val writerJob = launch(Dispatchers.IO) {
                        try {
                            for (text in sendChannel) {
                                activeSession.send(Frame.Text(text))
                            }
                        } catch (e: Throwable) {
                            if (isActive) {
                                writerFailure.compareAndSet(null, e)
                                this@coroutineScope.cancel(CancellationException("Group bunker relay writer failed"))
                            }
                            throw e
                        }
                    }
                    try {
                        notifyCurrent(token, update = { it.copy(isOpen = true) }) {
                            onOpen(pingMillis = 0, compression = false)
                        }
                        for (frame in activeSession.incoming) {
                            if (frame is Frame.Text) {
                                val text = frame.readText()
                                notifyCurrent(token) { onMessage(text) }
                            }
                        }
                        val closeReason = activeSession.closeReason.await()
                        notifyCurrent(token, update = { it.copy(peerClosed = true) }) {
                            onClosed(
                                code = closeReason?.code?.toInt() ?: CloseReason.Codes.NORMAL.code.toInt(),
                                reason = closeReason?.message.orEmpty(),
                            )
                        }
                    } finally {
                        writerJob.cancel()
                    }
                }
            } catch (e: CancellationException) {
                val failure = writerFailure.load()
                if (failure != null) {
                    reportFailure(token, failure)
                } else {
                    runCatching { session?.close(CloseReason(CloseReason.Codes.NORMAL, "Client disconnect")) }
                    throw e
                }
            } catch (e: Throwable) {
                reportFailure(token, e)
            } finally {
                updateState { if (it.token === token) it.copy(isOpen = false) else it }
                if (outgoing === sendChannel) outgoing = null
                sendChannel.close()
                runCatching { session?.close() }
            }
        }
    }

    override fun disconnect() {
        val callbackLock = callbackMutex.tryLock()
        updateState { it.copy(token = null, isOpen = false) }
        if (callbackLock) callbackMutex.unlock()
        val job = connectionJob
        connectionJob = null
        outgoing?.close()
        outgoing = null
        job?.cancel()
    }

    override fun send(msg: String): Boolean {
        if (!state.load().isOpen) return false
        val channel = outgoing ?: return false
        if (connectionJob?.isActive != true) return false
        return channel.trySend(msg).isSuccess.also { accepted ->
            if (!accepted) {
                logger.w("Group bunker outgoing queue full ($outgoingCapacity); rejecting relay message")
            }
        }
    }
}
