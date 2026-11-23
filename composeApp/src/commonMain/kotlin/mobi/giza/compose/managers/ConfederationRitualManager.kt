package mobi.giza.compose.managers

import mobi.giza.compose.database.repository.DisappearingSettingsStore
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.confederation.ConfederationBroadcast
import fr.acinq.bitcoin.crypto.confederation.ConfederationCiphertexts
import fr.acinq.bitcoin.crypto.confederation.ConfederationDealerRecord
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkg
import fr.acinq.bitcoin.crypto.confederation.ConfederationDkgDealing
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
import mobi.giza.compose.database.model.ConfederationCeremonyHeard
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
import mobi.giza.compose.database.model.ConfederationCeremonyStage
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationAttestation
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents
import mobi.giza.compose.nostr.confederation.ConfederationRitualEvents.Basis
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder.Plan
import mobi.giza.compose.nostr.confederation.ConfederationSigningEvents
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.confederation.ConfederationStatus

/**
 * Runs a confederation's key ceremony across devices, one person per device (docs/confederation.md,
 * Phase 11), over upstream's `ConfederationDkg`, with nobody coordinating it
 * (docs/confederation-without-coordinator.md, D8 to D10).
 *
 * The shape is `ChillDkgRitualManager`'s and for its reasons. The ceremony runs in a NIP-17 room
 * over every admin of every group, on gift-wrapped rumors, and every step is a pure function of what
 * this device has stored, so [advance] decides what to do next from which messages exist, never
 * from the stage, and a device that dies between rounds picks up on the next message or the next
 * [resumeRunning]. Joining is the only thing a member is asked; the rounds after it run by
 * themselves (docs/automatic-key-ceremony.md).
 *
 * What a coordinator did is done on every device:
 *
 * - **The opening** is the basis each device builds from the statements its groups' inboxes opened.
 *   The ceremony's id, its room and its roster follow from it, the same on every device holding
 *   the same statements. A device that holds different ones builds a different attestation, which
 *   every 30381 carries, and the ceremony ends naming the group whose statement differs (D3).
 * - **The session seed** is derived from every person's contribution in their 30381 (D9).
 * - **The broadcast** is computed by every device from the dealings it holds; it takes no secret.
 *   Each 30384 carries its hash, so two devices that were dealt different things find out by name.
 *
 * WARNING: upstream's confederation module is experimental and unaudited. This runs behind
 * `ExperimentalFeatures.confederation`, off in release.
 */
object ConfederationRitualManager {
    private val logger = Logger.withTag("ConfederationRitualManager")

    const val ABANDONED = "Abandoned by a participant"

    // ---- what a ceremony is built from ------------------------------------------------------

    /**
     * The basis for [proposalId] from what this device holds: the proposal and every other group's
     * acceptance, once every group has accepted. Left, with a reason, before that.
     */
    suspend fun basisFor(database: GizaDatabase, proposalId: HexKey): Either<String, Basis> {
        val status = ConfederationManager.status(database, proposalId)
            ?: return Either.Left("This device does not hold the proposal")
        if (status.state != ConfederationProposalState.ACCEPTED) return Either.Left("Not every group has accepted the proposal")
        val proposalRow = database.confederationDao().getEvent(proposalId) ?: return Either.Left("This device does not hold the proposal")
        val acceptances = status.proposal.othersThan(status.proposal.proposingGroup).sorted().map { group ->
            val answer = status.acceptances[group] ?: return Either.Left("No acceptance from ${ConfederationManager.nameOf(database, group)}")
            database.confederationDao().getEvent(answer.id)?.eventJson ?: return Either.Left("No acceptance from ${ConfederationManager.nameOf(database, group)}")
        }
        return Either.Right(Basis(proposalRow.eventJson, acceptances))
    }

    /** The roster's plan from a basis alone: the proposal's own admins and each acceptance's. */
    fun planFrom(basis: Basis): Either<String, Plan> {
        val proposal = Event.fromJsonOrNull(basis.proposalJson)?.let(ConfederationStatements::parseProposal)
            ?: return Either.Left("The proposal cannot be read")
        val lists = mutableMapOf<HexKey, ConfederationAdminList>(proposal.proposingGroup to proposal.proposerAdmins)
        val ids = mutableMapOf(proposal.proposingGroup to proposal.id)
        basis.acceptanceJsons.forEach { json ->
            val answer = Event.fromJsonOrNull(json)?.let(ConfederationStatements::parseAnswer)
                ?.takeIf { it.isAcceptance && it.answers(proposal) }
                ?: return Either.Left("An acceptance cannot be read, or does not answer the proposal")
            lists[answer.group] = answer.admins!!
            ids[answer.group] = answer.id
        }
        return when (val planned = ConfederationRosterBuilder.plan(proposal, lists, ids)) {
            is Either.Left -> Either.Left(planned.value.reason)
            is Either.Right -> Either.Right(planned.value)
        }
    }

    /** The plan [ceremony] runs over, or null if its basis no longer reads. */
    fun planOf(ceremony: ConfederationCeremony): Plan? =
        Basis.decode(ceremony.basisJson)?.let { planFrom(it) as? Either.Right }?.value

