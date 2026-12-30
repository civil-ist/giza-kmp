package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatus
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.inbox.InboxSeal
import mobi.giza.compose.repository.ChangeProblem

/**
 * What a formed confederation signs, decided by its groups (docs/confederation-profile.md,
 * docs/confederation-proposals.md): filing what the groups say about a proposal -- a new profile, a
 * post, its charter -- and reading back where each stands; and the confederation's profile itself.
 *
 * A proposal (a "change", as the code has called it since it carried only profiles), an endorsement
 * and an objection are rumors one group seals to every other through their inboxes, as the
 * formation's statements are; a voucher is the one thing a group signs that can be shown to anyone,
 * and it is what the confederation's role holders act on (D5). All of them are filed in
 * `ConfederationEvent` under the confederation they are about, the proposal's id standing as their
 * `proposalId`.
 */
object ConfederationProfileManager {
    private val logger = Logger.withTag("ConfederationProfileManager")

    // ---- filing ----------------------------------------------------------------------------------

    /**
     * Files [rumor], a change or an answer one of this device's groups' inboxes ([inboxRoomId])
     * opened from [seal], or its own group signed (no seal). Returns whether it was new.
     *
     * A seal, when there is one, must verify and be its rumor's author's: that is what makes a rumor
     * the group's word. Callers have opened it already; this checks again.
     */
    suspend fun recordStatement(database: GizaDatabase, rumor: Event, seal: Event?, inboxRoomId: String?): Boolean {
        if (rumor.kind !in ConfederationKinds.CHANGE_KINDS) return false
        if (seal != null && (!seal.verify() || !seal.pubKey.equals(rumor.pubKey, ignoreCase = true))) {
            logger.w("Profile statement ${rumor.id.take(8)} came in a seal that is not its author's; dropping")
            return false
        }
        val (changeId, confederation) = when (rumor.kind) {
            ConfederationKinds.CHANGE -> ConfederationChangeStatements.parseChange(rumor)?.let { it.id to it.confederation }
            else -> ConfederationChangeStatements.parseAnswer(rumor)?.let { it.changeId to it.confederation }
        } ?: run {
            logger.w("Profile statement ${rumor.id.take(8)} of kind ${rumor.kind} is not well formed; dropping")
            return false
        }
        val membership = membership(database, confederation)
        if (rumor.kind == ConfederationKinds.CHANGE) {
            val change = ConfederationChangeStatements.parseChange(rumor) ?: return false
            if (membership != null &&
                (change.groups.toSet() != membership.groups.toSet() || (membership.fromRecord && change.threshold != membership.threshold))
            ) {
                logger.w("Change ${rumor.id.take(8)} does not name exactly the confederation's groups; dropping")
                return false
            }
        } else {
            val answer = ConfederationChangeStatements.parseAnswer(rumor) ?: return false
            if (membership?.includes(answer.group) == false) {
                logger.w("Answer ${rumor.id.take(8)} is from a group outside the confederation; dropping")
                return false
            }
            change(database, changeId)?.let { change ->
                if (!answer.answers(change)) {
                    logger.w("Answer ${rumor.id.take(8)} does not answer its change as a listed group; dropping")
                    return false
                }
            }
        }
        val filed = database.confederationDao().record(
            ConfederationEvent(
                id = rumor.id,
                kind = rumor.kind,
                pubKey = rumor.pubKey,
                proposalId = changeId,
                eventCreatedAt = rumor.createdAt,
                eventJson = InboxSeal.rumorJson(rumor),
                sealJson = seal?.toJson(),
                inboxRoomId = inboxRoomId,
                confederationId = confederation,
            )
        )
        // Once per statement, by construction: the row above is written once. An answer filed before
        // its change had nothing to name, so the change writes their lines now: wraps arrive in any order.
        if (filed) runCatching {
            announce(database, rumor, changeId)
            if (rumor.kind == ConfederationKinds.CHANGE) {
                database.confederationDao().getEventsForProposal(changeId)
                    .filter { it.kind == ConfederationKinds.ENDORSEMENT || it.kind == ConfederationKinds.OBJECTION }
                    .forEach { announce(database, it.toEvent(), changeId) }
            }
        }.onFailure { logger.w(throwable = it) { "Filed ${rumor.id.take(8)} but could not write its line" } }
        return filed
    }

