package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.confederation.ConfederationBroadcast
import fr.acinq.bitcoin.crypto.confederation.ConfederationCiphertexts
import fr.acinq.bitcoin.crypto.confederation.ConfederationDealerRecord
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkg
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkgDealing
import fr.acinq.bitcoin.crypto.confederation.ConfederationEvidenceList
import fr.acinq.bitcoin.crypto.confederation.ConfederationFault
import fr.acinq.bitcoin.crypto.confederation.ConfederationKeyState
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoleId
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoster
import fr.acinq.bitcoin.crypto.confederation.ConfederationTransition
import fr.acinq.bitcoin.utils.Either
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents.Opening
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder.Plan
import mobi.giza.compose.nostr.confederation.ConfederationSeal
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * Runs a confederation's key ceremony across devices, one person per device (docs/confederation.md,
 * Phase 11), over upstream's `ConfederationDkg`.
 *
 * The shape is `ChillDkgRitualManager`'s and for its reasons. The ceremony runs in a NIP-17 room
 * over every admin of every group, on gift-wrapped rumors. Every step is a pure function of what
 * this device has stored, so [advance] decides what to do next from which messages exist, never
 * from the stage, and a device that dies between rounds picks up on the next message or the next
 * [resumeRunning]. Joining is the only thing a member is asked; the rounds after it run by
 * themselves (docs/automatic-key-ceremony.md).
 *
 * What is new is what a participant checks before it will join at all. The coordinator could
 * otherwise put a role of its own choosing into another group's segment, so every device rebuilds
 * the roster from what the groups signed, opened with the keys the coordinator discloses (D7), and
 * checks its own groups' segments against the admins it sees in them now. The coordinator's copy
 * of the roster then has to match byte for byte, and every key state is derived by each role
 * itself, never accepted from the coordinator.
 *
 * WARNING: upstream's confederation module is experimental and unaudited. This runs behind
 * `ExperimentalFeatures.confederation`, off in release.
 */
object ConfederationRitualManager {
    private val logger = Logger.withTag("ConfederationRitualManager")

    const val ABANDONED = "Abandoned by a participant"

    // ---- opening, on the coordinator's device ---------------------------------------------

    /**
     * Opens the key ceremony for [proposalId] once every group has accepted it: decrypts the
     * acceptances with the coordinator's own key, checks the roster can be built, makes the room
     * and sends the opening. Opening is the coordinator's own join. Returns the ceremony already
     * running for this proposal, if there is one.
     */
    suspend fun open(database: GizaDatabase, proposalId: HexKey, coordinatorSecret: PrivateKey): ConfederationCeremony {
        val coordinator = coordinatorSecret.publicKey().xOnly().value.toHex()
        database.confederationCeremonyDao().getLatestForProposal(proposalId)
            ?.takeIf { it.isRunning || it.stage == ConfederationCeremonyStage.COMPLETE }
            ?.let { return it }

        val outcome = ConfederationManager.outcome(database, proposalId, coordinatorSecret)
            ?: throw IllegalStateException("Only the coordinator can open the key ceremony")
        check(outcome.ready) { outcome.problems.joinToString("; ").ifBlank { "The proposal is not ready to form" } }

        val status = outcome.status
        val proposalEvent = database.confederationDao().getEvent(proposalId)!!.toEvent()
        val acceptanceEvents = status.proposal.groupPublicKeys.map { group ->
            database.confederationDao().getEvent(status.acceptances.getValue(group).id)!!.toEvent()
        }
        val keys = status.acceptances.values.associate { acceptance ->
            acceptance.id to ConfederationSeal.conversationKey(coordinatorSecret.value.toByteArray(), acceptance.ephemeralPublicKey).toHex()
        }
        val opening = Opening(
            proposalJson = proposalEvent.toJson(),
            acceptanceJsons = acceptanceEvents.map { it.toJson() },
            conversationKeys = keys,
            sessionSeed = RandomInstance.bytes(32).toHex(),
        )
        val plan = planFrom(opening).let {
            when (it) {
                is Either.Right -> it.value
                is Either.Left -> throw IllegalStateException(it.value)
            }
        }

        ensureProfiles(database, plan.people)
        val room = database.nostrNip17Dao().createNip17ChatRoom(
            userPublicKey = coordinator,
            participantPublicKeys = plan.people,
            subject = status.proposal.name,
        ) ?: throw IllegalStateException("Could not make the ceremony's room")

        val ceremony = newCeremony(
            sessionId = RandomInstance.bytes(32).toHex(),
            chatRoomId = room.chatRoom.id,
            proposalId = proposalId,
            coordinator = coordinator,
            user = coordinator,
            opening = opening,
            plan = plan,
        ).copy(approvedAt = Clock.System.now())
        database.confederationCeremonyDao().upsert(ceremony)
        announce(database, ceremony, ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED, "The confederation's key ceremony started")

        broadcast(database, room, ceremony, plan, ConfederationRitualEvents.OPENING, opening.encode(), proposalTag = true)
        advance(database, room, ceremony.id, coordinatorSecret.value.toByteArray())
        return database.confederationCeremonyDao().getCeremony(ceremony.id)!!
    }

