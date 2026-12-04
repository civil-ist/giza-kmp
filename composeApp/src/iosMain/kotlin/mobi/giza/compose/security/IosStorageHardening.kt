package mobi.giza.compose.security

import co.touchlab.kermit.Logger
import fr.acinq.lightning.Lightning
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
 * 1. Marks `aux.db`, its SQLite sidecars (`-wal`, `-shm`, `-journal`), and the `node-data`
 *    directory (and existing files inside it) with `NSURLIsExcludedFromBackupKey = true` and
 *    `NSFileProtectionCompleteUntilFirstUserAuthentication`.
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

    private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")
    private val KEYCHAIN_ACCOUNTS = listOf(
        KeyStoreNames.KEY_NO_AUTH,
        KeyStoreNames.KEY_FOR_PINCODE_V1,
    )

    /**
     * Runs once at iOS startup (before database or seed access) to exclude sensitive files from
     * backups and ensure Keychain protection keys are device-bound (`ThisDeviceOnly`).
     */
    fun hardenLocalStorage() {
        val docsPath = documentsDirectoryPath()
        if (docsPath != null) {
            hardenDatabaseFiles("$docsPath/aux.db")
            hardenNodeDataDirectory("$docsPath/node-data")
        }
        hardenKeychainItems()
    }

    /**
     * Marks [dbFilePath] and any existing SQLite sidecars (`-wal`, `-shm`, `-journal`) as
     * excluded from backups and protected until first unlock.
     */
    fun hardenDatabaseFiles(dbFilePath: String) {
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
            val freshKey = Lightning.randomKey().value.toByteArray()
            val added = addKeychainItemDeviceOnly(KeyStoreNames.KEY_NO_AUTH, freshKey)
            if (!added) {
                logger.w("Failed to pre-create device-only Keychain key")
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
