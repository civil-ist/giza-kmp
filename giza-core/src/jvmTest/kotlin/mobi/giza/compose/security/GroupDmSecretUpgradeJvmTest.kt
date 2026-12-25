package mobi.giza.compose.security

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.phoenix.security.JvmKeyStore
import fr.acinq.phoenix.security.KeyStoreNames
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.PlatformDatabaseBuilder
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.crypto.DatabaseSecretMigration
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupEcdhPartial
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.groupdm.EcdhPurpose
import okio.Path.Companion.toPath

class GroupDmSecretUpgradeJvmTest {
    private val appDir = Files.createTempDirectory("group-dm-secret-upgrade-").toFile()
    private val passphrase = "group-dm-secret-upgrade-passphrase"
    private val keyPair = KeyPair()
    private val user = keyPair.pubKey.toHexKey()
    private val roomId = "a".repeat(64)
    private val roundId = "b".repeat(64)
    private val rumorId = "c".repeat(64)
    private val legacyPartial = "02" + "d".repeat(64)
    private val legacyRumor = "{\"content\":\"legacy group dm plaintext canary\"}"
    private val dbFile = File(appDir, "aux.db")

    @AfterTest
    fun cleanup() {
        JvmKeyStore.lock()
        appDir.deleteRecursively()
    }

    private fun openDatabase(): GizaDatabase {
        val config = PlatformDatabaseBuilder.getPersistentDatabaseConfig(PlatformContext(appDir))
        return getRoomDatabase(
            builder = config.builder,
            secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(config.keyDirectory),
        )
    }

    private suspend fun <T> withDatabase(block: suspend (GizaDatabase) -> T): T {
        val database = openDatabase()
        return try {
            block(database)
        } finally {
            database.close()
        }
    }

    private fun raw(block: (SQLiteConnection) -> Unit) {
        BundledSQLiteDriver().open(dbFile.absolutePath).use(block)
    }

    private fun SQLiteConnection.updateText(table: String, column: String, idColumn: String, id: String, value: String) {
        prepare("UPDATE `$table` SET `$column` = ? WHERE `$idColumn` = ?").use { statement ->
            statement.bindText(1, value)
            statement.bindText(2, id)
            statement.step()
        }
    }

    private fun applicationId(): Long {
        var value = 0L
        raw { connection ->
            connection.prepare("PRAGMA application_id").use { statement ->
                statement.step()
                value = statement.getLong(0)
            }
        }
        return value
    }

    private fun stateEpoch(): Pair<Long, String> {
        var result = 0L to ""
        raw { connection ->
            connection.prepare("SELECT epoch, stateMac FROM DatabaseStateEpoch").use { statement ->
                statement.step()
                result = statement.getLong(0) to statement.getText(1)
            }
        }
        return result
    }

