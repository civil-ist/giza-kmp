package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.PrivateMessageCodec
import com.vitorpamplona.mls.framing.PublicMessage
import com.vitorpamplona.mls.framing.SenderType
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.PendingProposal
import com.vitorpamplona.mls.messages.Commit
import com.vitorpamplona.mls.messages.CommitResult
import com.vitorpamplona.mls.schedule.SecretTree
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.exceptions.MarmotCommitPendingException
import mobi.giza.compose.exceptions.MarmotConvergencePendingException
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.OwnCommitEvent
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.DeviceRosterRules
import com.vitorpamplona.marmot.appComponents.GroupLifecycleV1
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import mobi.giza.compose.nostr.media.GroupMediaPolicy
import com.vitorpamplona.mls.components.ComponentsList

/**
 * How a change to a governed room becomes a commit: built, signed by the group, then
 * published inside that signature. docs/member-admin-promotion.md, R2 and Phase 5.
 *
 * 1. [propose]: the commit is built on a copy of the group -- the copy's policy
 *    records the proposals, so the statement is read off the very commit -- and the
 *    kind:445 that carries it is built and *not* published. The group is asked to
 *    sign a statement whose content is that kind:445, and the staged state is kept
 *    in a [GovernanceProposal], because this device cannot process its own commit.
 * 2. The quorum signs, through the room's ordinary signing sessions. A member's
 *    device declines a statement whose commit does not say what its tags say
 *    ([refusalOf]), before its owner is asked.
 * 3. [onSigned]: the proposer's device sends the signed statement in a carrier and
 *    raises the publish gate with the kept state. A relay's OK on the carrier
 *    installs it, as any commit's would.
 */
object GovernanceManager {
    private val logger = Logger.withTag("GovernanceManager")

    /** A commit built on a copy, with what it does. */
    class Prepared(
        val staged: MlsGroupManager.StagedCommit,
        val change: GovernanceChange,
        val commitEvent: GroupEvent,
        val epoch: Long,
        val proposals: List<PendingProposal>,
        val postAdmins: Set<HexKey>,
        val postMembers: Set<HexKey>,
        val postDisbanded: Boolean,
    )

    /**
     * Builds the commit [propose] describes on a copy of [live], and the kind:445 that
     * would carry it to [routingId]. [propose] calls the copy's `propose…` functions;
     * a member's leave already pooled rides along (D6). The copy's policy is Marmot's,
     * so a commit every peer would refuse is refused here.
     */
    suspend fun prepare(live: MlsGroup, routingId: HexKey, propose: (MlsGroup) -> Unit): Prepared =
        prepare(live, routingId, sweepPool = true, propose = propose)

