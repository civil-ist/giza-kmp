package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.model.traits.LocalStoreEntity
import mobi.giza.compose.database.model.traits.TimestampedEntity
import mobi.giza.compose.database.model.types.ShareRepairStage

/**
 * One repair of a participant id at one generation -- bringing back a member a
 * refresh left stale, with reduced FROST enrollment (docs/frost-share-refresh.md,
 * Phase 10). The id is the session id the enrollment binds every message to.
 */
@Entity(
    // One row per profile taking part (docs/two-profiles-in-one-group.md, D3): the id is the
    // target's, carried on the wire, so it is the same for two profiles on one phone.
    primaryKeys = ["id", "userPublicKey"],
    foreignKeys = [
        ForeignKey(entity = ChatRoom::class, parentColumns = ["id"], childColumns = ["chatRoomId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("chatRoomId"), Index("dkgSessionId")],
)
data class ShareRepairSession(
    /** 32 bytes hex, chosen by the target, and the enrollment's session id. */
    val id: String,
    val chatRoomId: String,
    val dkgSessionId: String,
    /** The generation the target is brought back into. */
    val generation: Int,
    /** The participant id being repaired. */
    val targetId: Int,
    /** Who asked: the identity that will hold the share. */
    val targetPublicKey: HexKey,
    /** The host key the target asked under, which the helpers encrypt to. */
    val targetHostPublicKey: HexKey,
    /** The helpers' participant ids, ascending, comma separated: t live members of the generation. */
    val helperIds: String,
    /** Whose profile this row is, and the other half of the key: every read by [id] names it. */
    val userPublicKey: HexKey,
    val stage: ShareRepairStage = ShareRepairStage.COLLECTING,
    /** Secret. A helper's round-1.1 randomness. */
    val sessionRandom: HexKey,
    val helpApprovedAt: Instant? = null,
    val approvalRequested: Boolean = false,
    val failureReason: String? = null,
    /**
     * The `n` the reduced enrollment runs with, when it is not the key's: for an
     * enrollment at a new id it is that id -- the table had n entries before the
     * new member's public share was added (docs/member-admin-promotion.md, Phase 8).
     * Null for a repair, which uses the current table's size.
     */
    val nParticipants: Int? = null,
    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = createdAt,
    override val savedAt: Instant = createdAt,
) : TimestampedEntity, LocalStoreEntity {
    fun helperIdList(): List<Int> = helperIds.split(",").mapNotNull { it.trim().toIntOrNull() }

    override fun toString(): String =
        "ShareRepairSession(id=${id.take(8)}…, room=${chatRoomId.take(8)}…, generation=$generation, stage=$stage, sessionRandom=<secret>)"
}
