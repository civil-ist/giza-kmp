package mobi.giza.compose.extension

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mobi.giza.compose.nostr.chronicle.ChronicleEvent

/**
 * A host's kinds carried by the chronicle to a member who joins late (giza-library.md, Phase 9c):
 * Mantra's documents, which a late member otherwise never sees, since the conversation they came in
 * is forward secret and gone.
 */
class HostChronicleKindsJvmTest {

    private val dialect = 30504
    private val artifact = 30500
    private val chapter = 30502

    private val documents = GizaExtensions(
        kinds = listOf(HostKind(dialect), HostKind(artifact), HostKind(chapter)),
        chronicle = listOf(dialect, artifact, chapter),
    )

    @Test
    fun `the chronicle carries the host's kinds, in the order it named them`() {
        val kinds = ChronicleEvent.kindsOf(documents)

        assertEquals(setOf(dialect, artifact, chapter), kinds.all)
        // The host's order, not the numbers': a dialect before the artifact written in it.
        assertEquals(listOf(0, 1, 2), listOf(dialect, artifact, chapter).map { kinds.applyRank(it) })
    }

    @Test
    fun `without a host the chronicle carries nothing, and is neither asked for nor sent`() {
        val kinds = ChronicleEvent.kindsOf(GizaExtensions.NONE)

        assertTrue(kinds.isEmpty())
        assertNull(kinds.applyRank(1), "a library kind is never chronicled")
    }

    @Test
    fun `a host chronicles only kinds it claims`() {
        assertFailsWith<IllegalArgumentException> {
            GizaExtensions(kinds = listOf(HostKind(dialect)), chronicle = listOf(dialect, artifact))
        }
        // A key state, the replay the allowlist exists to refuse, cannot be named: no host claims it.
        assertFailsWith<IllegalArgumentException> {
            GizaExtensions(kinds = listOf(HostKind(dialect)), chronicle = listOf(30326))
        }
    }

    @Test
    fun `a kind is chronicled once`() {
        assertFailsWith<IllegalArgumentException> {
            GizaExtensions(kinds = listOf(HostKind(dialect)), chronicle = listOf(dialect, dialect))
        }
    }
}