    private suspend fun seed(plaintext: Boolean, mixed: Boolean = false) {
        JvmKeyStore.lock()
        JvmKeyStore.unlock(passphrase.toCharArray(), appDir)
        withDatabase { db ->
            val profileEventId = "e$user".take(64)
            db.nostrEventDao().upsert(
                NostrEvent(id = profileEventId, pubKey = user, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
            )
            db.profileDao().upsert(Profile(publicKey = user, nostrEventId = profileEventId))
            db.chatRoomDao().upsert(ChatRoom(id = roomId, userPublicKey = user, subject = "Upgrade", description = null, mlsGroupState = null))
            db.groupDmDao().insertRound(
                GroupEcdhRound(id = roundId, chatRoomId = roomId, generation = 0, point = "f".repeat(64), purpose = EcdhPurpose.SEAL)
            )
            db.groupDmDao().insertPartial(GroupEcdhPartial(roundId, 1, user, legacyPartial, "a".repeat(128), verified = true))
            db.groupDmDao().insertMessage(
                GroupDmMessage(rumorId, roomId, "1".repeat(64), "2".repeat(64), legacyRumor, Instant.fromEpochSeconds(1), outgoing = false)
            )
        }
        if (plaintext) {
            raw { connection ->
                connection.updateText("GroupEcdhPartial", "partial", "roundId", roundId, legacyPartial)
                if (!mixed) connection.updateText("GroupDmMessage", "rumorJson", "rumorId", rumorId, legacyRumor)
                connection.execSQL("PRAGMA application_id = ${DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V2}")
            }
            File(appDir, "aux-db-migration.anchor").delete()
        }
    }

    private fun assertGroupAnchor() {
        val loaded = DatabaseSecretKeyStore.loadExisting(appDir.absolutePath.toPath())!!
        try {
            val id = DatabaseSecretKeyStore.computeGroupDmSecretMigrationAnchorId(loaded.dek)
            assertTrue(isMigrationCompleteAnchored(id, appDir.absolutePath.toPath(), KeyStoreNames.KEY_NO_AUTH))
        } finally {
            loaded.dek.fill(0)
        }
    }

    @Test
    fun `GZE2 plaintext and post-commit states upgrade without rewriting committed ciphertext`() = runBlocking {
        seed(plaintext = true)
        val epochBefore = stateEpoch()
        val firstCiphertext = withDatabase { db ->
            assertEquals(legacyRumor, db.groupDmDao().getMessage(roomId, rumorId)!!.rumorJson)
            assertEquals(legacyPartial, db.groupDmDao().getPartials(roundId).single().partial)
            val rawMessage = db.rawGroupDmDao().getMessage(roomId, rumorId)!!
            val rawPartial = db.rawGroupDmDao().getPartials(roundId).single()
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawMessage.rumorJson))
            assertTrue(DatabaseSecretCipher.isEncryptedText(rawPartial.partial))
            assertEquals(DatabaseSecretMigration.COMPLETE_APPLICATION_ID, applicationId())
            assertEquals(epochBefore, stateEpoch())
            assertGroupAnchor()
            rawMessage.rumorJson to rawPartial.partial
        }

        // Crash after the encryption COMMIT but before scrub/GZE3/anchor: no row is rewritten.
        raw { it.execSQL("PRAGMA application_id = ${DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V2}") }
        File(appDir, "aux-db-migration.anchor").delete()
        withDatabase { resumed ->
            assertEquals(firstCiphertext.first, resumed.rawGroupDmDao().getMessage(roomId, rumorId)!!.rumorJson)
            assertEquals(firstCiphertext.second, resumed.rawGroupDmDao().getPartials(roundId).single().partial)
            assertEquals(legacyRumor, resumed.groupDmDao().getMessage(roomId, rumorId)!!.rumorJson)
            assertGroupAnchor()
        }
        val disk = appDir.walkTopDown().filter { it.isFile && it.name.startsWith("aux.db") }
            .joinToString("") { it.readBytes().toString(Charsets.ISO_8859_1) }
        assertFalse(disk.contains("legacy group dm plaintext canary"))
    }

    @Test
    fun `GZE3 without its anchor only repairs the anchor and preserves ciphertext`() = runBlocking {
        seed(plaintext = false)
        val before = withDatabase { db ->
            db.groupDmDao().getMessage(roomId, rumorId)
            db.rawGroupDmDao().getMessage(roomId, rumorId)!!.rumorJson
        }
        File(appDir, "aux-db-migration.anchor").delete()
        withDatabase { db ->
            assertEquals(before, db.rawGroupDmDao().getMessage(roomId, rumorId)!!.rumorJson)
            assertGroupAnchor()
        }
    }

    @Test
    fun `mixed GZE2 rows fail closed instead of authenticating injected plaintext`() = runBlocking {
        seed(plaintext = true, mixed = true)
        assertFailsWith<DatabaseSecretKeyException> {
            withDatabase { db -> db.groupDmDao().getMessage(roomId, rumorId) }
        }
        assertEquals(DatabaseSecretMigration.COMPLETE_APPLICATION_ID_V2, applicationId())
    }

    @Test
    fun `GZE3 plaintext injection fails closed even when its anchor remains present`() = runBlocking<Unit> {
        seed(plaintext = false)
        raw { it.updateText("GroupDmMessage", "rumorJson", "rumorId", rumorId, "attacker plaintext") }
        assertFailsWith<DatabaseSecretDecryptionException> {
            withDatabase { db -> db.groupDmDao().getMessage(roomId, rumorId) }
        }
    }
}