    /**
     * A system line in each member group's room this device holds, for [statement] about [changeId]
     * (D8). Written by each device for itself, sending nothing; the line carries the change's id so
     * it opens the change.
     */
    private suspend fun announce(database: GizaDatabase, statement: Event, changeId: HexKey) {
        val change = change(database, changeId) ?: return
        if (statement.kind != ConfederationKinds.CHANGE) {
            val answer = ConfederationChangeStatements.parseAnswer(statement) ?: return
            if (!answer.answers(change)) return
        }
        val name = membership(database, change.confederation)?.name?.let(ConfederationName::display) ?: "the confederation"
        change.groups.mapNotNull { database.chatRoomDao().findChatRoomById(it) }.forEach { room ->
            val roomId = room.chatRoom.id
            val who = ConfederationManager.nameOf(database, statement.pubKey, roomId)
            val proposer = ConfederationManager.nameOf(database, change.proposingGroup, roomId).let { if (it == "This group") "this group" else it }
            val what = whatIsProposed(change.event, name)
            val proposal = when (change.kind) {
                MetadataEvent.KIND -> "change to $name's profile"
                ConfederationKinds.CHARTER -> "proposal of $name's charter"
                else -> "post for $name"
            }
            val (type, content) = when (statement.kind) {
                ConfederationKinds.CHANGE -> ChatMessage.TYPE_CONFEDERATION_PROFILE_PROPOSED to
                    if (statement.pubKey == roomId) "This group proposed $what" else "$who proposes $what"
                ConfederationKinds.ENDORSEMENT -> ChatMessage.TYPE_CONFEDERATION_PROFILE_ENDORSED to
                    "$who endorsed $proposer's $proposal"
                ConfederationKinds.OBJECTION -> {
                    val reason = ConfederationChangeStatements.parseAnswer(statement)?.reason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
                    ChatMessage.TYPE_CONFEDERATION_PROFILE_OBJECTED to if (statement.pubKey == change.proposingGroup) {
                        "$who withdrew its $proposal$reason"
                    } else {
                        "$who objected to $proposer's $proposal$reason"
                    }
                }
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
                    frostSigningSessionId = changeId,
                )
            )
        }
    }

    /** What a line calls [event], proposed for [name] to sign: "a new profile for Atlas", "a post for Atlas", "Atlas's charter". */
    fun whatIsProposed(event: Event, name: String): String = when (event.kind) {
        MetadataEvent.KIND -> "a new profile for $name"
        ConfederationKinds.CHARTER -> "$name's charter"
        else -> "a post for $name"
    }

    /**
     * Files [voucher] if it is well formed and its group's key signed it. Returns whether it was new.
     * Anyone can check one: it needs nothing but the group's npub (Phase 0, check 5).
     */
    suspend fun recordVoucher(database: GizaDatabase, voucher: Event): Boolean {
        val parsed = ConfederationChangeStatements.parseVoucher(voucher) ?: run {
            logger.w("Voucher ${voucher.id.take(8)} is not well formed; dropping")
            return false
        }
        if (!GroupKeyStateEvent.isSignedByRoom(voucher, voucher.pubKey)) {
            logger.w("Voucher ${voucher.id.take(8)} does not verify as ${voucher.pubKey.take(8)}'s; dropping")
            return false
        }
        return database.confederationDao().record(
            ConfederationEvent(
                id = voucher.id,
                kind = voucher.kind,
                pubKey = voucher.pubKey,
                proposalId = parsed.changeId,
                eventCreatedAt = voucher.createdAt,
                eventJson = voucher.toJson(),
                confederationId = parsed.confederation,
            )
        )
    }

    /**
     * Files [signed], a kind:0 its confederation's key signed, under that confederation: from its own
     * signing, or off a relay. [changeId] is the change it came from, where this device knows it.
     * Returns whether it was new.
     *
     * Not a `GroupSignedEvent`: that table hangs off a room, and a member of a member group who is
     * no admin holds no room for the confederation, only its charter and this.
     */
    suspend fun recordProfile(database: GizaDatabase, signed: Event, changeId: HexKey? = null): Boolean {
        if (signed.kind != MetadataEvent.KIND || !GroupKeyStateEvent.isSignedByRoom(signed, signed.pubKey)) {
            logger.w("Profile ${signed.id.take(8)} is not a kind:0 its author signed; dropping")
            return false
        }
        val change = changeId ?: database.confederationDao().getEventsForConfederation(signed.pubKey)
            .firstOrNull { it.kind == ConfederationKinds.CHANGE && ConfederationChangeStatements.parseChange(it.toEvent())?.eventId == signed.id }?.id
        val filed = database.confederationDao().record(
            ConfederationEvent(
                id = signed.id,
                kind = signed.kind,
                pubKey = signed.pubKey,
                proposalId = change ?: signed.id,
                eventCreatedAt = signed.createdAt,
                eventJson = signed.toJson(),
                confederationId = signed.pubKey,
            )
        )
        if (filed) runCatching { announcePublished(database, signed) }
            .onFailure { logger.w(throwable = it) { "Filed profile ${signed.id.take(8)} but could not write its line" } }
        return filed
    }

    /**
     * A kind:0 heard on a relay: filed if its author is a confederation this device knows, by record
     * or charter, and its key signed it (D7). How a member who is not an admin learns of a new profile.
     */
    suspend fun hearProfile(database: GizaDatabase, event: Event): Boolean {
        if (event.kind != MetadataEvent.KIND) return false
        if (membership(database, event.pubKey) == null) return false
        return recordProfile(database, event)
    }

    /**
     * "Atlas has a new profile", in each member group's room this device holds, once per profile and
     * only for the newest: an older one arriving late changes nothing a reader sees. The line carries
     * the confederation's id, so it opens the confederation.
     */
    private suspend fun announcePublished(database: GizaDatabase, signed: Event) {
        val profiles = profiles(database, signed.pubKey)
        if (profiles.newest?.second != signed.id) return
        val membership = membership(database, signed.pubKey) ?: return
        val newName = ConfederationChangeRefusal.metadataOf(signed)?.anyName()?.takeIf { it.isNotBlank() }
        membership.groups.mapNotNull { database.chatRoomDao().findChatRoomById(it) }.forEach { room ->
            database.chatMessageDao().upsert(
                ChatMessage(
                    senderPublicKey = signed.pubKey,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = null,
                    marmotInnerEventId = null,
                    chatRoomId = room.chatRoom.id,
                    content = if (newName != null && newName != membership.name) "${membership.name} has a new profile, as $newName" else "${membership.name} has a new profile",
                    messageType = ChatMessage.TYPE_CONFEDERATION_PROFILE_PUBLISHED,
                    createdAt = Instant.fromEpochSeconds(signed.createdAt),
                    frostSigningSessionId = signed.pubKey,
                )
            )
        }
    }

    /**
     * Where a confederation's signed profile is sent besides the public relays: each member group's
     * inbox relays, which its members' devices already read (D7).
     */
    suspend fun publishRelaysFor(database: GizaDatabase, confederationId: HexKey): List<String> {
        val membership = membership(database, confederationId) ?: return emptyList()
        return membership.groups.flatMap { group ->
            InboxAnnouncements.relaysOf(database, group).ifEmpty { InboxReplies.announcedRelaysOf(database, group) }
        }.map { it.url }.distinct()
    }

    // ---- reading ---------------------------------------------------------------------------------

    /** The change [changeId], if this device holds it. */
    suspend fun change(database: GizaDatabase, changeId: HexKey): ConfederationChangeStatements.Change? =
        database.confederationDao().getEvent(changeId)
            ?.takeIf { it.kind == ConfederationKinds.CHANGE }
            ?.let { ConfederationChangeStatements.parseChange(it.toEvent()) }

    /** Where [changeId] stands on this device, or null if it does not hold the change. */
    suspend fun status(database: GizaDatabase, changeId: HexKey, now: Long = Clock.System.now().epochSeconds): ConfederationChangeStatus? {
        val change = change(database, changeId) ?: return null
        val rows = database.confederationDao().getEventsForProposal(changeId)
        return statusOf(change, rows, signed(database, change.confederation), now)
    }

    /** Every proposal for [confederationId] this device holds, newest first, with where each stands. */
    suspend fun statusesOf(database: GizaDatabase, confederationId: HexKey, now: Long = Clock.System.now().epochSeconds): List<ConfederationChangeStatus> =
        statusesFrom(database.confederationDao().getEventsForConfederation(confederationId), signed(database, confederationId), now)

    /** [statusesOf], from rows and signed events already read: what a flow's emission is handed. */
    fun statusesFrom(rows: List<ConfederationEvent>, signed: Signed, now: Long): List<ConfederationChangeStatus> {
        val byChange = rows.groupBy { it.proposalId }
        return rows.filter { it.kind == ConfederationKinds.CHANGE }
            .mapNotNull { row ->
                val change = ConfederationChangeStatements.parseChange(row.toEvent()) ?: return@mapNotNull null
                statusOf(change, byChange[change.id].orEmpty(), signed, now)
            }
            .sortedWith(compareByDescending<ConfederationChangeStatus> { it.change.createdAt }.thenByDescending { it.change.id })
    }

    private fun statusOf(
        change: ConfederationChangeStatements.Change,
        rows: List<ConfederationEvent>,
        signed: Signed,
        now: Long,
    ): ConfederationChangeStatus {
        val events = rows.map { it.toEvent() }
        return ConfederationChangeStatus.of(
            change = change,
            answers = events.mapNotNull { if (it.kind == ConfederationKinds.CHANGE) null else ConfederationChangeStatements.parseAnswer(it) },
            vouchers = events.filter { it.kind == ConfederationKinds.VOUCHER }.mapNotNull(ConfederationChangeStatements::parseVoucher),
            newestOfKind = when (change.kind) {
                MetadataEvent.KIND -> signed.profiles.newest
                ConfederationKinds.CHARTER -> signed.charter
                else -> null
            },
            published = change.eventId in signed.ids,
            now = now,
        )
    }

    /**
     * What the confederation has signed that this device holds, as far as a proposal's state needs
     * it: every id, of a profile, a post or a charter; its profiles; and its charter, if any.
     */
    class Signed(val ids: Set<HexKey>, val profiles: Profiles, val charter: Pair<Long, HexKey>?)

    suspend fun signed(database: GizaDatabase, confederationId: HexKey): Signed = signedFrom(
        confederationId,
        database.confederationDao().getEventsForConfederation(confederationId),
        database.confederationDao().getChartersOf(confederationId),
        profiles(database, confederationId),
    )

    /** [signed], from rows already read: the confederation's own, and the charters it authored. */
    fun signedFrom(confederationId: HexKey, rows: List<ConfederationEvent>, charterRows: List<ConfederationEvent>, profiles: Profiles): Signed {
        val posts = rows.filter { it.kind == com.vitorpamplona.quartz.nip10Notes.TextNoteEvent.KIND && it.pubKey == confederationId }.map { it.id }
        val charters = charterRows.map { it.toEvent() }.filter { GroupKeyStateEvent.isSignedByRoom(it, confederationId) }
        val charter = charters.minWithOrNull(compareBy({ it.createdAt }, { it.id }))?.let { it.createdAt to it.id }
        return Signed(profiles.signedIds + posts + charters.map { it.id }, profiles, charter)
    }

    /** The kind:0s a confederation has signed that this device holds: their ids, and the newest. */
    class Profiles(val signedIds: Set<HexKey>, val newest: Pair<Long, HexKey>?, val newestProfile: GroupNostrProfile?) {
        companion object {
            val NONE = Profiles(emptySet(), null, null)
        }
    }

    /**
     * The kind:0s [confederationId] has signed that this device holds: those filed under it by
     * [recordProfile], from its signing or off a relay. Never a room's: a confederation has none
     * (docs/confederation-room-removal.md, D8).
     */
    suspend fun profiles(database: GizaDatabase, confederationId: HexKey): Profiles {
        val rows = database.confederationDao().getEventsForConfederation(confederationId)
            .filter { it.kind == MetadataEvent.KIND }
            .map { GroupSignedEvent.fromEvent(it.toEvent(), chatRoomId = confederationId) }
            .distinctBy { it.id }
            .filter { it.publicKey == confederationId && it.verifies() }
        val newest = GroupNostrProfile.newestAmong(rows, confederationId)
        return Profiles(
            signedIds = rows.map { it.id }.toSet(),
            newest = newest?.let { it.signedAt.epochSeconds to it.signedEvent.id },
            newestProfile = newest,
        )
    }
    // ---- who the confederation is ----------------------------------------------------------------

    /**
     * A formed confederation as this device knows it: its groups and how many of them must act, from
     * its record where this device holds a role in it, else from its charter. [fromRecord] says which,
     * since only the record is checked against what the groups agreed to (D1).
     */
    data class Membership(
        val confederation: HexKey,
        val name: String,
        val groups: List<HexKey>,
        val threshold: Int,
        val fromRecord: Boolean,
    ) {
        fun includes(group: HexKey): Boolean = group in groups

        fun othersThan(group: HexKey): List<HexKey> = groups.filter { it != group }
    }

    suspend fun membership(database: GizaDatabase, confederationId: HexKey): Membership? {
        ConfederationSigningManager.held(database, confederationId)?.let { held ->
            return Membership(confederationId, held.confederation.name, held.plan.groups, held.plan.proposal.threshold, fromRecord = true)
        }
        val charter = database.confederationDao().getCharters(confederationId)
            .firstNotNullOfOrNull { ConfederationCharterEvent.parse(it.toEvent()) } ?: return null
        val threshold = charter.threshold
            ?: statusesOf(database, confederationId).firstOrNull()?.change?.threshold
            ?: return null
        return Membership(confederationId, charter.name, charter.groups.sorted(), threshold, fromRecord = false)
    }

    /** Every formed confederation [group] is a member of, as far as this device knows: by record or charter. */
    suspend fun confederationsOf(database: GizaDatabase, group: HexKey): List<HexKey> {
        val recorded = database.confederationCeremonyDao().getConfederationIdsOfGroup(group)
        val chartered = database.confederationDao().getChartersNaming(group).mapNotNull { row ->
            ConfederationCharterEvent.parse(row.toEvent())?.takeIf { group in it.groups }?.confederation
        }
        return (recorded + chartered).distinct()
    }

    // ---- proposing -------------------------------------------------------------------------------

    /**
     * Why [userPublicKey] cannot put a proposal for [confederationId] to the group of [chatRoomId],
     * or null when they can (D2): the group is one of the confederation's and can sign, they are its
     * admin and hold its announced inbox key, and every other group has an inbox to be asked through.
     */
    suspend fun changeProblem(database: GizaDatabase, chatRoomId: String, userPublicKey: HexKey, confederationId: HexKey): ChangeProblem? {
        val membership = membership(database, confederationId) ?: return ChangeProblem.NoRecord
        if (!membership.includes(chatRoomId)) return ChangeProblem.NotMember
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return ChangeProblem.NotMember
        if (room.chatRoom.mlsGroupState == null || room.chatRoom.leftGroupAt != null) return ChangeProblem.CannotSign
        if (!FrostSigningManager.canSign(database, chatRoomId, userPublicKey)) return ChangeProblem.CannotSign
        if (RoomAdmins.of(database, chatRoomId)?.admins?.contains(userPublicKey) != true) return ChangeProblem.NotAdmin
        if (ConfederationManager.announcedInboxKey(database, chatRoomId, userPublicKey) == null) return ChangeProblem.NoInbox
        membership.othersThan(chatRoomId).firstOrNull { !InboxReplies.hasAnnouncedKey(database, it) }?.let {
            return ChangeProblem.GroupWithoutInbox(ConfederationManager.nameOf(database, it))
        }
        return null
    }

    /**
     * The proposal a signing attempt was signing, read from the event it names: a line written before
     * lines named the proposal carries the attempt's id. Null when [attemptId] is no attempt, or its
     * event came from no proposal this device holds.
     */
    suspend fun proposalOfAttempt(database: GizaDatabase, attemptId: String): HexKey? {
        val attempt = database.confederationCeremonyDao().getAttempt(attemptId) ?: return null
        val eventId = Event.fromJsonOrNull(attempt.eventJson)?.id ?: return null
        return proposalOfEvent(database, attempt.confederationId, eventId)
    }

    /** The proposal of [eventId] for [confederationId] to sign, where this device holds it. */
    suspend fun proposalOfEvent(database: GizaDatabase, confederationId: HexKey, eventId: HexKey): HexKey? =
        database.confederationDao().getEventsForConfederation(confederationId)
            .firstOrNull { it.kind == ConfederationKinds.CHANGE && ConfederationChangeStatements.parseChange(it.toEvent())?.eventId == eventId }?.id

    /**
     * What a form says when what it proposes will not fit one statement to every group (Phase 0,
     * check 3): the whole event rides in every group's seal.
     */
    fun tooLongFor(groups: Int, kind: Int = MetadataEvent.KIND): String = when (kind) {
        MetadataEvent.KIND -> "This profile is too long to send to $groups groups. Shorten its about."
        else -> "This post is too long to send to $groups groups. Shorten it."
    }

    /**
     * Proposes, in [localChatRoom], that its group propose that [confederationId] sign an event of
     * [kind] with [tags] and [content] (D2): a kind:0 edits the newest profile this device holds. The
     * group's quorum signs one seal per member group and the voucher that makes it the group's
     * endorsement (D5).
     */
    suspend fun proposeChange(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        confederationId: HexKey,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long = Clock.System.now().epochSeconds,
        expiresAt: Long = createdAt + ConfederationKinds.DEFAULT_CHANGE_EXPIRY_SECONDS,
        kind: Int = MetadataEvent.KIND,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val membership = membership(database, confederationId)
            ?: throw IllegalStateException("This device holds no record of that confederation")
        check(membership.includes(group)) { "This group is not one of ${membership.name}'s" }
        val base = if (kind == MetadataEvent.KIND) profiles(database, confederationId).newest?.second else null
        val rumor = ConfederationChangeStatements.change(
            group, membership.othersThan(group), confederationId, membership.threshold, base, tags, content, createdAt, expiresAt, kind,
        )
        val change = ConfederationChangeStatements.parseChange(rumor) ?: throw IllegalStateException("That cannot be proposed")
        return ConfederationManager.proposeStatement(
            database, localChatRoom, userPublicKey, rumor, change.addressees, invitation = null,
            extra = listOf(ConfederationChangeStatements.voucherTemplate(change, createdAt)),
            tooLarge = { tooLongFor(change.groups.size, kind) },
        )
    }

    /**
     * The charter [confederationId] would sign, as [membership] knows it: its groups and threshold,
     * under its name. What a group proposes when the confederation has none.
     */
    suspend fun charterTemplate(database: GizaDatabase, confederationId: HexKey): Pair<Array<Array<String>>, String>? {
        val membership = membership(database, confederationId) ?: return null
        return ConfederationCharterEvent.assembleTags(membership.name, membership.groups, membership.threshold) to
            ConfederationCharterEvent.content(membership.name, membership.groups.size)
    }

    /** Proposes, in [localChatRoom], that the confederation sign its charter (docs/confederation-proposals.md). */
    suspend fun proposeCharter(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        confederationId: HexKey,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val (tags, content) = charterTemplate(database, confederationId) ?: throw IllegalStateException("This device holds no record of that confederation")
        return proposeChange(database, localChatRoom, userPublicKey, confederationId, tags, content, createdAt, kind = ConfederationKinds.CHARTER)
    }

    /** Proposes that this group endorse [changeId], vouching for its kind:0 (D3, D5). */
    suspend fun proposeEndorsement(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        changeId: HexKey,
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val (change, invitation) = heldChange(database, changeId, group)
        val rumor = ConfederationChangeStatements.endorsement(group, change, createdAt)
        return ConfederationManager.proposeStatement(
            database, localChatRoom, userPublicKey, rumor, change.othersThan(group), invitation,
            extra = listOf(ConfederationChangeStatements.voucherTemplate(change, createdAt)),
            tooLarge = { tooLongFor(change.groups.size, change.kind) },
        )
    }

    /** Proposes that this group object to [changeId], saying [reason]; from the group that proposed it, a withdrawal. */
    suspend fun proposeObjection(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        changeId: HexKey,
        reason: String = "",
        createdAt: Long = Clock.System.now().epochSeconds,
    ): FrostSigningSession {
        val group = localChatRoom.chatRoom.id
        val (change, invitation) = heldChange(database, changeId, group)
        val rumor = ConfederationChangeStatements.objection(group, change, reason, createdAt)
        return ConfederationManager.proposeStatement(database, localChatRoom, userPublicKey, rumor, change.othersThan(group), invitation)
    }

    /** The change [changeId] and the seal that carried it to [group]: null for a change this group made. */
    private suspend fun heldChange(database: GizaDatabase, changeId: HexKey, group: HexKey): Pair<ConfederationChangeStatements.Change, String?> {
        val row = database.confederationDao().getEvent(changeId)?.takeIf { it.kind == ConfederationKinds.CHANGE }
            ?: throw IllegalStateException("This device does not hold that change")
        val change = ConfederationChangeStatements.parseChange(row.toEvent()) ?: throw IllegalStateException("That change is not well formed")
        check(change.names(group)) { "That change is not addressed to this group" }
        return change to row.sealJson
    }

    /**
     * The group signed a session over a profile statement: file the statement, and the voucher it
     * signed beside the seals, on every device that completes the session. The device that proposed it
     * wraps and sends the seals (`InboxReplies.onSigned`).
     */
    suspend fun onSigned(database: GizaDatabase, session: FrostSigningSession, rumor: Event, signedEvents: List<Event>) {
        recordStatement(database, rumor, seal = null, inboxRoomId = session.chatRoomId)
        signedEvents.filter { it.kind == ConfederationKinds.VOUCHER && it.pubKey.equals(session.chatRoomId, ignoreCase = true) }
            .forEach { voucher ->
                recordVoucher(database, voucher)
                // Into the confederation's room, where its role holders act on it (D5): from this
                // device, if its owner holds one of the group's seats.
                ConfederationSigningManager.postVoucher(database, session.userPublicKey, voucher)
            }
    }
}
