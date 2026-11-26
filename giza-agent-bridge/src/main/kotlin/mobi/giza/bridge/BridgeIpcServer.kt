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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
) {
    private val logger = Logger.withTag("BridgeIpcServer")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val engines = ConcurrentHashMap<String, BridgeProfileEngine>()
    private val subscribers = CopyOnWriteArrayList<SubscriberSink>()
    private var serverChannel: ServerSocketChannel? = null
    private var acceptJob: Job? = null

    private class SubscriberSink(
        val profileFilter: String?,
        private val writer: BufferedWriter,
        private val writeMutex: Mutex = Mutex(),
    ) {
        suspend fun sendLine(line: String): Boolean = writeMutex.withLock {
            runCatching {
                writer.write(line)
                writer.newLine()
                writer.flush()
            }.isSuccess
        }
    }

    suspend fun loadExistingProfiles() {
        val dir = profilesRoot.resolve("profiles")
        if (!Files.isDirectory(dir)) return
        Files.list(dir).use { stream ->
            stream.filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }
                .forEach { profileDir ->
                    val name = profileDir.fileName.toString()
                    runCatching {
                        val cfg = BridgeProfileConfig.loadFromProfileDir(profileDir) ?: return@forEach
                        val engine = BridgeProfileEngine(cfg, transport, ::broadcastInbound)
                        engines[name] = engine
                        scope.launch {
                            runCatching { engine.start() }
                                .onFailure { logger.e("Failed to start profile $name", it) }
                        }
                    }.onFailure { logger.w("Skipping profile $name: ${it.message}") }
                }
        }
    }

    fun startServer() {
        socketPath.parent?.let { Files.createDirectories(it) }
        Files.deleteIfExists(socketPath)
        val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        channel.bind(UnixDomainSocketAddress.of(socketPath))
        runCatching {
            Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"))
        }
        serverChannel = channel
        logger.i("Listening on Unix socket $socketPath")
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && channel.isOpen) {
                val client = runCatching { channel.accept() }.getOrNull() ?: break
                launch(Dispatchers.IO) { handleClient(client) }
            }
        }
    }

    suspend fun stop() {
        acceptJob?.cancel()
        runCatching { serverChannel?.close() }
        Files.deleteIfExists(socketPath)
    }

    private suspend fun broadcastInbound(message: BridgeInboundMessage) {
        val line = json.encodeToString(message)
        val dead = mutableListOf<SubscriberSink>()
        for (sink in subscribers) {
            if (sink.profileFilter != null && sink.profileFilter != message.profile) continue
            if (!sink.sendLine(line)) {
                dead += sink
            }
        }
        subscribers.removeAll(dead)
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
                val id = req["id"]?.jsonPrimitive?.contentOrNull
                val op = req["op"]?.jsonPrimitive?.contentOrNull ?: req["type"]?.jsonPrimitive?.contentOrNull
                val response = when (op) {
                    "reload_profile" -> handleReloadProfile(id, req)
                    "profile_status" -> handleProfileStatus(id, req)
                    "send" -> handleSend(id, req)
                    "subscribe" -> {
                        val profileFilter = req["profile"]?.jsonPrimitive?.contentOrNull
                        val sink = SubscriberSink(profileFilter, writer, writeMutex)
                        registeredSink?.let { subscribers.remove(it) }
                        registeredSink = sink
                        subscribers.add(sink)
                        buildJsonObject {
                            if (id != null) put("id", id)
                            put("ok", true)
                            put("subscribed", profileFilter ?: "*")
                        }
                    }
                    else -> buildJsonObject {
                        if (id != null) put("id", id)
                        put("ok", false)
                        put("error", "unknown IPC operation: $op")
                    }
                }
                sendResponse(writer, writeMutex, response)
            }
        } catch (e: Exception) {
            logger.d("IPC client disconnected: ${e.message}")
        } finally {
            registeredSink?.let { subscribers.remove(it) }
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
        val name = req["profile"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing profile name")
        val profileDir = profilesRoot.resolve("profiles").resolve(name)
        return runCatching {
            val cfg = BridgeProfileConfig.loadFromProfileDir(profileDir)
                ?: throw IllegalArgumentException("Profile $name is not a valid giza profile")
            val engine = engines.computeIfAbsent(name) {
                BridgeProfileEngine(cfg, transport, ::broadcastInbound)
            }
            val status = engine.start()
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("pubkey", status.pubkey)
                put("key_package_published", status.keyPackageValid)
                put("connected_relays", status.connectedRelays)
                put("rooms", status.joinedRooms.size)
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "reload failed") }
    }

    private suspend fun handleProfileStatus(id: String?, req: JsonObject): JsonObject {
        val name = req["profile"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing profile name")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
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

    private suspend fun handleSend(id: String?, req: JsonObject): JsonObject {
        val name = req["profile"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing profile name")
        val roomId = req["room_id"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing room_id")
        val text = req["text"]?.jsonPrimitive?.contentOrNull
            ?: return errorJson(id, "missing text")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val sent = engine.sendMessage(roomId, text)
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("type", "ack")
                put("event_id", sent.id)
            }
        }.getOrElse { err -> errorJson(id, err.message ?: "send failed") }
    }

    private fun errorJson(id: String?, message: String): JsonObject = buildJsonObject {
        if (id != null) put("id", id)
        put("ok", false)
        put("error", message.take(2000))
    }

    companion object {
        private const val MAX_LINE_BYTES = 64 * 1024
    }
}
