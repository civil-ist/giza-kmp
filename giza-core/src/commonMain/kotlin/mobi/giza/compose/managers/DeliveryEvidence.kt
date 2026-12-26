package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.GizaDatabase
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A peer's message that cites one of ours is evidence they have it (docs/delivery-receipts.md, D4).
 *
 * Called from both receive paths once the sender is authenticated -- the seal's key for NIP-17,
 * the MLS sender leaf for Marmot -- and never trusting a key the payload names for itself. An id
 * that exists only inside a seal or an MLS message is not guessable, so a reference to one is
 * strong evidence; not perfect, since a member could copy it out of a third member's reply.
 *
 * Nothing is inferred along a chain: having one message says nothing about the one before it.
 */
object DeliveryEvidence {
    /**
     * NIP-17 chat (14), NIP-17 file (15), Marmot chat (9), and reactions (7): what a person writes.
     * And a Giza delivery receipt in a Marmot group, which says so outright (docs/delivery-receipts.md, R7).
     */
    val EVIDENCE_KINDS: Set<Int> = setOf(14, 15, 9, 7, mobi.giza.compose.nostr.DeliveryReceipt.KIND)

    const val MAX_REFERENCED_IDS = mobi.giza.compose.nostr.DeliveryReceipt.MAX_CITED
    private const val SQLITE_PROTOCOL_ID_BATCH_SIZE = 400

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    /** The event ids [tags] cite: every `e` and `q` tag's id, lowercased, capped at [MAX_REFERENCED_IDS]. Anything malformed is skipped. */
    fun referencedIds(tags: Array<Array<String>>): Set<HexKey> =
        tags.asSequence()
            .filter { it.size >= 2 && (it[0] == "e" || it[0] == "q") }
            .map { it[1].trim() }
            .filter { HEX_64.matches(it) }
            .map { it.lowercase() }
            .distinct()
            .take(MAX_REFERENCED_IDS)
            .toCollection(linkedSetOf())

    /**
     * Confirms [senderPublicKey] has every message this device sent in [chatRoomId] that an event
     * of [kind] with [tags] cites. Keeps the first evidence for each recipient. A message
     * [senderPublicKey] was not a recipient of, including their own, is left alone, because only
     * their recipient row can be confirmed.
     *
     * @return how many recipient rows were confirmed.
     */
    suspend fun record(
        database: GizaDatabase,
        chatRoomId: String,
        senderPublicKey: HexKey,
        tags: Array<Array<String>>,
        evidenceEventId: HexKey,
        kind: Int,
        at: Instant = Clock.System.now(),
    ): Int {
        if (kind !in EVIDENCE_KINDS) return 0
        val sender = senderPublicKey.lowercase()
        val cited = referencedIds(tags) - evidenceEventId.lowercase()
        if (cited.isEmpty()) return 0
        val messages = cited.toList()
            .chunked(SQLITE_PROTOCOL_ID_BATCH_SIZE)
            .flatMap { batch ->
                database.chatMessageDao().getOwnMessagesByProtocolIds(chatRoomId, batch)
            }
        return messages
            .filter { it.senderPublicKey.lowercase() != sender }
            .sumOf { message ->
                database.chatMessageRecipientDao().confirm(
                    chatMessageId = message.id,
                    recipientPublicKey = sender,
                    confirmedAt = at,
                    eventId = evidenceEventId.lowercase(),
                    kind = kind,
                )
            }
    }
}
