package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

/**
 * One person a message this device sent was for, never the sender (docs/delivery-receipts.md,
 * D2 and D3). Written in the same transaction as the send, and deleted with the message.
 *
 * Whether the recipient's copy reached a relay is not stored here: it is the accepted
 * [BroadcastNostrEventReceipt] for [wrapNostrEventId], or for the message's shared kind 445
 * when [wrapNostrEventId] is null, so the queue stays the only writer of acceptance. Only a
 * confirmation (D4) has no other home.
 */
@Entity(
    primaryKeys = ["chatMessageId", "recipientPublicKey"],
    foreignKeys = [
        ForeignKey(
            entity = ChatMessage::class,
            parentColumns = ["id"],
            childColumns = ["chatMessageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("wrapNostrEventId")],
)
data class ChatMessageRecipient(
    val chatMessageId: Long,
    /** Lowercase hex: the recipient's identity key. */
    val recipientPublicKey: HexKey,
    /** The recipient's own NIP-17 wrap; null for a Marmot message, whose kind 445 every member shares. */
    val wrapNostrEventId: HexKey? = null,
    /** When an event from this recipient citing the message was first seen (D4). */
    val confirmedAt: Instant? = null,
    /** That event's id: what the message info sheet says confirmed it. */
    val confirmedByEventId: HexKey? = null,
    /** That event's kind: a reply, a reaction, or anything else that cites the message. */
    val confirmedByKind: Int? = null,
)
