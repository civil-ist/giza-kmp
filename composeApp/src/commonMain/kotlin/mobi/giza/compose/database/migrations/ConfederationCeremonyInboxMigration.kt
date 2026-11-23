package mobi.giza.compose.database.migrations

import androidx.room3.migration.AutoMigrationSpec

/**
 * v54: the confederation's key ceremony stops needing its NIP-17 room
 * (docs/confederation-dkg-inboxes.md).
 *
 * Phase 2 adds only shapes Room migrates itself: the `ConfederationCeremonyHeard` table, and
 * `ConfederationCarry.scope`, whose default makes every row already there a signing's, which every
 * one of them is. The spec exists from the start so Phases 5 and 7, which drop the ceremony's room
 * column and the rooms themselves, fold into this version rather than adding two more.
 */
class ConfederationCeremonyInboxMigration : AutoMigrationSpec
