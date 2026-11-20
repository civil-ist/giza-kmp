package mobi.giza.compose.database.model.types

import kotlinx.serialization.Serializable

/**
 * How a chat room is governed.
 *
 * The choice is stamped into the epoch-0 `MarmotGroupData.admin_pubkeys` list,
 * which is what `MarmotInboundManager.processGroupMembershipChanges` reads to
 * flag participants as admins on every side of the group.
 */
@Serializable
enum class ChatRoomType {
    /** Only the member who created the room administers it. */
    CONVENIENT,

    /**
     * Every member administers the room, and a change needs a threshold of them
     * to approve it. The rules for that threshold are [mobi.giza.compose.managers.Quorum]'s.
     */
    ROBUST,
}
