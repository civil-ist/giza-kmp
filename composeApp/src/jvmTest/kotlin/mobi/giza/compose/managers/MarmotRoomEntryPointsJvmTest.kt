package mobi.giza.compose.managers

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A Marmot room is minted in exactly two places, and members are put into one
 * only when it is founded.
 *
 * - `MarmotGroupCreation`, a robust group's admin room or a subgroup's: its id is
 *   derived from the threshold key the group made, and its admins are the
 *   ceremony's participants;
 * - `MarmotOutboundDao.createMlsDirectMessageChatRoom`, a one-to-one chat started
 *   from a profile: two people, its creator the only admin, and no key. A chat is
 *   not a group, and two people cannot carry a threshold.
 *
 * A third used to exist: the "convenient" group, which its creator ran alone.
 * Every group a member makes is robust now -- see docs/remove-convenient-groups.md.
 *
 * Like `CeremonyEntryPointsJvmTest` this counts calls rather than proving
 * anything about them, which is the point: it fails the day a third minter
 * appears, or the day something can add a member to a room after its founding
 * -- which would let a one-to-one chat grow into a group run by one person.
 * Adding either is a decision somebody makes here.
 */
class MarmotRoomEntryPointsJvmTest {

    private val source: File =
        File("src").takeIf { it.resolve("commonMain").isDirectory } ?: File("composeApp/src")

    private fun callersOf(call: String): Set<String> =
        source.resolve("commonMain/kotlin").walkTopDown()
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
    fun `members are added to a room only at its founding`() {
        assertEquals(
            setOf("MarmotGroupCreation"),
            callersOf("chatRepository.addMembers("),
        )
    }
}
