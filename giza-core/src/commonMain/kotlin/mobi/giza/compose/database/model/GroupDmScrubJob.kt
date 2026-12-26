package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant

enum class GroupDmScrubReason { EXPIRY, ADMIN_REMOVAL }

@Entity(
    primaryKeys = ["chatRoomId", "rumorId"],
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("signingSessionId"), Index("storageScrubbedAt")],
)
data class GroupDmScrubJob(
    val chatRoomId: HexKey,
    val rumorId: HexKey,
    val wrapId: HexKey?,
    val signingSessionId: String?,
    val expiresAt: Instant?,
    val reason: GroupDmScrubReason = GroupDmScrubReason.EXPIRY,
    val generation: Long = 0,
    val artifactsDeletedAt: Instant? = null,
    val storageScrubbedAt: Instant? = null,
) {
    companion object {
        const val ADMIN_REMOVAL_ROOM = "admin-removal-room"
        fun adminRemovalSession(sessionId: String) = "admin-removal-session:$sessionId"
    }
}
