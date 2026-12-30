package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.InboxKeyState
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.confederation.ConfederationAdminList
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.nostr.DirectMessagePeerSync
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxReplyManifest
import mobi.giza.compose.nostr.inbox.InboxSeal

/**
 * The confederation's statements on this device: proposing them, filing them, and reading a
 * proposal's state back (docs/confederation.md, Part A, as
 * docs/confederation-without-coordinator.md moved it into the groups' inboxes).
 *
 * A statement is a rumor a group seals once to every group its proposal names, its own included,
 * from its inbox key, and signs through its quorum (D1, D6). Every admin of every group named
 * therefore holds every statement, and every one of their devices computes the same state, with
 * nobody coordinating.
 */
object ConfederationManager {
    private val logger = Logger.withTag("ConfederationManager")

    /**
     * Files [event] if it is a confederation's charter (9434) that its author's key signed: the one
     * confederation event still heard on relays. Returns whether it was new. A statement is never
     * filed this way: it arrives through an inbox, as [recordStatement].
     */
    suspend fun record(database: GizaDatabase, event: Event): Boolean {
        // A formed confederation's profile, heard on a relay (docs/confederation-profile.md, D7).
        if (event.kind == com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent.KIND) return ConfederationProfileManager.hearProfile(database, event)
        if (event.kind != ConfederationKinds.CHARTER) return false
        if (!GroupKeyStateEvent.isSignedByRoom(event, event.pubKey)) {
            logger.w("Charter ${event.id.take(8)} does not verify as its author's; dropping")
            return false
        }
        val charter = ConfederationCharterEvent.parse(event) ?: run {
            logger.w("Charter ${event.id.take(8)} is not well formed; dropping")
            return false
        }
        val filed = database.confederationDao().record(
            ConfederationEvent(
                id = event.id,
                kind = event.kind,
                pubKey = event.pubKey,
                proposalId = charter.id,
                eventCreatedAt = event.createdAt,
                eventJson = event.toJson(),
            ),
            invitees = charter.groups,
        )
        if (filed) runCatching { announceCharter(database, event) }
            .onFailure { logger.w(throwable = it) { "Filed ${event.id.take(8)} but could not write its line" } }
        return filed
    }

    /**
     * Files [rumor], a statement one of this device's groups' inboxes ([inboxRoomId]) opened from
     * [seal], or its own group signed (no seal). Returns whether it was new.
     *
     * A seal, when there is one, must verify and be its rumor's author's: that is what makes an
     * unsigned rumor the group's word (D3). Callers have opened it already; this checks again,
     * since nothing else stands between a forged statement and the table.
     */
    suspend fun recordStatement(database: GizaDatabase, rumor: Event, seal: Event?, inboxRoomId: String?): Boolean {
        if (!ConfederationStatements.isStatementKind(rumor.kind)) return false
        if (seal != null && (!seal.verify() || !seal.pubKey.equals(rumor.pubKey, ignoreCase = true))) {
            logger.w("Statement ${rumor.id.take(8)} came in a seal that is not its author's; dropping")
            return false
        }
        val (proposalId, invitees) = when (rumor.kind) {
            ConfederationKinds.PROPOSAL -> ConfederationStatements.parseProposal(rumor)?.let { it.id to it.groupPublicKeys }
            else -> ConfederationStatements.parseAnswer(rumor)?.let { it.proposalId to emptyList() }
        } ?: run {
            logger.w("Statement ${rumor.id.take(8)} of kind ${rumor.kind} is not well formed; dropping")
            return false
        }
        if (rumor.kind != ConfederationKinds.PROPOSAL) {
            val answer = ConfederationStatements.parseAnswer(rumor) ?: return false
            proposal(database, proposalId)?.let { proposal ->
                if (!answer.answers(proposal)) {
                    logger.w("Statement ${rumor.id.take(8)} does not answer its proposal as a listed group; dropping")
                    return false
                }
            }
        }

        val filed = database.confederationDao().record(
            ConfederationEvent(
                id = rumor.id,
                kind = rumor.kind,
                pubKey = rumor.pubKey,
                proposalId = proposalId,
                eventCreatedAt = rumor.createdAt,
                eventJson = InboxSeal.rumorJson(rumor),
                sealJson = seal?.toJson(),
                inboxRoomId = inboxRoomId,
            ),
            invitees = invitees,
        )
        // Once per statement, by construction: the row above is written once. An answer filed
        // before its proposal had nothing to name, so the proposal writes its lines now: wraps
        // arrive in any order.
        if (filed) runCatching {
            announce(database, rumor, proposalId)
            if (rumor.kind == ConfederationKinds.PROPOSAL) {
                database.confederationDao().getEventsForProposal(proposalId)
                    .filter { it.kind in ConfederationKinds.ANSWERS }
                    .forEach { announce(database, it.toEvent(), proposalId) }
            }
        }.onFailure { logger.w(throwable = it) { "Filed ${rumor.id.take(8)} but could not write its line" } }
        return filed
    }

