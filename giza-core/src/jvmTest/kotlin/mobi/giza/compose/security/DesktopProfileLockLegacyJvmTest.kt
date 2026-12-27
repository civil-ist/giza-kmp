package mobi.giza.compose.security

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import mobi.giza.compose.HostLegacyNames

/**
 * An upgraded desktop app and the older release of its host it replaced must never both hold
 * a profile directory. The older release locked a file of another name, so the library takes that
 * name too ([HostLegacyNames.desktopProfileLockFileNames]).
 */
class DesktopProfileLockLegacyJvmTest {

    private val appDir: Path = Files.createTempDirectory("giza-legacy-lock-")
    private val legacy = HostLegacyNames(desktopProfileLockFileNames = listOf(LEGACY_NAME))
    private val processes = mutableListOf<Process>()

    @AfterTest
    fun cleanUp() {
        processes.forEach { process ->
            runCatching { process.outputStream.close() }
            if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        appDir.toFile().deleteRecursively()
    }

    @Test
    fun `an older release holding its own lock name makes the upgraded app fail as already running`() {
        val (_, line) = startHolder("raw", appDir.resolve(LEGACY_NAME).toString())
        assertEquals(LegacyProfileLockHolder.LOCKED, line)

        val refusal = assertFailsWith<IllegalStateException> {
            DesktopProfileLock.acquire(appDir.toFile(), legacy)
        }
        assertTrue(refusal.message.orEmpty().contains(LEGACY_NAME), refusal.message)

        // And the library's own lock was given back on the way out, not left held by a process
        // that is about to exit with an error.
        assertTrue(canLockRaw(appDir.resolve(DesktopProfileLock.LOCK_FILE_NAME)))
    }

    @Test
    fun `an older release started second finds its lock name held by the upgraded app`() {
        val (_, line) = startHolder("library", appDir.toString(), LEGACY_NAME)
        assertEquals(LegacyProfileLockHolder.LOCKED, line)

        // What the older release does at start: lock its own name.
        assertTrue(!canLockRaw(appDir.resolve(LEGACY_NAME)), "the older release must not get its lock")
        // And a second upgraded app is refused too.
        assertFailsWith<IllegalStateException> { DesktopProfileLock.acquire(appDir.toFile(), legacy) }
    }

    @Test
    fun `without the host's legacy name the two would both run, which is the bug`() {
        val (_, line) = startHolder("raw", appDir.resolve(LEGACY_NAME).toString())
        assertEquals(LegacyProfileLockHolder.LOCKED, line)

        DesktopProfileLock.acquire(appDir.toFile()).close()
    }

    @Test
    fun `the upgraded app holds every name until it closes, then gives them all back`() {
        val lock = DesktopProfileLock.acquire(appDir.toFile(), legacy)
        assertEquals(appDir.toRealPath().resolve(DesktopProfileLock.LOCK_FILE_NAME), lock.lockPath)
        assertFailsWith<IllegalStateException> { DesktopProfileLock.acquire(appDir.toFile(), legacy) }

        lock.close()
        assertTrue(canLockRaw(appDir.resolve(DesktopProfileLock.LOCK_FILE_NAME)))
        assertTrue(canLockRaw(appDir.resolve(LEGACY_NAME)))
        DesktopProfileLock.acquire(appDir.toFile(), legacy).close()
    }

    @Test
    fun `a legacy lock name must be a plain file name`() {
        listOf("", "..", "../elsewhere.lock", "sub/x.lock").forEach { bad ->
            assertFailsWith<IllegalArgumentException>(bad) { HostLegacyNames(desktopProfileLockFileNames = listOf(bad)) }
        }
    }

    /** Whether another process could lock [file] now: asked of a child, since this JVM's own locks overlap. */
    private fun canLockRaw(file: Path): Boolean {
        val (process, line) = startHolder("raw", file.toString())
        process.outputStream.close()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        return line == LegacyProfileLockHolder.LOCKED
    }

    private fun startHolder(vararg args: String): Pair<Process, String> {
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            listOf(javaBin, "-cp", System.getProperty("java.class.path"), LegacyProfileLockHolder::class.java.name) + args,
        ).redirectErrorStream(true).start()
        processes += process
        val firstLine = CompletableFuture<String>()
        Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    val output = StringBuilder()
                    while (true) {
                        val line = reader.readLine() ?: break
                        output.appendLine(line)
                        if (line == LegacyProfileLockHolder.LOCKED || line == LegacyProfileLockHolder.BUSY) {
                            firstLine.complete(line)
                        }
                    }
                    firstLine.completeExceptionally(IllegalStateException("holder exited without an answer:\n$output"))
                }
            }.onFailure { firstLine.completeExceptionally(it) }
        }.apply { isDaemon = true }.start()
        return process to assertNotNull(firstLine.get(60, TimeUnit.SECONDS))
    }

    private companion object {
        /** An older release's spelling; the library never spells a host's name, so the test makes one up. */
        const val LEGACY_NAME = ".oldapp-profile.lock"
    }
}
