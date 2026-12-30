package mobi.giza.compose.database.migrations

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Keys the ceremonies and sessions by the profile taking part, not by their wire id alone
 * (docs/two-profiles-in-one-group.md, D3).
 *
 * `DkgSession`, `FrostSigningSession`, `ShareRefreshSession`, `ShareRepairSession` and
 * `InboxKeyCeremony` have ids minted by a coordinator and carried on every message, the same
 * string for every participant. Two profiles on one phone are two participants, and keyed by the
 * id alone they shared one row: the second ran the protocol behind the first one's host key,
 * randomness, nonces and share. Each is now keyed `(id, userPublicKey)`, and their children --
 * the messages, items, share generations and rosters, the confederation signing, the refresh
 * confirmations and the FROST ledger -- gain the owner in their key and a composite foreign key.
 *
 * Not an `AutoMigration`: Room cannot change a primary key, and the children's new `NOT NULL`
 * column is read from their parent.
 *
 * ### Copy before dropping anything
 *
 * `DROP TABLE` fires `ON DELETE CASCADE`, and whether foreign keys are enforced around a
 * migration is not a thing to depend on in either direction. So, as Mantra's
 * `DkgSessionPerProfileMigration` did, every row is first copied into a backup made with
 * `CREATE TABLE ... AS SELECT`, which carries no constraint at all: by the time anything is
 * dropped, nothing a cascade can reach holds a row that is not also somewhere it cannot.
 * `SessionsPerProfileMigrationJvmTest` migrates a real v76 file through Room and checks foreign
 * keys afterwards.
 *
 * ### What the new column is filled with
 *
 * A child takes its parent's `userPublicKey`, which is unambiguous because of the flaw being
 * fixed: there was one parent row per id. A child whose parent is missing has no owner to take
 * and could not satisfy the new foreign key; the old one should have made it impossible, so it is
 * dropped rather than handed to somebody. Parents are copied as they are.
 *
 * Three are not plain children:
 * - `KeyShareMember` takes its owner from its `KeyShareGeneration`.
 * - `ShareRefreshConfirmation` has no foreign key. It takes its key's owner, or failing that its
 *   refresh's; one with neither belongs to no key this device holds.
 * - `FrostSigningSessionLedger` takes its session's owner, or `''` if the session is gone, so a
 *   ledger row that had already lost its session still diverges, as it did before. Its state
 *   digest is over (`sessionId`, `stateAuthMac`) and is unchanged by this.
 *
 * Sealed secrets are not reopened. Their AAD names the row by its wire id, as it did; the key
 * now tells two profiles' rows apart, and the AAD still stops a value moving to another session.
 */
