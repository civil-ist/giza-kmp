package mobi.giza.compose.calls

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.call.CallSignal

/** What a conversation's call button does (docs/p2p-group-calls.md, Which chats get a call). */
sealed interface CallOption {
    /** No call here: notes to self, a room the user left, or a NIP-17 room past the cap. */
    data object None : CallOption

    /** A one-to-one conversation: the call of docs/p2p-voice-calls.md. */
    data class Direct(val peer: HexKey) : CallOption

    /** A group of up to [CallRooms.MAX_MESH] people: every other member is rung. */
    data class Group(val roomId: String, val members: Set<HexKey>) : CallOption

    /** A Marmot group past the cap: the caller picks who to ring (G3). */
    data class Picker(val roomId: String, val members: Set<HexKey>) : CallOption
}

/**
 * Which conversations have a call and who it reaches, and which conversation an arriving offer
 * belongs to. docs/p2p-group-calls.md, G3-G6. The call button and the ring decision go by the
 * same rules, so a room that shows the button is one whose offers ring.
 *
 * A Group DM conversation -- NIP-17 at a group's npub -- is not a room here at all: it lives in
 * its own tables, and no single device holds the group's key to sign or answer a call with.
 */
object CallTargets {

    /**
     * Everyone in [room] a call could reach -- its members but its owner -- or null when [room]
     * takes no call: notes to self, a room left or deleted, or one its owner is not in.
     */
    fun membersOf(room: LocalChatRoom): Set<HexKey>? {
        val chat = room.chatRoom
        if (room.isNotesToSelf || chat.leftGroupAt != null || chat.deletedAt != null) return null
        val me = chat.userPublicKey.lowercase()
        val keys = room.accountParticipants.map { it.participant.participantPublicKey.lowercase() }.toSet()
        if (me !in keys) return null
        return (keys - me).ifEmpty { null }
    }

    /** Whether a call in [room] is a group call: a Marmot group, a NIP-17 room of three or more, or a named one. */
    fun isGroupRoom(room: LocalChatRoom, members: Set<HexKey>): Boolean =
        room.chatRoom.mlsGroupState != null || members.size > 1 || !room.chatRoom.subject.isNullOrBlank()

    /** What [room]'s call button does. */
    fun optionFor(room: LocalChatRoom): CallOption {
        val members = membersOf(room) ?: return CallOption.None
        if (!isGroupRoom(room, members)) return CallOption.Direct(members.single())
        if (members.size + 1 <= CallRooms.MAX_MESH) return CallOption.Group(room.chatRoom.id, members)
        // A NIP-17 room's call names everyone in it, so past the cap it has none (G3).
        return if (room.chatRoom.mlsGroupState != null) CallOption.Picker(room.chatRoom.id, members) else CallOption.None
    }

    /** Who [option] calls when the button is pressed, or null for a picker, which asks first. */
    fun targetOf(option: CallOption): CallTarget? = when (option) {
        is CallOption.Direct -> CallTarget.Direct(option.peer)
        is CallOption.Group -> CallTarget.Group(option.roomId, option.members, option.members)
        is CallOption.Picker, CallOption.None -> null
    }

    /**
     * The conversation [offer] rings in, for [me], or null when it rings nowhere (G4, G5):
     *
     * 1. the room its hint names -- and if the hint names none of [me]'s rooms, nowhere;
     * 2. else, for a call between two people, [me]'s one-to-one conversation with the caller;
     * 3. else the NIP-17 room whose people are exactly the call's;
     * 4. else, for a group call, the Marmot group, most recently active first, every person of
     *    the call is in. A call between two people without a hint rings only in their one-to-one
     *    conversation, as before group calls (docs/p2p-voice-calls.md, D1).
     *
     * Whichever is found, every person the offer names must be of it -- exactly, for a NIP-17
     * room, whose identity is its people -- or the offer rings nowhere. [rooms] lists [me]'s
     * rooms, newest activity first.
     */
    fun roomFor(rooms: List<LocalChatRoom>, me: HexKey, offer: CallSignal): CallRoom? {
        val self = me.lowercase()
        val people = offer.groupMembers.map { it.lowercase() }.toSet() - self
        val candidates = rooms.filter { it.chatRoom.userPublicKey.equals(self, ignoreCase = true) }
            .mapNotNull { room -> membersOf(room)?.let { room to it } }

        fun fits(room: LocalChatRoom, members: Set<HexKey>): Boolean =
            if (room.chatRoom.mlsGroupState != null) members.containsAll(people) else members == people

        fun callRoomOf(room: LocalChatRoom, members: Set<HexKey>): CallRoom {
            val group = isGroupRoom(room, members)
            return CallRoom(
                roomId = room.chatRoom.id,
                members = members + self,
                quiet = group && room.chatRoom.notifications == ChatRoom.NOTIFICATIONS_MUTED,
                group = group,
            )
        }

        offer.roomHint?.let { hint ->
            // A hint names the room outright: one this person is not in is a call for others.
            val (room, members) = candidates.firstOrNull { CallRooms.hintOf(it.first.chatRoom.id) == hint } ?: return null
            return if (fits(room, members)) callRoomOf(room, members) else null
        }
        if (!offer.isGroup) {
            candidates.firstOrNull { (room, members) -> !isGroupRoom(room, members) && members == people }
                ?.let { (room, members) -> return callRoomOf(room, members) }
        }
        candidates.firstOrNull { (room, members) -> room.chatRoom.mlsGroupState == null && isGroupRoom(room, members) && members == people }
            ?.let { (room, members) -> return callRoomOf(room, members) }
        if (offer.isGroup) {
            candidates.firstOrNull { (room, members) -> room.chatRoom.mlsGroupState != null && members.containsAll(people) }
                ?.let { (room, members) -> return callRoomOf(room, members) }
        }
        return null
    }

    /** [roomFor] over [me]'s rooms in [database]. */
    suspend fun roomFor(database: GizaDatabase, me: HexKey, offer: CallSignal): CallRoom? =
        roomFor(database.chatRoomDao().getChatRoomSummaryListByUserPublicKey(me), me, offer)
}
