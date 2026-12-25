package mobi.giza.compose.managers

import mobi.giza.compose.SourceTree
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A key ceremony is started in exactly three places, each of which knows what
 * the ceremony is for.
 *
 * - group creation (`SelectQuorumViewModel`), a new group's own key;
 * - the subgroup picker (`SelectSubgroupAdminsViewModel`), a subgroup's key,
 *   held in its parent's room;
 * - `CreateSharedKeyViewModel`, a new group from the members of an existing NIP-17
 *   room: its first, or another beside the ones they have
 *   (docs/nip17-multiple-ceremonies.md).
 *
 * A fourth used to exist: the ceremony screen offered "Start key ceremony" from
 * the same button slot its approvals used, and a member coming back from
 * approving a subgroup's ceremony opened a second, whole-room one in the
 * parent's room. See docs/ceremony-creation.md.
 *
 * This counts calls rather than proving anything about them, which is the
 * point: it fails the day a fourth appears, so that adding one is a decision
 * somebody makes here rather than a button somebody adds to a screen.
 */
class CeremonyEntryPointsJvmTest {

    /** Every module's common sources (SourceTree): the entry points are view models, in giza-ui. */
    private val sources: Sequence<File> = SourceTree.kotlinFiles(listOf("commonMain")).asSequence()

    @Test
    fun `a ceremony is opened from three screens and no others`() {
        val callers = sources
            .filter { it.isFile && it.extension == "kt" }
            .filter { "dkgRepository.proposeRitual(" in it.readText() }
            .map { it.nameWithoutExtension }
            .toSet()

        assertEquals(
            setOf(
                "SelectQuorumViewModel",
                "SelectSubgroupAdminsViewModel",
                "CreateSharedKeyViewModel",
            ),
            callers,
        )
    }
}
