package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.nostr.frost.GovernanceSupportEvent

/**
 * Who in a keyed room has said their device follows signed commits, and this
 * device saying it. docs/member-admin-promotion.md, D4 and Phase 4b.
 *
 * The rule cannot be switched on while anybody in the room would be left behind
 * by it: a device that does not know it applies the bare commits Giza drops and
 * reads none of the envelopes, and is in a different group from the first change.
 * So each device says, once per room, that it can follow: when it is welcomed in,
 * when it starts, when the room's screen is opened, and back when it hears another
 * say it.
 *
 * Joining has to be one of them. A member invited after the others said it cannot
 * read what they said -- it was sent at an epoch before theirs -- so it never hears
 * anybody to answer, and nobody says it again. Until it opened the room's screen
 * the room waited on it, and nobody could be made an admin. See
 * docs/remove-convenient-groups.md, "After the build".
 */
object GovernanceSupport {

    /** The accounts that have said, in [chatRoomId], that they follow signed commits. */
    suspend fun supporters(database: GizaDatabase, chatRoomId: String): Set<HexKey> =
        database.marmotInnerEventDao().getByChatRoomAndKinds(chatRoomId, listOf(GovernanceSupportEvent.KIND))
            .filter { row -> row.tags.any { it.size >= 2 && it[0] == GovernanceSupportEvent.VERSION_TAG && it[1] == GovernanceSupportEvent.VERSION } }
            .map { it.publicKey }
            .toSet()

    /** The members of [group] who have not said it yet. */
    suspend fun missing(database: GizaDatabase, chatRoomId: String, group: MlsGroup): Set<HexKey> =
        AdminGovernance.members(group) - supporters(database, chatRoomId)

    /**
     * Says, for [me], that this device follows signed commits in [chatRoomId] -- once:
     * nothing happens when it already has. Only in a keyed room, which is the only
     * kind the rule can be switched on in. Returns whether it said it now.
     */
    suspend fun announce(database: GizaDatabase, chatRoomId: String, group: MlsGroup, me: HexKey): Boolean {
        if (!AdminGovernance.isKeyedRoom(group)) return false
        if (me in supporters(database, chatRoomId)) return false
        val tags = GovernanceSupportEvent.assembleTags(chatRoomId)
        val createdAt = Clock.System.now().epochSeconds
        val id = EventHasher.hashId(pubKey = me, createdAt = createdAt, kind = GovernanceSupportEvent.KIND, tags = tags, content = "")
        // Unsent: the outbound worker puts an inner event with no group event behind
        // it into the room, as it does for every manager's messages.
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = id,
                publicKey = me,
                kind = GovernanceSupportEvent.KIND,
                createdAt = Instant.fromEpochSeconds(createdAt),
                tags = tags,
                content = "",
                chatRoomId = chatRoomId,
            )
        )
        return true
    }

    /**
     * [announce] for every room this device is in, for the members who joined
     * before joining was one of the times it is said. Once per start, and a read
     * with no write for a room that has it already. One room that will not open is
     * logged and passed over.
     *
     * @return how many rooms it was said in now.
     */
    suspend fun announceAll(database: GizaDatabase): Int =
        database.chatRoomDao().getChatRoomIdsWithMlsState().count { chatRoomId ->
            runCatching {
                val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return@runCatching false
                if (room.chatRoom.leftGroupAt != null || room.chatRoom.marmotProfile() != MarmotProfile.CURRENT) return@runCatching false
                val group = database.marmotEngine.groupFor(room.routingId) ?: return@runCatching false
                announce(database, chatRoomId, group, room.chatRoom.userPublicKey)
            }.getOrElse {
                logger.e("Could not say $chatRoomId follows signed commits", it)
                false
            }
        }

    private val logger = Logger.withTag("GovernanceSupport")
}
