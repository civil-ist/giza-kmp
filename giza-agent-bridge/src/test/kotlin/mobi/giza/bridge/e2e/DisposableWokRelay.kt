package mobi.giza.bridge.e2e

import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A real `wok` relay, disposable: an ephemeral port, a temp LMDB directory, open writes and
 * no auth, torn down on [close]. This is the backend for live scenarios, so the desktop fleet
 * can exercise the actual WebSocket transport without touching `relay.twentyone.ist` or its
 * allowlist.
 *
 * Requires a wok 0.7.x binary in `GIZA_E2E_WOK_BIN`; [start] throws if it is unset or missing.
 */
class DisposableWokRelay : AutoCloseable {
    private val directory: Path = Files.createTempDirectory("giza-e2e-wok-")
    private val port: Int = ServerSocket(0).use { it.localPort }
    val url: String = "ws://127.0.0.1:$port"

    private var process: Process? = null

    fun start() {
        try {
            startRelay()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    private fun startRelay() {
        val binary = System.getenv("GIZA_E2E_WOK_BIN")
            ?.let { Path.of(it) }
            ?.takeIf { Files.isExecutable(it) }
            ?: error("Set GIZA_E2E_WOK_BIN to a wok 0.7.x binary to run live scenarios")

        val config = directory.resolve("wok.toml")
        Files.createDirectories(directory.resolve("db"))
        Files.writeString(
            config,
            """
            [database]
            path = "${directory.resolve("db")}/"
            map_size = 1073741824

            [relay]
            bind = "127.0.0.1"
            port = $port
            nofiles = 0

            [relay.info]
            name = "giza-e2e-disposable"

            [relay.auth]
            enabled = false
            service_url = "ws://127.0.0.1:$port"
            restricted_read_kinds = []
            """.trimIndent(),
        )

        val log = directory.resolve("wok.log").toFile()
        process = ProcessBuilder(binary.toString(), "-c", config.toString(), "relay")
            .redirectErrorStream(true)
            .redirectOutput(log)
            .start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            if (nip11Reachable()) return
            if (process?.isAlive != true) {
                error("wok exited during startup:\n${log.readText()}")
            }
            Thread.sleep(100)
        }
        error("wok did not answer NIP-11 within 20s at $url:\n${log.readText()}")
    }

    private fun nip11Reachable(): Boolean = runCatching {
        val connection = URI("http://127.0.0.1:$port/").toURL().openConnection() as HttpURLConnection
        connection.setRequestProperty("Accept", "application/nostr+json")
        connection.connectTimeout = 500
        connection.readTimeout = 500
        try {
            connection.responseCode == 200
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    /** Keeps a failure-artifact copy after [close] removes the original relay directory. */
    fun preserveLog() {
        val source = directory.resolve("wok.log")
        if (!Files.exists(source)) return
        val preserved = Files.createTempDirectory("giza-e2e-wok-preserved-")
        Files.copy(source, preserved.resolve("wok.log"))
    }

    override fun close() {
        process?.let { proc ->
            proc.destroy()
            if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                check(proc.waitFor(5, TimeUnit.SECONDS)) {
                    "wok did not terminate after forced shutdown; state retained at $directory"
                }
            }
        }
        process = null
        directory.toFile().deleteRecursively()
    }
}
