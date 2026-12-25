package mobi.giza.compose.database.migrations

import androidx.room3.DeleteColumn
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import mobi.giza.compose.database.model.ChatMessage

/**
 * v54: the confederation's key ceremony stops needing its NIP-17 room
 * (docs/confederation-dkg-inboxes.md).
 *
 * Phase 2 adds only shapes Room migrates itself: the `ConfederationCeremonyHeard` table, and
 * `ConfederationCarry.scope`, whose default makes every row already there a signing's, which every
 * one of them is.
 *
 * Phase 5 drops `ConfederationCeremony.chatRoomId` and its key onto `ChatRoom`: a ceremony runs in no
 * room. Room rebuilds the table without the key and keeps every row. Phase 7 drops the rooms.
 */
@DeleteColumn(tableName = "ConfederationCeremony", columnName = "chatRoomId")
class ConfederationCeremonyInboxMigration : AutoMigrationSpec {
    /**
     * Phase 7: the ceremony rooms already on a device. The column is gone by now, so a ceremony room
     * is found by what it holds: a gift wrap of a ceremony kind, or one of its lines if retention
     * already took the payloads. In each, the ceremony's payloads go
     * with whatever hangs off them, and its lines; the room itself goes only if nothing else is left
     * in it. A ceremony room's id is the set of its people, so a plain chat among exactly the
     * founders is the same room, and keeps its room, its messages and its members
     * (docs/confederation-dkg-inboxes.md, Phase 0, check 4).
     */
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL("DROP TABLE IF EXISTS `ceremony_room`")
        connection.execSQL(
            "CREATE TEMP TABLE `ceremony_room` AS " +
                "SELECT `chatRoomId` AS `id` FROM `GiftWrapPayload` WHERE `kind` IN $CEREMONY_KINDS AND `chatRoomId` IS NOT NULL " +
                "UNION SELECT `chatRoomId` AS `id` FROM `ChatMessage` WHERE `messageType` IN $CEREMONY_LINES AND `chatRoomId` IS NOT NULL"
        )
        connection.execSQL("DELETE FROM `ChatMessage` WHERE `chatRoomId` IN (SELECT `id` FROM `ceremony_room`) AND `messageType` IN $CEREMONY_LINES")
        // A room made by the first ceremony message to arrive names it as its first payload, by a key:
        // following that key would take a founders' chat with it.
        connection.execSQL("UPDATE `ChatRoom` SET `initialGiftWrapPayloadId` = NULL WHERE `initialGiftWrapPayloadId` IN (SELECT `id` FROM `GiftWrapPayload` WHERE `kind` IN $CEREMONY_KINDS)")
        ForeignKeyCascade.dropWithDependents(connection, "GiftWrapPayload", "`kind` IN $CEREMONY_KINDS")
        ForeignKeyCascade.dropWithDependents(
            connection, "ChatRoom",
            "`id` IN (SELECT `id` FROM `ceremony_room`) " +
                "AND `id` NOT IN (SELECT `chatRoomId` FROM `ChatMessage` WHERE `chatRoomId` IS NOT NULL) " +
                "AND `id` NOT IN (SELECT `chatRoomId` FROM `GiftWrapPayload` WHERE `chatRoomId` IS NOT NULL)",
        )
        connection.execSQL("DROP TABLE `ceremony_room`")
    }

    companion object {
        /**
         * Every kind a confederation's key ceremony ever sent as a gift wrap: today's envelope and
         * rounds, and the coordinator's opening (30380) and broadcast (30383) from before
         * docs/confederation-without-coordinator.md.
         */
        internal const val CEREMONY_KINDS = "(30379, 30380, 30381, 30382, 30383, 30384, 30385, 30387)"

        internal const val CEREMONY_LINES =
            "('${ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED}', '${ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE}', '${ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED}')"
    }
}
