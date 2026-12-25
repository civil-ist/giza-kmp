package mobi.giza.compose

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The desktop data directory is named `giza` on every OS, and never `curated`, which is
 * Bennu's. A Giza build that opened Bennu's directory would run Bennu's database and
 * wallet under another schema (docs/giza-rebrand.md, Phase 2). Nothing on screen shows
 * the name, so it is checked here.
 */
class AppDirJvmTest {

    private val osName: String? = System.getProperty("os.name")

    @AfterTest
    fun restoreOsName() {
        if (osName == null) System.clearProperty("os.name") else System.setProperty("os.name", osName)
    }

    @Test
    fun `the directory is giza on linux, macos and windows`() {
        for (os in listOf("Linux", "Mac OS X", "Windows 11")) {
            System.setProperty("os.name", os)
            assertEquals("giza", defaultAppDataDir(mobi.giza.app.GizaAppHost.desktopDataDirName).name, "on $os")
        }
    }
}
