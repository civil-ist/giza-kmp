package mobi.giza.compose.database

import androidx.room3.ColumnTypeConverters
import androidx.room3.AutoMigration
import mobi.giza.compose.database.migrations.ConfederationRoomRemovalMigration
import mobi.giza.compose.database.migrations.ConfederationCeremonyInboxMigration
import mobi.giza.compose.database.migrations.ConfederationSupergroupMigration
import androidx.room3.ConstructedBy
import androidx.room3.Database
import androidx.room3.RoomDatabase
import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.converters.GizaConverters
import mobi.giza.compose.database.crypto.DatabaseSecretCipherHolder
import mobi.giza.compose.database.crypto.EncryptedChatRoomDao
import mobi.giza.compose.database.crypto.EncryptedConfederationCeremonyDao
import mobi.giza.compose.database.crypto.EncryptedDkgSessionDao
import mobi.giza.compose.database.crypto.EncryptedFrostSigningSessionDao
import mobi.giza.compose.database.crypto.EncryptedGovernanceProposalDao
import mobi.giza.compose.database.crypto.EncryptedGroupDmDao
import mobi.giza.compose.database.crypto.EncryptedInboxKeyDao
import mobi.giza.compose.database.crypto.EncryptedKeyShareDao
import mobi.giza.compose.database.crypto.EncryptedMarmotCommitResultDao
import mobi.giza.compose.database.crypto.EncryptedMarmotDeviceGroupBlobDao
import mobi.giza.compose.database.crypto.EncryptedMarmotDeviceGroupRetainedEpochDao
import mobi.giza.compose.database.crypto.EncryptedMarmotDeviceGroupStateDao
import mobi.giza.compose.database.crypto.EncryptedMarmotKeyPackageBundleDao
import mobi.giza.compose.database.crypto.EncryptedMarmotPublishObligationDao
import mobi.giza.compose.database.crypto.EncryptedMarmotRetainedEpochSecretDao
import mobi.giza.compose.database.crypto.EncryptedMarmotSenderRatchetDao
import mobi.giza.compose.database.crypto.EncryptedShareRefreshDao
import mobi.giza.compose.database.crypto.EncryptedShareRepairDao
import mobi.giza.compose.database.dao.BroadcastNostrEventReceiptDao
import mobi.giza.compose.database.dao.ConfederationCeremonyDao
import mobi.giza.compose.database.dao.ConfederationDao
import mobi.giza.compose.database.dao.DeliveryReceiptDao
import mobi.giza.compose.database.dao.DisappearingDao
import mobi.giza.compose.database.dao.BroadcastNostrEventRequestDao
import mobi.giza.compose.database.dao.ChatMessageBroadcastNostrEventReceiptRelationDao
import mobi.giza.compose.database.dao.ChatMessageRecipientDao
import mobi.giza.compose.database.dao.ChatMessageBroadcastNostrEventRequestRelationDao
import mobi.giza.compose.database.dao.ChatMessageDao
import mobi.giza.compose.database.dao.ChatMessageNostrEventRelationDao
import mobi.giza.compose.database.dao.ChatAttachmentDao
import mobi.giza.compose.database.dao.MediaCleanupDao
import mobi.giza.compose.database.dao.TorrentCleanupDao
import mobi.giza.compose.database.dao.ChatReactionDao
import mobi.giza.compose.database.dao.ChatRoomDao
import mobi.giza.compose.database.dao.ConnectionDao
import mobi.giza.compose.database.dao.DatabaseStateEpochDao
import mobi.giza.compose.database.dao.DkgSessionDao
import mobi.giza.compose.database.dao.FrostSigningSessionDao
import mobi.giza.compose.database.dao.FrostSigningSessionLedgerDao
import mobi.giza.compose.database.dao.GiftWrapMessageDao
import mobi.giza.compose.database.dao.GiftWrapPayloadDao
import mobi.giza.compose.database.dao.GiftWrapSealDao
import mobi.giza.compose.database.dao.GroupDmDao
import mobi.giza.compose.database.dao.GroupDmScrubJobDao
import mobi.giza.compose.database.dao.GroupKeyStateDao
import mobi.giza.compose.database.dao.GroupSignedEventDao
import mobi.giza.compose.database.dao.GroupInboxDao
import mobi.giza.compose.database.dao.NotificationDao
import mobi.giza.compose.database.migrations.ReadMarkMigrationSpec
import mobi.giza.compose.database.migrations.MarmotGroupNameMigrationSpec
import mobi.giza.compose.database.dao.InboxKeyDao
import mobi.giza.compose.database.dao.InReplyToRelationDao
import mobi.giza.compose.database.dao.KeyShareDao
import mobi.giza.compose.database.dao.ShareRefreshDao
import mobi.giza.compose.database.dao.ShareRepairDao
import mobi.giza.compose.database.dao.StoredSecretDao
import mobi.giza.compose.database.dao.GovernanceProposalDao
import mobi.giza.compose.database.dao.MarmotCommitResultDao
import mobi.giza.compose.database.dao.MarmotOutboundDao
import mobi.giza.compose.database.dao.MarmotGroupEventDao
import mobi.giza.compose.database.dao.MarmotInnerEventDao
import mobi.giza.compose.database.dao.MarmotKeyPackageBundleDao
import mobi.giza.compose.database.dao.MarmotRoutingDao
import mobi.giza.compose.database.dao.MarmotPublishObligationDao
import mobi.giza.compose.database.dao.MarmotKeyPackageDao
import mobi.giza.compose.database.dao.MarmotRetainedEpochSecretDao
import mobi.giza.compose.database.dao.MarmotDeviceGroupBlobDao
import mobi.giza.compose.database.dao.MarmotDeviceGroupRetainedEpochDao
import mobi.giza.compose.database.dao.MarmotDeviceGroupStateDao
import mobi.giza.compose.database.dao.MarmotSenderRatchetDao
import mobi.giza.compose.database.dao.MentionDao
import mobi.giza.compose.database.dao.NegentropySynchronizeRequestDao
import mobi.giza.compose.database.dao.NegentropySynchronizeResultDao
import mobi.giza.compose.database.dao.NostrDao
import mobi.giza.compose.database.dao.NostrEventDao
import mobi.giza.compose.database.dao.NostrEventRelayDao
import mobi.giza.compose.database.dao.NostrNip17Dao
import mobi.giza.compose.database.dao.ParticipantDao
import mobi.giza.compose.database.dao.PostDao
import mobi.giza.compose.database.dao.ProfileDao
import mobi.giza.compose.database.dao.QuotedRelationDao
import mobi.giza.compose.database.dao.ReactionDao
import mobi.giza.compose.database.dao.RecentSearchDao
import mobi.giza.compose.database.dao.RelayDao
import mobi.giza.compose.database.dao.RepostedRelationDao
import mobi.giza.compose.database.dao.SynchronizeNostrEventRequestDao
import mobi.giza.compose.database.dao.SynchronizeNostrEventResultDao
import mobi.giza.compose.database.dao.UnsignedNostrEventDao
import mobi.giza.compose.database.dao.ZapDao
import mobi.giza.compose.database.model.BroadcastNostrEventReceipt
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatLinkPreview
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.CallPreferences
import mobi.giza.compose.database.model.ChatPreferences
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventReceiptRelation
import mobi.giza.compose.database.model.ChatMessageRecipient
import mobi.giza.compose.database.migrations.DeliveryRecipientsMigrationSpec
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatMessageNostrEventRelation
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.MediaCleanup
import mobi.giza.compose.database.model.TorrentCleanup
import mobi.giza.compose.database.model.ChatReaction
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.DeliveryReceiptAsk
import mobi.giza.compose.database.model.DeliveryReceiptOwed
import mobi.giza.compose.database.model.DeliveryReceiptSetting
import mobi.giza.compose.database.model.DisappearingSetting
import mobi.giza.compose.database.model.ExpiredGiftWrap
import mobi.giza.compose.database.model.GroupConversationKey
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.GroupDmScrubJob
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.GroupEcdhPartial
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationMember
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningHeard
import mobi.giza.compose.database.model.ConfederationCeremonyHeard
import mobi.giza.compose.database.model.ConfederationCarry
import mobi.giza.compose.database.model.ConfederationSigningMessage
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.ConfederationInvitee
import mobi.giza.compose.database.model.ConfederationSigning
import mobi.giza.compose.database.model.Connection
import mobi.giza.compose.database.model.DatabaseStateEpoch
import mobi.giza.compose.database.model.FrostSigningSessionLedger
import mobi.giza.compose.database.model.GiftWrapMessage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GiftWrapSeal
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupKeyStateParent
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.LegacyImportRecord
import mobi.giza.compose.database.model.ShareRefreshConfirmation
import mobi.giza.compose.database.model.ShareRefreshMessage
import mobi.giza.compose.database.model.ShareRefreshSession
import mobi.giza.compose.database.model.ShareRepairMessage
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.StoredSecretRecoveryAnswer
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.InReplyToRelation
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.MarmotDeviceGroupBlob
import mobi.giza.compose.database.model.MarmotDeviceGroupRetainedEpoch
import mobi.giza.compose.database.model.MarmotDeviceGroupState
import mobi.giza.compose.database.model.MarmotPublishObligation
import mobi.giza.compose.database.model.MarmotOutboundGate
import mobi.giza.compose.managers.MarmotEngine
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotSenderRatchet
import mobi.giza.compose.database.model.Mention
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.NegentropySynchronizeResult
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.NostrEventRelay
import mobi.giza.compose.database.model.NotificationLedger
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Post
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.QuotedRelation
import mobi.giza.compose.database.model.Reaction
import mobi.giza.compose.database.model.RecentSearch
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GroupInboxMessage
import mobi.giza.compose.database.model.GroupInboxPublication
import mobi.giza.compose.database.model.GroupInboxWrap
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.InboxKeyCeremonyMessage
import mobi.giza.compose.database.model.InboxSigning
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.Relay
import mobi.giza.compose.database.model.RepostedRelation
import mobi.giza.compose.database.model.SynchronizeNostrEventRequest
import mobi.giza.compose.database.model.SynchronizeNostrEventResult
import mobi.giza.compose.database.model.UnsignedNostrEvent
import mobi.giza.compose.database.model.Zap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.migrations.MarmotGroupBareNameMigrationSpec

