package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

/**
 * One event owed to one addressee over the Bluetooth mesh (docs/bluetooth-mesh.md, D6): written in
 * the same transaction as the event's relay rows, sent when a bound peer of [recipientPublicKey] is
 * linked, and done when that peer's Giza answers that it stored the event. Ids and pubkeys only: the
 * event itself is read from [NostrEvent] when the row is sent, and goes with it.
 */
@Entity(
    primaryKeys = ["nostrEventId", "recipientPublicKey"],
    foreignKeys = [
        ForeignKey(
            entity = NostrEvent::class,
            parentColumns = ["id"],
            childColumns = ["nostrEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("recipientPublicKey"), Index("state"), Index("chatMessageId")],
)
data class MeshHandoff(
    val nostrEventId: HexKey,
    val recipientPublicKey: HexKey,
    /** The line it carries, for the message info sheet; null when nothing in the chat points at it. */
    val chatMessageId: Long? = null,
    val state: String = PENDING,
    val attempts: Int = 0,
    val lastAttemptAt: Instant? = null,
    val deliveredAt: Instant? = null,
    /** The mesh peer id whose Giza acknowledged it. */
    val deliveredBy: String? = null,
    /** The event's NIP-40 expiry, or a day after it was written, whichever comes first. */
    val expiresAt: Instant,
    val createdAt: Instant,
) {
    companion object {
        const val PENDING = "pending"

        /** Handed to a Noise session; waiting for the stored-ack. Sent again on the next relink. */
        const val SENT = "sent"
        const val DELIVERED = "delivered"
    }
}
