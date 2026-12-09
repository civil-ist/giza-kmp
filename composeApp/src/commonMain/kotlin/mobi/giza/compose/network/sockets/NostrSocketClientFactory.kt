package mobi.giza.compose.network.sockets

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.websocket.ChannelOverflow
import kotlinx.serialization.json.Json
import mobi.giza.compose.network.platformHttpClientEngineFactory

internal const val MAX_WEBSOCKET_INCOMING_QUEUE = 1
internal const val MAX_WEBSOCKET_OUTGOING_QUEUE = 16
internal const val WEBSOCKET_CONNECT_TIMEOUT_MS: Long = 10_000L

internal fun configureSocketsWebSockets(config: WebSockets.Config) {
    config.contentConverter = KotlinxWebsocketSerializationConverter(Json {
        isLenient = true
        ignoreUnknownKeys = true
    })
    config.pingIntervalMillis = 20_000
    config.maxFrameSize = NostrSocketClientImpl.MAX_FRAME_BYTES
    config.channels {
        incoming = bounded(
            capacity = MAX_WEBSOCKET_INCOMING_QUEUE,
            onOverflow = ChannelOverflow.SUSPEND,
        )
        outgoing = bounded(
            capacity = MAX_WEBSOCKET_OUTGOING_QUEUE,
            onOverflow = ChannelOverflow.SUSPEND,
        )
    }
}

internal val defaultSocketsHttpClient by lazy {
    HttpClient(platformHttpClientEngineFactory()) {
        install(HttpTimeout) {
            connectTimeoutMillis = WEBSOCKET_CONNECT_TIMEOUT_MS
        }
        install(WebSockets) {
            configureSocketsWebSockets(this)
        }
    }
}


/**
 * How [mobi.giza.compose.network.relays.RelayPool] gets a socket for a relay.
 *
 * An interface rather than the object directly, so the pool's subscription bookkeeping — what
 * it retains, when it replays, when it lets a socket stop reconnecting — can be exercised
 * against a fake instead of against a real websocket.
 */
interface NostrSocketClientFactory {

    fun create(
        wssUrl: String,
        incomingCompressionEnabled: Boolean = false,
        onSocketConnectionOpened: SocketConnectionOpenedCallback? = null,
        onSocketConnectionClosed: SocketConnectionClosedCallback? = null,
        onSocketConnectionReopened: SocketConnectionReopenedCallback? = null,
    ): NostrSocketClient
}

object DefaultNostrSocketClientFactory : NostrSocketClientFactory {

    fun create(
        wssUrl: String,
        httpClient: HttpClient,
        incomingCompressionEnabled: Boolean = false,
        onSocketConnectionOpened: SocketConnectionOpenedCallback? = null,
        onSocketConnectionClosed: SocketConnectionClosedCallback? = null,
        onSocketConnectionReopened: SocketConnectionReopenedCallback? = null,
    ): NostrSocketClient {
        return NostrSocketClientImpl(
            httpClient = httpClient,
            wssUrl = wssUrl,
            incomingCompressionEnabled = incomingCompressionEnabled,
            onSocketConnectionOpened = onSocketConnectionOpened,
            onSocketConnectionClosed = onSocketConnectionClosed,
            onSocketConnectionReopened = onSocketConnectionReopened,
        )
    }

    override fun create(
        wssUrl: String,
        incomingCompressionEnabled: Boolean,
        onSocketConnectionOpened: SocketConnectionOpenedCallback?,
        onSocketConnectionClosed: SocketConnectionClosedCallback?,
        onSocketConnectionReopened: SocketConnectionReopenedCallback?,
    ) = create(
        httpClient = defaultSocketsHttpClient,
        wssUrl = wssUrl,
        incomingCompressionEnabled = incomingCompressionEnabled,
        onSocketConnectionOpened = onSocketConnectionOpened,
        onSocketConnectionClosed = onSocketConnectionClosed,
        onSocketConnectionReopened = onSocketConnectionReopened,
    )
}
