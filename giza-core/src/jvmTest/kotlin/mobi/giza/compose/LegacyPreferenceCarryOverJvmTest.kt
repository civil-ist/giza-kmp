package mobi.giza.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android's stay-connected choice, kept by an older release of a host in a preferences file of its
 * own spelling ([HostLegacyNames.androidBackgroundPreferences]), is carried over once rather than
 * reset to off. `StayConnectedService.isOn` reads it through [LegacyPreferenceCarryOver].
 */
class LegacyPreferenceCarryOverJvmTest {

    private class Files : LegacyPreferenceCarryOver.BooleanFiles {
        val values = mutableMapOf<Pair<String, String>, Boolean>()
        var writes = 0
        override fun get(file: String, key: String) = values[file to key]
        override fun put(file: String, key: String, value: Boolean) {
            writes++
            values[file to key] = value
        }
    }

    private fun read(files: Files, legacy: List<String> = listOf(LEGACY)) =
        LegacyPreferenceCarryOver.read(files, CURRENT, legacy, KEY, default = false)

    @Test
    fun `an older release's choice is copied once, then read from the library's file`() {
        val files = Files().apply { values[LEGACY to KEY] = true }

        assertTrue(read(files))
        assertEquals(true, files.values[CURRENT to KEY])
        assertEquals(1, files.writes)

        // Changing the old file afterwards changes nothing, and nothing more is written.
        files.values[LEGACY to KEY] = false
        assertTrue(read(files))
        assertEquals(1, files.writes)
    }

    @Test
    fun `the library's own value wins over the old one`() {
        val files = Files().apply {
            values[CURRENT to KEY] = false
            values[LEGACY to KEY] = true
        }
        assertFalse(read(files))
        assertEquals(0, files.writes)
    }

    @Test
    fun `with no value anywhere it defaults to off and writes nothing`() {
        val files = Files()
        assertFalse(read(files))
        assertNull(files.values[CURRENT to KEY])
        assertEquals(0, files.writes)
    }

    @Test
    fun `without the host's legacy file the choice resets, which is the bug`() {
        val files = Files().apply { values[LEGACY to KEY] = true }
        assertFalse(read(files, legacy = emptyList()))
    }

    private companion object {
        const val CURRENT = "giza_background"
        const val LEGACY = "oldapp_background"
        const val KEY = "stay_connected"
    }
}
