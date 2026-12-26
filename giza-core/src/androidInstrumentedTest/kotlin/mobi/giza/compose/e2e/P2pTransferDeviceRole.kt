package mobi.giza.compose.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import mobi.giza.compose.nostr.media.MediaTransferEngine
import mobi.giza.compose.nostr.media.PeerSignalInbox
import mobi.giza.compose.nostr.media.PeerSignalWraps
import mobi.giza.compose.nostr.media.PeerSignals
import mobi.giza.compose.nostr.media.Torrents
import mobi.giza.compose.nostr.media.WrapPublisher
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * One side of a peer-to-peer file transfer on a real device: Phase 9 of
 * docs/p2p-media-webtorrent.md, short of the screens. The real [MediaTransferEngine], libtorrent
 * and its WebRTC run here; the offers and answers go as gift wraps through a Nostr relay.
 *
 * Skipped unless `P2pDeviceDriverJvmTest` launches it with a role, through `am instrument`:
 *
 * - `p2pRole=seed`: serve the file made from `p2pDataSeed` and `p2pSize` for `p2pSeconds`.
 * - `p2pRole=fetch`: fetch `p2pInfoHash` from the peer, and check it is that file.
 *
 * `p2pRelay` is the relay, `p2pSecret` this side's key and `p2pPeer` the other side's.
 */
@RunWith(AndroidJUnit4::class)
class P2pTransferDeviceRole {

    @Test
    fun run(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val role = args.getString("p2pRole")
        assumeTrue("launched by P2pDeviceDriverJvmTest only", role != null)
        val relayUrl = args.getString("p2pRelay")!!
        val me = KeyPair(privKey = args.getString("p2pSecret")!!.hexToByteArray())
        val myKey = me.pubKey.toHexKey()
        val peer = args.getString("p2pPeer")!!
        val file = Random(args.getString("p2pDataSeed")!!.toInt()).nextBytes(args.getString("p2pSize")!!.toInt())
        val torrent = Torrents.build(file, sha256(file))

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "p2p-$role").apply { deleteRecursively(); mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = SignalRelayClient(relayUrl, scope)
        val signer = NostrSignerInternal(me)
        relay.start(myKey) { wrap ->
            // What the peer offers to be reached at, for the log: its ICE candidates, one per line.
            scope.launch {
                PeerSignalWraps.open(wrap, signer)?.signal?.let { signal ->
                    val candidates = signal.sdp.lines().filter { "candidate" in it }
                    android.util.Log.i("GizaP2P", "${signal.type} from peer, kind ${wrap.kind}: ${candidates.joinToString(" | ")}")
                }
            }
            PeerSignalInbox.offerWrap(wrap)
        }
        val engine = MediaTransferEngine(
            signer = signer,
            publisher = WrapPublisher { wrap, _ -> relay.publish(wrap) },
            directory = directory.absolutePath,
            scope = scope,
        )
        engine.start()
        try {
            when (role) {
                "seed" -> {
                    File(directory, torrent.name).writeBytes(file)
                    engine.register(torrent.infoHashHex, chatRoomId = "device-harness", sender = myKey, members = listOf(myKey, peer))
                    engine.seed(torrent.bytes, directory.absolutePath, emptyList())
                    delay(args.getString("p2pSeconds")!!.toLong().seconds)
                }
                "fetch" -> {
                    val infoHash = args.getString("p2pInfoHash")!!
                    assertEquals(torrent.infoHashHex, infoHash, "the driver and this device made different files")
                    engine.register(infoHash, chatRoomId = "device-harness", sender = peer, members = listOf(peer, myKey))
                    try {
                        withTimeout(args.getString("p2pSeconds")!!.toLong().seconds) { engine.fetch(infoHash, directory.absolutePath, emptyList()) }
                    } catch (_: TimeoutCancellationException) {
                        fail("no transfer in ${args.getString("p2pSeconds")} s; ${relay.published} wraps sent, ${relay.received} received; ${engine.status()}")
                    }
                    val fetched = File(directory, torrent.name).readBytes()
                    assertEquals(sha256(file).toHexKey(), sha256(fetched).toHexKey(), "the file arrived, but not as it was sent")
                }
                else -> fail("no such role: $role")
            }
        } finally {
            engine.stop()
            scope.cancel()
        }
    }
}

/** The smallest Nostr client the transfer needs: publish a wrap, and hear the wraps addressed to this device. */
internal class SignalRelayClient(private val url: String, private val scope: CoroutineScope) {
    // CIO rather than the platform's OkHttp: the app's network security policy refuses
    // cleartext, rightly, and this relay is plain ws on loopback through `adb reverse`.
    private val http = HttpClient(CIO) { install(WebSockets) }
    private val outgoing = Channel<String>(Channel.UNLIMITED)
    private val oks = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    @Volatile var published = 0
    @Volatile var received = 0

    fun start(publicKey: String, onWrap: (Event) -> Unit) {
        scope.launch {
            http.webSocket(url) {
                send(Frame.Text("""["REQ","p2p",{"kinds":[${PeerSignals.WRAP_KIND},1059],"#p":["$publicKey"]}]"""))
                launch { for (message in this@SignalRelayClient.outgoing) send(Frame.Text(message)) }
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val message = Json.parseToJsonElement(frame.readText()) as? JsonArray ?: continue
                    when (message.getOrNull(0)?.jsonPrimitive?.content) {
                        "EVENT" -> {
                            received++
                            onWrap(Event.fromJson(message[2].toString()))
                        }
                        "OK" -> oks.remove(message[1].jsonPrimitive.content)?.complete(message[2].jsonPrimitive.boolean)
                    }
                }
            }
        }
    }

    suspend fun publish(event: Event): Boolean {
        val ok = CompletableDeferred<Boolean>()
        oks[event.id] = ok
        outgoing.send("""["EVENT",${event.toJson()}]""")
        published++
        return withTimeoutOrNull(10.seconds) { ok.await() } ?: false
    }
}
