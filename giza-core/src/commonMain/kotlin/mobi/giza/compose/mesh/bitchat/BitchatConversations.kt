package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.Crypto
import kotlinx.coroutines.flow.Flow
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
 */
class BitchatConversations(
    private val database: GizaDatabase,
    private val now: () -> Instant,
    /** The person's disappearing policy in seconds, `0` for off; applied to Giza's copies only. */
    private val retentionSeconds: suspend (HexKey) -> Long = { 0 },
) {
    private val dao get() = database.meshConversationDao()

    sealed interface Inbound {
        /** A line to show, new or grown by a later part. */
        class Message(val conversation: MeshConversation, val message: MeshConversationMessage, val isNew: Boolean) : Inbound

        /** Their favourite or unfavourite, applied to the conversation; no line. */
        class Favourite(val conversation: MeshConversation) : Inbound

        /** Already here, blocked, or a favourite that did not verify. */
        data object Ignored : Inbound
    }

    suspend fun conversation(userPublicKey: HexKey, fingerprint: String): MeshConversation? = dao.get(userPublicKey, fingerprint)

    fun observeConversations(userPublicKey: HexKey): Flow<List<MeshConversation>> = dao.observeAll(userPublicKey)

    fun observeConversation(userPublicKey: HexKey, fingerprint: String): Flow<MeshConversation?> = dao.observe(userPublicKey, fingerprint)

    fun observeMessages(userPublicKey: HexKey, fingerprint: String): Flow<List<MeshConversationMessage>> =
        dao.observeMessages(userPublicKey, fingerprint)

    fun observeBroadcasts(userPublicKey: HexKey): Flow<List<MeshBroadcast>> = dao.observeBroadcasts(userPublicKey)

    /** The conversation with [peer], made if this is the first time; its nickname and keys kept fresh. */
    suspend fun ensure(userPublicKey: HexKey, peer: BitchatPeerKeys): MeshConversation {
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
     * Noise key, so a relayed or forwarded notice for someone else binds nothing. A later part of a
     * split message (`id#2` …) grows the first part's line.
     */
    suspend fun receive(
        userPublicKey: HexKey,
        peer: BitchatPeerKeys,
        message: BitchatPrivateMessage,
        transport: String,
        sentAt: Instant,
    ): Inbound {
        if (isBlocked(userPublicKey, peer.fingerprint)) return Inbound.Ignored
        val conversation = ensure(userPublicKey, peer)
        if (message.content.startsWith(FAVORITE_PREFIX) || BitchatFavorites.isUnfavorite(message.content)) {
            return favourite(conversation, peer, message.content)
        }
        val part = PART.matchEntire(message.messageId)
        if (part != null && (part.groupValues[2].toIntOrNull() ?: 0) >= 2) {
            val first = dao.message(userPublicKey, peer.fingerprint, part.groupValues[1], isMine = false)
            if (first != null) {
                dao.append(first.id, message.content)
                return Inbound.Message(conversation, first.copy(content = first.content + message.content), isNew = false)
            }
        }
        val at = now()
        val row = MeshConversationMessage(
            userPublicKey = userPublicKey,
            fingerprint = peer.fingerprint,
            messageId = message.messageId,
            isMine = false,
            content = message.content,
            state = MeshConversationMessage.RECEIVED,
            transport = transport,
            sentAt = sentAt,
            createdAt = at,
            expiresAt = expiryFor(userPublicKey, at),
        )
        val id = dao.insertMessage(row)
        if (id == -1L) return Inbound.Ignored
        val touched = conversation.copy(lastMessageAt = at, updatedAt = at)
        dao.upsert(touched)
        return Inbound.Message(touched, row.copy(id = id), isNew = true)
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
    suspend fun receipt(userPublicKey: HexKey, fingerprint: String, messageId: String, read: Boolean): Boolean {
        if (isBlocked(userPublicKey, fingerprint)) return false
        val id = PART.matchEntire(messageId)?.groupValues?.get(1) ?: messageId
        val state = if (read) MeshConversationMessage.READ else MeshConversationMessage.DELIVERED
        return dao.advance(userPublicKey, fingerprint, id, state, rank(state), transport = null) > 0
    }

    /**
     * A line the person wrote, waiting for a transport. Null when [OUTBOX_LIMIT] already wait for this
     * peer (D14), so the screen can say so instead of dropping it.
     */
    @OptIn(ExperimentalUuidApi::class)
    suspend fun queue(userPublicKey: HexKey, fingerprint: String, content: String): MeshConversationMessage? {
        val conversation = dao.get(userPublicKey, fingerprint) ?: return null
        if (conversation.blocked) return null
        if (dao.countQueued(userPublicKey, fingerprint) >= OUTBOX_LIMIT) return null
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
        val id = dao.insertMessage(row)
        dao.upsert(conversation.copy(lastMessageAt = at, updatedAt = at))
        return row.copy(id = id)
    }

    suspend fun sent(userPublicKey: HexKey, fingerprint: String, messageId: String, transport: String) {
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
    suspend fun setBlocked(userPublicKey: HexKey, peer: BitchatPeerKeys, on: Boolean) {
        val conversation = ensure(userPublicKey, peer)
        dao.upsert(conversation.copy(blocked = on, updatedAt = now()))
        if (on) dao.deleteBroadcastsFrom(userPublicKey, peer.fingerprint)
    }

    /** A `0x53` claim (D13): noted for display; nothing keys on it. */
    suspend fun noteClaim(userPublicKey: HexKey, fingerprint: String, npub: HexKey) {
        update(userPublicKey, fingerprint) { if (it.claimedNpub == npub) it else it.copy(claimedNpub = npub) }
    }

    /** Theirs up to [upToId] that the person has now seen, marked read; returned for read receipts. */
    suspend fun markRead(userPublicKey: HexKey, fingerprint: String, upToId: Long): List<MeshConversationMessage> {
        dao.markRead(userPublicKey, fingerprint, upToId)
        val unread = dao.unreadTheirs(userPublicKey, fingerprint, upToId)
        if (unread.isNotEmpty()) dao.markTheirsRead(unread.map { it.id })
        return unread
    }

    // ── The public channel (D15) ──

    /** A verified post; false for a blocked sender or one already here. */
    suspend fun receiveBroadcast(userPublicKey: HexKey, senderPeerId: MeshId, senderFingerprint: String?, nickname: String, content: String, sentAtMs: Long): Boolean {
        if (senderFingerprint != null && isBlocked(userPublicKey, senderFingerprint)) return false
        return dao.insertBroadcast(
            MeshBroadcast(
                userPublicKey = userPublicKey, senderPeerId = senderPeerId.hex, senderFingerprint = senderFingerprint,
                nickname = nickname, content = content, isMine = false, sentAtMs = sentAtMs, receivedAt = now(),
            ),
        ) != -1L
    }

    suspend fun recordPost(userPublicKey: HexKey, ourPeerId: MeshId, nickname: String, content: String, sentAtMs: Long) {
        dao.insertBroadcast(
            MeshBroadcast(
                userPublicKey = userPublicKey, senderPeerId = ourPeerId.hex, senderFingerprint = null,
                nickname = nickname, content = content, isMine = true, sentAtMs = sentAtMs, receivedAt = now(),
            ),
        )
    }

    /** Expired copies go, queued lines older than a day fail, and the public channel keeps a day. */
    suspend fun sweep() {
        val at = now()
        dao.deleteExpiredMessages(at)
        dao.failQueuedBefore(at - OUTBOX_KEEPS)
        dao.deleteBroadcastsBefore(at - BROADCAST_KEEPS)
        dao.trimBroadcasts(BROADCAST_CAP)
    }

    private suspend fun update(userPublicKey: HexKey, fingerprint: String, change: (MeshConversation) -> MeshConversation): MeshConversation? {
        val existing = dao.get(userPublicKey, fingerprint) ?: return null
        val updated = change(existing)
        if (updated != existing) dao.upsert(updated.copy(updatedAt = now()))
        return updated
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

        internal fun rank(state: String): Int = when (state) {
            MeshConversationMessage.QUEUED, MeshConversationMessage.FAILED -> 0
            MeshConversationMessage.SENT -> 1
            MeshConversationMessage.DELIVERED -> 2
            else -> 3
        }
    }
}
