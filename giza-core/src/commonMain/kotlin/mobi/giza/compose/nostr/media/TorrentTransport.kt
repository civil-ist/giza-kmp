package mobi.giza.compose.nostr.media

import ac.cinema.libtorrent.AddTorrentParams
import ac.cinema.libtorrent.Alert
import ac.cinema.libtorrent.AlertCategory
import ac.cinema.libtorrent.InfoHash
import ac.cinema.libtorrent.Session
import ac.cinema.libtorrent.SessionSettings
import ac.cinema.libtorrent.TorrentFlags
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Moves an attachment's ciphertext between devices. docs/p2p-media-webtorrent.md, D11.
 *
 * It is given ciphertext and returns ciphertext; it never sees a key. The files it reads and
 * writes are named by their ciphertext hash, in directories the caller owns.
 */
interface TorrentTransport {
    /**
     * Seeds [torrentFile] from [directory], which already holds the ciphertext under the torrent's
     * name. Returns the infohash, hex.
     */
    suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String> = emptyList()): String

    /**
     * Fetches the torrent [infoHashHex] into [directory], from peers and [webSeeds], and returns
     * once every piece has arrived and been checked. Suspends until then. Fails with
     * [TorrentTooLargeException] once the torrent's metadata says it is larger than [maxBytes],
     * and with [TorrentStoppedException] when [stop] ends it first: neither is a cancellation, so
     * a caller can tell a torrent that ended from a caller that was cancelled.
     */
    suspend fun fetch(infoHashHex: String, directory: String, webSeeds: List<String> = emptyList(), maxBytes: Long? = null)

    /** Stops seeding or fetching [infoHashHex], and deletes its files when [deleteFiles]. */
    suspend fun stop(infoHashHex: String, deleteFiles: Boolean)

    /** A snapshot of every torrent: the sender's peer count and the receiver's progress (D13). */
    suspend fun status(): List<TorrentProgress>

    suspend fun close()
}

data class TorrentProgress(
    val infoHashHex: String,
    val peers: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
    val seeding: Boolean,
)

/** A fetched torrent turned out larger than the caller takes, and was removed with its files. */
class TorrentTooLargeException(val infoHashHex: String, val bytes: Long, val maxBytes: Long) :
    IllegalStateException("torrent $infoHashHex is $bytes bytes, more than $maxBytes")

/** A fetch ended because the torrent was stopped. */
class TorrentStoppedException(val infoHashHex: String) : IllegalStateException("torrent $infoHashHex was stopped")

/**
 * [TorrentTransport] over libtorrent 2.1, through libtorrent-kmp. docs/p2p-media-webtorrent.md, D11.
 *
 * The session finds peers only through WebRTC, signalled by the [trackerUrl] that every torrent
 * names: the DHT, local peer discovery, UPnP and NAT-PMP are off. libtorrent is driven from one
 * coroutine that waits on its alert queue, and every other call is made from the IO dispatcher.
 *
 * libtorrent-kmp forbids closing the session while any other call on it is running, so every call
 * goes through [native]: [close] shuts that door, waits for the calls already through it, stops
 * the alert coroutine, fails every fetch still waiting, and only then closes the session.
 */
