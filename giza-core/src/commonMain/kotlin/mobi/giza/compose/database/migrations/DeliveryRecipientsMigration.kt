package mobi.giza.compose.database.migrations

import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v62's data half: the recipients of every NIP-17 message this device already sent.
 *
 * Room creates `ChatMessageRecipient` and runs this after. A message's wraps are linked to it by
 * `ChatMessageNostrEventRelation`, and each kind 1059 wrap names the one person it is for in its
 * only `p` tag (docs/delivery-receipts.md, Phase 0, check 3). The wrap for the sender's own copy
 * is left out (D2). Without this an upgraded install's NIP-17 messages would keep the old rule,
 * where the sender's own copy reaching a relay is enough to show sent.
 *
 * Marmot messages already sent never recorded the members of their epoch, so they get no rows
 * and keep the old rule (D3).
 */
class DeliveryRecipientsMigrationSpec : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(BACKFILL)
    }

    companion object {
        internal const val BACKFILL =
            "INSERT OR IGNORE INTO `ChatMessageRecipient` (`chatMessageId`, `recipientPublicKey`, `wrapNostrEventId`) " +
                "SELECT `m`.`id`, lower(json_extract(`t`.`value`, '$[1]')), `e`.`id` " +
                "FROM `ChatMessage` AS `m` " +
                "JOIN `ChatMessageNostrEventRelation` AS `r` ON `r`.`chatMessageId` = `m`.`id` " +
                "JOIN `NostrEvent` AS `e` ON `e`.`id` = `r`.`nostrEventId` AND `e`.`kind` = 1059 " +
                "JOIN json_each(`e`.`tags`) AS `t` " +
                "WHERE `m`.`isUserMessage` = 1 " +
                "AND `m`.`giftWrapPayloadId` IS NOT NULL " +
                "AND json_extract(`t`.`value`, '$[0]') = 'p' " +
                "AND length(json_extract(`t`.`value`, '$[1]')) = 64 " +
                "AND lower(json_extract(`t`.`value`, '$[1]')) <> lower(`m`.`senderPublicKey`)"
    }
}