val GENESIS_AT = Instant.fromEpochMilliseconds(1231006505000L)

/** Raised when a preview-bearing broadcast is revoked right before the socket send handoff. */
internal class LinkPreviewRevokedException(eventId: HexKey) : Exception("Link previews disabled for $eventId")

/** In-flight receipt publishers whose author can still revoke them before the relay handoff. */
internal class DeliveryReceiptDispatchRegistry {
    private data class Dispatch(val sender: HexKey, val job: Job)

    private val mutex = Mutex()
    private val dispatches = mutableMapOf<HexKey, MutableSet<Dispatch>>()

    suspend fun register(
        eventId: HexKey,
        sender: HexKey,
        job: Job,
        isEnabled: suspend () -> Boolean,
    ): Boolean = mutex.withLock {
        if (!isEnabled()) return@withLock false
        dispatches.getOrPut(eventId) { mutableSetOf() }.add(Dispatch(sender, job))
        true
    }

    suspend fun unregister(eventId: HexKey, job: Job) {
        mutex.withLock {
            dispatches[eventId]?.removeAll { it.job == job }
            if (dispatches[eventId]?.isEmpty() == true) dispatches.remove(eventId)
        }
    }

    suspend fun cancelForSender(sender: HexKey) {
        mutex.withLock {
            val cancelled = dispatches.values.flatMap { rows -> rows.filter { it.sender == sender } }
            dispatches.values.forEach { rows -> rows.removeAll { it.sender == sender } }
            dispatches.entries.removeAll { it.value.isEmpty() }
            cancelled.forEach { it.job.cancel() }
        }
    }
}

/**
 * Serializes link-preview opt-out transitions against both publisher registration and the final
 * socket `sendEVENT` handoff so an opt-out cannot complete while a revoked preview-bearing event
 * is still able to enter the socket write boundary.
 *
 * Lock discipline: [mutex] is NEVER held across DB writes (`persistOptOut`) or socket I/O (`send`).
 * [settingsTransitionMutex] serializes concurrent enable/disable toggles without blocking publishers.
 */
internal class LinkPreviewDispatchRegistry {
    private data class Dispatch(val sender: HexKey, val job: Job)
    private data class InFlightHandoff(val job: Job, val done: CompletableDeferred<Unit>)

    private val settingsTransitionMutex = Mutex()
    private val mutex = Mutex()
    private val dispatches = mutableMapOf<HexKey, MutableSet<Dispatch>>()
    private val revokingSenders = mutableMapOf<HexKey, Int>()
    private val activeHandoffs = mutableMapOf<HexKey, MutableSet<InFlightHandoff>>()
    internal var onOptOutAwaitingHandoffsForTest: (() -> Unit)? = null

    suspend fun <T> withSettingsTransition(block: suspend () -> T): T =
        settingsTransitionMutex.withLock { block() }

    suspend fun register(
        eventId: HexKey,
        sender: HexKey,
        job: Job,
        isEnabled: suspend () -> Boolean,
    ): Boolean = mutex.withLock {
        if ((revokingSenders[sender] ?: 0) > 0 || !isEnabled()) return@withLock false
        dispatches.getOrPut(eventId) { mutableSetOf() }.add(Dispatch(sender, job))
        true
    }

    suspend fun unregister(eventId: HexKey, job: Job) {
        mutex.withLock {
            dispatches[eventId]?.removeAll { it.job == job }
            if (dispatches[eventId]?.isEmpty() == true) dispatches.remove(eventId)
        }
    }

    suspend fun guardSocketSend(
        eventId: HexKey,
        sender: HexKey,
        job: Job,
        isEnabled: suspend () -> Boolean,
        send: suspend () -> Unit,
    ) {
        val handoff = InFlightHandoff(job, CompletableDeferred())
        val allowed = mutex.withLock {
            currentCoroutineContext().ensureActive()
            if ((revokingSenders[sender] ?: 0) > 0 || !isEnabled()) {
                false
            } else {
                activeHandoffs.getOrPut(sender) { mutableSetOf() }.add(handoff)
                true
            }
        }
        if (!allowed) {
            throw LinkPreviewRevokedException(eventId)
        }
        try {
            currentCoroutineContext().ensureActive()
            send()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    activeHandoffs[sender]?.remove(handoff)
                    if (activeHandoffs[sender]?.isEmpty() == true) {
                        activeHandoffs.remove(sender)
                    }
                }
                handoff.done.complete(Unit)
            }
        }
    }

    suspend fun runOptOut(
        sender: HexKey,
        persistOptOut: suspend () -> Unit,
    ) {
        val jobsToCancel = mutableListOf<Job>()
        val handoffsToAwait = mutableListOf<CompletableDeferred<Unit>>()
        mutex.withLock {
            revokingSenders[sender] = (revokingSenders[sender] ?: 0) + 1
            val cancelled = dispatches.values.flatMap { rows -> rows.filter { it.sender == sender } }
            dispatches.values.forEach { rows -> rows.removeAll { it.sender == sender } }
            dispatches.entries.removeAll { it.value.isEmpty() }
            cancelled.forEach { jobsToCancel.add(it.job) }
            activeHandoffs[sender]?.forEach { handoff ->
                jobsToCancel.add(handoff.job)
                handoffsToAwait.add(handoff.done)
            }
        }
        try {
            jobsToCancel.distinct().forEach { it.cancel() }
            if (handoffsToAwait.isNotEmpty()) {
                onOptOutAwaitingHandoffsForTest?.invoke()
            }
            handoffsToAwait.forEach { it.await() }
            persistOptOut()
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    val remaining = (revokingSenders[sender] ?: 1) - 1
                    if (remaining <= 0) {
                        revokingSenders.remove(sender)
                    } else {
                        revokingSenders[sender] = remaining
                    }
                }
            }
        }
    }
}

