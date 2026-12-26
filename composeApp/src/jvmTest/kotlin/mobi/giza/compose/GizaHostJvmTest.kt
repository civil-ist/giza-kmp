package mobi.giza.compose

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.runBlocking
import mobi.giza.app.GizaAppHost
import mobi.giza.compose.identity.remote.RemoteSignerPool
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.giza_will_delete_the_nsec_for_s_from_this
import mobi.giza.compose.resources.notifications_not_allowed
import mobi.giza.compose.ui.platform.LocalGizaHost
import mobi.giza.compose.ui.platform.appName
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * That who the app is comes from its host and nowhere else (docs/giza-library.md, Phase 3).
 *
 * civil.ist, Curare and Mantra will draw these screens and run this engine under their own names.
 * Each check here is one place a name used to be written into the library.
 */
class GizaHostJvmTest {

    @Test
    fun `a sentence that named Giza names the host`() = runBlocking {
        assertEquals(
            "This device is not letting Test app show notifications.",
            getString(Res.string.notifications_not_allowed, TestHost.appName),
        )
    }

    @Test
    fun `a sentence that already took an argument takes the name after it`() = runBlocking {
        val sentence = getString(Res.string.giza_will_delete_the_nsec_for_s_from_this, "npub1alice", TestHost.appName)
        assertTrue(sentence.startsWith("Test app will delete the nsec for npub1alice from this device."), sentence)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the screens read the name from the host they are given`() = runDesktopComposeUiTest {
        var provided: String? = null
        var unprovided: String? = null
        setContent {
            CompositionLocalProvider(LocalGizaHost provides TestHost) { provided = appName() }
            unprovided = appName()
        }
        waitForIdle()
        assertEquals("Test app", provided)
        // A screen composed alone -- a preview, a test -- names no app rather than a wrong one.
        assertEquals("this app", unprovided)
    }

    @Test
    fun `a NIP-46 signer is shown the host's name and address`() {
        val metadata = RemoteSignerPool.clientMetadataOf(TestHost)
        assertEquals("Test app", metadata.name)
        assertEquals("https://test.invalid", metadata.url)
    }

    @Test
    fun `Giza's own values are the constants they replaced`() {
        // Each of these was a constant in the engine before Phase 3. Moving one would change what
        // Giza puts on the wire (the client tags) or strand every desktop install (the directory).
        assertEquals("Giza", GizaAppHost.appName)
        assertEquals("Giza", GizaAppHost.clientTag)
        assertEquals("giza", GizaAppHost.keyPackageClientName)
        assertEquals("Giza", GizaAppHost.remoteSignerClientName)
        assertEquals("https://giza.mobi", GizaAppHost.remoteSignerClientUrl)
        assertEquals("giza", GizaAppHost.desktopDataDirName)
        // Giza never spelled its on-disk names any other way, so it honours no older ones.
        assertEquals(HostLegacyNames.NONE, GizaAppHost.legacyNames)
    }
}
