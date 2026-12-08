package mobi.giza.bridge

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.utils.TimeUtils
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class BridgeProcessLockTest {
    private val tempDirs = mutableListOf<Path>()
    private val testJson = Json { encodeDefaults = true; prettyPrint = true }

    private fun newDir(prefix: String): Path =
        Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    @AfterTest
    fun cleanup() {
        tempDirs.forEach { it.toFile().deleteRecursively() }
        tempDirs.clear()
    }

    private class DummyTransport : BridgeNostrTransport {
        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int = 1
        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: NostrSigner?,
        ): BridgePublishOutcome = BridgePublishOutcome(
            acceptedCount = 1,
            relayResults = relays.map { BridgeRelayPublishResult(it, BridgeRelayPublishStatus.ACCEPTED) },
        )

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) = Unit

        override suspend fun close() = Unit
    }

    private fun seedProfile(profilesRoot: Path, profileName: String = "agent-1"): BridgeProfileConfig {
        val agentKey = KeyPair()
        val allowedUser = KeyPair().pubKey.toHexKey().lowercase()
        val profileDir = profilesRoot.resolve("profiles").resolve(profileName)
        Files.createDirectories(profileDir)
        val meta = ProfileJsonMetadata(
            name = profileName,
            pubkey = agentKey.pubKey.toHexKey().lowercase(),
            platform = "giza",
            relays = listOf("wss://relay.example.com"),
            allowedUsers = listOf(allowedUser),
            allowedGroups = emptyList(),
            requireMention = true,
        )
        Files.writeString(
            profileDir.resolve("profile.json"),
            testJson.encodeToString(meta),
        )
        Files.writeString(
            profileDir.resolve(".env"),
            "GIZA_PRIVATE_KEY=${agentKey.privKey!!.toHexKey().lowercase()}\n",
        )
        return requireNotNull(BridgeProfileConfig.loadFromProfileDir(profileDir))
    }

    private fun sendIpcRequest(socketPath: Path, requestJson: String): String {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(socketPath))
            val writer = BufferedWriter(Channels.newWriter(channel, StandardCharsets.UTF_8))
            val reader = BufferedReader(Channels.newReader(channel, StandardCharsets.UTF_8))
            writer.write(requestJson)
            writer.newLine()
            writer.flush()
            return requireNotNull(reader.readLine()) { "EOF reading IPC response" }
        }
    }

    @Test
    fun `multiProcessDaemonAndStateLocksPreventContentionAndRecoverAfterSigkill`() {
        val root = newDir("giza-bridge-mp-lock-")
        val profilesRoot = root.resolve("root")
        val socketPath = root.resolve("bridge.sock")
        val socketLockPath = root.resolve("bridge.sock.lock")
        val cfg = seedProfile(profilesRoot, "agent-1")
        val stateDir = cfg.stateDir
        val roomId = "77".repeat(32)
        val eventId = "88".repeat(32)

        // Seed durable history before starting the daemon so recovery after SIGKILL also checks history intactness.
        runBlocking {
            val seedEngine = BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
            seedEngine.stateStore.saveRoomMapping(StoredRoomMapping(routingId = roomId, roomId = roomId, isDm = false))
            assertTrue(
                seedEngine.historyStore.record(
                    BridgeStoredMessage(
                        roomId = roomId,
                        routingId = roomId,
                        isDm = false,
                        eventId = eventId,
                        senderPubkey = cfg.allowedUsersHex.first(),
                        createdAt = TimeUtils.now(),
                        text = "durable-before-sigkill",
                    ),
                ),
            )
            seedEngine.stop()
        }

        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")

        fun awaitReady(process: Process, label: String, timeoutSeconds: Long = 30) {
            val lines = Collections.synchronizedList(mutableListOf<String>())
            val readyFuture = CompletableFuture<Unit>()
            val readerThread = Thread({
                try {
                    val reader = process.inputStream.bufferedReader()
                    while (true) {
                        val line = reader.readLine()
                        if (line == null) {
                            readyFuture.completeExceptionally(
                                AssertionError("$label exited before READY; output:\n${lines.joinToString("\n")}"),
                            )
                            break
                        }
                        lines += line
                        if (line == "READY") {
                            readyFuture.complete(Unit)
                            break
                        }
                    }
                } catch (t: Throwable) {
                    readyFuture.completeExceptionally(t)
                }
            }, "await-ready-$label").apply {
                isDaemon = true
                start()
            }
            try {
                readyFuture.get(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                readerThread.interrupt()
                throw AssertionError(
                    "$label did not emit READY within ${timeoutSeconds}s; output:\n${lines.joinToString("\n")}",
                )
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            }
        }

        // 1. Child A binds bridge.sock and loads agent-1 (acquiring bridge.sock.lock + .bridge-state.lock).
        val childA = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "mobi.giza.bridge.BridgeProcessLockWorker",
            "hold-ipc",
            profilesRoot.toAbsolutePath().toString(),
            socketPath.toAbsolutePath().toString(),
            "agent-1",
        ).redirectErrorStream(true).start()

        try {
            awaitReady(childA, "Child A")
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socketLockPath)))
            assertEquals(
                "rw-------",
                PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(stateDir.resolve(BridgeProfileEngine.STATE_LOCK_FILE_NAME)),
                ),
            )

            // 2. Child B tries to start a second daemon against the SAME bridge.sock -> fails closed WITHOUT deleting Child A's socket.
            val childB = ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "mobi.giza.bridge.BridgeProcessLockWorker",
                "try-ipc-start",
                profilesRoot.toAbsolutePath().toString(),
                socketPath.toAbsolutePath().toString(),
                "agent-1",
            ).redirectErrorStream(true).start()
            assertTrue(childB.waitFor(30, TimeUnit.SECONDS))
            val childBOut = childB.inputStream.bufferedReader().readText()
            assertEquals(11, childB.exitValue(), "Expected Child B to reject with BridgeProcessLockException: $childBOut")
            assertTrue(childBOut.contains("LOCK_REJECTED"), "Unexpected Child B output: $childBOut")

            // Verify Child A's bridge.sock was untouched and answers profile_status cleanly.
            val statusJsonA = sendIpcRequest(socketPath, """{"id":"1","op":"profile_status","profile":"agent-1"}""")
            assertTrue(Json.parseToJsonElement(statusJsonA).jsonObject["ok"]!!.jsonPrimitive.boolean)

            // 3. Child C tries to open the SAME stateDir directly (e.g., from another socket path) -> fails closed.
            val childC = ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "mobi.giza.bridge.BridgeProcessLockWorker",
                "try-profile-engine",
                profilesRoot.toAbsolutePath().toString(),
                root.resolve("bridge2.sock").toAbsolutePath().toString(),
                "agent-1",
            ).redirectErrorStream(true).start()
            assertTrue(childC.waitFor(30, TimeUnit.SECONDS))
            val childCOut = childC.inputStream.bufferedReader().readText()
            assertEquals(11, childC.exitValue(), "Expected Child C to reject with BridgeProcessLockException: $childCOut")
            assertTrue(childCOut.contains("LOCK_REJECTED"), "Unexpected Child C output: $childCOut")

            // 4. SIGKILL Child A while holding both locks and an active Unix socket.
            childA.destroyForcibly()
            assertTrue(childA.waitFor(10, TimeUnit.SECONDS))

            // 5. Child D restarts on the exact same bridge.sock and stateDir -> acquires both locks, replaces stale socket, recovers history.
            val childD = ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "mobi.giza.bridge.BridgeProcessLockWorker",
                "hold-ipc",
                profilesRoot.toAbsolutePath().toString(),
                socketPath.toAbsolutePath().toString(),
                "agent-1",
            ).redirectErrorStream(true).start()
            try {
                awaitReady(childD, "Child D")

                val listResp = sendIpcRequest(
                    socketPath,
                    """{"id":"2","op":"list_messages","profile":"agent-1","room_id":"$roomId"}""",
                )
                val listObj = Json.parseToJsonElement(listResp).jsonObject
                assertTrue(listObj["ok"]!!.jsonPrimitive.boolean, "list_messages failed: $listResp")
                val msgs = listObj["messages"]!!.jsonArray
                assertEquals(listOf(eventId), msgs.map { it.jsonObject["event_id"]!!.jsonPrimitive.content })

                val strayTemps = Files.list(stateDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)).use { s ->
                    s.filter { it.fileName.toString().contains(".tmp") }.toList()
                }
                assertTrue(strayTemps.isEmpty(), "Unexpected leftover .tmp files: $strayTemps")

                // Graceful shutdown via closing stdin of Child D
                childD.outputStream.close()
                assertTrue(childD.waitFor(30, TimeUnit.SECONDS))
                assertEquals(0, childD.exitValue())
                assertTrue(Files.exists(socketLockPath), "socket lockfile must never be unlinked on close")
                assertTrue(
                    Files.exists(stateDir.resolve(BridgeProfileEngine.STATE_LOCK_FILE_NAME)),
                    "state lockfile must never be unlinked on close",
                )
            } finally {
                if (childD.isAlive) childD.destroyForcibly()
            }
        } finally {
            if (childA.isAlive) childA.destroyForcibly()
        }
    }

    @Test
    fun `intraJvmLockRejectsDoubleOpenAndReleasesCleanlyOnStop`(): Unit = runBlocking {
        val root = newDir("giza-bridge-intrajvm-lock-")
        val profilesRoot = root.resolve("root")
        val socketPath = root.resolve("bridge.sock")
        val socketLockPath = root.resolve("bridge.sock.lock")
        val cfg = seedProfile(profilesRoot, "agent-1")
        val stateLockPath = cfg.stateDir.resolve(BridgeProfileEngine.STATE_LOCK_FILE_NAME)

        // Engine lock contention in same JVM
        val engine1 = BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
        val stateLockKey = Files.readAttributes(stateLockPath, BasicFileAttributes::class.java).fileKey()
        try {
            assertFailsWith<BridgeProcessLockException> {
                BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
            }
        } finally {
            engine1.stop()
        }
        assertTrue(Files.exists(stateLockPath), "state lockfile must persist after engine stop")

        // Re-acquiring after stop() succeeds cleanly on the exact same lockfile inode
        val engine2 = BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
        assertEquals(stateLockKey, Files.readAttributes(stateLockPath, BasicFileAttributes::class.java).fileKey())
        engine2.stop()

        // IPC server double-start & concurrent same-JVM server exclusion
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server1 = BridgeIpcServer(socketPath, profilesRoot, DummyTransport(), scope1)
        var socketLockKey: Any? = null
        try {
            server1.startServer()
            socketLockKey = Files.readAttributes(socketLockPath, BasicFileAttributes::class.java).fileKey()
            assertFailsWith<BridgeProcessLockException> {
                server1.startServer()
            }

            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val server2 = BridgeIpcServer(socketPath, profilesRoot, DummyTransport(), scope2)
            try {
                assertFailsWith<BridgeProcessLockException> {
                    server2.startServer()
                }
                // Failed server2.stop() must NOT unlink server1's socket!
                server2.stop()
                assertTrue(Files.exists(socketPath), "Failed second server stop must not unlink first server's socket")
            } finally {
                scope2.cancel()
            }
        } finally {
            runCatching { server1.stop() }
            scope1.cancel()
        }
        assertTrue(Files.exists(socketLockPath), "socket lockfile must persist after server stop")

        // After server1.stop(), a fresh server acquires the lock cleanly on the same lockfile inode
        val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server3 = BridgeIpcServer(socketPath, profilesRoot, DummyTransport(), scope3)
        try {
            server3.startServer()
            assertTrue(server3.isSocketListeningForTest())
            assertEquals(socketLockKey, Files.readAttributes(socketLockPath, BasicFileAttributes::class.java).fileKey())
        } finally {
            runCatching { server3.stop() }
            scope3.cancel()
        }
    }

    @Test
    fun `symlinkedLocksSocketOrStateDirFailClosed`(): Unit = runBlocking {
        val root = newDir("giza-bridge-symlink-lock-")
        val decoy = root.resolve("decoy-target")
        Files.writeString(decoy, "decoy")
        val decoyDir = root.resolve("decoy-dir")
        Files.createDirectories(decoyDir)

        // 1. Symlinked IPC socket file
        val profilesRoot = root.resolve("root1")
        Files.createDirectories(profilesRoot)
        val sockPath = root.resolve("sym-bridge.sock")
        Files.createSymbolicLink(sockPath, decoy)
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s1 = BridgeIpcServer(sockPath, profilesRoot, DummyTransport(), scope1)
        try {
            assertFailsWith<SecurityException> { s1.startServer() }
        } finally {
            runCatching { s1.stop() }
            scope1.cancel()
        }

        // 2. Symlinked bridge.sock.lock file
        val sock2 = root.resolve("locksym-bridge.sock")
        Files.createSymbolicLink(root.resolve("locksym-bridge.sock.lock"), decoy)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val s2 = BridgeIpcServer(sock2, profilesRoot, DummyTransport(), scope2)
        try {
            assertFailsWith<SecurityException> { s2.startServer() }
        } finally {
            runCatching { s2.stop() }
            scope2.cancel()
        }

        // 3. Symlinked .bridge-state.lock file
        val cfgSymLock = seedProfile(root.resolve("root-state-lock"), "agent-sl")
        Files.createDirectories(cfgSymLock.stateDir)
        Files.createSymbolicLink(cfgSymLock.stateDir.resolve(BridgeProfileEngine.STATE_LOCK_FILE_NAME), decoy)
        assertFailsWith<SecurityException> {
            BridgeProfileEngine(cfgSymLock, DummyTransport(), onInboundMessage = { true })
        }

        // 4. Symlinked stateDir directory
        val cfgSymDir = seedProfile(root.resolve("root-state-dir"), "agent-sd")
        Files.createSymbolicLink(cfgSymDir.stateDir, decoyDir)
        assertFailsWith<SecurityException> {
            BridgeProfileEngine(cfgSymDir, DummyTransport(), onInboundMessage = { true })
        }
    }

    @Test
    fun `failedEngineInitAndFailedSocketUnlinkHandleLocksSafely`(): Unit = runBlocking {
        val root = newDir("giza-bridge-lock-rollback-")
        val profilesRoot = root.resolve("root")
        val cfg = seedProfile(profilesRoot, "agent-rb")

        // 1. Cause BridgeProfileEngine init to fail inside BridgeMessageHistoryStore via symlinked message-history dir.
        Files.createDirectories(cfg.stateDir)
        val decoyDir = root.resolve("decoy-hist")
        Files.createDirectories(decoyDir)
        val histSymlink = cfg.stateDir.resolve(BridgeMessageHistoryStore.HISTORY_DIR_NAME)
        Files.createSymbolicLink(histSymlink, decoyDir)

        assertFailsWith<IllegalStateException> {
            BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
        }

        // Fix symlink and verify .bridge-state.lock was released cleanly when init failed.
        Files.delete(histSymlink)
        val recoveredEngine = BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
        recoveredEngine.stop()

        // 2. Failed unlink during BridgeIpcServer.stop() retains socketLock until retry stop() succeeds.
        val sockPath = root.resolve("unlink-retry.sock")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = BridgeIpcServer(sockPath, profilesRoot, DummyTransport(), scope)
        try {
            server.startServer()
            server.unlinkSocketImplForTest = { throw IOException("simulated-unlink-error") }
            assertFailsWith<IOException> { server.stop() }

            // Lock must still be held while socket remains un-unlinked under failed stop()!
            val scopeContender = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val contender = BridgeIpcServer(sockPath, profilesRoot, DummyTransport(), scopeContender)
            try {
                assertFailsWith<BridgeProcessLockException> { contender.startServer() }
            } finally {
                runCatching { contender.stop() }
                scopeContender.cancel()
            }

            // Retry stop() cleanly -> releases lock so fresh server can bind.
            server.unlinkSocketImplForTest = null
            server.stop()
            assertFalse(Files.exists(sockPath))
        } finally {
            server.unlinkSocketImplForTest = null
            runCatching { server.stop() }
            scope.cancel()
        }

        val scopeAfter = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val serverAfter = BridgeIpcServer(sockPath, profilesRoot, DummyTransport(), scopeAfter)
        try {
            serverAfter.startServer()
            assertTrue(serverAfter.isSocketListeningForTest())
        } finally {
            runCatching { serverAfter.stop() }
            scopeAfter.cancel()
        }
    }

    @Test
    fun `reloadProfileHandoffPreservesStateLockAndReleasesOnStop`(): Unit = runBlocking {
        val root = newDir("giza-bridge-reload-lock-")
        val profilesRoot = root.resolve("root")
        val socketPath = root.resolve("bridge.sock")
        val cfg = seedProfile(profilesRoot, "agent-1")

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = BridgeIpcServer(socketPath, profilesRoot, DummyTransport(), scope)
        try {
            server.startServer()
            server.loadExistingProfiles()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (server.loadedEngineForTest("agent-1") == null) {
                assertTrue(System.nanoTime() < deadline, "Timed out waiting for agent-1 load")
                kotlinx.coroutines.delay(20)
            }
            val firstEngine = requireNotNull(server.loadedEngineForTest("agent-1"))
            assertTrue(firstEngine.config.requireMention)

            assertFailsWith<BridgeProcessLockException> {
                BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
            }

            // Mutate profile.json to trigger a live reload replacement under the IPC server.
            val profileJsonPath = profilesRoot.resolve("profiles").resolve("agent-1").resolve("profile.json")
            val updatedMeta = ProfileJsonMetadata(
                name = "agent-1",
                pubkey = firstEngine.pubkeyHex,
                platform = "giza",
                relays = cfg.relays,
                allowedUsers = cfg.allowedUsersHex.toList(),
                allowedGroups = emptyList(),
                requireMention = false,
            )
            Files.writeString(profileJsonPath, testJson.encodeToString(updatedMeta))

            val reloadResp = sendIpcRequest(
                socketPath,
                """{"id":"reload-1","op":"reload_profile","profile":"agent-1"}""",
            )
            assertTrue(
                Json.parseToJsonElement(reloadResp).jsonObject["ok"]!!.jsonPrimitive.boolean,
                "reload_profile failed: $reloadResp",
            )

            val reloadedEngine = requireNotNull(server.loadedEngineForTest("agent-1"))
            assertTrue(reloadedEngine !== firstEngine, "Expected live reload to replace the active engine")
            assertFalse(reloadedEngine.config.requireMention)

            // Replaced engine must still hold .bridge-state.lock exclusively.
            assertFailsWith<BridgeProcessLockException> {
                BridgeProfileEngine(reloadedEngine.config, DummyTransport(), onInboundMessage = { true })
            }
        } finally {
            runCatching { server.stop() }
            scope.cancel()
        }

        // Stopping the IPC server releases both locks cleanly while keeping lockfiles intact.
        val reacquired = BridgeProfileEngine(cfg, DummyTransport(), onInboundMessage = { true })
        reacquired.stop()
    }
}