@Database(
    entities = [
        BroadcastNostrEventReceipt::class,
        BroadcastNostrEventRequest::class,
        Connection::class,
        ChatLinkPreview::class,
        ChatMessage::class,
        CallPreferences::class,
        ChatPreferences::class,
        ChatMessageBroadcastNostrEventRequestRelation::class,
        ChatMessageBroadcastNostrEventReceiptRelation::class,
        ChatMessageRecipient::class,
        ChatMessageNostrEventRelation::class,
        ChatAttachment::class,
        MediaCleanup::class,
        TorrentCleanup::class,
        ChatReaction::class,
        ChatRoom::class,
        Confederation::class,
        DeliveryReceiptAsk::class,
        DeliveryReceiptOwed::class,
        DeliveryReceiptSetting::class,
        DisappearingSetting::class,
        ExpiredGiftWrap::class,
        ConfederationCeremony::class,
        ConfederationMember::class,
        ConfederationSigningAttempt::class,
        ConfederationSigningHeard::class,
        ConfederationCarry::class,
        ConfederationCeremonyHeard::class,
        ConfederationSigningMessage::class,
        ConfederationCeremonyMessage::class,
        ConfederationEvent::class,
        ConfederationInvitee::class,
        ConfederationSigning::class,
        DatabaseStateEpoch::class,
        DkgParticipantMessage::class,
        DkgSession::class,
        FrostSignerMessage::class,
        FrostSigningItem::class,
        FrostSigningSession::class,
        FrostSigningSessionLedger::class,
        GiftWrapMessage::class,
        GiftWrapSeal::class,
        GiftWrapPayload::class,
        GroupConversationKey::class,
        GroupDmMessage::class,
        GroupDmOutbound::class,
        GroupDmScrubJob::class,
        GroupDmWrap::class,
        GroupEcdhPartial::class,
        GroupEcdhRound::class,
        GroupInboxMessage::class,
        GroupInboxPublication::class,
        GroupInboxWrap::class,
        GroupKeyState::class,
        GroupKeyStateParent::class,
        GroupSignedEvent::class,
        InboxKey::class,
        InboxKeyCeremony::class,
        InboxKeyCeremonyMessage::class,
        InboxSigning::class,
        KeyShareGeneration::class,
        KeyShareMember::class,
        LegacyImportRecord::class,
        mobi.giza.compose.database.model.MeshBroadcast::class,
        mobi.giza.compose.database.model.MeshConversation::class,
        mobi.giza.compose.database.model.MeshConversationMessage::class,
        mobi.giza.compose.database.model.MeshHandoff::class,
        mobi.giza.compose.database.model.MeshPreferences::class,
        mobi.giza.compose.database.model.NostrEventArrival::class,
        ShareRefreshConfirmation::class,
        ShareRefreshMessage::class,
        ShareRefreshSession::class,
        ShareRepairMessage::class,
        ShareRepairSession::class,
        StoredSecret::class,
        StoredSecretHolder::class,
        StoredSecretRecovery::class,
        StoredSecretRecoveryAnswer::class,
        GovernanceProposal::class,
        InReplyToRelation::class,
        MarmotCommitResult::class,
        MarmotGroupEvent::class,
        MarmotInnerEvent::class,
        MarmotKeyPackage::class,
        MarmotKeyPackageBundle::class,
        MarmotRouting::class,
        MarmotDeviceGroupBlob::class,
        MarmotDeviceGroupRetainedEpoch::class,
        MarmotDeviceGroupState::class,
        MarmotPublishObligation::class,
        MarmotOutboundGate::class,
        MarmotRetainedEpochSecret::class,
        MarmotSenderRatchet::class,
        Mention::class,
        NegentropySynchronizeRequest::class,
        NegentropySynchronizeResult::class,
        NostrEvent::class,
        NostrEventRelay::class,
        NotificationLedger::class,
        Participant::class,
        Post::class,
        Profile::class,
        QuotedRelation::class,
        Reaction::class,
        RecentSearch::class,
        Relay::class,
        RepostedRelation::class,
        SynchronizeNostrEventRequest::class,
        SynchronizeNostrEventResult::class,
        UnsignedNostrEvent::class,
        Zap::class
    ],
    version = 79,
    autoMigrations = [
        // v2 only adds the DkgSession/DkgParticipantMessage tables, so Room can
        // generate the migration itself — nothing existing changes shape.
        AutoMigration(from = 1, to = 2),
        // v3 adds the three nullable approval timestamps to DkgSession. Nullable
        // additions need no default and drop no data, so Room generates this one
        // too. Rituals already in flight come back with all three null, which reads
        // as "not approved yet" and simply asks the member for each step.
        AutoMigration(from = 2, to = 3),
        // v4 changes no schema at all -- it rewrites `dkgApprovalNeeded` chat rows
        // into one type per ritual step. Data, not shape, so it is a manual
        // migration passed to the builder rather than an entry here. See
        // MIGRATION_3_4.
        //
        // v5 adds the nullable MarmotInnerEvent.payloadEventId, which names the
        // nip30303 event a SubmissionEvent rumor carries. Rumors queued before
        // this come back null, which reads as "not a submission" -- correct,
        // since none of them were.
        AutoMigration(from = 4, to = 5),
        // v6 adds the FrostSigningSession/FrostSignerMessage tables and the
        // nullable DkgSession.publicShares. New tables and a nullable column are
        // both shapes Room can migrate itself. A ceremony that completed before
        // this reads back null, and signing falls back to not cross-checking
        // shares rather than refusing to run.
        AutoMigration(from = 5, to = 6),
        // v7 adds the GroupKeyState table, which records what shared key a room
        // signs with instead of leaving it to be rederived. A new table is a
        // shape Room migrates itself. Rooms created before this have no row and
        // fall back to the rederivation scan in FrostSigningManager.completedKey,
        // which is why that scan stays.
        AutoMigration(from = 6, to = 7),
        // v8 adds a nullable direct message recipient to MarmotInnerEvent and
        // ChatMessage. Nullable additions need no default and drop no data, so Room
        // generates this one. Rows written before it come back null, which reads as
        // "not a direct message" -- the only answer that is true of all of them.
        AutoMigration(from = 7, to = 8),
        // v9 adds the nullable FrostSigningSession.derivationPath, which says
        // what key off the ceremony's the session signs as. Sessions started
        // before it read back null, meaning the untweaked threshold key -- which
        // is what they were signing as, so one caught mid-flight finishes the way
        // it began rather than switching keys between two of its own rounds.
        AutoMigration(from = 8, to = 9),
        // v10 moves FrostSigningSession's five per-event columns onto the new
        // FrostSigningItem table, so one session can sign a batch. It copies
        // before it drops, which no AutoMigration can express -- see
        // MIGRATION_9_10, and the note there on why an in-flight session losing
        // its nonce seed would be worse than losing the session.
        //
        // v11 adds the nullable ChatMessage.frostSigningSessionId, which says
        // which signing session a transcript line is about. Lines written before
        // it read back null and are read by the clock, the way they always were:
        // a room that could only propose one thing at a time cannot have written
        // two sessions' lines into the same stretch of transcript.
        AutoMigration(from = 10, to = 11),
        // v12 adds the nullable ChatRoom.archiveRequestedAt -- renamed to
        // chronicleRequestedAt in v14 -- which stops a device with no signed work
        // in a room asking the group for its history on every launch while an
        // answer is in flight. Rooms written before it read back null, meaning
        // "never asked" -- true of all of them, and harmless: the request only
        // goes out for a room that holds no signed work, and a room that holds
        // some will not ask.
        AutoMigration(from = 11, to = 12),
        // v13 adds the GroupSignedEvent table and the nullable
        // `groupSignedEventId` on every row a signed event turns into. A new
        // table and nullable additions are both shapes Room migrates itself.
        // Rows written before it read back null, meaning "this device does not
        // hold the event behind this row" -- true of all of them, since nothing
        // kept it. They are not backfilled: the events are gone, and inventing
        // an id for one would point a row at a signature nobody can produce.
        AutoMigration(from = 12, to = 13),
        // v14 changes one column name and three stored strings, all of which say
        // "archive" about the group's signed record. The word was wanted back for
        // the ordinary thing a user does to a chat, and a column called
        // `archiveRequestedAt` sitting on ChatRoom is exactly where the two
        // meanings would have met. Room can rename a column and cannot rewrite the
        // rows in the same breath, so this is a manual migration passed to the
        // builder rather than an entry here. See MIGRATION_13_14.
        //
        // v15 adds the nullable ChatRoom.joinedGroupAt, which says when this
        // device became a member and so which of the group's messages were never
        // its to read. Adding a nullable column is a shape Room migrates itself;
        // deleting the placeholder chat lines already written for those messages
        // is not, and a member who joined a busy room is looking at a screenful of
        // them. Manual for that half, so it too is passed to the builder rather
        // than listed here. See MIGRATION_14_15.
        //
        // v16 adds an index on ChatMessage.chatRoomId. No column changes and no
        // rows move -- the chat list now looks up each room's newest line, and
        // without the index that lookup reads every message on the device. Room
        // creates an index on its own.
        AutoMigration(from = 15, to = 16),
        // v17 adds four nullable columns for subgroups -- a group made by
        // another group, which certifies it with its own quorum. See
        // docs/subgroups.md.
        //
        // GroupKeyState gains `parentChatRoomId` and `birthCertificateJson`, the
        // parent's signature over this room's id and the index into it. ChatRoom
        // gains `parentChatRoomId`, a copy of the same verified value so the room
        // list needs no second read. DkgSession gains one too, which is an
        // unverified claim off a ceremony proposal and is read for nothing but a
        // screen's title.
        //
        // **None of the three is a foreign key.** A self-referential cascade on
        // ChatRoom would mean deleting a parent room deletes its subgroups and,
        // by their own cascades, those rooms' messages, participants, key states
        // and signed events. Each column also routinely names a room this device
        // does not have, since a subgroup member need never have been in the
        // parent, so a dangling value is the normal state. Adding nullable
        // columns is a shape Room migrates itself.
        AutoMigration(from = 16, to = 17),
        // v18 adds the nullable ChatMessage.dkgSessionId, the pair to
        // frostSigningSessionId, because "the room's ceremony" stopped naming one
        // thing. A subgroup whose admins are the whole group runs in the room the
        // group's own ceremony ran in, so a transcript line has to say which of
        // the two it is about -- otherwise a member tapping "your approval is
        // needed" is shown whichever ceremony is newest, which is routinely the
        // wrong one. Rows written before it read back null and fall back to the
        // clock, which is correct for them: nothing that predates subgroups ran
        // two ceremonies in one room.
        AutoMigration(from = 17, to = 18),
        // v19 adds two nullable DkgSession columns, both of which the ceremony's
        // room used to answer and no longer can: a subgroup's ChillDKG now runs
        // in the **parent's** Marmot room rather than in a NIP-17 room derived
        // from the child's admins. See docs/subgroups.md.
        //
        // `participantPublicKeys` is who the ceremony is with -- a subset of the
        // parent's members, so the room's roster is the wrong set -- and
        // `subject` is what the room it will make is to be called, which used to
        // be the ceremony room's own name. Both are read off the proposal, which
        // has carried both since before this move; what changed is where they
        // land. Rows written before this read back null and fall back to the
        // room, which is correct for them: a ceremony held in its own NIP-17 room
        // ran over exactly that room's members and was named after it.
        AutoMigration(from = 18, to = 19),
        // v20 adds the nullable ownerPublicKey to SynchronizeNostrEventRequest and
        // NegentropySynchronizeRequest: the identity that asked, so that only its
        // pump answers. The two queues used to be the device's, drained by whoever
        // was open with their key pair, and a gift wrap fetched for one profile
        // while another was open was stored under the wrong key and never opened
        // again. Rows written before this read back null, meaning "the device's",
        // which is what they were, and any identity may drain them. The broadcast
        // queue deliberately gets no owner: a signed event is anyone's to carry.
        AutoMigration(from = 19, to = 20),
        // v21 adds the nullable FrostSigningSession.signDeclinedAt, the other
        // answer to the question signApprovedAt records: a member who refused to
        // sign, on a session that runs on without them. Refusing used to end the
        // session outright, so no row written before this can be one where the
        // owner declined and the session is still open -- every such session is
        // FAILED, and null reads as "not declined", which is true of all the
        // rest. A nullable column is a shape Room migrates itself.
        AutoMigration(from = 20, to = 21),
        // v22 adds three nullable columns for the Marmot current profile (see
        // docs/marmot-v2.md, Phase 3): MarmotKeyPackageBundle.profile and .dTag, and
        // MarmotKeyPackage.profile. A bundle's profile decides which shape a rotation
        // republishes into which slot, its dTag is the kind:30443 slot it reuses so a
        // replacement supersedes rather than accumulates, and a peer package's profile
        // is what a room picks by. Rows from before read back null, which every
        // reader takes as legacy -- what they were. (v22-v24 were v21-v23 on the
        // branch that made them; they moved up one when the branch met v21 above.)
        AutoMigration(from = 21, to = 22),
        // v23 adds MarmotRouting: the address a room's kind:445 traffic is carried
        // under, separate from the room's id (docs/marmot-v2.md, Phase 4). A
        // current-profile room this app creates mints a random routing id -- the
        // room's own id is a derived key, which v2's routing component says must
        // never be the address -- and every reader keyed on the `h` tag resolves it
        // through this table. No rows are backfilled: a room with none is addressed
        // by its own id, which is what every room before the table was.
        AutoMigration(from = 22, to = 23),
        // v24 adds MarmotPublishObligation and MarmotOutboundGate: the commits this
        // device prepared and has not yet heard a relay accept, and the gates a room
        // is under (docs/marmot-v2.md, Phase 6). Both have to outlive the process --
        // an obligation forgotten at a crash is a replacement commit at the next
        // start, which forks the group against whoever took the first one.
        AutoMigration(from = 23, to = 24),
        // v25 adds FrostSigningSession.resentAt: when the coordinator last
        // re-published a signing session for the members it had heard nothing
        // from (docs/frost-session-resend.md, Phase 2). Nullable and nothing is
        // backfilled -- a session that has never been resent reads null, which
        // is what every session before the column was.
        AutoMigration(from = 24, to = 25),
        // v26 is the group wallet's spends (docs/group-chain-wallet.md, Phase 6):
        // the GroupTransaction table, FrostSigningSession.subject -- NOT NULL with
        // a default of EVENTS, which is what every session before it was -- and
        // the nullable FrostSigningItem.inputIndex. Nothing is backfilled and
        // nothing is rebuilt; a rebuild of either signing table would fire the
        // cascades from FrostSigningSession, see docs/frost-batch-signing.md.
        AutoMigration(from = 25, to = 26),
        // v27 drops the nip30303 document tables and MarmotInnerEvent's
        // payloadEventId, and deletes the chat lines nothing renders any more
        // (docs/ceremony-creation.md, Phase 8). Manual -- it deletes rows --
        // so it is MIGRATION_26_27 in `getRoomDatabase`, not an entry here.
        //
        // v28 adds the nullable GroupTransaction.guardedChatRoomId: the descendant
        // whose guarded wallet a guardian's spend draws from
        // (docs/group-wallet-guardians.md, Phase 7). Every spend before it was the
        // room's own, which is what null means.
        AutoMigration(from = 27, to = 28),
        // v29 adds the nullable DkgSession.walletPolicy: the wallet policy a
        // subgroup's ceremony was proposed under (docs/subgroup-wallet-policy.md,
        // Phase 2). Every ceremony before it chose none, which is what null means.
        AutoMigration(from = 28, to = 29),
        // v30 adds MemberWallet and MemberWalletSpend: the random key of a
        // guarded wallet one member holds and a group guards, and the spends the
        // member signed alone from it (docs/member-guarded-wallets.md, Phase 5).
        // New tables, and no foreign keys -- deleting a group's room must never
        // delete a key coins may sit behind.
        AutoMigration(from = 29, to = 30),
        // v31 adds the nullable DkgSession.guardianDelay: the delay a guarded
        // subgroup's ceremony was proposed under for the parent's own leaf
        // (docs/guardian-delay.md, Phase 4). Null for every ceremony before it.
        AutoMigration(from = 30, to = 31),
        // v32 is the group Lightning wallet (docs/group-lightning-wallet.md): the Iceberg key
        // ceremony (IcebergKeySession, IcebergParticipantMessage), the node seed
        // (GroupLightningSeed), the co-signing protocol (seven Iceberg tables, from the round-one
        // pool to the per-channel ledger), and what members keep of the operator's reports
        // (GroupLightningSnapshotRow, GroupLightningPaymentRow, GroupLightningInvoiceRow). New
        // tables and nothing else. They were four versions on the branch that built them, before
        // it merged after v31; no installed database ever had those, so they are one step here.
        AutoMigration(from = 31, to = 32),
        // v33 deletes the raw-JSON chat lines the group Lightning wallet's own messages left
        // (docs/group-lightning-transcript.md, Phase 1). Manual -- it deletes rows -- so it is
        // MIGRATION_32_33 in `getRoomDatabase`, not an entry here.
        //
        // v34 adds the nullable ChatMessage.lightningFactKey: the channel or payment a Lightning
        // wallet line reports (docs/group-lightning-transcript.md, Phase 5). Null on every line
        // before it, none of which is one.
        AutoMigration(from = 33, to = 34),
        // v35 keys IcebergChannelLedger by funding output as well as channel, so a splice's new output
        // keeps a ledger beside its parent's, and adds fundingTxIndex (0 on every row before it, all of
        // them first outputs), parentOutPoint and purchaseId (docs/group-lightning-liquidity.md, Phase 5).
        AutoMigration(from = 34, to = 35),
        // v36 removes the wallets (docs/giza-wallet-removal.md, Phase 5): sixteen tables, three
        // columns and the chat lines and signing sessions they left. Manual, in
        // PlatformDatabaseBuilder -- see RemoveWalletsMigration.
        //
        // v37 adds the MarmotSenderRatchet table: where this device's own sender ratchet has
        // got to in a current-profile room, as its own row instead of a whole group state
        // rewritten per sent message (docs/marmot-kmp.md, Phase 8). A new table, so Room
        // migrates it itself. A room that existed before this has no row, which reads as "has
        // not sent since its last full save" -- true of every one of them at the moment of the
        // upgrade, because the build before this one saved the whole state on every send.
        AutoMigration(from = 36, to = 37),
        // v38 adds share generations (docs/frost-share-refresh.md, Phase 6): the
        // KeyShareGeneration and KeyShareMember tables, FrostSigningSession.generation,
        // and GroupKeyState.generation and publicSharesHash. Two new tables and four
        // nullable columns, so Room generates it. Nothing is backfilled: generation 0
        // stays where the ceremony put it, and a null generation reads as 0.
        AutoMigration(from = 37, to = 38),
        // v39 adds share refresh (docs/frost-share-refresh.md, Phase 7): the
        // ShareRefreshSession, ShareRefreshMessage and ShareRefreshConfirmation
        // tables. Three new tables, so Room generates it.
        AutoMigration(from = 38, to = 39),
        // v40 adds share repair (docs/frost-share-refresh.md, Phase 10): the
        // ShareRepairSession and ShareRepairMessage tables, and the nullable
        // GroupKeyState.memberBindings. Room generates it.
        AutoMigration(from = 39, to = 40),
        // v41 adds GovernanceProposal (docs/member-admin-promotion.md, Phase 5): a
        // change this device proposed to a governed room, held while the group signs
        // it. One new table, so Room generates it.
        AutoMigration(from = 40, to = 41),
        // v42 adds GovernanceProposal.thenRotateWithout and ShareRepairSession.nParticipants
        // (docs/member-admin-promotion.md, Phases 8 and 9): two nullable columns, so
        // Room generates it.
        AutoMigration(from = 41, to = 42),
        // v43 adds the confederation (docs/confederation.md, Phase 4): ConfederationEvent,
        // ConfederationInvitee and ConfederationSigning. Three new tables, so Room generates it.
        AutoMigration(from = 42, to = 43),
        // v44 adds the confederation's key ceremony and what it forms (docs/confederation.md,
        // Phases 11 and 12): ConfederationCeremony, ConfederationCeremonyMessage, Confederation
        // and ConfederationMember. New tables only, so Room generates it.
        AutoMigration(from = 43, to = 44),
        // v45 adds the confederation signing as itself (docs/confederation.md, Phase 14):
        // ConfederationSigningAttempt and ConfederationSigningMessage. New tables only.
        AutoMigration(from = 44, to = 45),
        // v46 adds the group's inbox (docs/group-inbox.md, Phase 3): InboxKeyCeremony,
        // InboxKeyCeremonyMessage and InboxKey, kept apart from DkgSession so no signing path
        // can find a threshold-1 key, and GroupInboxWrap, GroupInboxMessage and
        // GroupInboxPublication, and InboxSigning (Phase 5). New tables only, so Room generates it.
        AutoMigration(from = 45, to = 46),
        // v47 adds a group's direct messages by threshold ECDH (docs/group-threshold-ecdh.md,
        // Phase 4): GroupEcdhRound, GroupEcdhPartial, GroupConversationKey, GroupDmWrap,
        // GroupDmMessage and GroupDmOutbound. New tables only, so Room generates it.
        AutoMigration(from = 46, to = 47),
        // v48 adds notifications' storage (docs/notifications-and-background-sync.md, Phase 3):
        // ChatRoom.lastReadMessageId, ChatRoom.notifications and the NotificationLedger table.
        // Room generates the shape; ReadMarkMigrationSpec then marks every existing room read up
        // to its newest line, so an upgrade does not turn the user's whole history unread.
        AutoMigration(from = 47, to = 48, spec = ReadMarkMigrationSpec::class),
        // v49 moves the confederation's statements into the groups' inboxes
        // (docs/confederation-without-coordinator.md): ConfederationEvent gains the seal that
        // carried a statement and the inbox that opened it; ConfederationSigning trades the seal
        // secret and the carried public proposal for the statement and its invitation; version 1
        // statements, never in a release, are dropped; the ceremony loses its coordinator; and a
        // confederation records whose MLS group it holds as its room. See ConfederationSupergroupMigration.
        AutoMigration(from = 48, to = 49, spec = ConfederationSupergroupMigration::class),
        // v50 adds disappearing messages' storage (docs/disappearing-messages.md, Phase 2): the
        // nullable ChatRoom.disappearingMessageSecs and disappearingNoticeShownAt, the nullable
        // ChatMessage.expiresAt and GiftWrapPayload.expiresAt with an index each, and the
        // DisappearingSetting and ExpiredGiftWrap tables. Nullable columns and new tables only, so
        // Room generates it. No data moves: an identity with no DisappearingSetting row reads as
        // the one-day default, which is D9's upgrade without a data step.
        AutoMigration(from = 49, to = 50),
        // v51 adds the nullable ConfederationEvent.confederationId and its index, so a formed
        // confederation's profile changes, their answers and vouchers, and the kind:0 it signs file
        // beside the formation's statements (docs/confederation-profile.md, Phase 1; built as v50
        // beside disappearing messages' v50 and renumbered at the merge). Rows written before it read
        // back null: none of them is about a formed confederation's profile.
        AutoMigration(from = 50, to = 51),
        // v52: a confederation's storage stops hanging off its room (docs/confederation-room-removal.md,
        // Phase 1). ConfederationSigningAttempt's key moves to Confederation, ConfederationSigningHeard
        // and ConfederationCarry (Phase 4, folded in: nothing at 52 has shipped) arrive, and the events
        // a confederation signed are copied from GroupSignedEvent into ConfederationEvent. See
        // ConfederationRoomRemovalMigration.
        AutoMigration(from = 51, to = 52, spec = ConfederationRoomRemovalMigration::class),
        // v53 changes no shape. MarmotGroupNameMigrationSpec renames every Marmot room already
        // on the device from `#name` to `&name` (docs/group-name-prefix.md, Phase 3) -- to the
        // bare name since docs/group-name-braces.md; the group's own MLS state keeps what its
        // creator wrote.
        AutoMigration(from = 52, to = 53, spec = MarmotGroupNameMigrationSpec::class),
        // v54: the confederation's key ceremony stops needing its NIP-17 room
        // (docs/confederation-dkg-inboxes.md, Phase 2): ConfederationCeremonyHeard arrives, and
        // ConfederationCarry gains its scope, every row before it a signing's. Later phases of the
        // same plan fold into this version and its spec, as the room removal folded 52.
        AutoMigration(from = 53, to = 54, spec = ConfederationCeremonyInboxMigration::class),
        // v55 changes no shape. MarmotGroupBareNameMigrationSpec stores every Marmot room
        // already on the device under its bare name, `&name` becoming `name`, which the app
        // draws as `{name}` (docs/group-name-braces.md, Phase 3). v53's body again, since v53
        // has already run on every device that is at 54.
        AutoMigration(from = 54, to = 55, spec = MarmotGroupBareNameMigrationSpec::class),
        // v56 adds the nullable indexed ChatMessage.threadRootEventId column so kind:9
        // group replies carrying a NIP-10 root marker group into Slack-style threads.
        AutoMigration(from = 55, to = 56),
        // v57 acts as an at-rest encryption downgrade barrier (H4), adds FrostSigningSession
        // integrity/latch columns (`ownPartialSignedAt`, `stateAuthMac`, H2), and adds
        // `Participant.joinedEpoch` for promotion incarnation replay defense (M2).
        AutoMigration(from = 56, to = 57),
        // v58 adds the authenticated `DatabaseStateEpoch` singleton table for monotonic live
        // MLS/FROST state rollback protection (H3) and acts as a v57 downgrade barrier.
        AutoMigration(from = 57, to = 58),
        // v59 adds nullable `MarmotCommitResult.rejectedObligationBytes` so a commit rejected by
        // relays in scope can still recover its pending MLS state if a relay later echoes the
        // exact signed commit event (M9). Encrypted at rest under the database DEK.
        AutoMigration(from = 58, to = 59),
        // v60 adds `FrostSigningSessionLedger` whose SHA-256 table digest is bound into v2
        // `DatabaseStateEpoch.stateMac`, binding FROST signing session state to the platform
        // monotonic state epoch against pre-signing row snapshot replay (H2 residual).
        AutoMigration(from = 59, to = 60),
        // v61 adds the nullable `DkgParticipantMessage.keyPackageEventId` column so a member's
        // `HOST_KEY` rumor can pin the exact `kind:30443` KeyPackage of the device holding the
        // ceremony's FROST share. Rows from before v61 read back null and fall back to newest-package lookup.
        AutoMigration(from = 60, to = 61),
        // v62 adds `ChatMessageRecipient`: who a sent message was for, and which of them is known
        // to have it. DeliveryRecipientsMigrationSpec backfills the NIP-17 messages already sent
        // from their wraps' `p` tags (docs/delivery-receipts.md, Phase 2).
        AutoMigration(from = 61, to = 62, spec = DeliveryRecipientsMigrationSpec::class),
        // v63 stores secrets with the group (docs/group-stored-secrets.md, Phase 3): the
        // StoredSecret tables, `DkgSession.origin` (CEREMONY for every row already here, so no
        // ceremony becomes a dealt key), and `GroupSignedEvent.signerKeyId`, null for every
        // event the room's own key signed.
        AutoMigration(from = 62, to = 63),
        // v64 adds `ChatReaction` for NIP-25 (`kind:7`) chat message reactions in Marmot and NIP-17 rooms.
        AutoMigration(from = 63, to = 64),
        // v65 adds nullable `ChatMessage.replyToEventId` for inline quoted replies across Marmot and NIP-17 rooms.
        AutoMigration(from = 64, to = 65),
        // v66 adds the durable group-DM expiry ledger. Existing messages are enrolled by the sweeper.
        AutoMigration(from = 65, to = 66),
        // v67 adds encrypted, room-independent device-group state and upstream snapshots.
        AutoMigration(from = 66, to = 67),
        // v68 adds `DeliveryReceiptSetting`, `DeliveryReceiptAsk` and `DeliveryReceiptOwed` for
        // receipts between Giza devices in Marmot groups (docs/delivery-receipts.md, Phase 7). New
        // tables only; no setting row reads as off, and no ask row as not asking.
        AutoMigration(from = 67, to = 68),
        // v69 adds `ChatLinkPreview`: a link preview its sender carried in a chat message's
        // rumor, keyed by the rumor and cascading with it (docs/link-previews.md, Phase 3).
        AutoMigration(from = 68, to = 69),
        // v70 adds `ChatPreferences`: whether an identity generates link previews, and whether it
        // has answered the notice that says what that costs (docs/link-previews.md, Phase 5).
        AutoMigration(from = 69, to = 70),
        // v71 adds `ChatAttachment`, the files attached to chat messages, and the nullable
        // `ChatRoom.blossomServerUrl`, null for every room already here, which reads as "peer to
        // peer only" (docs/p2p-media-webtorrent.md, Phase 2).
        AutoMigration(from = 70, to = 71),
        // v72 is MIGRATION_71_72, manual: see there for why.
        // v73 adds `CallPreferences`: who can call an identity, and the STUN and TURN servers its
        // calls use. No row reads as every default (docs/p2p-voice-calls.md, D4).
        AutoMigration(from = 72, to = 73),
        // v74 adds `LegacyImportRecord`, the import of an adopting host's old database, written by
        // that import's own transaction (docs/giza-library.md, D11). A new table only.
        AutoMigration(from = 73, to = 74),
        // v75 adds the indexes the chat list, a transcript and ingestion read through
        // (docs/android-performance.md, Phase 1.2). Indexes only: no table changes shape.
        AutoMigration(from = 74, to = 75),
        // v76 is MIGRATION_75_76, manual: a room's parentage moves off two GroupKeyState columns
        // onto `GroupKeyStateParent`, so a key state can name every parent it was signed with
        // (docs/giza-library.md, 9a). It copies before it drops, which no AutoMigration can
        // express, and drops `ChatRoom.parentChatRoomId`, a cache of one parent of several.
        // v77 keys the ceremonies and sessions by (id, userPublicKey), and their children by
        // the owner too, so two profiles on one phone are two participants rather than one
        // row (docs/two-profiles-in-one-group.md, D3). Room cannot change a primary key, and
        // the children's new column is filled from their parent, so it is manual: see
        // MIGRATION_76_77.
        // v78 adds the Bluetooth mesh's tables (docs/bluetooth-mesh.md). For Giza's own events:
        // `MeshHandoff`, what is owed to whom over the mesh; `NostrEventArrival`, what came in over
        // it; and `MeshPreferences`, no row reading as off (Phase 4). For bitchat users, kept apart
        // from Giza's rooms so that nothing folds them together: `MeshConversation`,
        // `MeshConversationMessage` and `MeshBroadcast` (Phase 8, D14, D15). New tables only.
        AutoMigration(from = 77, to = 78),
        // v79 adds `CallPreferences.ringForGroupCalls`, on by default: whether a group call rings
        // or is shown quietly (docs/p2p-group-calls.md, G6); and `groupNoticeSeen`, off: whether
        // the person was told everyone in a group call sees their address (G9).
        AutoMigration(from = 78, to = 79),
    ]
)
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
@ConstructedBy(GizaDatabaseConstructor::class)
@ColumnTypeConverters(GizaConverters::class)
abstract class GizaDatabase: RoomDatabase() {
    private class MarmotEngineSlot(
        val deviceGroupOwner: String? = null,
        val identityToken: Any? = null,
        val factory: ((GizaDatabase) -> MarmotEngine)? = null,
        val engine: MarmotEngine? = null,
        val retiredEngines: List<MarmotEngine> = emptyList(),
        val wipeDepth: Int = 0,
    )

