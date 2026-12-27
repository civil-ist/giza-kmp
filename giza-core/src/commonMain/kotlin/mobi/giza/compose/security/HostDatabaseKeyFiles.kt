package mobi.giza.compose.security

import fr.acinq.phoenix.security.KeyStoreNames
import okio.Path

/**
 * The at-rest primitives `aux.db`'s key is kept with, for a host's own database (docs/giza-library.md,
 * D4). A host that keeps data of its own -- civil.ist's register of assets -- encrypts it under a DEK
 * of its own, and that DEK deserves exactly the protection the library's has: sealed by the platform
 * key store, written durably, read without following links, and only under the key directory's lock.
 * Copying these into a host would fork the part of the code that most needs one reviewed copy.
 *
 * Each function is the library's own, unchanged; this object only makes them reachable, and refuses
 * the two things that would let a host collide with the library:
 *
 * - **The wrapping key is the library's.** A host seals under [HOST_WRAPPING_KEY], the platform key
 *   store's no-auth key `aux.db`'s DEK is sealed under. Desktop's key store holds only the library's
 *   keys, and Android's and iOS's would make a second one for each new name, so a key name of the
 *   host's own is refused on every platform alike. What keeps the host's secret apart from the
 *   library's is its own file name and its own AAD: begin the AAD with a domain of the host's
 *   (civil.ist's is `civilist-product-db-dek-v1`), never the library's `giza-db-*`.
 * - **The file names are the host's.** A key file or temporary file named like the library's -- a
 *   name beginning with one of [RESERVED_FILE_NAME_PREFIXES] -- is refused before anything is written.
 */
object HostDatabaseKeyFiles {
    /** The only key name a host seals under: the library's no-auth wrapping key. */
    const val HOST_WRAPPING_KEY: String = KeyStoreNames.KEY_NO_AUTH

    /** The library's own files in the key directory begin with one of these. */
    val RESERVED_FILE_NAME_PREFIXES: List<String> = listOf("aux-db", "aux.db", "keystore.properties")

    /** Runs [block] holding [dir]'s key-directory lock, the one the library's key store takes. */
    fun <T> withDatabaseKeyDirectoryLock(dir: Path, block: () -> T): T =
        mobi.giza.compose.security.withDatabaseKeyDirectoryLock(dir, block)

    /**
     * Seals [plaintext] under the platform key store's [keyName], bound to [aad]. [keyName] must be
     * [HOST_WRAPPING_KEY]; [aad] must begin with a domain of the host's own.
     */
    fun sealDatabaseDekAead(keyName: String, dir: Path, aad: ByteArray, plaintext: ByteArray): ByteArray {
        requireHostWrappingKey(keyName)
        return mobi.giza.compose.security.sealDatabaseDekAead(keyName, dir, aad, plaintext)
    }

    /** Opens what [sealDatabaseDekAead] sealed; throws if it was tampered with or [aad] differs. */
    fun openDatabaseDekAead(keyName: String, dir: Path, aad: ByteArray, sealed: ByteArray): ByteArray {
        requireHostWrappingKey(keyName)
        return mobi.giza.compose.security.openDatabaseDekAead(keyName, dir, aad, sealed)
    }

    /**
     * Makes sure the platform key store's [keyName] exists and, on desktop, that `keystore.properties`
     * in [dir] is hardened and written durably, so a key sealed next survives a crash. Call it before
     * the first [sealDatabaseDekAead] in [dir]. [keyName] must be [HOST_WRAPPING_KEY].
     */
    fun ensurePlatformKeyStorePersisted(keyName: String, dir: Path) {
        requireHostWrappingKey(keyName)
        mobi.giza.compose.security.ensurePlatformKeyStorePersisted(keyName, dir)
    }

    /**
     * Refuses a platform key store in [dir] that is a link or has loose permissions (desktop's
     * `keystore.properties` and its siblings) before anything is decrypted with it.
     */
    fun verifyPlatformKeyStoreBeforeRead(dir: Path) =
        mobi.giza.compose.security.verifyPlatformKeyStoreBeforeRead(dir)

    /** Makes [dir] owner-only (0700 where the platform has modes); refuses it if it is a link. */
    fun hardenDatabaseKeyDirectory(dir: Path) =
        mobi.giza.compose.security.hardenDatabaseKeyDirectory(dir)

    /** Refuses [file] if it or its directory is a link, or it is not a regular file; a missing file passes. */
    fun verifyDatabaseKeyFileBeforeRead(file: Path) =
        mobi.giza.compose.security.verifyDatabaseKeyFileBeforeRead(file)

    /** The file's bytes, or null if it does not exist; never follows a link. */
    fun readDatabaseKeyFileNoFollow(file: Path): ByteArray? =
        mobi.giza.compose.security.readDatabaseKeyFileNoFollow(file)

    /**
     * Writes through [temporaryFileName] and renames, fsyncing both, so a crash leaves old or new.
     * Neither name may begin with one of [RESERVED_FILE_NAME_PREFIXES].
     */
    fun writeDatabaseKeyFileDurably(dir: Path, fileName: String, temporaryFileName: String, bytes: ByteArray) {
        requireHostFileName(fileName)
        requireHostFileName(temporaryFileName)
        mobi.giza.compose.security.writeDatabaseKeyFileDurably(dir, fileName, temporaryFileName, bytes)
    }

    /** Makes [file] owner-only (0600 where the platform has modes); refuses it if it is a link. */
    fun hardenDatabaseKeyFile(file: Path) =
        mobi.giza.compose.security.hardenDatabaseKeyFile(file)

    private fun requireHostWrappingKey(keyName: String) {
        require(keyName == HOST_WRAPPING_KEY) {
            "A host seals under the library's wrapping key, not \"$keyName\"; keep it apart by file name and AAD"
        }
    }

    private fun requireHostFileName(name: String) {
        require(RESERVED_FILE_NAME_PREFIXES.none { name.startsWith(it) }) {
            "\"$name\" is named like one of the library's key files; give the host's file a name of its own"
        }
    }
}
