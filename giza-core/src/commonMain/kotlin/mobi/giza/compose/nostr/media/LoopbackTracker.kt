package mobi.giza.compose.nostr.media

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Where the loopback tracker sends what this device's libtorrent says, and where it learns what
 * other devices said. docs/p2p-media-webtorrent.md, D4: over Nostr, as ephemeral gift wraps.
 */
interface PeerSignalRelay {
    /**
     * Send an offer this device's libtorrent made for a torrent to someone who may have it. False
     * when nobody is left to ask, which drops the offer; libtorrent makes new ones at its next
     * announce.
     */
    suspend fun sendOffer(signal: PeerSignal): Boolean

    /** Send this device's answer back to the device whose offer it answers. */
    suspend fun sendAnswer(signal: PeerSignal, toPeerIdHex: String)
}

/** Hands a peer's signal to libtorrent. True when it got there. */
fun interface SignalDelivery {
    suspend fun deliver(signal: PeerSignal): Boolean
}

/**
 * A WebTorrent tracker that only this device's libtorrent talks to. docs/p2p-media-webtorrent.md, D4.
 *
 * libtorrent 2.1 finds WebRTC peers only through WebSocket trackers, and has no public call for
 * handing it an offer or an answer. So every torrent Giza adds names this tracker, and this
 * tracker passes libtorrent's offers and answers to a [PeerSignalRelay] and hands back what other
 * devices sent. It speaks exactly the JSON libtorrent's `websocket_tracker_connection` writes and
 * parses: binary ids as latin-1 strings, offers inside an announce, an answer as an announce
 * naming `to_peer_id`.
 *
 * It listens on 127.0.0.1 only, on a random port, under `/announce/<random>`: the `/announce`
 * prefix is what libtorrent's `ssrf_mitigation` asks of a tracker on loopback, and the random
 * part keeps another process on the device from reaching it by guessing the port.
 */