    private val marmotEngineRef = kotlin.concurrent.atomics.AtomicReference(MarmotEngineSlot())
    private val retiredDrainMutex = Mutex()
    internal val deliveryReceiptDispatchRegistry = DeliveryReceiptDispatchRegistry()
    internal val linkPreviewDispatchRegistry = LinkPreviewDispatchRegistry()
    internal var beforeWipeFinalizeForTest: (suspend () -> Unit)? = null

    internal val deviceGroupOwner: String?
        get() = marmotEngineRef.load().deviceGroupOwner

    /**
     * Ends when the database closes: Room cancels the scope this is the job of in `close()`.
     * Work that writes here but runs on someone else's scope -- the repository's deferred
     * retries -- stops on it, so a scope that outlives the database cannot keep querying it.
     *
     * Room 3 has no public "is open" any more; `getCoroutineScope()` is public but marked
     * `@RestrictTo(LIBRARY_GROUP)`, so it is read here and nowhere else.
     * `DeferredRetryOutlivesDatabaseJvmTest` fails if a Room update changes what it means.
     */
    internal val lifetime: Job
        get() = getCoroutineScope().coroutineContext.job

    private fun beginEngineWipe() {
        while (true) {
            val current = marmotEngineRef.load()
            val nextRetired = if (current.engine != null) current.retiredEngines + current.engine else current.retiredEngines
            if (
                marmotEngineRef.compareAndSet(
                    current,
                    MarmotEngineSlot(
                        retiredEngines = nextRetired,
                        wipeDepth = current.wipeDepth + 1,
                    ),
                )
            ) {
                current.engine?.cancelForWipe()
                return
            }
        }
    }

