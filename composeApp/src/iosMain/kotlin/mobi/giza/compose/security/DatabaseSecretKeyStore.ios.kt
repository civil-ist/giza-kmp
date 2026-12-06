package mobi.giza.compose.security

import okio.Path

internal actual fun hardenDatabaseKeyDirectory(dir: Path) {
    IosStorageHardening.excludeFromBackupAndProtect(dir.toString())
}

internal actual fun verifyDatabaseKeyFileBeforeRead(file: Path) = Unit

internal actual fun hardenDatabaseKeyFile(file: Path) {
    IosStorageHardening.excludeFromBackupAndProtect(file.toString())
}
