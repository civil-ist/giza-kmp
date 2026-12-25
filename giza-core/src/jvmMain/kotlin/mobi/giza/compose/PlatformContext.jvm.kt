package mobi.giza.compose

import java.io.File
import java.util.Locale

/**
 * Android wraps a `Context`, which is where the database and files directories come from.
 * The jvm has no such object, so the location is carried explicitly.
 *
 * This is deliberately *not* the same class as `fr.acinq.phoenix.utils.PlatformContext`,
 * matching how android and ios keep the two apart -- `MainActivity` and
 * `MainViewController` each construct both. A desktop entry point should hand the same
 * directory to both so one install keeps one place on disk.
 */
actual class PlatformContext(
    val applicationDir: File,
)

/**
 * The conventional per-user application data directory for the host os, named [dirName]: the host's
 * `GizaHost.desktopDataDirName` (docs/giza-library.md, Phase 3).
 *
 * Pointedly not `java.io.tmpdir`, which is what the abandoned Aux implementation used
 * behind a TODO: most systems clear it on reboot, and the chat history and marmot group
 * state live here.
 */
fun defaultAppDataDir(dirName: String): File {
    val home = File(System.getProperty("user.home"))
    val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
    return when {
        os.contains("win") ->
            (System.getenv("LOCALAPPDATA") ?: System.getenv("APPDATA"))
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it, dirName) }
                ?: File(home, "AppData/Local/$dirName")

        os.contains("mac") || os.contains("darwin") ->
            File(home, "Library/Application Support/$dirName")

        else ->
            System.getenv("XDG_DATA_HOME")
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it, dirName) }
                ?: File(home, ".local/share/$dirName")
    }
}

// The name of that directory used to be a constant here, `giza`, with the warning that renaming it
// strands every install. It is the host's now -- `GizaHost.desktopDataDirName` -- and the warning
// moved with it: Giza's stays `giza` (mobi.giza.app.GizaAppHost), and a host adopting the library
// keeps the name its own standalone app used.
