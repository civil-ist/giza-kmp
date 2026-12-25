package mobi.giza.compose.database.migrations

import androidx.room3.DeleteColumn
import androidx.room3.RenameColumn
import androidx.room3.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Schema 49 (built as 48; notifications took 48 first on `giza`): the confederation's statements move from public events to rumors between the groups'
 * inboxes (docs/confederation-without-coordinator.md, D12 and Phase 2).
 *
 * `ConfederationSigning` stops keeping a seal secret and the carried public proposal, and keeps the
 * statement and the invitation that carried the proposal instead. Every version 1 statement (kinds
 * 9430 to 9433) is dropped, with the sessions that were signing them: nothing reads a public
 * statement any more, and nothing about them was ever in a release, since the feature has been off
 * there. A confederation's charter (9434) is kept, as it is still public.
 *
 * The key ceremony loses its coordinator (D8): `ConfederationCeremony.coordinatorPublicKey` goes,
 * the opening it sent becomes the basis each device builds for itself (`openingJson` is renamed
 * `basisJson`), and a ceremony gains its attempt, its attestation and this person's seed. Every
 * ceremony, and everything a ceremony formed, is dropped with the statements it was built from:
 * a basis in the old shape no longer reads, and none of it was ever in a release either.
 *
 * A confederation gains `roomCreator`, whose MLS group this device holds as its room (D11); a
 * nullable column, which Room adds itself.
 */
@DeleteColumn(tableName = "ConfederationSigning", columnName = "sealSecret")
@DeleteColumn(tableName = "ConfederationSigning", columnName = "proposalJson")
@DeleteColumn(tableName = "ConfederationCeremony", columnName = "coordinatorPublicKey")
@RenameColumn(tableName = "ConfederationCeremony", fromColumnName = "openingJson", toColumnName = "basisJson")
class ConfederationSupergroupMigration : AutoMigrationSpec {
    override suspend fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL("DROP TABLE IF EXISTS `old_confederation_signing_session`")
        connection.execSQL("CREATE TEMP TABLE `old_confederation_signing_session` AS SELECT `sessionId` AS `id` FROM `ConfederationSigning`")
        val transport = "EXISTS (SELECT 1 FROM json_each(`tags`) AS `tag` WHERE " +
            "json_extract(`tag`.`value`, '$[0]') = 'frost_session' AND " +
            "json_extract(`tag`.`value`, '$[1]') IN (SELECT `id` FROM `old_confederation_signing_session`))"
        ForeignKeyCascade.dropWithDependents(connection, "GiftWrapPayload", transport)
        ForeignKeyCascade.dropWithDependents(connection, "MarmotInnerEvent", transport)
        connection.execSQL("DELETE FROM `ChatMessage` WHERE `frostSigningSessionId` IN (SELECT `id` FROM `old_confederation_signing_session`)")
        connection.execSQL("DELETE FROM `GroupSignedEvent` WHERE `frostSigningSessionId` IN (SELECT `id` FROM `old_confederation_signing_session`)")
        connection.execSQL("DELETE FROM `ConfederationSigning` WHERE `sessionId` IN (SELECT `id` FROM `old_confederation_signing_session`)")
        connection.execSQL("DELETE FROM `FrostSignerMessage` WHERE `sessionId` IN (SELECT `id` FROM `old_confederation_signing_session`)")
        connection.execSQL("DELETE FROM `FrostSigningItem` WHERE `sessionId` IN (SELECT `id` FROM `old_confederation_signing_session`)")
        connection.execSQL("DELETE FROM `FrostSigningSession` WHERE `id` IN (SELECT `id` FROM `old_confederation_signing_session`)")
        connection.execSQL("DROP TABLE `old_confederation_signing_session`")
        connection.execSQL("DELETE FROM ConfederationSigningMessage")
        connection.execSQL("DELETE FROM ConfederationSigningAttempt")
        connection.execSQL("DELETE FROM ConfederationMember")
        connection.execSQL("DELETE FROM Confederation")
        connection.execSQL("DELETE FROM ConfederationCeremonyMessage")
        connection.execSQL("DELETE FROM ConfederationCeremony")
        connection.execSQL("DELETE FROM ConfederationEvent WHERE kind IN (9430, 9431, 9432, 9433)")
        connection.execSQL("DELETE FROM ConfederationInvitee WHERE proposalId NOT IN (SELECT id FROM ConfederationEvent)")
        connection.execSQL("DELETE FROM ConfederationSigning")
    }
}
