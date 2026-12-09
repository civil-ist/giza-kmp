package mobi.giza.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlatformAndroidTest {

    @Test
    fun envPrefersSystemEnvAndFallsBackToBuildConfigForDmRelays() {
        val buildConfigOnly = AndroidPlatform(
            configuredDmRelays = "  wss://relay.twentyone.ist  ",
            systemEnv = { null },
        )
        assertEquals("wss://relay.twentyone.ist", buildConfigOnly.env("GIZA_DM_RELAYS"))
        assertNull(buildConfigOnly.env("UNRELATED_VAR"))

        val runtimeOverride = AndroidPlatform(
            configuredDmRelays = "wss://relay.twentyone.ist",
            systemEnv = { key -> if (key == "GIZA_DM_RELAYS") " wss://relay.example " else "yes" },
        )
        assertEquals("wss://relay.example", runtimeOverride.env("GIZA_DM_RELAYS"))
        assertEquals("yes", runtimeOverride.env("UNRELATED_VAR"))

        val blankInputs = AndroidPlatform(
            configuredDmRelays = "   ",
            systemEnv = { "   " },
        )
        assertNull(blankInputs.env("GIZA_DM_RELAYS"))
        assertNull(blankInputs.env("OTHER"))
    }
}
