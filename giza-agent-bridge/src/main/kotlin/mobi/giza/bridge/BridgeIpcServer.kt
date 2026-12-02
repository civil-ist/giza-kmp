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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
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
                        val engine = BridgeProfileEngine(cfg, transport, ::broadcastInbound, ::broadcastFrostNotification)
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
        broadcastRawLine(message.profile, line)
    }

    private suspend fun broadcastFrostNotification(note: BridgeFrostNotification) {
        val line = json.encodeToString(note)
        broadcastRawLine(note.profile, line)
    }

    private suspend fun broadcastRawLine(profile: String, line: String) {
        val dead = mutableListOf<SubscriberSink>()
        for (sink in subscribers) {
            if (sink.profileFilter != null && sink.profileFilter != profile) continue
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
                    "dkg_list" -> handleDkgList(id, req)
                    "dkg_propose" -> handleDkgPropose(id, req)
                    "dkg_approve" -> handleDkgApprove(id, req)
                    "frost_list" -> handleFrostList(id, req)
                    "frost_propose" -> handleFrostPropose(id, req)
                    "frost_approve" -> handleFrostApprove(id, req)
                    "frost_decline" -> handleFrostDecline(id, req)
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
                BridgeProfileEngine(cfg, transport, ::broadcastInbound, ::broadcastFrostNotification)
            }
            val (status, toPublish) = engine.prepareStart()
            scope.launch(Dispatchers.IO) {
                runCatching { engine.publishEvents(toPublish) }
                    .onFailure { logger.w("Async startup publish for $name failed: ${it.message}") }
            }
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
        val threadRootEventId = req["thread_root_event_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
        return runCatching {
            val sent = engine.sendMessage(roomId, text, threadRootEventId = threadRootEventId)
            buildJsonObject {
                if (id != null) put("id", id)
                put("ok", true)
                put("type", "ack")
                put("event_id", sent.id)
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
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
        val sessions = engine.listDkgSessions()
        return buildJsonObject {
            if (id != null) put("id", id)
            put("ok", true)
            put("sessions", buildJsonArray { sessions.forEach { add(dkgSessionPublicJson(it)) } })
        }
    }

    private suspend fun handleDkgPropose(id: String?, req: JsonObject): JsonObject {
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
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
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val sessionId = req["session_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing session_id")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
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
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
        val sessions = engine.listFrostSessions()
        return buildJsonObject {
            if (id != null) put("id", id)
            put("ok", true)
            put("sessions", buildJsonArray { sessions.forEach { add(frostSessionPublicJson(it)) } })
        }
    }

    private suspend fun handleFrostPropose(id: String?, req: JsonObject): JsonObject {
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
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
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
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
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val sessionId = req["session_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing session_id")
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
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
        val name = req["profile"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing profile name")
        val sessionId = req["session_id"]?.jsonPrimitive?.contentOrNull ?: return errorJson(id, "missing session_id")
        val reason = req["reason"]?.jsonPrimitive?.contentOrNull ?: "Declined"
        val engine = engines[name] ?: return errorJson(id, "profile not loaded: $name")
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
    }
}
