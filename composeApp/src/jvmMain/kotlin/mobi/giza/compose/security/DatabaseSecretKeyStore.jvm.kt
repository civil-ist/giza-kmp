package mobi.giza.compose.security

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import okio.Path

internal actual fun hardenDatabaseKeyDirectory(dir: Path) {
    DesktopStoragePermissions.createPrivateDirectory(File(dir.toString()).toPath())
}

internal actual fun verifyDatabaseKeyFileBeforeRead(file: Path) {
    val nioPath = File(file.toString()).toPath()
    if (Files.isSymbolicLink(nioPath)) {
        throw SecurityException("Refusing to use symlinked database key file: $nioPath")
    }
    val parent = nioPath.parent
    if (parent != null && Files.isSymbolicLink(parent)) {
        throw SecurityException("Refusing to use symlinked database key directory: $parent")
    }
    if (Files.exists(nioPath, LinkOption.NOFOLLOW_LINKS)) {
        DesktopStoragePermissions.ensurePrivateFile(nioPath, createIfMissing = false)
    }
}

internal actual fun hardenDatabaseKeyFile(file: Path) {
    val nioPath = File(file.toString()).toPath()
    val parent = nioPath.parent
    if (parent != null) {
        DesktopStoragePermissions.createPrivateDirectory(parent)
    }
    DesktopStoragePermissions.ensurePrivateFile(nioPath, createIfMissing = false)
}