    // ---- inbound ---------------------------------------------------------------------------

    /**
     * Feeds one inbound ceremony message in and moves the ceremony as far as it will go. Safe to
     * call twice with the same message.
     */
    suspend fun process(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        val sessionId = ConfederationRitualEvents.parseSessionId(innerEvent.tags) ?: run {
            logger.w("Ceremony message ${innerEvent.id.take(8)} names no session; dropping")
            return
        }
        val ceremony = if (innerEvent.kind == ConfederationRitualEvents.OPENING) {
            acceptOpening(database, localChatRoom, innerEvent, sessionId, userPublicKey)
        } else {
            // A message routinely arrives before the opening it belongs to. The gift wrap is
            // stored by the inbound path, and the opening replays it.
            database.confederationCeremonyDao().getCeremony(sessionId)
        } ?: return
        if (!ceremony.isRunning) return

        if (!record(database, ceremony, innerEvent)) return
        advance(database, localChatRoom, ceremony.id, nostrPrivateKey)
    }

    /**
     * Files the coordinator's opening, after every check a participant makes before it would join
     * (docs/confederation.md, Phase 11). A device whose owner is not in the roster drops it. One
     * that finds the opening wrong files the ceremony as failed and says why to everybody, so
     * nobody joins a ceremony one of them has found a fault in.
     */
    private suspend fun acceptOpening(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        sessionId: String,
        userPublicKey: HexKey,
    ): ConfederationCeremony? {
        database.confederationCeremonyDao().getCeremony(sessionId)?.let { return it }

        val opening = Opening.decode(innerEvent.content) ?: run {
            logger.w("Ceremony $sessionId: an opening that does not decode; dropping")
            return null
        }
        val proposal = Event.fromJsonOrNull(opening.proposalJson)?.let(ConfederationProposalEvent::parse) ?: run {
            logger.w("Ceremony $sessionId: an opening without a readable proposal; dropping")
            return null
        }
        val planOrReason = eligibility(database, opening, innerEvent.pubKey, localChatRoom)
        val plan = (planOrReason as? Either.Right)?.value
        if (plan != null && userPublicKey !in plan.people) {
            logger.i("Ceremony $sessionId does not include this device's owner; dropping")
            return null
        }

        val ceremony = newCeremony(
            sessionId = sessionId,
            chatRoomId = localChatRoom.chatRoom.id,
            proposalId = proposal.id,
            coordinator = innerEvent.pubKey,
            user = userPublicKey,
            opening = opening,
            plan = plan,
        )
        database.confederationCeremonyDao().upsert(ceremony)

        when (planOrReason) {
            is Either.Left -> {
                logger.w("Ceremony $sessionId refused: ${planOrReason.value}")
                failOut(database, localChatRoom, ceremony, planOrReason.value, culprit = innerEvent.pubKey)
                return null
            }
            is Either.Right -> {
                announce(
                    database, ceremony, ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED,
                    "The confederation's key ceremony started. Join it to hold a share of its key",
                )
                replayStoredMessages(database, ceremony)
                return database.confederationCeremonyDao().getCeremony(sessionId)
            }
        }
    }

