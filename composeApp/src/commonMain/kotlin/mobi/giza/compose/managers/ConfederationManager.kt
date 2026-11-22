package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.crypto.random.RandomInstance
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.extensions.toNpub
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlin.time.Instant
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalAcceptanceEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalRejectionEvent
import mobi.giza.compose.nostr.confederation.ConfederationProposalWithdrawalEvent
import mobi.giza.compose.nostr.confederation.ConfederationSeal
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import fr.acinq.bitcoin.PrivateKey
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * The confederation's events on this device: filing them, and reading a proposal's state back
 * (docs/confederation.md).
 */
object ConfederationManager {
    private val logger = Logger.withTag("ConfederationManager")

    /**
     * Files [event] if it is a well-formed confederation event that its author's key signed.
     * Returns whether it was new.
     *
     * The author is a group's npub, which is also its room id, so "did this group sign it" is
     * [GroupKeyStateEvent.isSignedByRoom] with the event's own author -- a plain nostr signature
     * check, since a FROST signature is an ordinary BIP 340 one.
     */
    suspend fun record(database: GizaDatabase, event: Event): Boolean {
        if (!ConfederationKinds.isConfederationKind(event.kind)) return false
        if (!GroupKeyStateEvent.isSignedByRoom(event, event.pubKey)) {
            logger.w("Confederation event ${event.id.take(8)} does not verify as its author's; dropping")
            return false
        }

        val (proposalId, invitees) = when (event.kind) {
            ConfederationKinds.PROPOSAL -> ConfederationProposalEvent.parse(event)
                ?.let { it.id to it.groupPublicKeys }
            ConfederationKinds.ACCEPTANCE -> ConfederationProposalAcceptanceEvent.parse(event)
                ?.let { it.proposalId to emptyList() }
            ConfederationKinds.REJECTION -> ConfederationProposalRejectionEvent.parse(event)
                ?.let { it.proposalId to emptyList() }
            ConfederationKinds.WITHDRAWAL -> ConfederationProposalWithdrawalEvent.parse(event)
                ?.let { it.proposalId to emptyList() }
            // Filed under its own id, and under every group it names, so each member group finds it.
            ConfederationKinds.CHARTER -> ConfederationCharterEvent.parse(event)
                ?.let { it.id to it.groups }
            else -> null
        } ?: run {
            logger.w("Confederation event ${event.id.take(8)} of kind ${event.kind} is not well formed; dropping")
            return false
        }

        val filed = database.confederationDao().record(
            ConfederationEvent(
                id = event.id,
                kind = event.kind,
                pubKey = event.pubKey,
                proposalId = proposalId,
                eventCreatedAt = event.createdAt,
                eventJson = event.toJson(),
            ),
            invitees = invitees,
        )
        // Once per event, by construction: the row above is written once. An answer filed
        // before its proposal had nothing to name, so the proposal writes its lines now --
        // relays deliver in any order, and a proposal and its proposer's acceptance share a
        // second, so which comes first is down to their ids.
        if (filed) runCatching {
            announce(database, event, proposalId)
            if (event.kind == ConfederationKinds.PROPOSAL) {
                database.confederationDao().getEventsForProposal(proposalId)
                    .filter { it.kind in ConfederationKinds.ANSWERS }
                    .forEach { announce(database, it.toEvent(), proposalId) }
            }
        }.onFailure { logger.w(throwable = it) { "Filed ${event.id.take(8)} but could not write its line" } }
        return filed
    }

