package mobi.giza.compose.database.migrations

import androidx.room3.DeleteColumn
import androidx.room3.migration.AutoMigrationSpec

/**
 * v54: the confederation's key ceremony stops needing its NIP-17 room
 * (docs/confederation-dkg-inboxes.md).
 *
 * Phase 2 adds only shapes Room migrates itself: the `ConfederationCeremonyHeard` table, and
 * `ConfederationCarry.scope`, whose default makes every row already there a signing's, which every
 * one of them is.
 *
 * Phase 5 drops `ConfederationCeremony.chatRoomId` and its key onto `ChatRoom`: a ceremony runs in no
 * room. Room rebuilds the table without the key and keeps every row.
 */
@DeleteColumn(tableName = "ConfederationCeremony", columnName = "chatRoomId")
class ConfederationCeremonyInboxMigration : AutoMigrationSpec
