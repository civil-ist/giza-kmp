package mobi.giza.compose.managers

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DisposableWokRelayJvmTest {
    @Test
    fun preserveLogCopiesExistingLogAcrossCloseAndIsIdempotent() {
        var preserved: Path? = null
        val relay = DisposableWokRelay()
        val workingDir = relay.workingDirectory()
        try {
            assertNull(relay.preserveLog())

            val logFile = workingDir.resolve("wok.log")
            Files.writeString(logFile, "wok diagnostic line\n")

            preserved = assertNotNull(relay.preserveLog())
            assertEquals(preserved, relay.preserveLog())
            assertTrue(preserved.parent.fileName.toString().startsWith("giza-compose-wok-preserved-"))
            assertEquals("wok diagnostic line\n", Files.readString(preserved))

            relay.close()
            assertFalse(Files.exists(workingDir))
            assertTrue(Files.exists(preserved))
        } finally {
            relay.close()
            preserved?.parent?.toFile()?.deleteRecursively()
        }
    }
}
