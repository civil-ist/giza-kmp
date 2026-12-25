package mobi.giza.compose.nostr.media

import com.vitorpamplona.crypto.sha2.sha256
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.server.NostrServer
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.store.sqlite.EventStore
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue

/**
 * Phase 9 of docs/p2p-media-webtorrent.md, short of the screens: a file crosses between this
 * machine and Android devices, and between two devices, over WebRTC, signalled over Nostr.
 *
 * Off unless `GIZA_P2P_DEVICES` names the devices, by adb serial, with the debug app and its
 * instrumentation installed on each. This machine runs a real Nostr relay, quartz's
 * [NostrServer] behind a WebSocket, which the devices reach through `adb reverse`, so nothing is
 * published anywhere else. Each device plays `P2pTransferDeviceRole`. What is real: libtorrent and
 * its WebRTC on each device, ICE through each device's own network, the STUN server libtorrent
 * asks, and gift-wrapped offers and answers through a relay that forwards ephemeral events and
 * stores the rest. What is not: Giza's own relay pool, its DM relays, and the screens.
 *
 * ```
 * GIZA_P2P_DEVICES=emulator-5554,emulator-5556 ./gradlew :composeApp:jvmTest --tests '*P2pDeviceDriverJvmTest'
 * ```
 */
class P2pDeviceDriverJvmTest {

    private val devices = System.getenv("GIZA_P2P_DEVICES")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    private val adb = System.getenv("ANDROID_HOME")?.let { "$it/platform-tools/adb" } ?: "adb"
    private val testPackage = System.getenv("GIZA_P2P_TEST_PACKAGE") ?: "mobi.giza.android.debug.test"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val directory: File = Files.createTempDirectory("giza-p2p-devices").toFile()

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    /** A Nostr relay on loopback, and a session on it for this machine's own peer. */
    private class Relay(val port: Int, val server: NostrServer, val stop: () -> Unit)

