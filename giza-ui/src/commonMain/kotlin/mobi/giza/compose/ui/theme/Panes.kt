package mobi.giza.compose.ui.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * How wide a list pane should be at [breakpoint], or `null` where M3 asks for one pane.
 *
 * **`null` below expanded is the spec, not caution.** The breakpoints page says not to put
 * two dense panes in a medium window, and `calculatePaneScaffoldDirective` in
 * `material3-adaptive` says the same thing in code: `maxHorizontalPartitions = 1` for both
 * compact and medium. A chat transcript is exactly the dense content that rule is about.
 *
 * The two widths are that same function's, so a hand-built pair of panes measures the same
 * as a `ListDetailPaneScaffold` would: `DefaultPreferredWidth` at expanded, and
 * `DefaultPreferredWidthXL` from large upward, where the directive also allows a third
 * partition this app has no content for.
 *
 * **Why not the scaffold itself.** `ListDetailPaneScaffold` earns its API surface by
 * owning the single-pane case too -- showing the detail *instead of* the list on a phone,
 * and animating between them. This app cannot hand it that: the chat room is a navigation
 * destination reached from eleven places, so on a compact window the detail has to stay a
 * pushed route. A scaffold permanently in its two-pane state would be a `Row` with more
 * words, and a navigator whose history nothing reads.
 */
fun listPaneWidthFor(breakpoint: Breakpoint): Dp? = when (breakpoint) {
    Breakpoint.Compact, Breakpoint.Medium -> null
    Breakpoint.Expanded -> 360.dp
    Breakpoint.Large, Breakpoint.ExtraLarge -> 412.dp
}

/** How a room draws an open thread: beside its transcript, or as a screen of its own. */
enum class ThreadLayout { Beside, FullScreen }

/**
 * Whether an open thread fits beside the room's transcript at [breakpoint] (docs/thread-screen.md, D4).
 *
 * Read from the window, as every layout decision here is, and not from the room's own
 * width. A pushed room has the whole window, and from expanded a 460dp thread leaves the
 * transcript 380dp. The home screen's detail pane shares the window with the room list,
 * so it waits for large, where the pane is 1200 - 412 = 788dp.
 *
 * Below that the thread is a screen of its own, and back returns to the transcript.
 */
fun threadLayoutFor(breakpoint: Breakpoint, isDetailPane: Boolean): ThreadLayout {
    val besideFrom = if (isDetailPane) Breakpoint.Large else Breakpoint.Expanded
    return if (breakpoint.isAtLeast(besideFrom)) ThreadLayout.Beside else ThreadLayout.FullScreen
}
