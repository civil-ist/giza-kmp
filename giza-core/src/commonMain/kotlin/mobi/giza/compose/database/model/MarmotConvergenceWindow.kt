package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey

/**
 * A current-profile room's convergence window: the recent states a competing Commit may have
 * been authored against, the Commits that joined them, and the contests already decided.
 *
 * marmot-kmp settles a fork by replaying both branches from a retained parent and keeping the
 * one every member's comparison picks. That only works if the parent is still there when the
 * second half of the fork arrives. Without this row a restarted device holds only its tip, so a
 * competitor of the Commit it last applied authenticates against nothing it retains, is read as
 * an echo, and the device stays on its own branch for good -- every later message from the
 * group is undecryptable, and every message it sends is unreadable to the group
 * (docs/marmot-convergence-window.md). Android ends the process whenever it likes, so "a
 * restart between the two halves" is the common case on a phone, not a corner.
 *
 * [record] is the library's own encoding (`RetainedConvergenceWindow`), opaque here the way
 * [MarmotSenderRatchet.record] is: nothing re-encodes it, and `MarmotConvergenceEngine` checks on
 * restore that it ends at the state the room restored to, ignoring it otherwise. It holds the
 * private state of up to `max_rewind_commits + 1` epochs, so it is encrypted at rest under the
 * database DEK like `ChatRoom.mlsGroupState`, and it goes wherever that state goes: with the
 * room (the foreign key), on a leave or an eviction, and in a rollback quarantine.
 *
 * One row per room, replaced whole each time the window moves -- once per Commit.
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
)
data class MarmotConvergenceWindow(
    @PrimaryKey
    val chatRoomId: HexKey,
    val record: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is MarmotConvergenceWindow &&
                    chatRoomId == other.chatRoomId &&
                    record.contentEquals(other.record)
            )

    override fun hashCode(): Int = 31 * chatRoomId.hashCode() + record.contentHashCode()

    override fun toString(): String =
        "MarmotConvergenceWindow(chatRoomId=${chatRoomId.take(8)}…, record=<secret ${record.size}B>)"
}