class LibtorrentTransport(
    private val trackerUrl: String,
    stunServer: String? = null,
    private val scope: CoroutineScope,
    /** Where libtorrent listens for TCP and uTP; empty listens nowhere (Phase 0, check 3). */
    listenInterfaces: String = "",
    /** Sees every alert libtorrent raises, for logging. Called on the alert coroutine. */
    private val onAlert: ((Alert) -> Unit)? = null,
    /** Floor for WebSocket tracker re-announce intervals so retries run inside fetch timeouts. */
    minWebsocketAnnounceIntervalSeconds: Int = DEFAULT_MIN_WEBSOCKET_ANNOUNCE_INTERVAL_SECONDS,
) : TorrentTransport {

    private val logger = Logger.withTag("LibtorrentTransport")

    private val session: Session = Session.open(
        SessionSettings.build {
            enableDht = false
            enableLsd = false
            enableUpnp = false
            enableNatPmp = false
            this.listenInterfaces = listenInterfaces
            alertMask = AlertCategory.Error or
                AlertCategory.Status or
                AlertCategory.Tracker or
                AlertCategory.Peer or
                AlertCategory.Storage
            stunServer?.let { setString("webtorrent_stun_server", it) }
            setInt("min_websocket_announce_interval", minWebsocketAnnounceIntervalSeconds)
        },
    )

    private val mutex = Mutex()
    private val adding = Mutex()

    /** The most a fetch takes of each torrent, by infohash, where it said. */
    private val caps = mutableMapOf<String, Long>()
    private val finished = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val alerts: Job = scope.launch(Dispatchers.IO) { pumpAlerts() }

    /** Calls on [session] under way, and whether [close] has shut the door on new ones. */
    private val gate = Mutex()
    private var closed = false
    private val inFlight = MutableStateFlow(0)

    /** Runs [block] on the session, on the IO dispatcher, unless the transport is closing. */
    private suspend fun <T> native(block: () -> T): T {
        gate.withLock {
            if (closed) throw TorrentStoppedException("session")
            inFlight.value += 1
        }
        try {
            return withContext(Dispatchers.IO) { block() }
        } finally {
            withContext(NonCancellable) { gate.withLock { inFlight.value -= 1 } }
        }
    }

    private suspend fun pumpAlerts() {
        // The pump's own job, not [scope]: close() cancels this coroutine and joins it, and the
        // scope outlives the transport.
        while (currentCoroutineContext().isActive) {
            session.waitForAlert(ALERT_WAIT_MILLIS)
            for (alert in session.popAlerts()) {
                onAlert?.invoke(alert)
                val infoHash = alert.torrentInfoHash?.v1?.toHexKey() ?: continue
                when (alert) {
                    // The size is known once the metadata arrives, and is checked again as the
                    // torrent finishes, since a small one can do both within one batch of alerts.
                    is Alert.MetadataReceived -> refuseIfTooLarge(infoHash)
                    is Alert.TorrentFinished -> if (!refuseIfTooLarge(infoHash)) {
                        mutex.withLock {
                            caps.remove(infoHash)
                            finished.remove(infoHash)
                        }?.complete(Unit)
                    }
                    is Alert.TorrentError -> mutex.withLock {
                        caps.remove(infoHash)
                        finished.remove(infoHash)
                    }
                        ?.completeExceptionally(IllegalStateException("torrent $infoHash failed: ${alert.error}"))
                    else -> Unit
                }
            }
        }
    }

    /**
     * When the fetch of [infoHash] has a ceiling and the torrent is larger, removes it with what
     * arrived of it and fails the fetch with [TorrentTooLargeException]. Whether it did.
     */
    private suspend fun refuseIfTooLarge(infoHash: String): Boolean {
        val cap = mutex.withLock { caps[infoHash] } ?: return false
        // On the alert coroutine, which close() joins before it closes the session.
        val size = session.findTorrent(InfoHash.fromHex(infoHash))?.use { it.status().totalWanted } ?: return false
        if (size <= cap) return false
        // Removed before the fetch hears of it, so whoever it wakes finds the torrent gone from
        // the session, not on its way out.
        session.findTorrent(InfoHash.fromHex(infoHash))?.use { session.removeTorrent(it, true) }
        mutex.withLock {
            caps.remove(infoHash)
            finished.remove(infoHash)
        }?.completeExceptionally(TorrentTooLargeException(infoHash, size, cap))
        return true
    }

    override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String =
        native {
            FileSystem.SYSTEM.createDirectories(directory.toPath())
            AddTorrentParams.fromTorrentBytes(torrentFile).use { params ->
                params.savePath = directory
                params.flags = TorrentFlags.Default
                params.addTracker(trackerUrl)
                webSeeds.forEach(params::addUrlSeed)
                val infoHash = requireNotNull(params.infoHash?.v1) { "not a v1 torrent" }.toHexKey()
                logger.i { "seed infoHash=${infoHash.take(8)} webSeeds=${webSeeds.size}" }
                session.addTorrent(params).close()
                infoHash
            }
        }

    override suspend fun fetch(infoHashHex: String, directory: String, webSeeds: List<String>, maxBytes: Long?) {
        val infoHash = requireNotNull(Torrents.hexToBytes(infoHashHex)) { "not hex: $infoHashHex" }
        // A torrent already here is not added twice. One this device already has whole -- its
        // own, or fetched before -- is done; one still arriving is awaited where it is.
        // One step, so two fetches of one torrent cannot both find it missing and both add it.
        val done = adding.withLock {
            val existing = native {
                session.findTorrent(InfoHash.fromHex(infoHashHex))?.use { it.status().isSeeding }
            }
            if (existing == true) {
                logger.i { "fetch infoHash=${infoHashHex.take(8)} already seeding in session" }
                return
            }
            val done = mutex.withLock {
                // Past [maxBytes], the torrent and whatever of it arrived go: the alert pump checks.
                if (maxBytes != null) caps[infoHashHex] = minOf(maxBytes, caps[infoHashHex] ?: maxBytes)
                finished.getOrPut(infoHashHex) { CompletableDeferred() }
            }
            if (existing == null) {
                logger.i { "fetch infoHash=${infoHashHex.take(8)} adding magnet webSeeds=${webSeeds.size}" }
                native {
                    FileSystem.SYSTEM.createDirectories(directory.toPath())
                    AddTorrentParams.fromMagnet(Torrents.magnetUri(infoHash)).use { params ->
                        params.savePath = directory
                        params.flags = TorrentFlags.Default
                        params.addTracker(trackerUrl)
                        webSeeds.forEach(params::addUrlSeed)
                        session.addTorrent(params).close()
                    }
                }
            } else {
                logger.i { "fetch infoHash=${infoHashHex.take(8)} awaiting existing in-flight torrent" }
            }
            done
        }
        done.await()
    }

    override suspend fun stop(infoHashHex: String, deleteFiles: Boolean) {
        mutex.withLock {
            caps.remove(infoHashHex)
            finished.remove(infoHashHex)
        }?.completeExceptionally(TorrentStoppedException(infoHashHex))
        native {
            session.findTorrent(InfoHash.fromHex(infoHashHex))?.use { session.removeTorrent(it, deleteFiles) }
        }
    }

    override suspend fun status(): List<TorrentProgress> = native {
        session.torrents().map { handle ->
            handle.use {
                val status = it.status()
                TorrentProgress(
                    infoHashHex = status.infoHash?.v1?.toHexKey().orEmpty(),
                    peers = status.numPeers,
                    bytesDone = status.totalWantedDone,
                    bytesTotal = status.totalWanted,
                    seeding = status.isSeeding,
                )
            }
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            val first = gate.withLock { if (closed) false else { closed = true; true } }
            if (!first) return@withContext
            inFlight.first { it == 0 }
            alerts.cancelAndJoin()
            // Nothing will finish a fetch now: each one waiting is told so, not left suspended.
            val waiting = mutex.withLock {
                caps.clear()
                finished.toMap().also { finished.clear() }
            }
            waiting.forEach { (infoHash, done) -> done.completeExceptionally(TorrentStoppedException(infoHash)) }
            withContext(Dispatchers.IO) { session.close() }
        }
    }

    private companion object {
        const val ALERT_WAIT_MILLIS = 250
        const val DEFAULT_MIN_WEBSOCKET_ANNOUNCE_INTERVAL_SECONDS = 5
    }
}
