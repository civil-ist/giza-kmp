package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.Crypto
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.MeshBroadcast
import mobi.giza.compose.database.model.MeshConversation
import mobi.giza.compose.database.model.MeshConversationMessage
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.toLowerHex
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Who a bitchat peer is, as their announce or session says (D14). */
class BitchatPeerKeys(noisePublicKey: ByteArray, signingPublicKey: ByteArray?, val nickname: String) {
    val noisePublicKey: ByteArray = noisePublicKey.copyOf()
    val signingPublicKey: ByteArray? = signingPublicKey?.copyOf()
    val fingerprint: String = fingerprintOf(noisePublicKey)

    companion object {
        fun fingerprintOf(noisePublicKey: ByteArray): String = Crypto.sha256(noisePublicKey).toLowerHex()

        fun fromHex(noisePublicKey: String, signingPublicKey: String?, nickname: String) =
            BitchatPeerKeys(noisePublicKey.hexToByteArray(), signingPublicKey?.hexToByteArray(), nickname)

        /** The peer id a fingerprint stands for: its first eight bytes. */
        fun peerIdOf(fingerprint: String): MeshId? = MeshId.parse(fingerprint.take(MeshId.SIZE * 2))
    }
}

/**
 * The bitchat conversations and the public channel, over [MeshConversationDao]
 * (docs/bluetooth-mesh.md, D14, D15): what arrives, what is queued, and what each line's state is.
 * No transport here: [BitchatChat] decides how a line travels. Nothing here touches Giza's rooms.
 *
 * Every write runs under one lock. Most of them read a row and write it back whole, so two at once
 * could undo each other: a line queued while a block commits must not write the conversation back
 * unblocked, and a message must not be filed after the block that should have stopped it.
 */
