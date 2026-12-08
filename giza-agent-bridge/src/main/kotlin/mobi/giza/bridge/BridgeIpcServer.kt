package mobi.giza.bridge

import co.touchlab.kermit.Logger
import java.io.BufferedReader
import java.io.BufferedWriter
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Multiplexed Unix-domain-socket JSON-lines IPC server serving both:
 *  - Admin lifecycle calls from `hermes-profiles` (`reload_profile`, `profile_status`)
 *  - Streaming message subscriptions + outbound `send` calls from Hermes's `platforms.giza` adapter.
 */
class BridgeIpcServer(
    private val socketPath: Path,
    private val profilesRoot: Path,
    private val transport: BridgeNostrTransport,
    private val scope: CoroutineScope,
    private val subscriberAckTimeoutMs: Long = DEFAULT_SUBSCRIBER_ACK_TIMEOUT_MS,
) {
    private val logger = Logger.withTag("BridgeIpcServer")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val engines = ConcurrentHashMap<String, BridgeProfileEngine>()
    private val enginesByCanonicalDir = ConcurrentHashMap<Path, BridgeProfileEngine>()
    private val pendingCleanupEngines = LinkedHashSet<BridgeProfileEngine>()
    private val profileLifecycleMutex = Mutex()
    private val subscribers = CopyOnWriteArrayList<SubscriberSink>()
    private val serverLifecycleLock = Any()
    private var serverChannel: ServerSocketChannel? = null
    private var socketLock: BridgeProcessLock? = null
    private var boundSocketPath: Path? = null
    private var socketNeedsUnlink: Boolean = false
    private var acceptJob: Job? = null
    @Volatile
    private var pendingCleanupCount: Int = 0
    internal var unlinkSocketImplForTest: ((Path) -> Unit)? = null

    private fun normalizedSocketPath(): Path = socketPath.toAbsolutePath().normalize()

    private fun socketLockPath(): Path {
        val absSocket = normalizedSocketPath()
        return absSocket.resolveSibling("${absSocket.fileName}.lock")
    }

    private class QueuedSubscriberLine(
        val line: String,
        val ack: CompletableDeferred<Boolean>? = null,
    )

    private inner class SubscriberSink(
        val profileFilter: String?,
        private val channel: SocketChannel,
        private val writer: BufferedWriter,
        private val writeMutex: Mutex,
        queueCapacity: Int = SUBSCRIBER_QUEUE_CAPACITY,
    ) {
        private val queue = Channel<QueuedSubscriberLine>(
            capacity = queueCapacity,
            onUndeliveredElement = { it.ack?.complete(false) },
        )
        private val writerJob: Job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                for (item in queue) {
                    var ok = false
                    try {
                        ok = writeMutex.withLock {
                            runCatching {
                                writer.write(item.line)
                                writer.newLine()
                                writer.flush()
                            }.isSuccess
                        }
                    } finally {
                        item.ack?.complete(ok)
                    }
                    if (!ok) {
                        closeSlowOrDead("write failed")
                        break
                    }
                }
            } finally {
                drainQueuedAcksAsFailed()
                subscribers.remove(this@SubscriberSink)
            }
        }

        fun start() {
            writerJob.start()
        }

        private fun drainQueuedAcksAsFailed() {
            while (true) {
                val pending = queue.tryReceive().getOrNull() ?: break
                pending.ack?.complete(false)
            }
        }

        fun tryEnqueue(line: String): Boolean {
            val result = queue.trySend(QueuedSubscriberLine(line))
            if (result.isSuccess) return true
            closeSlowOrDead("subscriber queue full or closed")
            return false
        }

        fun tryEnqueueWithAck(line: String): CompletableDeferred<Boolean>? {
            val ack = CompletableDeferred<Boolean>()
            val result = queue.trySend(QueuedSubscriberLine(line, ack))
            if (result.isSuccess) return ack
            ack.complete(false)
            closeSlowOrDead("subscriber queue full or closed")
            return null
        }

        fun closeSlowOrDead(reason: String) {
            subscribers.remove(this)
            queue.close()
            drainQueuedAcksAsFailed()
            queue.cancel()
            writerJob.cancel()
            runCatching { channel.close() }
            logger.d("Disconnected IPC subscriber ($reason)")
        }

        fun close() {
            subscribers.remove(this)
            queue.close()
            drainQueuedAcksAsFailed()
            queue.cancel()
            writerJob.cancel()
        }
    }

    private fun canonicalProfilesBaseDir(): Path =
        profilesRoot.resolve("profiles").toAbsolutePath().normalize()

    private fun resolveProfileDirStrict(rawName: String?): Pair<String, Path> {
        val canonicalName = validateCanonicalProfileName(rawName)
            ?: throw IllegalArgumentException("Invalid profile name: $rawName")
        val baseDir = canonicalProfilesBaseDir()
        val candidate = baseDir.resolve(canonicalName).normalize()
        if (candidate.parent != baseDir || candidate.fileName?.toString() != canonicalName) {
            throw IllegalArgumentException("Invalid profile path: $rawName")
        }
        if (Files.exists(baseDir) && Files.exists(candidate)) {
            val realBase = baseDir.toRealPath()
            val realCandidate = candidate.toRealPath()
            if (realCandidate.parent != realBase || realCandidate.fileName?.toString() != canonicalName) {
                throw IllegalArgumentException("Profile path escapes profiles directory: $rawName")
            }
            return canonicalName to realCandidate
        }
        return canonicalName to candidate
    }

    private fun lookupEngine(rawName: String?): Pair<String?, BridgeProfileEngine?> {
        val canonicalName = validateCanonicalProfileName(rawName) ?: return null to null
        return canonicalName to engines[canonicalName]
    }

    internal fun loadedEngineForTest(rawName: String): BridgeProfileEngine? =
        lookupEngine(rawName).second

    internal fun isSocketListeningForTest(): Boolean =
        serverChannel?.isOpen == true

    internal fun pendingCleanupEngineCountForTest(): Int = pendingCleanupCount

    private suspend fun drainPendingCleanupLocked(
        canonicalName: String,
        canonicalDir: Path? = null,
        targetStateDir: Path? = null,
    ) {
        val normCanonicalDir = canonicalDir?.toAbsolutePath()?.normalize()
        val normTargetStateDir = targetStateDir?.toAbsolutePath()?.normalize()
        val matching = pendingCleanupEngines.filter { stranded ->
            val strandedStateDir = stranded.config.stateDir.toAbsolutePath().normalize()
            stranded.config.name == canonicalName ||
                (normTargetStateDir != null && strandedStateDir == normTargetStateDir) ||
                (normCanonicalDir != null && strandedStateDir.startsWith(normCanonicalDir))
        }
        if (matching.isEmpty()) return
        val failures = mutableListOf<Throwable>()
        try {
            for (stranded in matching) {
                try {
                    stranded.stop()
                    pendingCleanupEngines.remove(stranded)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    logger.e("Pending cleanup failed for profile ${stranded.config.name}: ${t.message}", t)
                    failures += t
                }
            }
        } finally {
            pendingCleanupCount = pendingCleanupEngines.size
        }
        if (failures.isNotEmpty()) {
            val primary = failures.first()
            for (extra in failures.drop(1)) {
                primary.addSuppressed(extra)
            }
            throw primary
        }
    }

    private suspend fun stopAndRemoveEngineLocked(canonicalName: String, canonicalDir: Path?) {
        val byName = engines.remove(canonicalName)
        val byDir = canonicalDir?.let { enginesByCanonicalDir.remove(it) }
        val normCanonicalDir = canonicalDir?.toAbsolutePath()?.normalize()
        val toStop = LinkedHashSet<BridgeProfileEngine>()
        if (byName != null) {
            enginesByCanonicalDir.entries.removeIf { it.value === byName }
            toStop += byName
        }
        if (byDir != null && byDir !== byName) {
            engines.entries.removeIf { it.value === byDir }
            toStop += byDir
        }
        for (stranded in pendingCleanupEngines) {
            val strandedStateDir = stranded.config.stateDir.toAbsolutePath().normalize()
            if (stranded.config.name == canonicalName ||
                (normCanonicalDir != null && strandedStateDir.startsWith(normCanonicalDir))
            ) {
                toStop += stranded
            }
        }
        pendingCleanupEngines.addAll(toStop)
        pendingCleanupCount = pendingCleanupEngines.size
        val stopFailures = mutableListOf<Throwable>()
        try {
            for (engine in toStop) {
                try {
                    engine.stop()
                    pendingCleanupEngines.remove(engine)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    logger.e("Error stopping replaced profile ${engine.config.name}: ${t.message}", t)
                    stopFailures += t
                }
            }
        } finally {
            pendingCleanupCount = pendingCleanupEngines.size
        }
        if (stopFailures.isNotEmpty()) {
            val primary = stopFailures.first()
            for (extra in stopFailures.drop(1)) {
                primary.addSuppressed(extra)
            }
            throw primary
        }
    }

    private suspend fun registerOrReplaceEngineLocked(
        canonicalName: String,
        canonicalDir: Path,
        cfg: BridgeProfileConfig,
    ): BridgeProfileEngine {
        // Never reuse or construct an engine over a profile/state directory whose previous
        // engine still has unfinished history cleanup in pendingCleanupEngines (Kimi-P1 #5).
        drainPendingCleanupLocked(canonicalName, canonicalDir, cfg.stateDir)
        val existing = engines[canonicalName] ?: enginesByCanonicalDir[canonicalDir]
        if (existing != null && existing.config == cfg) {
            engines[canonicalName] = existing
            enginesByCanonicalDir[canonicalDir] = existing
            return existing
        }
        if (existing != null) {
            logger.i("Replacing profile engine $canonicalName due to configuration change")
            stopAndRemoveEngineLocked(canonicalName, canonicalDir)
        }
        val created = BridgeProfileEngine(cfg, transport, ::broadcastInbound, ::broadcastFrostNotification)
        engines[canonicalName] = created
        enginesByCanonicalDir[canonicalDir] = created
        return created
    }

    suspend fun loadExistingProfiles() {
        val dir = canonicalProfilesBaseDir()
        if (!Files.isDirectory(dir)) return
        val entries = Files.list(dir).use { stream ->
            stream.filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }
                .toList()
        }
        for (profileDir in entries) {
            val rawName = profileDir.fileName.toString()
            runCatching {
                val (canonicalName, canonicalDir) = resolveProfileDirStrict(rawName)
                val cfg = BridgeProfileConfig.loadFromProfileDir(canonicalDir) ?: return@runCatching
                if (cfg.name != canonicalName) {
                    throw IllegalArgumentException("profile.json name '${cfg.name}' does not match directory '$canonicalName'")
                }
                val engine = profileLifecycleMutex.withLock {
                    registerOrReplaceEngineLocked(canonicalName, canonicalDir, cfg)
                }
                scope.launch {
                    runCatching { engine.start() }
                        .onFailure { logger.e("Failed to start profile $canonicalName", it) }
                }
            }.onFailure { logger.w("Skipping profile $rawName: ${it.message}") }
        }
    }

    fun startServer() {
        synchronized(serverLifecycleLock) {
            if (serverChannel?.isOpen == true || socketLock != null) {
                throw BridgeProcessLockException("Bridge IPC server already started for $socketPath")
            }
            val absSocket = normalizedSocketPath()
            if (Files.isSymbolicLink(absSocket)) {
                throw SecurityException("Refusing to bind symlinked IPC socket: $absSocket")
            }
            val lock = BridgeProcessLock.tryAcquire(
                lockPath = socketLockPath(),
                ownerLabel = "Bridge IPC socket",
                rejectSymlinkParent = false,
            )
            val resolvedSocketPath = lock.canonicalParentDir.resolve(absSocket.fileName)
            var channel: ServerSocketChannel? = null
            var bound = false
            try {
                if (Files.isSymbolicLink(resolvedSocketPath)) {
                    throw SecurityException("Refusing to bind symlinked IPC socket: $resolvedSocketPath")
                }
                Files.deleteIfExists(resolvedSocketPath)
                channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                channel.bind(UnixDomainSocketAddress.of(resolvedSocketPath))
                bound = true
                runCatching {
                    Files.setPosixFilePermissions(resolvedSocketPath, PosixFilePermissions.fromString("rw-------"))
                }
                boundSocketPath = resolvedSocketPath
                socketLock = lock
                socketNeedsUnlink = true
                serverChannel = channel
                logger.i("Listening on Unix socket $resolvedSocketPath")
                acceptJob = scope.launch(Dispatchers.IO) {
                    while (isActive && channel.isOpen) {
                        val client = runCatching { channel.accept() }.getOrNull() ?: break
                        launch(Dispatchers.IO) { handleClient(client) }
                    }
                }
            } catch (t: Throwable) {
                runCatching { channel?.close() }
                if (bound) {
                    runCatching { Files.deleteIfExists(resolvedSocketPath) }
                }
                boundSocketPath = null
                socketLock = null
                socketNeedsUnlink = false
                serverChannel = null
                runCatching { lock.close() }
                throw t
            }
        }
    }

    suspend fun stop() {
        acceptJob?.cancel()
        val stopFailures = mutableListOf<Throwable>()
        try {
            subscribers.toList().forEach {
                runCatching { it.closeSlowOrDead("server stopping") }
            }
            subscribers.clear()
            profileLifecycleMutex.withLock {
                pendingCleanupEngines.addAll(engines.values)
                pendingCleanupEngines.addAll(enginesByCanonicalDir.values)
                engines.clear()
                enginesByCanonicalDir.clear()
                pendingCleanupCount = pendingCleanupEngines.size
                val all = pendingCleanupEngines.toList()
                try {
                    for (engine in all) {
                        try {
                            engine.stop()
                            pendingCleanupEngines.remove(engine)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            logger.e("Error stopping profile ${engine.config.name} during IPC shutdown", t)
                            stopFailures += t
                        }
                    }
                } finally {
                    pendingCleanupCount = pendingCleanupEngines.size
                }
            }
        } finally {
            synchronized(serverLifecycleLock) {
                try {
                    serverChannel?.close()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    logger.e("Error closing IPC server channel during shutdown: ${t.message}", t)
                    stopFailures += t
                }
                serverChannel = null
                val targetSocketPath = boundSocketPath ?: normalizedSocketPath()
                if (socketNeedsUnlink) {
                    try {
                        val testUnlink = unlinkSocketImplForTest
                        if (testUnlink != null) {
                            testUnlink.invoke(targetSocketPath)
                        } else {
                            Files.deleteIfExists(targetSocketPath)
                        }
                        socketNeedsUnlink = false
                        boundSocketPath = null
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        logger.e("Error removing IPC socket $targetSocketPath during shutdown: ${t.message}", t)
                        stopFailures += t
                    }
                }
                if (!socketNeedsUnlink &&
                    pendingCleanupCount == 0 &&
                    engines.isEmpty() &&
                    enginesByCanonicalDir.isEmpty()
                ) {
                    try {
                        socketLock?.close()
                        socketLock = null
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        logger.e("Error releasing IPC lock during shutdown: ${t.message}", t)
                        stopFailures += t
                    }
                }
            }
        }
        if (stopFailures.isNotEmpty()) {
            val primary = stopFailures.first()
            for (extra in stopFailures.drop(1)) {
                primary.addSuppressed(extra)
            }
            throw primary
        }
    }

    private suspend fun broadcastInbound(message: BridgeInboundMessage): Boolean {
        val line = json.encodeToString(message)
        return broadcastRawLineAcknowledged(message.profile, line)
    }

    private suspend fun broadcastFrostNotification(note: BridgeFrostNotification) {
        val line = json.encodeToString(note)
        broadcastRawLine(note.profile, line)
    }

    internal fun broadcastRawLine(profile: String, line: String) {
        for (sink in subscribers) {
            if (sink.profileFilter != null && sink.profileFilter != profile) continue
            sink.tryEnqueue(line)
        }
    }

    internal suspend fun broadcastRawLineAcknowledged(profile: String, line: String): Boolean {
        val pending = mutableListOf<Pair<SubscriberSink, CompletableDeferred<Boolean>>>()
        for (sink in subscribers) {
            if (sink.profileFilter != null && sink.profileFilter != profile) continue
            sink.tryEnqueueWithAck(line)?.let { ack -> pending += sink to ack }
        }
        if (pending.isEmpty()) return false
        val firstAccepted = CompletableDeferred<Boolean>()
        val remaining = AtomicInteger(pending.size)
        for ((sink, ack) in pending) {
            val watcher = scope.launch(Dispatchers.IO) {
                val ok = withTimeoutOrNull(subscriberAckTimeoutMs) { ack.await() } == true
                if (ok) {
                    firstAccepted.complete(true)
                } else if (!ack.isCompleted) {
                    sink.closeSlowOrDead("subscriber write/ack timeout (${subscriberAckTimeoutMs}ms)")
                    ack.complete(false)
                }
            }
            watcher.invokeOnCompletion {
                if (remaining.decrementAndGet() == 0) {
                    firstAccepted.complete(false)
                }
            }
        }
        return firstAccepted.await()
    }

    private suspend fun replayPendingInboundDeliveries(profileFilter: String?) {
        val targets = if (profileFilter != null) {
            listOfNotNull(engines[profileFilter])
        } else {
            engines.values.distinct()
        }
        for (engine in targets) {
            runCatching { engine.flushPendingInboundDeliveries() }
                .onFailure { logger.w("Failed replaying pending inbound deliveries for ${engine.config.name}: ${it.message}") }
        }
    }

    private suspend fun handleClient(channel: SocketChannel) {
        var registeredSink: SubscriberSink? = null
        try {
            val reader = BufferedReader(Channels.newReader(channel, StandardCharsets.UTF_8))
            val writer = BufferedWriter(Channels.newWriter(channel, StandardCharsets.UTF_8))
            val writeMutex = Mutex()

            while (channel.isOpen) {
                val line = reader.readLine() ?: break
                if (line.length > MAX_LINE_BYTES) {
                    sendResponse(writer, writeMutex, buildJsonObject {
                        put("ok", false)
                        put("error", "IPC request exceeds 64 KiB bound")
                    })
                    break
                }
                if (line.isBlank()) continue
                val req = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                if (req == null) {
                    sendResponse(writer, writeMutex, buildJsonObject {
                        put("ok", false)
                        put("error", "malformed JSON IPC request")
                    })
                    continue
                }
                val id = req["id"]?.takeUnless { it is JsonNull }?.let {
                    runCatching { it.jsonPrimitive }.getOrNull()?.contentOrNull
                }
                if (id != null && id.toByteArray(StandardCharsets.UTF_8).size > MAX_IPC_ID_BYTES) {
                    sendResponse(writer, writeMutex, errorJson(null, "IPC request id exceeds $MAX_IPC_ID_BYTES byte bound"))
                    continue
                }
                val op = req["op"]?.jsonPrimitive?.contentOrNull ?: req["type"]?.jsonPrimitive?.contentOrNull
                var subscribedSink: SubscriberSink? = null
                val response = when (op) {
                    "reload_profile" -> handleReloadProfile(id, req)
                    "profile_status" -> handleProfileStatus(id, req)
                    "list_rooms" -> handleListRooms(id, req)
                    "list_messages" -> handleListMessages(id, req)
                    "publish_pr_review" -> handlePublishPrReview(id, req)
                    "send" -> handleSend(id, req)
                    "dkg_list" -> handleDkgList(id, req)
                    "dkg_propose" -> handleDkgPropose(id, req)
                    "dkg_approve" -> handleDkgApprove(id, req)
                    "frost_list" -> handleFrostList(id, req)
                    "frost_propose" -> handleFrostPropose(id, req)
                    "frost_approve" -> handleFrostApprove(id, req)
                    "frost_decline" -> handleFrostDecline(id, req)
                    "subscribe" -> {
                        val rawFilter = req["profile"]?.jsonPrimitive?.contentOrNull
                        val profileFilter = if (rawFilter == null) null else validateCanonicalProfileName(rawFilter)
                        if (rawFilter != null && profileFilter == null) {
                            errorJson(id, "invalid profile name: $rawFilter")
                        } else {
                            val sink = SubscriberSink(profileFilter, channel, writer, writeMutex)
                            registeredSink?.close()
                            registeredSink = sink
                            subscribers.add(sink)
                            subscribedSink = sink
                            buildJsonObject {
                                if (id != null) put("id", id)
                                put("ok", true)
                                put("subscribed", profileFilter ?: "*")
                            }
                        }
                    }
                    else -> buildJsonObject {
                        if (id != null) put("id", id)
                        put("ok", false)
                        put("error", "unknown IPC operation: $op")
                    }
                }
                sendResponse(writer, writeMutex, response)
                if (subscribedSink != null) {
                    subscribedSink.start()
                    val filter = subscribedSink.profileFilter
                    scope.launch(Dispatchers.IO) {
                        replayPendingInboundDeliveries(filter)
                    }
                }
            }
        } catch (e: Exception) {
            logger.d("IPC client disconnected: ${e.message}")
        } finally {
            registeredSink?.close()
            runCatching { channel.close() }
        }
    }

    private suspend fun sendResponse(writer: BufferedWriter, mutex: Mutex, payload: JsonObject) {
        mutex.withLock {
            writer.write(payload.toString())
            writer.newLine()
            writer.flush()
        }
    }

    private suspend fun handleReloadProfile(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing profile name")
        val validatedName = validateCanonicalProfileName(rawName)
            ?: return errorJson(id, "Invalid profile name: $rawName")
        return runCatching {
            profileLifecycleMutex.withLock {
                var resolvedDir: Path? = null
                val cfg = try {
                    val (canonicalName, profileDir) = resolveProfileDirStrict(validatedName)
                    resolvedDir = profileDir
                    val loaded = BridgeProfileConfig.loadFromProfileDir(profileDir)
                        ?: throw IllegalArgumentException("Profile $canonicalName is not a valid giza profile")
                    if (loaded.name != canonicalName) {
                        throw IllegalArgumentException("profile.json name '${loaded.name}' does not match '$canonicalName'")
                    }
                    loaded
                } catch (err: Throwable) {
                    // Fail closed: stop and remove any previously active engine even if symlink/path
                    // validation or config loading fails, so revoked credentials never stay running.
                    try {
                        stopAndRemoveEngineLocked(validatedName, resolvedDir)
                    } catch (stopErr: Throwable) {
                        if (stopErr is CancellationException) throw stopErr
                        err.addSuppressed(stopErr)
                    }
                    throw err
                }
                val profileDir = resolvedDir!!
                val engine = registerOrReplaceEngineLocked(validatedName, profileDir, cfg)
                val (status, toPublish) = try {
                    engine.prepareStart()
                } catch (err: Throwable) {
                    try {
                        stopAndRemoveEngineLocked(validatedName, profileDir)
                    } catch (stopErr: Throwable) {
                        if (stopErr is CancellationException) throw stopErr
                        err.addSuppressed(stopErr)
                    }
                    throw err
                }
                scope.launch(Dispatchers.IO) {
                    runCatching { engine.publishEvents(toPublish) }
                        .onFailure { logger.w("Async startup publish for $validatedName failed: ${it.message}") }
                }
                buildJsonObject {
                    if (id != null) put("id", id)
                    put("ok", true)
                    put("pubkey", status.pubkey)
                    put("key_package_published", status.keyPackageValid)
                    put("connected_relays", status.connectedRelays)
                    put("rooms", status.joinedRooms.size)
                }
            }
        }.getOrElse { err ->
            val detail = buildString {
                append(err.message ?: "reload failed")
                if (err.suppressedExceptions.isNotEmpty()) {
                    append("; cleanup failure: ")
                    append(
                        err.suppressedExceptions.joinToString("; ") {
                            it.message ?: it::class.simpleName ?: "Exception"
                        },
                    )
                }
            }
            errorJson(id, detail)
        }
    }

    private suspend fun handleProfileStatus(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing profile name")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val status = engine.status()
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("pubkey", status.pubkey)
                put("connected_relays", status.connectedRelays)
                put("key_package_valid", status.keyPackageValid)
                put("joined_rooms", json.encodeToJsonElement(status.joinedRooms))
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "status failed") }
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val elem = this[key] ?: return null
        if (elem is JsonNull) return null
        return runCatching { elem.jsonPrimitive }.getOrNull()?.takeIf { it.isString }?.contentOrNull
    }

    private suspend fun handleListRooms(id: String?, req: JsonObject): JsonObject {
        val rawName = req.stringOrNull("profile")
            ?: return errorJson(id, "missing profile name")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val localNamesByPubkey = engines.values.associate { it.pubkeyHex to it.config.name }
            val rooms = engine.listRooms(localNamesByPubkey)
            val envelopeBytes = buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("truncated", true)
                put("rooms", buildJsonArray {})
            }.toString().toByteArray(StandardCharsets.UTF_8).size
            val payloadBudget = (MAX_LIST_RESPONSE_BYTES - envelopeBytes).coerceAtLeast(0)
            val packed = ArrayList<JsonElement>(rooms.size)
            var bytesUsed = 0
            var truncatedByBytes = false
            for (room in rooms) {
                var elem = json.encodeToJsonElement(room)
                var elemBytes = elem.toString().toByteArray(StandardCharsets.UTF_8).size + (if (packed.isEmpty()) 0 else 1)
                if (elemBytes > payloadBudget) {
                    val trimmedRoom = room.copy(
                        description = room.description?.take(512),
                        relays = room.relays.take(8),
                        members = room.members.take(128),
                    )
                    elem = json.encodeToJsonElement(trimmedRoom)
                    elemBytes = elem.toString().toByteArray(StandardCharsets.UTF_8).size + (if (packed.isEmpty()) 0 else 1)
                    truncatedByBytes = true
                }
                if (elemBytes > payloadBudget) {
                    val minimalRoom = room.copy(
                        name = room.name?.take(128),
                        description = null,
                        relays = room.relays.take(4),
                        members = emptyList(),
                    )
                    elem = json.encodeToJsonElement(minimalRoom)
                    elemBytes = elem.toString().toByteArray(StandardCharsets.UTF_8).size + (if (packed.isEmpty()) 0 else 1)
                    truncatedByBytes = true
                }
                if (bytesUsed + elemBytes > payloadBudget) {
                    truncatedByBytes = true
                    break
                }
                packed += elem
                bytesUsed += elemBytes
            }
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("truncated", truncatedByBytes)
                put("rooms", buildJsonArray { packed.forEach { add(it) } })
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "list_rooms failed") }
    }

    private suspend fun handleListMessages(id: String?, req: JsonObject): JsonObject {
        val rawName = req.stringOrNull("profile")
            ?: return errorJson(id, "missing profile name")
        val roomId = req.stringOrNull("room_id")
            ?: return errorJson(id, "missing room_id")
        val threadRootEventId = req["thread_root_event_id"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching { elem.jsonPrimitive }.getOrNull()?.takeIf { it.isString }?.contentOrNull
                ?: return errorJson(id, "thread_root_event_id must be a string")
        }
        val since = req["since"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching { elem.jsonPrimitive }.getOrNull()?.takeIf { !it.isString }?.longOrNull
                ?: return errorJson(id, "since must be an integer unix timestamp")
        }
        val limit = req["limit"]?.takeUnless { it is JsonNull }?.let { elem ->
            val parsed = runCatching { elem.jsonPrimitive }.getOrNull()?.takeIf { !it.isString }?.intOrNull
                ?: return errorJson(id, "limit must be a positive integer")
            if (parsed <= 0) return errorJson(id, "limit must be a positive integer")
            parsed.coerceAtMost(BridgeMessageHistoryStore.MAX_QUERY_LIMIT)
        } ?: BridgeMessageHistoryStore.DEFAULT_QUERY_LIMIT
        val includeNotices = req["include_notices"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching { elem.jsonPrimitive }.getOrNull()?.takeIf { !it.isString }?.booleanOrNull
                ?: return errorJson(id, "include_notices must be a boolean")
        } ?: true

        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val result = engine.listMessages(
                roomId = roomId,
                threadRootEventId = threadRootEventId,
                since = since,
                limit = limit,
                includeNotices = includeNotices,
            )
            // Keep the complete serialized JSON-lines response (including caller id + envelope)
            // strictly within MAX_LIST_RESPONSE_BYTES (<= 64 KiB including newline) by packing
            // the newest matching messages first and setting `truncated = true` if older entries
            // do not fit.
            val normalizedRoomId = roomId.trim().lowercase()
            val envelopeBytes = buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("room_id", normalizedRoomId)
                put("truncated", true)
                put("messages", buildJsonArray {})
            }.toString().toByteArray(StandardCharsets.UTF_8).size
            val payloadBudget = (MAX_LIST_RESPONSE_BYTES - envelopeBytes).coerceAtLeast(0)
            val packedReversed = ArrayList<JsonElement>(result.messages.size)
            var bytesUsed = 0
            var truncatedByBytes = false
            for (msg in result.messages.asReversed()) {
                val sep = if (packedReversed.isEmpty()) 0 else 1
                var elem = json.encodeToJsonElement(msg)
                var elemBytes = elem.toString().toByteArray(StandardCharsets.UTF_8).size + sep
                if (elemBytes > payloadBudget) {
                    val clipped = msg.copy(text = msg.text.take(4096) + "…")
                    elem = json.encodeToJsonElement(clipped)
                    elemBytes = elem.toString().toByteArray(StandardCharsets.UTF_8).size + sep
                    truncatedByBytes = true
                }
                if (bytesUsed + elemBytes > payloadBudget) {
                    truncatedByBytes = true
                    break
                }
                packedReversed += elem
                bytesUsed += elemBytes
            }
            packedReversed.reverse()
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("room_id", normalizedRoomId)
                put("truncated", result.truncated || truncatedByBytes)
                put("messages", buildJsonArray { packedReversed.forEach { add(it) } })
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "list_messages failed") }
    }

    private suspend fun handlePublishPrReview(id: String?, req: JsonObject): JsonObject {
        val rawName = req.stringOrNull("profile")
            ?: return errorJson(id, "missing profile name")
        val repo = req.stringOrNull("repo")
            ?: return errorJson(id, "missing repo")
        val pr = req["pr"]?.let {
            runCatching { it.jsonPrimitive }.getOrNull()?.takeIf { prim -> !prim.isString }?.intOrNull
        } ?: return errorJson(id, "missing or invalid pr number")
        val commit = req.stringOrNull("commit")
            ?: return errorJson(id, "missing commit")
        val verdict = req.stringOrNull("verdict")
            ?: return errorJson(id, "missing verdict")
        val panel = req.stringOrNull("panel")
            ?: return errorJson(id, "missing panel")
        val summary = req.stringOrNull("summary")
            ?: return errorJson(id, "missing summary")

        val blocking = req["blocking"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching {
                elem.jsonArray.map { item ->
                    val obj = item.jsonObject
                    BridgePrReviewBlockingFinding(
                        severity = obj.stringOrNull("severity")
                            ?: throw IllegalArgumentException("blocking item missing severity"),
                        location = obj.stringOrNull("location")
                            ?: throw IllegalArgumentException("blocking item missing location"),
                        issue = obj.stringOrNull("issue")
                            ?: throw IllegalArgumentException("blocking item missing issue"),
                        fix = obj.stringOrNull("fix")
                            ?: throw IllegalArgumentException("blocking item missing fix"),
                    )
                }
            }.getOrElse { err ->
                return errorJson(id, "invalid blocking payload: ${err.message}")
            }
        } ?: emptyList()

        val nonBlocking = req["non_blocking"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching {
                elem.jsonArray.map { item ->
                    val obj = item.jsonObject
                    BridgePrReviewNonBlockingNote(
                        severity = obj.stringOrNull("severity")
                            ?: throw IllegalArgumentException("non_blocking item missing severity"),
                        location = obj.stringOrNull("location")
                            ?: throw IllegalArgumentException("non_blocking item missing location"),
                        note = obj.stringOrNull("note")
                            ?: throw IllegalArgumentException("non_blocking item missing note"),
                    )
                }
            }.getOrElse { err ->
                return errorJson(id, "invalid non_blocking payload: ${err.message}")
            }
        } ?: emptyList()

        val checks = req["checks"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching {
                elem.jsonArray.map { item ->
                    runCatching { item.jsonPrimitive }.getOrNull()?.takeIf { it.isString }?.contentOrNull
                        ?: throw IllegalArgumentException("checks entries must be strings")
                }
            }.getOrElse { err ->
                return errorJson(id, "invalid checks payload: ${err.message}")
            }
        } ?: emptyList()

        val relays = req["relays"]?.takeUnless { it is JsonNull }?.let { elem ->
            runCatching {
                elem.jsonArray.map { item ->
                    runCatching { item.jsonPrimitive }.getOrNull()?.takeIf { it.isString }?.contentOrNull
                        ?: throw IllegalArgumentException("relays entries must be strings")
                }
            }.getOrElse { err ->
                return errorJson(id, "invalid relays payload: ${err.message}")
            }
        } ?: emptyList()

        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")

        return runCatching {
            val published = engine.publishPrReview(
                BridgePrReviewRequest(
                    repo = repo,
                    pr = pr,
                    commit = commit,
                    verdict = verdict,
                    panel = panel,
                    summary = summary,
                    blocking = blocking,
                    nonBlocking = nonBlocking,
                    checks = checks,
                    relays = relays,
                ),
            )
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("event_id", published.signedEvent.id)
                put("pubkey", published.signedEvent.pubKey.lowercase())
                put("kind", published.signedEvent.kind)
                put("d_tag", published.dTag)
                put("accepted_relays", published.acceptedRelays)
                put("queued_retry_relays", published.queuedRetryRelays)
                put("signed_event_json", published.signedEvent.toJson())
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "publish_pr_review failed") }
    }

    private suspend fun handleSend(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing profile name")
        val roomId = req["room_id"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing room_id")
        val text = req["text"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing text")
        val threadRootEventId = req["thread_root_event_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val noticeKind = req["notice_kind"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val approval = req["approval"]?.let { elem ->
            runCatching {
                val obj = elem.jsonObject
                val requestId = obj["request_id"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("approval.request_id is required")
                val command = obj["command"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("approval.command is required")
                val reason = obj["reason"]?.jsonPrimitive?.contentOrNull ?: ""
                val choices = obj["choices"]?.jsonArray?.map {
                    it.jsonPrimitive.contentOrNull
                        ?: throw IllegalArgumentException("approval.choices entries must be strings")
                } ?: BridgeProfileEngine.VALID_APPROVAL_CHOICES
                val expiresAt = obj["expires_at"]?.let { expElem ->
                    expElem.jsonPrimitive.longOrNull
                        ?: throw IllegalArgumentException("approval.expires_at must be an integer unix timestamp")
                }
                BridgeApprovalPrompt(
                    requestId = requestId,
                    command = command,
                    reason = reason,
                    choices = choices,
                    expiresAt = expiresAt,
                )
            }.getOrElse { err ->
                return errorJson(id, "invalid approval payload: ${err.message}")
            }
        }
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val sent = engine.sendMessageWithReceipt(
                roomId = roomId,
                text = text,
                threadRootEventId = threadRootEventId,
                noticeKind = noticeKind,
                approval = approval,
            )
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("type", "ack")
                put("event_id", sent.groupEvent.id)
                put("rumor_id", sent.rumorId)
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "send failed") }
    }

    private fun dkgSessionPublicJson(s: StoredDkgSession): JsonObject = buildJsonObject {
        // Deliberately omits secretShare and round randoms so LLM tool callers can never read key material.
        put("session_id", s.id)
        put("transport", s.transport.name)
        put("chat_room_id", s.chatRoomId)
        put("coordinator_pubkey", s.coordinatorPubkey)
        put("threshold", s.threshold)
        put("participants", buildJsonArray { s.participants.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("approved", s.approved)
        put("stage", s.stage.name)
        s.subject?.let { put("subject", it) }
        s.thresholdPublicKey?.let { put("threshold_public_key", it) }
        s.derivedRoomId?.let { put("derived_room_id", it) }
        s.failureReason?.let { put("failure_reason", it) }
    }

    private fun frostSessionPublicJson(s: StoredFrostSession): JsonObject = buildJsonObject {
        put("session_id", s.id)
        put("transport", s.transport.name)
        put("chat_room_id", s.chatRoomId)
        put("coordinator_pubkey", s.coordinatorPubkey)
        put("dkg_session_id", s.dkgSessionId)
        put("threshold", s.threshold)
        put("participant_count", s.participantCount)
        put("signer_id", s.signerId)
        put("approved", s.approved)
        put("declined", s.declined)
        put("stage", s.stage.name)
        put("items", buildJsonArray {
            s.items.forEach { item ->
                add(buildJsonObject {
                    put("event_id", item.eventId)
                    put("unsigned_event_json", item.unsignedEventJson)
                    item.signature?.let { put("signature", it) }
                })
            }
        })
        put("signed_events_json", buildJsonArray {
            s.signedEventsJson.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
        })
        s.failureReason?.let { put("failure_reason", it) }
    }

    private suspend fun handleDkgList(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        val sessions = engine.listDkgSessions()
        return buildJsonObject {
            if (id != null) put("id", id)
            put("ok", true)
            put("sessions", buildJsonArray { sessions.forEach { add(dkgSessionPublicJson(it)) } })
        }
    }

    private suspend fun handleDkgPropose(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        val threshold = req["threshold"]?.jsonPrimitive?.intOrNull ?: return errorJson(id, "missing threshold")
        val participants = req["participants"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
            ?: return errorJson(id, "missing participants")
        val transportKind = when (req["transport"]?.jsonPrimitive?.contentOrNull?.uppercase()) {
            "MARMOT" -> BridgeFrostTransportKind.MARMOT
            else -> BridgeFrostTransportKind.NIP17
        }
        val roomId = req["room_id"]?.jsonPrimitive?.contentOrNull
            ?: (participants + engine.pubkeyHex).map { it.lowercase() }.sorted().joinToString(":")
        val subject = req["subject"]?.jsonPrimitive?.contentOrNull
        return runCatching {
            val session = engine.proposeDkg(transportKind, roomId, threshold, participants, subject)
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("session", dkgSessionPublicJson(session))
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "dkg_propose failed") }
    }

    private suspend fun handleDkgApprove(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val sessionId = req["session_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing session_id")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val session = engine.approveDkg(sessionId)
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("session", dkgSessionPublicJson(session))
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "dkg_approve failed") }
    }

    private suspend fun handleFrostList(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        val sessions = engine.listFrostSessions()
        return buildJsonObject {
            if (id != null) put("id", id)
            put("ok", true)
            put("sessions", buildJsonArray { sessions.forEach { add(frostSessionPublicJson(it)) } })
        }
    }

    private suspend fun handleFrostPropose(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val roomId = req["room_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing room_id")
        val kind = req["kind"]?.jsonPrimitive?.intOrNull ?: return errorJson(id, "missing kind")
        val content = req["content"]?.jsonPrimitive?.contentOrNull ?: ""
        val dkgSessionId = req["dkg_session_id"]?.jsonPrimitive?.contentOrNull
        val transportKind = when (req["transport"]?.jsonPrimitive?.contentOrNull?.uppercase()) {
            "NIP17" -> BridgeFrostTransportKind.NIP17
            else -> BridgeFrostTransportKind.MARMOT
        }
        val tags: Array<Array<String>> = req["tags"]?.jsonArray?.map { tagEl ->
            tagEl.jsonArray.map { it.jsonPrimitive.content }.toTypedArray()
        }?.toTypedArray() ?: emptyArray()
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val session = engine.proposeFrostSigning(
                transportKind = transportKind,
                chatRoomId = roomId,
                dkgSessionId = dkgSessionId,
                kind = kind,
                tags = tags,
                content = content,
            )
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("session", frostSessionPublicJson(session))
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "frost_propose failed") }
    }

    private suspend fun handleFrostApprove(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val sessionId = req["session_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing session_id")
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val session = engine.approveFrostSigning(sessionId)
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("session", frostSessionPublicJson(session))
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "frost_approve failed") }
    }

    private suspend fun handleFrostDecline(id: String?, req: JsonObject): JsonObject {
        val rawName = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val sessionId = req["session_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing session_id")
        val reason = req["reason"]?.jsonPrimitive?.contentOrNull ?: "Declined"
        val (name, engine) = lookupEngine(rawName)
        if (name == null) return errorJson(id, "invalid profile name: $rawName")
        if (engine == null) return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val session = engine.declineFrostSigning(sessionId, reason)
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("session", frostSessionPublicJson(session))
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "frost_decline failed") }
    }

    private fun errorJson(id: String?, message: String): JsonObject = buildJsonObject {
        if (id != null) put("id", id)
        put("ok", false)
        put("error", message.take(2000))
    }

    companion object {
        private const val MAX_LINE_BYTES = 64 * 1024
        internal const val MAX_IPC_ID_BYTES = 256
        internal const val MAX_LIST_RESPONSE_BYTES = MAX_LINE_BYTES - 1
        internal const val SUBSCRIBER_QUEUE_CAPACITY = 256
        internal const val DEFAULT_SUBSCRIBER_ACK_TIMEOUT_MS = 2_000L
        private val CANONICAL_PROFILE_NAME_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")

        /**
         * Validates that [raw] is a single canonical, non-special path component (no slashes,
         * backslashes, leading dots, `.` or `..`, whitespace, or NUL bytes).
         */
        internal fun validateCanonicalProfileName(raw: String?): String? {
            if (raw == null || raw.isEmpty()) return null
            if (raw == "." || raw == "..") return null
            if (!CANONICAL_PROFILE_NAME_REGEX.matches(raw)) return null
            if (raw.contains("..")) return null
            return raw
        }
    }
}
