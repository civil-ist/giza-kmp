package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.frost.FrostReducedEnrollment
import fr.acinq.bitcoin.crypto.frost.ReducedEnrollmentMessage
import fr.acinq.bitcoin.crypto.frost.ReducedShareAggregation
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.ShareRepairMessage
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.ShareRepairEvents

/**
 * Re-enrollment: brings a participant id a refresh left stale back to the
 * generation the group signs with, by reduced FROST enrollment in repair mode
 * (docs/frost-share-refresh.md, Phase 10).
 *
 * The target gets its point on the NEW polynomial, which its old device never
 * had -- so a repair after a refresh is how a member comes back without bringing
 * back anything a lost or removed device still holds. Two cases share this code:
 * - **10a**, the same identity, which missed the refresh;
 * - **10b**, a new identity at the id, which the group binds with a signed key
 *   state first ([GroupKeyStateManager.proposeRebind]). Until that binding is on
 *   file, a request waits in [ShareRepairStage.AWAITING_BINDING]: a repair to an
 *   identity the group has not bound is a repair to whoever asked.
 *
 * t live helpers run it. Their round-1.1 shares and round-1.2 sums are raw
 * additive shares, so each travels encrypted with NIP-44 between the sender's and
 * the recipient's ChillDKG host keys -- confidential to the two of them, and
 * authenticated by the same token. The target checks the result against the
 * public share the group signed (never one the helpers supply) and proves it
 * holds it with a Schnorr signature by the share over the session id; every
 * device checks that proof against the same public share before marking the id
 * live.
 */
object ShareRepairManager {
    private val logger = Logger.withTag("ShareRepairManager")

    internal var beforeEnrollmentEffectForTest: (suspend (sessionId: String, kind: Kind) -> Unit)? = null