    private fun endEngineWipe() {
        while (true) {
            val current = marmotEngineRef.load()
            val nextRetired = if (current.engine != null) current.retiredEngines + current.engine else current.retiredEngines
            val nextDepth = (current.wipeDepth - 1).coerceAtLeast(0)
            if (
                marmotEngineRef.compareAndSet(
                    current,
                    MarmotEngineSlot(
                        deviceGroupOwner = if (nextDepth == 0) current.deviceGroupOwner else null,
                        identityToken = if (nextDepth == 0) current.identityToken else null,
                        factory = if (nextDepth == 0) current.factory else null,
                        engine = null,
                        retiredEngines = nextRetired,
                        wipeDepth = nextDepth,
                    ),
                )
            ) {
                current.engine?.cancelForWipe()
                return
            }
        }
    }

    private fun takeRetiredEngines(excluding: MarmotEngine? = null): List<MarmotEngine> {
        while (true) {
            val current = marmotEngineRef.load()
            if (current.retiredEngines.isEmpty()) return emptyList()
            val (kept, popped) = if (excluding == null) {
                emptyList<MarmotEngine>() to current.retiredEngines
            } else {
                current.retiredEngines.partition { it === excluding }
            }
            if (popped.isEmpty()) return emptyList()
            if (
                marmotEngineRef.compareAndSet(
                    current,
                    MarmotEngineSlot(
                        current.deviceGroupOwner,
                        current.identityToken,
                        current.factory,
                        current.engine,
                        kept,
                        current.wipeDepth,
                    ),
                )
            ) {
                return popped
            }
        }
    }

