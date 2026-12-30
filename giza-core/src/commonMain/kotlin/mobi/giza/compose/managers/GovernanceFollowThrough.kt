package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.frost.PromotionEvents
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.types.ShareStanding

/**
 * What a governed room's signed changes need after they land, taken by the device
 * that proposed them, which holds the key pair those steps need.
 * docs/member-admin-promotion.md, Phases 8 and 9.
 *
 * Runs beside `CeremonyFollowThrough`, for the same reason: it needs the active key
 * pair and stops with it. Each pass reads everything again from the database, so a
 * step interrupted halfway, or a change that landed while the app was closed, is
 * taken on the next one.
 */
object GovernanceFollowThrough {
    private val logger = Logger.withTag("GovernanceFollowThrough")
    private val mutex = Mutex()

    /** Follows this device's proposals until cancelled. */
    suspend fun observe(database: GizaDatabase, keyPair: KeyPair, hostKeySeed: ByteArray? = keyPair.privKey) {
        combine(
            database.governanceProposalDao().observeAll(),
            database.marmotInnerEventDao().observeCountByKinds(listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT, PromotionEvents.HANDOVER, PromotionEvents.STEP_DOWN)),
            database.groupSignedEventDao().observeByKind(GroupKeyStateEvent.KIND),
            database.groupSignedEventDao().observeByKind(GovernanceStatementEvent.KIND),
            // A rotation abandoned or failed releases what waited on it, with no key state filed.
            // This profile's: the pass acts as it, and another profile's rotation holds nothing of its.
            database.shareRefreshDao().observeRunningCount(keyPair.pubKey.toHexKey()),
        ) { _, _, _, _, _ -> Unit }
            .conflate()
            .collect {
                try {
                    pass(database, keyPair, hostKeySeed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.e("A governance follow-through pass failed", e)
                }
            }
    }

    /** One pass over everything owed. */
    suspend fun pass(database: GizaDatabase, keyPair: KeyPair, hostKeySeed: ByteArray? = keyPair.privKey) = mutex.withLock {
        // Retry any signed governance proposal whose initial publish failed after FROST completion.
        GovernanceManager.retryPendingSigned(database)
        // Crash recovery: if a governance commit confirmed (or was terminally rejected) but the
        // deferred 30324 signature was interrupted before queueing, broadcast it now.
        database.governanceProposalDao().getAll().filter { proposal ->
            proposal.stage == GovernanceProposalStage.APPLIED ||
                proposal.stage == GovernanceProposalStage.DONE ||
                (proposal.stage == GovernanceProposalStage.PUBLISHED &&
                    ((database.marmotEngine.groupFor(proposal.routingId)?.epoch ?: 0) > proposal.epoch ||
                        database.marmotCommitResultDao().getMarmotCommitRequestById(proposal.commitEventId)?.let { row ->
                            row.rejectedObligationBytes != null || row.deletedAt != null
                        } == true))
        }.forEach { proposal ->
            runCatching {
                FrostSigningManager.broadcastCompletedSignaturesIfMissing(database, proposal.frostSigningSessionId)
            }.onFailure {
                if (it is CancellationException) throw it
                logger.w("Couldn't backfill signature for ${proposal.frostSigningSessionId.take(8)}…: ${it.message}")
            }
        }
        rotationsOwed(database).forEach { proposal -> rotateAway(database, keyPair, proposal, hostKeySeed) }
        // The group's inbox key, made over admins the room no longer has (docs/group-inbox.md,
        // D14). After the share rotation above, which its refusal waits on.
        hostKeySeed?.let { secret ->
            runCatching { InboxRotation.pass(database, keyPair.pubKey.toHexKey(), secret) }
                .onFailure { if (it is CancellationException) throw it; logger.w("An inbox rotation pass failed: ${it.message}") }
        }
        val me = keyPair.pubKey.toHexKey()
        val privateKey = hostKeySeed ?: return@withLock

        // Phase 8, the device that offered: an accepted offer is proposed for the
        // group's signature, once; a promotion that landed is handed over.
        PromotionManager.acceptedOffers(database, me).forEach { (offer, acceptance) ->
            if (offer.id in failedOffers) return@forEach
            val room = database.chatRoomDao().findChatRoomById(offer.chatRoomId) ?: return@forEach
            // Waits while the shares are being rotated, rather than failing -- a first
            // promotion's own rotation included -- and is proposed on the pass after
            // (docs/admin-change-rotation.md, A7 and Phase 6).
            if (!PromotionManager.readyToPropose(database, room, me, offer)) return@forEach
            runCatching { PromotionManager.propose(database, room, me, offer, acceptance) }.onFailure {
                if (it is CancellationException) throw it
                failedOffers += offer.id
                logger.w("Couldn't propose the promotion ${offer.id.take(8)}…: ${it.message}")
                announce(database, offer.chatRoomId, me, "Couldn't ask the group to make them an admin: ${it.message}")
            }
        }
        // An admin who asked to step down, when this device is the one to propose it.
        PromotionManager.followStepDowns(database, me)

        PromotionManager.handoversOwed(database).forEach { proposal ->
            runCatching { PromotionManager.handover(database, proposal, me) }.onFailure {
                if (it is CancellationException) throw it
                logger.w("Couldn't hand over ${proposal.id.take(8)}…: ${it.message}")
            }
        }

        // Phase 8, the new admin's device: a handover is checked and taken.
        PromotionManager.handoversToMe(database, me).forEach { handover ->
            if (handover.id in failedHandovers) return@forEach
            val room = database.chatRoomDao().findChatRoomById(handover.chatRoomId) ?: return@forEach
            runCatching { PromotionManager.takeHandover(database, room, me, privateKey, handover) }.onFailure {
                if (it is CancellationException) throw it
                failedHandovers += handover.id
                logger.w("Couldn't take the handover ${handover.id.take(8)}…: ${it.message}")
            }
        }

        // Defense-in-depth: peers who missed 30324 still see HANDOVER in the room and can
        // verify & apply its group-signed keyState so their share table includes the new admin.
        runCatching { PromotionManager.applyPeerHandoverKeyStates(database, me) }.onFailure {
            if (it is CancellationException) throw it
            logger.w("Couldn't apply peer handover key states: ${it.message}")
        }

        // Replay any share-repair REQUEST/SHARE/SIGMA/DONE events that arrived before the
        // group's extended key-share table or before the REQUEST itself.
        runCatching { ShareRepairManager.replayPending(database, me, privateKey) }.onFailure {
            if (it is CancellationException) throw it
            logger.w("Couldn't replay pending share repairs: ${it.message}")
        }
    }