    /**
     * Asks to bring back [targetId] -- this device's own stale id when null -- at
     * the generation the group signs with, with the first t live ids as helpers.
     */
    suspend fun requestRepair(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        key: DkgSession,
        targetId: Int? = null,
        nParticipants: Int? = null,
    ): ShareRepairSession {
        val sessionId = RandomInstance.bytes(32).toHex()
        val leadership = DeviceCeremonyLeadership.pinShareRepairTargetLeaderIfUnset(
            database = database,
            userPublicKey = userPublicKey,
            key = key,
            repairSessionId = sessionId,
        )
        if (!leadership.isLeader) {
            throw IllegalStateException((leadership as CeremonyLeadership.Passive).passiveMessage())
        }
        if (nParticipants == null) {
            return requestRepairLocked(
                database = database,
                localChatRoom = localChatRoom,
                userPublicKey = userPublicKey,
                nostrPrivateKey = nostrPrivateKey,
                key = key,
                targetId = targetId,
                nParticipants = null,
                sessionId = sessionId,
            )
        }
        PromotionManager.ensureAdminsReady(database)
        return database.marmotEngine.withStateTransition {
            check(isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, userPublicKey)) {
                "Only a current admin may request enrollment"
            }
            database.withWriteTransaction {
                requestRepairLocked(
                    database = database,
                    localChatRoom = localChatRoom,
                    userPublicKey = userPublicKey,
                    nostrPrivateKey = nostrPrivateKey,
                    key = key,
                    targetId = targetId,
                    nParticipants = nParticipants,
                    sessionId = sessionId,
                )
            }
        }
    }

    internal suspend fun requestRepairLocked(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        key: DkgSession,
        targetId: Int? = null,
        nParticipants: Int? = null,
        sessionId: HexKey,
    ): ShareRepairSession {
        val leadership = DeviceCeremonyLeadership.resolveForShareRepairTarget(
            database = database,
            userPublicKey = userPublicKey,
            key = key,
            repairSessionId = sessionId,
        )
        if (!leadership.isLeader) {
            throw IllegalStateException((leadership as CeremonyLeadership.Passive).passiveMessage())
        }
        check(DeviceCeremonyLeadership.hasOwnSessionPin(database, userPublicKey, sessionId)) {
            "Repair session $sessionId must be durably pinned before emitting REQUEST"
        }
        require(key.stage == DkgRitualStage.COMPLETE) { "Ceremony ${key.id} has not produced a key" }
        val shares = ShareGenerations.active(database, key)
        val id = targetId ?: shares.roster.firstOrNull { it.memberPublicKey == userPublicKey }?.participantId
            ?: throw IllegalStateException("This identity holds no id in the key; name the id to be repaired")
        val entry = shares.roster.firstOrNull { it.participantId == id } ?: throw IllegalStateException("Id $id is not in the key")
        val isOwnMissingLiveShare = targetId == null &&
            entry.standing == ShareStanding.LIVE &&
            entry.memberPublicKey.equals(userPublicKey, ignoreCase = true) &&
            shares.secretShare == null &&
            DeviceCeremonyLeadership.hasNoOtherEligibleCustodianFor(database, userPublicKey, key, shares.generation)
        check(entry.standing == ShareStanding.STALE || isOwnMissingLiveShare) {
            "Id $id is ${entry.standing.name.lowercase()}, and only a stale id (or a locally missing live share with no active custodian) is repaired"
        }
        val helpers = shares.roster
            .filter { it.standing == ShareStanding.LIVE && it.participantId != id }
            .map { it.participantId }
            .sorted()
            .take(key.threshold)
        check(helpers.size >= key.threshold) { "Only ${helpers.size} members hold live shares; a repair needs ${key.threshold}" }
        val hostPublicKey = ChillDkgRitualManager.deriveHostPublicKey(nostrPrivateKey).value.toHex()

        val session = ShareRepairSession(
            id = sessionId,
            chatRoomId = localChatRoom.chatRoom.id,
            dkgSessionId = key.id,
            generation = shares.generation,
            targetId = id,
            targetPublicKey = userPublicKey,
            targetHostPublicKey = hostPublicKey,
            helperIds = helpers.joinToString(","),
            userPublicKey = userPublicKey,
            stage = if (isBound(entry, userPublicKey, hostPublicKey)) ShareRepairStage.COLLECTING else ShareRepairStage.AWAITING_BINDING,
            sessionRandom = RandomInstance.bytes(32).toHex(),
            nParticipants = nParticipants,
        )
        database.shareRepairDao().upsert(session)
        announce(
            database, session, ChatMessage.TYPE_SHARE_REPAIR_REQUESTED,
            if (nParticipants != null) "asked to be given a share of the group's key." else "asked to be brought back into the group's signing.",
            userPublicKey,
            Clock.System.now(),
        )
        broadcast(
            database, localChatRoom, userPublicKey, ShareRepairEvents.REQUEST, "",
            arrayOf(
                arrayOf(ShareRepairEvents.SESSION_TAG, session.id),
                arrayOf(ShareRepairEvents.KEY_TAG, key.id),
                arrayOf(ShareRepairEvents.GENERATION_TAG, shares.generation.toString()),
                arrayOf(ShareRepairEvents.TARGET_TAG, id.toString()),
                arrayOf(ShareRepairEvents.HELPERS_TAG, session.helperIds),
                arrayOf(ShareRepairEvents.HOST_KEY_TAG, hostPublicKey),
            ) + listOfNotNull(nParticipants?.let { arrayOf(ShareRepairEvents.N_TAG, it.toString()) })
        )
        return session
    }

    private suspend fun <T> withAuthorizedEnrollmentEffect(
        database: GizaDatabase,
        chatRoomId: String,
        session: ShareRepairSession,
        effectKind: Kind,
        denialMessage: String,
        block: suspend () -> T,
    ): T {
        if (session.nParticipants == null) return block()
        beforeEnrollmentEffectForTest?.invoke(session.id, effectKind)
        PromotionManager.ensureAdminsReady(database)
        return database.marmotEngine.withStateTransition {
            if (!isCurrentEnrollmentAdmin(database, chatRoomId, session.targetPublicKey)) {
                throw IllegalStateException(denialMessage)
            }
            database.withWriteTransaction {
                block()
            }
        }
    }

    private fun isBound(entry: ShareGenerations.RosterEntry, memberPublicKey: HexKey, hostPublicKey: HexKey): Boolean =
        entry.memberPublicKey == memberPublicKey && entry.hostPublicKey.equals(hostPublicKey, ignoreCase = true)

    private suspend fun isCurrentEnrollmentAdmin(
        database: GizaDatabase,
        chatRoomId: String,
        targetPublicKey: HexKey,
    ): Boolean {
        val currentAdmins = PromotionManager.currentAdminsForHandover(database, chatRoomId) ?: return false
        return targetPublicKey.lowercase() in currentAdmins
    }

    /** Feeds one inbound repair message in and advances. Safe to call twice. */
    suspend fun processRepairPayload(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        val sessionId = ShareRepairEvents.parseSessionId(innerEvent.tags) ?: return
        val isRequest = innerEvent.kind == ShareRepairEvents.REQUEST
        val session = if (isRequest) {
            acceptRequest(database, localChatRoom, innerEvent, sessionId, userPublicKey)
        } else {
            database.shareRepairDao().getSessionById(sessionId, userPublicKey)
        } ?: return
        if (session.chatRoomId != localChatRoom.chatRoom.id) return
        if (isRequest) replayStoredMessages(database, session)
        if (session.stage == ShareRepairStage.FAILED || session.stage == ShareRepairStage.COMPLETE) return

        record(database, session, innerEvent)
        advance(database, localChatRoom, session.id, session.userPublicKey, nostrPrivateKey)
    }

    /**
     * Replays stored `REQUEST`, `SHARE`, `SIGMA`, and `DONE` repair events whose
     * prerequisites (such as an extended public-share table or an out-of-order
     * `REQUEST`) have since arrived.
     */
    suspend fun replayPending(
        database: GizaDatabase,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        database.marmotInnerEventDao().getByKinds(listOf(ShareRepairEvents.REQUEST)).forEach { request ->
            val sessionId = ShareRepairEvents.parseSessionId(request.tags) ?: return@forEach
            val existing = database.shareRepairDao().getSessionById(sessionId, userPublicKey)
            if (existing?.stage == ShareRepairStage.COMPLETE || existing?.stage == ShareRepairStage.FAILED) return@forEach
            val room = database.chatRoomDao().findChatRoomById(request.chatRoomId) ?: return@forEach
            if (room.chatRoom.userPublicKey != userPublicKey) return@forEach
            if (existing == null) {
                val event = Event(
                    id = request.id,
                    pubKey = request.publicKey,
                    createdAt = request.createdAt.epochSeconds,
                    kind = request.kind,
                    tags = request.tags,
                    content = request.content,
                    sig = "",
                )
                processRepairPayload(database, room, event, userPublicKey, nostrPrivateKey)
            } else if (existing.stage == ShareRepairStage.COLLECTING) {
                if (existing.chatRoomId != room.chatRoom.id) return@forEach
                val key = database.dkgSessionDao().getSessionById(existing.dkgSessionId, existing.userPublicKey) ?: return@forEach
                if (!FrostSigningManager.isRoomCeremonyKey(database, room.chatRoom.id, key)) return@forEach
                replayStoredMessages(database, existing)
                advance(database, room, existing.id, existing.userPublicKey, nostrPrivateKey)
            }
        }
    }

    private suspend fun replayStoredMessages(database: GizaDatabase, session: ShareRepairSession) {
        database.marmotInnerEventDao()
            .getByChatRoomAndKinds(
                session.chatRoomId,
                listOf(ShareRepairEvents.SHARE, ShareRepairEvents.SIGMA, ShareRepairEvents.DONE),
            )
            .filter { ShareRepairEvents.parseSessionId(it.tags) == session.id }
            .forEach { stored ->
                record(
                    database,
                    session,
                    Event(
                        id = stored.id,
                        pubKey = stored.publicKey,
                        createdAt = stored.createdAt.epochSeconds,
                        kind = stored.kind,
                        tags = stored.tags,
                        content = stored.content,
                        sig = "",
                    ),
                )
            }
    }

    private suspend fun acceptRequest(database: GizaDatabase, localChatRoom: LocalChatRoom, event: Event, sessionId: String, userPublicKey: HexKey): ShareRepairSession? {
        database.shareRepairDao().getSessionById(sessionId, userPublicKey)?.let { return it }
        val tag = { name: String -> ShareRepairEvents.value(event.tags, name) }
        val key = tag(ShareRepairEvents.KEY_TAG)?.let { database.dkgSessionDao().getSessionById(it, userPublicKey) }
            ?.takeIf { FrostSigningManager.isRoomCeremonyKey(database, localChatRoom.chatRoom.id, it) } ?: return null
        val generation = tag(ShareRepairEvents.GENERATION_TAG)?.toIntOrNull() ?: return null
        val targetId = tag(ShareRepairEvents.TARGET_TAG)?.toIntOrNull() ?: return null
        val hostKey = tag(ShareRepairEvents.HOST_KEY_TAG)?.takeIf { it.length == 66 }?.lowercase() ?: return null
        val helpers = tag(ShareRepairEvents.HELPERS_TAG)?.split(",")?.map { it.trim().toIntOrNull() ?: return null } ?: return null
        val shares = ShareGenerations.active(database, key)
        val entry = shares.roster.firstOrNull { it.participantId == targetId }
        // An enrollment at a new id names the n it runs with, which has to be that
        // id: one past the table the group had before the new member's public share
        // was added to it (docs/member-admin-promotion.md, Phase 8).
        val nParticipants = tag(ShareRepairEvents.N_TAG)?.let { it.toIntOrNull() ?: return null }
        val tableSize = shares.publicShares?.size ?: return null
        val previous = nParticipants?.let { ShareGenerations.at(database, key, generation - 1) }
        val previousSize = previous?.publicShares?.size
        // A member enrolled via handover at `generation` holds no DKG table or prior-generation
        // record, so only devices that existed prior to `generation` can validate `previous`.
        val joinedAtThisGeneration = key.publicShares == null && key.recoveryData == null &&
            (generation == 1 || previous == null)

        val reason = when {
            shares.generation != generation -> "it repairs into generation $generation, and this device is at ${shares.generation}"
            nParticipants != null && targetId < key.participantCount ->
                "it names existing participant id $targetId as a new enrollment"
            nParticipants != null && (
                nParticipants != targetId || tableSize != targetId + 1 ||
                    shares.roster.map { it.participantId }.toSet() != (0..targetId).toSet() ||
                    (!joinedAtThisGeneration && (
                        previous == null || previousSize == null || previousSize !in key.participantCount..nParticipants ||
                            previous.roster.any { it.participantId == targetId }
                        ))
                ) ->
                "it enrolls id $targetId with n = $nParticipants without extending the immediately preceding generation"
            nParticipants != null && !isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, event.pubKey) ->
                "the enrollment target is not a current admin"
            entry == null -> "id $targetId is not in the key"
            entry.standing != ShareStanding.STALE &&
                !(entry.standing == ShareStanding.LIVE && nParticipants == null && event.pubKey.equals(entry.memberPublicKey, ignoreCase = true)) ->
                "id $targetId is ${entry.standing.name.lowercase()}"
            helpers != helpers.sorted() || helpers.toSet().size != helpers.size -> "the helpers are not a set"
            helpers.size < key.threshold -> "${helpers.size} helpers cannot carry a ${key.threshold}-of-${key.participantCount} key"
            targetId in helpers -> "the target cannot help repair itself"
            !shares.roster.filter { it.standing == ShareStanding.LIVE }.map { it.participantId }.containsAll(helpers) -> "a helper holds no live share"
            else -> null
        }
        if (reason != null) {
            logger.w("Ignoring repair $sessionId: $reason")
            return null
        }
        val session = ShareRepairSession(
            id = sessionId,
            chatRoomId = localChatRoom.chatRoom.id,
            dkgSessionId = key.id,
            generation = generation,
            targetId = targetId,
            targetPublicKey = event.pubKey,
            targetHostPublicKey = hostKey,
            helperIds = helpers.joinToString(","),
            userPublicKey = userPublicKey,
            stage = if (isBound(entry!!, event.pubKey, hostKey)) ShareRepairStage.COLLECTING else ShareRepairStage.AWAITING_BINDING,
            sessionRandom = RandomInstance.bytes(32).toHex(),
            nParticipants = nParticipants,
        )
        val line = if (nParticipants != null) {
            "asked to be given a share of the group's key, as the group agreed."
        } else if (session.stage == ShareRepairStage.AWAITING_BINDING) {
            "asked to be brought back into the group's signing under a new identity. The group has to bind them to the id first."
        } else {
            "asked to be brought back into the group's signing."
        }
        if (nParticipants == null) {
            database.shareRepairDao().upsert(session)
            announce(database, session, ChatMessage.TYPE_SHARE_REPAIR_REQUESTED, line, event.pubKey, MessageTime.claimed(event.createdAt))
            return session
        }
        PromotionManager.ensureAdminsReady(database)
        return database.marmotEngine.withStateTransition {
            database.shareRepairDao().getSessionById(sessionId, userPublicKey)?.let { return@withStateTransition it }
            if (!isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, event.pubKey)) {
                logger.w("Ignoring repair $sessionId: the enrollment target is not a current admin")
                return@withStateTransition null
            }
            database.withWriteTransaction {
                database.shareRepairDao().upsert(session)
                announce(database, session, ChatMessage.TYPE_SHARE_REPAIR_REQUESTED, line, event.pubKey, MessageTime.claimed(event.createdAt))
            }
            session
        }
    }

    private suspend fun record(database: GizaDatabase, session: ShareRepairSession, event: Event) {
        when (event.kind) {
            ShareRepairEvents.SHARE, ShareRepairEvents.SIGMA -> {
                val to = ShareRepairEvents.value(event.tags, ShareRepairEvents.TO_TAG) ?: return
                // Only what is addressed here can be opened here.
                if (to != session.userPublicKey) return
                database.shareRepairDao().upsert(ShareRepairMessage(session.id, session.userPublicKey, event.pubKey, event.kind, to, event.content))
            }
            ShareRepairEvents.DONE -> {
                if (event.pubKey != session.targetPublicKey) return
                database.shareRepairDao().upsert(ShareRepairMessage(session.id, session.userPublicKey, event.pubKey, event.kind, "", event.content))
            }
        }
    }

    /** Repairs waiting on a binding the group has now signed. Called when a key state's bindings are applied. */
    suspend fun resumeAwaitingBinding(database: GizaDatabase, dkgSessionId: String) {
        // The group signed the binding, so every profile here waiting on it moves: each row as
        // its own owner's (docs/two-profiles-in-one-group.md, D3).
        database.shareRepairDao().getAwaitingBindingForKey(dkgSessionId)
            .forEach { session ->
                val room = database.chatRoomDao().findChatRoomById(session.chatRoomId) ?: return@forEach
                bindingCheck(database, session)
                // No private key here to go further; the next message, or the owner's
                // approval, takes the next step.
                logger.i("Repair ${session.id} has its binding: ${database.shareRepairDao().getSessionById(session.id, session.userPublicKey)?.stage} in ${room.chatRoom.id}")
            }
    }

    /** Moves an awaiting session on once its target is bound. Returns the session as it now stands. */
    private suspend fun bindingCheck(database: GizaDatabase, session: ShareRepairSession): ShareRepairSession {
        if (session.stage != ShareRepairStage.AWAITING_BINDING) return session
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return session
        val entry = ShareGenerations.at(database, key, session.generation)?.roster?.firstOrNull { it.participantId == session.targetId } ?: return session
        if (!isBound(entry, session.targetPublicKey, session.targetHostPublicKey)) return session
        return update(database, session) { it.copy(stage = ShareRepairStage.COLLECTING) }
    }

    private suspend fun advance(database: GizaDatabase, localChatRoom: LocalChatRoom, sessionId: String, userPublicKey: HexKey, nostrPrivateKey: ByteArray) {
        var session = database.shareRepairDao().getSessionById(sessionId, userPublicKey) ?: return
        if (session.chatRoomId != localChatRoom.chatRoom.id) return
        session = bindingCheck(database, session)
        if (session.stage != ShareRepairStage.COLLECTING) return

        try {
            val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return
            if (!FrostSigningManager.isRoomCeremonyKey(database, localChatRoom.chatRoom.id, key)) return
            val shares = ShareGenerations.at(database, key, session.generation) ?: return
            val table = shares.publicShares ?: return
            val thresholdPublicKey = PublicKey(ByteVector(requireNotNull(key.thresholdPublicKey).hexToByteArray()))
            val helpers = session.helperIdList()
            val helperIds = helpers.map { it.toUInt() }
            // The table's size, not the ceremony's count: an enrollment grows it. An
            // enrollment runs with the n before it, which its session names.
            val n = session.nParticipants ?: table.size
            val t = key.threshold
            val sid = ByteVector32(session.id)
            val hostSecretKey = ChillDkgRitualManager.deriveHostSecretKey(nostrPrivateKey)
            val myId = shares.roster.firstOrNull { it.memberPublicKey == session.userPublicKey && it.standing == ShareStanding.LIVE }?.participantId
            val rosterById = shares.roster.associateBy { it.participantId }

            // ---- every device: the target's proof makes the id live here ----
            database.shareRepairDao().getMessagesByKind(session.id, session.userPublicKey, ShareRepairEvents.DONE).firstOrNull()?.let { done ->
                if (session.nParticipants != null && !isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, session.targetPublicKey)) {
                    throw IllegalStateException("the enrollment target is no longer a current admin")
                }
                val proof = runCatching { ByteVector64(done.payload) }.getOrNull()
                val expected = table[session.targetId]
                if (proof == null || !Crypto.verifySignatureSchnorr(sid, proof, expected.xOnly())) {
                    throw IllegalStateException("the repaired member's proof does not match the group's public share")
                }
                withAuthorizedEnrollmentEffect(
                    database = database,
                    chatRoomId = localChatRoom.chatRoom.id,
                    session = session,
                    effectKind = ShareRepairEvents.DONE,
                    denialMessage = "the enrollment target is no longer a current admin",
                ) {
                    markLive(database, key, session)
                    complete(database, session, completedLine(session), session.targetPublicKey)
                }
                return
            }

            // ---- a helper ----
            if (myId != null && myId in helpers && session.userPublicKey != session.targetPublicKey) {
                val hasExistingContribution = hasOwnRepairContribution(database, session)
                val helperLeadership = DeviceCeremonyLeadership.pinShareRepairHelperLeaderIfUnset(
                    database = database,
                    userPublicKey = session.userPublicKey,
                    key = key,
                    generation = session.generation,
                    repairSessionId = session.id,
                    allowOrphanTakeover = !hasExistingContribution,
                )
                if (!helperLeadership.isLeader) {
                    if (
                        hasExistingContribution &&
                        DeviceCeremonyLeadership.isOrphanedPinnedSession(database, session.userPublicKey, session.id) &&
                        DeviceCeremonyLeadership.canAbandonShareRepair(database, session.userPublicKey, key, session)
                    ) {
                        abandon(database, session.id, session.userPublicKey)
                    }
                    return
                }
                if (session.nParticipants != null && !isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, session.targetPublicKey)) {
                    throw IllegalStateException("the enrollment target is no longer a current admin")
                }
                // An enrollment needs no approval of its own: the group signed the
                // binding that makes the new member the holder of this id, and that
                // signature was every helper's chance to say no.
                if (session.helpApprovedAt == null && session.nParticipants == null) {
                    if (!session.approvalRequested) {
                        update(database, session) { it.copy(approvalRequested = true) }
                        announce(database, session, ChatMessage.TYPE_SHARE_REPAIR_APPROVAL_NEEDED, "Your approval is needed to help bring a member back into the group's signing.", session.userPublicKey, Clock.System.now())
                    }
                    return
                }
                val secretShare = shares.secretShare ?: throw IllegalStateException("this device holds no share of generation ${session.generation}")
                val rows = FrostReducedEnrollment.generateShares(ByteVector32(session.sessionRandom), secretShare, thresholdPublicKey, helperIds, myId.toUInt(), session.targetId.toUInt(), n, t, sid).right
                    ?: throw IllegalStateException("round 1.1 refused this device's inputs")
                for (j in helpers.filter { it > myId }) {
                    val recipient = rosterById.getValue(j)
                    if (sent(database, session, ShareRepairEvents.SHARE, recipient.memberPublicKey)) continue
                    val payload = seal(rows.messageFor(j.toUInt()), hostSecretKey, recipient.hostPublicKey)
                    withAuthorizedEnrollmentEffect(
                        database = database,
                        chatRoomId = localChatRoom.chatRoom.id,
                        session = session,
                        effectKind = ShareRepairEvents.SHARE,
                        denialMessage = "the enrollment target is no longer a current admin",
                    ) {
                        if (!sent(database, session, ShareRepairEvents.SHARE, recipient.memberPublicKey)) {
                            publishOwn(database, localChatRoom, session, ShareRepairEvents.SHARE, recipient.memberPublicKey, payload)
                        }
                    }
                }
                if (!sent(database, session, ShareRepairEvents.SIGMA, session.targetPublicKey)) {
                    val inbox = database.shareRepairDao().getMessagesByKind(session.id, session.userPublicKey, ShareRepairEvents.SHARE)
                        .filter { it.recipientPublicKey == session.userPublicKey }
                        .mapNotNull { message ->
                            val sender = shares.roster.firstOrNull { it.memberPublicKey == message.senderPublicKey } ?: return@mapNotNull null
                            if (sender.participantId !in helpers || sender.participantId >= myId) return@mapNotNull null
                            sender.participantId.toUInt() to open(message.payload, hostSecretKey, sender.hostPublicKey)
                        }
                        .toMap()
                    if (inbox.size < helpers.count { it < myId }) return
                    val aggregated = FrostReducedEnrollment.aggregateShares(rows.kept, inbox, thresholdPublicKey, helperIds, myId.toUInt(), session.targetId.toUInt(), n, t, sid).right
                    when (aggregated) {
                        is ReducedShareAggregation.Aggregated -> {
                            if (session.nParticipants != null && !isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, session.targetPublicKey)) {
                                throw IllegalStateException("the enrollment target is no longer a current admin")
                            }
                            val payload = seal(aggregated.message, hostSecretKey, session.targetHostPublicKey)
                            withAuthorizedEnrollmentEffect(
                                database = database,
                                chatRoomId = localChatRoom.chatRoom.id,
                                session = session,
                                effectKind = ShareRepairEvents.SIGMA,
                                denialMessage = "the enrollment target is no longer a current admin",
                            ) {
                                if (!sent(database, session, ShareRepairEvents.SIGMA, session.targetPublicKey)) {
                                    publishOwn(database, localChatRoom, session, ShareRepairEvents.SIGMA, session.targetPublicKey, payload)
                                }
                            }
                        }
                        is ReducedShareAggregation.HelperAtFault -> throw IllegalStateException("helper ${aggregated.helperId} disagreed on the repair's parameters")
                        null -> throw IllegalStateException("round 1.2 refused this device's inputs")
                    }
                }
                return
            }

            // ---- the target ----
            if (session.userPublicKey == session.targetPublicKey) {
                if (
                    !DeviceCeremonyLeadership.pinShareRepairTargetLeaderIfUnset(
                        database = database,
                        userPublicKey = session.userPublicKey,
                        key = key,
                        repairSessionId = session.id,
                    ).isLeader
                ) {
                    return
                }
                if (session.nParticipants != null && !isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, session.targetPublicKey)) {
                    throw IllegalStateException("this device is no longer a current admin")
                }
                val sigmas = database.shareRepairDao().getMessagesByKind(session.id, session.userPublicKey, ShareRepairEvents.SIGMA)
                    .filter { it.recipientPublicKey == session.userPublicKey }
                    .mapNotNull { message ->
                        val sender = shares.roster.firstOrNull { it.memberPublicKey == message.senderPublicKey } ?: return@mapNotNull null
                        if (sender.participantId !in helpers) return@mapNotNull null
                        sender.participantId.toUInt() to open(message.payload, hostSecretKey, sender.hostPublicKey)
                    }
                    .toMap()
                if (sigmas.size < helpers.size) return
                // Checked against the public share the group signed into this
                // generation's table -- never one the helpers supply.
                val expected = table[session.targetId]
                val repaired = FrostReducedEnrollment.generateSecretShare(sigmas, thresholdPublicKey, helperIds, session.targetId.toUInt(), n, t, sid, expected)
                val share = repaired.right ?: throw IllegalStateException("the repaired share does not match the group's public share: ${repaired.left?.message}")
                if (session.nParticipants != null && !isCurrentEnrollmentAdmin(database, localChatRoom.chatRoom.id, session.targetPublicKey)) {
                    throw IllegalStateException("this device is no longer a current admin")
                }
                val proof = Crypto.signSchnorr(sid, share, null)
                withAuthorizedEnrollmentEffect(
                    database = database,
                    chatRoomId = localChatRoom.chatRoom.id,
                    session = session,
                    effectKind = ShareRepairEvents.DONE,
                    denialMessage = "this device is no longer a current admin",
                ) {
                    storeShare(database, key, session, share)
                    broadcast(database, localChatRoom, session.userPublicKey, ShareRepairEvents.DONE, proof.toHex(), arrayOf(arrayOf(ShareRepairEvents.SESSION_TAG, session.id)))
                    markLive(database, key, session)
                    complete(database, session, completedLine(session), session.targetPublicKey)
                }
                DeviceCeremonyLeadership.notifyLocalShareHoldingsChanged(database, session.userPublicKey)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Repair $sessionId failed", e)
            update(database, session) { it.copy(stage = ShareRepairStage.FAILED, failureReason = e.message) }
            announce(database, session, ChatMessage.TYPE_SHARE_REPAIR_FAILED, "Bringing a member back into the group's signing failed: ${e.message}", session.targetPublicKey, Clock.System.now())
        }
    }

    private fun completedLine(session: ShareRepairSession): String =
        if (session.nParticipants != null) "now holds a share of the group's key." else "was brought back into the group's signing."

    /** Approves helping with a repair, and moves on. */
    suspend fun approve(database: GizaDatabase, localChatRoom: LocalChatRoom, sessionId: String, userPublicKey: HexKey, nostrPrivateKey: ByteArray) {
        val session = database.shareRepairDao().getSessionById(sessionId, userPublicKey) ?: return
        if (session.chatRoomId != localChatRoom.chatRoom.id) return
        if (session.helpApprovedAt != null) return
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return
        val hasExistingContribution = hasOwnRepairContribution(database, session)
        val helperLeadership = DeviceCeremonyLeadership.pinShareRepairHelperLeaderIfUnset(
            database = database,
            userPublicKey = session.userPublicKey,
            key = key,
            generation = session.generation,
            repairSessionId = session.id,
            allowOrphanTakeover = !hasExistingContribution,
        )
        if (!helperLeadership.isLeader) {
            if (
                hasExistingContribution &&
                DeviceCeremonyLeadership.isOrphanedPinnedSession(database, session.userPublicKey, session.id) &&
                DeviceCeremonyLeadership.canAbandonShareRepair(database, session.userPublicKey, key, session)
            ) {
                abandon(database, sessionId, session.userPublicKey)
            }
            return
        }
        update(database, session) { it.copy(helpApprovedAt = Clock.System.now()) }
        advance(database, localChatRoom, sessionId, userPublicKey, nostrPrivateKey)
    }

    /** Whether this device's owner is being asked to help with [session]. */
    suspend fun isAwaitingApproval(database: GizaDatabase, session: ShareRepairSession): Boolean {
        if (session.stage != ShareRepairStage.COLLECTING || session.helpApprovedAt != null || session.nParticipants != null) return false
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return false
        val canHelp = DeviceCeremonyLeadership.resolveForShareRepairHelper(
            database = database,
            userPublicKey = session.userPublicKey,
            key = key,
            generation = session.generation,
            repairSessionId = session.id,
        ).isLeader || (
            DeviceCeremonyLeadership.canTakeOverOrphanedShareRepairHelper(
                database = database,
                userPublicKey = session.userPublicKey,
                key = key,
                generation = session.generation,
                repairSessionId = session.id,
            ) && !hasOwnRepairContribution(database, session)
            )
        if (!canHelp) return false
        val shares = ShareGenerations.at(database, key, session.generation) ?: return false
        val myId = shares.roster.firstOrNull { it.memberPublicKey == session.userPublicKey && it.standing == ShareStanding.LIVE }?.participantId
        return myId != null && myId in session.helperIdList()
    }

    /**
     * True iff any `SHARE` or `SIGMA` wire contribution from `session.userPublicKey` for
     * [session] has already been emitted (checked across both `shareRepairDao` and
     * `marmotInnerEventDao`, since outbound messages addressed to peers are recorded in the room
     * inner-event log even on passive siblings).
     */
    private suspend fun hasOwnRepairContribution(
        database: GizaDatabase,
        session: ShareRepairSession,
    ): Boolean {
        if (
            database.shareRepairDao().getMessagesByKind(session.id, session.userPublicKey, ShareRepairEvents.SHARE)
                .any { it.senderPublicKey.equals(session.userPublicKey, ignoreCase = true) }
        ) {
            return true
        }
        if (
            database.shareRepairDao().getMessagesByKind(session.id, session.userPublicKey, ShareRepairEvents.SIGMA)
                .any { it.senderPublicKey.equals(session.userPublicKey, ignoreCase = true) }
        ) {
            return true
        }
        return database.marmotInnerEventDao()
            .getByChatRoomAndKinds(session.chatRoomId, listOf(ShareRepairEvents.SHARE, ShareRepairEvents.SIGMA))
            .any { stored ->
                stored.publicKey.equals(session.userPublicKey, ignoreCase = true) &&
                    ShareRepairEvents.parseSessionId(stored.tags).equals(session.id, ignoreCase = true)
            }
    }

    /**
     * Abandons a running repair session locally when authorized by
     * [DeviceCeremonyLeadership.canAbandonShareRepair] — either on the pinned leader (e.g. before
     * retrying a stalled repair) or on a surviving eligible target/helper leader after the pinned
     * device was unlinked, preventing `replayPending` and `sharesSummary` from wedging on stalled
     * or orphaned repair sessions.
     */
    suspend fun abandon(database: GizaDatabase, sessionId: String, userPublicKey: HexKey): Boolean {
        val session = database.shareRepairDao().getSessionById(sessionId, userPublicKey) ?: return false
        if (session.stage == ShareRepairStage.COMPLETE || session.stage == ShareRepairStage.FAILED) return false
        val key = database.dkgSessionDao().getSessionById(session.dkgSessionId, session.userPublicKey) ?: return false
        if (!DeviceCeremonyLeadership.canAbandonShareRepair(database, session.userPublicKey, key, session)) {
            logger.i("Repair $sessionId is handled on another linked device; not abandoning from passive device")
            return false
        }
        val reason = if (DeviceCeremonyLeadership.isOrphanedPinnedSession(database, session.userPublicKey, session.id)) {
            "Abandoned: original repair leader is no longer active"
        } else {
            "Abandoned before retrying share repair"
        }
        update(database, session) { it.copy(stage = ShareRepairStage.FAILED, failureReason = reason) }
        announce(
            database,
            session,
            ChatMessage.TYPE_SHARE_REPAIR_FAILED,
            "Bringing a member back into the group's signing was abandoned.",
            session.targetPublicKey,
            Clock.System.now(),
        )
        return true
    }

    // ---- storage ---------------------------------------------------------------------------------------------------

    private suspend fun storeShare(database: GizaDatabase, key: DkgSession, session: ShareRepairSession, share: PrivateKey) {
        val now = Clock.System.now()
        if (session.generation == 0) {
            database.dkgSessionDao().upsert(key.copy(secretShare = share.value.toHex(), updatedAt = now))
            return
        }
        val row = database.keyShareDao().getGeneration(key.id, key.userPublicKey, session.generation)
            ?: throw IllegalStateException("generation ${session.generation} is not on this device")
        database.keyShareDao().upsert(row.copy(secretShare = share.value.toHex(), updatedAt = now))
    }

    private suspend fun markLive(database: GizaDatabase, key: DkgSession, session: ShareRepairSession) {
        val member = database.keyShareDao().getMembers(key.id, key.userPublicKey, session.generation).firstOrNull { it.participantId == session.targetId } ?: return
        if (member.standing == ShareStanding.LIVE) return
        database.keyShareDao().upsert(listOf(member.copy(standing = ShareStanding.LIVE, updatedAt = Clock.System.now())))
    }

    private suspend fun complete(database: GizaDatabase, session: ShareRepairSession, line: String, actor: HexKey) {
        val now = database.shareRepairDao().getSessionById(session.id, session.userPublicKey) ?: session
        if (now.stage == ShareRepairStage.COMPLETE) return
        update(database, now) { it.copy(stage = ShareRepairStage.COMPLETE) }
        database.shareRepairDao().getSessionsForKey(now.dkgSessionId, now.userPublicKey)
            .filter {
                it.id != now.id &&
                    it.generation == now.generation &&
                    it.targetId == now.targetId &&
                    it.stage != ShareRepairStage.COMPLETE &&
                    it.stage != ShareRepairStage.FAILED
            }
            .forEach { superseded ->
                update(database, superseded) {
                    it.copy(
                        stage = ShareRepairStage.FAILED,
                        failureReason = "Superseded by completed repair ${now.id}",
                    )
                }
            }
        announce(database, now, ChatMessage.TYPE_SHARE_REPAIRED, line, actor, Clock.System.now())
    }

    private suspend fun update(database: GizaDatabase, session: ShareRepairSession, change: (ShareRepairSession) -> ShareRepairSession): ShareRepairSession {
        val current = database.shareRepairDao().getSessionById(session.id, session.userPublicKey) ?: session
        val now = Clock.System.now()
        val updated = change(current).copy(updatedAt = now, savedAt = now)
        database.shareRepairDao().upsert(updated)
        return updated
    }

    private suspend fun sent(database: GizaDatabase, session: ShareRepairSession, kind: Kind, to: HexKey): Boolean =
        database.shareRepairDao().getMessagesByKind(session.id, session.userPublicKey, kind).any { it.senderPublicKey == session.userPublicKey && it.recipientPublicKey == to }

    private suspend fun publishOwn(database: GizaDatabase, localChatRoom: LocalChatRoom, session: ShareRepairSession, kind: Kind, to: HexKey, payload: String) {
        broadcast(
            database, localChatRoom, session.userPublicKey, kind, payload,
            arrayOf(arrayOf(ShareRepairEvents.SESSION_TAG, session.id), arrayOf(ShareRepairEvents.TO_TAG, to))
        )
        database.shareRepairDao().upsert(ShareRepairMessage(session.id, session.userPublicKey, session.userPublicKey, kind, to, payload))
    }

    // ---- the pairwise channel ------------------------------------------------------------------------------------

    /** NIP-44 between this device's host key and [toHostPublicKey]: only the two of them hold the conversation key. */
    private fun seal(message: ReducedEnrollmentMessage, hostSecretKey: PrivateKey, toHostPublicKey: HexKey): String =
        Nip44.encrypt("${message.share.toHex()}:${message.paramsHash.toHex()}", hostSecretKey.value.toByteArray(), xOnly(toHostPublicKey)).encodePayload()

    private fun open(payload: String, hostSecretKey: PrivateKey, fromHostPublicKey: HexKey): ReducedEnrollmentMessage {
        val plain = Nip44.decrypt(payload, hostSecretKey.value.toByteArray(), xOnly(fromHostPublicKey))
        val (share, hash) = plain.split(":").takeIf { it.size == 2 } ?: throw IllegalStateException("an unreadable repair message")
        return ReducedEnrollmentMessage(ByteVector32(share), ByteVector32(hash))
    }

    /** The x coordinate of a compressed host key, which is all NIP-44's ECDH reads. */
    private fun xOnly(hostPublicKey: HexKey): ByteArray = hostPublicKey.hexToByteArray().copyOfRange(1, 33)

    // ---- transport and transcript --------------------------------------------------------------------------------

    private suspend fun broadcast(database: GizaDatabase, localChatRoom: LocalChatRoom, author: HexKey, kind: Kind, content: String, tags: Array<Array<String>>) {
        var createdAt = Clock.System.now().epochSeconds
        var id = EventHasher.hashId(pubKey = author, createdAt = createdAt, kind = kind, tags = tags, content = content)
        var attempts = 0
        while (attempts < 16 && database.marmotInnerEventDao().getById(id) != null) {
            createdAt += 1
            id = EventHasher.hashId(pubKey = author, createdAt = createdAt, kind = kind, tags = tags, content = content)
            attempts += 1
        }
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(id = id, publicKey = author, kind = kind, createdAt = Instant.fromEpochSeconds(createdAt), tags = tags, content = content, chatRoomId = localChatRoom.chatRoom.id)
        )
    }

    private suspend fun announce(
        database: GizaDatabase,
        session: ShareRepairSession,
        messageType: String,
        content: String,
        actor: HexKey,
        // When it happened: the member's message for a step they took, this device's clock
        // for what this device did or concluded (docs/message-timestamps.md, Phase 2).
        at: Instant,
    ) {
        database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = actor,
                isUserMessage = actor == session.userPublicKey,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = session.chatRoomId,
                content = content,
                messageType = messageType,
                createdAt = at,
            )
        )
    }
}