    /**
     * The groups and seats [proposalId]'s ceremony is carried between (docs/confederation-dkg-inboxes.md,
     * Phase 4), from the statements alone: what a group's admin carries by, whether or not they have
     * joined. Null until every group has accepted on this device.
     */
    internal suspend fun carryPlan(database: GizaDatabase, proposalId: HexKey): Plan? =
        (basisFor(database, proposalId) as? Either.Right)?.value?.let { planFrom(it) as? Either.Right }?.value

    /**
     * Where [userPublicKey]'s ceremony messages go besides the NIP-17 room: the room of every group they
     * hold a seat in, that this device holds as a Marmot room. Each group's admins carry them on (Phase 4).
     */
    private suspend fun roomsFor(database: GizaDatabase, plan: Plan, userPublicKey: HexKey): List<LocalChatRoom> =
        plan.seatsOf(userPublicKey).map { it.group }.distinct()
            .mapNotNull { group -> database.chatRoomDao().findChatRoomById(group)?.takeIf { it.chatRoom.mlsGroupState != null } }

    /**
     * Everything a person checks before they would join, as a reason or the roster's plan: the
     * basis plans, the statements are accepted in time and nothing this device holds rejects or
     * withdraws them, [userPublicKey] holds a role, and each group this device is in still has the
     * admins and threshold it accepted with.
     */
    internal suspend fun eligibility(database: GizaDatabase, basis: Basis, userPublicKey: HexKey): Either<String, Plan> {
        val plan = when (val planned = planFrom(basis)) {
            is Either.Left -> return Either.Left(planned.value)
            is Either.Right -> planned.value
        }
        if (userPublicKey !in plan.people) return Either.Left("This device's owner holds no role in the confederation")
        val held = ConfederationManager.status(database, plan.proposal.id)?.state
        if (held != ConfederationProposalState.ACCEPTED) return Either.Left("Not every group has accepted the proposal")

        // The admins on their own, so a member who holds no share -- and so cannot read the
        // threshold the group signs with -- still checks who its group put forward. The
        // threshold is compared wherever this device can read it.
        plan.groups.forEach { group ->
            if (database.chatRoomDao().findChatRoomById(group) == null) return@forEach
            val listed = plan.adminLists.getValue(group)
            val admins = RoomAdmins.of(database, group)?.admins ?: return@forEach
            val threshold = FrostSigningManager.completedKey(database, group)?.threshold
            if (admins.map { it.lowercase() }.sorted() != listed.admins || (threshold != null && threshold != listed.threshold)) {
                return Either.Left("The admins of ${ConfederationManager.nameOf(database, group)} have changed since it accepted")
            }
        }
        return Either.Right(plan)
    }

    // ---- joining, and trying again ----------------------------------------------------------

    /** Whether this ceremony is waiting on its member to join. */
    fun isAwaitingJoin(ceremony: ConfederationCeremony): Boolean = ceremony.isRunning && ceremony.approvedAt == null

    /**
     * The roster [userPublicKey] would join [proposalId]'s ceremony over, or why they cannot: what
     * [join] checks before it makes anything. Lets a screen offer the join on a device that holds
     * no ceremony yet, since nothing is made here until its owner joins.
     */
    suspend fun joinable(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey): Either<String, Plan> =
        when (val built = basisFor(database, proposalId)) {
            is Either.Left -> built
            is Either.Right -> eligibility(database, built.value, userPublicKey)
        }

    /**
     * The proposal whose key ceremony runs in [chatRoomId], or null when it carries none this device
     * holds the proposal for. Read from the ceremony messages filed there, sent or received: the
     * room is made by the first one to arrive, so on a device whose owner has not joined, those
     * messages are all the room has to say what it is for.
     */
    suspend fun proposalOfRoom(database: GizaDatabase, chatRoomId: String): HexKey? =
        database.giftWrapPayloadDao()
            .getByChatRoomAndKinds(chatRoomId, ConfederationRitualEvents.ALL.toList())
            .mapNotNull { ConfederationRitualEvents.parseProposalId(it.tags) }
            .distinct()
            .lastOrNull { database.confederationDao().getEvent(it) != null }

    /**
     * Joins the key ceremony for [proposalId] as [userPublicKey]: the one thing a member is asked,
     * offered to every admin of every group once every group has accepted (D7). Makes the ceremony
     * and its room here, sends this person's 30381, and replays what others sent first.
     *
     * After a failed or abandoned attempt it joins the next one: that is **Try again** (D10). A
     * running or finished ceremony is returned as it is. Throws, with a reason a person can read,
     * when this device cannot take part.
     */
    suspend fun join(database: GizaDatabase, proposalId: HexKey, userPublicKey: HexKey, nostrPrivateKey: ByteArray): ConfederationCeremony {
        val latest = database.confederationCeremonyDao().getLatestForProposal(proposalId)?.takeIf { it.userPublicKey == userPublicKey }
        if (latest != null && latest.stage == ConfederationCeremonyStage.COMPLETE) return latest
        if (latest != null && latest.isRunning) {
            if (latest.approvedAt == null) update(database, latest) { it.copy(approvedAt = Clock.System.now()) }
            database.chatRoomDao().findChatRoomById(latest.chatRoomId)?.let { advance(database, it, latest.id, nostrPrivateKey) }
            return database.confederationCeremonyDao().getCeremony(latest.id)!!
        }

        val basis = when (val built = basisFor(database, proposalId)) {
            is Either.Left -> throw IllegalStateException(built.value)
            is Either.Right -> built.value
        }
        val plan = when (val checked = eligibility(database, basis, userPublicKey)) {
            is Either.Left -> throw IllegalStateException(checked.value)
            is Either.Right -> checked.value
        }
        val attempt = (latest?.attempt ?: 0) + 1

        ensureProfiles(database, plan.people)
        // Every device makes the same room: its id is the set of its people (D8).
        val room = database.nostrNip17Dao().createNip17ChatRoom(
            userPublicKey = userPublicKey,
            participantPublicKeys = plan.people.filter { it != userPublicKey },
            subject = plan.proposal.name,
        ) ?: throw IllegalStateException("Could not make the ceremony's room")

        val ceremony = newCeremony(database, room.chatRoom.id, userPublicKey, basis, plan, attempt).copy(approvedAt = Clock.System.now())
        database.confederationCeremonyDao().upsert(ceremony)
        announce(
            database, ceremony, ChatMessage.TYPE_CONFEDERATION_CEREMONY_STARTED,
            if (attempt == 1) "The confederation's key ceremony started" else "The confederation's key ceremony started again, as attempt $attempt",
        )
        replayStoredMessages(database, ceremony, nostrPrivateKey)
        database.confederationCeremonyDao().getCeremony(ceremony.id)?.takeIf { it.isRunning }?.let {
            advance(database, room, it.id, nostrPrivateKey)
        }
        return database.confederationCeremonyDao().getCeremony(ceremony.id)!!
    }