    /** Offers and handovers that failed once in this process: not retried on every pass. */
    private val failedOffers = mutableSetOf<HexKey>()
    private val failedHandovers = mutableSetOf<HexKey>()

    /**
     * This device's changes that have landed and owe a rotation without a member
     * they demoted or removed (Phase 9). Landed means a relay accepted it -- marked
     * [GovernanceProposalStage.APPLIED] -- or, for one confirmed while this device
     * was not watching, that the group is past its epoch and no longer names the
     * member an admin, or no longer holds them at all.
     */
    suspend fun rotationsOwed(database: GizaDatabase): List<GovernanceProposal> =
        database.governanceProposalDao().getAll().filter { proposal ->
            val member = proposal.thenRotateWithout ?: return@filter false
            when (proposal.stage) {
                GovernanceProposalStage.APPLIED -> true
                GovernanceProposalStage.PUBLISHED -> {
                    val group = database.marmotEngine.groupFor(proposal.routingId) ?: return@filter false
                    group.epoch > proposal.epoch &&
                        (member !in group.currentAdminIdentities() || member !in group.currentMemberIdentities())
                }
                else -> false
            }
        }

    /**
     * Starts the rotation without [proposal]'s member, and marks it done either way:
     * a rotation that could not start -- one already running, a holder this device
     * cannot reach -- is said in the room, and the Shares section offers it from
     * there, as it does after any removal.
     */
    private suspend fun rotateAway(database: GizaDatabase, keyPair: KeyPair, proposal: GovernanceProposal, hostKeySeed: ByteArray? = keyPair.privKey) {
        val member = proposal.thenRotateWithout ?: return
        val room = database.chatRoomDao().findChatRoomById(proposal.chatRoomId) ?: return
        val me = keyPair.pubKey.toHexKey()
        // Another profile on the phone runs this pass over the same table. The change is the room
        // holder's, and rotating as anyone else fails and marks it done for good, so it waits for
        // that profile's own pass (docs/two-profiles-in-one-group.md).
        if (!room.chatRoom.userPublicKey.equals(me, ignoreCase = true)) return
        val privateKey = hostKeySeed ?: return
        val failure = runCatching {
            val rotation = ShareRefreshManager.proposeWithout(database, room, me, privateKey, member)
            // A rotation already running is handed back. If it was proposed before
            // the change and deals to the member, it is not the one owed: it would
            // leave them a live share of the next generation
            // (docs/admin-change-rotation.md, H1).
            val id = ShareGenerations.at(database, database.dkgSessionDao().getSessionById(rotation.dkgSessionId, rotation.userPublicKey)!!, rotation.baseGeneration)
                ?.signerIds?.get(member)
            check(id == null || rotation.withheldStandings()[id] == ShareStanding.RETIRED) {
                "a rotation that still deals to them was already running"
            }
        }.exceptionOrNull()
        if (failure is CancellationException) throw failure
        database.governanceProposalDao().upsert(proposal.copy(stage = GovernanceProposalStage.DONE, updatedAt = Clock.System.now()))
        if (failure != null) {
            logger.w("Could not rotate ${member.take(8)}… away after ${proposal.id.take(8)}…: ${failure.message}")
            announce(database, proposal.chatRoomId, me, "Couldn't start rotating the shares without a member who is no longer an admin: ${failure.message}. Rotate them from the Shares section")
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
}