    /**
     * Everything a participant checks before it would join, as a reason or the roster's plan:
     *
     * - the proposal and every acceptance are what their groups signed, and the proposal is
     *   accepted by every group it names, in time, with nothing on this device rejecting it;
     * - the sender is the proposal's coordinator;
     * - every acceptance opens with the key disclosed for it, to that group's answer (D7);
     * - the roster can be planned from them;
     * - the room is exactly the people the roster names;
     * - each group this device is in still has the admins and threshold it accepted with.
     */
    internal suspend fun eligibility(
        database: GizaDatabase,
        opening: Opening,
        sender: HexKey,
        localChatRoom: LocalChatRoom,
    ): Either<String, Plan> {
        val proposalEvent = Event.fromJsonOrNull(opening.proposalJson)
            ?.takeIf { GroupKeyStateEvent.isSignedByRoom(it, it.pubKey) }
            ?: return Either.Left("The proposal in the opening is not one its group signed")
        val proposal = ConfederationProposalEvent.parse(proposalEvent)
            ?: return Either.Left("The proposal in the opening cannot be read")
        if (sender != proposal.coordinator) return Either.Left("The ceremony was opened by someone other than the proposal's coordinator")

        val acceptanceEvents = opening.acceptanceJsons.mapNotNull { json ->
            Event.fromJsonOrNull(json)?.takeIf { GroupKeyStateEvent.isSignedByRoom(it, it.pubKey) }
        }
        if (acceptanceEvents.size != opening.acceptanceJsons.size) return Either.Left("An acceptance in the opening is not one its group signed")

        val status = ConfederationStatus.of(proposal, acceptanceEvents, Clock.System.now().epochSeconds)
        if (status.state != ConfederationProposalState.ACCEPTED) return Either.Left("Not every group has accepted the proposal")
        val heldHere = ConfederationManager.status(database, proposal.id)?.state
        if (heldHere == ConfederationProposalState.REJECTED || heldHere == ConfederationProposalState.WITHDRAWN) {
            return Either.Left("This device holds a rejection or a withdrawal of the proposal")
        }
        // Filed as a relay's copies would be: they are the groups' own signed statements.
        ConfederationManager.record(database, proposalEvent)
        acceptanceEvents.forEach { ConfederationManager.record(database, it) }

        val plan = when (val planned = planFrom(opening)) {
            is Either.Left -> return Either.Left(planned.value)
            is Either.Right -> planned.value
        }

        val room = localChatRoom.localParticipants.map { it.participant.participantPublicKey }.toSet() +
            localChatRoom.chatRoom.userPublicKey
        if (room != plan.people.toSet()) return Either.Left("The ceremony's room is not exactly the confederation's admins")

        // The admins on their own, so a member who holds no share -- and so cannot read the
        // threshold the group signs with -- still checks who its group put forward. The
        // threshold is compared wherever this device can read it.
        plan.groups.forEach { group ->
            if (database.chatRoomDao().findChatRoomById(group) == null) return@forEach
            val sealed = plan.adminLists.getValue(group)
            val admins = RoomAdmins.of(database, group)?.admins ?: return@forEach
            val threshold = FrostSigningManager.completedKey(database, group)?.threshold
            if (admins.map { it.lowercase() }.sorted() != sealed.admins || (threshold != null && threshold != sealed.threshold)) {
                return Either.Left("The admins of ${ConfederationManager.nameOf(database, group)} have changed since it accepted")
            }
        }
        return Either.Right(plan)
    }

    /** The roster's plan from an opening alone: each acceptance opened with the key disclosed for it. */
    internal fun planFrom(opening: Opening): Either<String, Plan> {
        val proposal = Event.fromJsonOrNull(opening.proposalJson)?.let(ConfederationProposalEvent::parse)
            ?: return Either.Left("The proposal in the opening cannot be read")
        val lists = mutableMapOf<HexKey, ConfederationAdminList>()
        val ids = mutableMapOf<HexKey, HexKey>()
        opening.acceptanceJsons.forEach { json ->
            val acceptance = Event.fromJsonOrNull(json)?.let(ConfederationProposalAcceptanceEvent::parse)
                ?: return Either.Left("An acceptance in the opening cannot be read")
            val key = opening.conversationKeys[acceptance.id]
                ?: return Either.Left("No key was disclosed for one group's acceptance")
            val list = runCatching { ConfederationSeal.open(key.hexBytes(), acceptance.content) }.getOrNull()
                ?: return Either.Left("The key disclosed for one group's acceptance does not open it")
            if (list.group != acceptance.group || list.proposalId != proposal.id) {
                return Either.Left("One group's acceptance opens to another group's or another proposal's admins")
            }
            lists[acceptance.group] = list
            ids[acceptance.group] = acceptance.id
        }
        return when (val planned = ConfederationRosterBuilder.plan(proposal, lists, ids)) {
            is Either.Left -> Either.Left(planned.value.reason)
            is Either.Right -> Either.Right(planned.value)
        }
    }

    private fun newCeremony(
        sessionId: String,
        chatRoomId: String,
        proposalId: HexKey,
        coordinator: HexKey,
        user: HexKey,
        opening: Opening,
        plan: Plan?,
    ): ConfederationCeremony {
        val groups = plan?.seatsOf(user)?.map { it.group }.orEmpty()
        return ConfederationCeremony(
            id = sessionId,
            chatRoomId = chatRoomId,
            proposalId = proposalId,
            coordinatorPublicKey = coordinator,
            userPublicKey = user,
            openingJson = opening.encode(),
            // Fresh per role, and persisted: the dealing is a pure function of the seed, which is
            // what lets a device that died before sending it send the same one.
            dealerSeeds = ConfederationRitualEvents.encodeByGroup(groups.associateWith { RandomInstance.bytes(32).toHex() }),
            recoveryNonces = ConfederationRitualEvents.encodeByGroup(groups.associateWith { RandomInstance.bytes(32).toHex() }),
        )
    }