    private fun prependRetiredEngines(engines: List<MarmotEngine>) {
        if (engines.isEmpty()) return
        while (true) {
            val current = marmotEngineRef.load()
            if (
                marmotEngineRef.compareAndSet(
                    current,
                    MarmotEngineSlot(
                        current.deviceGroupOwner,
                        current.identityToken,
                        current.factory,
                        current.engine,
                        engines + current.retiredEngines,
                        current.wipeDepth,
                    ),
                )
            ) {
                return
            }
        }
    }

    internal suspend fun drainRetiredEngines(excluding: MarmotEngine? = null) {
        retiredDrainMutex.withLock {
            while (true) {
                val retired = takeRetiredEngines(excluding)
                if (retired.isEmpty()) return
                for (i in retired.indices) {
                    try {
                        retired[i].awaitDrained()
                    } catch (e: Throwable) {
                        prependRetiredEngines(retired.subList(i, retired.size))
                        throw e
                    }
                }
            }
        }
    }

    /** Retires an opted-in engine before its identity changes; the default-to-default path is untouched. */
    internal fun prepareMarmotEngineForIdentity(
        deviceGroupOwner: String? = null,
        identityToken: Any? = null,
        factory: ((GizaDatabase) -> MarmotEngine)? = null,
    ) {
        while (true) {
            val current = marmotEngineRef.load()
            if (current.deviceGroupOwner == deviceGroupOwner && current.identityToken === identityToken) return
            val nextRetired = if (current.engine != null) current.retiredEngines + current.engine else current.retiredEngines
            if (
                marmotEngineRef.compareAndSet(
                    current,
                    MarmotEngineSlot(
                        deviceGroupOwner = deviceGroupOwner,
                        identityToken = identityToken,
                        factory = factory,
                        retiredEngines = nextRetired,
                        wipeDepth = current.wipeDepth,
                    ),
                )
            ) {
                current.engine?.cancelForWipe()
                return
            }
        }
    }

    /**
     * Ends this database's Marmot engine as the process ending would, and leaves the next one to
     * start as a launch starts it.
     *
     * The engine is retired with everything it held only in memory -- live groups, convergence
     * passes, the publish gate's loaded obligations, follow-ups and timers -- and drained, so none
     * of its work is still running. The identity and factory stay, so the next [marmotEngine] is
     * built as at launch and restores itself from the rows through `ensureRestored`, which is the
     * recovery the app runs on its first Marmot call after a cold start. Nothing durable is
     * touched. The legacy pipeline's process-wide `MlsGroupCache` is left alone: it caches by
     * state, not by database, and current-profile rooms never read it.
     */
    internal suspend fun relaunchMarmotEngine() {
        while (true) {
            val current = marmotEngineRef.load()
            check(current.wipeDepth == 0) { "Database wipe is in progress" }
            val engine = current.engine ?: break
            if (
                marmotEngineRef.compareAndSet(
                    current,
                    MarmotEngineSlot(
                        current.deviceGroupOwner,
                        current.identityToken,
                        current.factory,
                        engine = null,
                        retiredEngines = current.retiredEngines + engine,
                        wipeDepth = current.wipeDepth,
                    ),
                )
            ) {
                engine.cancelForWipe()
                break
            }
        }
        drainRetiredEngines()
    }

    /**
     * The Marmot engine for this database's current-profile rooms, made on first use
     * and living until [wipeData] resets in-memory MLS state or [relaunchMarmotEngine] ends it.
     * Owned here rather than registered
     * elsewhere because the DAOs that need it are made by Room from this instance and
     * can be handed nothing else. See [MarmotEngine].
     */
    val marmotEngine: MarmotEngine
        get() {
            while (true) {
                val current = marmotEngineRef.load()
                check(current.wipeDepth == 0) { "Database wipe is in progress" }
                current.engine?.let { return it }
                val created = current.factory?.invoke(this) ?: MarmotEngine(this)
                if (
                    marmotEngineRef.compareAndSet(
                        current,
                        MarmotEngineSlot(
                            current.deviceGroupOwner,
                            current.identityToken,
                            current.factory,
                            created,
                            current.retiredEngines,
                            current.wipeDepth,
                        ),
                    )
                ) {
                    return created
                }
                created.cancelForWipe()
            }
        }

    /**
     * The owners a host's earlier releases wrote this database's marker rows under, besides the
     * library's own ([mobi.giza.compose.HostLegacyNames]). Attached by whoever opens the database,
     * before it is handed to anything else; none for a database a test or Giza opened.
     */
    @kotlin.concurrent.Volatile
    internal var hostLegacyNames: mobi.giza.compose.HostLegacyNames = mobi.giza.compose.HostLegacyNames.NONE

    internal lateinit var secretCipherHolder: DatabaseSecretCipherHolder
        private set

    internal fun attachSecretCipherHolder(holder: DatabaseSecretCipherHolder) {
        check(!::secretCipherHolder.isInitialized) { "DatabaseSecretCipherHolder already attached" }
        secretCipherHolder = holder
    }

    internal fun destroySecretKey() {
        if (::secretCipherHolder.isInitialized) {
            secretCipherHolder.destroy()
        }
    }

