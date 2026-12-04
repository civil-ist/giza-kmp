package mobi.giza.compose.security

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.phoenix.compose.AppVersion
import fr.acinq.phoenix.security.KeyStoreNames
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import platform.CoreFoundation.CFAutorelease
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.kCFBooleanFalse
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemUpdate
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.darwin.noErr

/**
 * Hardens local iOS storage against backup disclosure and cross-device keychain migration:
 *
 * 1. Places `aux.db` inside a dedicated `Documents/database/` subdirectory (migrating legacy
 *    `Documents/aux.db*` installations atomically before SQLite opens) marked with
 *    `NSURLIsExcludedFromBackupKey = true` and `NSFileProtectionCompleteUntilFirstUserAuthentication`
 *    so `aux.db` and any SQLite sidecars (`-wal`, `-shm`, `-journal`) created or recreated after
 *    open automatically inherit backup exclusion and file protection. Also marks `node-data`
 *    and its contents the same way.
 * 2. Migrates existing Phoenix identity-protection Keychain items (`PHOENIX_KEY_NO_AUTH`,
 *    `PHOENIX_KEY_FOR_PINCODE_V1`) to `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, and
 *    pre-creates `PHOENIX_KEY_NO_AUTH` with `ThisDeviceOnly` on fresh installs so downstream
 *    `KeyChainHelper` reuses the non-migratable item.
 *
 * Note: Real-device iCloud/iTunes backup and restore verification is still required on iOS.
 */
@OptIn(ExperimentalForeignApi::class)
object IosStorageHardening {
    private val logger = Logger.withTag("IosStorageHardening")

    private const val DATABASE_DIR_NAME = "database"
    private const val DATABASE_FILE_NAME = "aux.db"
    private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")
    private val KEYCHAIN_ACCOUNTS = listOf(
        KeyStoreNames.KEY_NO_AUTH,
        KeyStoreNames.KEY_FOR_PINCODE_V1,
    )

    /**
     * Runs once at iOS startup (before database or seed access) to prepare the backup-excluded
     * database directory, exclude sensitive files from backups, and ensure Keychain protection keys
     * are device-bound (`ThisDeviceOnly`).
     */
    fun hardenLocalStorage() {
        val docsPath = documentsDirectoryPath()
        if (docsPath != null) {
            prepareDatabaseFilePath(docsPath)
            hardenNodeDataDirectory("$docsPath/node-data")
        }
        hardenKeychainItems()
    }

    /**
     * Ensures `Documents/database/` exists with backup exclusion and file protection so SQLite
     * sidecars (`-wal`, `-shm`, `-journal`) created or recreated after open inherit protection
     * automatically. Migrates legacy `Documents/aux.db*` files into `Documents/database/` before
     * SQLite opens them, rolling back to the legacy path if any move fails.
     */
    fun prepareDatabaseFilePath(docsPath: String): String {
        val fm = NSFileManager.defaultManager
        val dbDir = "$docsPath/$DATABASE_DIR_NAME"
        val newDbPath = "$dbDir/$DATABASE_FILE_NAME"
        val legacyDbPath = "$docsPath/$DATABASE_FILE_NAME"

        if (!fm.fileExistsAtPath(dbDir)) {
            fm.createDirectoryAtPath(
                path = dbDir,
                withIntermediateDirectories = true,
                attributes = mapOf<Any?, Any?>(
                    NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication,
                ),
                error = null,
            )
        }
        if (!fm.fileExistsAtPath(dbDir)) {
            logger.w("Failed to create dedicated iOS database directory; falling back to legacy path")
            hardenDatabaseFiles(legacyDbPath)
            return legacyDbPath
        }
        excludeFromBackupAndProtect(dbDir)

        if (!fm.fileExistsAtPath(newDbPath) && fm.fileExistsAtPath(legacyDbPath)) {
            val suffixes = listOf("") + SQLITE_SIDECAR_SUFFIXES
            val moved = mutableListOf<Pair<String, String>>()
            var allMoved = true
            for (suffix in suffixes) {
                val src = legacyDbPath + suffix
                val dst = newDbPath + suffix
                if (!fm.fileExistsAtPath(src)) continue
                val ok = fm.moveItemAtPath(src, toPath = dst, error = null)
                if (ok) {
                    moved += src to dst
                } else {
                    allMoved = false
                    break
                }
            }
            if (!allMoved) {
                logger.w("Failed to migrate legacy iOS database files; rolling back to legacy path")
                for ((src, dst) in moved.asReversed()) {
                    fm.moveItemAtPath(dst, toPath = src, error = null)
                }
                hardenDatabaseFiles(legacyDbPath)
                return legacyDbPath
            }
        }

        hardenDatabaseFiles(newDbPath)
        if (fm.fileExistsAtPath(legacyDbPath)) {
            hardenDatabaseFiles(legacyDbPath)
        }
        return newDbPath
    }

