package mobi.giza.compose.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import mobi.giza.compose.GizaHost
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.this_app
import org.jetbrains.compose.resources.stringResource

/**
 * The host the screens are drawn for (docs/giza-library.md, Phase 3). `GizaApp` provides the
 * runtime's; a preview or a test that composes one screen alone gets none.
 */
val LocalGizaHost = staticCompositionLocalOf<GizaHost?> { null }

/**
 * The app's name, for the sentences in the catalogue that say it: `stringResource(Res.string.x,
 * appName())`. Composed without a host -- a preview, a screen under test -- a sentence reads
 * "this app" rather than naming one.
 */
@Composable
fun appName(): String = LocalGizaHost.current?.appName ?: stringResource(Res.string.this_app)
