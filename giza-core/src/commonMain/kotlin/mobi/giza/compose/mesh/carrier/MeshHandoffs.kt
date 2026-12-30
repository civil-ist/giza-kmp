package mobi.giza.compose.mesh.carrier

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.MeshHandoff
import mobi.giza.compose.mesh.wire.MeshId
import kotlin.time.Instant

/**
 * How the rest of the engine names the mesh as an event's source: `mesh:<peer id>`, passed where a
 * relay URL goes so the existing save path can be reused. [mobi.giza.compose.database.dao.NostrDao]
 * recognises it and writes a [mobi.giza.compose.database.model.NostrEventArrival] instead of a relay
 * row (D7).
 */
object MeshSource {
    const val PREFIX: String = "mesh:"

    fun relayUrlFor(peerId: MeshId): String = PREFIX + peerId.hex

    /** The peer id in a mesh source, or null when [relayUrl] is a relay's. */
    fun peerOf(relayUrl: String): String? = relayUrl.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)

    fun isMesh(relayUrl: String): Boolean = relayUrl.startsWith(PREFIX)
}

/**
 * What the send path owes the mesh (D6), decided apart from the Room code that files it so it can be
 * tested. Only a line a person wrote gets handoffs, and never to its own sender: a commit, a Welcome
 * or a protocol round must not reach a member before a relay has made it canonical (D1).
 */
object MeshHandoffPlanner {
    /** Sonar's outbox lifetime: what has not met its addressee in a day goes by relay alone. */
    const val MAX_LIFETIME_SECONDS: Long = 24 * 60 * 60

    fun expiresAt(tags: Array<Array<String>>, nowSeconds: Long): Long {
        val nip40 = tags.firstOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
        val ceiling = nowSeconds + MAX_LIFETIME_SECONDS
        return if (nip40 == null) ceiling else minOf(nip40, ceiling)
    }

    /**
     * The handoffs for one event. None while the sender has the mesh off, since nothing would carry
     * them and nothing but a running mesh sweeps them; none for an event whose JSON is past
     * [GizaPayload.MAX_EVENT_JSON_BYTES], which no peer would accept and which would otherwise sit at
     * the head of the queue for a day.
     */
    fun plan(
        nostrEventId: HexKey,
        recipients: Collection<HexKey>,
        senderPublicKey: HexKey,
        chatMessageId: Long?,
        isUserMessage: Boolean,
        tags: Array<Array<String>>,
        nowSeconds: Long,
        meshOn: Boolean,
        eventJsonBytes: Int,
    ): List<MeshHandoff> {
        if (!isUserMessage || !meshOn || eventJsonBytes > GizaPayload.MAX_EVENT_JSON_BYTES) return emptyList()
        val expiresAt = expiresAt(tags, nowSeconds)
        if (expiresAt <= nowSeconds) return emptyList()
        val sender = senderPublicKey.lowercase()
        return recipients.map { it.lowercase() }.distinct().filter { it != sender }.map {
            MeshHandoff(
                nostrEventId = nostrEventId,
                recipientPublicKey = it,
                chatMessageId = chatMessageId,
                expiresAt = Instant.fromEpochSeconds(expiresAt),
                createdAt = Instant.fromEpochSeconds(nowSeconds),
            )
        }
    }
}