    /**
     * A system line in every room on this device that [statement] concerns: each group its
     * proposal names. An answer whose proposal this device does not hold yet gets its line when
     * the proposal is filed. Written by each device for itself, sending nothing.
     */
    private suspend fun announce(database: GizaDatabase, statement: Event, proposalId: HexKey) {
        val proposal = proposal(database, proposalId) ?: return
        if (statement.kind != ConfederationKinds.PROPOSAL) {
            val answer = ConfederationStatements.parseAnswer(statement) ?: return
            if (!answer.answers(proposal)) return
        }
        val rooms = proposal.groupPublicKeys.mapNotNull { database.chatRoomDao().findChatRoomById(it) }
        if (rooms.isEmpty()) return

        rooms.forEach { room ->
            val roomId = room.chatRoom.id
            val who = nameOf(database, statement.pubKey, roomId)
            // Drawn into the sentence as it is written: the one place the braces reach
            // the disk (docs/group-name-braces.md, D6). `proposal.name` itself is signed and
            // stays exactly as it is.
            val confederation = ConfederationName.display(proposal.name)
            val (type, content) = when (statement.kind) {
                ConfederationKinds.PROPOSAL ->
                    ChatMessage.TYPE_CONFEDERATION_PROPOSED to if (statement.pubKey == roomId) {
                        "This group proposed a confederation, $confederation, of ${proposal.groups.size} groups"
                    } else {
                        "$who invited this group to a confederation, $confederation"
                    }
                ConfederationKinds.ACCEPTANCE ->
                    ChatMessage.TYPE_CONFEDERATION_ACCEPTED to "$who accepted the confederation $confederation"
                ConfederationKinds.REJECTION ->
                    ChatMessage.TYPE_CONFEDERATION_REJECTED to "$who declined the confederation $confederation"
                ConfederationKinds.WITHDRAWAL ->
                    ChatMessage.TYPE_CONFEDERATION_WITHDRAWN to "$who withdrew the proposed confederation $confederation"
                else -> return@forEach
            }
            database.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = statement.pubKey,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = roomId,
                    content = content,
                    messageType = type,
                    createdAt = Instant.fromEpochSeconds(statement.createdAt),
                )
            )
        }
    }

    /**
     * A line in each member group's room this device holds: how a group's members who are not
     * admins hear that their group is part of a confederation. A claim by the confederation's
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
                    content = "The confederation ${ConfederationName.display(charter.name)} signed its charter, naming this group among its ${charter.groups.size}",
                    messageType = ChatMessage.TYPE_CONFEDERATION_FORMED,
                    createdAt = Instant.fromEpochSeconds(event.createdAt),
                )
            )
        }
    }

    /**
     * How a line names a group: "This group" in its own room, else its profile's name, else its
     * room's name drawn in braces, else its npub. Only the room's name is a group's name in the
     * sense of docs/group-name-braces.md; a profile's name is one the group chose for itself.
     */
    suspend fun nameOf(database: GizaDatabase, group: HexKey, inRoom: String? = null): String {
        if (group == inRoom) return "This group"
        val profile = database.profileDao().getProfileByPublicKey(group)?.takeIf { it.isResolved() }
        return profile?.displayName?.takeIf { it.isNotBlank() }
            ?: profile?.userName?.takeIf { it.isNotBlank() }
            ?: database.chatRoomDao().findChatRoomById(group)?.chatRoom?.subject?.takeIf { it.isNotBlank() }?.let(MarmotGroupName::display)
            ?: (group.hexToByteArray().toNpub().take(14) + "…")
    }

    /**
     * The group signed [signedEvents] in [session]: if they were the seals of a statement, file
     * the statement, as every device that completes the session does. The device that proposed it
     * wraps and sends the seals, as the inbox does a reply's (`InboxReplies.onSigned`).
     */
    suspend fun onSigned(database: GizaDatabase, session: FrostSigningSession, signedEvents: List<Event>) {
        val rumor = ConfederationRefusal.Carried.from(database.confederationDao().getSigning(session.id, session.userPublicKey)).rumor ?: return
        if (signedEvents.none { it.kind == InboxSeal.KIND && it.pubKey.equals(session.chatRoomId, ignoreCase = true) }) return
        if (rumor.kind in ConfederationKinds.CHANGE_KINDS) {
            ConfederationProfileManager.onSigned(database, session, rumor, signedEvents)
            return
        }
        recordStatement(database, rumor, seal = null, inboxRoomId = session.chatRoomId)
    }

    /** The proposal [proposalId], if this device holds it. */
    suspend fun proposal(database: GizaDatabase, proposalId: HexKey): ConfederationStatements.Proposal? =
        database.confederationDao().getEvent(proposalId)
            ?.takeIf { it.kind == ConfederationKinds.PROPOSAL }
            ?.let { ConfederationStatements.parseProposal(it.toEvent()) }

    /** Where [proposalId] stands on this device, or null if this device does not hold it. */
    suspend fun status(
        database: GizaDatabase,
        proposalId: HexKey,
        now: Long = Clock.System.now().epochSeconds,
    ): ConfederationStatus? {
        val events = database.confederationDao().getEventsForProposal(proposalId)
        val proposal = events.firstOrNull { it.id == proposalId && it.kind == ConfederationKinds.PROPOSAL }
            ?.let { ConfederationStatements.parseProposal(it.toEvent()) } ?: return null
        return statusOf(proposal, events, now)
    }

    fun statusOf(
        proposal: ConfederationStatements.Proposal,
        events: List<ConfederationEvent>,
        now: Long = Clock.System.now().epochSeconds,
    ): ConfederationStatus = ConfederationStatus.of(
        proposal,
        events.filter { it.kind in ConfederationKinds.ANSWERS }.map { it.toEvent() },
        now,
    )

    /**
     * The admin list this group would carry in a statement about [proposalId] (null: its own
     * proposal), read off this device's own view of it: the room's live admins and the threshold
     * its key signs with. Null when this device cannot say -- no admin policy, no key -- or the
     * group could not take part as it stands.
     *
     * The same function on the proposer's device and every signer's, so the list each of them
     * builds comes out the same when they see the same group.
     */
    suspend fun adminListFor(database: GizaDatabase, chatRoomId: String, proposalId: HexKey?): ConfederationAdminList? =
        disclosureFor(database, chatRoomId)?.listFor(proposalId)

    /** The admins and threshold [adminListFor] reads, before there is a proposal id to bind them to. */
    class Disclosure(val group: HexKey, val admins: Set<HexKey>, val threshold: Int) {
        fun listFor(proposalId: HexKey?): ConfederationAdminList? = ConfederationAdminList.ofV2(proposalId, group, threshold, admins)

        /** Whether upstream's roster would take this group as it stands: `2 <= t_g <= n_g`. */
        val canTakePart: Boolean
            get() = threshold >= ConfederationKinds.MIN_INNER_THRESHOLD && threshold <= admins.size &&
                admins.all(ConfederationKinds::isPublicKey)
    }

    suspend fun disclosureFor(database: GizaDatabase, chatRoomId: String): Disclosure? {
        val admins = RoomAdmins.of(database, chatRoomId)?.admins ?: return null
        // The room's holder's key: until rooms are memberships (docs/two-profiles-in-one-group.md,
        // slices 2-3) one profile holds a room, and the threshold is the same on every row.
        val owner = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom?.userPublicKey ?: return null
        val threshold = FrostSigningManager.completedKey(database, chatRoomId, owner)?.threshold ?: return null
        return Disclosure(chatRoomId, admins, threshold)
    }

    /** The inbox key [roomId] has announced and this device holds: what its statements are sealed from (D5). */
    suspend fun announcedInboxKey(database: GizaDatabase, roomId: HexKey, userPublicKey: HexKey) =
        database.inboxKeyDao().getKeys(roomId, userPublicKey).firstOrNull { it.state == InboxKeyState.ANNOUNCED && it.secretKey != null }

    /**
     * Asks the relays, for [ownerPublicKey], about every group [proposalId] names: its profile,
     * its 10044 and its 10050 (D5). Refreshes even groups seen previously so a group that rotated
     * its inbox key (e.g. after an admin change) is answered at its newest announced key rather
     * than a retired generation.
     */
    suspend fun askAboutGroups(database: GizaDatabase, proposalId: HexKey, ownerPublicKey: HexKey?) {
        val proposal = proposal(database, proposalId) ?: return
        val groups = proposal.groupPublicKeys.distinct()
        if (groups.isEmpty()) return
        database.synchronizeNostrEventRequestDao().insert(
            groups.flatMap { DirectMessagePeerSync.profileRequests(it, DirectMessagePeerSync.GROUP_KINDS) }
                .map { it.copy(ownerPublicKey = it.ownerPublicKey ?: ownerPublicKey) }
        )
    }

    /** Why [group] cannot be sent a statement from this device, or null when it can: it has to have announced an inbox (D5). */
    suspend fun inboxProblem(database: GizaDatabase, group: HexKey): String? =
        if (InboxReplies.hasAnnouncedKey(database, group)) null else "${nameOf(database, group)} has announced no inbox"

    /**
     * Proposes, in [localChatRoom], that its group propose a confederation of itself and [invitees]
     * (D2, D4). The proposal carries this group's own admins, so it is also its acceptance.
     * [userPublicKey] only proposes the signing session, and has to be one of the group's admins.
     */
    suspend fun proposeConfederation(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        invitees: List<HexKey>,
        threshold: Int,
        name: String,
        expiresAt: Long,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val admins = RoomAdmins.of(database, group)?.admins
            ?: throw IllegalStateException("This device cannot read the group's admins")
        check(userPublicKey in admins) { "Only one of the group's admins can propose a confederation" }
        val disclosure = disclosureFor(database, group)
            ?: throw IllegalStateException("This device cannot read the group's admins and threshold")
        val own = disclosure.listFor(null)
            ?: throw IllegalStateException(CANNOT_TAKE_PART)
        val others = invitees.filter { it != group }.distinct()
        check(others.size + 1 <= ConfederationKinds.MAX_SUPERGROUP_GROUPS) {
            "A confederation proposed between inboxes can name at most ${ConfederationKinds.MAX_SUPERGROUP_GROUPS} groups"
        }
        val rumor = ConfederationStatements.proposal(
            group = group,
            others = others,
            threshold = threshold,
            name = name,
            nonce = RandomInstance.bytes(32).toHex(),
            expiresAt = expiresAt,
            admins = own,
            createdAt = createdAt,
        )
        return proposeStatement(database, localChatRoom, userPublicKey, rumor, others, invitation = null)
    }

    /** Proposes that this group accept [proposalId], showing its admins to every group it names (D4). */
    suspend fun proposeAcceptance(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        proposalId: HexKey,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val (proposal, invitation) = heldProposal(database, proposalId, group)
        val list = adminListFor(database, group, proposal.id) ?: throw IllegalStateException(CANNOT_TAKE_PART)
        val rumor = ConfederationStatements.acceptance(group, proposal, list, createdAt)
        return proposeStatement(database, localChatRoom, userPublicKey, rumor, proposal.othersThan(group), invitation)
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
        val group = localChatRoom.chatRoom.id
        val (proposal, invitation) = heldProposal(database, proposalId, group)
        val rumor = ConfederationStatements.rejection(group, proposal, reason, createdAt)
        return proposeStatement(database, localChatRoom, userPublicKey, rumor, proposal.othersThan(group), invitation)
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
        val group = localChatRoom.chatRoom.id
        val (proposal, invitation) = heldProposal(database, proposalId, group)
        val rumor = ConfederationStatements.withdrawal(group, proposal, reason, createdAt)
        return proposeStatement(database, localChatRoom, userPublicKey, rumor, proposal.othersThan(group), invitation)
    }

    private const val CANNOT_TAKE_PART =
        "This group cannot take part as it stands: it needs at least as many admins as its threshold, and a threshold of two or more"

    /**
     * Proposes that the group of [localChatRoom] sign [rumor], sealed once to each of [recipients]
     * and once to itself (D1, D6). Throws, with a reason a person can read, when the group has no
     * announced inbox here, a recipient has announced none, or the statement would not fit.
     */
    internal suspend fun proposeStatement(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        rumor: Event,
        recipients: List<HexKey>,
        invitation: String?,
        /**
         * What the group signs beside the seals in the same session: a profile change's voucher
         * (docs/confederation-profile.md, D5). Last in the batch, after every seal.
         */
        extra: List<EventTemplate<Event>> = emptyList(),
        /** What to say instead when the statement would not fit, in the caller's terms. */
        tooLarge: ((bytes: Int) -> String)? = null,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val key = announcedInboxKey(database, group, userPublicKey)
            ?: throw IllegalStateException("Set up the group's inbox first: its statements are sent from it")
        val resolved = recipients.sorted().map { recipient ->
            InboxReplies.recipientOf(database, recipient).takeIf { it.announcement != null }
                ?: throw IllegalStateException(inboxProblem(database, recipient) ?: "A group has announced no inbox")
        }
        val secret = key.secretKey!!.hexToByteArray()
        val built = InboxReplies.sealRumor(group, rumor, resolved, secret, key.generation)
        return proposeSealed(database, localChatRoom, userPublicKey, rumor, built, secret, invitation, extra, tooLarge)
    }

    /**
     * Proposes [built], the seals of [rumor], for the group's quorum to sign, with the manifest
     * sealed from [inboxSecret] and the statement and [invitation] beside them. Separate from
     * [proposeStatement] so a test can hand in seals with one thing wrong with them.
     */
    internal suspend fun proposeSealed(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        rumor: Event,
        built: InboxReplies.Built,
        inboxSecret: ByteArray,
        invitation: String?,
        extra: List<EventTemplate<Event>> = emptyList(),
        tooLarge: ((bytes: Int) -> String)? = null,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val sealed = built.manifest.seal(inboxSecret)
        val carried = ConfederationRefusal.Carried(rumorJson = InboxSeal.rumorJson(rumor), invitationJson = invitation)

        val batch: List<EventTemplate<*>> = built.seals + extra
        val bytes = FrostSigningEvents.encodeProposal(batch.map { Event(it.createdAt.toString(), group, it.createdAt, it.kind, it.tags, it.content, "") }).length +
            sealed.length + carried.toTags().sumOf { it.sumOf { value -> value.length } }
        check(bytes <= ConfederationKinds.MAX_STATEMENT_BYTES) {
            tooLarge?.invoke(bytes) ?: "This statement would be ${bytes / 1000} KB, more than one message can carry: name fewer groups"
        }

        val session = FrostSigningManager.proposeSigningBatch(
            database = database,
            localChatRoom = localChatRoom,
            userPublicKey = userPublicKey,
            events = batch,
            proposalTags = arrayOf(InboxReplyManifest.tag(sealed)) + carried.toTags(),
        )
        ConfederationRefusal.remember(database, session.id, session.userPublicKey, carried, null)
        InboxRefusal.remember(database, session.id, group, refusal = null, manifest = sealed)
        logger.i("Proposed a confederation statement of kind ${rumor.kind} to ${built.seals.size - 1} group(s) as session ${session.id.take(8)}")
        return session
    }

    /**
     * The proposal [proposalId] and the seal that carried it to [group], from this device's store.
     * The seal is null for a proposal this group made: its own signing session vouches for it.
     */
    private suspend fun heldProposal(database: GizaDatabase, proposalId: HexKey, group: HexKey): Pair<ConfederationStatements.Proposal, String?> {
        val row = database.confederationDao().getEvent(proposalId)?.takeIf { it.kind == ConfederationKinds.PROPOSAL }
            ?: throw IllegalStateException("This device does not hold that proposal")
        val proposal = ConfederationStatements.parseProposal(row.toEvent())
            ?: throw IllegalStateException("That proposal is not well formed")
        check(proposal.lists(group)) { "That proposal does not name this group" }
        return proposal to row.sealJson
    }

    /**
     * What every admin's device can say once every group has accepted
     * (docs/confederation-without-coordinator.md, D7): each group's admins and threshold, read from
     * its statement, and what stands between them and a key ceremony.
     *
     * Stores nothing: every input is already on file, so it is read again each time.
     */
    data class Outcome(
        val status: ConfederationStatus,
        val adminLists: Map<HexKey, ConfederationAdminList>,
        /** Every admin across every group, counted once per group they sit in: upstream's roles. */
        val roleCount: Int,
        /** Admins who sit in more than one of the groups, with those groups. Allowed; each needs a host key per group. */
        val overlaps: Map<HexKey, List<HexKey>>,
        /** What has to be put right before a ceremony could start. */
        val problems: List<String>,
        /** What a member should know but that stops nothing. */
        val notes: List<String>,
    ) {
        val ready: Boolean get() = status.state == ConfederationProposalState.ACCEPTED && problems.isEmpty()
    }

    suspend fun outcome(database: GizaDatabase, proposalId: HexKey): Outcome? {
        val status = status(database, proposalId) ?: return null
        val proposal = status.proposal
        val adminLists = status.adminLists

        val problems = mutableListOf<String>()
        val notes = mutableListOf<String>()
        if (status.state != ConfederationProposalState.ACCEPTED) problems += "Not every group has accepted"
        val roleCount = adminLists.values.sumOf { it.admins.size }
        if (roleCount > ConfederationKinds.MAX_ROLES) {
            problems += "$roleCount admins in all, more than the ${ConfederationKinds.MAX_ROLES} one confederation can hold"
        }
        if (roleCount > ConfederationKinds.MAX_ANALYSED_ROLES) {
            notes += "With more than ${ConfederationKinds.MAX_ANALYSED_ROLES} admins, which coalitions could sign or block cannot be worked out in advance"
        }
        proposal.groupPublicKeys.forEach { group ->
            if (database.profileDao().getProfileByPublicKey(group)?.isResolved() != true) {
                notes += "No public profile found for ${nameOf(database, group)} on this device"
            }
        }
        val overlaps = adminLists.entries
            .flatMap { (group, list) -> list.admins.map { it to group } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }
        overlaps.forEach { (admin, groups) ->
            notes += "${nameOf(database, admin)} is an admin of ${groups.size} of these groups, and would hold a key for each"
        }

        return Outcome(status, adminLists, roleCount, overlaps, problems, notes)
    }
}
