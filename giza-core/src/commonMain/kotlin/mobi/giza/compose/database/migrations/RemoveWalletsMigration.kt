package mobi.giza.compose.database.migrations

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Drops the wallets' tables and columns, and the rows nothing can show any more
 * (docs/giza-wallet-removal.md, Phase 5).
 *
 * Manual rather than an `AutoMigration`, because it deletes rows as well as changing
 * shape, in an order the foreign keys care about:
 *
 *  1. the chat lines the wallets wrote. Nothing renders them now; they were kept as
 *     settled lines only until this migration;
 *  2. `GroupTransaction`, which points at the signing sessions below;
 *  3. every signing session over a transaction or a sweep, with its items and its
 *     members' messages. Giza signs neither: what is left is its own from before the
 *     wallets went, or a Bennu peer's it declined, and neither has anything left to do;
 *  4. the rest of the wallet tables, children before parents. No kept table has a
 *     foreign key into any of them;
 *  5. three columns only the wallets read or wrote.
 *
 * `MemberWallet` held the only copy of keys that coins may sit behind (docs/member-
 * guarded-wallets.md, D6). This drops it. Giza never shipped with it, and the plan's
 * Phase 0 asks anyone who ran a development build with a wallet to empty it first.
 *
 * Kept on purpose:
 *
 *  - `GroupSignedEvent` rows of the wallets' kinds. The table is generic and keyed by
 *    kind, nothing reads those kinds, and deleting what a group signed is not this
 *    migration's call -- as `RemoveDocumentsMigration` kept the documents';
 *  - `DkgSession.walletPolicy`, which now holds the `wallet` tag a Bennu ceremony
 *    carried, read by the join screen to say why Giza does not join a guarded one;
 *  - the group nodes' SQLDelight files on disk. They are not this database's, and
 *    they may be a node's channel state.
 *
 * `DROP COLUMN` is safe for the reason `ChronicleRenameMigration` gives for `RENAME
 * COLUMN`: `getRoomDatabase` pins `BundledSQLiteDriver`, so the SQLite underneath is
 * one this app chose. None of the three columns is indexed or in a foreign key.
 */
val MIGRATION_35_36 = object : Migration(35, 36) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "DELETE FROM `ChatMessage` WHERE `messageType` IN (" +
                WALLET_LINE_TYPES.joinToString(", ") { "'$it'" } + ")"
        )

        connection.execSQL("DROP TABLE IF EXISTS `GroupTransaction`")

        val walletSessions = "SELECT `id` FROM `FrostSigningSession` WHERE `subject` != 'EVENTS'"
        connection.execSQL("DELETE FROM `FrostSignerMessage` WHERE `sessionId` IN ($walletSessions)")
        connection.execSQL("DELETE FROM `FrostSigningItem` WHERE `sessionId` IN ($walletSessions)")
        connection.execSQL("DELETE FROM `FrostSigningSession` WHERE `subject` != 'EVENTS'")

        WALLET_TABLES.forEach { table -> connection.execSQL("DROP TABLE IF EXISTS `$table`") }

        connection.execSQL("ALTER TABLE `FrostSigningItem` DROP COLUMN `inputIndex`")
        connection.execSQL("ALTER TABLE `DkgSession` DROP COLUMN `guardianDelay`")
        connection.execSQL("ALTER TABLE `ChatMessage` DROP COLUMN `lightningFactKey`")
    }
}

/**
 * The lines the wallets wrote, written out rather than read from `ChatMessage`: a
 * migration has to keep meaning what it meant when it shipped, and the constants are
 * gone with it.
 */
internal val WALLET_LINE_TYPES = listOf(
    // the Lightning wallet's key ceremony
    "icebergStarted", "icebergCommitted", "icebergRevealed", "icebergConfirmed", "icebergComplete",
    "icebergFailed", "icebergApprovalNeededJoin", "icebergApprovalNeededReveal", "icebergApprovalNeededConfirm",
    // what the group signed for its wallets
    "groupWalletOpened", "groupLightningWalletOpened", "groupLightningOperatorElected",
    "groupLightningPaymentAuthorised", "groupTransactionConfirmed",
    // guardians and member wallets
    "guardedWalletShared", "guardianSpend", "memberWalletRequested", "memberWalletGuarded", "memberWalletPolicy",
    // the Lightning wallet's devices
    "lightningSeedShared", "lightningInvoiceRequested", "lightningInvoiceIssued", "lightningOperatorStopped",
    "lightningChannelOpened", "lightningChannelClosed", "lightningPaymentReceived", "lightningPaymentSent",
    "lightningPaymentFailed", "lightningLiquidityAdded", "lightningLiquidityFailed", "lightningRefused",
    "lightningEquivocation",
)

/** Children before parents. `GroupTransaction` goes first, on its own, above. */
internal val WALLET_TABLES = listOf(
    "IcebergParticipantMessage",
    "IcebergKeySession",
    "IcebergNonceRow",
    "IcebergLabelAssignment",
    "IcebergLabelLedger",
    "IcebergEchoRow",
    "IcebergShareRow",
    "IcebergChannelLedger",
    "IcebergBudgetSpend",
    "GroupLightningSeed",
    "GroupLightningSnapshotRow",
    "GroupLightningPaymentRow",
    "GroupLightningInvoiceRow",
    "MemberWalletSpend",
    "MemberWallet",
)