    private fun startRelay(): Relay {
        val nostr = NostrServer(EventStore(dbName = null))
        val http = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                webSocket("/") {
                    val session = nostr.connect { frame -> outgoing.trySend(Frame.Text(frame)) }
                    try {
                        for (frame in incoming) if (frame is Frame.Text) session.receive(frame.readText())
                    } finally {
                        session.close()
                    }
                }
            }
        }.start(wait = false)
        val port = runBlocking { http.engine.resolvedConnectors().first().port }
        return Relay(port, nostr) {
            http.stop(500, 1_000)
            nostr.close()
        }
    }

    /** This machine's peer: a real engine, its wraps through [relay]'s own session. */
    private suspend fun hostEngine(relay: Relay, key: KeyPair, dir: File): MediaTransferEngine {
        val session = relay.server.connect { frame ->
            val message = Json.parseToJsonElement(frame) as? JsonArray ?: return@connect
            if (message.getOrNull(0)?.jsonPrimitive?.content == "EVENT") PeerSignalInbox.offerWrap(Event.fromJson(message[2].toString()))
        }
        session.receive("""["REQ","host",{"kinds":[${PeerSignals.WRAP_KIND},1059],"#p":["${key.pubKey.toHexKey()}"]}]""")
        return MediaTransferEngine(
            signer = NostrSignerInternal(key),
            publisher = WrapPublisher { wrap, _ ->
                session.receive("""["EVENT",${wrap.toJson()}]""")
                true
            },
            directory = dir.absolutePath,
            scope = scope,
        ).also { it.start() }
    }

    private fun adb(serial: String, vararg args: String): String {
        val process = ProcessBuilder(listOf(adb, "-s", serial) + args).redirectErrorStream(true).start()
        process.waitFor(10, TimeUnit.MINUTES)
        return process.inputStream.bufferedReader().readText()
    }

    /** `am instrument` of the device role, its arguments as `-e` pairs. */
    private fun instrument(serial: String, arguments: Map<String, String>): Process {
        // Android 17 (API 37+) enforces ACCESS_LOCAL_NETWORK for LAN WebRTC ICE checks.
        runCatching {
            adb(serial, "shell", "pm", "grant", testPackage.removeSuffix(".test"), "android.permission.ACCESS_LOCAL_NETWORK")
        }
        val extras = arguments.flatMap { (k, v) -> listOf("-e", k, v) }
        return ProcessBuilder(
            listOf(adb, "-s", serial, "shell", "am", "instrument", "-w", "-r") + extras +
                listOf("-e", "class", "mobi.giza.compose.e2e.P2pTransferDeviceRole", "$testPackage/androidx.test.runner.AndroidJUnitRunner"),
        ).redirectErrorStream(true).start()
    }

    private fun Process.result(): String {
        waitFor(10, TimeUnit.MINUTES)
        return inputStream.bufferedReader().readText()
    }

    private fun passed(output: String) = "OK (1 test)" in output

    private val size = 2_000_000

    @Test
    fun `this machine seeds, and a device fetches`(): Unit = runBlocking {
        assumeTrue("GIZA_P2P_DEVICES names no device", devices.isNotEmpty())
        val relay = startRelay()
        try {
            val host = KeyPair()
            val device = KeyPair()
            val dataSeed = 41
            val file = Random(dataSeed).nextBytes(size)
            val torrent = Torrents.build(file, sha256(file))
            val dir = File(directory, "host").apply { mkdirs() }
            File(dir, torrent.name).writeBytes(file)

            val engine = hostEngine(relay, host, dir)
            engine.register(torrent.infoHashHex, chatRoomId = "device-harness", sender = host.pubKey.toHexKey(), members = listOf(host.pubKey.toHexKey(), device.pubKey.toHexKey()))
            engine.seed(torrent.bytes, dir.absolutePath, emptyList())

            adb(devices[0], "reverse", "tcp:${relay.port}", "tcp:${relay.port}")
            val started = System.currentTimeMillis()
            val output = instrument(
                devices[0],
                mapOf(
                    "p2pRole" to "fetch", "p2pRelay" to "ws://127.0.0.1:${relay.port}/",
                    "p2pSecret" to device.privKey!!.toHexKey(), "p2pPeer" to host.pubKey.toHexKey(),
                    "p2pDataSeed" to dataSeed.toString(), "p2pSize" to size.toString(),
                    "p2pInfoHash" to torrent.infoHashHex, "p2pSeconds" to "120",
                ),
            ).result()
            println("P2P host -> ${devices[0]}: ${(System.currentTimeMillis() - started) / 1000} s; host ${engine.status()}\n$output")
            engine.stop()
            assertTrue(passed(output), output)
        } finally {
            relay.stop()
        }
    }

    @Test
    fun `a device seeds, and this machine fetches`(): Unit = runBlocking {
        assumeTrue("GIZA_P2P_DEVICES names no device", devices.isNotEmpty())
        val relay = startRelay()
        try {
            val device = KeyPair()
            val host = KeyPair()
            val dataSeed = 43
            val file = Random(dataSeed).nextBytes(size)
            val torrent = Torrents.build(file, sha256(file))
            val dir = File(directory, "host-fetch")

            adb(devices[0], "reverse", "tcp:${relay.port}", "tcp:${relay.port}")
            val seeding = instrument(
                devices[0],
                mapOf(
                    "p2pRole" to "seed", "p2pRelay" to "ws://127.0.0.1:${relay.port}/",
                    "p2pSecret" to device.privKey!!.toHexKey(), "p2pPeer" to host.pubKey.toHexKey(),
                    "p2pDataSeed" to dataSeed.toString(), "p2pSize" to size.toString(),
                    "p2pSeconds" to "150",
                ),
            )
            val engine = hostEngine(relay, host, dir)
            try {
                // Give instrumentation process time to start seeding before host announces.
                delay(10.seconds)
                val started = System.currentTimeMillis()
                engine.register(
                    torrent.infoHashHex,
                    chatRoomId = "device-harness",
                    sender = device.pubKey.toHexKey(),
                    members = listOf(device.pubKey.toHexKey(), host.pubKey.toHexKey()),
                )
                withTimeout(120.seconds) {
                    engine.fetch(torrent.infoHashHex, dir.absolutePath, emptyList())
                }
                val elapsed = (System.currentTimeMillis() - started) / 1000
                println("P2P ${devices[0]} -> host: $elapsed s; host ${engine.status()}")
                assertContentEquals(file, File(dir, torrent.name).readBytes())
            } finally {
                engine.stop()
                seeding.destroy()
            }
        } finally {
            relay.stop()
        }
    }

    @Test
    fun `one device seeds, and another fetches`(): Unit = runBlocking {
        assumeTrue("GIZA_P2P_DEVICES names fewer than two devices", devices.size >= 2)
        val relay = startRelay()
        try {
            val seeder = KeyPair()
            val fetcher = KeyPair()
            val dataSeed = 42
            val file = Random(dataSeed).nextBytes(size)
            val torrent = Torrents.build(file, sha256(file))
            devices.take(2).forEach { adb(it, "reverse", "tcp:${relay.port}", "tcp:${relay.port}") }
            val common = mapOf(
                "p2pRelay" to "ws://127.0.0.1:${relay.port}/",
                "p2pDataSeed" to dataSeed.toString(), "p2pSize" to size.toString(),
            )

            val seeding = instrument(
                devices[0],
                common + mapOf("p2pRole" to "seed", "p2pSecret" to seeder.privKey!!.toHexKey(), "p2pPeer" to fetcher.pubKey.toHexKey(), "p2pSeconds" to "200"),
            )
            Thread.sleep(15_000)
            val started = System.currentTimeMillis()
            val output = instrument(
                devices[1],
                common + mapOf(
                    "p2pRole" to "fetch", "p2pSecret" to fetcher.privKey!!.toHexKey(), "p2pPeer" to seeder.pubKey.toHexKey(),
                    "p2pInfoHash" to torrent.infoHashHex, "p2pSeconds" to "150",
                ),
            ).result()
            println("P2P ${devices[0]} -> ${devices[1]}: ${(System.currentTimeMillis() - started) / 1000} s\n$output")
            seeding.destroy()
            scope.launch { println("seeder: ${seeding.result()}") }
            assertTrue(passed(output), output)
        } finally {
            relay.stop()
        }
    }
}
