package mobi.giza.compose.mesh.bitchat

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.model.MeshConversation
import mobi.giza.compose.database.model.MeshConversationMessage
import mobi.giza.compose.mesh.wire.MeshId
import mobi.giza.compose.mesh.wire.MeshWireException
import mobi.giza.compose.mesh.wire.NoisePayloadType
import mobi.giza.compose.mesh.wire.decodeUtf8OrNull
import kotlin.time.Instant

/** The mesh as a bitchat conversation sees it. */
interface BitchatMeshLink {
    /** Whether [peerId] has a Noise session now: a live link (D14 rule 1). */
    suspend fun hasSession(peerId: MeshId): Boolean

    /** Whether [peerId] is in range, session or not; a session can be opened. */
    suspend fun inRange(peerId: MeshId): Boolean

    suspend fun openSession(peerId: MeshId)

    /** A Noise plaintext (`[type][body]`) to [peerId]; false when it could not be handed over. */
    suspend fun send(peerId: MeshId, plaintext: ByteArray): Boolean

    /** A signed public `0x02` post; false with no link up. */
    suspend fun broadcast(payload: ByteArray): Boolean
}

/** The internet as a bitchat conversation sees it: NIP-17 from the nearby key (D14). */
fun interface BitchatNostrLink {
    /** [content] to [recipient], wrapped and published; false when no relay took it. */
    suspend fun send(recipient: HexKey, content: String, expiresAt: Long?): Boolean
}

/**
 * Talking with bitchat users (docs/bluetooth-mesh.md, D14, D15), for one profile while the mesh runs
 * with the setting on. One leg per message, Sonar's rule, because a bitchat peer does not drop a
 * duplicate that arrived the other way:
 *
 * 1. a live Noise session means the mesh;
 * 2. otherwise a mutual favourite means NIP-17 from the nearby key;
 * 3. otherwise the outbox, until one of those becomes true or a day passes.
 *
 * Sending runs under [BitchatConversations.delivery], shared by every instance for the profile, so
 * a line is picked and sent by one caller at a time: a NIP-17 send still waiting on a relay when a
 * session comes up must not be sent over the mesh as well, even by the next day's instance. A line
 * is committed to its leg before anything is sent and only ever tried again that way, so a send cut
 * short by a crash or a cancellation cannot be finished the other way. Blocking takes the same lock,
 * and each line checks the block before it goes.
 */
