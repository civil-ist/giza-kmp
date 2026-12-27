package mobi.giza.compose.database.importing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The old database is deleted only after a confirmed import and one more launch. */
class LegacyImportLedgerJvmTest {

    private class Memory(var value: String? = null) : LegacyImportLedger.Store {
        override fun read(): String? = value
        override fun write(value: String) { this.value = value }
    }

    @Test
    fun `an import is retired only on the launch after it`() {
        val store = Memory()
        val ledger = LegacyImportLedger(store)

        assertEquals(LegacyImportLedger.State.NOT_IMPORTED, ledger.onLaunch())
        ledger.recordImported()
        assertEquals(LegacyImportLedger.State.IMPORTED, ledger.state)
        // Not in the same launch: nothing has yet proved the library database opens on its own.
        assertFailsWith<IllegalStateException> { ledger.recordRetired() }

        val nextLaunch = LegacyImportLedger(store)
        assertEquals(LegacyImportLedger.State.READY_TO_RETIRE, nextLaunch.onLaunch())
        nextLaunch.recordRetired()
        assertEquals(LegacyImportLedger.State.RETIRED, LegacyImportLedger(store).onLaunch())
    }

    @Test
    fun `an import is recorded once`() {
        val ledger = LegacyImportLedger(Memory())
        ledger.recordImported()
        assertFailsWith<IllegalStateException> { ledger.recordImported() }
    }

    @Test
    fun `an unreadable entry reads as not imported, which the empty-database check then corrects`() {
        assertEquals(LegacyImportLedger.State.NOT_IMPORTED, LegacyImportLedger(Memory("garbage")).state)
    }
}
