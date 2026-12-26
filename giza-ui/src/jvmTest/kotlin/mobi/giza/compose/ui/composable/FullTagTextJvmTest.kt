package mobi.giza.compose.ui.composable

import mobi.giza.compose.bunker.GroupBunkerPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * How the signing screen spells a tag out in full. Split from GroupBunkerJvmTest when the engine and
 * the screens became separate modules (docs/giza-library.md, Phase 4): the bunker is the engine's,
 * the rendering is the screen's.
 */
class FullTagTextJvmTest {

    @Test
    fun `a tag too long to summarise is shown whole`() {
        val longName = "x".repeat(GroupBunkerPolicy.MAX_TAG_ELEMENT_BYTES) + "-signed-security-suffix"
        assertEquals("[\"name\",\"$longName\"]", fullTagText(listOf("name", longName)))
    }

    @Test
    fun `a comma inside a value is not taken for a separator`() {
        assertNotEquals(
            fullTagText(listOf("a", "b, c")),
            fullTagText(listOf("a", "b", "c")),
        )
    }
}