    private fun newCeremony(database: GizaDatabase, chatRoomId: String, user: HexKey, basis: Basis, plan: Plan, attempt: Int): ConfederationCeremony {
        val groups = plan.seatsOf(user).map { it.group }
        return ConfederationCeremony(
            id = ConfederationAttestation.ceremonyId(plan.proposal.id, attempt),
            chatRoomId = chatRoomId,
            proposalId = plan.proposal.id,
            userPublicKey = user,
            basisJson = basis.encode(),
            attempt = attempt,
            attestationRef = plan.attestationRef.toByteArray().toHex(),
            seedContribution = RandomInstance.bytes(32).toHex(),
            // Fresh per role, and persisted: the dealing is a pure function of the seed, which is
            // what lets a device that died before sending it send the same one.
            dealerSeeds = ConfederationRitualEvents.encodeByGroup(groups.associateWith { RandomInstance.bytes(32).toHex() }),
            recoveryNonces = ConfederationRitualEvents.encodeByGroup(groups.associateWith { RandomInstance.bytes(32).toHex() }),
        )
    }

    /** Ends a running ceremony for everybody, as any participant may: the failure is signed, so it takes the key. */
    suspend fun abandon(database: GizaDatabase, sessionId: String, nostrPrivateKey: ByteArray) {
        val ceremony = database.confederationCeremonyDao().getCeremony(sessionId)?.takeIf { it.isRunning } ?: return
        val room = database.chatRoomDao().findChatRoomById(ceremony.chatRoomId) ?: return
        failOut(database, room, ceremony, ABANDONED, culprit = null, nostrPrivateKey)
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

    // ---- inbound ---------------------------------------------------------------------------

    /**
     * Feeds one inbound envelope in and moves each ceremony it touches as far as it will go. Safe to
     * call twice with the same envelope. Only an envelope of signed events is read
     * (docs/confederation-dkg-inboxes.md, Phase 3): a bare rumor of a ritual kind is from a build that
     * no longer speaks for anyone, and is dropped. Each event is verified, filed as heard, and read
     * only by a ceremony this device's owner has joined; one for a ceremony not joined here waits in
     * what was heard, and is replayed when its owner joins.
     */
    suspend fun process(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        if (innerEvent.kind != ConfederationRitualEvents.CARRIED) {
            logger.w("Ceremony message kind ${innerEvent.kind} from ${innerEvent.pubKey.take(8)} is not a carried, signed one; dropping")
            return
        }
        val events = verifiedEvents(innerEvent) ?: return
        receive(database, events, userPublicKey, nostrPrivateKey)
    }

    /**
     * An envelope heard in [groupRoom], a group's own Marmot room (docs/confederation-dkg-inboxes.md,
     * Phase 4): written there by a seated person, or carried in by an admin. What the group's admins owe
     * the other groups' inboxes, and read like any other. A member who is not one of the group's admins
     * has nothing to do with the ceremony, and files nothing.
     */
    suspend fun processFromRoom(
        database: GizaDatabase,
        groupRoom: LocalChatRoom,
        envelope: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
    ) {
        if (envelope.kind != ConfederationRitualEvents.CARRIED) return
        val roomId = groupRoom.chatRoom.id
        if (RoomAdmins.of(database, roomId)?.admins?.contains(userPublicKey) != true) return
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: return
        val events = verifiedEvents(envelope) ?: return
        ConfederationBridge.heardInRoom(database, roomId, ConfederationBridge.CarryScope.Ceremony(proposalId), events, userPublicKey)
        receive(database, events, userPublicKey, nostrPrivateKey)
    }

    /**
     * An envelope that came in through [inboxRoomId]'s inbox from another group's admin (Phase 4): it
     * has crossed, so nobody of this group need carry it out. With [nostrPrivateKey] it is acted on at
     * once; without, it is only filed, and replayed when its owner joins or the next message comes.
     */
    suspend fun receiveFromInbox(database: GizaDatabase, inboxRoomId: String, envelope: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray?) {
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: return
        val events = verifiedEvents(envelope) ?: return
        ConfederationBridge.heardInInbox(database, inboxRoomId, ConfederationBridge.CarryScope.Ceremony(proposalId), events, userPublicKey)
        if (nostrPrivateKey == null) {
            events.forEach { event -> ConfederationRitualEvents.parseSessionId(event.tags)?.let { hear(database, it, event) } }
            return
        }
        receive(database, events, userPublicKey, nostrPrivateKey)
    }

    /** Queues [events] for [groupRoomId]'s room as one envelope from [userPublicKey]: a carrier's, carrying in. */
    internal suspend fun queueEnvelope(database: GizaDatabase, groupRoomId: String, proposalId: HexKey, userPublicKey: HexKey, events: List<Event>): Boolean {
        val room = database.chatRoomDao().findChatRoomById(groupRoomId)?.takeIf { it.chatRoom.mlsGroupState != null } ?: return false
        writeIntoRoom(database, room, proposalId, userPublicKey, events)
        return true
    }

    /**
     * Each of [events], verified already, filed as heard and read by the ceremony this device's owner has
     * joined, if any, through the ceremony's NIP-17 room while it is still the channel a failure goes back on.
     */
    private suspend fun receive(database: GizaDatabase, events: List<Event>, userPublicKey: HexKey, nostrPrivateKey: ByteArray) {
        events.forEach { event ->
            val sessionId = ConfederationRitualEvents.parseSessionId(event.tags) ?: return@forEach
            hear(database, sessionId, event)
            val ceremony = database.confederationCeremonyDao().getCeremony(sessionId)?.takeIf { it.userPublicKey == userPublicKey }
                ?: return@forEach
            if (!ceremony.isRunning) return@forEach
            val room = database.chatRoomDao().findChatRoomById(ceremony.chatRoomId) ?: return@forEach
            if (!record(database, room, ceremony, event, nostrPrivateKey)) return@forEach
            advance(database, room, ceremony.id, nostrPrivateKey)
        }
    }

    /**
     * The events [envelope] carries that this device will read: each signed by its author, of a kind a
     * person signs, naming a session, and about the proposal the envelope names. Null when the envelope
     * names no proposal or carries nothing readable.
     */
    private fun verifiedEvents(envelope: Event): List<Event>? {
        val proposalId = ConfederationRitualEvents.parseProposalId(envelope.tags) ?: run {
            logger.w("Envelope ${envelope.id.take(8)} names no proposal; dropping")
            return null
        }
        val carried = ConfederationRitualEvents.decodeCarried(envelope.content) ?: run {
            logger.w("Envelope ${envelope.id.take(8)} carries nothing readable; dropping")
            return null
        }
        return carried.filter { event ->
            when {
                !event.verify() -> false.also { logger.w("A carried ceremony message ${event.id.take(8)} does not verify as ${event.pubKey.take(8)}'s; dropping") }
                event.kind !in ConfederationRitualEvents.SIGNED -> false
                ConfederationRitualEvents.parseProposalId(event.tags) != proposalId -> false.also {
                    logger.w("Ceremony message ${event.id.take(8)} is about another proposal than its envelope; dropping")
                }
                else -> true
            }
        }
    }

    /**
     * Files [event] as heard for [sessionId], whatever this device makes of it next: what a ceremony
     * joined later is replayed from, by whichever path its messages came
     * (docs/confederation-dkg-inboxes.md, Phase 2). A repeat changes nothing.
     */
    private suspend fun hear(database: GizaDatabase, sessionId: String, event: Event) {
        val proposalId = ConfederationRitualEvents.parseProposalId(event.tags) ?: return
        database.confederationCeremonyDao().insertCeremonyHeard(
            ConfederationCeremonyHeard(event.id, proposalId, sessionId, event.kind, event.pubKey, event.toJson())
        )
    }

    /**
     * Files one message. Returns false when it ended the ceremony. Per-person messages are taken
     * only from a person the roster names, carrying a value for exactly the roles they hold; a
     * failure only from someone in the ceremony.
     */
    private suspend fun record(database: GizaDatabase, room: LocalChatRoom, ceremony: ConfederationCeremony, innerEvent: Event, nostrPrivateKey: ByteArray): Boolean {
        val plan = planOf(ceremony) ?: return true
        val sender = innerEvent.pubKey

        when (innerEvent.kind) {
            in ConfederationRitualEvents.PER_PERSON -> {
                val groups = plan.seatsOf(sender).map { it.group }.toSet()
                if (groups.isEmpty()) {
                    logger.w("Ceremony ${ceremony.id}: kind ${innerEvent.kind} from ${sender.take(8)}, who holds no role; ignoring")
                    return true
                }
                val keys = when (innerEvent.kind) {
                    ConfederationRitualEvents.HOST_KEYS -> {
                        val hostKeys = ConfederationRitualEvents.HostKeys.decode(innerEvent.content) ?: return true
                        if (hostKeys.attestation != ceremony.attestationRef) {
                            // D3: somebody built the roster from other statements than this device holds.
                            val differing = plan.acceptanceIds.filter { (group, id) -> hostKeys.statements[group] != id }.keys
                            val named = differing.map { ConfederationManager.nameOf(database, it) }.ifEmpty { listOf("one of the groups") }
                            failOut(
                                database, room, ceremony,
                                "${ConfederationManager.nameOf(database, sender)} holds a different statement from ${named.joinToString()} than this device does",
                                culprit = null, nostrPrivateKey,
                            )
                            return false
                        }
                        hostKeys.keys.keys
                    }
                    ConfederationRitualEvents.DEALINGS -> ConfederationRitualEvents.decodeDealings(innerEvent.content)?.keys
                    ConfederationRitualEvents.AUTHORIZATIONS -> ConfederationRitualEvents.Authorizations.decode(innerEvent.content)?.values?.keys
                    else -> ConfederationRitualEvents.decodeByGroup(innerEvent.content)?.keys
                }
                if (keys != groups) {
                    logger.w("Ceremony ${ceremony.id}: kind ${innerEvent.kind} from ${sender.take(8)} is not one value per role; ignoring")
                    return true
                }
                // One message per person per step, and a person's message is the same bytes each time
                // it is sent. Two different ones, each signed, are proof the person said two things.
                val held = database.confederationCeremonyDao().getMessage(ceremony.id, sender, innerEvent.kind)
                if (held != null && held.payload != innerEvent.content) {
                    failOut(database, room, ceremony, describeEquivocation(database, ceremony, sender, innerEvent), culprit = sender, nostrPrivateKey)
                    return false
                }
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

    // ---- the rounds ----------------------------------------------------------------------------

    /**
     * Takes every step the stored messages now allow, in protocol order, stopping at the first
     * still waiting on somebody. Each step asks whether its output exists, not what the stage
     * says, so re-entering after a crash or a redelivery repeats no work and skips none.
     */
    private suspend fun advance(database: GizaDatabase, localChatRoom: LocalChatRoom, sessionId: String, nostrPrivateKey: ByteArray) {
        var ceremony = database.confederationCeremonyDao().getCeremony(sessionId) ?: return
        if (!ceremony.isRunning || ceremony.approvedAt == null) return

        val plan = planOf(ceremony) ?: return fail(database, ceremony, "The statements it was built from no longer read", null)
        val me = ceremony.userPublicKey
        val seats = plan.seatsOf(me)
        val host = seats.associate { it.roleId to ConfederationRosterBuilder.hostSecretKey(nostrPrivateKey, it.group, plan.proposal.id) }

        // 1. This person's host keys, one per role, with their part of the seed and the attestation.
        if (own(database, ceremony, ConfederationRitualEvents.HOST_KEYS) == null) {
            publishOwn(
                database, localChatRoom, ceremony, plan, ConfederationRitualEvents.HOST_KEYS,
                ConfederationRitualEvents.HostKeys(
                    keys = seats.associate { it.group to host.getValue(it.roleId).publicKey().value.toHex() },
                    seed = ceremony.seedContribution!!,
                    attestation = ceremony.attestationRef!!,
                    statements = plan.acceptanceIds,
                ).encode(),
                nostrPrivateKey,
            )
        }
        val hostMessages = plan.people.associateWith { person ->
            database.confederationCeremonyDao().getMessage(ceremony.id, person, ConfederationRitualEvents.HOST_KEYS)
                ?.let { ConfederationRitualEvents.HostKeys.decode(it.payload) }
                ?: return moveTo(database, ceremony, ConfederationCeremonyStage.COLLECTING_HOST_KEYS)
        }
        val hostKeys = plan.seats.associate { seat -> seat.roleId to PublicKey(ByteVector(hostMessages.getValue(seat.admin).keys.getValue(seat.group))) }
        val roster = when (val built = plan.roster(hostKeys)) {
            is Either.Left -> return failOut(database, localChatRoom, ceremony, "The roster cannot be built: ${built.value.message}", null, nostrPrivateKey)
            is Either.Right -> built.value
        }
        // D9: everybody's seed, in roster order, after every host key is in and before anybody deals.
        val sessionSeed = ConfederationAttestation.sessionSeed(plan.attestationRef, ceremony.attempt, plan.people.map { hostMessages.getValue(it).seed })

        // 2. This person's dealings. The seeds go once the dealings are stored.
        if (own(database, ceremony, ConfederationRitualEvents.DEALINGS) == null) {
            val seeds = ceremony.dealerSeeds?.let(ConfederationRitualEvents::decodeByGroup)
                ?: return failOut(database, localChatRoom, ceremony, "This device lost its dealer seed before dealing", me, nostrPrivateKey)
            val dealings = seats.associate { seat ->
                val dealing = ConfederationDkg.participantStep1(roster, seat.roleId, host.getValue(seat.roleId), ByteVector32(seeds.getValue(seat.group)), sessionSeed)
                    .rightOrFail { return failOut(database, localChatRoom, ceremony, "Dealing failed: $it", null, nostrPrivateKey) }
                seat.group to ConfederationRitualEvents.Dealing(dealing.record.data.toHex(), dealing.ciphertexts.data.toHex())
            }
            publishOwn(database, localChatRoom, ceremony, plan, ConfederationRitualEvents.DEALINGS, ConfederationRitualEvents.encodeDealings(dealings), nostrPrivateKey)
        }
        if (ceremony.dealerSeeds != null) ceremony = update(database, ceremony) { it.copy(dealerSeeds = null) }

        // 3. The broadcast, computed here from everybody's dealings: it needs no secret (D8).
        val dealings = perRoleDealings(database, ceremony, plan)
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.DEALING)
        val combined = ConfederationDkg.coordinatorStep1(roster, sessionSeed, dealings)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "Combining the dealings failed: $it", null, nostrPrivateKey) }
        combined.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it), nostrPrivateKey) }
        val broadcast = ConfederationBroadcast(ByteVector(combined.broadcast!!.toByteArray()))
        val broadcastHash = Crypto.sha256(broadcast.toByteArray()).toHex()
        val ownDealings = ConfederationRitualEvents.decodeDealings(own(database, ceremony, ConfederationRitualEvents.DEALINGS)!!.payload)!!
        val ownRecord = { group: HexKey -> ConfederationDealerRecord(ByteVector(ownDealings.getValue(group).record)) }

        // 4. Each role checks the broadcast, derives the key state itself and authorizes the genesis.
        if (own(database, ceremony, ConfederationRitualEvents.AUTHORIZATIONS) == null) {
            var keyState: ConfederationKeyState? = null
            var transitionHash: ByteVector32? = null
            val authorizations = seats.associate { seat ->
                val step = ConfederationDkg.participantStep2(roster, seat.roleId, host.getValue(seat.roleId), sessionSeed, ownRecord(seat.group), broadcast)
                    .rightOrFail { return failOut(database, localChatRoom, ceremony, "Checking the broadcast failed: $it", null, nostrPrivateKey) }
                step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it), nostrPrivateKey) }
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
            publishOwn(
                database, localChatRoom, ceremony, plan, ConfederationRitualEvents.AUTHORIZATIONS,
                ConfederationRitualEvents.Authorizations(authorizations, broadcastHash).encode(),
                nostrPrivateKey,
            )
        }
        val authorizationMessages = plan.people.associateWith { person ->
            database.confederationCeremonyDao().getMessage(ceremony.id, person, ConfederationRitualEvents.AUTHORIZATIONS)
                ?.let { ConfederationRitualEvents.Authorizations.decode(it.payload) }
                ?: return moveTo(database, ceremony, ConfederationCeremonyStage.AUTHORIZING)
        }
        // Two devices dealt different things computed different broadcasts: say who, before a signature fails on it.
        authorizationMessages.filterValues { it.broadcast != broadcastHash }.keys.takeIf { it.isNotEmpty() }?.let { others ->
            val names = others.map { ConfederationManager.nameOf(database, it) }
            return failOut(database, localChatRoom, ceremony, "${names.joinToString()} received different dealings than this device did", null, nostrPrivateKey)
        }
        val keyState = ConfederationKeyState.fromData(ByteVector(ceremony.keyState!!), roster)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "This device's key state no longer reads: $it", null, nostrPrivateKey) }
        val transitionHash = ByteVector32(ceremony.transitionHash!!)
        val authorizations = plan.seats.associate { seat ->
            seat.roleId to ByteVector64(authorizationMessages.getValue(seat.admin).values.getValue(seat.group))
        }
        val authorizationList = ConfederationDkg.evidenceList(roster, authorizations)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "The authorizations cannot be listed: $it", null, nostrPrivateKey) }

        // 5. Each role acknowledges, having stored what its share is recomputed from.
        if (own(database, ceremony, ConfederationRitualEvents.ACKNOWLEDGMENTS) == null) {
            val acknowledgments = seats.associate { seat ->
                val step = ConfederationDkg.participantAcknowledge(roster, seat.roleId, host.getValue(seat.roleId), transitionHash, authorizationList)
                    .rightOrFail { return failOut(database, localChatRoom, ceremony, "Acknowledging failed: $it", null, nostrPrivateKey) }
                step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it), nostrPrivateKey) }
                seat.group to step.acknowledgment!!.toHex()
            }
            publishOwn(database, localChatRoom, ceremony, plan, ConfederationRitualEvents.ACKNOWLEDGMENTS, ConfederationRitualEvents.encodeByGroup(acknowledgments), nostrPrivateKey)
        }
        val acknowledgments = perRole(database, ceremony, plan, ConfederationRitualEvents.ACKNOWLEDGMENTS) { ByteVector64(it) }
            ?: return moveTo(database, ceremony, ConfederationCeremonyStage.ACKNOWLEDGING)
        val acknowledgmentList = ConfederationDkg.evidenceList(roster, acknowledgments)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "The acknowledgments cannot be listed: $it", null, nostrPrivateKey) }

        // 6. The certified genesis, assembled here: no secret is needed, and nobody can hand one over.
        if (ceremony.genesis == null) {
            val step = ConfederationDkg.coordinatorFinalize(keyState, authorizationList, acknowledgmentList)
                .rightOrFail { return failOut(database, localChatRoom, ceremony, "Certifying the genesis failed: $it", null, nostrPrivateKey) }
            step.fault?.let { return failOut(database, localChatRoom, ceremony, describe(database, plan, it), culpritOf(plan, it), nostrPrivateKey) }
            ceremony = update(database, ceremony) { it.copy(genesis = step.genesis!!.data.toHex()) }
        }
        val genesis = ConfederationTransition.fromData(ByteVector(ceremony.genesis!!), null, keyState)
            .rightOrFail { return failOut(database, localChatRoom, ceremony, "The genesis does not verify: $it", null, nostrPrivateKey) }

        // 7. Each role's share, kept as its recovery package.
        if (ceremony.recoveryPackages == null) {
            val nonces = ConfederationRitualEvents.decodeByGroup(ceremony.recoveryNonces!!)!!
            val packages = seats.associate { seat ->
                val result = ConfederationDkg.participantFinalize(
                    genesis, keyState, seat.roleId, host.getValue(seat.roleId), ownRecord(seat.group), broadcast, ByteVector32(nonces.getValue(seat.group)),
                ).rightOrFail { return failOut(database, localChatRoom, ceremony, "Finalizing this device's share failed: $it", null, nostrPrivateKey) }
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
        val hostKeys = plan.seats.associate { seat ->
            val message = database.confederationCeremonyDao().getMessage(ceremony.id, seat.admin, ConfederationRitualEvents.HOST_KEYS)
                ?.let { ConfederationRitualEvents.HostKeys.decode(it.payload) } ?: return null
            seat.roleId to PublicKey(ByteVector(message.keys[seat.group] ?: return null))
        }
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

    /**
     * Two different messages of one step from one person, both signed by them: said as who, which
     * step, and the two event ids, which anyone holding them can check (docs/confederation-dkg-inboxes.md,
     * Phase 3). A NIP-17 seal could be denied; a signed event cannot.
     */
    private suspend fun describeEquivocation(database: GizaDatabase, ceremony: ConfederationCeremony, sender: HexKey, second: Event): String {
        val first = database.confederationCeremonyDao().getCeremonyHeardForSession(ceremony.id)
            .firstOrNull { it.pubKey == sender && it.kind == second.kind && it.id != second.id }?.id
        val step = when (second.kind) {
            ConfederationRitualEvents.HOST_KEYS -> "host keys"
            ConfederationRitualEvents.DEALINGS -> "dealings"
            ConfederationRitualEvents.AUTHORIZATIONS -> "authorizations"
            else -> "acknowledgments"
        }
        val ids = listOfNotNull(first, second.id).joinToString(" and ") { it.take(12) }
        return "${ConfederationManager.nameOf(database, sender)} sent two different $step, both signed ($ids)"
    }

    private fun culpritOf(plan: Plan, fault: ConfederationFault): HexKey? = fault.role?.let { plan.seatOf(it)?.admin }

    /**
     * A fault said as who and what, for the failure line and the decline everybody sees. There is
     * no coordinator to blame: what upstream calls the coordinator is this device, computing the
     * broadcast from the dealings it was sent.
     */
    private suspend fun describe(database: GizaDatabase, plan: Plan, fault: ConfederationFault): String {
        val who = fault.role?.let(plan::seatOf)?.let { seat ->
            "${ConfederationManager.nameOf(database, seat.admin)} for ${ConfederationManager.nameOf(database, seat.group)}"
        }
        return when (fault.kind) {
            ConfederationFault.Kind.COORDINATOR -> "The dealings this device was sent do not combine; a participant sent something no honest participant sends"
            ConfederationFault.Kind.ROLE -> "${who ?: "A participant"} sent something no honest participant sends"
            ConfederationFault.Kind.ROLE_OR_COORDINATOR -> "A share dealt by ${who ?: "a participant"} did not decrypt here"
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
    private suspend fun failOut(database: GizaDatabase, localChatRoom: LocalChatRoom, ceremony: ConfederationCeremony, reason: String, culprit: HexKey?, nostrPrivateKey: ByteArray) {
        broadcast(database, localChatRoom, ceremony, planOf(ceremony), ConfederationRitualEvents.FAILURE, reason, nostrPrivateKey)
        fail(database, ceremony, reason, culprit)
    }

    private suspend fun fail(database: GizaDatabase, ceremony: ConfederationCeremony, reason: String, culprit: HexKey?) {
        val current = database.confederationCeremonyDao().getCeremony(ceremony.id) ?: ceremony
        if (!current.isRunning) return
        update(database, current) { it.copy(stage = ConfederationCeremonyStage.FAILED, failureReason = reason, culprit = culprit, dealerSeeds = null) }
        logger.w("Ceremony ${ceremony.id} failed: $reason")
        announce(database, current, ChatMessage.TYPE_CONFEDERATION_CEREMONY_FAILED, "The confederation's key ceremony ended: $reason")
    }

    private suspend fun publishOwn(database: GizaDatabase, localChatRoom: LocalChatRoom, ceremony: ConfederationCeremony, plan: Plan, kind: Kind, content: String, nostrPrivateKey: ByteArray) {
        broadcast(database, localChatRoom, ceremony, plan, kind, content, nostrPrivateKey)
        database.confederationCeremonyDao().insertMessage(ConfederationCeremonyMessage(ceremony.id, ceremony.userPublicKey, kind, content))
    }

    /**
     * Signs one message as this device's owner and queues it, carried (Phase 3): the signed event in
     * a [ConfederationRitualEvents.CARRIED] envelope, queued for the room's gift wraps and p-tagged to
     * every other person in the roster, as long as the NIP-17 room is the channel. The event names
     * its session, proposal and attempt, so it means the same wherever it is carried; the envelope
     * names them too, so a stored envelope is released with its ceremony.
     */
    private suspend fun broadcast(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        ceremony: ConfederationCeremony,
        plan: Plan?,
        kind: Kind,
        content: String,
        nostrPrivateKey: ByteArray,
    ) {
        val ceremonyTags = arrayOf(
            ConfederationRitualEvents.sessionTag(ceremony.id),
            arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, ceremony.proposalId),
            arrayOf(ConfederationRitualEvents.ATTEMPT_TAG, ceremony.attempt.toString()),
        )
        val signed = NostrSignerSync(KeyPair(nostrPrivateKey)).sign<Event>(Clock.System.now().epochSeconds, kind, ceremonyTags, content)
        check(signed.pubKey == ceremony.userPublicKey) { "A ceremony message has to be signed by the person whose ceremony it is" }
        hear(database, ceremony.id, signed)

        val people = plan?.people
            ?: (localChatRoom.localParticipants.map { it.participant.participantPublicKey } + localChatRoom.chatRoom.userPublicKey)
        val baseTags = people.filter { it != ceremony.userPublicKey }.sorted().map { arrayOf("p", it) }.toTypedArray() + ceremonyTags
        val envelope = ConfederationRitualEvents.encodeCarried(listOf(signed))
        val createdAt = Clock.System.now().epochSeconds
        // Expires after at least the ceremony floor, stamped before the id is hashed
        // (docs/disappearing-messages.md, D2).
        val tags = DisappearingSettingsStore(database).stamp(localChatRoom.chatRoom.id, ceremony.userPublicKey, ConfederationRitualEvents.CARRIED, createdAt, baseTags)
        val id = EventHasher.hashId(pubKey = ceremony.userPublicKey, createdAt = createdAt, kind = ConfederationRitualEvents.CARRIED, tags = tags, content = envelope)
        database.giftWrapPayloadDao().upsert(
            GiftWrapPayload(
                id = id,
                publicKey = ceremony.userPublicKey,
                chatRoomId = localChatRoom.chatRoom.id,
                kind = ConfederationRitualEvents.CARRIED,
                tags = tags,
                content = envelope,
                createdAt = Instant.fromEpochSeconds(createdAt),
            )
        )

        // And into the room of every group the person holds a seat in, whose admins carry it to every
        // group's inbox (Phase 4). This device's owner is one of those admins.
        val seatPlan = plan ?: return
        roomsFor(database, seatPlan, ceremony.userPublicKey).forEach { room ->
            writeIntoRoom(database, room, ceremony.proposalId, ceremony.userPublicKey, listOf(signed))
            ConfederationBridge.heardInRoom(database, room.chatRoom.id, ConfederationBridge.CarryScope.Ceremony(ceremony.proposalId), listOf(signed), ceremony.userPublicKey)
        }
    }

    /** Queues an envelope of [events] for a group's Marmot [room], encrypted to the room as a group event. */
    private suspend fun writeIntoRoom(database: GizaDatabase, room: LocalChatRoom, proposalId: HexKey, userPublicKey: HexKey, events: List<Event>) {
        // Names the room, so the same events written into two rooms -- by someone seated in two
        // groups -- are two envelopes rather than one row overwriting the other.
        val tags = arrayOf(arrayOf(ConfederationRitualEvents.PROPOSAL_TAG, proposalId), arrayOf(ConfederationSigningEvents.ROOM_TAG, room.chatRoom.id))
        val content = ConfederationRitualEvents.encodeCarried(events)
        val createdAt = Clock.System.now().epochSeconds
        val id = EventHasher.hashId(userPublicKey, createdAt, ConfederationRitualEvents.CARRIED, tags, content)
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = id,
                publicKey = userPublicKey,
                kind = ConfederationRitualEvents.CARRIED,
                createdAt = Instant.fromEpochSeconds(createdAt),
                tags = tags,
                content = content,
                chatRoomId = room.chatRoom.id,
            )
        )
    }

    /**
     * Feeds in what arrived before this device's owner joined: what was heard, by any path
     * (docs/confederation-dkg-inboxes.md, Phase 2), and the envelopes the inbound path stored as gift
     * wraps before there was anywhere to hear them. Everything is verified again: what was stored as
     * heard may be from before messages were signed.
     */
    private suspend fun replayStoredMessages(database: GizaDatabase, ceremony: ConfederationCeremony, nostrPrivateKey: ByteArray) {
        val room = database.chatRoomDao().findChatRoomById(ceremony.chatRoomId) ?: return
        val heard = database.confederationCeremonyDao().getCeremonyHeardForSession(ceremony.id)
            .mapNotNull { Event.fromJsonOrNull(it.eventJson) }
        val wrapped = database.giftWrapPayloadDao()
            .getByKinds(listOf(ConfederationRitualEvents.CARRIED))
            .filter { ConfederationRitualEvents.parseSessionId(it.tags) == ceremony.id }
            .flatMap { verifiedEvents(Event(it.id, it.publicKey, it.createdAt.epochSeconds, it.kind, it.tags, it.content, "")).orEmpty() }
        (heard + wrapped)
            .distinctBy { it.id }
            .filter { it.pubKey != ceremony.userPublicKey && it.kind in ConfederationRitualEvents.SIGNED && it.verify() }
            .filter { ConfederationRitualEvents.parseSessionId(it.tags) == ceremony.id }
            .sortedBy { it.createdAt }
            .forEach { event ->
                if (!record(database, room, database.confederationCeremonyDao().getCeremony(ceremony.id) ?: return, event, nostrPrivateKey)) return
            }
    }

    /** A system line in the ceremony's room. */
    private suspend fun announce(database: GizaDatabase, ceremony: ConfederationCeremony, type: String, content: String) {
        database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = ceremony.userPublicKey,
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
}
