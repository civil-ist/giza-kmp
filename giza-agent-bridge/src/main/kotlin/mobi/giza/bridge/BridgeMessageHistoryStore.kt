package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BridgeStoredMessage(
    @SerialName("room_id") val roomId: String,
    @SerialName("routing_id") val routingId: String,
    @SerialName("is_dm") val isDm: Boolean,
    @SerialName("event_id") val eventId: String,
    @SerialName("sender_pubkey") val senderPubkey: String,
    @SerialName("created_at") val createdAt: Long,
    val text: String,
    @SerialName("thread_root_event_id") val threadRootEventId: String? = null,
    @SerialName("reply_to_event_id") val replyToEventId: String? = null,
    @SerialName("notice_kind") val noticeKind: String? = null,
    @SerialName("is_mentioned") val isMentioned: Boolean = false,
) {
    override fun toString(): String =
        "BridgeStoredMessage(roomId=${roomId.take(8)}…, eventId=${eventId.take(8)}…, " +
            "sender=${senderPubkey.take(8)}…, createdAt=$createdAt, noticeKind=$noticeKind, " +
            "text=<redacted len=${text.length}>)"
}

@Serializable
data class BridgeRoomMemberInfo(
    val pubkey: String,
    val name: String? = null,
)

@Serializable
data class BridgeRoomDirectoryEntry(
    @SerialName("room_id") val roomId: String,
    @SerialName("routing_id") val routingId: String,
    val name: String? = null,
    val description: String? = null,
    @SerialName("is_dm") val isDm: Boolean,
    val epoch: Long,
    val governed: Boolean,
    val relays: List<String> = emptyList(),
    @SerialName("member_count") val memberCount: Int,
    val members: List<BridgeRoomMemberInfo> = emptyList(),
)

data class BridgeMessageHistoryQueryResult(
    val messages: List<BridgeStoredMessage>,
    val truncated: Boolean,
)

@Serializable
private data class PersistedMessageHistory(
    val version: Int = 1,
    val rooms: Map<String, List<BridgeStoredMessage>> = emptyMap(),
)

/**
 * Crash-durable, mode-0600, bounded per-room ring buffer of decrypted chat messages for a single
 * bridge profile (`message-history.json`).
 *
 * Kept strictly separate from `bridge-state.json` (MLS keys/ratchets) and
 * `inbound-delivery-state.json` (subscriber delivery outbox / command approvals) so chat history
 * reads and ring-buffer eviction never disturb cryptographic or approval settlement state.
 *
 * Caller MUST hold [BridgeProfileEngine.mutex].
 */