    /**
     * A system line in every room on this device that [event] concerns: each group its
     * proposal names (docs/confederation.md, Phase 6). An answer whose proposal this device does
     * not hold yet gets its line when the proposal is filed.
     */
    private suspend fun announce(database: GizaDatabase, event: Event, proposalId: HexKey) {
        if (event.kind == ConfederationKinds.CHARTER) return announceCharter(database, event)
        val proposal = proposal(database, proposalId) ?: return
        val rooms = proposal.groupPublicKeys.mapNotNull { database.chatRoomDao().findChatRoomById(it) }
        if (rooms.isEmpty()) return

        rooms.forEach { room ->
            val roomId = room.chatRoom.id
            val who = nameOf(database, event.pubKey, roomId)
            val (type, content) = when (event.kind) {
                ConfederationKinds.PROPOSAL ->
                    ChatMessage.TYPE_CONFEDERATION_PROPOSED to if (event.pubKey == roomId) {
                        "This group proposed a confederation, ${proposal.name}, of ${proposal.groups.size} groups"
                    } else {
                        "$who invited this group to a confederation, ${proposal.name}"
                    }
                ConfederationKinds.ACCEPTANCE ->
                    ChatMessage.TYPE_CONFEDERATION_ACCEPTED to "$who accepted the confederation ${proposal.name}"
                ConfederationKinds.REJECTION ->
                    ChatMessage.TYPE_CONFEDERATION_REJECTED to "$who declined the confederation ${proposal.name}"
                ConfederationKinds.WITHDRAWAL ->
                    ChatMessage.TYPE_CONFEDERATION_WITHDRAWN to "$who withdrew the proposed confederation ${proposal.name}"
                else -> return@forEach
            }
            database.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = event.pubKey,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = roomId,
                    content = content,
                    messageType = type,
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                )
            )
        }
    }

    /**
     * A line in each member group's room this device holds: the one way a group's members who are
     * not admins hear that their group is part of a confederation. A claim by the confederation's
     * key, which the line says.
     */
    private suspend fun announceCharter(database: GizaDatabase, event: Event) {
        val charter = ConfederationCharterEvent.parse(event) ?: return
        charter.groups.forEach { group ->
            if (database.chatRoomDao().findChatRoomById(group) == null) return@forEach
            database.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = event.pubKey,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = group,
                    content = "The confederation ${charter.name} signed its charter, naming this group among its ${charter.groups.size}",
                    messageType = ChatMessage.TYPE_CONFEDERATION_FORMED,
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                )
            )
        }
    }

    /** How a line names a group: "This group" in its own room, else its profile's name or its npub. */
    suspend fun nameOf(database: GizaDatabase, group: HexKey, inRoom: String? = null): String {
        if (group == inRoom) return "This group"
        val profile = database.profileDao().getProfileByPublicKey(group)?.takeIf { it.isResolved() }
        return profile?.displayName?.takeIf { it.isNotBlank() }
            ?: profile?.userName?.takeIf { it.isNotBlank() }
            ?: database.chatRoomDao().findChatRoomById(group)?.chatRoom?.subject?.takeIf { it.isNotBlank() }
            ?: (group.hexToByteArray().toNpub().take(14) + "…")
    }

    /**
     * The group signed [signedEvents] in [session]: file the confederation's among them, as every
     * device that completes the session does, and on the device that coordinated it, mark them
     * owed to relays (D9). A confederation event exists only to be read on relays, so the
     * quorum's approval of one is the decision to send it.
     */
    suspend fun onSigned(database: GizaDatabase, session: FrostSigningSession, signedEvents: List<Event>) {
        signedEvents.filter { ConfederationKinds.isConfederationKind(it.kind) }.forEach { signed ->
            if (!record(database, signed) && database.confederationDao().getEvent(signed.id) == null) return@forEach
            if (session.isCoordinator()) database.confederationDao().markOwn(signed.id, session.id)
        }
    }

    /** The proposal [proposalId], if this device holds it. */
    suspend fun proposal(database: GizaDatabase, proposalId: HexKey): ConfederationProposalEvent.Proposal? =
        database.confederationDao().getEvent(proposalId)
            ?.takeIf { it.kind == ConfederationKinds.PROPOSAL }
            ?.let { ConfederationProposalEvent.parse(it.toEvent()) }

    /** Where [proposalId] stands on this device, or null if this device does not hold it. */
    suspend fun status(
        database: GizaDatabase,
        proposalId: HexKey,
        now: Long = Clock.System.now().epochSeconds,
    ): ConfederationStatus? {
        val events = database.confederationDao().getEventsForProposal(proposalId)
        val proposal = events.firstOrNull { it.id == proposalId && it.kind == ConfederationKinds.PROPOSAL }
            ?.let { ConfederationProposalEvent.parse(it.toEvent()) } ?: return null
        return statusOf(proposal, events, now)
    }

    fun statusOf(
        proposal: ConfederationProposalEvent.Proposal,
        events: List<ConfederationEvent>,
        now: Long = Clock.System.now().epochSeconds,
    ): ConfederationStatus = ConfederationStatus.of(
        proposal,
        events.filter { it.kind in ConfederationKinds.ANSWERS }.map { it.toEvent() },
        now,
    )

    /**
     * What this group would disclose in an acceptance of [proposalId], read off this device's
     * own view of it: the room's live admins and the threshold its key signs with. Null when
     * this device cannot say -- no admin policy, no key -- or the group could not take part as
     * it stands (fewer admins than its threshold, a threshold of one).
     *
     * The same function on the proposer's device and every signer's, so the list each of them
     * seals comes out the same when they see the same group (docs/confederation.md, D5).
     */
    suspend fun adminListFor(database: GizaDatabase, chatRoomId: String, proposalId: HexKey): ConfederationAdminList? =
        disclosureFor(database, chatRoomId)?.listFor(proposalId)

    /** The admins and threshold [adminListFor] reads, before there is a proposal id to bind them to. */
    class Disclosure(val group: HexKey, val admins: Set<HexKey>, val threshold: Int) {
        fun listFor(proposalId: HexKey): ConfederationAdminList? = ConfederationAdminList.of(proposalId, group, threshold, admins)

        /** Whether upstream's roster would take this group as it stands: `2 <= t_g <= n_g`. */
        val canTakePart: Boolean
            get() = threshold >= ConfederationKinds.MIN_INNER_THRESHOLD && threshold <= admins.size &&
                admins.all(ConfederationKinds::isPublicKey)
    }

    suspend fun disclosureFor(database: GizaDatabase, chatRoomId: String): Disclosure? {
        val admins = RoomAdmins.of(database, chatRoomId)?.admins ?: return null
        val threshold = FrostSigningManager.completedKey(database, chatRoomId)?.threshold ?: return null
        return Disclosure(chatRoomId, admins, threshold)
    }

    /**
     * Proposes, in [localChatRoom], that its group sign a proposal for a confederation of
     * [invitees] together with its own acceptance of it, in one session (D3). [userPublicKey]
     * is the coordinator, and has to be one of the group's admins (D4).
     *
     * The group itself is put first on the invitation if [invitees] leave it out.
     */
    suspend fun proposeConfederation(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        invitees: List<ConfederationProposalEvent.Invitee>,
        threshold: Int,
        name: String,
        expiresAt: Long,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val admins = RoomAdmins.of(database, group)?.admins
            ?: throw IllegalStateException("This device cannot read the group's admins")
        check(userPublicKey in admins) { "Only one of the group's admins can coordinate a confederation" }

        val groups = (listOf(ConfederationProposalEvent.Invitee(group)) + invitees)
            .distinctBy { it.groupPublicKey }
        val tags = ConfederationProposalEvent.assembleTags(
            groups = groups,
            coordinator = userPublicKey,
            threshold = threshold,
            name = name,
            nonce = RandomInstance.bytes(32).toHex(),
            expiresAt = expiresAt,
        )
        val secret = RandomInstance.bytes(32)
        val carried = ConfederationRefusal.Carried(sealSecret = secret.toHex(), proposalJson = null)
        val disclosure = disclosureFor(database, group)
            ?: throw IllegalStateException("This device cannot read the group's admins and threshold")

        val session = FrostSigningManager.proposeSigningBatch(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            lead = EventTemplate<Event>(createdAt, ConfederationKinds.PROPOSAL, tags, ConfederationProposalEvent.content(name, groups.size)),
            dependents = { lead ->
                listOf(acceptanceTemplate(disclosure, lead.id, null, group, userPublicKey, secret, createdAt))
            },
            proposalTags = carried.toTags(),
        )
        ConfederationRefusal.remember(database, session.id, carried, null)
        return session
    }

    /** Proposes that this group accept [proposalId], disclosing its admins to the coordinator (D5). */
    suspend fun proposeAcceptance(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        proposalId: HexKey,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val (event, proposal) = heldProposal(database, proposalId)
        val secret = RandomInstance.bytes(32)
        val carried = ConfederationRefusal.Carried(sealSecret = secret.toHex(), proposalJson = event.toJson())
        val disclosure = disclosureFor(database, localChatRoom.chatRoom.id)
            ?: throw IllegalStateException("This device cannot read the group's admins and threshold")
        val template = acceptanceTemplate(
            disclosure, proposal.id, proposal.relayHintFor(proposal.proposingGroup),
            proposal.proposingGroup, proposal.coordinator, secret, createdAt,
        )
        return proposeAnswer(database, localChatRoom, userPublicKey, template, carried)
    }

    /** Proposes that this group reject [proposalId], saying [reason] if it gives one. */
    suspend fun proposeRejection(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        proposalId: HexKey,
        reason: String = "",
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val (event, proposal) = heldProposal(database, proposalId)
        val template = EventTemplate<Event>(
            createdAt, ConfederationKinds.REJECTION,
            ConfederationProposalRejectionEvent.assembleTags(proposal.id, proposal.relayHintFor(proposal.proposingGroup), proposal.proposingGroup),
            reason,
        )
        return proposeAnswer(database, localChatRoom, userPublicKey, template, ConfederationRefusal.Carried(null, event.toJson()))
    }

    /** Proposes that this group, which made [proposalId], take it back. */
    suspend fun proposeWithdrawal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        proposalId: HexKey,
        reason: String = "",
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val (event, proposal) = heldProposal(database, proposalId)
        val template = EventTemplate<Event>(
            createdAt, ConfederationKinds.WITHDRAWAL,
            ConfederationProposalWithdrawalEvent.assembleTags(proposal.id, proposal.relayHintFor(proposal.proposingGroup), proposal.groupPublicKeys),
            reason,
        )
        return proposeAnswer(database, localChatRoom, userPublicKey, template, ConfederationRefusal.Carried(null, event.toJson()))
    }

    private suspend fun proposeAnswer(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        template: EventTemplate<Event>,
        carried: ConfederationRefusal.Carried,
    ): FrostSigningSession {
        val session = FrostSigningManager.proposeSigningBatch(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            events = listOf(template),
            proposalTags = carried.toTags(),
        )
        ConfederationRefusal.remember(database, session.id, carried, null)
        return session
    }

    private suspend fun heldProposal(database: GizaDatabase, proposalId: HexKey): Pair<Event, ConfederationProposalEvent.Proposal> {
        val event = database.confederationDao().getEvent(proposalId)
            ?.takeIf { it.kind == ConfederationKinds.PROPOSAL }?.toEvent()
            ?: throw IllegalStateException("This device does not hold that proposal")
        val proposal = ConfederationProposalEvent.parse(event)
            ?: throw IllegalStateException("That proposal is not well formed")
        return event to proposal
    }

    private fun acceptanceTemplate(
        disclosure: Disclosure,
        proposalId: HexKey,
        relayHint: String?,
        proposingGroup: HexKey,
        coordinator: HexKey,
        secret: ByteArray,
        createdAt: Long,
    ): EventTemplate<Event> {
        val adminList = disclosure.listFor(proposalId)
            ?: throw IllegalStateException("This group cannot take part as it stands: it needs at least as many admins as its threshold, and a threshold of two or more")
        val sealed = ConfederationSeal.seal(secret, coordinator, adminList)
        return EventTemplate(
            createdAt, ConfederationKinds.ACCEPTANCE,
            ConfederationProposalAcceptanceEvent.assembleTags(proposalId, relayHint, proposingGroup, coordinator, sealed.ephemeralPublicKey),
            sealed.content,
        )
    }

    /**
     * What the coordinator's device can say once every group has accepted (docs/confederation.md,
     * Phase 8): each group's admins and threshold, opened from its acceptance with the
     * coordinator's own key, and what stands between them and a key ceremony.
     *
     * Stores nothing: every input is already on file, so it is read again each time.
     */
    data class Outcome(
        val status: ConfederationStatus,
        /** Each group's opened admin list, or null where its acceptance does not open to a list for it. */
        val adminLists: Map<HexKey, ConfederationAdminList?>,
        /** Every admin across every group, counted once per group they sit in: upstream's roles. */
        val roleCount: Int,
        /** Admins who sit in more than one of the groups, with those groups. Allowed; each needs a host key per group. */
        val overlaps: Map<HexKey, List<HexKey>>,
        /** What has to be put right before a ceremony could start. */
        val problems: List<String>,
        /** What the coordinator should know but that stops nothing. */
        val notes: List<String>,
    ) {
        val ready: Boolean get() = status.state == ConfederationProposalState.ACCEPTED && problems.isEmpty()
    }

    suspend fun outcome(database: GizaDatabase, proposalId: HexKey, coordinatorSecret: PrivateKey): Outcome? {
        val status = status(database, proposalId) ?: return null
        val proposal = status.proposal
        if (coordinatorSecret.publicKey().xOnly().value.toHex() != proposal.coordinator) return null

        val secret = coordinatorSecret.value.toByteArray()
        val adminLists = proposal.groupPublicKeys.associateWith { group ->
            status.acceptances[group]?.let { acceptance ->
                ConfederationSeal.open(ConfederationSeal.conversationKey(secret, acceptance.ephemeralPublicKey), acceptance.content)
                    ?.takeIf { it.proposalId == proposal.id && it.group == group }
            }
        }

        val problems = mutableListOf<String>()
        val notes = mutableListOf<String>()
        if (status.state != ConfederationProposalState.ACCEPTED) problems += "Not every group has accepted"
        adminLists.filter { (group, list) -> status.acceptances[group] != null && list == null }.keys.forEach { group ->
            problems += "${nameOf(database, group)}'s acceptance does not open to its admins"
        }
        val roleCount = adminLists.values.filterNotNull().sumOf { it.admins.size }
        if (roleCount > ConfederationKinds.MAX_ROLES) {
            problems += "$roleCount admins in all, more than the ${ConfederationKinds.MAX_ROLES} one confederation can hold"
        }
        if (roleCount > ConfederationKinds.MAX_ANALYSED_ROLES) {
            notes += "With more than ${ConfederationKinds.MAX_ANALYSED_ROLES} admins, which coalitions could sign or block cannot be worked out in advance"
        }
        proposal.groupPublicKeys.forEach { group ->
            if (database.profileDao().getProfileByPublicKey(group)?.isResolved() != true) {
                problems += "No public profile found for ${nameOf(database, group)} on this device"
            }
        }
        val overlaps = adminLists.entries
            .flatMap { (group, list) -> list?.admins.orEmpty().map { it to group } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }
        overlaps.forEach { (admin, groups) ->
            notes += "${nameOf(database, admin)} is an admin of ${groups.size} of these groups, and would hold a key for each"
        }

        return Outcome(status, adminLists, roleCount, overlaps, problems, notes)
    }
}