    /**
     * Files one message. Returns false when it ended the ceremony. Per-person messages are taken
     * only from a person the roster names, carrying a value for exactly the roles they hold; the
     * broadcast only from the coordinator; a failure only from someone in the ceremony.
     */
    private suspend fun record(database: GizaDatabase, ceremony: ConfederationCeremony, innerEvent: Event): Boolean {
        if (innerEvent.kind == ConfederationRitualEvents.OPENING) return true
        val plan = (planFrom(Opening.decode(ceremony.openingJson) ?: return true) as? Either.Right)?.value ?: return true
        val sender = innerEvent.pubKey

        when (innerEvent.kind) {
            in ConfederationRitualEvents.PER_PERSON -> {
                val groups = plan.seatsOf(sender).map { it.group }.toSet()
                if (groups.isEmpty()) {
                    logger.w("Ceremony ${ceremony.id}: kind ${innerEvent.kind} from ${sender.take(8)}, who holds no role; ignoring")
                    return true
                }
                val keys = if (innerEvent.kind == ConfederationRitualEvents.DEALINGS) {
                    ConfederationRitualEvents.decodeDealings(innerEvent.content)?.keys
                } else {
                    ConfederationRitualEvents.decodeByGroup(innerEvent.content)?.keys
                }
                if (keys != groups) {
                    logger.w("Ceremony ${ceremony.id}: kind ${innerEvent.kind} from ${sender.take(8)} is not one value per role; ignoring")
                    return true
                }
                database.confederationCeremonyDao().insertMessage(
                    ConfederationCeremonyMessage(ceremony.id, sender, innerEvent.kind, innerEvent.content)
                )
            }

            ConfederationRitualEvents.BROADCAST -> {
                if (sender != ceremony.coordinatorPublicKey) return true
                database.confederationCeremonyDao().insertMessage(
                    ConfederationCeremonyMessage(ceremony.id, sender, innerEvent.kind, innerEvent.content)
                )
            }

            ConfederationRitualEvents.FAILURE -> {
                if (sender !in plan.people) return true
                fail(database, ceremony, "Ended by ${ConfederationManager.nameOf(database, sender)}: ${innerEvent.content}", sender)
                return false
            }
        }
        return true
    }

    // ---- the member's say --------------------------------------------------------------------

    /** Whether this ceremony is waiting on its member to join. */
    fun isAwaitingJoin(ceremony: ConfederationCeremony): Boolean = ceremony.isRunning && ceremony.approvedAt == null

    /** Joins: the one thing a member is asked. Everything after it runs by itself. */
    suspend fun join(database: GizaDatabase, sessionId: String, nostrPrivateKey: ByteArray) {
        val ceremony = database.confederationCeremonyDao().getCeremony(sessionId) ?: return
        if (!isAwaitingJoin(ceremony)) return
        update(database, ceremony) { it.copy(approvedAt = Clock.System.now()) }
        val room = database.chatRoomDao().findChatRoomById(ceremony.chatRoomId) ?: return
        advance(database, room, sessionId, nostrPrivateKey)
    }

    /** Ends a running ceremony for everybody, as any participant may. */
    suspend fun abandon(database: GizaDatabase, sessionId: String) {
        val ceremony = database.confederationCeremonyDao().getCeremony(sessionId)?.takeIf { it.isRunning } ?: return
        val room = database.chatRoomDao().findChatRoomById(ceremony.chatRoomId) ?: return
        failOut(database, room, ceremony, ABANDONED, culprit = null)
    }

    /** Moves every running ceremony [userPublicKey] is in as far as its stored messages allow. */
    suspend fun resumeRunning(database: GizaDatabase, userPublicKey: HexKey, nostrPrivateKey: ByteArray): Int {
        val running = database.confederationCeremonyDao().getRunning(userPublicKey)
        running.forEach { ceremony ->
            val room = database.chatRoomDao().findChatRoomById(ceremony.chatRoomId) ?: return@forEach
            runCatching { advance(database, room, ceremony.id, nostrPrivateKey) }
                .onFailure { logger.e("Could not resume ceremony ${ceremony.id}", it) }
        }
        return running.size
    }

    // ---- the rounds ----------------------------------------------------------------------------