    /**
     * Marks [dbFilePath]'s dedicated database directory (when present) and [dbFilePath] plus any
     * existing SQLite sidecars (`-wal`, `-shm`, `-journal`) as excluded from backups and protected
     * until first unlock.
     */
    fun hardenDatabaseFiles(dbFilePath: String) {
        val parentDir = dbFilePath.substringBeforeLast('/', missingDelimiterValue = "")
        if (parentDir.endsWith("/$DATABASE_DIR_NAME") && NSFileManager.defaultManager.fileExistsAtPath(parentDir)) {
            excludeFromBackupAndProtect(parentDir)
        }
        val paths = listOf(dbFilePath) + SQLITE_SIDECAR_SUFFIXES.map { dbFilePath + it }
        paths.forEach { path ->
            if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
                excludeFromBackupAndProtect(path)
            }
        }
    }

    private fun hardenNodeDataDirectory(nodeDataPath: String) {
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(nodeDataPath)) {
            fm.createDirectoryAtPath(
                path = nodeDataPath,
                withIntermediateDirectories = true,
                attributes = mapOf<Any?, Any?>(
                    NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication,
                ),
                error = null,
            )
        }
        excludeFromBackupAndProtect(nodeDataPath)
        val entries = fm.contentsOfDirectoryAtPath(nodeDataPath, error = null) as? List<*> ?: return
        for (entry in entries) {
            val name = entry as? String ?: continue
            excludeFromBackupAndProtect("$nodeDataPath/$name")
        }
    }

    private fun excludeFromBackupAndProtect(path: String) {
        val url = NSURL.fileURLWithPath(path)
        val backupKey = NSURLIsExcludedFromBackupKey
        if (backupKey != null) {
            val excluded = url.setResourceValue(
                value = NSNumber(bool = true),
                forKey = backupKey,
                error = null,
            )
            if (!excluded) {
                logger.w("Failed to exclude iOS storage path from backup: ${url.lastPathComponent}")
            }
        }
        val protectionKey = NSFileProtectionKey
        val protectionValue = NSFileProtectionCompleteUntilFirstUserAuthentication
        if (protectionKey != null && protectionValue != null) {
            NSFileManager.defaultManager.setAttributes(
                attributes = mapOf<Any?, Any?>(
                    protectionKey to protectionValue,
                ),
                ofItemAtPath = path,
                error = null,
            )
        }
    }

    private fun documentsDirectoryPath(): String? =
        NSFileManager.defaultManager.URLForDirectory(
            directory = NSDocumentDirectory,
            inDomain = NSUserDomainMask,
            appropriateForURL = null,
            create = false,
            error = null,
        )?.path

    private fun hardenKeychainItems() {
        var primaryExists = false
        for (account in KEYCHAIN_ACCOUNTS) {
            val exists = keychainItemExists(account)
            if (account == KeyStoreNames.KEY_NO_AUTH) {
                primaryExists = exists
            }
            if (exists) {
                val updated = migrateKeychainAccessibility(account)
                if (!updated) {
                    logger.w("Failed to migrate Keychain item accessibility to ThisDeviceOnly")
                }
            }
        }
        // On a fresh install, pre-create KEY_NO_AUTH with AfterFirstUnlockThisDeviceOnly before
        // Phoenix's KeyChainHelper creates it under migratable AfterFirstUnlock.
        if (!primaryExists) {
            val freshKey = RandomInstance.bytes(32)
            try {
                val added = addKeychainItemDeviceOnly(KeyStoreNames.KEY_NO_AUTH, freshKey)
                if (!added) {
                    logger.w("Failed to pre-create device-only Keychain key")
                }
            } finally {
                freshKey.fill(0)
            }
        }
    }

    private fun keychainItemExists(account: String): Boolean = withKeychainContext(account) { accountRef ->
        val query = buildDictionary(
            kSecClass to kSecClassGenericPassword,
            kSecAttrService to serviceRef,
            kSecAttrAccount to accountRef,
            kSecReturnData to kCFBooleanFalse,
        )
        SecItemCopyMatching(query, null).toUInt() == noErr
    }

    private fun migrateKeychainAccessibility(account: String): Boolean = withKeychainContext(account) { accountRef ->
        val query = buildDictionary(
            kSecClass to kSecClassGenericPassword,
            kSecAttrService to serviceRef,
            kSecAttrAccount to accountRef,
        )
        val attrsToUpdate = buildDictionary(
            kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        )
        SecItemUpdate(query, attrsToUpdate).toUInt() == noErr
    }

    private fun addKeychainItemDeviceOnly(account: String, value: ByteArray): Boolean =
        withKeychainContext(account) { accountRef ->
            val nsData = memScoped {
                NSData.create(bytes = allocArrayOf(value), length = value.size.convert())
            }
            val dataRef = CFBridgingRetain(nsData)
            try {
                val query = buildDictionary(
                    kSecClass to kSecClassGenericPassword,
                    kSecAttrService to serviceRef,
                    kSecAttrAccount to accountRef,
                    kSecValueData to dataRef,
                    kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                )
                SecItemAdd(query, null).toUInt() == noErr
            } finally {
                CFBridgingRelease(dataRef)
            }
        }

    private class KeychainContext(val serviceRef: CFTypeRef?) {
        fun buildDictionary(vararg pairs: Pair<CFStringRef?, CFTypeRef?>): CFDictionaryRef? {
            val nonNull = pairs.filter { it.first != null && it.second != null }
            return CFDictionaryCreateMutable(null, nonNull.size.convert(), null, null).apply {
                nonNull.forEach { (k, v) -> CFDictionaryAddValue(this, k, v) }
                CFAutorelease(this)
            }
        }
    }

    private fun <T> withKeychainContext(account: String, block: KeychainContext.(CFTypeRef?) -> T): T {
        val serviceRef = CFBridgingRetain(AppVersion.serviceName)
        val accountRef = CFBridgingRetain(account)
        return try {
            KeychainContext(serviceRef).block(accountRef)
        } finally {
            CFBridgingRelease(accountRef)
            CFBridgingRelease(serviceRef)
        }
    }
}
