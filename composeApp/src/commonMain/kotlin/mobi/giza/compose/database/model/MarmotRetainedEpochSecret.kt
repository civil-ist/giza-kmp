package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import mobi.giza.compose.database.model.traits.LocalStoreEntity
import mobi.giza.compose.database.model.traits.TimestampedEntity
import kotlin.time.Clock
import kotlin.time.Instant

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    primaryKeys = ["chatRoomId", "epoch"]
)
data class MarmotRetainedEpochSecret(
    val chatRoomId: String,
    val epoch: Long,
    val senderDataSecret: ByteArray,
    val encryptionSecret: ByteArray,
    val leafCount: Int,
    val exporterSecret: ByteArray = ByteArray(0),

    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = createdAt,
    override val savedAt: Instant = Clock.System.now(),
):  TimestampedEntity, LocalStoreEntity {
    override fun toString(): String =
        "MarmotRetainedEpochSecret(chatRoomId=${chatRoomId.take(8)}…, epoch=$epoch, leafCount=$leafCount, secrets=<secret>)"
}