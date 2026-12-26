package mobi.giza.compose.managers

import mobi.giza.compose.SourceTree
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A Marmot room is minted in exactly two places, and grows after its founding
 * through exactly one.
 *
 * - `MarmotGroupCreation`, a robust group's admin room or a subgroup's: its id is
 *   derived from the threshold key the group made, and its admins are the
 *   ceremony's participants. It is also the only caller of `addMembers`, the
 *   founding invite;
 * - `MarmotOutboundDao.createMlsDirectMessageChatRoom`, a one-to-one chat started
 *   from a profile: two people, its creator the only admin, and no key. A chat is
 *   not a group, and two people cannot carry a threshold.
 *
 * After its founding a room takes a member only through
 * `AddMemberToChatRoomConfirmationViewModel`, which refuses a room with no key
 * behind it: a one-to-one chat grown by a third person would be a group run by
 * one person.
 *
 * A third minter used to exist: the "convenient" group, which its creator ran
 * alone. Every group a member makes is robust now -- see
 * docs/remove-convenient-groups.md.
 *
 * Like `CeremonyEntryPointsJvmTest` this counts calls rather than proving
 * anything about them, which is the point: it fails the day another minter or
 * another way in appears, and adding one is a decision somebody makes here.
 */
class MarmotRoomEntryPointsJvmTest {

    /** Every module's common sources (SourceTree): the entry points are view models, in giza-ui. */
    private val sources: Sequence<File> = SourceTree.kotlinFiles(listOf("commonMain")).asSequence()

    private fun callersOf(call: String): Set<String> =
        sources
            .filter { it.isFile && it.extension == "kt" }
            .filter { call in it.readText() }
            .map { it.nameWithoutExtension }
            .toSet()

    @Test
    fun `a Marmot room is minted in two places and no others`() {
        assertEquals(
            setOf("MarmotGroupCreation", "MarmotOutboundDao"),
            callersOf("MarmotGroupFactory.create("),
        )
    }

    @Test
    fun `a room's founding invite is sent from one place`() {
        assertEquals(
            setOf("MarmotGroupCreation"),
            callersOf("chatRepository.addMembers("),
        )
    }

    @Test
    fun `a member joins an existing room through one screen, which checks for a key`() {
        assertEquals(
            setOf("AddMemberToChatRoomConfirmationViewModel"),
            callersOf("chatRepository.inviteMember("),
        )
    }
}