    /**
     * Takes every step the stored messages now allow, in protocol order, stopping at the first
     * still waiting on somebody. Each step asks whether its output exists, not what the stage
     * says, so re-entering after a crash or a redelivery repeats no work and skips none.
     */
    private suspend fun advance(database: GizaDatabase, localChatRoom: LocalChatRoom, sessionId: String, nostrPrivateKey: ByteArray) {
        var ceremony = database.confederationCeremonyDao().getCeremony(sessionId) ?: return
        if (!ceremony.isRunning || ceremony.approvedAt == null) return

        val opening = Opening.decode(ceremony.openingJson) ?: return fail(database, ceremony, "The opening cannot be read", null)
        val plan = when (val planned = planFrom(opening)) {
            is Either.Left -> return failOut(database, localChatRoom, ceremony, planned.value, ceremony.coordinatorPublicKey)
            is Either.Right -> planned.value
        }
        val me = ceremony.userPublicKey
        val seats = plan.seatsOf(me)
        val host = seats.associate { it.roleId to ConfederationRosterBuilder.hostSecretKey(nostrPrivateKey, it.group, plan.proposal.id) }
        val sessionSeed = ByteVector32(opening.sessionSeed)

        // 1. This person's host keys, one per role.
        if (own(database, ceremony, ConfederationRitualEvents.HOST_KEYS) == null) {
            publishOwn(
                database, localChatRoom, ceremony, plan, ConfederationRitualEvents.HOST_KEYS,
                ConfederationRitualEvents.encodeByGroup(seats.associate { it.group to host.getValue(it.roleId).publicKey().value.toHex() }),
            )
        }
        val hostKeys = perRole(database, ceremony, plan, ConfederationRitualEvents.HOST_KEYS) { PublicKey(ByteVector(it)) }
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.COLLECTING_HOST_KEYS)
        val roster = when (val built = plan.roster(hostKeys)) {
            is Either.Left -> return failOut(database, localChatRoom, ceremony, "The roster cannot be built: ${built.value.message}", null)
            is Either.Right -> built.value
        }
        val rosterHex = roster.data.toHex()

        // 2. This person's dealings. The seeds go once the dealings are stored.
        if (own(database, ceremony, ConfederationRitualEvents.DEALINGS) == null) {
            val seeds = ceremony.dealerSeeds?.let(ConfederationRitualEvents::decodeByGroup)
                ?: return failOut(database, localChatRoom, ceremony, "This device lost its dealer seed before dealing", me)
            val dealings = seats.associate { seat ->
                val dealing = ConfederationDkg.participantStep1(roster, seat.roleId, host.getValue(seat.roleId), ByteVector32(seeds.getValue(seat.group)), sessionSeed)
                    .rightOrFail { return failOut(database, localChatRoom, ceremony, "Dealing failed: $it", null) }
                seat.group to ConfederationRitualEvents.Dealing(dealing.record.data.toHex(), dealing.ciphertexts.data.toHex())
            }
            publishOwn(database, localChatRoom, ceremony, plan, ConfederationRitualEvents.DEALINGS, ConfederationRitualEvents.encodeDealings(dealings))
        }
        if (ceremony.dealerSeeds != null) ceremony = update(database, ceremony) { it.copy(dealerSeeds = null) }

