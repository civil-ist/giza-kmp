package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DeliveryReceiptAsk
import mobi.giza.compose.database.model.DeliveryReceiptOwed
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.repository.DeliveryReceiptSettingsStore
import mobi.giza.compose.nostr.DeliveryReceipt
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Receipts between Giza devices in Marmot groups (docs/delivery-receipts.md, Phase 7): noting who
 * asks, owing a receipt when a message that asks is filed, and sending what is owed into the group
 * in batches. A receipt that arrives is evidence like a reply, through [DeliveryEvidence].
 */
object DeliveryReceipts {
    private val logger = Logger.withTag("DeliveryReceipts")

    /** The lines a receipt acknowledges: something a member wrote to the group, or to us inside it (R6). */
    private val ACKNOWLEDGED_TYPES = setOf(ChatMessage.TYPE_MESSAGE, ChatMessage.TYPE_DIRECT_MESSAGE)

    /**
     * Notes whether [chatMessage]'s sender asked for receipts on it, unless a newer message of theirs
     * has already said (R2). Every inbound line counts, whether or not this device has receipts on,
     * so turning them on later finds the group's answer already known.
     */
    suspend fun noteAsk(database: GizaDatabase, chatMessage: ChatMessage, tags: Array<Array<String>>) {
        if (chatMessage.isUserMessage || chatMessage.messageType !in ACKNOWLEDGED_TYPES) return
        if (!database.chatRoomDao().exists(chatMessage.chatRoomId)) return
        val member = chatMessage.senderPublicKey.lowercase()
        val known = database.deliveryReceiptDao().getAsk(chatMessage.chatRoomId, member)
        if (known != null && known.askedAt > chatMessage.createdAt) return
        database.deliveryReceiptDao().upsertAsk(
            DeliveryReceiptAsk(
                chatRoomId = chatMessage.chatRoomId,
                memberPublicKey = member,
                asks = DeliveryReceipt.asks(tags),
                askedAt = chatMessage.createdAt,
            )
        )
    }

    /**
     * Owes a receipt for [chatMessage], an inbound line in a Marmot group that is already stored,
     * when it asks for one ([tags] are its inner event's, or its rumor's for a direct message), it is
     * from someone else, and [userPublicKey] has receipts on. The receipt cites the line's inner event
     * id, which is the id its author holds it under. Called in the transaction that filed it. A
     * message owed once is never owed again.
     *
     * @return whether a receipt is now owed for it.
     */
    suspend fun owe(
        database: GizaDatabase,
        userPublicKey: HexKey,
        chatMessage: ChatMessage,
        tags: Array<Array<String>>,
        at: Instant = Clock.System.now(),
    ): Boolean {
        if (chatMessage.id == 0L || chatMessage.isUserMessage) return false
        if (!database.chatRoomDao().exists(chatMessage.chatRoomId)) return false
        // A Marmot line has an inner event id; a NIP-17 one has a rumor id instead (R8).
        val citedEventId = chatMessage.marmotInnerEventId ?: return false
        if (chatMessage.messageType !in ACKNOWLEDGED_TYPES) return false
        val author = chatMessage.senderPublicKey.lowercase()
        if (author == userPublicKey.lowercase()) return false
        if (!DeliveryReceipt.asks(tags)) return false
        if (!DeliveryReceiptSettingsStore(database).isEnabled(userPublicKey)) return false

        val inserted = database.deliveryReceiptDao().insertOwed(
            DeliveryReceiptOwed(
                chatMessageId = chatMessage.id,
                userPublicKey = userPublicKey,
                chatRoomId = chatMessage.chatRoomId,
                authorPublicKey = author,
                citedEventId = citedEventId.lowercase(),
                owedAt = at,
            )
        )
        return inserted != -1L
    }

    /** When the receipts owed since [oldestOwedAt] go out: somewhere in the batching window after it (R4). */
    fun dueAt(oldestOwedAt: Instant, randomSeconds: Long): Instant {
        val delay = randomSeconds.coerceIn(DeliveryReceipt.MIN_DELAY_SECONDS, DeliveryReceipt.MAX_DELAY_SECONDS)
        return Instant.fromEpochSeconds(oldestOwedAt.epochSeconds + delay)
    }

