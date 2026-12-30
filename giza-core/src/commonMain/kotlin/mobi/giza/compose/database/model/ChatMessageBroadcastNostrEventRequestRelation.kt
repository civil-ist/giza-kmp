package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import kotlin.time.Clock
import kotlin.time.Instant

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatMessage::class,
            parentColumns = ["id"],
            childColumns = ["chatMessageId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = BroadcastNostrEventRequest::class,
            parentColumns = ["id"],
            childColumns = ["broadcastNostrEventRequestId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    // A transcript reads these by message for every row it shows (docs/android-performance.md,
    // Phase 1.2), and a delete on either side cascades through the other column.
    indices = [Index("chatMessageId"), Index("broadcastNostrEventRequestId")],
)
data class ChatMessageBroadcastNostrEventRequestRelation(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val chatMessageId: Long,
    val broadcastNostrEventRequestId: Long,
    // Add nostrEventId here...

    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = Clock.System.now(),
    override val savedAt: Instant = Clock.System.now()
): mobi.giza.compose.database.model.traits.TimestampedEntity,
    mobi.giza.compose.database.model.traits.LocalStoreEntity
