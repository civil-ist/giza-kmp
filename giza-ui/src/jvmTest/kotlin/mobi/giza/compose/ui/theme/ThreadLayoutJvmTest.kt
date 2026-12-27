package mobi.giza.compose.ui.theme

import kotlin.test.Test
import kotlin.test.assertEquals

/** docs/thread-screen.md, D4: where an open thread sits, by window and by where the room is. */
class ThreadLayoutJvmTest {

    @Test
    fun `a pushed room puts the thread beside it from expanded`() {
        val expected = mapOf(
            Breakpoint.Compact to ThreadLayout.FullScreen,
            Breakpoint.Medium to ThreadLayout.FullScreen,
            Breakpoint.Expanded to ThreadLayout.Beside,
            Breakpoint.Large to ThreadLayout.Beside,
            Breakpoint.ExtraLarge to ThreadLayout.Beside,
        )
        assertEquals(expected, Breakpoint.entries.associateWith { threadLayoutFor(it, isDetailPane = false) })
    }

    @Test
    fun `the home screen's detail pane waits for large, where it is wide enough`() {
        val expected = mapOf(
            Breakpoint.Compact to ThreadLayout.FullScreen,
            Breakpoint.Medium to ThreadLayout.FullScreen,
            Breakpoint.Expanded to ThreadLayout.FullScreen,
            Breakpoint.Large to ThreadLayout.Beside,
            Breakpoint.ExtraLarge to ThreadLayout.Beside,
        )
        assertEquals(expected, Breakpoint.entries.associateWith { threadLayoutFor(it, isDetailPane = true) })
    }
}
