package mobi.giza.compose.identity.remote

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebSocket
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebSocketListener
import com.vitorpamplona.quartz.nip01Core.relay.sockets.WebsocketBuilder
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.ChannelOverflow
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import mobi.giza.compose.network.platformHttpClientEngineFactory
import kotlin.concurrent.Volatile

/**
 * Adapts Ktor's multiplatform WebSocket client to quartz's [WebsocketBuilder] so
 * `NostrClient` and `NostrSignerRemote` run identically on JVM, Android and iOS
 * without introducing platform `expect/actual` socket wiring.
 */
class KtorWebsocketBuilder(
    private val scope: CoroutineScope,
    private val httpClient: HttpClient = defaultRemoteSignerHttpClient,
) : WebsocketBuilder {

    override fun build(url: NormalizedRelayUrl, out: WebSocketListener): WebSocket =
        KtorQuartzWebSocket(url = url, listener = out, scope = scope, httpClient = httpClient)

    companion object {
        internal const val MAX_INCOMING_QUEUE = 64
        internal const val MAX_OUTGOING_QUEUE = 64

        internal val defaultRemoteSignerHttpClient: HttpClient by lazy {
            HttpClient(platformHttpClientEngineFactory()) {
                install(WebSockets) {
                    pingIntervalMillis = 20_000
                    maxFrameSize = 1_048_576
                    channels {
                        incoming = bounded(
                            capacity = MAX_INCOMING_QUEUE,
                            onOverflow = ChannelOverflow.SUSPEND,
                        )
                        outgoing = bounded(
                            capacity = MAX_OUTGOING_QUEUE,
                            onOverflow = ChannelOverflow.SUSPEND,
                        )
                    }
                }
            }
        }
    }
}

private class KtorQuartzWebSocket(
    private val url: NormalizedRelayUrl,
    private val listener: WebSocketListener,
    private val scope: CoroutineScope,
    private val httpClient: HttpClient,
) : WebSocket {

    private val logger = Logger.withTag("KtorQuartzWebSocket")

    @Volatile
    private var connectionJob: Job? = null

    @Volatile
    private var outgoing: Channel<String>? = null

    @Volatile
    private var isOpen: Boolean = false

    @Volatile
    private var peerClosed: Boolean = false

    override fun needsReconnect(): Boolean = connectionJob?.isActive != true

    override fun endedByPeer(): Boolean = peerClosed

    override fun connect() {
        if (connectionJob?.isActive == true) return
        peerClosed = false
        val sendChannel = Channel<String>(Channel.UNLIMITED)
        outgoing = sendChannel

        connectionJob = scope.launch(Dispatchers.IO) {
            var session: DefaultClientWebSocketSession? = null
            var writerJob: Job? = null
            try {
                session = httpClient.webSocketSession(urlString = url.url)
                val activeSession = session

                writerJob = launch(Dispatchers.IO) {
                    for (text in sendChannel) {
                        activeSession.send(Frame.Text(text))
                    }
                }

                isOpen = true
                listener.onOpen(pingMillis = 0, compression = false)

                for (frame in activeSession.incoming) {
                    if (frame is Frame.Text) {
                        listener.onMessage(frame.readText())
                    }
                }

                val closeReason = activeSession.closeReason.await()
                peerClosed = true
                listener.onClosed(
                    code = closeReason?.code?.toInt() ?: CloseReason.Codes.NORMAL.code.toInt(),
                    reason = closeReason?.message.orEmpty(),
                )
            } catch (e: CancellationException) {
                runCatching {
                    session?.close(CloseReason(CloseReason.Codes.NORMAL, "Client disconnect"))
                }
                throw e
            } catch (e: Throwable) {
                logger.w("NIP-46 relay socket error on ${url.url}: ${e.message}")
                listener.onFailure(t = e, code = null, response = e.message)
            } finally {
                isOpen = false
                writerJob?.cancel()
                if (outgoing === sendChannel) {
                    outgoing = null
                }
                sendChannel.close()
                runCatching { session?.close() }
            }
        }
    }

    override fun disconnect() {
        isOpen = false
        val job = connectionJob
        connectionJob = null
        outgoing?.close()
        outgoing = null
        job?.cancel()
    }

    override fun send(msg: String): Boolean {
        if (!isOpen) return false
        val channel = outgoing ?: return false
        if (connectionJob?.isActive != true) return false
        return channel.trySend(msg).isSuccess
    }
}
