package mobi.giza.compose

/**
 * A host for tests (docs/giza-library.md, Phase 3). Deliberately not Giza's: a test that passes
 * only because the engine happened to spell "Giza" somewhere is a test of the brand, not of the
 * engine. A test of Giza's own values uses `mobi.giza.app.GizaAppHost`.
 */
val TestHost = GizaHost(
    appName = "Test app",
    clientTag = "test-app",
    keyPackageClientName = "test-app",
    remoteSignerClientName = "Test app",
    remoteSignerClientUrl = "https://test.invalid",
    desktopDataDirName = "test-app",
)

/** A NIP-46 pool that introduces itself as [TestHost]. */
fun testRemoteSignerPool() = mobi.giza.compose.identity.remote.RemoteSignerPool(
    clientMetadata = mobi.giza.compose.identity.remote.RemoteSignerPool.clientMetadataOf(TestHost),
)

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