    /**
     * Executes [block] atomically with a crash-safe `[N, N+1]` monotonic state-epoch advance in
     * `DatabaseStateEpoch` + out-of-DB platform key storage (AndroidKeyStore key-alias ratcheting,
     * iOS Keychain `ThisDeviceOnly` monotonic state, JVM authenticated epoch anchor) to detect
     * live MLS/FROST snapshot rollbacks (H3).
     */
    internal suspend fun <T> withMonotonicStateAdvance(
        shouldAdvance: (T) -> Boolean = { true },
        requireVerifiedScrubBeforeFinalize: Boolean = false,
        allowDeferredScrubInOuterTx: Boolean = false,
        block: suspend () -> T,
    ): T = secretCipherHolder.withMonotonicStateAdvance(
        database = this,
        shouldAdvance = shouldAdvance,
        requireVerifiedScrubBeforeFinalize = requireVerifiedScrubBeforeFinalize,
        allowDeferredScrubInOuterTx = allowDeferredScrubInOuterTx,
        block = block,
    )

    /**
     * Finalizes any platform monotonic state-epoch commit deferred while executing inside an
     * enclosing Room `@Transaction` (e.g., `NostrDao.storeNostrEvent`).
     */
    internal suspend fun flushPendingStateEpochCommit(): Boolean =
        if (::secretCipherHolder.isInitialized) {
            secretCipherHolder.flushPendingStateEpochCommit(this)
        } else {
            true
        }

    /**
     * Returns the structured quarantine report if the most recent database open recovered from an
     * ambiguous `[C, C+1]` + `dbEpoch == C` interrupted epoch advance, or `null` otherwise.
     */
    fun lastAmbiguousRecoveryReport(): mobi.giza.compose.database.crypto.AmbiguousEpochRecoveryReport? =
        if (::secretCipherHolder.isInitialized) {
            secretCipherHolder.lastAmbiguousRecoveryReport
        } else {
            null
        }

    private val encryptedChatRoomDao: ChatRoomDao by lazy {
        EncryptedChatRoomDao(this, rawChatRoomDao(), secretCipherHolder)
    }
    private val encryptedConfederationCeremonyDao: ConfederationCeremonyDao by lazy {
        EncryptedConfederationCeremonyDao(this, rawConfederationCeremonyDao(), secretCipherHolder)
    }
    private val encryptedDkgSessionDao: DkgSessionDao by lazy {
        EncryptedDkgSessionDao(this, rawDkgSessionDao(), secretCipherHolder)
    }
    private val encryptedFrostSigningSessionDao: FrostSigningSessionDao by lazy {
        EncryptedFrostSigningSessionDao(this, rawFrostSigningSessionDao(), secretCipherHolder)
    }
    private val encryptedGroupDmDao: GroupDmDao by lazy {
        EncryptedGroupDmDao(this, rawGroupDmDao(), secretCipherHolder)
    }
    private val encryptedKeyShareDao: KeyShareDao by lazy {
        EncryptedKeyShareDao(this, rawKeyShareDao(), secretCipherHolder)
    }
    private val encryptedShareRefreshDao: ShareRefreshDao by lazy {
        EncryptedShareRefreshDao(this, rawShareRefreshDao(), secretCipherHolder)
    }
    private val encryptedShareRepairDao: ShareRepairDao by lazy {
        EncryptedShareRepairDao(this, rawShareRepairDao(), secretCipherHolder)
    }
    private val encryptedInboxKeyDao: InboxKeyDao by lazy {
        EncryptedInboxKeyDao(this, rawInboxKeyDao(), secretCipherHolder)
    }
    private val encryptedMarmotKeyPackageBundleDao: MarmotKeyPackageBundleDao by lazy {
        EncryptedMarmotKeyPackageBundleDao(this, rawMarmotKeyPackageBundleDao(), secretCipherHolder)
    }
    private val encryptedMarmotRetainedEpochSecretDao: MarmotRetainedEpochSecretDao by lazy {
        EncryptedMarmotRetainedEpochSecretDao(this, rawMarmotRetainedEpochSecretDao(), secretCipherHolder)
    }
    private val encryptedMarmotSenderRatchetDao: MarmotSenderRatchetDao by lazy {
        EncryptedMarmotSenderRatchetDao(this, rawMarmotSenderRatchetDao(), secretCipherHolder)
    }
    private val encryptedGovernanceProposalDao: GovernanceProposalDao by lazy {
        EncryptedGovernanceProposalDao(this, rawGovernanceProposalDao(), secretCipherHolder)
    }
    private val encryptedMarmotDeviceGroupBlobDao: MarmotDeviceGroupBlobDao by lazy {
        EncryptedMarmotDeviceGroupBlobDao(this, rawMarmotDeviceGroupBlobDao(), secretCipherHolder)
    }
    private val encryptedMarmotDeviceGroupStateDao: MarmotDeviceGroupStateDao by lazy {
        EncryptedMarmotDeviceGroupStateDao(this, rawMarmotDeviceGroupStateDao(), secretCipherHolder)
    }
    private val encryptedMarmotDeviceGroupRetainedEpochDao: MarmotDeviceGroupRetainedEpochDao by lazy {
        EncryptedMarmotDeviceGroupRetainedEpochDao(this, rawMarmotDeviceGroupRetainedEpochDao(), secretCipherHolder)
    }
    private val encryptedMarmotPublishObligationDao: MarmotPublishObligationDao by lazy {
        EncryptedMarmotPublishObligationDao(this, rawMarmotPublishObligationDao(), secretCipherHolder)
    }
    private val encryptedMarmotCommitResultDao: MarmotCommitResultDao by lazy {
        EncryptedMarmotCommitResultDao(this, rawMarmotCommitResultDao(), secretCipherHolder)
    }

    abstract fun broadcastNostrEventReceiptDao(): BroadcastNostrEventReceiptDao
    abstract fun broadcastNostrEventRequestDao(): BroadcastNostrEventRequestDao

    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun chatPreferencesDao(): mobi.giza.compose.database.dao.ChatPreferencesDao

    abstract fun meshHandoffDao(): mobi.giza.compose.database.dao.MeshHandoffDao

    abstract fun meshConversationDao(): mobi.giza.compose.database.dao.MeshConversationDao

    abstract fun meshPreferencesDao(): mobi.giza.compose.database.dao.MeshPreferencesDao

    abstract fun nostrEventArrivalDao(): mobi.giza.compose.database.dao.NostrEventArrivalDao
    abstract fun callPreferencesDao(): mobi.giza.compose.database.dao.CallPreferencesDao

    abstract fun chatMessageBroadcastNostrEventRequestRelationDao(): ChatMessageBroadcastNostrEventRequestRelationDao

    abstract fun chatMessageBroadcastNostrEventReceiptRelationDao(): ChatMessageBroadcastNostrEventReceiptRelationDao
    abstract fun chatMessageRecipientDao(): ChatMessageRecipientDao

    abstract fun chatMessageNostrEventRelationDao(): ChatMessageNostrEventRelationDao

    internal abstract fun rawChatRoomDao(): ChatRoomDao
    fun chatRoomDao(): ChatRoomDao = encryptedChatRoomDao

    abstract fun confederationDao(): ConfederationDao

    abstract fun disappearingDao(): DisappearingDao

    internal abstract fun rawConfederationCeremonyDao(): ConfederationCeremonyDao
    fun confederationCeremonyDao(): ConfederationCeremonyDao = encryptedConfederationCeremonyDao

    internal abstract fun rawDkgSessionDao(): DkgSessionDao
    fun dkgSessionDao(): DkgSessionDao = encryptedDkgSessionDao

    internal abstract fun rawFrostSigningSessionDao(): FrostSigningSessionDao
    fun frostSigningSessionDao(): FrostSigningSessionDao = encryptedFrostSigningSessionDao

    internal abstract fun rawGroupDmDao(): GroupDmDao
    fun groupDmDao(): GroupDmDao = encryptedGroupDmDao

    abstract fun groupDmScrubJobDao(): GroupDmScrubJobDao

    abstract fun groupKeyStateDao(): GroupKeyStateDao

    internal abstract fun rawKeyShareDao(): KeyShareDao
    fun keyShareDao(): KeyShareDao = encryptedKeyShareDao

    internal abstract fun rawShareRefreshDao(): ShareRefreshDao
    fun shareRefreshDao(): ShareRefreshDao = encryptedShareRefreshDao

    internal abstract fun rawShareRepairDao(): ShareRepairDao
    fun shareRepairDao(): ShareRepairDao = encryptedShareRepairDao

    internal abstract fun rawGovernanceProposalDao(): GovernanceProposalDao
    fun governanceProposalDao(): GovernanceProposalDao = encryptedGovernanceProposalDao

    abstract fun groupSignedEventDao(): GroupSignedEventDao
    abstract fun storedSecretDao(): StoredSecretDao

    internal abstract fun rawInboxKeyDao(): InboxKeyDao
    fun inboxKeyDao(): InboxKeyDao = encryptedInboxKeyDao

    abstract fun groupInboxDao(): GroupInboxDao

    abstract fun notificationDao(): NotificationDao



    abstract fun connectionDao(): ConnectionDao

    abstract fun giftWrapMessageDao(): GiftWrapMessageDao

    abstract fun giftWrapSealDao(): GiftWrapSealDao

    abstract fun giftWrapPayloadDao(): GiftWrapPayloadDao

    abstract fun inReplyToRelationDao(): InReplyToRelationDao






    internal abstract fun databaseStateEpochDao(): DatabaseStateEpochDao
    internal abstract fun frostSigningSessionLedgerDao(): FrostSigningSessionLedgerDao

    internal abstract fun rawMarmotCommitResultDao(): MarmotCommitResultDao
    fun marmotCommitResultDao(): MarmotCommitResultDao = encryptedMarmotCommitResultDao

    abstract fun marmotGroupEventDao(): MarmotGroupEventDao

    abstract fun marmotInnerEventDao(): MarmotInnerEventDao

