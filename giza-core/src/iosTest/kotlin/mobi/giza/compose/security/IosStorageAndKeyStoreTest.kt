package mobi.giza.compose.security

import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.phoenix.compose.AppVersion
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import platform.CoreFoundation.CFAutorelease
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFRelease
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.create
import platform.Security.SecItemDelete
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlock
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecValueData
import platform.posix.symlink
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosStorageAndKeyStoreTest {
    private fun randomHex(byteCount: Int): String =
        RandomInstance.bytes(byteCount).joinToString("") { b ->
            val v = b.toInt() and 0xFF
            val hi = "0123456789abcdef"[v ushr 4]
            val lo = "0123456789abcdef"[v and 0x0F]
            "$hi$lo"
        }

    private inline fun withTempDir(block: (String) -> Unit) {
        val base = NSTemporaryDirectory().trimEnd('/')
        val dir = "$base/giza-ios-sec-test-${randomHex(8)}"
        val fm = NSFileManager.defaultManager
        assertTrue(fm.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null))
        try {
            block(dir)
        } finally {
            fm.removeItemAtPath(dir, error = null)
        }
    }

    private fun writeBytes(path: String, bytes: ByteArray) {
        val nsData = memScoped {
            NSData.create(bytes = allocArrayOf(bytes), length = bytes.size.convert())
        }
        assertTrue(
            NSFileManager.defaultManager.createFileAtPath(path, contents = nsData, attributes = null),
            "Failed to create file at $path",
        )
    }

    private fun isExcludedFromBackup(path: String): Boolean {
        val backupKey = NSURLIsExcludedFromBackupKey ?: error("NSURLIsExcludedFromBackupKey missing")
        val values = NSURL.fileURLWithPath(path).resourceValuesForKeys(listOf(backupKey), error = null)
        val raw = values?.get(backupKey) ?: return false
        return (raw as? Boolean) ?: (raw as? NSNumber)?.boolValue ?: false
    }

    private fun deleteTestKeychainItem(account: String) {
        val serviceRef = CFBridgingRetain(AppVersion.serviceName)
        val accountRef = CFBridgingRetain(account)
        try {
            val query = CFDictionaryCreateMutable(null, 3, null, null)?.apply {
                CFDictionaryAddValue(this, kSecClass, kSecClassGenericPassword)
                CFDictionaryAddValue(this, kSecAttrService, serviceRef)
                CFDictionaryAddValue(this, kSecAttrAccount, accountRef)
                CFAutorelease(this)
            }
            SecItemDelete(query)
        } finally {
            CFBridgingRelease(accountRef)
            CFBridgingRelease(serviceRef)
        }
    }

    @Test
    fun prepareDatabaseFilePathMigratesLegacyDbAndExcludesDirectoryAndSidecarsFromBackup() {
        withTempDir { tempDocs ->
            val fm = NSFileManager.defaultManager
            val legacyDb = "$tempDocs/aux.db"
            val legacyWal = "$tempDocs/aux.db-wal"
            val legacyShm = "$tempDocs/aux.db-shm"
            writeBytes(legacyDb, "db-bytes".encodeToByteArray())
            writeBytes(legacyWal, "wal-bytes".encodeToByteArray())
            writeBytes(legacyShm, "shm-bytes".encodeToByteArray())

            val resolved = IosStorageHardening.prepareDatabaseFilePath(tempDocs)
            assertEquals("$tempDocs/database/aux.db", resolved)
            assertFalse(fm.fileExistsAtPath(legacyDb))
            assertFalse(fm.fileExistsAtPath(legacyWal))
            assertFalse(fm.fileExistsAtPath(legacyShm))
            assertTrue(fm.fileExistsAtPath(resolved))
            assertTrue(fm.fileExistsAtPath("$resolved-wal"))
            assertTrue(fm.fileExistsAtPath("$resolved-shm"))

            assertTrue(isExcludedFromBackup("$tempDocs/database"))
            assertTrue(isExcludedFromBackup(resolved))
            assertTrue(isExcludedFromBackup("$resolved-wal"))
            assertTrue(isExcludedFromBackup("$resolved-shm"))

            val dekPath = "$tempDocs/database/${DatabaseSecretKeyStore.FILE_NAME}"
            val journalPath = "$resolved-journal"
            writeBytes(dekPath, byteArrayOf(1, 2, 3, 4))
            writeBytes(journalPath, byteArrayOf(5, 6, 7, 8))
            IosStorageHardening.hardenDatabaseFiles(resolved)
            assertTrue(isExcludedFromBackup(dekPath))
            assertTrue(isExcludedFromBackup(journalPath))
        }
    }

    @Test
    fun durableKeyFileWriteReadNoFollowAndSymlinkRejection() {
        withTempDir { rootDir ->
            val keyDir = "$rootDir/keydir".toPath()
            FileSystem.SYSTEM.createDirectories(keyDir)
            val payload = RandomInstance.bytes(32)

            withDatabaseKeyDirectoryLock(keyDir) {
                // Verify re-entrant lock works inside the same thread.
                withDatabaseKeyDirectoryLock(keyDir) {
                    writeDatabaseKeyFileDurably(
                        dir = keyDir,
                        fileName = "aux-db-dek.enc",
                        temporaryFileName = "aux-db-dek.enc.tmp",
                        bytes = payload,
                    )
                }
                val readBack = readDatabaseKeyFileNoFollow(keyDir.resolve("aux-db-dek.enc"))
                assertNotNull(readBack)
                assertContentEquals(payload, readBack)
            }

            assertTrue(isExcludedFromBackup(keyDir.resolve("aux-db-dek.enc").toString()))
            assertTrue(isExcludedFromBackup(keyDir.resolve("aux-db-key.lock").toString()))

            val targetFile = keyDir.resolve("real-target.bin")
            val symPath = keyDir.resolve("symlink-dek.enc")
            writeBytes(targetFile.toString(), byteArrayOf(9, 9, 9))
            assertEquals(0, symlink(targetFile.toString(), symPath.toString()))

            assertFailsWith<DatabaseSecretKeyException> {
                readDatabaseKeyFileNoFollow(symPath)
            }
            assertFailsWith<DatabaseSecretKeyException> {
                writeDatabaseKeyFileDurably(
                    dir = keyDir,
                    fileName = "symlink-dek.enc",
                    temporaryFileName = "symlink-dek.enc.tmp",
                    bytes = payload,
                )
            }
        }
    }

    @Test
    fun databaseDekAeadWithKekRoundtripAndRejectsTampering() {
        val kek = RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES)
        val wrongKek = RandomInstance.bytes(DatabaseSecretCipher.KEY_BYTES)
        val aad = "aux.db:v2".encodeToByteArray()
        val dekPlaintext = RandomInstance.bytes(32)

        val sealed = sealDatabaseDekWithKek(kek = kek, aad = aad, plaintext = dekPlaintext)
        val opened = openDatabaseDekWithKek(kek = kek, aad = aad, sealed = sealed)
        assertContentEquals(dekPlaintext, opened)

        assertFailsWith<DatabaseSecretKeyException> {
            openDatabaseDekWithKek(kek = wrongKek, aad = aad, sealed = sealed)
        }
        assertFailsWith<DatabaseSecretKeyException> {
            openDatabaseDekWithKek(kek = kek, aad = "wrong-aad".encodeToByteArray(), sealed = sealed)
        }
        val tampered = sealed.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertFailsWith<DatabaseSecretKeyException> {
            openDatabaseDekWithKek(kek = kek, aad = aad, sealed = tampered)
        }
        assertFailsWith<DatabaseSecretKeyException> {
            openDatabaseDekWithKek(kek = kek, aad = aad, sealed = byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun iosStateEpochCodecAndGuardValidationRejectsMalformedOrNonMonotonicInputs() {
        val anchorId = randomHex(16)
        assertEquals("giza_db_state_epoch_$anchorId", iosEpochAccountFor(anchorId))
        assertFailsWith<IllegalArgumentException> { iosEpochAccountFor("not-32-hex") }
        assertFailsWith<IllegalArgumentException> { iosEpochAccountFor(anchorId.uppercase()) }

        val committedOnly = PlatformStateEpochSnapshot(committedEpoch = 7L, pendingEpoch = null)
        assertEquals(committedOnly, decodeIosStateEpoch(encodeIosStateEpoch(committedOnly)))

        val staged = PlatformStateEpochSnapshot(committedEpoch = 7L, pendingEpoch = 8L)
        assertEquals(staged, decodeIosStateEpoch(encodeIosStateEpoch(staged)))

        assertFailsWith<DatabaseStateRollbackException> { decodeIosStateEpoch("v2:7:") }
        assertFailsWith<DatabaseStateRollbackException> { decodeIosStateEpoch("v1:7") }
        assertFailsWith<DatabaseStateRollbackException> { decodeIosStateEpoch("v1:not-a-long:") }
        assertFailsWith<DatabaseStateRollbackException> { decodeIosStateEpoch("v1:7:not-a-long") }
        assertFailsWith<DatabaseStateRollbackException> { decodeIosStateEpoch("v1:7:5") }

        withTempDir { rootDir ->
            val dir = "$rootDir/keydir".toPath()
            assertFailsWith<IllegalArgumentException> {
                beginPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, nextEpoch = 4L, dir = dir, keyName = "unused")
            }
            assertFailsWith<IllegalArgumentException> {
                beginPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, nextEpoch = 2L, dir = dir, keyName = "unused")
            }
        }
    }

    @Test
    fun keychainBackedApisFailClosedWhenSecuritydUnavailableOrPersistEndToEnd() {
        withTempDir { rootDir ->
            val dir = "$rootDir/keydir".toPath()
            FileSystem.SYSTEM.createDirectories(dir)
            val keyName = "ios_test_dek_${randomHex(8)}"
            val anchorId = randomHex(16)
            val aad = "aux.db:v2".encodeToByteArray()
            val dekPlaintext = RandomInstance.bytes(32)
            val accountsToClean = listOf(
                "giza_db_dek_kek_v2_$keyName",
                "giza_db_state_epoch_$anchorId",
                "giza_db_complete_$anchorId",
            )

            try {
                val probeUnavailableError = try {
                    isMigrationCompleteAnchored(anchorId, dir, keyName = "unused")
                    null
                } catch (err: DatabaseSecretKeyException) {
                    val msg = err.message.orEmpty()
                    if ("OSStatus=-25291" in msg || "OSStatus=-34018" in msg) err else throw err
                }

                if (probeUnavailableError != null) {
                    // Standalone simctl spawn lacks booted securityd / Keychain entitlements: verify every API fails closed.
                    assertFailsWith<DatabaseSecretKeyException> {
                        sealDatabaseDekAead(keyName = keyName, dir = dir, aad = aad, plaintext = dekPlaintext)
                    }
                    assertFailsWith<DatabaseSecretKeyException> {
                        openDatabaseDekAead(
                            keyName = keyName,
                            dir = dir,
                            aad = aad,
                            sealed = ByteArray(64) { it.toByte() },
                        )
                    }
                    assertFailsWith<DatabaseSecretKeyException> {
                        loadPlatformStateEpoch(anchorId, dir, keyName = "unused")
                    }
                    assertFailsWith<DatabaseSecretKeyException> {
                        isMigrationCompleteAnchored(anchorId, dir, keyName = "unused")
                    }
                } else {
                    // App-hosted / entitled Simulator or device: run full Keychain AEAD, rollback, and anchor persistence checks.
                    val sealed = sealDatabaseDekAead(keyName = keyName, dir = dir, aad = aad, plaintext = dekPlaintext)
                    assertContentEquals(dekPlaintext, openDatabaseDekAead(keyName = keyName, dir = dir, aad = aad, sealed = sealed))

                    assertNull(loadPlatformStateEpoch(anchorId, dir, keyName = "unused"))
                    initPlatformStateEpoch(anchorId, initialEpoch = 1L, dir = dir, keyName = "unused")
                    beginPlatformStateEpochAdvance(anchorId, committedEpoch = 1L, nextEpoch = 2L, dir = dir, keyName = "unused")
                    commitPlatformStateEpochAdvance(anchorId, committedEpoch = 2L, dir = dir, keyName = "unused")
                    assertFailsWith<DatabaseStateRollbackException> {
                        initPlatformStateEpoch(anchorId, initialEpoch = 1L, dir = dir, keyName = "unused")
                    }
                    assertFailsWith<DatabaseStateRollbackException> {
                        commitPlatformStateEpochAdvance(anchorId, committedEpoch = 1L, dir = dir, keyName = "unused")
                    }

                    assertFalse(isMigrationCompleteAnchored(anchorId, dir, keyName = "unused"))
                    recordMigrationCompleteAnchor(anchorId, dir, keyName = "unused")
                    assertTrue(isMigrationCompleteAnchored(anchorId, dir, keyName = "unused"))
                }
            } finally {
                accountsToClean.forEach(::deleteTestKeychainItem)
            }
        }
    }

    @Test
    fun parseKeychainItemDictionaryExtractsBytesAndVerifiesThisDeviceOnlyAccessibility() {
        val secretBytes = RandomInstance.bytes(32)
        val nonEmptyData = memScoped {
            NSData.create(bytes = allocArrayOf(secretBytes), length = secretBytes.size.convert())
        }
        val emptyData = memScoped {
            NSData.create(bytes = allocArrayOf(ByteArray(0)), length = 0.convert())
        }
        val dataRef = CFBridgingRetain(nonEmptyData)
        val emptyDataRef = CFBridgingRetain(emptyData)
        try {
            val deviceOnlyDict = CFDictionaryCreateMutable(null, 2, null, null)!!
            try {
                CFDictionaryAddValue(deviceOnlyDict, kSecValueData, dataRef)
                CFDictionaryAddValue(deviceOnlyDict, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                val parsed = IosStorageHardening.parseKeychainItemDictionary(deviceOnlyDict)
                assertContentEquals(secretBytes, parsed.data)
                assertTrue(parsed.isAfterFirstUnlockThisDeviceOnly)
            } finally {
                CFRelease(deviceOnlyDict)
            }

            val migratableDict = CFDictionaryCreateMutable(null, 2, null, null)!!
            try {
                CFDictionaryAddValue(migratableDict, kSecValueData, dataRef)
                CFDictionaryAddValue(migratableDict, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlock)
                val parsed = IosStorageHardening.parseKeychainItemDictionary(migratableDict)
                assertContentEquals(secretBytes, parsed.data)
                assertFalse(parsed.isAfterFirstUnlockThisDeviceOnly)
            } finally {
                CFRelease(migratableDict)
            }

            val missingDataDict = CFDictionaryCreateMutable(null, 1, null, null)!!
            try {
                CFDictionaryAddValue(missingDataDict, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                assertFailsWith<DatabaseSecretKeyException> {
                    IosStorageHardening.parseKeychainItemDictionary(missingDataDict)
                }
            } finally {
                CFRelease(missingDataDict)
            }

            val emptyDataDict = CFDictionaryCreateMutable(null, 2, null, null)!!
            try {
                CFDictionaryAddValue(emptyDataDict, kSecValueData, emptyDataRef)
                CFDictionaryAddValue(emptyDataDict, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                assertFailsWith<DatabaseSecretKeyException> {
                    IosStorageHardening.parseKeychainItemDictionary(emptyDataDict)
                }
            } finally {
                CFRelease(emptyDataDict)
            }

            assertFailsWith<DatabaseSecretKeyException> {
                IosStorageHardening.parseKeychainItemDictionary(dataRef!!)
            }
        } finally {
            CFBridgingRelease(emptyDataRef)
            CFBridgingRelease(dataRef)
        }
    }
}
