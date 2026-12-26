package mobi.giza.compose

/**
 * [androidx.compose.ui.test.ComposeUiTest.setContent], under [TestHost]: what a screen shows when an
 * app called "Test app" draws it. A sentence that names the app reads "Test app" here.
 */
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
fun androidx.compose.ui.test.ComposeUiTest.setHostedContent(content: @androidx.compose.runtime.Composable () -> Unit) =
    setContent {
        androidx.compose.runtime.CompositionLocalProvider(
            mobi.giza.compose.ui.platform.LocalGizaHost provides TestHost,
            content = content,
        )
    }
