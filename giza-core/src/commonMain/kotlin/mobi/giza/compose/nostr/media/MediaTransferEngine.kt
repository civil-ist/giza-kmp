package mobi.giza.compose.nostr.media

import ac.cinema.libtorrent.Alert
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.dao.TorrentCleanupDao
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What sending needs of the engine: register who may talk about a torrent, and seed it. */
interface TorrentSeeder {
    /** Remembers that [infoHashHex] came from [sender] in [chatRoomId], with [members] (D4). */
    suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>)

    /** Seeds [torrentFile] from [directory], which holds its ciphertext. Returns the infohash. */
    suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String

    /** Stops seeding [infoHashHex], when what it was for came to nothing. */
    suspend fun unseed(infoHashHex: String) {}
}

/**
 * One identity's file transfers: its libtorrent session, the loopback tracker the session
 * announces to, the relay that carries the tracker's offers and answers over Nostr, and the
 * router that says who they go to. docs/p2p-media-webtorrent.md, D4 and D11.
 *
 * [start] binds the tracker and opens the session, and drains [PeerSignalInbox] into the relay;
 * [stop] undoes both. Torrents live under [directory], each file named by its ciphertext hash.
 */
class MediaTransferEngine(
    signer: NostrSigner,
    publisher: WrapPublisher,
    val directory: String,
    private val scope: CoroutineScope,
    private val stunServer: String? = null,
    private val now: () -> Long = { kotlin.time.Clock.System.now().epochSeconds },
    /** A chat's members as they are now, for the relay to check each signal against. */
    currentMembers: suspend (chatRoomId: String) -> Set<HexKey>? = { null },
    /** What this engine may be running, kept until each is stopped; null records nothing. */
    torrents: TorrentCleanupDao? = null,
) : TorrentSeeder {

    private val logger = Logger.withTag("MediaTransferEngine")
    private val ledger = TorrentLedger(torrents) { kotlin.time.Instant.fromEpochSeconds(now()) }

    /** Whose engine this is: only signals opened for it are answered. */
    private val me: HexKey = signer.pubKey

    private val router = PeerSignalRouter()
    private val relay = NostrPeerSignalRelay(signer, router, publisher, now, currentMembers)
    private val tracker = LoopbackTracker(relay)
    private val mutex = Mutex()
    private var transport: LibtorrentTransport? = null
    private var inbox: Job? = null

    suspend fun start() = mutex.withLock {
        if (transport != null) return@withLock
        relay.tracker = tracker
        val url = tracker.start()
        logger.i { "Starting engine for me=${me.take(8)} stun=${stunServer != null}" }
        transport = LibtorrentTransport(
            trackerUrl = url,
            stunServer = stunServer,
            scope = scope,
            listenInterfaces = LOOPBACK_ONLY,
            onAlert = ::logAlert,
        )
        inbox = scope.launch { PeerSignalInbox.forwardTo(relay, recipient = me) }
    }

    private fun logAlert(alert: Alert) {
        val ih = alert.torrentInfoHash?.v1?.toHexKey()?.take(8) ?: "-"
        when (alert) {
            is Alert.ErrorAlert -> {
                if (alert !is Alert.TorrentAdded || !alert.succeeded) {
                    logger.w { "alert[$ih] ${alert.what}: errorCode=${alert.errorCode} error=${alert.error}" }
                }
            }
            is Alert.TrackerWarning -> logger.w { "alert[$ih] ${alert.what}: ${alert.message}" }
            is Alert.MetadataReceived,
            is Alert.TorrentFinished,
            is Alert.PeerConnect,
            is Alert.PeerDisconnected -> logger.d { "alert[$ih] ${alert.what}" }
            else -> Unit
        }
    }

    suspend fun stop() = mutex.withLock {
        inbox?.cancelAndJoin()
        inbox = null
        transport?.close()
        transport = null
        tracker.stop()
        ledger.allStopped()
    }

    override suspend fun register(infoHashHex: String, chatRoomId: String, sender: HexKey, members: Collection<HexKey>) {
        relay.register(infoHashHex, chatRoomId, sender, members)
    }

    override suspend fun seed(torrentFile: ByteArray, directory: String, webSeeds: List<String>): String {
        val infoHash = requireTransport().seed(torrentFile, directory, webSeeds)
        // Added a moment ago; a process that dies in between takes the torrent with it.
        try {
            ledger.started(infoHash)
        } catch (e: Throwable) {
            withContext(NonCancellable) { runCatching { stopTorrent(infoHash, deleteFiles = false) } }
            throw e
        }
        return infoHash
    }

    suspend fun fetch(infoHashHex: String, directory: String, webSeeds: List<String>, maxBytes: Long? = null) {
        val transport = requireTransport()
        ledger.started(infoHashHex)
        transport.fetch(infoHashHex, directory, webSeeds, maxBytes)
    }

    override suspend fun unseed(infoHashHex: String) = stopTorrent(infoHashHex, deleteFiles = false)

    /** Stops [infoHashHex]; the ledger forgets it only once that worked. */
    suspend fun stopTorrent(infoHashHex: String, deleteFiles: Boolean, preserveRetryProgress: Boolean = false) {
        ledger.stopping(infoHashHex) { transport?.stop(infoHashHex, deleteFiles) }
        relay.forget(infoHashHex, preserveProgress = preserveRetryProgress)
    }

    suspend fun status(): List<TorrentProgress> = transport?.status().orEmpty()

    private suspend fun requireTransport(): LibtorrentTransport =
        mutex.withLock { transport } ?: error("the media transfer engine is not started")

    companion object {
        /** libtorrent announces once per listen socket, so it needs one; on loopback it serves no other device (D11). */
        const val LOOPBACK_ONLY = "127.0.0.1:0"
    }
}
