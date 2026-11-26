package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
}

/**
 * Minimal Nostr relay transport seam for `giza-agent-bridge`, allowing deterministic
 * in-memory relay tests alongside the production Ktor CIO WebSocket client.
 */
interface BridgeNostrTransport {
    fun connectedRelayCount(): Int
    suspend fun ensureRelays(relays: Collection<String>)
    suspend fun publish(event: Event, relays: Collection<String>): Int
    suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        onEvent: suspend (Event) -> Unit,
    )
    suspend fun close()
}

class KtorBridgeNostrTransport(
    private val scope: CoroutineScope,
) : BridgeNostrTransport {
    private val logger = Logger.withTag("KtorBridgeNostrTransport")
    private val json = Json { ignoreUnknownKeys = true }
    private val client = HttpClient(CIO) {
        install(WebSockets) {
            pingIntervalMillis = 30_000L
        }
    }

    private data class SubscriptionSpec(
        val relays: Set<String>,
        val filters: List<BridgeSubscriptionFilter>,
        val onEvent: suspend (Event) -> Unit,
    )

    private val sessions = ConcurrentHashMap<String, DefaultClientWebSocketSession>()
    private val readySignals = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val relayLoops = ConcurrentHashMap<String, Job>()
    private val subscriptions = ConcurrentHashMap<String, SubscriptionSpec>()
    private val sendLocks = ConcurrentHashMap<String, Mutex>()

    override fun connectedRelayCount(): Int = sessions.size

    override suspend fun ensureRelays(relays: Collection<String>) {
        for (raw in relays) {
            val url = raw.trim().trimEnd('/')
            if (!url.startsWith("wss://") && !url.startsWith("ws://")) continue
            readySignals.computeIfAbsent(url) { CompletableDeferred() }
            relayLoops.computeIfAbsent(url) {
                scope.launch { maintainRelay(url) }
            }
        }
    }

    private suspend fun awaitSession(url: String, timeoutMs: Long = 10_000L): DefaultClientWebSocketSession? {
        sessions[url]?.let { return it }
        val signal = readySignals.computeIfAbsent(url) { CompletableDeferred() }
        withTimeoutOrNull(timeoutMs) { signal.await() }
        return sessions[url]
    }

    private suspend fun maintainRelay(url: String) {
        var backoffMs = 1_000L
        while (scope.isActive) {
            try {
                val session = client.webSocketSession(url)
                sessions[url] = session
                readySignals.computeIfAbsent(url) { CompletableDeferred() }.complete(true)
                backoffMs = 1_000L
                logger.i("Connected to relay $url")
                resubscribeRelay(url, session)
                for (frame in session.incoming) {
                    if (frame is Frame.Text) {
                        handleRelayMessage(url, frame.readText())
                    }
                }
            } catch (e: Exception) {
                logger.w("Relay $url disconnected: ${e.message}")
            } finally {
                sessions.remove(url)
                readySignals[url] = CompletableDeferred()
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun resubscribeRelay(url: String, session: DefaultClientWebSocketSession) {
        subscriptions.forEach { (subId, spec) ->
            if (url in spec.relays) {
                sendReq(url, session, subId, spec.filters)
            }
        }
    }

    private suspend fun handleRelayMessage(url: String, raw: String) {
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
        if (array.size < 2) return
        val verb = array[0].jsonPrimitive.contentOrNull ?: return
        when (verb) {
            "OK" -> {
                val eventId = array.getOrNull(1)?.jsonPrimitive?.contentOrNull?.take(8) ?: "?"
                val accepted = array.getOrNull(2)?.jsonPrimitive?.booleanOrNull ?: false
                val msg = array.getOrNull(3)?.jsonPrimitive?.contentOrNull.orEmpty()
                if (accepted) {
                    logger.i("Relay $url accepted event $eventId… ${if (msg.isNotBlank()) "($msg)" else ""}".trim())
                } else {
                    logger.w("Relay $url rejected event $eventId…: $msg")
                }
            }
            "NOTICE" -> {
                val msg = array.getOrNull(1)?.jsonPrimitive?.contentOrNull.orEmpty()
                logger.w("Relay $url NOTICE: $msg")
            }
            "EVENT" -> {
                if (array.size < 3) return
                val subId = array[1].jsonPrimitive.content
                val eventJson = array[2].toString()
                val event = Event.fromJsonOrNull(eventJson) ?: return
                val spec = subscriptions[subId] ?: return
                runCatching { spec.onEvent(event) }
                    .onFailure { logger.e("Error handling event ${event.id.take(8)} on sub $subId", it) }
            }
        }
    }

    override suspend fun publish(event: Event, relays: Collection<String>): Int {
        ensureRelays(relays)
        val wire = buildJsonArray {
            add(JsonPrimitive("EVENT"))
            add(json.parseToJsonElement(event.toJson()))
        }.toString()
        var sent = 0
        for (raw in relays.distinct()) {
            val url = raw.trim().trimEnd('/')
            val session = awaitSession(url) ?: continue
            val ok = runCatching {
                sendLocks.computeIfAbsent(url) { Mutex() }.withLock {
                    session.send(Frame.Text(wire))
                }
            }.isSuccess
            if (ok) sent += 1
        }
        return sent
    }

    override suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        onEvent: suspend (Event) -> Unit,
    ) {
        val normalized = relays.map { it.trim().trimEnd('/') }.toSet()
        subscriptions[subscriptionId] = SubscriptionSpec(normalized, filters, onEvent)
        ensureRelays(normalized)
        for (url in normalized) {
            val session = sessions[url] ?: continue
            runCatching { sendReq(url, session, subscriptionId, filters) }
        }
    }

    private suspend fun sendReq(
        url: String,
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
        sendLocks.computeIfAbsent(url) { Mutex() }.withLock {
            session.send(Frame.Text(req))
        }
    }

    override suspend fun close() {
        relayLoops.values.forEach { it.cancel() }
        relayLoops.clear()
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        client.close()
    }
}