class BitchatConversations(
    private val database: GizaDatabase,
    private val now: () -> Instant,
    /** The person's disappearing policy in seconds, `0` for off; applied to Giza's copies only. */
    private val retentionSeconds: suspend (HexKey) -> Long = { 0 },
) {
    private val dao get() = database.meshConversationDao()
    private val writes = Mutex()

    /**
     * Held while a line of ours is sent, by every [BitchatChat] this profile's conversations ever
     * have: one made for the next day, or after a restart, must not send the same line another way
     * while the last one's send still waits on a relay. Blocking takes it too, so no send starts or
     * finishes on the other side of a block. Always taken before [writes], never after.
     */
    internal val delivery = Mutex()

    /** [block]'s writes as one transaction: a line and its conversation's timestamp land together or not at all. */
    private suspend fun <T> atomically(block: suspend () -> T): T =
        database.useWriterConnection { it.immediateTransaction { block() } }

    sealed interface Inbound {
        /** A line to show, new or grown by a later part. */
        class Message(val conversation: MeshConversation, val message: MeshConversationMessage, val isNew: Boolean) : Inbound

        /** Their favourite or unfavourite, applied to the conversation; no line. */
        class Favourite(val conversation: MeshConversation) : Inbound

        /** Already here: acknowledged again, since their copy of our receipt may have been lost. */
        data object Duplicate : Inbound

        /** Blocked, too large, or a favourite that did not verify. */
        data object Ignored : Inbound
    }

    suspend fun conversation(userPublicKey: HexKey, fingerprint: String): MeshConversation? = dao.get(userPublicKey, fingerprint)

    fun observeConversations(userPublicKey: HexKey): Flow<List<MeshConversation>> = dao.observeAll(userPublicKey)

    fun observeConversation(userPublicKey: HexKey, fingerprint: String): Flow<MeshConversation?> = dao.observe(userPublicKey, fingerprint)

    fun observeMessages(userPublicKey: HexKey, fingerprint: String): Flow<List<MeshConversationMessage>> =
        dao.observeMessages(userPublicKey, fingerprint)

    fun observeBroadcasts(userPublicKey: HexKey): Flow<List<MeshBroadcast>> = dao.observeBroadcasts(userPublicKey)

    /** The conversation with [peer], made if this is the first time; its nickname and keys kept fresh. */
    suspend fun ensure(userPublicKey: HexKey, peer: BitchatPeerKeys): MeshConversation = writes.withLock { ensureLocked(userPublicKey, peer) }

    private suspend fun ensureLocked(userPublicKey: HexKey, peer: BitchatPeerKeys): MeshConversation {
        val at = now()
        val existing = dao.get(userPublicKey, peer.fingerprint)
        val fresh = existing?.copy(
            nickname = peer.nickname.ifEmpty { existing.nickname },
            signingPublicKey = peer.signingPublicKey?.toLowerHex() ?: existing.signingPublicKey,
            updatedAt = at,
        ) ?: MeshConversation(
            userPublicKey = userPublicKey,
            fingerprint = peer.fingerprint,
            noisePublicKey = peer.noisePublicKey.toLowerHex(),
            signingPublicKey = peer.signingPublicKey?.toLowerHex(),
            nickname = peer.nickname,
            createdAt = at,
        )
        if (fresh != existing) dao.upsert(fresh)
        return fresh
    }

    /** The favourite whose verified notice named [nostrPublicKey]; null for anyone else. */
    suspend fun byNostrKey(userPublicKey: HexKey, nostrPublicKey: HexKey): MeshConversation? = dao.byNostrKey(userPublicKey, nostrPublicKey)

    suspend fun isBlocked(userPublicKey: HexKey, fingerprint: String): Boolean = dao.get(userPublicKey, fingerprint)?.blocked == true

    /**
     * A private message from [peer] over [transport]. A favourite is verified against [peer]'s own
     * Noise key, so a relayed or forwarded notice for someone else binds nothing. The parts of a split
     * message (`id`, `id#2` …) are one line, filed by part number: each counts once, in order, and
     * whichever comes first starts the line.
     */
    suspend fun receive(
        userPublicKey: HexKey,
        peer: BitchatPeerKeys,
        message: BitchatPrivateMessage,
        transport: String,
        sentAt: Instant,
    ): Inbound = writes.withLock {
        if (dao.get(userPublicKey, peer.fingerprint)?.blocked == true) return@withLock Inbound.Ignored
        val conversation = ensureLocked(userPublicKey, peer)
        if (message.content.startsWith(FAVORITE_PREFIX) || BitchatFavorites.isUnfavorite(message.content)) {
            return@withLock favourite(conversation, peer, message.content)
        }
        // `id#1` is the first part, the same as a bare `id`.
        val split = PART.matchEntire(message.messageId)?.let { m -> m.groupValues[2].toIntOrNull()?.takeIf { it >= 1 }?.let { m.groupValues[1] to it } }
        val (baseId, number) = split ?: (message.messageId to 1)
        val existing = dao.message(userPublicKey, peer.fingerprint, baseId, isMine = false)
        if (existing != null) return@withLock addPart(conversation, existing, number, message.content)
        if (message.content.length > MAX_ASSEMBLED_CHARS) return@withLock Inbound.Ignored
        val at = now()
        val parts = if (split != null) mapOf(number to message.content) else null
        val row = MeshConversationMessage(
            userPublicKey = userPublicKey,
            fingerprint = peer.fingerprint,
            messageId = baseId,
            isMine = false,
            content = message.content,
            state = MeshConversationMessage.RECEIVED,
            transport = transport,
            sentAt = sentAt,
            createdAt = at,
            expiresAt = expiryFor(userPublicKey, at),
            parts = parts?.let(::encodeParts),
        )
        val touched = conversation.copy(lastMessageAt = at, updatedAt = at)
        val id = atomically {
            dao.insertMessage(row).also { if (it != -1L) dao.upsert(touched) }
        }
        if (id == -1L) return@withLock Inbound.Duplicate
        Inbound.Message(touched, row.copy(id = id), isNew = true)
    }

    /** Part [number] of a line already here; a part it has is a duplicate, and past the caps it is refused. */
    private suspend fun addPart(conversation: MeshConversation, line: MeshConversationMessage, number: Int, text: String): Inbound {
        // Parts that no longer read are kept as one, rather than lost.
        val parts = line.parts?.let(::decodeParts)?.takeIf { it.isNotEmpty() } ?: mapOf(1 to line.content)
        if (number in parts) return Inbound.Duplicate
        val grown = parts + (number to text)
        val content = grown.toSortedMap().values.joinToString("")
        if (grown.size > MAX_PARTS || content.length > MAX_ASSEMBLED_CHARS) return Inbound.Ignored
        dao.setParts(line.id, content, encodeParts(grown))
        return Inbound.Message(conversation, line.copy(content = content, parts = encodeParts(grown)), isNew = false)
    }

    private suspend fun favourite(conversation: MeshConversation, peer: BitchatPeerKeys, content: String): Inbound {
        val at = now()
        val updated = if (BitchatFavorites.isUnfavorite(content)) {
            conversation.copy(favouritedMe = false, updatedAt = at)
        } else {
            val claim = BitchatFavorites.parse(content, expectedNoise = peer.noisePublicKey) ?: return Inbound.Ignored
            conversation.copy(favouritedMe = true, theirNostrPublicKey = claim.npubHex, updatedAt = at)
        }
        dao.upsert(updated)
        return Inbound.Favourite(updated)
    }

    /** Their delivered or read receipt for one of ours; a part's receipt counts for the message. */
    suspend fun receipt(userPublicKey: HexKey, fingerprint: String, messageId: String, read: Boolean): Boolean = writes.withLock {
        if (dao.get(userPublicKey, fingerprint)?.blocked == true) return@withLock false
        val id = PART.matchEntire(messageId)?.groupValues?.get(1) ?: messageId
        val state = if (read) MeshConversationMessage.READ else MeshConversationMessage.DELIVERED
        dao.advance(userPublicKey, fingerprint, id, state, rank(state), transport = null) > 0
    }

    /**
     * A line the person wrote, waiting for a transport. Null when [OUTBOX_LIMIT] already wait for this
     * peer (D14), so the screen can say so instead of dropping it.
     */
    @OptIn(ExperimentalUuidApi::class)
    suspend fun queue(userPublicKey: HexKey, fingerprint: String, content: String): MeshConversationMessage? = writes.withLock {
        val conversation = dao.get(userPublicKey, fingerprint) ?: return@withLock null
        if (conversation.blocked) return@withLock null
        if (dao.countQueued(userPublicKey, fingerprint) >= OUTBOX_LIMIT) return@withLock null
        val at = now()
        val row = MeshConversationMessage(
            userPublicKey = userPublicKey,
            fingerprint = fingerprint,
            messageId = Uuid.random().toString().uppercase(),
            isMine = true,
            content = content,
            state = MeshConversationMessage.QUEUED,
            sentAt = at,
            createdAt = at,
            expiresAt = expiryFor(userPublicKey, at),
        )
        val id = atomically {
            dao.insertMessage(row).also { dao.upsert(conversation.copy(lastMessageAt = at, updatedAt = at)) }
        }
        row.copy(id = id)
    }

    /** Commits [line] to [transport] before it is sent; false when it is already going the other way. */
    suspend fun claim(line: MeshConversationMessage, transport: String): Boolean = writes.withLock { dao.claimTransport(line.id, transport) > 0 }

    /** Frees [line] for either way again, once nothing of it went. */
    suspend fun release(line: MeshConversationMessage, transport: String) = writes.withLock { dao.releaseTransport(line.id, transport) }

    /** One of ours, by its id, as it stands now. */
    suspend fun mine(userPublicKey: HexKey, fingerprint: String, messageId: String): MeshConversationMessage? =
        dao.message(userPublicKey, fingerprint, messageId, isMine = true)

    suspend fun sent(userPublicKey: HexKey, fingerprint: String, messageId: String, transport: String) = writes.withLock {
        dao.advance(userPublicKey, fingerprint, messageId, MeshConversationMessage.SENT, rank(MeshConversationMessage.SENT), transport)
    }

    suspend fun outbox(userPublicKey: HexKey, fingerprint: String): List<MeshConversationMessage> = dao.queued(userPublicKey, fingerprint)

    suspend fun peersWithOutbox(userPublicKey: HexKey): List<String> = dao.fingerprintsWithQueued(userPublicKey)

    suspend fun setFavourite(userPublicKey: HexKey, fingerprint: String, on: Boolean): MeshConversation? =
        update(userPublicKey, fingerprint) { it.copy(favouritedByMe = on) }

    suspend fun noteFavouriteSent(userPublicKey: HexKey, fingerprint: String, said: Boolean) {
        update(userPublicKey, fingerprint) { it.copy(favouriteNotified = said) }
    }

    /** Blocking also forgets their public posts; unblocking shows nothing that was missed. */
    suspend fun setBlocked(userPublicKey: HexKey, peer: BitchatPeerKeys, on: Boolean) = delivery.withLock { writes.withLock {
        val conversation = ensureLocked(userPublicKey, peer)
        dao.upsert(conversation.copy(blocked = on, updatedAt = now()))
        if (on) dao.deleteBroadcastsFrom(userPublicKey, peer.fingerprint)
    } }

    /** A `0x53` claim (D13): noted for display; nothing keys on it. */
    suspend fun noteClaim(userPublicKey: HexKey, fingerprint: String, npub: HexKey) {
        update(userPublicKey, fingerprint) { if (it.claimedNpub == npub) it else it.copy(claimedNpub = npub) }
    }

    /** Theirs up to [upToId] that the person has now seen, marked read; returned for read receipts. */
    suspend fun markRead(userPublicKey: HexKey, fingerprint: String, upToId: Long): List<MeshConversationMessage> = writes.withLock {
        dao.markRead(userPublicKey, fingerprint, upToId)
        val unread = dao.unreadTheirs(userPublicKey, fingerprint, upToId)
        if (unread.isNotEmpty()) dao.markTheirsRead(unread.map { it.id })
        unread
    }

    // ── The public channel (D15) ──

    /** A verified post; false for a blocked sender or one already here. */
    suspend fun receiveBroadcast(userPublicKey: HexKey, senderPeerId: MeshId, senderFingerprint: String?, nickname: String, content: String, sentAtMs: Long): Boolean = writes.withLock {
        if (senderFingerprint != null && dao.get(userPublicKey, senderFingerprint)?.blocked == true) return@withLock false
        dao.insertBroadcast(
            MeshBroadcast(
                userPublicKey = userPublicKey, senderPeerId = senderPeerId.hex, senderFingerprint = senderFingerprint,
                nickname = nickname, content = content, isMine = false, sentAtMs = sentAtMs, receivedAt = now(),
            ),
        ) != -1L
    }

    suspend fun recordPost(userPublicKey: HexKey, ourPeerId: MeshId, nickname: String, content: String, sentAtMs: Long) = writes.withLock {
        dao.insertBroadcast(
            MeshBroadcast(
                userPublicKey = userPublicKey, senderPeerId = ourPeerId.hex, senderFingerprint = null,
                nickname = nickname, content = content, isMine = true, sentAtMs = sentAtMs, receivedAt = now(),
            ),
        )
    }

    /** Expired copies go, queued lines older than a day fail, and the public channel keeps a day. */
    suspend fun sweep() = writes.withLock {
        val at = now()
        dao.deleteExpiredMessages(at)
        dao.failQueuedBefore(at - OUTBOX_KEEPS)
        dao.deleteBroadcastsBefore(at - BROADCAST_KEEPS)
        dao.trimBroadcasts(BROADCAST_CAP)
    }

    private suspend fun update(userPublicKey: HexKey, fingerprint: String, change: (MeshConversation) -> MeshConversation): MeshConversation? = writes.withLock {
        val existing = dao.get(userPublicKey, fingerprint) ?: return@withLock null
        val updated = change(existing)
        if (updated != existing) dao.upsert(updated.copy(updatedAt = now()))
        updated
    }

    private suspend fun expiryFor(userPublicKey: HexKey, at: Instant): Instant? =
        retentionSeconds(userPublicKey).takeIf { it > 0 }?.let { at + it.seconds }

    companion object {
        const val OUTBOX_LIMIT: Int = 100
        val OUTBOX_KEEPS: Duration = 24.hours
        val BROADCAST_KEEPS: Duration = 24.hours
        const val BROADCAST_CAP: Int = 1_000
        private const val FAVORITE_PREFIX = "[FAVORITED]"
        private val PART = Regex("^(.+)#(\\d+)$")

        /** bitchat splits at 255 bytes a part; this is a long letter, and far past anything it sends. */
        const val MAX_PARTS: Int = 64
        const val MAX_ASSEMBLED_CHARS: Int = 16_384
        private val partsJson = Json
        private val partsSerializer = MapSerializer(Int.serializer(), String.serializer())

        internal fun encodeParts(parts: Map<Int, String>): String = partsJson.encodeToString(partsSerializer, parts)

        internal fun decodeParts(json: String): Map<Int, String> = runCatching { partsJson.decodeFromString(partsSerializer, json) }.getOrDefault(emptyMap())

        internal fun rank(state: String): Int = when (state) {
            MeshConversationMessage.QUEUED, MeshConversationMessage.FAILED -> 0
            MeshConversationMessage.SENT -> 1
            MeshConversationMessage.DELIVERED -> 2
            else -> 3
        }
    }
}
