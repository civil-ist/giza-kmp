package mobi.giza.compose.managers

import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** A fresh loopback-only wok relay for composeApp integration tests. */
class DisposableWokRelay : AutoCloseable {
    private val directory: Path = Files.createTempDirectory("giza-compose-wok-")
    private val port: Int = ServerSocket(0).use { it.localPort }
    val url: String = "ws://127.0.0.1:$port"
    private var process: Process? = null
    private var preservedLogPath: Path? = null

    internal fun workingDirectory(): Path = directory

    fun start() {
        try {
            startRelay()
        } catch (failure: Throwable) {
            runCatching { preserveLog() }.onFailure { failure.addSuppressed(it) }
            close()
            throw failure
        }
    }

    private fun startRelay() {
        val binary = System.getenv("GIZA_E2E_WOK_BIN")
            ?.let { Path.of(it) }
            ?.takeIf { Files.isExecutable(it) }
            ?: error("Set GIZA_E2E_WOK_BIN to a wok 0.7.x binary")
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
            name = "giza-compose-disposable"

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
            if (process?.isAlive != true) error("wok exited during startup:\n${log.readText()}")
            Thread.sleep(100)
        }
        error("wok did not answer NIP-11 at $url:\n${log.readText()}")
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
    fun preserveLog(): Path? {
        preservedLogPath?.let { return it }
        val source = directory.resolve("wok.log")
        if (!Files.exists(source)) return null
        val preserved = Files.createTempDirectory("giza-compose-wok-preserved-")
        val copied = preserved.resolve("wok.log")
        Files.copy(source, copied)
        preservedLogPath = copied
        return copied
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