class LoopbackTracker(
    private val relay: PeerSignalRelay,
    /** How often libtorrent announces, and so makes new offers for a torrent nobody answered. */
    private val announceIntervalSeconds: Int = DEFAULT_ANNOUNCE_INTERVAL_SECONDS,
) : SignalDelivery {
    private val logger = Logger.withTag("LoopbackTracker")
    private val secret = Random.nextBytes(16).toHexKey()
    private val path = "/announce/$secret"
    private val mutex = Mutex()

    /** The connection that announced each torrent, by infohash hex. */
    private val announcers = mutableMapOf<String, DefaultWebSocketServerSession>()

    private var server: EmbeddedServer<*, *>? = null
    private var dispatchJob: CompletableJob? = null
    private var dispatchScope: CoroutineScope? = null

    /** The URL to add to every torrent, once [start] has bound it. */
    var url: String? = null
        private set

    suspend fun start(): String {
        url?.let { return it }
        val started = embeddedServer(CIO, host = LOOPBACK, port = 0) {
            // Only libtorrent talks here, behind a secret path, but nothing it sends is large: an
            // announce with an SDP offer or two.
            install(WebSockets) { maxFrameSize = MAX_FRAME_BYTES }
            routing {
                webSocket(path) { serve(this) }
            }
        }.startSuspend(wait = false)
        val port = started.engine.resolvedConnectors().first().port
        val job = SupervisorJob()
        dispatchJob = job
        dispatchScope = CoroutineScope(job + Dispatchers.IO)
        server = started
        return "ws://$LOOPBACK:$port$path".also { url = it }
    }

    suspend fun stop() {
        server?.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
        server = null
        url = null
        val job = dispatchJob
        dispatchJob = null
        dispatchScope = null
        job?.cancelAndJoin()
        mutex.withLock { announcers.clear() }
    }

    /**
     * Hands another device's offer or answer to this device's libtorrent, on the connection that
     * announced the torrent. False when no connection here announced it: an offer for a torrent
     * this device does not have, which is dropped (Phase 4).
     */
    override suspend fun deliver(signal: PeerSignal): Boolean {
        val ih = signal.infoHashHex.take(8)
        val oid = signal.offerIdHex.take(8)
        val session = mutex.withLock { announcers[signal.infoHashHex] }
        if (session == null) {
            logger.w { "deliver[${signal.type}/$ih/$oid] missed: no active announcer session" }
            return false
        }
        val message = buildJsonObject {
            put("action", "announce")
            put("info_hash", latin1(signal.infoHashHex))
            put("offer_id", latin1(signal.offerIdHex))
            put("peer_id", latin1(signal.peerIdHex))
            val key = if (signal.type == PeerSignal.Type.OFFER) "offer" else "answer"
            putJsonObject(key) {
                put("type", key)
                put("sdp", signal.sdp)
            }
        }
        return runCatching { session.send(Frame.Text(message.toString())) }
            .onFailure { logger.w(throwable = it) { "deliver[${signal.type}/$ih/$oid] session.send failed" } }
            .isSuccess
    }

    private suspend fun serve(session: DefaultWebSocketServerSession) {
        logger.i { "libtorrent websocket connected" }
        try {
            for (frame in session.incoming) {
                if (frame !is Frame.Text) continue
                val message = runCatching { json.parseToJsonElement(frame.readText()).jsonObject }.getOrNull() ?: continue
                handle(session, message)
            }
        } finally {
            logger.i { "libtorrent websocket closed" }
            mutex.withLock { announcers.entries.removeAll { it.value === session } }
        }
    }

    private suspend fun handle(session: DefaultWebSocketServerSession, message: JsonObject) {
        if (message.string("action") != "announce") return
        val infoHash = message.string("info_hash")?.let(::hexOfLatin1) ?: return
        if (infoHash.length != Torrents.INFO_HASH_LENGTH * 2) return
        val peerId = message.string("peer_id")?.let(::hexOfLatin1) ?: return
        val ih = infoHash.take(8)

        val answer = message["answer"] as? JsonObject
        if (answer != null) {
            val offerId = message.string("offer_id")?.let(::hexOfLatin1) ?: return
            val toPeerId = message.string("to_peer_id")?.let(::hexOfLatin1) ?: return
            val sdp = answer.string("sdp") ?: return
            val signal = PeerSignal(PeerSignal.Type.ANSWER, infoHash, offerId, peerId, sdp)
            if (signal.isValid()) {
                dispatchScope?.launch {
                    runCatching { relay.sendAnswer(signal, toPeerId) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            logger.w(throwable = e) { "sendAnswer failed [$ih/${offerId.take(8)}]" }
                        }
                }
            } else {
                logger.w { "tracker rx invalid ANSWER[$ih/${offerId.take(8)}]" }
            }
            return
        }

        val event = message.string("event")
        if (event == "stopped") {
            logger.d { "tracker rx announce[$ih] event=stopped" }
            mutex.withLock { if (announcers[infoHash] === session) announcers.remove(infoHash) }
            return
        }
        mutex.withLock { announcers[infoHash] = session }

        val reply = buildJsonObject {
            put("action", "announce")
            put("info_hash", latin1(infoHash))
            put("interval", announceIntervalSeconds)
            put("min_interval", announceIntervalSeconds / 2)
            put("complete", 0)
            put("incomplete", 0)
        }
        session.send(Frame.Text(reply.toString()))

        val isSeeding = message.string("left") == "0"
        val offers = (message["offers"] as? JsonArray).orEmpty()
        logger.d {
            "tracker rx announce[$ih] event=$event left=${message.string("left")} offers=${offers.size} seeding=$isSeeding"
        }
        if (isSeeding || offers.isEmpty()) return

        val validOffers = offers.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null
            val offerId = entry.string("offer_id")?.let(::hexOfLatin1) ?: return@mapNotNull null
            val sdp = (entry["offer"] as? JsonObject)?.string("sdp") ?: return@mapNotNull null
            PeerSignal(PeerSignal.Type.OFFER, infoHash, offerId, peerId, sdp).takeIf { it.isValid() }
        }
        if (validOffers.isNotEmpty()) {
            dispatchScope?.launch {
                for (signal in validOffers) {
                    runCatching { relay.sendOffer(signal) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            logger.w(throwable = e) { "sendOffer failed [$ih/${signal.offerIdHex.take(8)}]" }
                        }
                }
            }
        }
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_ANNOUNCE_INTERVAL_SECONDS = 20

        /** The largest frame the tracker takes: an announce with its offers is a few KiB. */
        const val MAX_FRAME_BYTES = 256L * 1024

        private val json = Json { ignoreUnknownKeys = true }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        /** The WebTorrent tracker protocol's binary ids: each byte one latin-1 character. */
        internal fun hexOfLatin1(value: String): String? {
            if (value.any { it.code > 0xff }) return null
            return ByteArray(value.length) { value[it].code.toByte() }.toHexKey()
        }

        internal fun latin1(hex: String): String {
            val bytes = requireNotNull(Torrents.hexToBytes(hex)) { "not hex: $hex" }
            return CharArray(bytes.size) { (bytes[it].toInt() and 0xff).toChar() }.concatToString()
        }
    }
}
