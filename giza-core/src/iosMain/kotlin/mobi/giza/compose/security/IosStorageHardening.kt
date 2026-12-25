package mobi.giza.compose.security

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.phoenix.compose.AppVersion
import fr.acinq.phoenix.security.KeyStoreNames
import mobi.giza.compose.database.builder.DatabaseDirectoryMigration
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFAutorelease
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataGetTypeID
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionaryGetTypeID
import platform.CoreFoundation.CFDictionaryGetValue
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFGetTypeID
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCompare
import platform.CoreFoundation.CFStringGetTypeID
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFCompareEqualTo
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
import platform.Security.errSecDuplicateItem
import platform.Security.errSecItemNotFound
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnAttributes
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.darwin.noErr
import platform.posix.memcpy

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
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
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
            ?: throw DatabaseSecretKeyException("Unable to resolve iOS Documents directory for storage hardening")
        prepareDatabaseFilePath(docsPath)
        hardenNodeDataDirectory("$docsPath/node-data")
        hardenKeychainItems()
    }

    /**
     * Ensures `Documents/database/` exists with backup exclusion and file protection so SQLite
     * sidecars (`-wal`, `-shm`, `-journal`) created or recreated after open inherit protection
     * automatically. Migrates legacy `Documents/aux.db*` files into `Documents/database/` before
     * SQLite opens them. Fails closed if the dedicated backup-excluded directory cannot be
     * created, protected, or migrated into (never falls back to unhardened `Documents/aux.db`).
     */
    fun prepareDatabaseFilePath(docsPath: String): String {
        val fm = NSFileManager.defaultManager
        val dbDir = "$docsPath/$DATABASE_DIR_NAME"
        val newDbPath = "$dbDir/$DATABASE_FILE_NAME"
        val legacyDbPath = "$docsPath/$DATABASE_FILE_NAME"

        if (!fm.fileExistsAtPath(dbDir)) {
            val created = fm.createDirectoryAtPath(
                path = dbDir,
                withIntermediateDirectories = true,
                attributes = mapOf<Any?, Any?>(
                    NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication,
                ),
                error = null,
            )
            if (!created || !fm.fileExistsAtPath(dbDir)) {
                throw DatabaseSecretKeyException(
                    "Failed to create dedicated backup-excluded iOS database directory",
                )
            }
        }
        excludeFromBackupAndProtect(dbDir)

        val resolvedPath = DatabaseDirectoryMigration.migrateLegacyDatabaseIfNeeded(
            legacyDbPath = legacyDbPath,
            newDbPath = newDbPath,
            ops = object : DatabaseDirectoryMigration.FileOps {
                override fun exists(path: String): Boolean = fm.fileExistsAtPath(path)
                override fun move(srcPath: String, dstPath: String): Boolean =
                    fm.moveItemAtPath(srcPath, toPath = dstPath, error = null)
            },
            onWarning = { msg -> logger.w(msg) },
        )
        if (resolvedPath != newDbPath) {
            throw DatabaseSecretKeyException(
                "Refusing to fall back to unhardened legacy iOS database path after migration failure",
            )
        }

        hardenDatabaseFiles(resolvedPath)
        if (fm.fileExistsAtPath(legacyDbPath)) {
            hardenDatabaseFiles(legacyDbPath)
        }
        return resolvedPath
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
        val dekPath = if (parentDir.isNotEmpty()) "$parentDir/${DatabaseSecretKeyStore.FILE_NAME}" else DatabaseSecretKeyStore.FILE_NAME
        val paths = listOf(dbFilePath, dekPath) + SQLITE_SIDECAR_SUFFIXES.map { dbFilePath + it }
        paths.forEach { path ->
            if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
                excludeFromBackupAndProtect(path)
            }
        }
    }

    private fun hardenNodeDataDirectory(nodeDataPath: String) {
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(nodeDataPath)) {
            val created = fm.createDirectoryAtPath(
                path = nodeDataPath,
                withIntermediateDirectories = true,
                attributes = mapOf<Any?, Any?>(
                    NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication,
                ),
                error = null,
            )
            if (!created || !fm.fileExistsAtPath(nodeDataPath)) {
                throw DatabaseSecretKeyException("Failed to create backup-excluded iOS node-data directory")
            }
        }
        excludeFromBackupAndProtect(nodeDataPath)
        val entries = fm.contentsOfDirectoryAtPath(nodeDataPath, error = null) ?: return
        for (entry in entries) {
            val name = entry as? String ?: continue
            excludeFromBackupAndProtect("$nodeDataPath/$name")
        }
    }

    internal fun excludeFromBackupAndProtect(path: String) {
        val url = NSURL.fileURLWithPath(path)
        val backupKey = NSURLIsExcludedFromBackupKey
            ?: throw DatabaseSecretKeyException("NSURLIsExcludedFromBackupKey is unavailable")
        val excluded = url.setResourceValue(
            value = NSNumber(bool = true),
            forKey = backupKey,
            error = null,
        )
        if (!excluded) {
            throw DatabaseSecretKeyException(
                "Failed to exclude iOS storage path from backup: ${url.lastPathComponent}",
            )
        }
        val protectionKey = NSFileProtectionKey
            ?: throw DatabaseSecretKeyException("NSFileProtectionKey is unavailable")
        val protectionValue = NSFileProtectionCompleteUntilFirstUserAuthentication
            ?: throw DatabaseSecretKeyException("NSFileProtectionCompleteUntilFirstUserAuthentication is unavailable")
        val protected = NSFileManager.defaultManager.setAttributes(
            attributes = mapOf<Any?, Any?>(
                protectionKey to protectionValue,
            ),
            ofItemAtPath = path,
            error = null,
        )
        if (!protected) {
            throw DatabaseSecretKeyException(
                "Failed to apply iOS file protection to storage path: ${url.lastPathComponent}",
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
        for (account in KEYCHAIN_ACCOUNTS) {
            if (account == KeyStoreNames.KEY_NO_AUTH) {
                ensureDeviceOnlyKeychainAccount(account, expectedBytes = null)
            } else if (keychainItemExists(account)) {
                ensureDeviceOnlyKeychainAccount(account, expectedBytes = null)
            }
        }
    }

    /**
     * Ensures [keyName] is durably persisted in the iOS Keychain (with `ThisDeviceOnly`
     * accessibility) and readable back via `SecItemCopyMatching` before any database DEK is
     * wrapped under it. Fails closed with [DatabaseSecretKeyException] so Phoenix's
     * `KeyChainHelper.getOrCreateKeyNoAuthRequired()` can never silently wrap a DEK under an
     * unstored ephemeral random key.
     */
    internal fun ensureKeychainKeyPersisted(keyName: String) {
        val account = when (keyName) {
            KeyStoreNames.KEY_NO_AUTH,
            KeyStoreNames.KEY_FOR_PINCODE_V1,
            -> KeyStoreNames.KEY_NO_AUTH
            else -> keyName
        }
        ensureDeviceOnlyKeychainAccount(account, expectedBytes = null)
    }

    /**
     * Returns an existing 32-byte device-only Keychain KEK (verifying
     * `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` via `kSecReturnAttributes`), or creates
     * and verifies a fresh one. Fails closed if Keychain persistence or accessibility verification fails.
     */
    internal fun getOrCreateDeviceOnlyKek(account: String): ByteArray {
        ensureDeviceOnlyKeychainAccount(account, expectedBytes = DatabaseSecretCipher.KEY_BYTES)
        return loadDeviceOnlyKekOrNull(account)
            ?: throw DatabaseSecretKeyException("iOS Keychain AEAD KEK read-back verification failed")
    }

    /**
     * Loads an existing 32-byte device-only Keychain KEK without creating one if missing.
     * Verifies `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` via `kSecReturnAttributes` and
     * fails closed if accessibility is weaker or read fails.
     */
    internal fun loadDeviceOnlyKekOrNull(account: String): ByteArray? {
        val item = readKeychainItemWithAccessibility(account) ?: return null
        if (!item.isAfterFirstUnlockThisDeviceOnly) {
            if (!migrateKeychainAccessibility(account)) {
                item.data.fill(0)
                throw DatabaseSecretKeyException(
                    "iOS Keychain KEK is not AfterFirstUnlockThisDeviceOnly and migration failed",
                )
            }
            item.data.fill(0)
            val rechecked = readKeychainItemWithAccessibility(account)
                ?: throw DatabaseSecretKeyException("iOS Keychain KEK missing after accessibility migration")
            if (!rechecked.isAfterFirstUnlockThisDeviceOnly || rechecked.data.size != DatabaseSecretCipher.KEY_BYTES) {
                rechecked.data.fill(0)
                throw DatabaseSecretKeyException(
                    "iOS Keychain KEK failed AfterFirstUnlockThisDeviceOnly verification",
                )
            }
            return rechecked.data
        }
        if (item.data.size != DatabaseSecretCipher.KEY_BYTES) {
            item.data.fill(0)
            throw DatabaseSecretKeyException("iOS Keychain KEK has unexpected length")
        }
        return item.data
    }

    private fun ensureDeviceOnlyKeychainAccount(account: String, expectedBytes: Int?) {
        val existing = readKeychainItemWithAccessibility(account)
        if (existing != null) {
            try {
                if (expectedBytes != null && existing.data.size != expectedBytes) {
                    throw DatabaseSecretKeyException("iOS Keychain key has unexpected length")
                }
                if (existing.isAfterFirstUnlockThisDeviceOnly) return
            } finally {
                existing.data.fill(0)
            }
            if (!migrateKeychainAccessibility(account)) {
                throw DatabaseSecretKeyException(
                    "Failed to enforce AfterFirstUnlockThisDeviceOnly on existing iOS Keychain key",
                )
            }
            val verified = readKeychainItemWithAccessibility(account)
                ?: throw DatabaseSecretKeyException("iOS Keychain key read-back verification failed")
            try {
                if (!verified.isAfterFirstUnlockThisDeviceOnly ||
                    (expectedBytes != null && verified.data.size != expectedBytes)
                ) {
                    throw DatabaseSecretKeyException(
                        "iOS Keychain key failed AfterFirstUnlockThisDeviceOnly verification",
                    )
                }
                return
            } finally {
                verified.data.fill(0)
            }
        }

        val freshKey = RandomInstance.bytes(expectedBytes ?: DatabaseSecretCipher.KEY_BYTES)
        try {
            val status = addKeychainItemDeviceOnlyStatus(account, freshKey)
            if (status.toUInt() != noErr && status != errSecDuplicateItem) {
                throw DatabaseSecretKeyException(
                    "Failed to persist iOS Keychain key (OSStatus=$status)",
                )
            }
        } finally {
            freshKey.fill(0)
        }
        val created = readKeychainItemWithAccessibility(account)
            ?: throw DatabaseSecretKeyException("iOS Keychain key read-back verification failed")
        try {
            if (!created.isAfterFirstUnlockThisDeviceOnly ||
                (expectedBytes != null && created.data.size != expectedBytes)
            ) {
                throw DatabaseSecretKeyException(
                    "iOS Keychain key failed AfterFirstUnlockThisDeviceOnly verification",
                )
            }
        } finally {
            created.data.fill(0)
        }
    }

    internal data class KeychainItemWithAttr(
        val data: ByteArray,
        val isAfterFirstUnlockThisDeviceOnly: Boolean,
    )

    internal fun parseKeychainItemDictionary(dictRef: CFTypeRef): KeychainItemWithAttr {
        if (CFGetTypeID(dictRef) != CFDictionaryGetTypeID()) {
            throw DatabaseSecretKeyException("iOS Keychain returned unexpected result type")
        }
        val cfDict: CFDictionaryRef = dictRef.reinterpret()
        val dataPtr = kSecValueData?.let { CFDictionaryGetValue(cfDict, it) }
        if (dataPtr == null || CFGetTypeID(dataPtr) != CFDataGetTypeID()) {
            throw DatabaseSecretKeyException("iOS Keychain key data is empty")
        }
        val cfData: CFDataRef = dataPtr.reinterpret()
        val length = CFDataGetLength(cfData)
        if (length <= 0L || length > Int.MAX_VALUE.toLong()) {
            throw DatabaseSecretKeyException("iOS Keychain key data is empty")
        }
        val bytePtr = CFDataGetBytePtr(cfData)
            ?: throw DatabaseSecretKeyException("iOS Keychain key data is empty")
        val bytes = ByteArray(length.toInt())
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), bytePtr, length.convert())
        }
        val attrPtr = kSecAttrAccessible?.let { CFDictionaryGetValue(cfDict, it) }
        val expectedAttr = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        val isDeviceOnly = attrPtr != null &&
            expectedAttr != null &&
            CFGetTypeID(attrPtr) == CFStringGetTypeID() &&
            CFStringCompare(attrPtr.reinterpret(), expectedAttr, 0.convert()) == kCFCompareEqualTo
        return KeychainItemWithAttr(data = bytes, isAfterFirstUnlockThisDeviceOnly = isDeviceOnly)
    }

    internal fun readKeychainItemWithAccessibility(account: String): KeychainItemWithAttr? =
        withKeychainContext(account) { accountRef ->
            val query = buildDictionary(
                kSecClass to kSecClassGenericPassword,
                kSecAttrService to serviceRef,
                kSecAttrAccount to accountRef,
                kSecReturnAttributes to kCFBooleanTrue,
                kSecReturnData to kCFBooleanTrue,
                kSecMatchLimit to kSecMatchLimitOne,
            )
            memScoped {
                val result = alloc<CFTypeRefVar>()
                val status = SecItemCopyMatching(query, result.ptr)
                if (status == errSecItemNotFound) return@withKeychainContext null
                if (status.toUInt() != noErr) {
                    throw DatabaseSecretKeyException("Failed to read iOS Keychain key (OSStatus=$status)")
                }
                val dictRef = result.value
                    ?: throw DatabaseSecretKeyException("iOS Keychain returned empty result")
                try {
                    parseKeychainItemDictionary(dictRef)
                } finally {
                    CFRelease(dictRef)
                }
            }
        }

    /**
     * Persists a device-only Keychain anchor marking database at-rest migration as permanently
     * complete so replaying an older `PENDING` key file cannot re-enable plaintext migration.
     */
    internal fun recordDeviceOnlyAnchor(account: String) {
        val status = addKeychainItemDeviceOnlyStatus(account, byteArrayOf(1))
        if (status.toUInt() != noErr && status != errSecDuplicateItem) {
            throw DatabaseSecretKeyException("Failed to record iOS migration anchor (OSStatus=$status)")
        }
    }

    internal fun isDeviceOnlyAnchorPresent(account: String): Boolean =
        withKeychainContext(account) { accountRef ->
            val query = buildDictionary(
                kSecClass to kSecClassGenericPassword,
                kSecAttrService to serviceRef,
                kSecAttrAccount to accountRef,
                kSecReturnData to kCFBooleanFalse,
            )
            val status = SecItemCopyMatching(query, null)
            when {
                status.toUInt() == noErr -> true
                status == errSecItemNotFound -> false
                else -> throw DatabaseSecretKeyException("Failed to query iOS migration anchor (OSStatus=$status)")
            }
        }

    /**
     * Reads the device-only Keychain monotonic state epoch item (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`),
     * returning `null` only when `errSecItemNotFound`. Fails closed on any Keychain error or weakened accessibility.
     */
    internal fun readDeviceOnlyStateEpoch(account: String): String? {
        val item = readKeychainItemWithAccessibility(account) ?: return null
        try {
            if (!item.isAfterFirstUnlockThisDeviceOnly) {
                throw DatabaseStateRollbackException(
                    "iOS Keychain monotonic state epoch item is not AfterFirstUnlockThisDeviceOnly",
                )
            }
            return item.data.decodeToString()
        } finally {
            item.data.fill(0)
        }
    }

    /**
     * Atomically updates or creates the device-only Keychain monotonic state epoch item with
     * `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, failing closed on any Keychain error.
     */
    internal fun writeDeviceOnlyStateEpoch(account: String, payload: String) {
        val bytes = payload.encodeToByteArray()
        withKeychainContext(account) { accountRef ->
            val nsData = memScoped {
                NSData.create(bytes = allocArrayOf(bytes), length = bytes.size.convert())
            }
            val dataRef = CFBridgingRetain(nsData)
            try {
                val query = buildDictionary(
                    kSecClass to kSecClassGenericPassword,
                    kSecAttrService to serviceRef,
                    kSecAttrAccount to accountRef,
                )
                val attrsToUpdate = buildDictionary(
                    kSecValueData to dataRef,
                    kSecAttrAccessible to kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                )
                val updateStatus = SecItemUpdate(query, attrsToUpdate)
                if (updateStatus.toUInt() == noErr) return@withKeychainContext
                if (updateStatus != errSecItemNotFound) {
                    throw DatabaseSecretKeyException(
                        "Failed to update iOS monotonic state epoch (OSStatus=$updateStatus)",
                    )
                }
                val addStatus = addKeychainItemDeviceOnlyStatus(account, bytes)
                if (addStatus.toUInt() == noErr) return@withKeychainContext
                if (addStatus == errSecDuplicateItem) {
                    val retryStatus = SecItemUpdate(query, attrsToUpdate)
                    if (retryStatus.toUInt() == noErr) return@withKeychainContext
                    throw DatabaseSecretKeyException(
                        "Failed to update iOS monotonic state epoch after duplicate race (OSStatus=$retryStatus)",
                    )
                }
                throw DatabaseSecretKeyException(
                    "Failed to create iOS monotonic state epoch (OSStatus=$addStatus)",
                )
            } finally {
                CFBridgingRelease(dataRef)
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
        val status = SecItemCopyMatching(query, null)
        when {
            status.toUInt() == noErr -> true
            status == errSecItemNotFound -> false
            else -> throw DatabaseSecretKeyException(
                "Failed to inspect iOS Keychain key (OSStatus=$status)",
            )
        }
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
        addKeychainItemDeviceOnlyStatus(account, value).toUInt() == noErr

    private fun addKeychainItemDeviceOnlyStatus(account: String, value: ByteArray): Int =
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
                SecItemAdd(query, null)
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