class BitchatChat(
    private val conversations: BitchatConversations,
    private val userPublicKey: HexKey,
    private val ourPeerId: MeshId,
    private val ourNoisePublicKey: ByteArray,
    private val ourSigningPublicKey: ByteArray,
    /** The nickname our announce carries, which our posts show. */
    val nickname: String,
    /** The device's nearby key; null where there is none, which leaves favourites mesh-only. */
    private val nearbySecret: ByteArray?,
    private val mesh: BitchatMeshLink,
    private val nostr: BitchatNostrLink?,
    private val nowMs: () -> Long,
    /** The expiry the person's policy gives a line written now, in epoch seconds, or null. */
    private val expiresAt: suspend () -> Long? = { null },
) {
    /** What became of a line the person wrote. */
    enum class Sent { MESH, NOSTR, QUEUED, OUTBOX_FULL }

    private val postsBySender = LinkedHashMap<MeshId, ArrayDeque<Long>>()
    private val delivery: Mutex get() = conversations.delivery

    // ── Inbound ──

    /**
     * A private payload from [peer] over the mesh: a message (answered with a delivered receipt), a
     * favourite, or a receipt. Anything else of bitchat's is ignored here.
     */
    suspend fun onMeshPayload(peer: BitchatPeerKeys, type: Int, body: ByteArray, sentAtMs: Long) {
        val peerId = MeshId.ofNoiseKey(peer.noisePublicKey)
        when (type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val message = decodeOrNull(body) ?: return
                val inbound = conversations.receive(userPublicKey, peer, message, MeshConversationMessage.TRANSPORT_MESH, Instant.fromEpochMilliseconds(sentAtMs))
                if (inbound.acknowledged) mesh.send(peerId, BitchatReceipts.delivered(message.messageId))
                if (inbound is BitchatConversations.Inbound.Favourite) flush(peer.fingerprint)
            }
            NoisePayloadType.DELIVERED, NoisePayloadType.READ_RECEIPT -> {
                val id = BitchatReceipts.messageIdOf(body) ?: return
                conversations.receipt(userPublicKey, peer.fingerprint, id, read = type == NoisePayloadType.READ_RECEIPT)
            }
        }
    }

    /**
     * A rumor the nearby key received (D14). Filed only from a mutual favourite: one of ours whose own
     * verified `[FAVORITED]` named that key and who has not since unfavourited us. Only a `bitchat1:`
     * embedding; everything else is dropped, so a stranger can never open a conversation, or a Giza
     * room, through the nearby key. Returns whether it was filed.
     */
    suspend fun onNostrRumor(author: HexKey, content: String, createdAtSeconds: Long): Boolean {
        val embedded = BitchatNostrEmbedding.decode(content) ?: return false
        val conversation = conversations.byNostrKey(userPublicKey, author) ?: return false
        if (!conversation.mutualFavourite) return false
        val peer = conversation.keys()
        when (embedded.type) {
            NoisePayloadType.PRIVATE_MESSAGE -> {
                val message = decodeOrNull(embedded.body) ?: return false
                val inbound = conversations.receive(
                    userPublicKey, peer, message, MeshConversationMessage.TRANSPORT_NOSTR,
                    Instant.fromEpochSeconds(createdAtSeconds),
                )
                if (inbound.acknowledged) sendOverNostr(conversation, BitchatReceipts.delivered(message.messageId))
                return inbound is BitchatConversations.Inbound.Message
            }
            NoisePayloadType.DELIVERED, NoisePayloadType.READ_RECEIPT -> {
                val id = BitchatReceipts.messageIdOf(embedded.body) ?: return false
                return conversations.receipt(userPublicKey, conversation.fingerprint, id, read = embedded.type == NoisePayloadType.READ_RECEIPT)
            }
        }
        return false
    }

    /**
     * A verified public post (D15). Rate-limited per sender, at [POSTS_PER_MINUTE]; a blocked sender
     * and text that is not UTF-8 are dropped.
     */
    suspend fun onPublicPost(senderPeerId: MeshId, senderNoisePublicKey: ByteArray?, nickname: String, payload: ByteArray, sentAtMs: Long): Boolean {
        if (senderPeerId == ourPeerId) return false
        val text = payload.decodeUtf8OrNull()?.takeIf { it.isNotBlank() } ?: return false
        val now = nowMs()
        val recent = postsBySender.getOrPut(senderPeerId) { ArrayDeque() }
        while (recent.isNotEmpty() && now - recent.first() >= 60_000) recent.removeFirst()
        if (recent.size >= POSTS_PER_MINUTE) return false
        recent.addLast(now)
        forgetIdleSenders(now)
        val fingerprint = senderNoisePublicKey?.let(BitchatPeerKeys::fingerprintOf)
        return conversations.receiveBroadcast(userPublicKey, senderPeerId, fingerprint, nickname, text, sentAtMs)
    }

    /**
     * Senders who posted in the last minute stay counted; the rest are forgotten once there are more
     * than [MAX_TRACKED_SENDERS], and past that the oldest go, so fresh identities cannot grow it.
     */
    private fun forgetIdleSenders(now: Long) {
        if (postsBySender.size <= MAX_TRACKED_SENDERS) return
        postsBySender.entries.removeAll { it.value.isEmpty() || now - it.value.last() >= 60_000 }
        val over = postsBySender.size - MAX_TRACKED_SENDERS
        if (over > 0) postsBySender.keys.take(over).forEach(postsBySender::remove)
    }

    // ── Outbound ──

    /** A line to [fingerprint], queued, then sent on the one leg the rule picks if one is open. */
    suspend fun send(fingerprint: String, text: String): Sent {
        val queued = conversations.queue(userPublicKey, fingerprint, text) ?: return Sent.OUTBOX_FULL
        flush(fingerprint)
        val now = conversations.mine(userPublicKey, fingerprint, queued.messageId)
        return when {
            now == null || now.state == MeshConversationMessage.QUEUED -> Sent.QUEUED
            now.transport == MeshConversationMessage.TRANSPORT_NOSTR -> Sent.NOSTR
            else -> Sent.MESH
        }
    }

    /**
     * Sends what waits for [fingerprint] if a leg is open now, and a favourite notice not yet sent.
     * The lock is taken a line at a time, so a block lands between lines instead of waiting for all
     * of them, and the next line, reading it, stays.
     */
    suspend fun flush(fingerprint: String) {
        val outbox = delivery.withLock {
            val conversation = conversations.conversation(userPublicKey, fingerprint) ?: return
            if (conversation.blocked) return
            val peerId = BitchatPeerKeys.peerIdOf(fingerprint) ?: return
            if (!mesh.hasSession(peerId) && mesh.inRange(peerId)) mesh.openSession(peerId)
            notifyFavourite(conversation)
            conversations.outbox(userPublicKey, fingerprint)
        }
        for (queued in outbox) {
            val sent = delivery.withLock {
                // As it stands now: another caller may have sent it, or committed it to a leg, since.
                val line = conversations.mine(userPublicKey, fingerprint, queued.messageId)
                    ?.takeIf { it.state == MeshConversationMessage.QUEUED } ?: return@withLock Sent.QUEUED
                deliver(fingerprint, line)
            }
            if (sent == null) break
        }
    }

    suspend fun flushAll() {
        for (fingerprint in conversations.peersWithOutbox(userPublicKey)) flush(fingerprint)
    }

    /** Favourites or unfavourites [fingerprint], and tells them on whichever leg is open. */
    suspend fun setFavourite(fingerprint: String, on: Boolean) {
        conversations.setFavourite(userPublicKey, fingerprint, on) ?: return
        // flush sends the notice, from the conversation as it reads under the lock.
        flush(fingerprint)
    }

    /** Marks theirs read up to [upToId], and sends read receipts where a leg is open; none wait. */
    suspend fun markRead(fingerprint: String, upToId: Long) = delivery.withLock {
        val read = conversations.markRead(userPublicKey, fingerprint, upToId)
        if (read.isEmpty()) return@withLock
        val conversation = conversations.conversation(userPublicKey, fingerprint) ?: return@withLock
        if (conversation.blocked) return@withLock
        val peerId = BitchatPeerKeys.peerIdOf(fingerprint) ?: return@withLock
        for (line in read) {
            val receipt = BitchatReceipts.read(line.messageId)
            when {
                mesh.hasSession(peerId) -> mesh.send(peerId, receipt)
                conversation.mutualFavourite -> sendOverNostr(conversation, receipt)
            }
        }
    }

    /**
     * A public post under [nickname] (D15). Held under [MAX_POST_BYTES] until a platform's deflater is
     * known to match stock iOS's (check 10), because a longer post is compressed and an iPhone that
     * recompresses differently drops it. False when no link is up.
     */
    suspend fun post(text: String): Boolean {
        val bytes = text.encodeToByteArray()
        if (text.isBlank() || bytes.size > MAX_POST_BYTES) return false
        val sentAt = nowMs()
        if (!mesh.broadcast(bytes)) return false
        conversations.recordPost(userPublicKey, ourPeerId, nickname, text, sentAt)
        return true
    }

    /**
     * Sends [line] on its leg, under [delivery]. A line not yet tried takes the rule's leg; one already
     * committed to a leg waits for that leg, whatever else opens. When nothing of it went, the claim
     * is let go; when a part may have, it stays, since a bitchat peer drops a repeat only from the
     * same leg.
     */
    private suspend fun deliver(fingerprint: String, line: MeshConversationMessage): Sent? {
        // Read again for each line: a block that landed since the last one stops it here.
        val conversation = conversations.conversation(userPublicKey, fingerprint) ?: return null
        if (conversation.blocked) return null
        val peerId = BitchatPeerKeys.peerIdOf(fingerprint) ?: return null
        val meshOpen = mesh.hasSession(peerId)
        val nostrOpen = conversation.mutualFavourite && nostr != null
        val leg = when (line.transport) {
            MeshConversationMessage.TRANSPORT_MESH -> MeshConversationMessage.TRANSPORT_MESH.takeIf { meshOpen }
            MeshConversationMessage.TRANSPORT_NOSTR -> MeshConversationMessage.TRANSPORT_NOSTR.takeIf { nostrOpen }
            else -> when {
                meshOpen -> MeshConversationMessage.TRANSPORT_MESH
                nostrOpen -> MeshConversationMessage.TRANSPORT_NOSTR
                else -> null
            }
        }
        if (!meshOpen && mesh.inRange(peerId)) mesh.openSession(peerId)
        if (leg == null || !conversations.claim(line, leg)) return null
        val parts = BitchatPrivateMessage.splitForLegacy(line.messageId, line.content)
        var anyWent = false
        for (part in parts) {
            val went = if (leg == MeshConversationMessage.TRANSPORT_MESH) {
                mesh.send(peerId, part.toPlaintext())
            } else {
                sendOverNostr(conversation, part.toPlaintext())
            }
            if (!went) {
                if (!anyWent) conversations.release(line, leg)
                return null
            }
            anyWent = true
        }
        conversations.sent(userPublicKey, fingerprint, line.messageId, leg)
        return if (leg == MeshConversationMessage.TRANSPORT_MESH) Sent.MESH else Sent.NOSTR
    }

    private suspend fun notifyFavourite(conversation: MeshConversation) {
        val want = conversation.favouritedByMe
        if (conversation.favouriteNotified == want || (conversation.favouriteNotified == null && !want)) return
        val secret = nearbySecret ?: return
        val content = if (want) {
            BitchatFavorites.favorited(secret, ourNoisePublicKey, ourSigningPublicKey)
        } else {
            BitchatFavorites.unfavorited(BitchatNostr.publicKeyOf(secret))
        }
        val notice = BitchatPrivateMessage(newId(), content).toPlaintext()
        val peerId = BitchatPeerKeys.peerIdOf(conversation.fingerprint) ?: return
        val sent = when {
            mesh.hasSession(peerId) -> mesh.send(peerId, notice)
            // An unfavourite still reaches them over the internet; a favourite needs theirs first.
            conversation.theirNostrPublicKey != null && conversation.favouritedMe -> sendOverNostr(conversation, notice)
            else -> false
        }
        if (sent) conversations.noteFavouriteSent(userPublicKey, conversation.fingerprint, want)
    }

    private suspend fun sendOverNostr(conversation: MeshConversation, plaintext: ByteArray): Boolean {
        val link = nostr ?: return false
        val recipient = conversation.theirNostrPublicKey ?: return false
        val content = BitchatNostrEmbedding.encode(ourPeerId, BitchatPeerKeys.peerIdOf(conversation.fingerprint), nowMs(), plaintext)
        return try {
            link.send(recipient, content, expiresAt())
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c // a cancelled send settles nothing: the line keeps its leg and waits
        } catch (_: Throwable) {
            false
        }
    }

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private fun newId(): String = kotlin.uuid.Uuid.random().toString().uppercase()

    private fun decodeOrNull(body: ByteArray): BitchatPrivateMessage? = try {
        BitchatPrivateMessage.decode(body)
    } catch (_: MeshWireException) {
        null
    }

    private fun MeshConversation.keys() = BitchatPeerKeys(noisePublicKey.hexToByteArray(), signingPublicKey?.hexToByteArray(), nickname)

    /** A message filed now, or one already here whose sender may not have had our receipt. */
    private val BitchatConversations.Inbound.acknowledged: Boolean
        get() = this is BitchatConversations.Inbound.Message || this == BitchatConversations.Inbound.Duplicate

    companion object {
        /** Under bitchat's compression threshold, so a post goes uncompressed (D15). */
        const val MAX_POST_BYTES: Int = 99
        const val POSTS_PER_MINUTE: Int = 20
        private const val MAX_TRACKED_SENDERS = 512
    }
}
