package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.utils.TimeUtils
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        signer: NostrSigner? = null,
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

    private data class RelayKey(
        val url: String,
        val authPubkey: String,
    )

    private data class PublishAck(
        val accepted: Boolean,
        val message: String,
    )

    private data class SubscriptionSpec(
        val relays: Set<String>,
        val filters: List<BridgeSubscriptionFilter>,
        val authPubkey: String,
        val onEvent: suspend (Event) -> Unit,
    )

    private class SubscriptionDispatcher(
        val channel: Channel<Event>,
        val job: Job,
    )

    private val sessions = ConcurrentHashMap<RelayKey, DefaultClientWebSocketSession>()
    private val signersByKey = ConcurrentHashMap<RelayKey, NostrSigner>()
    private val readySignals = ConcurrentHashMap<RelayKey, CompletableDeferred<Boolean>>()
    private val authCompletedSignals = ConcurrentHashMap<RelayKey, CompletableDeferred<Boolean>>()
    private val latestChallenges = ConcurrentHashMap<RelayKey, String>()
    private val relayLoops = ConcurrentHashMap<RelayKey, Job>()
    private val subscriptions = ConcurrentHashMap<String, SubscriptionSpec>()
    private val subscriptionDispatchers = ConcurrentHashMap<String, SubscriptionDispatcher>()
    private val sendLocks = ConcurrentHashMap<RelayKey, Mutex>()
    private val pendingAuthEvents = ConcurrentHashMap<String, RelayKey>()
    private val pendingPublishAcks = ConcurrentHashMap<Pair<RelayKey, String>, CompletableDeferred<PublishAck>>()

    override fun connectedRelayCount(): Int = sessions.keys.map { it.url }.distinct().size

    override suspend fun ensureRelays(relays: Collection<String>) {
        ensureRelaysFor(relays, signer = null)
    }

    private fun ensureRelaysFor(relays: Collection<String>, signer: NostrSigner?) {
        val authPub = signer?.pubKey?.lowercase().orEmpty()
        for (raw in relays) {
            val url = raw.trim().trimEnd('/')
            if (!url.startsWith("wss://") && !url.startsWith("ws://")) continue
            val key = RelayKey(url, authPub)
            if (signer != null) {
                signersByKey[key] = signer
            }
            readySignals.computeIfAbsent(key) { CompletableDeferred() }
            relayLoops.computeIfAbsent(key) {
                scope.launch { maintainRelay(key) }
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

    private suspend fun maintainRelay(key: RelayKey) {
        var backoffMs = 1_000L
        while (scope.isActive) {
            try {
                val session = client.webSocketSession(key.url)
                authCompletedSignals[key] = CompletableDeferred()
                latestChallenges.remove(key)
                sessions[key] = session
                readySignals.computeIfAbsent(key) { CompletableDeferred() }.complete(true)
                backoffMs = 1_000L
                val authLabel = if (key.authPubkey.isNotEmpty()) " (auth=${key.authPubkey.take(8)}…)" else ""
                logger.i("Connected to relay ${key.url}$authLabel")
                resubscribeRelay(key, session)
                for (frame in session.incoming) {
                    if (frame is Frame.Text) {
                        handleRelayMessage(key, session, frame.readText())
                    }
                }
            } catch (e: Exception) {
                logger.w("Relay ${key.url} disconnected: ${e.message}")
            } finally {
                sessions.remove(key)
                readySignals[key] = CompletableDeferred()
                authCompletedSignals.remove(key)?.complete(false)
                latestChallenges.remove(key)
                pendingAuthEvents.entries.removeIf { it.value == key }
                val disconnectedAck = PublishAck(accepted = false, message = "disconnected")
                pendingPublishAcks.entries.removeIf { entry ->
                    if (entry.key.first == key) {
                        entry.value.complete(disconnectedAck)
                        true
                    } else {
                        false
                    }
                }
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun resubscribeRelay(key: RelayKey, session: DefaultClientWebSocketSession) {
        subscriptions.forEach { (subId, spec) ->
            if (key.url in spec.relays && key.authPubkey == spec.authPubkey) {
                sendReq(key, session, subId, spec.filters)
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

    private fun ensureDispatcher(subId: String): SubscriptionDispatcher =
        subscriptionDispatchers.computeIfAbsent(subId) {
            val channel = Channel<Event>(capacity = SUBSCRIPTION_QUEUE_CAPACITY)
            val job = scope.launch {
                for (event in channel) {
                    val spec = subscriptions[subId] ?: continue
                    runCatching { spec.onEvent(event) }
                        .onFailure { logger.e("Error handling event ${event.id.take(8)} on sub $subId", it) }
                }
            }
            SubscriptionDispatcher(channel, job)
        }

    private suspend fun handleRelayMessage(key: RelayKey, session: DefaultClientWebSocketSession, raw: String) {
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
                pendingPublishAcks.remove(key to fullId)?.complete(PublishAck(accepted, msg))
                if (accepted) {
                    logger.i("Relay ${key.url} accepted event $eventId… ${if (msg.isNotBlank()) "($msg)" else ""}".trim())
                } else {
                    logger.w("Relay ${key.url} rejected event $eventId…: $msg")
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

            "EVENT" -> {
                if (array.size < 3) return
                val subId = array[1].jsonPrimitive.content
                val eventJson = array[2].toString()
                val event = Event.fromJsonOrNull(eventJson) ?: return
                if (subscriptions[subId] == null) return
                val dispatcher = ensureDispatcher(subId)
                if (dispatcher.channel.trySend(event).isFailure) {
                    logger.w("Dropped event ${event.id.take(8)}… on saturated sub $subId to keep relay receive loop live")
                }
            }
        }
    }

    private suspend fun sendEventAndAwaitOk(
        key: RelayKey,
        session: DefaultClientWebSocketSession,
        eventId: String,
        wire: String,
    ): PublishAck {
        val ackDeferred = CompletableDeferred<PublishAck>()
        val ackKey = key to eventId
        pendingPublishAcks[ackKey]?.complete(PublishAck(false, "superseded"))
        pendingPublishAcks[ackKey] = ackDeferred
        val sent = runCatching {
            sendLocks.computeIfAbsent(key) { Mutex() }.withLock {
                session.send(Frame.Text(wire))
            }
        }.isSuccess
        if (!sent) {
            pendingPublishAcks.remove(ackKey, ackDeferred)
            return PublishAck(false, "send-failed")
        }
        val ack = withTimeoutOrNull(PUBLISH_OK_TIMEOUT_MS) { ackDeferred.await() }
        if (ack == null) {
            pendingPublishAcks.remove(ackKey, ackDeferred)
            return PublishAck(false, "ok-timeout")
        }
        return ack
    }

    private fun isAcceptedAck(ack: PublishAck): Boolean =
        ack.accepted || ack.message.startsWith("duplicate:", ignoreCase = true)

    override suspend fun publish(
        event: Event,
        relays: Collection<String>,
        signer: NostrSigner?,
    ): Int {
        val wire = buildJsonArray {
            add(JsonPrimitive("EVENT"))
            add(json.parseToJsonElement(event.toJson()))
        }.toString()
        val authPub = signer?.pubKey?.lowercase().orEmpty()
        var acceptedCount = 0
        for (raw in relays.distinct()) {
            val url = raw.trim().trimEnd('/')
            if (!url.startsWith("wss://") && !url.startsWith("ws://")) continue
            val key = RelayKey(url, authPub)
            val session = awaitSessionForKey(key, signer) ?: continue
            var ack = sendEventAndAwaitOk(key, session, event.id, wire)
            if (!isAcceptedAck(ack) && signer != null && ack.message.contains("auth-required", ignoreCase = true)) {
                val authSignal = authCompletedSignals.computeIfAbsent(key) { CompletableDeferred() }
                if (!authSignal.isCompleted) {
                    latestChallenges[key]?.let { challenge ->
                        sendAuthForChallenge(key, session, challenge)
                    }
                }
                val authed = withTimeoutOrNull(AUTH_WAIT_TIMEOUT_MS) { authSignal.await() } == true
                if (authed) {
                    val liveSession = sessions[key] ?: session
                    ack = sendEventAndAwaitOk(key, liveSession, event.id, wire)
                }
            }
            if (isAcceptedAck(ack)) {
                acceptedCount += 1
            } else {
                logger.w("Publish of ${event.id.take(8)}… to $url failed: ${ack.message}")
            }
        }
        return acceptedCount
    }

    override suspend fun updateSubscription(
        subscriptionId: String,
        relays: Collection<String>,
        filters: List<BridgeSubscriptionFilter>,
        signer: NostrSigner?,
        onEvent: suspend (Event) -> Unit,
    ) {
        val normalized = relays.map { it.trim().trimEnd('/') }.toSet()
        val authPub = signer?.pubKey?.lowercase().orEmpty()
        subscriptions[subscriptionId] = SubscriptionSpec(normalized, filters, authPub, onEvent)
        ensureDispatcher(subscriptionId)
        ensureRelaysFor(normalized, signer = signer)
        for (url in normalized) {
            val key = RelayKey(url, authPub)
            val session = sessions[key] ?: continue
            runCatching { sendReq(key, session, subscriptionId, filters) }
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

    override suspend fun close() {
        relayLoops.values.forEach { it.cancel() }
        relayLoops.clear()
        subscriptionDispatchers.values.forEach {
            it.channel.close()
            it.job.cancel()
        }
        subscriptionDispatchers.clear()
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        client.close()
    }

    companion object {
        private const val NIP42_AUTH_KIND = 22242
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val PUBLISH_OK_TIMEOUT_MS = 10_000L
        private const val AUTH_WAIT_TIMEOUT_MS = 5_000L
        private const val SUBSCRIPTION_QUEUE_CAPACITY = 512
    }
}
