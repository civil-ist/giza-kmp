package mobi.giza.compose.database.migrations

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The v52 -> v53 rename, against rows a device made under the old mark.
 *
 * The `#` subjects here are on purpose: they are what every Marmot room made before
 * docs/group-name-prefix.md was called, and what this migration exists to rename.
 *
 * v53 applies the *current* rule, so since docs/group-name-braces.md it stores the bare
 * name: a device upgrading from v52 or before goes straight to bare, and v55 then has
 * nothing to do.
 *
 * Run against the spec on a bare connection, the way `ChronicleRenameMigrationJvmTest` is:
 * the schema does not change, so Room's half of the migration is empty and this covers the
 * whole of what v53 does. The `ChatRoom` table is v52's, verbatim from `schemas/52.json`,
 * minus the two foreign keys, which nothing here can violate and which would need the
 * `Profile` and `GiftWrapPayload` tables to exist.
 */
class MarmotGroupNameMigrationJvmTest {

    private val connection: SQLiteConnection = BundledSQLiteDriver().open(":memory:")

    @AfterTest
    fun close() = connection.close()

    private fun createV52() = connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `ChatRoom` (`id` TEXT NOT NULL, `userPublicKey` TEXT NOT NULL, " +
            "`subject` TEXT, `description` TEXT, `mlsGroupState` TEXT, `initialGiftWrapPayloadId` TEXT, " +
            "`leftGroupAt` INTEGER, `joinedGroupAt` INTEGER, `chronicleRequestedAt` INTEGER, " +
            "`parentChatRoomId` TEXT, `lastReadMessageId` INTEGER, " +
            "`notifications` TEXT NOT NULL DEFAULT 'all', `disappearingMessageSecs` INTEGER, " +
            "`disappearingNoticeShownAt` INTEGER, `createdAt` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, `viewedAt` INTEGER, " +
            "`deletedAt` INTEGER, PRIMARY KEY(`id`))"
    )

    /** A room called [subject]: a Marmot room when it has an MLS state, a NIP-17 room when not. */
    private fun insertRoom(id: String, subject: String?, marmot: Boolean, leftGroupAt: Long? = null) =
        connection.prepare(
            "INSERT INTO `ChatRoom` (`id`, `userPublicKey`, `subject`, `mlsGroupState`, `leftGroupAt`, " +
                "`createdAt`, `updatedAt`, `savedAt`) VALUES (?, 'user', ?, ?, ?, 1000, 1000, 1000)"
        ).use { statement ->
            statement.bindText(1, id)
            if (subject == null) statement.bindNull(2) else statement.bindText(2, subject)
            if (marmot) statement.bindText(3, "00") else statement.bindNull(3)
            if (leftGroupAt == null) statement.bindNull(4) else statement.bindLong(4, leftGroupAt)
            statement.step()
        }

    private fun subjectOf(id: String): String? =
        connection.prepare("SELECT `subject` FROM `ChatRoom` WHERE `id` = ?").use { statement ->
            statement.bindText(1, id)
            if (statement.step() && !statement.isNull(0)) statement.getText(0) else null
        }

    private fun migrate() = runBlocking { MarmotGroupNameMigrationSpec().onPostMigrate(connection) }

    @Test
    fun `a group made under the old mark is renamed`() {
        createV52()
        insertRoom("ekklesia", "#Ekklesia", marmot = true)

        migrate()

        assertEquals("Ekklesia", subjectOf("ekklesia"))
    }

    @Test
    fun `a group another client named without a mark is left as it is`() {
        createV52()
        insertRoom("polis", "Polis", marmot = true)

        migrate()

        assertEquals("Polis", subjectOf("polis"))
    }

    @Test
    fun `a group under the newer stored mark is made bare too`() {
        createV52()
        insertRoom("atlas", "&Atlas", marmot = true)

        migrate()

        assertEquals("Atlas", subjectOf("atlas"))
    }

    @Test
    fun `a group the user has left is renamed too`() {
        createV52()
        insertRoom("agora", "#Agora", marmot = true, leftGroupAt = 2000)

        migrate()

        assertEquals("Agora", subjectOf("agora"))
    }

    @Test
    fun `a conversation keeps whatever its people called it`() {
        createV52()
        insertRoom("topic", "#topic", marmot = false)

        migrate()

        assertEquals("#topic", subjectOf("topic"))
    }

    @Test
    fun `a group with no name is not given one`() {
        createV52()
        insertRoom("unnamed", null, marmot = true)

        migrate()

        assertEquals(null, subjectOf("unnamed"))
    }

    @Test
    fun `running it twice changes nothing the first run did not`() {
        createV52()
        insertRoom("ekklesia", "#Ekklesia", marmot = true)
        insertRoom("topic", "#topic", marmot = false)

        migrate()
        migrate()

        assertEquals("Ekklesia", subjectOf("ekklesia"))
        assertEquals("#topic", subjectOf("topic"))
    }
}