    suspend fun prepare(
        live: MlsGroup,
        routingId: HexKey,
        sweepPool: Boolean,
        propose: (MlsGroup) -> Unit,
    ): Prepared {
        val prior = live.saveState()
        val copyState = if (sweepPool || prior.pendingProposals.isEmpty()) prior else prior.copy(pendingProposals = emptyList())
        val recorder = GovernanceGate.RecordingPolicy()
        val copy = MlsGroup.restore(copyState, recorder)
        propose(copy)
        val result = copy.commit()
        val (_, proposals, _) = checkNotNull(recorder.seen) { "The commit was built without being checked" }
        // Who a Remove names is read off the group as it stood before the commit:
        // the copy's own view can already have the removed leaf blank.
        val change = checkNotNull(GovernanceChange.of(live.view(), proposals)) {
            "This change cannot be described, so the group could not approve it: " +
                proposals.joinToString { it.proposal::class.simpleName.orEmpty() }
        }
        val commitEvent: GroupEvent = NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = GroupEventEncryption.encrypt(result.framedCommitBytes, result.preCommitExporterSecret),
                nostrGroupId = routingId,
            )
        )
        return Prepared(
            staged = MlsGroupManager.StagedCommit(result, prior, copy.saveState()),
            change = change,
            commitEvent = commitEvent,
            epoch = live.epoch,
            proposals = proposals,
            postAdmins = copy.currentAdminIdentitiesSet().map { it.lowercase() }.toSet(),
            postMembers = copy.currentMemberIdentities().map { it.lowercase() }.toSet(),
            postDisbanded = copy.currentGroupState().isDisbanded,
        )
    }

    internal class PreparedOwnDeviceCommit(
        val carrier: GroupEvent,
        val obligationId: HexKey,
        val welcomeBytes: ByteArray?,
        val commitEventId: HexKey,
    )

    /**
     * Proposes [propose]'s change to a governed room, as [userPublicKey]: builds it,
     * asks the group to sign it, and keeps what is needed to publish it. Returns the
     * signing session. Throws, in words a person can act on, when it cannot.
     */
    suspend fun propose(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        peerKeyPackageEventId: HexKey? = null,
        thenRotateWithout: HexKey? = null,
        promotionOfferId: HexKey? = null,
        alsoSign: List<EventTemplate<Event>> = emptyList(),
        sweepPool: Boolean = true,
        propose: (MlsGroup) -> Unit,
    ): String {
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val roomId = localChatRoom.chatRoom.id
        engine.awaitSettled(routingId)
        val live = engine.groupFor(routingId) ?: throw MarmotMissingChatGroupException("No live group for $roomId")
        check(GovernanceGate.isGoverned(live)) { "This group's changes do not need its signature" }
        if (!engine.canPrepareLocalCommit(routingId)) {
            throw MarmotCommitPendingException("An earlier change to this room is still waiting for a relay to accept it; try again in a moment")
        }

        val prepared = prepare(live, routingId, sweepPool = sweepPool, propose = propose)
        check(
            !GovernanceGate.hasPartialAccountRemoval(live.view(), prepared.proposals, prepared.change, prepared.postDisbanded),
        ) {
            "A whole-account removal cannot leave a device behind"
        }
        // A disband ends the group, so neither admin invariants nor a post-change share
        // rotation apply to what it leaves behind. Only an actual DISBANDED lifecycle
        // state counts (not enablingDisbanding writing ACTIVE).
        if (!prepared.postDisbanded) {
            check(prepared.postMembers.containsAll(prepared.postAdmins)) {
                "Every admin must be a current member of the group"
            }
            GovernanceGate.minimumAdmins(live)?.let { floor ->
                check(prepared.postAdmins.size >= floor) {
                    "A group with a shared key needs at least $floor admins. Make someone else an admin first"
                }
            }
            // Admin changes and rotations take turns, and a change that owes a rotation
            // has to owe one the group can run. docs/admin-change-rotation.md, Phase 3.
            AdminGovernance.sharesRefusal(database, localChatRoom, prepared.change, live.currentAdminIdentitiesSet(), userPublicKey)
                ?.let { throw IllegalStateException(it) }
        }

        // The statement leads; anything signed with it -- a promotion's key state --
        // is one decision by one quorum, so it is one batch.
        val statement = EventTemplate<Event>(
            Clock.System.now().epochSeconds,
            GovernanceStatementEvent.KIND,
            GovernanceStatementEvent.assembleTags(roomId, prepared.epoch, prepared.change, userPublicKey),
            prepared.commitEvent.toJson(),
        )
        val session = FrostSigningManager.proposeSigningBatch(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            events = listOf(statement) + alsoSign,
        )
        val statementId = database.frostSigningSessionDao().getItems(session.id, session.userPublicKey)
            .first { Event.fromJsonOrNull(it.unsignedEventJson)?.kind == GovernanceStatementEvent.KIND }
            .eventId
        record(database, localChatRoom, userPublicKey, prepared, statementId, session.id, peerKeyPackageEventId, thenRotateWithout, promotionOfferId)
        return session.id
    }

    /**
     * Keeps what publishing [prepared] will need once the group has signed the
     * statement [statementId]: the commit's parts, under the id of the event that
     * carries it -- which is also how the inbound path knows a carried commit is this
     * device's own -- and the states either side of it.
     */
    internal suspend fun record(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        prepared: Prepared,
        statementId: HexKey,
        sessionId: String,
        peerKeyPackageEventId: HexKey? = null,
        thenRotateWithout: HexKey? = null,
        promotionOfferId: HexKey? = null,
    ): GovernanceProposal {
        val roomId = localChatRoom.chatRoom.id
        database.marmotCommitResultDao().upsert(
            MarmotCommitResult.from(
                commitEventId = prepared.commitEvent.id,
                commitResult = prepared.staged.result,
                chatRoomId = roomId,
                userPublicKey = userPublicKey,
                peerKeyPackageEventId = peerKeyPackageEventId ?: MarmotCommitResult.NO_INVITEE,
                isOneMemberInitialGroupCreation = false,
                createdAt = Instant.fromEpochSeconds(prepared.commitEvent.createdAt),
            )
        )
        val proposal = GovernanceProposal(
            id = statementId,
            chatRoomId = roomId,
            routingId = localChatRoom.routingId,
            epoch = prepared.epoch,
            frostSigningSessionId = sessionId,
            commitEventId = prepared.commitEvent.id,
            commitEventJson = prepared.commitEvent.toJson(),
            peerKeyPackageEventId = peerKeyPackageEventId,
            priorStateHex = prepared.staged.priorState.encodeTls().toHex(),
            pendingStateHex = prepared.staged.pendingState.encodeTls().toHex(),
            thenRotateWithout = thenRotateWithout,
            promotionOfferId = promotionOfferId,
        )
        database.governanceProposalDao().upsert(proposal)
        return proposal
    }

    /**
     * Why this device will not put its share to [statement], or null when it may.
     * Run on a statement still being asked for -- unsigned -- by every member's device
     * before its owner is asked: the same check the door will make, but for the
     * signature, so nobody signs a commit that does not say what it does. The
     * proposer's own is not checked here: it built it, and cannot process its own
     * commit to look.
     */
    suspend fun refusalOf(database: GizaDatabase, localChatRoom: LocalChatRoom, statement: Event): String? {
        val group = database.marmotEngine.groupFor(localChatRoom.routingId) ?: return "this device holds no state for the group"
        val ownProposal = database.governanceProposalDao().getById(statement.id)
        if (ownProposal != null) {
            if (group.epoch != ownProposal.epoch) return "it was signed for another moment in the group's history"
            val parsed = GovernanceStatementEvent.parse(statement) ?: return "its statement cannot be read"
            val pendingGroup = runCatching {
                MlsGroup.restore(
                    MlsGroupState.decodeTls(ownProposal.pendingStateHex.hexToByteArray()),
                    com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
                )
            }.getOrNull()
            val postDisbanded = pendingGroup?.currentGroupState()?.isDisbanded == true
            if (!postDisbanded) {
                val expectedMembers = pendingGroup?.currentMemberIdentities()?.map { it.lowercase() }?.toSet()
                    ?: ((group.currentMemberIdentities().map { it.lowercase() }.toSet() +
                        parsed.change.adds.map { it.account.lowercase() }.toSet()) -
                        parsed.change.removes.map { it.lowercase() }.toSet())
                val expectedAdmins = pendingGroup?.currentAdminIdentitiesSet()?.map { it.lowercase() }?.toSet()
                    ?: (parsed.change.admins ?: group.currentAdminIdentitiesSet()).map { it.lowercase() }.toSet()
                if (!expectedMembers.containsAll(expectedAdmins)) {
                    return "it leaves an admin who is not a member of the group"
                }
                val floor = GovernanceGate.minimumAdmins(group) ?: 1
                if (expectedAdmins.size < floor) return "it would leave fewer than $floor admins"
            }
            return null
        }
        return GovernanceGate.check(group, localChatRoom.chatRoom.id, statement, requireSignature = false).exceptionOrNull()?.message
    }

    /**
     * The group signed [signedEvents]: for each that is a statement this device
     * proposed, publish it. Called on every device that completes a signing session;
     * only the proposer's holds a [GovernanceProposal] for it.
     *
     * Returns `true` if at least one proposal's commit was queued for publishing
     * (so [onCommitConfirmed] will fire when the relay accepts it).
     */
    suspend fun onSigned(
        database: GizaDatabase,
        signedEvents: List<Event>,
        onCommitConfirmed: (suspend () -> Unit)? = null,
    ): Boolean {
        var published = false
        signedEvents.filter { it.kind == GovernanceStatementEvent.KIND }.forEach { signed ->
            val proposal = database.governanceProposalDao().getById(signed.id) ?: return@forEach
            if (proposal.stage != GovernanceProposalStage.SIGNING) return@forEach
            runCatching {
                if (publish(database, proposal, signed, onCommitConfirmed = onCommitConfirmed)) {
                    published = true
                }
            }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Signed ${signed.id.take(8)}… but could not publish it", it)
            }
        }
        return published
    }

    /**
     * Retries publishing any local `SIGNING` governance proposal whose FROST signing session
     * already completed and durably recorded its signed statement in [GroupSignedEventDao],
     * so a transient publish failure or crash after signing does not strand the signed change.
     */
    suspend fun retryPendingSigned(database: GizaDatabase) {
        database.governanceProposalDao().getAll()
            .filter { it.stage == GovernanceProposalStage.SIGNING }
            .forEach { proposal ->
                val signed = database.groupSignedEventDao().getById(proposal.id)?.toEvent() ?: return@forEach
                runCatching {
                    publish(
                        database = database,
                        proposal = proposal,
                        signed = signed,
                        onCommitConfirmed = {
                            FrostSigningManager.broadcastCompletedSignaturesIfMissing(
                                database = database,
                                sessionId = proposal.frostSigningSessionId,
                            )
                        },
                    )
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.w("Retrying publish for signed proposal ${proposal.id.take(8)}… failed: ${it.message}")
                }
            }
    }

    /**
     * Sends [signed] in a carrier and raises the publish gate with the state
     * [proposal] kept; a relay's OK on the carrier installs it. A proposal the group
     * has moved past is marked stale and said so: its commit can no longer land.
     */
    suspend fun publish(
        database: GizaDatabase,
        proposal: GovernanceProposal,
        signed: Event,
        relays: List<String> = Relays.DefaultDMRelayList.map { it.url },
        onCommitConfirmed: (suspend () -> Unit)? = null,
    ): Boolean {
        val engine = database.marmotEngine
        val routingId = proposal.routingId
        val currentProposal = database.governanceProposalDao().getById(proposal.id) ?: return false
        if (currentProposal.stage != GovernanceProposalStage.SIGNING) return false
        val room = database.chatRoomDao().findChatRoomById(currentProposal.chatRoomId) ?: return false
        val me = room.chatRoom.userPublicKey
        engine.awaitSettled(routingId)
        val live = engine.groupFor(routingId) ?: return false
        val priorState = MlsGroupState.decodeTls(currentProposal.priorStateHex.hexToByteArray())
        val liveContextMatchesPrior = live.saveState().groupContext.toTlsBytes()
            .contentEquals(priorState.groupContext.toTlsBytes())
        if (live.epoch != currentProposal.epoch || !liveContextMatchesPrior || !engine.canPrepareLocalCommit(routingId)) {
            // Atomically transition ONLY SIGNING -> STALE so a racing retry observing the winner's
            // newly-raised publish gate can NEVER regress PUBLISHED/APPLIED/DONE back to STALE.
            val markedStale = database.governanceProposalDao().markStaleIfSigning(
                id = currentProposal.id,
                updatedAt = Clock.System.now(),
            ) > 0
            if (markedStale) {
                announce(database, currentProposal.chatRoomId, me, "A change the group signed was overtaken by another before it could be sent. Propose it again")
            }
            return false
        }

        val commitRow = checkNotNull(database.marmotCommitResultDao().getMarmotCommitRequestById(currentProposal.commitEventId)) {
            "The proposed commit's parts are missing"
        }
        val pendingState = MlsGroupState.decodeTls(currentProposal.pendingStateHex.hexToByteArray())
        val commitEvent = Event.fromJson(currentProposal.commitEventJson).let {
            GroupEvent(it.id, it.pubKey, it.createdAt, it.tags, it.content, it.sig)
        }
        val validatedFramedBytes = if (
            GovernanceGate.isValidFramedCommit(
                priorState = priorState,
                framedCommitBytes = commitRow.framedCommitBytes,
                preCommitExporterSecret = commitRow.preCommitExporterSecret,
                pendingState = pendingState,
            )
        ) {
            commitRow.framedCommitBytes
        } else {
            // Legacy H5 contamination guard: pre-fix rows could store `preCommitExporterSecret`
            // inside `framedCommitBytes`. Attempt authenticated recovery from `commitEvent.content`
            // (which ChaCha20-Poly1305 encrypted the true `framedCommitBytes` at proposal creation),
            // scrubbing and healing the row if valid, or failing closed to STALE if unrecoverable.
            val recovered = runCatching {
                if (commitRow.preCommitExporterSecret.isEmpty()) {
                    null
                } else {
                    GroupEventEncryption.decrypt(commitEvent.content, commitRow.preCommitExporterSecret)
                }
            }.getOrNull()?.takeIf { candidate ->
                GovernanceGate.isValidFramedCommit(
                    priorState = priorState,
                    framedCommitBytes = candidate,
                    preCommitExporterSecret = commitRow.preCommitExporterSecret,
                    pendingState = pendingState,
                )
            }
            if (recovered == null) {
                val now = Clock.System.now()
                database.marmotCommitResultDao().upsert(
                    commitRow.copy(
                        framedCommitBytes = ByteArray(0),
                        deletedAt = now,
                        updatedAt = now,
                    ),
                )
                database.scrubFreedPages()
                val markedStale = database.governanceProposalDao().markStaleIfSigning(
                    id = currentProposal.id,
                    updatedAt = now,
                ) > 0
                if (markedStale) {
                    announce(
                        database,
                        currentProposal.chatRoomId,
                        me,
                        "A legacy proposed change had corrupted commit bytes and was discarded. Propose it again",
                    )
                }
                return false
            }
            database.marmotCommitResultDao().upsert(
                commitRow.copy(
                    framedCommitBytes = recovered,
                    updatedAt = Clock.System.now(),
                ),
            )
            database.scrubFreedPages()
            recovered
        }
        val sanitizedCommitRow = if (validatedFramedBytes === commitRow.framedCommitBytes) {
            commitRow
        } else {
            commitRow.copy(framedCommitBytes = validatedFramedBytes)
        }
        val result = CommitResult(
            commitBytes = sanitizedCommitRow.commitBytes,
            welcomeBytes = sanitizedCommitRow.welcomeBytes,
            groupInfoBytes = sanitizedCommitRow.groupInfoBytes,
            framedCommitBytes = validatedFramedBytes,
            preCommitExporterSecret = sanitizedCommitRow.preCommitExporterSecret,
        )
        val staged = MlsGroupManager.StagedCommit(
            result,
            priorState,
            MlsGroupState.decodeTls(currentProposal.pendingStateHex.hexToByteArray()),
        )
        // When a relay accepts it, the change is the group's: what has to follow it
        // -- a rotation without a member it demoted -- reads that off the row
        // (GovernanceFollowThrough). Bound strictly to the prepared obligationId inside
        // prepareEnvelopeObligation so acceptance cannot overtake it and no other operation
        // on the room can overwrite or cancel it; a restart in between is caught there too.
        val markAppliedOnConfirmed: suspend () -> Unit = {
            database.governanceProposalDao().getById(currentProposal.id)?.let { current ->
                if (current.stage == GovernanceProposalStage.PUBLISHED) {
                    database.governanceProposalDao().upsert(current.copy(stage = GovernanceProposalStage.APPLIED, updatedAt = Clock.System.now()))
                }
            }
            onCommitConfirmed?.invoke()
        }
        return sendEnvelope(
            database = database,
            chatRoomId = currentProposal.chatRoomId,
            routingId = routingId,
            me = me,
            staged = staged,
            commitEvent = commitEvent,
            commitRow = sanitizedCommitRow,
            carrierKind = GovernanceCarrierEvent.KIND,
            carrierContent = signed.toJson(),
            carrierTags = GovernanceCarrierEvent.assembleTags(currentProposal.chatRoomId),
            relays = relays,
            onConfirmed = markAppliedOnConfirmed,
            shouldPrepare = {
                database.governanceProposalDao().getById(currentProposal.id)?.stage == GovernanceProposalStage.SIGNING
            },
            beforeCommit = { carrierEventId ->
                val current = database.governanceProposalDao().getById(currentProposal.id) ?: currentProposal
                database.governanceProposalDao().upsert(
                    current.copy(
                        commitEventId = carrierEventId,
                        stage = GovernanceProposalStage.PUBLISHED,
                        updatedAt = Clock.System.now(),
                    )
                )
            },
        )
    }

    /**
     * Commits whatever members' own leaves are waiting in a governed room's pool, as
     * an admin's device does on receipt -- inside this account's own envelope (D6),
     * not bare. Nothing when nothing is waiting.
     */
    suspend fun publishOwnCommit(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        relays: List<String> = Relays.DefaultDMRelayList.map { it.url },
    ) {
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val me = localChatRoom.chatRoom.userPublicKey
        if (!engine.groupManager.hasPendingProposals(routingId) || !engine.canPrepareLocalCommit(routingId)) return
        engine.awaitSettled(routingId)
        val live = engine.groupFor(routingId) ?: return
        val prepared = prepare(live, routingId) { }
        // D6 self-leave and the narrowly validated account-internal device operation are
        // the only unsigned-by-the-room shapes. Preserve admin membership and floor invariants.
        val accountInternal = GovernanceGate.inspect(live, prepared.commitEvent)
            ?.let(GovernanceGate::isAccountInternalDeviceChange) == true
        check(
            (GovernanceChange.isExempt(live.view(), prepared.proposals) && prepared.change == GovernanceChange()) || accountInternal,
        ) {
            "Only a member's own leave or validated account-internal device change can be committed without the group's signature"
        }
        if (!prepared.postDisbanded) {
            check(prepared.postMembers.containsAll(prepared.postAdmins)) {
                "Every admin must be a current member of the group"
            }
            val floor = GovernanceGate.minimumAdmins(live) ?: 1
            check(prepared.postAdmins.size >= floor) {
                "A group with a shared key needs at least $floor admins"
            }
        }
        val commitRow = MarmotCommitResult.from(
            commitEventId = prepared.commitEvent.id,
            commitResult = prepared.staged.result,
            chatRoomId = localChatRoom.chatRoom.id,
            userPublicKey = me,
            peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
            isOneMemberInitialGroupCreation = false,
            createdAt = Instant.fromEpochSeconds(prepared.commitEvent.createdAt),
        )
        database.marmotCommitResultDao().upsert(commitRow)
        sendEnvelope(
            database = database,
            chatRoomId = localChatRoom.chatRoom.id,
            routingId = routingId,
            me = me,
            staged = prepared.staged,
            commitEvent = prepared.commitEvent,
            commitRow = commitRow,
            carrierKind = OwnCommitEvent.KIND,
            carrierContent = prepared.commitEvent.toJson(),
            carrierTags = OwnCommitEvent.assembleTags(localChatRoom.chatRoom.id, prepared.epoch),
            relays = relays,
        )
    }

    /**
     * Prepares and durably stages a same-account device commit (`AccountDevicesV1` add/remove)
     * inside an [OwnCommitEvent] envelope without publishing to relays yet.
     *
     * Returns null when the room is missing, not governed, does not require `AccountDevicesV1`,
     * or cannot currently prepare a local commit.
     */
    internal suspend fun prepareAccountInternalDeviceCommit(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        relays: List<String>,
        allowExemptSelfUpdate: Boolean = false,
        onConfirmed: (suspend () -> Unit)? = null,
        persistExtraInTransaction: (suspend (GroupEvent, MarmotPublishObligation, CommitResult) -> Unit)? = null,
        mutate: (MlsGroup) -> Unit,
    ): PreparedOwnDeviceCommit? {
        if (relays.isEmpty()) return null
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val me = localChatRoom.chatRoom.userPublicKey
        engine.ensureRestored()
        val prepared = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            if (!engine.canPrepareLocalCommit(routingId)) return@withStateTransition null
            if (!engine.inbound.convergenceStatus(routingId).allowsOutboundWork) return@withStateTransition null
            val live = engine.groupFor(routingId) ?: return@withStateTransition null
            if (!GovernanceGate.isGoverned(live)) return@withStateTransition null
            if (!AccountDevicesV1.isRequired(live.view().extensions)) return@withStateTransition null

            val candidate = prepare(live, routingId, sweepPool = false, propose = mutate)
            if (allowExemptSelfUpdate) {
                check(
                    candidate.proposals.isEmpty() &&
                        GovernanceChange.isExempt(live.view(), candidate.proposals),
                ) {
                    "Only an empty/exempt self-update can be prepared with allowExemptSelfUpdate"
                }
            } else {
                val accountInternal = GovernanceGate.isAccountInternalDeviceCommit(
                    priorState = candidate.staged.priorState,
                    framedCommitBytes = candidate.staged.result.framedCommitBytes,
                    pendingState = candidate.staged.pendingState,
                )
                check(accountInternal) {
                    "Only a validated account-internal device change can be prepared here"
                }
            }
            if (!candidate.postDisbanded) {
                check(candidate.postMembers.containsAll(candidate.postAdmins)) {
                    "Every admin must be a current member of the group"
                }
                val floor = GovernanceGate.minimumAdmins(live) ?: 1
                check(candidate.postAdmins.size >= floor) {
                    "A group with a shared key needs at least $floor admins"
                }
            }
            candidate
        } ?: return null

        val commitRow = MarmotCommitResult.from(
            commitEventId = prepared.commitEvent.id,
            commitResult = prepared.staged.result,
            chatRoomId = localChatRoom.chatRoom.id,
            userPublicKey = me,
            peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
            isOneMemberInitialGroupCreation = false,
            createdAt = Instant.fromEpochSeconds(prepared.commitEvent.createdAt),
        )
        val payload = MarmotAppEvent.build(
            pubKey = me,
            kind = OwnCommitEvent.KIND,
            content = prepared.commitEvent.toJson(),
            createdAt = Clock.System.now().epochSeconds,
            tags = OwnCommitEvent.assembleTags(localChatRoom.chatRoom.id, prepared.epoch),
        ).encodeToPayload()

        var result: PreparedOwnDeviceCommit? = null
        try {
            engine.prepareEnvelopeObligation(
                routingId = routingId,
                staged = prepared.staged,
                payload = payload,
                relays = relays,
                onConfirmed = onConfirmed,
                persistInTransaction = { carrier, obligation ->
                    listOf(prepared.commitEvent, carrier).forEach { event ->
                        database.nostrEventDao().upsert(
                            NostrEvent(
                                id = event.id,
                                createdAt = Instant.fromEpochSeconds(event.createdAt),
                                content = event.content,
                                sig = event.sig,
                                tags = event.tags,
                                kind = event.kind,
                                pubKey = event.pubKey,
                            ),
                        )
                        database.marmotGroupEventDao().upsert(
                            MarmotGroupEvent(
                                id = event.id,
                                createdAt = Instant.fromEpochSeconds(event.createdAt),
                                encryptedContent = event.encryptedContent(),
                                publicKey = event.pubKey,
                                userPublicKey = me,
                                expiresAt = null,
                                chatRoomId = localChatRoom.chatRoom.id,
                                signature = event.sig,
                            ),
                        )
                    }
                    database.marmotCommitResultDao().upsert(
                        commitRow.copy(
                            id = carrier.id,
                            obligationId = obligation.obligationId,
                            createdAt = Instant.fromEpochSeconds(carrier.createdAt),
                        ),
                    )
                    persistExtraInTransaction?.invoke(carrier, obligation, prepared.staged.result)
                    database.broadcastNostrEventRequestDao().insert(
                        relays.map { BroadcastNostrEventRequest(nostrEventId = carrier.id, relayURL = it) },
                    )
                    result = PreparedOwnDeviceCommit(
                        carrier = carrier,
                        obligationId = obligation.obligationId,
                        welcomeBytes = prepared.staged.result.welcomeBytes,
                        commitEventId = prepared.commitEvent.id,
                    )
                },
            )
        } catch (_: MarmotCommitPendingException) {
            return null
        } catch (_: MarmotConvergencePendingException) {
            return null
        } catch (_: MarmotMissingChatGroupException) {
            return null
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Live group state changed") == true) {
                return null
            }
            throw e
        }
        return result
    }

    /**
     * Prepares and durably stages an exempt leaf-capability refresh commit (`stageLeafRefresh`)
     * inside an [OwnCommitEvent] (`kind:30371`) envelope for a governed current-profile room
     * whose own leaf is missing one or more components in [GIZA_ORDINARY_SUPPORTED_COMPONENTS].
     *
     * Does NOT require `AccountDevicesV1` to already be enabled on the room, because advertising
     * `0x800d` on every member's leaf is a prerequisite for enabling it.
     */
    internal suspend fun prepareExemptLeafRefreshCommit(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        relays: List<String>,
        onConfirmed: (suspend () -> Unit)? = null,
        /** A self-update: commit even when the leaf lacks nothing (MarmotOutboundDao.refreshOwnLeafCapabilities). */
        force: Boolean = false,
    ): PreparedOwnDeviceCommit? {
        if (relays.isEmpty()) return null
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val me = localChatRoom.chatRoom.userPublicKey
        engine.ensureRestored()
        // Made before the transition, which it must not hold while it signs (docs/post-quantum-ciphersuites.md, Phase 1).
        val pqProof = engine.ownLeafPqProof(routingId)
        val (staged, commitEvent, epoch) = engine.withStateTransition(allowDuringDeferredConvergenceReset = false) {
            if (!engine.canPrepareLocalCommit(routingId)) return@withStateTransition null
            if (!engine.inbound.convergenceStatus(routingId).allowsOutboundWork) return@withStateTransition null
            val live = engine.groupFor(routingId) ?: return@withStateTransition null
            if (!GovernanceGate.isGoverned(live)) return@withStateTransition null
            if (!live.isLocalMember()) return@withStateTransition null
            val state = live.currentGroupState()
            if (!state.isCurrentProfile || state.isDisbanded) return@withStateTransition null
            if (DeviceRosterRules.rosterOf(live.view().extensions) != null) return@withStateTransition null
            if (!force && !engine.ownLeafNeedsRefresh(routingId)) return@withStateTransition null
            if (live.saveState().pendingProposals.isNotEmpty()) {
                logger.w(
                    "Skipping exempt leaf refresh for ${localChatRoom.chatRoom.id.take(8)}…: " +
                        "pending proposal pool is non-empty",
                )
                return@withStateTransition null
            }

            val proof = pqProof?.takeIf { (_, key) -> engine.groupManager.ownLeafSignatureKey(routingId)?.contentEquals(key) == true }?.first
            if (pqProof != null && proof == null) return@withStateTransition null
            val candidate = try {
                engine.groupManager.stageLeafRefresh(routingId, proof)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                logger.w("Skipping leaf refresh for ${localChatRoom.chatRoom.id.take(8)}…: ${e.message}")
                return@withStateTransition null
            }
            if (!isValidExemptLeafRefresh(live, candidate)) {
                logger.w(
                    "Refusing local exempt leaf refresh for ${localChatRoom.chatRoom.id.take(8)}…: " +
                        "staged commit failed exempt invariant validation",
                )
                return@withStateTransition null
            }
            val innerCommitEvent: GroupEvent = NostrSignerInternal(KeyPair()).sign(
                GroupEvent.build(
                    encryptedContentBase64 = GroupEventEncryption.encrypt(
                        candidate.result.framedCommitBytes,
                        candidate.result.preCommitExporterSecret,
                    ),
                    nostrGroupId = routingId,
                ),
            )
            Triple(candidate, innerCommitEvent, live.epoch)
        } ?: return null

        val commitRow = MarmotCommitResult.from(
            commitEventId = commitEvent.id,
            commitResult = staged.result,
            chatRoomId = localChatRoom.chatRoom.id,
            userPublicKey = me,
            peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
            isOneMemberInitialGroupCreation = false,
            createdAt = Instant.fromEpochSeconds(commitEvent.createdAt),
        )
        val payload = MarmotAppEvent.build(
            pubKey = me,
            kind = OwnCommitEvent.KIND,
            content = commitEvent.toJson(),
            createdAt = Clock.System.now().epochSeconds,
            tags = OwnCommitEvent.assembleTags(localChatRoom.chatRoom.id, epoch),
        ).encodeToPayload()

        var result: PreparedOwnDeviceCommit? = null
        try {
            engine.prepareEnvelopeObligation(
                routingId = routingId,
                staged = staged,
                payload = payload,
                relays = relays,
                onConfirmed = onConfirmed,
                persistInTransaction = { carrier, obligation ->
                    listOf(commitEvent, carrier).forEach { event ->
                        database.nostrEventDao().upsert(
                            NostrEvent(
                                id = event.id,
                                createdAt = Instant.fromEpochSeconds(event.createdAt),
                                content = event.content,
                                sig = event.sig,
                                tags = event.tags,
                                kind = event.kind,
                                pubKey = event.pubKey,
                            ),
                        )
                        database.marmotGroupEventDao().upsert(
                            MarmotGroupEvent(
                                id = event.id,
                                createdAt = Instant.fromEpochSeconds(event.createdAt),
                                encryptedContent = event.encryptedContent(),
                                publicKey = event.pubKey,
                                userPublicKey = me,
                                expiresAt = null,
                                chatRoomId = localChatRoom.chatRoom.id,
                                signature = event.sig,
                            ),
                        )
                    }
                    database.marmotCommitResultDao().upsert(
                        commitRow.copy(
                            id = carrier.id,
                            obligationId = obligation.obligationId,
                            createdAt = Instant.fromEpochSeconds(carrier.createdAt),
                        ),
                    )
                    database.broadcastNostrEventRequestDao().insert(
                        relays.map { BroadcastNostrEventRequest(nostrEventId = carrier.id, relayURL = it) },
                    )
                    result = PreparedOwnDeviceCommit(
                        carrier = carrier,
                        obligationId = obligation.obligationId,
                        welcomeBytes = staged.result.welcomeBytes,
                        commitEventId = commitEvent.id,
                    )
                },
            )
        } catch (_: MarmotCommitPendingException) {
            return null
        } catch (_: MarmotConvergencePendingException) {
            return null
        } catch (_: MarmotMissingChatGroupException) {
            return null
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Live group state changed") == true) {
                return null
            }
            throw e
        }
        return result
    }

    /**
     * Puts a commit on the wire inside an envelope: the envelope as an application
     * message at the commit's epoch, then the publish gate raised with the staged
     * state, the commit filed as the event it is -- so the envelope coming back is
     * known for this device's own -- and the relay's OK on the envelope made the
     * commit's confirmation, as `publishCommit` does for a bare one.
     */
    private suspend fun sendEnvelope(
        database: GizaDatabase,
        chatRoomId: String,
        routingId: HexKey,
        me: HexKey,
        staged: MlsGroupManager.StagedCommit,
        commitEvent: GroupEvent,
        commitRow: MarmotCommitResult,
        carrierKind: Int,
        carrierContent: String,
        carrierTags: Array<Array<String>>,
        relays: List<String>,
        onConfirmed: (suspend () -> Unit)? = null,
        shouldPrepare: (suspend () -> Boolean)? = null,
        beforeCommit: (suspend (HexKey) -> Unit)? = null,
    ): Boolean {
        val engine = database.marmotEngine
        val payload = MarmotAppEvent.build(
            pubKey = me,
            kind = carrierKind,
            content = carrierContent,
            createdAt = Clock.System.now().epochSeconds,
            tags = carrierTags,
        ).encodeToPayload()
        return engine.prepareEnvelopeObligation(
            routingId = routingId,
            staged = staged,
            payload = payload,
            relays = relays,
            onConfirmed = onConfirmed,
            shouldPrepare = shouldPrepare,
            persistInTransaction = { carrier, obligation ->
                listOf(commitEvent, carrier).forEach { event ->
                    database.nostrEventDao().upsert(
                        NostrEvent(
                            id = event.id, createdAt = Instant.fromEpochSeconds(event.createdAt), content = event.content,
                            sig = event.sig, tags = event.tags, kind = event.kind, pubKey = event.pubKey,
                        )
                    )
                    database.marmotGroupEventDao().upsert(
                        MarmotGroupEvent(
                            id = event.id, createdAt = Instant.fromEpochSeconds(event.createdAt), encryptedContent = event.encryptedContent(),
                            publicKey = event.pubKey, userPublicKey = me, expiresAt = null, chatRoomId = chatRoomId, signature = event.sig,
                        )
                    )
                }
                database.marmotCommitResultDao().upsert(
                    commitRow.copy(id = carrier.id, obligationId = obligation.obligationId, createdAt = Instant.fromEpochSeconds(carrier.createdAt))
                )
                database.broadcastNostrEventRequestDao().insert(relays.map { BroadcastNostrEventRequest(nostrEventId = carrier.id, relayURL = it) })
                beforeCommit?.invoke(carrier.id)
            },
        ) != null
    }

    // --- The changes, as the proposals a copy of the group is given ----------------

    /** Removing the member at [leafIndex], and their admin entry in the same commit when [admins] names [member]. */
    fun removal(leafIndex: Int, member: HexKey, admins: Set<HexKey>): (MlsGroup) -> Unit =
        removal(listOf(leafIndex), member, admins)

    /** Removing every leaf of one account, never just its first matching leaf. */
    fun removal(leafIndices: Collection<Int>, member: HexKey, admins: Set<HexKey>): (MlsGroup) -> Unit = { copy ->
        leafIndices.distinct().sorted().forEach(copy::proposeRemove)
        if (member in admins) {
            copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(admins - member).encode())
        }
    }

    /** Adding the holder of [keyPackageBytes]. */
    fun addition(keyPackageBytes: ByteArray): (MlsGroup) -> Unit = { copy -> copy.proposeAdd(keyPackageBytes) }

    /** Ending the group, as the library's own disband does: everyone else removed, this device its last admin. */
    val disbanding: (MlsGroup) -> Unit = { copy ->
        copy.proposeAppDataUpdate(GroupLifecycleV1.COMPONENT_ID, GroupLifecycleV1.DISBANDED.encode())
        copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1(listOf(checkNotNull(copy.memberIdentity(copy.leafIndex)))).encode())
        for ((leafIndex, _) in copy.members()) {
            if (leafIndex != copy.leafIndex) copy.proposeRemove(leafIndex)
        }
    }

    /** Agreeing the group can be disbanded, as the library's enablement does: the lifecycle component required, and active. */
    val enablingDisbanding: (MlsGroup) -> Unit = { copy ->
        val dictionary = copy.appDataDictionary()
        val required = ComponentsList.supportedOrRequired(dictionary).toMutableSet()
        required.add(GroupLifecycleV1.COMPONENT_ID)
        copy.proposeAppDataUpdate(ComponentsList.APP_COMPONENTS_ID, ComponentsList.encode(required))
        if (dictionary[GroupLifecycleV1.COMPONENT_ID] == null) {
            copy.proposeAppDataUpdate(GroupLifecycleV1.COMPONENT_ID, GroupLifecycleV1.ACTIVE.encode())
        }
    }

    /**
     * "Allow peer-to-peer files" set to [allowed]: the group's media policy with `webtorrent-v1`
     * added or taken off, the rest of it kept, read from the state the commit is built on.
     * docs/p2p-media-webtorrent.md, D6.
     */
    fun peerToPeerFiles(allowed: Boolean): (MlsGroup) -> Unit = { group ->
        val policy = checkNotNull(GroupMediaPolicy.change(group.currentGroupState().encryptedMedia, allowed)) {
            "The group already says this"
        }
        group.proposeAppDataUpdate(EncryptedMediaPolicyV2.COMPONENT_ID, policy)
    }

    /** Requiring `marmot.group.account-devices.v1` (`0x800d`) and clearing any stale GroupContext entry for it. */
    val enablingAccountDevices: (MlsGroup) -> Unit = { copy ->
        check(!AccountDevicesV1.isRequired(copy.extensions)) { "This group already requires multi-device support" }
        val dictionary = copy.appDataDictionary()
        val required = ComponentsList.supportedOrRequired(dictionary).toMutableSet()
        required.add(AccountDevicesV1.COMPONENT_ID)
        copy.proposeAppDataUpdate(ComponentsList.APP_COMPONENTS_ID, ComponentsList.encode(required))
        if (dictionary.contains(AccountDevicesV1.COMPONENT_ID)) {
            copy.proposeAppDataRemoval(AccountDevicesV1.COMPONENT_ID)
        }
    }

    private suspend fun announce(database: GizaDatabase, chatRoomId: String, me: HexKey, content: String) {
        database.chatMessageDao().upsert(
            ChatMessage(
                content = content,
                messageType = ChatMessage.TYPE_CHANGE_NOT_APPLIED,
                chatRoomId = chatRoomId,
                senderPublicKey = me,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                createdAt = Clock.System.now(),
            )
        )
    }

    private fun isValidExemptLeafRefresh(
        live: MlsGroup,
        staged: MlsGroupManager.StagedCommit,
    ): Boolean {
        if (staged.priorState.pendingProposals.isNotEmpty()) return false
        if (staged.result.welcomeBytes != null) return false
        if (!GovernanceGate.isValidFramedCommit(
                priorState = staged.priorState,
                framedCommitBytes = staged.result.framedCommitBytes,
                preCommitExporterSecret = staged.result.preCommitExporterSecret,
                pendingState = staged.pendingState,
            )
        ) {
            return false
        }
        if (!hasEmptyCommitProposals(staged.priorState, staged.result.framedCommitBytes)) {
            return false
        }
        val afterGroup = runCatching { MlsGroup.restore(staged.pendingState, MarmotGroupPolicy) }.getOrNull() ?: return false
        if (afterGroup.epoch != live.epoch + 1L) return false
        if (afterGroup.view().extensions != live.view().extensions) return false
        val beforeMembers = live.currentMemberIdentities().map { it.lowercase() }.toSet()
        val postMembers = afterGroup.currentMemberIdentities().map { it.lowercase() }.toSet()
        if (beforeMembers != postMembers) return false
        val beforeAdmins = live.currentAdminIdentitiesSet().map { it.lowercase() }.toSet()
        val postAdmins = afterGroup.currentAdminIdentitiesSet().map { it.lowercase() }.toSet()
        if (beforeAdmins != postAdmins) return false
        if (!postMembers.containsAll(postAdmins)) return false
        val floor = GovernanceGate.minimumAdmins(live) ?: 1
        return postAdmins.size >= floor
    }

    private fun hasEmptyCommitProposals(
        priorState: MlsGroupState,
        framedCommitBytes: ByteArray,
    ): Boolean = runCatching {
        val topReader = TlsReader(framedCommitBytes)
        val message = MlsMessage.decodeTls(topReader)
        if (topReader.hasRemaining) return@runCatching false
        val commit = when (message.wireFormat) {
            WireFormat.PUBLIC_MESSAGE -> {
                val pubReader = TlsReader(message.payload)
                val pub = PublicMessage.decodeTls(pubReader)
                if (pubReader.hasRemaining || pub.contentType != ContentType.COMMIT) return@runCatching false
                if (pub.sender.senderType != SenderType.MEMBER) return@runCatching false
                val commitReader = TlsReader(pub.content)
                Commit.decodeTls(commitReader).also {
                    if (commitReader.hasRemaining) return@runCatching false
                }
            }
            WireFormat.PRIVATE_MESSAGE -> {
                val privReader = TlsReader(message.payload)
                val priv = PrivateMessage.decodeTls(privReader)
                if (privReader.hasRemaining || priv.contentType != ContentType.COMMIT) return@runCatching false
                val beforeGroup = MlsGroup.restore(priorState, MarmotGroupPolicy)
                val suite = beforeGroup.cipherSuite
                val senderData = PrivateMessageCodec.openSenderData(priv, priorState.epochSecrets.senderDataSecret, suite)
                val secretTree = SecretTree(priorState.encryptionSecret, beforeGroup.view().leafCount, suite = suite)
                val keyNonce = secretTree.handshakeKeyNonceForGeneration(senderData.leafIndex, senderData.generation)
                val opened = PrivateMessageCodec.openContent(priv, senderData, keyNonce, suite)
                if (opened.content.contentType != ContentType.COMMIT) return@runCatching false
                if (opened.content.sender.senderType != SenderType.MEMBER) return@runCatching false
                opened.content.commit()
            }
            else -> return@runCatching false
        }
        commit.proposals.isEmpty()
    }.getOrDefault(false)

    private fun MlsGroup.currentAdminIdentitiesSet(): Set<HexKey> =
        com.vitorpamplona.marmot.groups.MarmotGroupPolicy.adminIdentitiesIn(extensions)
}
