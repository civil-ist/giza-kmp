package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable

/**
 * Tells the platform the screen is fully drawn once [predicate] holds: Android's
 * `reportFullyDrawn`, which is what a cold start's "Fully drawn" time measures
 * (docs/android-performance.md, Phase 0). Nothing elsewhere. Only the first report in a process
 * counts, so put it on the screen a cold start is for.
 */
@Composable
expect fun ReportDrawnWhen(predicate: () -> Boolean)
