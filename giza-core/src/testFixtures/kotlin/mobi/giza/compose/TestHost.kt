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
