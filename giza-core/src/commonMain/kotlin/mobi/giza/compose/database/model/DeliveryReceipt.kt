package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

/**
 * Whether an identity sends and asks for delivery receipts (docs/delivery-receipts.md, R3). No row
 * reads as on: a group gets receipts only while every member asks, so they are on unless the person
 * turns them off. Kept on the device, like the notification settings.
 */
@Entity
data class DeliveryReceiptSetting(
    @PrimaryKey
    val userPublicKey: HexKey,
    val enabled: Boolean,
    val updatedAt: Instant,
)

/**
 * Whether a member of a Marmot group asked for receipts on the latest of their messages this device
 * has seen (docs/delivery-receipts.md, R2). A device sends a receipt into a group only while every
 * other member's row says yes: a receipt reaches every member, and a client that never asks would
 * show it as a message it does not understand. Deleted with the room.
 */
@Entity(
    primaryKeys = ["chatRoomId", "memberPublicKey"],
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class DeliveryReceiptAsk(
    val chatRoomId: String,
    /** Lowercase hex: the member's account. */
    val memberPublicKey: HexKey,
    val asks: Boolean,
    /** The `created_at` of the message this was read from; an older message never overrides a newer one. */
    val askedAt: Instant,
)

/**
 * A receipt this device owes for an inbound message that asked for one (R4). Written when the
 * message is filed and kept after the receipt is sent, so a redelivery of the same message does
 * not owe a second one. Deleted with the message.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatMessage::class,
            parentColumns = ["id"],
            childColumns = ["chatMessageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("userPublicKey", "sentAt")],
)
data class DeliveryReceiptOwed(
    /** The inbound message the receipt is for. */
    @PrimaryKey
    val chatMessageId: Long,
    /** The identity that owes it: the one the message was delivered to. */
    val userPublicKey: HexKey,
    val chatRoomId: String,
    /** Lowercase hex: who wrote the message. */
    val authorPublicKey: HexKey,
    /** Lowercase hex: the id the receipt cites, the rumor id or the Marmot inner event id (D4). */
    val citedEventId: HexKey,
    val owedAt: Instant,
    /** When the receipt carrying it was queued for the group, or withheld; null while still owed. */
    val sentAt: Instant? = null,
    /** That receipt's inner event id; null when it was withheld because not every member asks (R2). */
    val receiptEventId: HexKey? = null,
)
