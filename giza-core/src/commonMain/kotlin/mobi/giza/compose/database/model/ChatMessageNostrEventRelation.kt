package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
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
            entity = NostrEvent::class,
            parentColumns = ["id"],
            childColumns = ["nostrEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    // Read by message for every transcript row (docs/android-performance.md, Phase 1.2).
    indices = [Index("chatMessageId"), Index("nostrEventId")],
)
data class ChatMessageNostrEventRelation(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val chatMessageId: Long,
    val nostrEventId: HexKey,

    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = Clock.System.now(),
    override val savedAt: Instant = Clock.System.now(),
): mobi.giza.compose.database.model.traits.TimestampedEntity,
    mobi.giza.compose.database.model.traits.LocalStoreEntity
