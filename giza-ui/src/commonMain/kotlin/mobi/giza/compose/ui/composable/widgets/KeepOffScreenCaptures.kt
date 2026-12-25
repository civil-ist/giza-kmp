package mobi.giza.compose.ui.composable.widgets

import androidx.compose.runtime.Composable

/**
 * While composed, keeps the window out of screenshots, screen recordings and the app switcher's
 * snapshot, where the platform offers a way to (docs/notes-to-self.md, D9).
 *
 * - Android sets `FLAG_SECURE` on the activity's window, and clears it when the last caller leaves.
 * - iOS and desktop do nothing yet. iOS has no flag for this: hiding the app switcher's snapshot
 *   needs a cover view on resign-active, which is left for a build that can be run on a Mac.
 *   Desktop has no equivalent at all, and the plan does not claim one.
 */
@Composable
expect fun KeepOffScreenCaptures()
