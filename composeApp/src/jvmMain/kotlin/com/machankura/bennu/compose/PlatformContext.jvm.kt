package com.machankura.bennu.compose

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
    val applicationDir: File = defaultBennuDir(),
)

/**
 * The conventional per-user application data directory for the host os.
 *
 * Pointedly not `java.io.tmpdir`, which is what the abandoned Aux implementation used
 * behind a TODO: most systems clear it on reboot, and the chat history and marmot group
 * state live here.
 */
internal fun defaultBennuDir(): File {
    val home = File(System.getProperty("user.home"))
    val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
    return when {
        os.contains("win") ->
            (System.getenv("LOCALAPPDATA") ?: System.getenv("APPDATA"))
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it, APP_DIR_NAME) }
                ?: File(home, "AppData/Local/$APP_DIR_NAME")

        os.contains("mac") || os.contains("darwin") ->
            File(home, "Library/Application Support/$APP_DIR_NAME")

        else ->
            System.getenv("XDG_DATA_HOME")
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it, APP_DIR_NAME) }
                ?: File(home, ".local/share/$APP_DIR_NAME")
    }
}

/**
 * The one directory holding the Room database, the marmot group state, the phoenix wallet
 * and the [fr.acinq.phoenix.security.JvmKeyStore]. Its name is load-bearing twice over.
 *
 * It has to differ from Bennu's. Giza is a fork, and the two are installed side by side:
 * Bennu's desktop app lives in `curated`, a name it kept through the rebrands to Curare and
 * Bennu because renaming it would have stranded every existing install. A Giza build that
 * kept that name would open Bennu's install -- two schemas writing one database, and two
 * Lightning nodes with one node id on one set of channels. So the fork, which has no
 * install of its own yet, is where the name changes (docs/giza-rebrand.md, Phase 2).
 *
 * And from here on it has to stay. Renaming it again strands Giza's installs the way
 * renaming `curated` would have stranded Bennu's: it silently starts a new install beside
 * the old one, and the old chat history and seed sit in a directory nothing reads. Doing
 * it is a migration -- copy or move on first run, then flip this -- not part of a rebrand.
 */
private const val APP_DIR_NAME = "giza"
