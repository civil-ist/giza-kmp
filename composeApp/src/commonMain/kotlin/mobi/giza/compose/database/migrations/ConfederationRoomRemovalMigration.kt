package mobi.giza.compose.database.migrations

import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Schema 52: a confederation's storage stops hanging off its room (docs/confederation-room-removal.md,
 * Phase 1).
 *
 * `ConfederationSigningAttempt`'s foreign key moves from `ChatRoom` to `Confederation`, which Room
 * does by rebuilding the table, and `ConfederationSigningHeard` and `ConfederationCarry` (Phase 4,
 * folded in) arrive empty.
 *
 * Every event a confederation signed that sits in `GroupSignedEvent` under its id is copied into
 * `ConfederationEvent`, beside its charter and profiles (D8): a post existed nowhere else, and the
 * room it was filed under is going. A row already there -- a kind:0 filed by `recordProfile` --
 * is kept as it is. A post is filed as its own proposal, as `recordProfile` files a kind:0 with no
 * change behind it.
 */
class ConfederationRoomRemovalMigration : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(COPY_SIGNED_EVENTS)
    }

    companion object {
        internal const val COPY_SIGNED_EVENTS =
            "INSERT OR IGNORE INTO ConfederationEvent (id, kind, pubKey, proposalId, eventCreatedAt, eventJson, receivedAt, confederationId) " +
                "SELECT g.id, g.kind, g.publicKey, g.id, g.createdAt, " +
                "json_object('id', g.id, 'pubkey', g.publicKey, 'created_at', g.createdAt, 'kind', g.kind, " +
                "'tags', json(g.tags), 'content', g.content, 'sig', g.signature), " +
                "g.savedAt, g.chatRoomId " +
                "FROM GroupSignedEvent g WHERE g.chatRoomId IN (SELECT id FROM Confederation) AND g.publicKey = g.chatRoomId"
    }
}