    internal abstract fun rawMarmotKeyPackageBundleDao(): MarmotKeyPackageBundleDao
    fun marmotKeyPackageBundleDao(): MarmotKeyPackageBundleDao = encryptedMarmotKeyPackageBundleDao
    abstract fun marmotRoutingDao(): MarmotRoutingDao
    internal abstract fun rawMarmotDeviceGroupBlobDao(): MarmotDeviceGroupBlobDao
    fun marmotDeviceGroupBlobDao(): MarmotDeviceGroupBlobDao = encryptedMarmotDeviceGroupBlobDao
    internal abstract fun rawMarmotDeviceGroupStateDao(): MarmotDeviceGroupStateDao
    fun marmotDeviceGroupStateDao(): MarmotDeviceGroupStateDao = encryptedMarmotDeviceGroupStateDao
    internal abstract fun rawMarmotDeviceGroupRetainedEpochDao(): MarmotDeviceGroupRetainedEpochDao
    fun marmotDeviceGroupRetainedEpochDao(): MarmotDeviceGroupRetainedEpochDao = encryptedMarmotDeviceGroupRetainedEpochDao
    internal abstract fun rawMarmotPublishObligationDao(): MarmotPublishObligationDao
    fun marmotPublishObligationDao(): MarmotPublishObligationDao = encryptedMarmotPublishObligationDao

    abstract fun marmotKeyPackageDao(): MarmotKeyPackageDao

    abstract fun marmotOutboundDao(): MarmotOutboundDao

    internal abstract fun rawMarmotRetainedEpochSecretDao(): MarmotRetainedEpochSecretDao
    fun marmotRetainedEpochSecretDao(): MarmotRetainedEpochSecretDao = encryptedMarmotRetainedEpochSecretDao

    internal abstract fun rawMarmotSenderRatchetDao(): MarmotSenderRatchetDao
    fun marmotSenderRatchetDao(): MarmotSenderRatchetDao = encryptedMarmotSenderRatchetDao

    abstract fun mentionDao(): MentionDao

    abstract fun negentropySynchronizeRequestDao(): NegentropySynchronizeRequestDao

    abstract fun negentropySynchronizeResultDao(): NegentropySynchronizeResultDao

    abstract fun nostrDao(): NostrDao

    abstract fun nostrEventDao(): NostrEventDao

    abstract fun nostrEventRelayDao(): NostrEventRelayDao

    abstract fun nostrNip17Dao(): NostrNip17Dao

    abstract fun participantDao(): ParticipantDao

    abstract fun postDao(): PostDao

    abstract fun profileDao(): ProfileDao

    abstract fun quotedRelationDao(): QuotedRelationDao

    abstract fun reactionDao(): ReactionDao

    abstract fun chatAttachmentDao(): ChatAttachmentDao

    abstract fun mediaCleanupDao(): MediaCleanupDao
    abstract fun torrentCleanupDao(): TorrentCleanupDao

    abstract fun chatReactionDao(): ChatReactionDao

    abstract fun deliveryReceiptDao(): DeliveryReceiptDao

    abstract fun recentSearchDao(): RecentSearchDao

    abstract fun relayDao(): RelayDao

    abstract fun repostedRelationDao(): RepostedRelationDao

    abstract fun synchronizeNostrEventRequestDao(): SynchronizeNostrEventRequestDao

    abstract fun synchronizeNostrEventResultDao(): SynchronizeNostrEventResultDao

    abstract fun unsignedNostrEventDao(): UnsignedNostrEventDao
    abstract fun zapDao(): ZapDao

    /**
     * Folds the write-ahead log into the database file and truncates it to nothing.
     *
     * `secure_delete` (see [mobi.giza.compose.database.builder.SecureDeleteDriver]) zeroes freed
     * content in the database's own pages, but in WAL mode every change first goes to `-wal` as a
     * whole page image, and those images stay in the file after a checkpoint until a later write
     * happens to reuse the space. A share written last week can still be sitting in a frame there
     * after its row has been overwritten. A truncating checkpoint is what removes them.
     *
     * Call it after deleting a secret, never inside a transaction: SQLite refuses to checkpoint
     * from one. It is cheap but not free, so it is for the moment a secret is deleted rather than
     * for every write.
     */
    @kotlin.concurrent.Volatile
    private var pendingWalScrub: Boolean = false

    suspend fun scrubFreedPages() {
        scrubFreedPagesVerified()
    }

    /**
     * Runs any WAL truncate scrub that was deferred because the caller was inside an active
     * Room `@Transaction` (e.g. `NostrDao.storeNostrEvent` -> `GroupInboxManager.forgetIfNotAdmin`).
     */
    suspend fun flushPendingWalScrubIfNeeded(): Boolean {
        if (!pendingWalScrub) return true
        return scrubFreedPagesVerified()
    }

    /**
     * Runs `PRAGMA wal_checkpoint(TRUNCATE)` with bounded retries for transient concurrent-reader
     * `busy != 0` contention and verifies `(busy == 0 && log <= 0 && checkpointed <= 0)` (in
     * non-WAL / in-memory mode SQLite returns `(0, -1, -1)`).
     *
     * If invoked inside an active Room transaction (`transactor.inTransaction() == true`), records
     * `pendingWalScrub = true` and returns `false` without blocking so the enclosing caller can
     * call [flushPendingWalScrubIfNeeded] immediately after commit (M13).
     */
    suspend fun scrubFreedPagesVerified(maxAttempts: Int = 5): Boolean {
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            val outcome: Int = useWriterConnection { transactor ->
                if (transactor.inTransaction()) {
                    pendingWalScrub = true
                    return@useWriterConnection -1
                }
                transactor.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { statement ->
                    if (!statement.step()) {
                        0
                    } else {
                        val busy = statement.getLong(0)
                        val logFrames = statement.getLong(1)
                        val checkpointedFrames = statement.getLong(2)
                        if (busy == 0L && logFrames <= 0L && checkpointedFrames <= 0L) 1 else 0
                    }
                }
            }
            if (outcome == -1) return false
            if (outcome == 1) {
                pendingWalScrub = false
                return true
            }
            if (attempt < attempts) {
                kotlinx.coroutines.delay(25L * attempt)
            }
        }
        pendingWalScrub = true
        co.touchlab.kermit.Logger.withTag("GizaDatabase").w(
            "wal_checkpoint(TRUNCATE) did not cleanly truncate after $attempts attempt(s); WAL frames remain busy",
        )
        return false
    }

    /**
     * Compacts pages released by an expiry scrub as well as truncating their WAL frames. The job
     * ledger stays pending until both checkpoints and the VACUUM between them have succeeded.
     */
    suspend fun scrubFreedPagesAndVacuumVerified(maxAttempts: Int = 5): Boolean {
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            try {
                if (scrubFreedPagesVerified(maxAttempts = 1)) {
                    val deferred = useWriterConnection { transactor ->
                        if (transactor.inTransaction()) {
                            true
                        } else {
                            transactor.usePrepared("VACUUM") { it.step() }
                            false
                        }
                    }
                    if (deferred) {
                        pendingWalScrub = true
                    } else if (scrubFreedPagesVerified(maxAttempts = 1)) {
                        return true
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                co.touchlab.kermit.Logger.withTag("GizaDatabase").w(e) {
                    "WAL/VACUUM expiry scrub failed on attempt $attempt"
                }
            }
            if (attempt < attempts) kotlinx.coroutines.delay(25L * attempt)
        }
        pendingWalScrub = true
        co.touchlab.kermit.Logger.withTag("GizaDatabase").w(
            "WAL/VACUUM expiry scrub did not complete after $attempts attempt(s)",
        )
        return false
    }

    /**
     * Atomically deletes all user/protocol rows across every application table while advancing
     * `DatabaseStateEpoch` monotonically, clears in-memory MLS group/engine caches, and keeps the
     * platform monotonic epoch in pending `[C, C+1]` (refusing to retire `C`) until
     * `PRAGMA wal_checkpoint(TRUNCATE)` -> `VACUUM` -> `PRAGMA wal_checkpoint(TRUNCATE)` succeed
     * under the writer/epoch locks — so neither an active reader blocking WAL truncation nor a
     * mid-wipe crash can skip cold-open WAL+VACUUM scrubbing (M13).
     */
    suspend fun wipeData() {
        beginEngineWipe()
        try {
            drainRetiredEngines()
            mobi.giza.compose.managers.MlsGroupCache.clear()
            withMonotonicStateAdvance(requireVerifiedScrubBeforeFinalize = true) {
                useWriterConnection { transactor ->
                    transactor.usePrepared("PRAGMA defer_foreign_keys = ON") { it.step() }
                    val tables = buildList {
                        transactor.usePrepared(
                            "SELECT `name` FROM `sqlite_master` " +
                                "WHERE `type` = 'table' " +
                                "AND `name` NOT LIKE 'sqlite_%' " +
                                "AND `name` NOT LIKE 'room_%' " +
                                "AND `name` != 'DatabaseStateEpoch'",
                        ) { stmt ->
                            while (stmt.step()) {
                                add(stmt.getText(0))
                            }
                        }
                    }
                    for (table in tables) {
                        val escaped = table.replace("`", "``")
                        transactor.usePrepared("DELETE FROM `$escaped`") { it.step() }
                    }
                }
            }
            pendingWalScrub = false
            drainRetiredEngines()
            mobi.giza.compose.managers.MlsGroupCache.clear()
            beforeWipeFinalizeForTest?.invoke()
        } finally {
            endEngineWipe()
        }
    }
}