class BridgeMessageHistoryStore(
    private val stateDir: Path,
    private val maxRooms: Int = MAX_ROOMS,
    private val maxMessagesPerRoom: Int = MAX_MESSAGES_PER_ROOM,
    private val maxStoredTextChars: Int = MAX_STORED_TEXT_CHARS,
) {
    private val logger = Logger.withTag("BridgeMessageHistoryStore")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }
    private val historyFile: Path = stateDir.resolve("message-history.json")
    private var state: PersistedMessageHistory = load()
    internal var onBeforePersist: (() -> Unit)? = null

    init {
        require(maxRooms >= 1) { "maxRooms must be positive" }
        require(maxMessagesPerRoom >= 1) { "maxMessagesPerRoom must be positive" }
        require(maxStoredTextChars >= 16) { "maxStoredTextChars must be at least 16" }
    }

    private fun load(): PersistedMessageHistory {
        if (!Files.exists(historyFile)) return PersistedMessageHistory()
        if (!Files.isRegularFile(historyFile)) {
            throw IllegalStateException("Message history path is not a regular file: $historyFile")
        }
        return runCatching {
            json.decodeFromString<PersistedMessageHistory>(Files.readString(historyFile))
        }.getOrElse { err ->
            logger.w("Recovering from corrupt disposable message-history.json (${err::class.simpleName ?: "Exception"})")
            PersistedMessageHistory()
        }
    }

    private fun persist(nextState: PersistedMessageHistory) {
        onBeforePersist?.invoke()
        BridgeDurableFiles.atomicWriteDurable(
            dir = stateDir,
            target = historyFile,
            tmpPrefix = ".message-history.",
            content = json.encodeToString(nextState),
        )
        state = nextState
    }

    fun record(
        message: BridgeStoredMessage,
        activeRoomIds: Set<String> = emptySet(),
    ): Boolean {
        val roomKey = message.roomId.trim().lowercase()
        val eventKey = message.eventId.trim().lowercase()
        if (roomKey.isEmpty() || eventKey.isEmpty()) return false

        val existing = state.rooms[roomKey].orEmpty()
        if (existing.any { it.eventId.equals(eventKey, ignoreCase = true) }) {
            return false
        }

        val boundedText = truncateTextToMaxBytes(message.text, maxStoredTextChars, MAX_STORED_TEXT_UTF8_BYTES)
        val normalized = message.copy(
            roomId = roomKey,
            routingId = message.routingId.trim().lowercase(),
            eventId = eventKey,
            senderPubkey = message.senderPubkey.trim().lowercase(),
            text = boundedText,
            threadRootEventId = message.threadRootEventId?.trim()?.lowercase()?.ifEmpty { null },
            replyToEventId = message.replyToEventId?.trim()?.lowercase()?.ifEmpty { null },
            noticeKind = message.noticeKind?.trim()?.lowercase()?.ifEmpty { null },
        )

        val updatedRoom = (existing + normalized)
            .sortedBy { it.createdAt }
            .takeLast(maxMessagesPerRoom)

        val nextRooms = LinkedHashMap(state.rooms)
        nextRooms[roomKey] = updatedRoom

        if (nextRooms.size > maxRooms) {
            val activeLower = activeRoomIds.mapTo(HashSet()) { it.lowercase() }
            while (nextRooms.size > maxRooms) {
                val evictKey = nextRooms.entries
                    .asSequence()
                    .filter { it.key != roomKey }
                    .sortedWith(
                        compareBy<Map.Entry<String, List<BridgeStoredMessage>>> { it.key in activeLower }
                            .thenBy { it.value.lastOrNull()?.createdAt ?: Long.MIN_VALUE }
                            .thenBy { it.key },
                    )
                    .firstOrNull()
                    ?.key
                    ?: break
                nextRooms.remove(evictKey)
            }
        }

        persist(state.copy(rooms = nextRooms))
        return true
    }

    fun deleteRoom(roomId: HexKey) {
        val roomKey = roomId.trim().lowercase()
        if (roomKey !in state.rooms) return
        persist(state.copy(rooms = state.rooms - roomKey))
    }

    fun query(
        roomId: HexKey,
        threadRootEventId: HexKey? = null,
        since: Long? = null,
        limit: Int = DEFAULT_QUERY_LIMIT,
        includeNotices: Boolean = true,
    ): BridgeMessageHistoryQueryResult {
        val roomKey = roomId.trim().lowercase()
        val normThread = threadRootEventId?.trim()?.lowercase()?.ifEmpty { null }
        val boundedLimit = limit.coerceIn(1, MAX_QUERY_LIMIT)
        val raw = state.rooms[roomKey].orEmpty()
        if (raw.isEmpty()) {
            return BridgeMessageHistoryQueryResult(messages = emptyList(), truncated = false)
        }
        val filtered = raw.filter { msg ->
            if (normThread != null && msg.threadRootEventId != normThread && msg.eventId != normThread) {
                return@filter false
            }
            if (since != null && msg.createdAt < since) {
                return@filter false
            }
            if (!includeNotices && msg.noticeKind != null) {
                return@filter false
            }
            true
        }
        val truncated = filtered.size > boundedLimit
        return BridgeMessageHistoryQueryResult(
            messages = filtered.takeLast(boundedLimit),
            truncated = truncated,
        )
    }

    companion object {
        internal const val MAX_ROOMS = 64
        internal const val MAX_MESSAGES_PER_ROOM = 500
        internal const val MAX_STORED_TEXT_CHARS = 8_192
        internal const val MAX_STORED_TEXT_UTF8_BYTES = 16_384
        internal const val DEFAULT_QUERY_LIMIT = 50
        internal const val MAX_QUERY_LIMIT = 200

        private fun truncateTextToMaxBytes(text: String, maxChars: Int, maxUtf8Bytes: Int): String {
            val charBounded = if (text.length > maxChars) text.take(maxChars - 1) + "…" else text
            val utf8 = charBounded.encodeToByteArray()
            if (utf8.size <= maxUtf8Bytes) return charBounded
            val ellipsisBytes = "…".encodeToByteArray().size
            val budget = (maxUtf8Bytes - ellipsisBytes).coerceAtLeast(1)
            val sb = StringBuilder()
            var used = 0
            var i = 0
            while (i < charBounded.length) {
                val cp = charBounded.codePointAt(i)
                val cpLen = Character.charCount(cp)
                val cpBytes = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (used + cpBytes > budget) break
                sb.appendCodePoint(cp)
                used += cpBytes
                i += cpLen
            }
            sb.append('…')
            return sb.toString()
        }
    }
}
