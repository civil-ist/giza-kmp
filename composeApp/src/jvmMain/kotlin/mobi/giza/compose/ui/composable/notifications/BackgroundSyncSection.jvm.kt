package mobi.giza.compose.ui.composable.notifications

import mobi.giza.compose.ui.platform.appName
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.background_desktop_explanation
import org.jetbrains.compose.resources.stringResource

@Composable
actual fun PlatformBackgroundExplanation() {
    Text(stringResource(Res.string.background_desktop_explanation, appName()), style = MaterialTheme.typography.bodyMedium)
}

@Composable
actual fun PlatformBackgroundSettings() = Unit
