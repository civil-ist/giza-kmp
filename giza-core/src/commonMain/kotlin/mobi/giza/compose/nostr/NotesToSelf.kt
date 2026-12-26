package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.concurrent.Volatile
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom

/**
 * A profile's notes to self: the NIP-17 room whose only member is the profile itself.
 * docs/notes-to-self.md.
 *
 * Nothing here is a new protocol. The room is the one [ChatRoom.deriveChatRoomId] already gives
 * the member set `{user}`, so every device holding the key arrives at the same room, and a note
 * written in Bennu or Amethyst lands in it too.
 *
 * Pure functions of their arguments, with no database, so the rules are testable without Room.
 */
object NotesToSelf {

    /**
     * The last answer [roomIdFor] gave. One profile is active at a time, and the derivation is
     * secp256k1 point work that the chat list would otherwise repeat for every row it draws.
     * An immutable pair behind a volatile reference: a race can only compute it twice.
     */
    @Volatile
    private var lastRoomId: Pair<HexKey, HexKey>? = null

    /** The id of [userPublicKey]'s notes room, whether or not this device has stood it up yet. */
    fun roomIdFor(userPublicKey: HexKey): HexKey {
        val key = userPublicKey.lowercase()
        lastRoomId?.let { (user, roomId) -> if (user == key) return roomId }
        val roomId = ChatRoom.deriveChatRoomId(setOf(key))
        lastRoomId = key to roomId
        return roomId
    }

    /**
     * [roomIdFor], or null for a key that is not a point on the curve. Nothing that holds such a
     * key can have written a note, so the question "is this its notes room" is simply no.
     */
    fun roomIdOrNull(userPublicKey: HexKey): HexKey? = runCatching { roomIdFor(userPublicKey) }.getOrNull()

    /** Whether [chatRoomId] is [userPublicKey]'s notes room, for code holding only the two ids. */
    fun isNotesRoomOf(chatRoomId: String, userPublicKey: HexKey): Boolean =
        chatRoomId.equals(roomIdOrNull(userPublicKey), ignoreCase = true)

    /**
     * Whether [chatRoom] is its owner's notes to self (Phase 0, check 2).
     *
     * A NIP-17 room's id is derived from its member set, so the id alone says the members are
     * `{user}` -- no participant rows needed, and the same answer on every device. A Marmot room
     * can shrink to one member, but its id is the group's and never this derivation, and the
     * `mlsGroupState` clause says so outright rather than leaning on that.
     */
    fun isNotesToSelf(chatRoom: ChatRoom): Boolean =
        chatRoom.mlsGroupState == null && chatRoom.id.equals(roomIdOrNull(chatRoom.userPublicKey), ignoreCase = true)

    /**
     * Whom a rumor in a room of [memberPublicKeys] is addressed to (D2): everyone but the sender,
     * or the sender alone when nobody else is in the room. NIP-17 names the receivers in `p` tags,
     * and in a note to self the receiver is the author -- which is also what quartz, and so
     * Amethyst, writes (Phase 0, check 8). The room id does not move, because the author is
     * already in the set it is derived from.
     */
    fun receiverKeys(memberPublicKeys: Collection<HexKey>, userPublicKey: HexKey): List<HexKey> {
        val others = memberPublicKeys.filterNot { it.equals(userPublicKey, ignoreCase = true) }.distinct()
        return others.ifEmpty { listOf(userPublicKey) }
    }

    /**
     * [rooms] with the notes room first and the rest in the order given (D10). A stable sort, so
     * the chat list's own order -- newest activity first -- is untouched below it.
     */
    fun pinnedFirst(rooms: List<LocalChatRoom>): List<LocalChatRoom> = rooms.sortedBy { if (it.isNotesToSelf) 0 else 1 }

    /**
     * The tags of the kind 5 that deletes the note whose rumor id is [rumorId] (D8): addressed to
     * the author like every note, naming the rumor, and saying it was a chat message. The same
     * shape as quartz's `createDeletionNIP17` (Phase 0, check 8).
     */
    fun deletionTags(userPublicKey: HexKey, rumorId: HexKey): Array<Array<String>> = arrayOf(
        arrayOf("p", userPublicKey),
        arrayOf("e", rumorId.lowercase()),
        arrayOf("k", "14"),
    )

    /** The rumor ids a kind 5's [tags] name. */
    fun deletedIds(tags: Array<Array<String>>): Set<HexKey> =
        tags.filter { it.size >= 2 && it[0] == "e" }.mapTo(HashSet()) { it[1].lowercase() }

    /**
     * Whether a message may be saved into notes to self (D11): words someone wrote, in a room that
     * is not the notes room, and either the user's own or one that was never meant to disappear.
     * Keeping a message its sender set to disappear would undo the sender's choice
     * (docs/disappearing-messages.md, D1), so the offer is absent rather than disabled.
     */
    fun canSaveToNotes(
        isInNotesRoom: Boolean,
        messageType: String,
        content: String,
        isOwn: Boolean,
        expires: Boolean,
    ): Boolean = !isInNotesRoom &&
        messageType == ChatMessage.TYPE_MESSAGE &&
        content.isNotBlank() &&
        (isOwn || !expires)
}
