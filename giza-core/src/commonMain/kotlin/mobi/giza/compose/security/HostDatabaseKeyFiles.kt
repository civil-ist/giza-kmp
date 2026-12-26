package mobi.giza.compose.security

import okio.Path

/**
 * The at-rest primitives `aux.db`'s key is kept with, for a host's own database (docs/giza-library.md,
 * D4). A host that keeps data of its own -- civil.ist's register of assets -- encrypts it under a DEK
 * of its own, and that DEK deserves exactly the protection the library's has: sealed by the platform
 * key store, written durably, read without following links, and only under the key directory's lock.
 * Copying these into a host would fork the part of the code that most needs one reviewed copy.
 *
 * Each function is the library's own, unchanged; this object only makes them reachable. The names
 * match the library's so a host's code reads the same as the engine's. Use a key file name and a key
 * name of the host's own, never one the library uses.
 */
object HostDatabaseKeyFiles {
    /** Runs [block] holding [dir]'s key-directory lock, the one the library's key store takes. */
    fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T =
        mobi.giza.compose.security.withDatabaseKeyDirectoryLock(dir, block)

    /** Seals [plaintext] under the platform key store's key [keyName], bound to [aad]. */
    fun sealDatabaseDekAead(keyName: String, dir: Path, aad: ByteArray, plaintext: ByteArray): ByteArray =
        mobi.giza.compose.security.sealDatabaseDekAead(keyName, dir, aad, plaintext)

    /** Opens what [sealDatabaseDekAead] sealed; throws if it was tampered with or [aad] differs. */
    fun openDatabaseDekAead(keyName: String, dir: Path, aad: ByteArray, sealed: ByteArray): ByteArray =
        mobi.giza.compose.security.openDatabaseDekAead(keyName, dir, aad, sealed)

    fun ensurePlatformKeyStorePersisted(keyName: String, dir: Path) =
        mobi.giza.compose.security.ensurePlatformKeyStorePersisted(keyName, dir)

    fun verifyPlatformKeyStoreBeforeRead(dir: Path) =
        mobi.giza.compose.security.verifyPlatformKeyStoreBeforeRead(dir)

    fun hardenDatabaseKeyDirectory(dir: Path) =
        mobi.giza.compose.security.hardenDatabaseKeyDirectory(dir)

    fun verifyDatabaseKeyFileBeforeRead(file: Path) =
        mobi.giza.compose.security.verifyDatabaseKeyFileBeforeRead(file)

    /** The file's bytes, or null if it does not exist; never follows a link. */
    fun readDatabaseKeyFileNoFollow(file: Path): ByteArray? =
        mobi.giza.compose.security.readDatabaseKeyFileNoFollow(file)

    /** Writes through [temporaryFileName] and renames, fsyncing both, so a crash leaves old or new. */
    fun writeDatabaseKeyFileDurably(dir: Path, fileName: String, temporaryFileName: String, bytes: ByteArray) =
        mobi.giza.compose.security.writeDatabaseKeyFileDurably(dir, fileName, temporaryFileName, bytes)

    fun hardenDatabaseKeyFile(file: Path) =
        mobi.giza.compose.security.hardenDatabaseKeyFile(file)
}