val MIGRATION_76_77 = object : Migration(76, 77) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // 1. Every row, into tables that carry no constraint at all.
        connection.execSQL("CREATE TABLE `DkgSession_v76` AS SELECT * FROM `DkgSession`")
        connection.execSQL("CREATE TABLE `FrostSigningSession_v76` AS SELECT * FROM `FrostSigningSession`")
        connection.execSQL("CREATE TABLE `ShareRefreshSession_v76` AS SELECT * FROM `ShareRefreshSession`")
        connection.execSQL("CREATE TABLE `ShareRepairSession_v76` AS SELECT * FROM `ShareRepairSession`")
        connection.execSQL("CREATE TABLE `InboxKeyCeremony_v76` AS SELECT * FROM `InboxKeyCeremony`")
        connection.execSQL("CREATE TABLE `DkgParticipantMessage_v76` AS SELECT * FROM `DkgParticipantMessage`")
        connection.execSQL("CREATE TABLE `KeyShareGeneration_v76` AS SELECT * FROM `KeyShareGeneration`")
        connection.execSQL("CREATE TABLE `FrostSigningItem_v76` AS SELECT * FROM `FrostSigningItem`")
        connection.execSQL("CREATE TABLE `FrostSignerMessage_v76` AS SELECT * FROM `FrostSignerMessage`")
        connection.execSQL("CREATE TABLE `ConfederationSigning_v76` AS SELECT * FROM `ConfederationSigning`")
        connection.execSQL("CREATE TABLE `ShareRefreshMessage_v76` AS SELECT * FROM `ShareRefreshMessage`")
        connection.execSQL("CREATE TABLE `ShareRepairMessage_v76` AS SELECT * FROM `ShareRepairMessage`")
        connection.execSQL("CREATE TABLE `InboxKeyCeremonyMessage_v76` AS SELECT * FROM `InboxKeyCeremonyMessage`")
        connection.execSQL("CREATE TABLE `KeyShareMember_v76` AS SELECT * FROM `KeyShareMember`")
        connection.execSQL("CREATE TABLE `FrostSigningSessionLedger_v76` AS SELECT * FROM `FrostSigningSessionLedger`")
        connection.execSQL("CREATE TABLE `ShareRefreshConfirmation_v76` AS SELECT * FROM `ShareRefreshConfirmation`")

        // 2. Children before parents, though step 1 is what makes a cascade harmless.
        connection.execSQL("DROP TABLE `KeyShareMember`")
        connection.execSQL("DROP TABLE `KeyShareGeneration`")
        connection.execSQL("DROP TABLE `DkgParticipantMessage`")
        connection.execSQL("DROP TABLE `ConfederationSigning`")
        connection.execSQL("DROP TABLE `FrostSignerMessage`")
        connection.execSQL("DROP TABLE `FrostSigningItem`")
        connection.execSQL("DROP TABLE `FrostSigningSessionLedger`")
        connection.execSQL("DROP TABLE `ShareRefreshMessage`")
        connection.execSQL("DROP TABLE `ShareRefreshConfirmation`")
        connection.execSQL("DROP TABLE `ShareRepairMessage`")
        connection.execSQL("DROP TABLE `InboxKeyCeremonyMessage`")
        connection.execSQL("DROP TABLE `DkgSession`")
        connection.execSQL("DROP TABLE `FrostSigningSession`")
        connection.execSQL("DROP TABLE `ShareRefreshSession`")
        connection.execSQL("DROP TABLE `ShareRepairSession`")
        connection.execSQL("DROP TABLE `InboxKeyCeremony`")

        // 3. The new shapes, in the DDL Room generates for the entities, and the rows back.
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `DkgSession` (`id` TEXT NOT NULL, `chatRoomId` TEXT NOT NULL, " +
            "`coordinatorPublicKey` TEXT NOT NULL, `userPublicKey` TEXT NOT NULL, " +
            "`threshold` INTEGER NOT NULL, `participantCount` INTEGER NOT NULL, " +
            "`participantPublicKeys` TEXT, `subject` TEXT, `walletPolicy` TEXT, `stage` TEXT NOT NULL, " +
            "`hostPublicKey` TEXT NOT NULL, `round1Random` TEXT NOT NULL, " +
            "`round2AuxRandom` TEXT NOT NULL, `coordinatorRound1` TEXT, `certificate` TEXT, " +
            "`thresholdPublicKey` TEXT, `secretShare` TEXT, `publicShares` TEXT, `recoveryData` TEXT, " +
            "`failureReason` TEXT, `hostKeyApprovedAt` INTEGER, `round1ApprovedAt` INTEGER, " +
            "`round2ApprovedAt` INTEGER, `approvalRequestedThrough` TEXT, `parentChatRoomId` TEXT, " +
            "`origin` TEXT NOT NULL DEFAULT 'CEREMONY', `createdAt` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`id`, " +
            "`userPublicKey`), " +
            "FOREIGN KEY(`chatRoomId`) REFERENCES `ChatRoom`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_DkgSession_chatRoomId` ON `DkgSession` (`chatRoomId`)"
        )
        connection.execSQL(
            "INSERT INTO `DkgSession` (`id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, " +
            "`threshold`, `participantCount`, `participantPublicKeys`, `subject`, `walletPolicy`, " +
            "`stage`, `hostPublicKey`, `round1Random`, `round2AuxRandom`, `coordinatorRound1`, " +
            "`certificate`, `thresholdPublicKey`, `secretShare`, `publicShares`, `recoveryData`, " +
            "`failureReason`, `hostKeyApprovedAt`, `round1ApprovedAt`, `round2ApprovedAt`, " +
            "`approvalRequestedThrough`, `parentChatRoomId`, `origin`, `createdAt`, `updatedAt`, " +
            "`savedAt`) SELECT `id`, `chatRoomId`, `coordinatorPublicKey`, `userPublicKey`, " +
            "`threshold`, `participantCount`, `participantPublicKeys`, `subject`, `walletPolicy`, " +
            "`stage`, `hostPublicKey`, `round1Random`, `round2AuxRandom`, `coordinatorRound1`, " +
            "`certificate`, `thresholdPublicKey`, `secretShare`, `publicShares`, `recoveryData`, " +
            "`failureReason`, `hostKeyApprovedAt`, `round1ApprovedAt`, `round2ApprovedAt`, " +
            "`approvalRequestedThrough`, `parentChatRoomId`, `origin`, `createdAt`, `updatedAt`, " +
            "`savedAt` FROM `DkgSession_v76`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `FrostSigningSession` (`id` TEXT NOT NULL, " +
            "`chatRoomId` TEXT NOT NULL, `coordinatorPublicKey` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `dkgSessionId` TEXT NOT NULL, " +
            "`threshold` INTEGER NOT NULL, `participantCount` INTEGER NOT NULL, " +
            "`signerId` INTEGER NOT NULL, `derivationPath` TEXT, `generation` INTEGER, " +
            "`stage` TEXT NOT NULL, `signerIds` TEXT, `failureReason` TEXT, `signApprovedAt` INTEGER, " +
            "`signDeclinedAt` INTEGER, `approvalRequestedAt` INTEGER, `resentAt` INTEGER, " +
            "`subject` TEXT NOT NULL DEFAULT 'EVENTS', `ownPartialSignedAt` INTEGER, " +
            "`stateAuthMac` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "`savedAt` INTEGER NOT NULL, PRIMARY KEY(`id`, `userPublicKey`), " +
            "FOREIGN KEY(`chatRoomId`) REFERENCES `ChatRoom`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_FrostSigningSession_chatRoomId` ON `FrostSigningSession` (`chatRoomId`)"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_FrostSigningSession_dkgSessionId` ON `FrostSigningSession` (`dkgSessionId`)"
        )
        connection.execSQL(
            "INSERT INTO `FrostSigningSession` (`id`, `chatRoomId`, `coordinatorPublicKey`, " +
            "`userPublicKey`, `dkgSessionId`, `threshold`, `participantCount`, `signerId`, " +
            "`derivationPath`, `generation`, `stage`, `signerIds`, `failureReason`, `signApprovedAt`, " +
            "`signDeclinedAt`, `approvalRequestedAt`, `resentAt`, `subject`, `ownPartialSignedAt`, " +
            "`stateAuthMac`, `createdAt`, `updatedAt`, `savedAt`) SELECT `id`, `chatRoomId`, " +
            "`coordinatorPublicKey`, `userPublicKey`, `dkgSessionId`, `threshold`, `participantCount`, " +
            "`signerId`, `derivationPath`, `generation`, `stage`, `signerIds`, `failureReason`, " +
            "`signApprovedAt`, `signDeclinedAt`, `approvalRequestedAt`, `resentAt`, `subject`, " +
            "`ownPartialSignedAt`, `stateAuthMac`, `createdAt`, `updatedAt`, " +
            "`savedAt` FROM `FrostSigningSession_v76`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `ShareRefreshSession` (`id` TEXT NOT NULL, " +
            "`chatRoomId` TEXT NOT NULL, `dkgSessionId` TEXT NOT NULL, " +
            "`coordinatorPublicKey` TEXT NOT NULL, `userPublicKey` TEXT NOT NULL, " +
            "`baseGeneration` INTEGER NOT NULL, `recipientIds` TEXT NOT NULL, `withheld` TEXT, " +
            "`stage` TEXT NOT NULL, `round1Random` TEXT NOT NULL, `auxRandom` TEXT NOT NULL, " +
            "`dealApprovedAt` INTEGER, `confirmApprovedAt` INTEGER, `approvalRequestedThrough` TEXT, " +
            "`coordinatorRound1` TEXT, `certificate` TEXT, `failureReason` TEXT, " +
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`id`, `userPublicKey`), " +
            "FOREIGN KEY(`chatRoomId`) REFERENCES `ChatRoom`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ShareRefreshSession_chatRoomId` ON `ShareRefreshSession` (`chatRoomId`)"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ShareRefreshSession_dkgSessionId` ON `ShareRefreshSession` (`dkgSessionId`)"
        )
        connection.execSQL(
            "INSERT INTO `ShareRefreshSession` (`id`, `chatRoomId`, `dkgSessionId`, " +
            "`coordinatorPublicKey`, `userPublicKey`, `baseGeneration`, `recipientIds`, `withheld`, " +
            "`stage`, `round1Random`, `auxRandom`, `dealApprovedAt`, `confirmApprovedAt`, " +
            "`approvalRequestedThrough`, `coordinatorRound1`, `certificate`, `failureReason`, " +
            "`createdAt`, `updatedAt`, `savedAt`) SELECT `id`, `chatRoomId`, `dkgSessionId`, " +
            "`coordinatorPublicKey`, `userPublicKey`, `baseGeneration`, `recipientIds`, `withheld`, " +
            "`stage`, `round1Random`, `auxRandom`, `dealApprovedAt`, `confirmApprovedAt`, " +
            "`approvalRequestedThrough`, `coordinatorRound1`, `certificate`, `failureReason`, " +
            "`createdAt`, `updatedAt`, `savedAt` FROM `ShareRefreshSession_v76`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `ShareRepairSession` (`id` TEXT NOT NULL, " +
            "`chatRoomId` TEXT NOT NULL, `dkgSessionId` TEXT NOT NULL, `generation` INTEGER NOT NULL, " +
            "`targetId` INTEGER NOT NULL, `targetPublicKey` TEXT NOT NULL, " +
            "`targetHostPublicKey` TEXT NOT NULL, `helperIds` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `stage` TEXT NOT NULL, `sessionRandom` TEXT NOT NULL, " +
            "`helpApprovedAt` INTEGER, `approvalRequested` INTEGER NOT NULL, `failureReason` TEXT, " +
            "`nParticipants` INTEGER, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
            "`savedAt` INTEGER NOT NULL, PRIMARY KEY(`id`, `userPublicKey`), " +
            "FOREIGN KEY(`chatRoomId`) REFERENCES `ChatRoom`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ShareRepairSession_chatRoomId` ON `ShareRepairSession` (`chatRoomId`)"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_ShareRepairSession_dkgSessionId` ON `ShareRepairSession` (`dkgSessionId`)"
        )
        connection.execSQL(
            "INSERT INTO `ShareRepairSession` (`id`, `chatRoomId`, `dkgSessionId`, `generation`, " +
            "`targetId`, `targetPublicKey`, `targetHostPublicKey`, `helperIds`, `userPublicKey`, " +
            "`stage`, `sessionRandom`, `helpApprovedAt`, `approvalRequested`, `failureReason`, " +
            "`nParticipants`, `createdAt`, `updatedAt`, `savedAt`) SELECT `id`, `chatRoomId`, " +
            "`dkgSessionId`, `generation`, `targetId`, `targetPublicKey`, `targetHostPublicKey`, " +
            "`helperIds`, `userPublicKey`, `stage`, `sessionRandom`, `helpApprovedAt`, " +
            "`approvalRequested`, `failureReason`, `nParticipants`, `createdAt`, `updatedAt`, " +
            "`savedAt` FROM `ShareRepairSession_v76`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `InboxKeyCeremony` (`id` TEXT NOT NULL, " +
            "`chatRoomId` TEXT NOT NULL, `generation` INTEGER NOT NULL, " +
            "`coordinatorPublicKey` TEXT NOT NULL, `userPublicKey` TEXT NOT NULL, " +
            "`participantPublicKeys` TEXT NOT NULL, `stage` TEXT NOT NULL, `hostPublicKey` TEXT, " +
            "`round1Random` TEXT, `round2AuxRandom` TEXT, `announceRelays` TEXT, " +
            "`inboxPublicKey` TEXT, `failureReason` TEXT, `culprit` TEXT, " +
            "`lastMessageAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`, `userPublicKey`), " +
            "FOREIGN KEY(`chatRoomId`) REFERENCES `ChatRoom`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_InboxKeyCeremony_chatRoomId` ON `InboxKeyCeremony` (`chatRoomId`)"
        )
        connection.execSQL(
            "INSERT INTO `InboxKeyCeremony` (`id`, `chatRoomId`, `generation`, `coordinatorPublicKey`, " +
            "`userPublicKey`, `participantPublicKeys`, `stage`, `hostPublicKey`, `round1Random`, " +
            "`round2AuxRandom`, `announceRelays`, `inboxPublicKey`, `failureReason`, `culprit`, " +
            "`lastMessageAt`, `createdAt`, `updatedAt`) SELECT `id`, `chatRoomId`, `generation`, " +
            "`coordinatorPublicKey`, `userPublicKey`, `participantPublicKeys`, `stage`, " +
            "`hostPublicKey`, `round1Random`, `round2AuxRandom`, `announceRelays`, `inboxPublicKey`, " +
            "`failureReason`, `culprit`, `lastMessageAt`, `createdAt`, " +
            "`updatedAt` FROM `InboxKeyCeremony_v76`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `DkgParticipantMessage` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `participantPublicKey` TEXT NOT NULL, " +
            "`kind` INTEGER NOT NULL, `payload` TEXT NOT NULL, `keyPackageEventId` TEXT, " +
            "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, `userPublicKey`, " +
            "`participantPublicKey`, `kind`), FOREIGN KEY(`sessionId`, " +
            "`userPublicKey`) REFERENCES `DkgSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_DkgParticipantMessage_sessionId_userPublicKey` ON `DkgParticipantMessage` (`sessionId`, " +
            "`userPublicKey`)"
        )
        connection.execSQL(
            "INSERT INTO `DkgParticipantMessage` (`sessionId`, `userPublicKey`, " +
            "`participantPublicKey`, `kind`, `payload`, `keyPackageEventId`, " +
            "`createdAt`) SELECT `c`.`sessionId`, `p`.`userPublicKey`, `c`.`participantPublicKey`, " +
            "`c`.`kind`, `c`.`payload`, `c`.`keyPackageEventId`, " +
            "`c`.`createdAt` FROM `DkgParticipantMessage_v76` AS `c` JOIN `DkgSession` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `KeyShareGeneration` (`dkgSessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `generation` INTEGER NOT NULL, `secretShare` TEXT, " +
            "`publicShares` TEXT NOT NULL, `state` TEXT NOT NULL, `refreshSessionId` TEXT, " +
            "`recoveryData` TEXT, `activatedAt` INTEGER, `wipedAt` INTEGER, " +
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`dkgSessionId`, `userPublicKey`, `generation`), FOREIGN KEY(`dkgSessionId`, " +
            "`userPublicKey`) REFERENCES `DkgSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_KeyShareGeneration_dkgSessionId_userPublicKey` ON `KeyShareGeneration` (`dkgSessionId`, " +
            "`userPublicKey`)"
        )
        connection.execSQL(
            "INSERT INTO `KeyShareGeneration` (`dkgSessionId`, `userPublicKey`, `generation`, " +
            "`secretShare`, `publicShares`, `state`, `refreshSessionId`, `recoveryData`, " +
            "`activatedAt`, `wipedAt`, `createdAt`, `updatedAt`, `savedAt`) SELECT `c`.`dkgSessionId`, " +
            "`p`.`userPublicKey`, `c`.`generation`, `c`.`secretShare`, `c`.`publicShares`, " +
            "`c`.`state`, `c`.`refreshSessionId`, `c`.`recoveryData`, `c`.`activatedAt`, " +
            "`c`.`wipedAt`, `c`.`createdAt`, `c`.`updatedAt`, " +
            "`c`.`savedAt` FROM `KeyShareGeneration_v76` AS `c` JOIN `DkgSession` AS `p` ON `p`.`id` = `c`.`dkgSessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `FrostSigningItem` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `itemIndex` INTEGER NOT NULL, " +
            "`unsignedEventJson` TEXT NOT NULL, `eventId` TEXT NOT NULL, `nonceRandom` TEXT NOT NULL, " +
            "`aggregatedNonce` TEXT, `signature` TEXT, PRIMARY KEY(`sessionId`, `userPublicKey`, " +
            "`itemIndex`), FOREIGN KEY(`sessionId`, " +
            "`userPublicKey`) REFERENCES `FrostSigningSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_FrostSigningItem_sessionId_userPublicKey` ON `FrostSigningItem` (`sessionId`, " +
            "`userPublicKey`)"
        )
        connection.execSQL(
            "INSERT INTO `FrostSigningItem` (`sessionId`, `userPublicKey`, `itemIndex`, " +
            "`unsignedEventJson`, `eventId`, `nonceRandom`, `aggregatedNonce`, " +
            "`signature`) SELECT `c`.`sessionId`, `p`.`userPublicKey`, `c`.`itemIndex`, " +
            "`c`.`unsignedEventJson`, `c`.`eventId`, `c`.`nonceRandom`, `c`.`aggregatedNonce`, " +
            "`c`.`signature` FROM `FrostSigningItem_v76` AS `c` JOIN `FrostSigningSession` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `FrostSignerMessage` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `signerPublicKey` TEXT NOT NULL, `kind` INTEGER NOT NULL, " +
            "`payload` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, " +
            "`userPublicKey`, `signerPublicKey`, `kind`), FOREIGN KEY(`sessionId`, " +
            "`userPublicKey`) REFERENCES `FrostSigningSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_FrostSignerMessage_sessionId_userPublicKey` ON `FrostSignerMessage` (`sessionId`, " +
            "`userPublicKey`)"
        )
        connection.execSQL(
            "INSERT INTO `FrostSignerMessage` (`sessionId`, `userPublicKey`, `signerPublicKey`, " +
            "`kind`, `payload`, `createdAt`) SELECT `c`.`sessionId`, `p`.`userPublicKey`, " +
            "`c`.`signerPublicKey`, `c`.`kind`, `c`.`payload`, " +
            "`c`.`createdAt` FROM `FrostSignerMessage_v76` AS `c` JOIN `FrostSigningSession` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `ConfederationSigning` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `rumorJson` TEXT, `invitationJson` TEXT, `refusal` TEXT, " +
            "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, `userPublicKey`), " +
            "FOREIGN KEY(`sessionId`, `userPublicKey`) REFERENCES `FrostSigningSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "INSERT INTO `ConfederationSigning` (`sessionId`, `userPublicKey`, `rumorJson`, " +
            "`invitationJson`, `refusal`, `createdAt`) SELECT `c`.`sessionId`, `p`.`userPublicKey`, " +
            "`c`.`rumorJson`, `c`.`invitationJson`, `c`.`refusal`, " +
            "`c`.`createdAt` FROM `ConfederationSigning_v76` AS `c` JOIN `FrostSigningSession` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `ShareRefreshMessage` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `participantPublicKey` TEXT NOT NULL, " +
            "`kind` INTEGER NOT NULL, `payload` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, " +
            "`userPublicKey`, `participantPublicKey`, `kind`), FOREIGN KEY(`sessionId`, " +
            "`userPublicKey`) REFERENCES `ShareRefreshSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "INSERT INTO `ShareRefreshMessage` (`sessionId`, `userPublicKey`, `participantPublicKey`, " +
            "`kind`, `payload`, `createdAt`, `updatedAt`, `savedAt`) SELECT `c`.`sessionId`, " +
            "`p`.`userPublicKey`, `c`.`participantPublicKey`, `c`.`kind`, `c`.`payload`, " +
            "`c`.`createdAt`, `c`.`updatedAt`, " +
            "`c`.`savedAt` FROM `ShareRefreshMessage_v76` AS `c` JOIN `ShareRefreshSession` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `ShareRepairMessage` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `senderPublicKey` TEXT NOT NULL, `kind` INTEGER NOT NULL, " +
            "`recipientPublicKey` TEXT NOT NULL, `payload` TEXT NOT NULL, " +
            "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`sessionId`, `userPublicKey`, `senderPublicKey`, `kind`, " +
            "`recipientPublicKey`), FOREIGN KEY(`sessionId`, " +
            "`userPublicKey`) REFERENCES `ShareRepairSession`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "INSERT INTO `ShareRepairMessage` (`sessionId`, `userPublicKey`, `senderPublicKey`, " +
            "`kind`, `recipientPublicKey`, `payload`, `createdAt`, `updatedAt`, " +
            "`savedAt`) SELECT `c`.`sessionId`, `p`.`userPublicKey`, `c`.`senderPublicKey`, " +
            "`c`.`kind`, `c`.`recipientPublicKey`, `c`.`payload`, `c`.`createdAt`, `c`.`updatedAt`, " +
            "`c`.`savedAt` FROM `ShareRepairMessage_v76` AS `c` JOIN `ShareRepairSession` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `InboxKeyCeremonyMessage` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `senderPublicKey` TEXT NOT NULL, `kind` INTEGER NOT NULL, " +
            "`payload` TEXT NOT NULL, `receivedAt` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, " +
            "`userPublicKey`, `senderPublicKey`, `kind`), FOREIGN KEY(`sessionId`, " +
            "`userPublicKey`) REFERENCES `InboxKeyCeremony`(`id`, " +
            "`userPublicKey`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "INSERT INTO `InboxKeyCeremonyMessage` (`sessionId`, `userPublicKey`, `senderPublicKey`, " +
            "`kind`, `payload`, `receivedAt`) SELECT `c`.`sessionId`, `p`.`userPublicKey`, " +
            "`c`.`senderPublicKey`, `c`.`kind`, `c`.`payload`, " +
            "`c`.`receivedAt` FROM `InboxKeyCeremonyMessage_v76` AS `c` JOIN `InboxKeyCeremony` AS `p` ON `p`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `KeyShareMember` (`dkgSessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `generation` INTEGER NOT NULL, " +
            "`participantId` INTEGER NOT NULL, `memberPublicKey` TEXT NOT NULL, " +
            "`hostPublicKey` TEXT NOT NULL, `standing` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, `savedAt` INTEGER NOT NULL, PRIMARY KEY(`dkgSessionId`, " +
            "`userPublicKey`, `generation`, `participantId`), FOREIGN KEY(`dkgSessionId`, " +
            "`userPublicKey`, `generation`) REFERENCES `KeyShareGeneration`(`dkgSessionId`, " +
            "`userPublicKey`, `generation`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_KeyShareMember_dkgSessionId_userPublicKey_generation` ON `KeyShareMember` (`dkgSessionId`, " +
            "`userPublicKey`, `generation`)"
        )
        connection.execSQL(
            "INSERT INTO `KeyShareMember` (`dkgSessionId`, `userPublicKey`, `generation`, " +
            "`participantId`, `memberPublicKey`, `hostPublicKey`, `standing`, `createdAt`, " +
            "`updatedAt`, `savedAt`) SELECT `c`.`dkgSessionId`, `g`.`userPublicKey`, `c`.`generation`, " +
            "`c`.`participantId`, `c`.`memberPublicKey`, `c`.`hostPublicKey`, `c`.`standing`, " +
            "`c`.`createdAt`, `c`.`updatedAt`, " +
            "`c`.`savedAt` FROM `KeyShareMember_v76` AS `c` JOIN `KeyShareGeneration` AS `g` ON `g`.`dkgSessionId` = `c`.`dkgSessionId` AND `g`.`generation` = `c`.`generation`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `FrostSigningSessionLedger` (`sessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `stateAuthMac` TEXT NOT NULL, PRIMARY KEY(`sessionId`, " +
            "`userPublicKey`))"
        )
        connection.execSQL(
            "INSERT INTO `FrostSigningSessionLedger` (`sessionId`, `userPublicKey`, " +
            "`stateAuthMac`) SELECT `c`.`sessionId`, COALESCE(`s`.`userPublicKey`, ''), " +
            "`c`.`stateAuthMac` FROM `FrostSigningSessionLedger_v76` AS `c` LEFT JOIN `FrostSigningSession` AS `s` ON `s`.`id` = `c`.`sessionId`"
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `ShareRefreshConfirmation` (`dkgSessionId` TEXT NOT NULL, " +
            "`userPublicKey` TEXT NOT NULL, `baseGeneration` INTEGER NOT NULL, " +
            "`refreshSessionId` TEXT NOT NULL, `confirmedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`dkgSessionId`, `userPublicKey`, `baseGeneration`))"
        )
        connection.execSQL(
            "INSERT INTO `ShareRefreshConfirmation` (`dkgSessionId`, `userPublicKey`, " +
            "`baseGeneration`, `refreshSessionId`, `confirmedAt`) SELECT `o`.`dkgSessionId`, " +
            "`o`.`owner`, `o`.`baseGeneration`, `o`.`refreshSessionId`, " +
            "`o`.`confirmedAt` FROM (SELECT `c`.`dkgSessionId`, `c`.`baseGeneration`, " +
            "`c`.`refreshSessionId`, `c`.`confirmedAt`, " +
            "COALESCE((SELECT `k`.`userPublicKey` FROM `DkgSession` AS `k` WHERE `k`.`id` = `c`.`dkgSessionId`), " +
            "(SELECT `r`.`userPublicKey` FROM `ShareRefreshSession` AS `r` WHERE `r`.`id` = `c`.`refreshSessionId`)) AS `owner` FROM `ShareRefreshConfirmation_v76` AS `c`) AS `o` WHERE `o`.`owner` IS NOT NULL"
        )

        // 4.
        connection.execSQL("DROP TABLE `DkgSession_v76`")
        connection.execSQL("DROP TABLE `FrostSigningSession_v76`")
        connection.execSQL("DROP TABLE `ShareRefreshSession_v76`")
        connection.execSQL("DROP TABLE `ShareRepairSession_v76`")
        connection.execSQL("DROP TABLE `InboxKeyCeremony_v76`")
        connection.execSQL("DROP TABLE `DkgParticipantMessage_v76`")
        connection.execSQL("DROP TABLE `KeyShareGeneration_v76`")
        connection.execSQL("DROP TABLE `FrostSigningItem_v76`")
        connection.execSQL("DROP TABLE `FrostSignerMessage_v76`")
        connection.execSQL("DROP TABLE `ConfederationSigning_v76`")
        connection.execSQL("DROP TABLE `ShareRefreshMessage_v76`")
        connection.execSQL("DROP TABLE `ShareRepairMessage_v76`")
        connection.execSQL("DROP TABLE `InboxKeyCeremonyMessage_v76`")
        connection.execSQL("DROP TABLE `KeyShareMember_v76`")
        connection.execSQL("DROP TABLE `FrostSigningSessionLedger_v76`")
        connection.execSQL("DROP TABLE `ShareRefreshConfirmation_v76`")
    }
}