    /**
     * Whether a receipt may go into [chatRoomId]: every other member's latest message asked (R2).
     * A member this device has not heard from yet has not asked.
     */
    suspend fun everyoneAsks(database: GizaDatabase, userPublicKey: HexKey, chatRoomId: String): Boolean {
        if (!database.chatRoomDao().exists(chatRoomId)) return false
        val asks = database.deliveryReceiptDao().getAsks(chatRoomId).associate { it.memberPublicKey to it.asks }
        val others = database.participantDao().findParticipantsByChatRoomId(chatRoomId)
            .map { it.participantPublicKey.lowercase() }
            .filter { it != userPublicKey.lowercase() }
        return others.isNotEmpty() && others.all { asks[it] == true }
    }

    /**
     * Turns everything [userPublicKey] owes into receipts: one per group, citing at most
     * [DeliveryReceipt.MAX_CITED] messages from any of its members, queued as Marmot inner events
     * for the notary to encrypt and send into the group (R1, R4). What is owed in a group where not
     * every member asks is withheld, not held back for later (R2). Nothing goes out if receipts were
     * turned off since the debt was written.
     *
     * @return the receipts queued.
     */
    suspend fun flush(
        database: GizaDatabase,
        userPublicKey: HexKey,
        now: Instant = Clock.System.now(),
    ): List<MarmotInnerEvent> {
        if (!DeliveryReceiptSettingsStore(database).isEnabled(userPublicKey)) {
            database.deliveryReceiptDao().dropUnsent(userPublicKey)
            return emptyList()
        }
        val owed = database.deliveryReceiptDao().getUnsent(userPublicKey)
        if (owed.isEmpty()) return emptyList()

        val queued = mutableListOf<MarmotInnerEvent>()
        owed.groupBy { it.chatRoomId }.forEach { (chatRoomId, rows) ->
            val chatRoom = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom
            if (chatRoom == null || chatRoom.leftGroupAt != null || chatRoom.toMlsGroup()?.isLocalMember() != true) {
                logger.d("Withholding ${rows.size} receipt(s) in $chatRoomId: no live membership")
                markWithheld(database, rows, now)
                return@forEach
            }
            if (!everyoneAsks(database, userPublicKey, chatRoomId)) {
                logger.d("Withholding ${rows.size} receipt(s) in $chatRoomId: not every member asks")
                markWithheld(database, rows, now)
                return@forEach
            }
            rows.chunked(DeliveryReceipt.MAX_CITED).forEach { chunk ->
                val receipt = uniqueReceipt(database, userPublicKey, chatRoomId, chunk.map { it.citedEventId }.distinct(), now)
                database.marmotInnerEventDao().upsert(receipt)
                database.deliveryReceiptDao().markSent(chunk.map { it.chatMessageId }, now, receipt.id)
                queued += receipt
            }
        }
        logger.d("Queued ${queued.size} receipt(s) for ${owed.size} message(s)")
        return queued
    }

    private const val SQLITE_MARK_SENT_BATCH_SIZE = 500

    private suspend fun markWithheld(
        database: GizaDatabase,
        rows: List<mobi.giza.compose.database.model.DeliveryReceiptOwed>,
        now: Instant,
    ) {
        rows.map { it.chatMessageId }
            .chunked(SQLITE_MARK_SENT_BATCH_SIZE)
            .forEach { batch ->
                database.deliveryReceiptDao().markSent(batch, now, null)
            }
    }

    /** A receipt whose id is not taken, moving `created_at` on a second at a time as reactions do. */
    private suspend fun uniqueReceipt(
        database: GizaDatabase,
        userPublicKey: HexKey,
        chatRoomId: String,
        citedIds: List<HexKey>,
        now: Instant,
    ): MarmotInnerEvent {
        val tags = DeliveryReceipt.tagsFor(citedIds)
        var createdAt = now.epochSeconds
        repeat(16) {
            val id = EventHasher.hashId(pubKey = userPublicKey, createdAt = createdAt, kind = DeliveryReceipt.KIND, tags = tags, content = "")
            if (database.marmotInnerEventDao().getById(id) == null) {
                return MarmotInnerEvent(
                    id = id,
                    publicKey = userPublicKey,
                    marmotGroupEventId = null,
                    tags = tags,
                    content = "",
                    chatRoomId = chatRoomId,
                    kind = DeliveryReceipt.KIND,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                )
            }
            createdAt += 1
        }
        error("No free receipt id after 16 tries in $chatRoomId")
    }
}
