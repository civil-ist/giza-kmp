package mobi.giza.compose.ui.platform

import androidx.activity.compose.LocalFullyDrawnReporterOwner
import androidx.compose.runtime.Composable

@Composable
actual fun ReportDrawnWhen(predicate: () -> Boolean) {
    // Outside an activity (a preview, a test host) there is nothing to report to.
    if (LocalFullyDrawnReporterOwner.current == null) return
    androidx.activity.compose.ReportDrawnWhen(predicate)
}