        // 3. The coordinator combines everybody's dealings.
        if (me == ceremony.coordinatorPublicKey && own(database, ceremony, ConfederationRitualEvents.BROADCAST) == null) {
            val dealings = perRoleDealings(database, ceremony, plan)
                ?: return moveTo(database, ceremony, ConfederationCeremonyStage.DEALING)
            val step = ConfederationDkg.coordinatorStep1(roster, sessionSeed, dealings)
                .rightOrFail { return failOut(database, localChatRoom, ceremony, "Combining the dealings failed: $it", null) }
            step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it)) }
            publishOwn(
                database, localChatRoom, ceremony, plan, ConfederationRitualEvents.BROADCAST,
                ConfederationRitualEvents.Broadcast(rosterHex, step.broadcast!!.data.toHex()).encode(),
            )
        }
        val sent = database.confederationCeremonyDao().getMessage(ceremony.id, ceremony.coordinatorPublicKey, ConfederationRitualEvents.BROADCAST)
            ?.let { ConfederationRitualEvents.Broadcast.decode(it.payload) }
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.DEALING)
        if (sent.roster != rosterHex) {
            return failOut(database, localChatRoom, ceremony, "The coordinator's roster is not the one this device built", ceremony.coordinatorPublicKey)
        }
        val broadcast = ConfederationBroadcast(ByteVector(sent.broadcast))
        val ownDealings = ConfederationRitualEvents.decodeDealings(own(database, ceremony, ConfederationRitualEvents.DEALINGS)!!.payload)!!
        val ownRecord = { group: HexKey -> ConfederationDealerRecord(ByteVector(ownDealings.getValue(group).record)) }

        // 4. Each role checks the broadcast, derives the key state itself and authorizes the genesis.
        if (own(database, ceremony, ConfederationRitualEvents.AUTHORIZATIONS) == null) {
            var keyState: ConfederationKeyState? = null
            var transitionHash: ByteVector32? = null
            val authorizations = seats.associate { seat ->
                val step = ConfederationDkg.participantStep2(roster, seat.roleId, host.getValue(seat.roleId), sessionSeed, ownRecord(seat.group), broadcast)
                    .rightOrFail { return failOut(database, localChatRoom, ceremony, "Checking the broadcast failed: $it", null) }
                step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it)) }
                keyState = step.keyState
                transitionHash = step.transitionHash
                seat.group to step.authorization!!.toHex()
            }
            ceremony = update(database, ceremony) {
                it.copy(
                    keyState = keyState!!.data.toHex(),
                    transitionHash = transitionHash!!.toHex(),
                    confederationPublicKey = keyState!!.publicKey.value.toHex(),
                )
            }
            publishOwn(database, localChatRoom, ceremony, plan, ConfederationRitualEvents.AUTHORIZATIONS, ConfederationRitualEvents.encodeByGroup(authorizations))
        }
        val keyState = ConfederationKeyState.fromData(ByteVector(ceremony.keyState!!), roster)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "This device's key state no longer reads: $it", null) }
        val transitionHash = ByteVector32(ceremony.transitionHash!!)
        val authorizations = perRole(database, ceremony, plan, ConfederationRitualEvents.AUTHORIZATIONS) { ByteVector64(it) }
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.AUTHORIZING)
        val authorizationList = ConfederationDkg.evidenceList(roster, authorizations)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "The authorizations cannot be listed: $it", null) }

        // 5. Each role acknowledges, having stored what its share is recomputed from.
        if (own(database, ceremony, ConfederationRitualEvents.ACKNOWLEDGMENTS) == null) {
            val acknowledgments = seats.associate { seat ->
                val step = ConfederationDkg.participantAcknowledge(roster, seat.roleId, host.getValue(seat.roleId), transitionHash, authorizationList)
                    .rightOrFail { return failOut(database, localChatRoom, ceremony, "Acknowledging failed: $it", null) }
                step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it)) }
                seat.group to step.acknowledgment!!.toHex()
            }
            publishOwn(database, localChatRoom, ceremony, plan, ConfederationRitualEvents.ACKNOWLEDGMENTS, ConfederationRitualEvents.encodeByGroup(acknowledgments))
        }
        val acknowledgments = perRole(database, ceremony, plan, ConfederationRitualEvents.ACKNOWLEDGMENTS) { ByteVector64(it) }
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.ACKNOWLEDGING)
        val acknowledgmentList = ConfederationDkg.evidenceList(roster, acknowledgments)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "The acknowledgments cannot be listed: $it", null) }

        // 6. The certified genesis, assembled here: no secret is needed, and nobody can hand one over.
        if (ceremony.genesis == null) {
            val step = ConfederationDkg.coordinatorFinalize(keyState, authorizationList, acknowledgmentList)
                .rightOrFail { return failOut(database, localChatRoom, ceremony, "Certifying the genesis failed: $it", null) }
            step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it)) }
            ceremony = update(database, ceremony) { it.copy(genesis = step.genesis!!.data.toHex()) }
        }
        val genesis = ConfederationTransition.fromData(ByteVector(ceremony.genesis!!), null, keyState)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "The genesis does not verify: $it", null) }

        // 7. Each role's share, kept as its recovery package.
        if (ceremony.recoveryPackages == null) {
            val nonces = ConfederationRitualEvents.decodeByGroup(ceremony.recoveryNonces!!)!!
            val packages = seats.associate { seat ->
                val result = ConfederationDkg.participantFinalize(
                    genesis, keyState, seat.roleId, host.getValue(seat.roleId), ownRecord(seat.group), broadcast, ByteVector32(nonces.getValue(seat.group)),
                ).rightOrFail { return failOut(database, localChatRoom, ceremony, "Finalizing this device's share failed: $it", null) }
                seat.group to result.recovery.data.toHex()
            }
            ceremony = update(database, ceremony) {
                it.copy(recoveryPackages = ConfederationRitualEvents.encodeByGroup(packages), stage = ConfederationCeremonyStage.COMPLETE)
            }
            logger.i("Ceremony ${ceremony.id} complete: the confederation's key is ${ceremony.confederationPublicKey?.take(12)}")
            announce(database, ceremony, ChatMessage.TYPE_CONFEDERATION_CEREMONY_COMPLETE, "The confederation's key ceremony finished. Its key is made")
            ConfederationFormation.onComplete(database, ceremony, plan, roster)
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** The roster a ceremony ran over, once every host key is in; null before. */
    internal suspend fun rosterFor(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan): ConfederationRoster? {
        val hostKeys = perRole(database, ceremony, plan, ConfederationRitualEvents.HOST_KEYS) { PublicKey(ByteVector(it)) } ?: return null
        return (plan.roster(hostKeys) as? Either.Right)?.value
    }

    private suspend fun own(database: GizaDatabase, ceremony: ConfederationCeremony, kind: Kind) =
        database.confederationCeremonyDao().getMessage(ceremony.id, ceremony.userPublicKey, kind)

    /** Every role's value from every person's message of [kind], or null while anybody's is missing. */
    private suspend fun <T> perRole(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        plan: Plan,
        kind: Kind,
        read: (String) -> T,
    ): Map<ConfederationRoleId, T>? {
        val byPerson = plan.people.associateWith { person ->
            val message = database.confederationCeremonyDao().getMessage(ceremony.id, person, kind) ?: return null
            ConfederationRitualEvents.decodeByGroup(message.payload) ?: return null
        }
        return plan.seats.associate { seat -> seat.roleId to read(byPerson.getValue(seat.admin).getValue(seat.group)) }
    }

    private suspend fun perRoleDealings(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan): Map<ConfederationRoleId, ConfederationDkgDealing>? {
        val byPerson = plan.people.associateWith { person ->
            val message = database.confederationCeremonyDao().getMessage(ceremony.id, person, ConfederationRitualEvents.DEALINGS) ?: return null
            ConfederationRitualEvents.decodeDealings(message.payload) ?: return null
        }
        return plan.seats.associate { seat ->
            val d = byPerson.getValue(seat.admin).getValue(seat.group)
            seat.roleId to ConfederationDkgDealing(ConfederationDealerRecord(ByteVector(d.record)), ConfederationCiphertexts(ByteVector(d.ciphertexts)))
        }
    }

    private fun culpritOf(plan: Plan, fault: ConfederationFault): HexKey? = fault.role?.let { plan.seatOf(it)?.admin }

    /** A fault said as who and what, for the failure line and the decline everybody sees. */
    private suspend fun describe(database: GizaDatabase, plan: Plan, fault: ConfederationFault): String {
        val who = fault.role?.let(plan::seatOf)?.let { seat ->
            "${ConfederationManager.nameOf(database, seat.admin)} for ${ConfederationManager.nameOf(database, seat.group)}"
        }
        return when (fault.kind) {
            ConfederationFault.Kind.COORDINATOR -> "The coordinator sent something no honest coordinator sends"
            ConfederationFault.Kind.ROLE -> "${who ?: "A participant"} sent something no honest participant sends"
            ConfederationFault.Kind.ROLE_OR_COORDINATOR -> "A share from ${who ?: "a participant"} did not decrypt; either they or the coordinator is at fault"
            ConfederationFault.Kind.UNKNOWN -> "A message from ${who ?: "a participant"} does not verify"
            ConfederationFault.Kind.INVALID_CONFIGURATION -> "The roster and keys make no valid key; nobody is at fault"
        }
    }

    private inline fun <T> Either<Throwable, T>.rightOrFail(onLeft: (String) -> Nothing): T = when (this) {
        is Either.Right -> value
        is Either.Left -> onLeft(value.message ?: value.toString())
    }

    private suspend fun update(
        database: GizaDatabase,
        ceremony: ConfederationCeremony,
        transform: (ConfederationCeremony) -> ConfederationCeremony,
    ): ConfederationCeremony {
        val current = database.confederationCeremonyDao().getCeremony(ceremony.id) ?: ceremony
        val next = transform(current).copy(updatedAt = Clock.System.now())
        database.confederationCeremonyDao().upsert(next)
        return next
    }

    private suspend fun moveTo(database: GizaDatabase, ceremony: ConfederationCeremony, stage: ConfederationCeremonyStage) {
        if (ceremony.stage != stage) update(database, ceremony) { it.copy(stage = stage) }
    }

    /** Says the ceremony is over to everybody, then ends it here. */
    private suspend fun failOut(database: GizaDatabase, localChatRoom: LocalChatRoom, ceremony: ConfederationCeremony, reason: String, culprit: HexKey?) {
        val plan = (planFrom(Opening.decode(ceremony.openingJson) ?: return fail(database, ceremony, reason, culprit)) as? Either.Right)?.value
        broadcast(database, localChatRoom, ceremony, plan, ConfederationRitualEvents.FAILURE, reason)
        fail(database, ceremony, reason, culprit)
    }

    private suspend fun fail(database: GizaDatabase, ceremony: ConfederationCeremony, reason: String, culprit: HexKey?) {
        val current = database.confederationCeremonyDao().getCeremony(ceremony.id) ?: ceremony
        if (!current.isRunning) return
        update(database, current) { it.copy(stage = ConfederationCeremonyStage.FAILED, failureReason = reason, culprit = culprit, dealerSeeds = null) }
        logger.w("Ceremony ${ceremony.id} failed: $reason")
        announce(database, current, ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED, "The confederation's key ceremony ended: $reason")
    }

    private suspend fun publishOwn(database: GizaDatabase, localChatRoom: LocalChatRoom, ceremony: ConfederationCeremony, plan: Plan, kind: Kind, content: String) {
        broadcast(database, localChatRoom, ceremony, plan, kind, content)
        database.confederationCeremonyDao().insertMessage(ConfederationCeremonyMessage(ceremony.id, ceremony.userPublicKey, kind, content))
    }

    /** Queues a rumor for the room's gift wraps, p-tagged to every other person in the roster. */
    private suspend fun broadcast(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        ceremony: ConfederationCeremony,
        plan: Plan?,
        kind: Kind,
        content: String,
        proposalTag: Boolean = false,
    ) {
        val people = plan?.people
            ?: (localChatRoom.localParticipants.map { it.participant.participantPublicKey } + localChatRoom.chatRoom.userPublicKey)
        val tags = people.filter { it != ceremony.userPublicKey }.sorted().map { arrayOf("p", it) }.toTypedArray() +
            arrayOf(ConfederationRitualEvents.sessionTag(ceremony.id)) +
            (if (proposalTag) arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, ceremony.proposalId)) else emptyArray())
        val createdAt = Clock.System.now().epochSeconds
        val id = EventHasher.hashId(pubKey = ceremony.userPublicKey, createdAt = createdAt, kind = kind, tags = tags, content = content)
        database.giftWrapPayloadDao().upsert(
            GiftWrapPayload(
                id = id,
                publicKey = ceremony.userPublicKey,
                chatRoomId = localChatRoom.chatRoom.id,
                kind = kind,
                tags = tags,
                content = content,
                createdAt = Instant.fromEpochSeconds(createdAt),
            )
        )
    }

    /** Feeds in what arrived before the opening did: the inbound path stores every gift wrap first. */
    private suspend fun replayStoredMessages(database: GizaDatabase, ceremony: ConfederationCeremony) {
        database.giftWrapPayloadDao()
            .getByChatRoomAndKinds(ceremony.chatRoomId, (ConfederationRitualEvents.ALL - ConfederationRitualEvents.OPENING).toList())
            .filter { ConfederationRitualEvents.parseSessionId(it.tags) == ceremony.id }
            .forEach { stored ->
                val event = Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")
                if (!record(database, database.confederationCeremonyDao().getCeremony(ceremony.id) ?: return, event)) return
            }
    }

    /** A system line in the ceremony's room. */
    private suspend fun announce(database: GizaDatabase, ceremony: ConfederationCeremony, type: String, content: String) {
        database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = ceremony.coordinatorPublicKey,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = ceremony.chatRoomId,
                content = content,
                messageType = type,
            )
        )
    }

    /**
     * A placeholder profile for every member this device has none for: a room's members and its
     * owner are foreign keys onto `Profile`, as `NostrDao.getOrCreateNip17ChatRoom` says. The
     * placeholder hangs off a kind:0 dated at genesis, which any real profile replaces.
     */
    private suspend fun ensureProfiles(database: GizaDatabase, keys: List<HexKey>) {
        keys.forEach { key ->
            if (database.profileDao().getProfileByPublicKey(key) != null) return@forEach
            val eventId = Crypto.sha256("giza/placeholder-profile/$key".encodeToByteArray()).toHex()
            if (database.nostrEventDao().getNostrEventById(eventId) == null) {
                database.nostrEventDao().insert(
                    NostrEvent(id = eventId, pubKey = key, kind = 0, tags = emptyArray(), content = "{}", sig = "", createdAt = GENESIS_AT)
                )
            }
            database.profileDao().insertPlaceholderProfile(
                Profile(displayName = "LOADING...", publicKey = key, createdAt = GENESIS_AT, nostrEventId = eventId)
            )
        }
    }

    private fun String.hexBytes(): ByteArray = ByteVector(this).toByteArray()
}
