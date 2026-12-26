package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A reaction (`kind:7`) attached to a chat message inside a Marmot or NIP-17 room.
 *
 * [eventId], [targetEventId], and [reactorPublicKey] are stored as lowercase 64-char hex.
 * [chatRoomId] preserves the owning [ChatRoom.id] casing for foreign-key matching.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("chatRoomId"),
        Index(value = ["chatRoomId", "targetEventId"]),
        Index("expiresAt"),
    ],
)
data class ChatReaction(
    @PrimaryKey
    val eventId: HexKey,
    val chatRoomId: String,
    val targetEventId: HexKey,
    val reactorPublicKey: HexKey,
    val emoji: String,
    val createdAt: Instant = Clock.System.now(),
    val expiresAt: Instant? = null,
)
