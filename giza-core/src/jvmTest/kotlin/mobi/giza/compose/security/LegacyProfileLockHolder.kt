package mobi.giza.compose.security

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import mobi.giza.compose.HostLegacyNames

/**
 * A second process for [DesktopProfileLockLegacyJvmTest]: takes a lock, says whether it got it,
 * and holds it until its standard input closes.
 *
 *  - `raw <file>` locks one file the way an older release of a host did, under its old name;
 *  - `library <dir> <legacy name>` takes the library's lock with the host's legacy name, as the
 *    upgraded app does.
 *
 * Prints `LOCKED` or `BUSY`.
 */
object LegacyProfileLockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val release: () -> Unit = when (args[0]) {
            "raw" -> {
                val channel = FileChannel.open(
                    Path.of(args[1]),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                )
                val lock = channel.tryLock()
                if (lock == null) {
                    println(BUSY)
                    return
                }
                ({ lock.release(); channel.close() })
            }
            "library" -> {
                val lock = try {
                    DesktopProfileLock.acquire(File(args[1]), HostLegacyNames(desktopProfileLockFileNames = listOf(args[2])))
                } catch (e: IllegalStateException) {
                    println(BUSY)
                    return
                }
                ({ lock.close() })
            }
            else -> error("unknown mode ${args[0]}")
        }
        println(LOCKED)
        System.out.flush()
        // Held until the parent closes our input.
        while (System.`in`.read() != -1) Unit
        release()
    }

    const val LOCKED = "LOCKED"
    const val BUSY = "BUSY"
}