object BridgeProcessLockWorker {
    private class WorkerTransport : BridgeNostrTransport {
        override fun connectedRelayCount(): Int = 1
        override suspend fun ensureRelays(relays: Collection<String>) = Unit
        override suspend fun publish(event: Event, relays: Collection<String>, signer: NostrSigner?): Int = 1
        override suspend fun publishWithOutcome(
            event: Event,
            relays: Collection<String>,
            signer: NostrSigner?,
        ): BridgePublishOutcome = BridgePublishOutcome(
            acceptedCount = 1,
            relayResults = relays.map { BridgeRelayPublishResult(it, BridgeRelayPublishStatus.ACCEPTED) },
        )

        override suspend fun updateSubscription(
            subscriptionId: String,
            relays: Collection<String>,
            filters: List<BridgeSubscriptionFilter>,
            signer: NostrSigner?,
            onReconnect: (suspend () -> Unit)?,
            onEvent: suspend (Event) -> Unit,
        ) = Unit

        override suspend fun close() = Unit
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args[0]
        val profilesRoot = Path.of(args[1])
        val socketPath = Path.of(args[2])
        val profileName = args[3]
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            when (mode) {
                "hold-ipc" -> runBlocking {
                    val server = BridgeIpcServer(socketPath, profilesRoot, WorkerTransport(), scope)
                    server.startServer()
                    server.loadExistingProfiles()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                    while (server.loadedEngineForTest(profileName) == null) {
                        if (System.nanoTime() > deadline) {
                            error("Timed out waiting for profile $profileName to load")
                        }
                        Thread.sleep(20)
                    }
                    println("READY")
                    System.out.flush()
                    System.`in`.read()
                    server.stop()
                }
                "try-ipc-start" -> {
                    val server = BridgeIpcServer(socketPath, profilesRoot, WorkerTransport(), scope)
                    try {
                        server.startServer()
                        System.err.println("UNEXPECTED_SUCCESS")
                        kotlin.system.exitProcess(2)
                    } catch (e: BridgeProcessLockException) {
                        println("LOCK_REJECTED=${e.message}")
                        kotlin.system.exitProcess(11)
                    }
                }
                "try-profile-engine" -> {
                    val cfg = requireNotNull(
                        BridgeProfileConfig.loadFromProfileDir(profilesRoot.resolve("profiles").resolve(profileName)),
                    )
                    try {
                        val engine = BridgeProfileEngine(cfg, WorkerTransport(), onInboundMessage = { true })
                        runBlocking { engine.stop() }
                        System.err.println("UNEXPECTED_SUCCESS")
                        kotlin.system.exitProcess(2)
                    } catch (e: BridgeProcessLockException) {
                        println("LOCK_REJECTED=${e.message}")
                        kotlin.system.exitProcess(11)
                    }
                }
                else -> error("Unknown worker mode: $mode")
            }
        } finally {
            scope.cancel()
        }
    }
}
