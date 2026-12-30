package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ConfederationSigning
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationProposalState
import mobi.giza.compose.nostr.confederation.ConfederationStatements
import mobi.giza.compose.nostr.confederation.ConfederationStatements.Proposal
import mobi.giza.compose.nostr.inbox.InboxSeal

/**
 * What a member's device refuses to sign for its group about a confederation, out loud
 * (docs/confederation.md, D6, and docs/confederation-without-coordinator.md, D6).
 *
 * A group says something about a confederation by sealing a statement once to every group the
 * proposal names, its own included, from its inbox key, and having its quorum sign the seals. The
 * statement rides the signing proposal in the clear ([Carried.rumorJson]), so every member sees
 * what the group is being asked to say; the manifest that says which seal is whose is the inbox's.
 *
 * A signer reads what it signs. It declines unless it holds the group's inbox key, every seal holds
 * the carried statement byte for byte, each to the inbox key the group it names announced, and the
 * statement is one this group can make: its own admins, a proposal this device can read, a group
 * that has not answered yet. Giza no longer signs a confederation's statement as a public event,
 * so a batch holding one is declined too.
 *
 * What a device merely cannot see -- a listed group's profile it cannot find right now -- is a
 * warning on the approval screen, for the member to weigh.
 */
object ConfederationRefusal {
    private val logger = Logger.withTag("ConfederationRefusal")

    const val SHAPE = "Declined a confederation statement in a form this device does not sign"
    const val PUBLIC = "Declined: this device says what it says about a confederation to the groups, not to relays"
    const val CANNOT_READ = "Declined: this device can't read what the group would be sending"
    const val SEALS = "Declined: the sealed copies don't all hold the statement, to the groups it names"
    const val NO_INBOX = "Declined: a group the proposal names has announced no inbox to send to"
    const val TIME = "Declined: the statement is not dated now"
    const val NOT_LISTED = "Declined: the proposal does not name this group"
    const val EXPIRY = "Declined: the proposal has expired, or stays open longer than 30 days"
    const val TOO_MANY = "Declined: more groups than one confederation's statements can carry"
    const val UNKNOWN_PROPOSAL = "Declined: this device has not seen the proposal being answered"
    const val CLOSED = "Declined: the proposal is no longer open"
    const val ANSWERED = "Declined: this group has already answered the proposal"
    const val NO_ADMINS = "Declined: this device cannot read the group's admins to check them"
    const val ADMINS = "Declined: the admin list is not this group's admins"
    const val NOT_PROPOSER = "Declined: only the group that proposed it can withdraw it"

    const val RUMOR_TAG = "confederation_rumor"
    const val INVITATION_TAG = "confederation_invitation"

    /** Leeway on the 30-day ceiling, for a proposer whose clock runs ahead of this one's. */
    private const val CLOCK_SLACK_SECONDS = 60L * 60

    /** How far a statement's own date may be from this device's clock. */
    private const val STATEMENT_SLACK_SECONDS = 10L * 60

    /**
     * What the signing proposal carries beside the seals: the statement, and for an answer the
     * signed seal that brought the proposal to this group.
     */
    data class Carried(val rumorJson: String?, val invitationJson: String?) {
        fun toTags(): Array<Array<String>> = listOfNotNull(
            rumorJson?.let { arrayOf(RUMOR_TAG, it) },
            invitationJson?.let { arrayOf(INVITATION_TAG, it) },
        ).toTypedArray()

        val rumor: Event? get() = rumorJson?.let { Event.fromJsonOrNull(it) }

        companion object {
            private fun single(tags: Array<Array<String>>, name: String): String? =
                tags.filter { it.size >= 2 && it[0] == name }.singleOrNull()?.get(1)?.ifBlank { null }

            fun from(tags: Array<Array<String>>) = Carried(single(tags, RUMOR_TAG), single(tags, INVITATION_TAG))

            fun from(signing: ConfederationSigning?) = Carried(signing?.rumorJson, signing?.invitationJson)
        }
    }

    /** Whether a session over [events], carrying [carried], is this refusal's to judge. */
    fun involves(events: List<Event>, carried: Carried?): Boolean =
        carried?.rumorJson != null || events.any { isOwnKind(it.kind) }

    /**
     * A kind only a confederation statement's session signs: the public ones a peer might still ask
     * for, a profile change's statements asked for bare, and a voucher, which Giza signs only beside
     * the seals of the change or endorsement it vouches for (docs/confederation-profile.md, D11).
     */
    private fun isOwnKind(kind: Int): Boolean =
        ConfederationKinds.isConfederationKind(kind) || kind in ConfederationKinds.CHANGE_KINDS || kind == ConfederationKinds.VOUCHER

    private fun isSealedKind(kind: Int): Boolean =
        ConfederationStatements.isStatementKind(kind) || kind in ConfederationKinds.CHANGE_KINDS

    /**
     * Why this device, as [userPublicKey], declines to sign [events] for the room [chatRoomId], or
     * null if it may be put to its member. [manifest] is the inbox manifest the proposal carried.
     */
    suspend fun of(
        database: GizaDatabase,
        chatRoomId: String,
        userPublicKey: HexKey,
        events: List<Event>,
        carried: Carried,
        manifest: String?,
        now: Long = Clock.System.now().epochSeconds,
    ): String? {
        if (!involves(events, carried)) return null
        if (events.any { ConfederationKinds.isConfederationKind(it.kind) || it.kind in ConfederationKinds.CHANGE_KINDS }) return PUBLIC
        // The seals, then at most what is signed beside them: a profile change's voucher.
        val seals = events.takeWhile { it.kind == InboxSeal.KIND }
        val extras = events.drop(seals.size)
        if (seals.isEmpty() || extras.any { it.kind != ConfederationKinds.VOUCHER }) return SHAPE
        val rumor = carried.rumor?.takeIf { isSealedKind(it.kind) } ?: return SHAPE
        if (extras.isNotEmpty() && rumor.kind !in ConfederationKinds.CHANGE_KINDS) return SHAPE
        if (!rumor.pubKey.equals(chatRoomId, ignoreCase = true)) return NOT_LISTED

        val read = when (val result = InboxRefusal.readSealed(database, chatRoomId, userPublicKey, seals, manifest, ::isSealedKind)) {
            is InboxRefusal.Read.Refused -> return if (result.reason == InboxRefusal.REPLY_NO_KEY) CANNOT_READ else SEALS
            is InboxRefusal.Read.Ok -> result.reply
        }
        if (read.rumor.id != rumor.id) return SEALS
        // Every recipient is a group, reached at the key its own 10044 announced.
        if (read.manifest.seals.filterIndexed { index, _ -> index != read.manifest.groupCopy }.any { it.announcement == null }) return NO_INBOX
        if (rumor.createdAt !in (now - STATEMENT_SLACK_SECONDS)..(now + STATEMENT_SLACK_SECONDS)) return TIME
        if (rumor.kind in ConfederationKinds.CHANGE_KINDS) {
            return ConfederationChangeRefusal.of(database, chatRoomId, userPublicKey, rumor, extras, carried, now)
        }

        return when (rumor.kind) {
            ConfederationKinds.PROPOSAL -> {
                val proposal = ConfederationStatements.parseProposal(rumor) ?: return SHAPE
                proposalRefusal(database, chatRoomId, proposal, now)
            }
            else -> {
                val answer = ConfederationStatements.parseAnswer(rumor) ?: return SHAPE
                val proposal = proposalFor(database, chatRoomId, userPublicKey, answer.proposalId, carried) ?: return UNKNOWN_PROPOSAL
                if (!answer.answers(proposal)) return SHAPE
                when (rumor.kind) {
                    ConfederationKinds.WITHDRAWAL -> {
                        if (proposal.proposingGroup != chatRoomId) return NOT_PROPOSER
                        val state = ConfederationManager.status(database, proposal.id, now)?.state
                        if (state != null && state != ConfederationProposalState.OPEN) return CLOSED
                        null
                    }
                    else -> answerRefusal(database, chatRoomId, proposal, now) ?: if (answer.isAcceptance) {
                        val expected = ConfederationManager.adminListFor(database, chatRoomId, proposal.id) ?: return NO_ADMINS
                        if (expected.encode() != rumor.content) ADMINS.also { logger.w("Acceptance ${rumor.id.take(8)} does not list the ${expected.admins.size} admins this device sees") } else null
                    } else {
                        null
                    }
                }
            }
        }
    }

    /** The rules for a proposal this group makes (D6, step 4). */
    private suspend fun proposalRefusal(database: GizaDatabase, chatRoomId: String, proposal: Proposal, now: Long): String? {
        if (proposal.proposingGroup != chatRoomId) return NOT_LISTED
        if (proposal.groups.size > ConfederationKinds.MAX_SUPERGROUP_GROUPS) return TOO_MANY
        if (proposal.expiresAt <= now) return EXPIRY
        if (proposal.expiresAt > now + ConfederationKinds.MAX_EXPIRY_SECONDS + CLOCK_SLACK_SECONDS) return EXPIRY
        val expected = ConfederationManager.adminListFor(database, chatRoomId, null) ?: return NO_ADMINS
        val carried = proposal.proposerAdmins
        if (expected.group != carried.group || expected.threshold != carried.threshold || expected.admins != carried.admins) return ADMINS
        return null
    }

    /** The rules for any answer this group gives to someone's proposal. */
    private suspend fun answerRefusal(database: GizaDatabase, chatRoomId: String, proposal: Proposal, now: Long): String? {
        if (!proposal.lists(chatRoomId)) return NOT_LISTED
        if (proposal.proposingGroup == chatRoomId) return ANSWERED
        if (proposal.isExpiredAt(now)) return EXPIRY
        val status = ConfederationManager.status(database, proposal.id, now)
        if (status != null) {
            if (status.hasAnswered(chatRoomId)) return ANSWERED
            if (status.state != ConfederationProposalState.OPEN) return CLOSED
        }
        return null
    }

    /**
     * The proposal an answer answers: held already, or opened from the invitation the signing
     * proposal carried with this device's own inbox key and verified as its author's -- then filed,
     * as the inbox would have filed it.
     */
    private suspend fun proposalFor(database: GizaDatabase, roomId: HexKey, userPublicKey: HexKey, proposalId: HexKey, carried: Carried): Proposal? {
        ConfederationManager.proposal(database, proposalId)?.let { return it }
        val seal = carried.invitationJson?.let { Event.fromJsonOrNull(it) }?.takeIf { it.kind == InboxSeal.KIND && it.verify() } ?: return null
        val keys = database.inboxKeyDao().getKeys(roomId, userPublicKey).mapNotNull { it.secretKey }
        val opened = keys.firstNotNullOfOrNull { InboxSeal.open(seal, it.hexToByteArray()) } ?: return null
        val proposal = ConfederationStatements.parseProposal(opened.rumor)?.takeIf { it.id == proposalId && it.lists(roomId) } ?: return null
        ConfederationManager.recordStatement(database, opened.rumor, seal, roomId)
        return proposal
    }

    /**
     * What a member should read before approving a session over a statement, beside its summary:
     * who it names, what an acceptance shows and to whom, and -- as warnings rather than refusals
     * -- each listed group whose public profile this device cannot find.
     */
    suspend fun notes(database: GizaDatabase, chatRoomId: String, sessionId: String, userPublicKey: HexKey, events: List<Event>): List<String> {
        val carried = Carried.from(database.confederationDao().getSigning(sessionId, userPublicKey))
        if (!involves(events, carried)) return emptyList()
        val rumor = carried.rumor ?: return emptyList()
        if (rumor.kind in ConfederationKinds.CHANGE_KINDS) return ConfederationChangeRefusal.notes(database, chatRoomId, rumor)
        val proposal = ConfederationStatements.parseProposal(rumor)
            ?: ConfederationStatements.parseAnswer(rumor)?.let { ConfederationManager.proposal(database, it.proposalId) }
            ?: return emptyList()

        val names = proposal.groupPublicKeys.map { ConfederationManager.nameOf(database, it, chatRoomId) }
        val notes = mutableListOf(
            "Groups: ${names.joinToString()}",
            "${proposal.threshold} of ${proposal.groups.size} groups must take part to sign",
        )
        if (rumor.kind == ConfederationKinds.PROPOSAL || rumor.kind == ConfederationKinds.ACCEPTANCE) {
            ConfederationManager.adminListFor(database, chatRoomId, null)?.let { list ->
                val others = proposal.othersThan(chatRoomId).map { ConfederationManager.nameOf(database, it) }
                notes += "Shows this group's ${list.admins.size} admins and its threshold of ${list.threshold} " +
                    "to the admins of ${others.joinToString()}"
            }
        }
        proposal.groupPublicKeys.filter { it != chatRoomId }.forEach { group ->
            val found = database.profileDao().getProfileByPublicKey(group)?.isResolved() == true
            if (!found) notes += "No public profile found for ${ConfederationManager.nameOf(database, group)} on this device yet"
        }
        if (proposal.expiresAt - Clock.System.now().epochSeconds < 24 * 60 * 60) notes += "The proposal expires within a day"
        return notes
    }

    /** Keeps what a session over a statement must remember past its proposal. */
    suspend fun remember(database: GizaDatabase, sessionId: String, userPublicKey: HexKey, carried: Carried, refusal: String?) {
        database.confederationDao().upsertSigning(
            ConfederationSigning(
                sessionId = sessionId,
                userPublicKey = userPublicKey,
                rumorJson = carried.rumorJson,
                invitationJson = carried.invitationJson,
                refusal = refusal,
            )
        )
    }

    /** The reason this device declined [sessionId], if it was a confederation refusal. */
    suspend fun reasonFor(database: GizaDatabase, sessionId: String, userPublicKey: HexKey): String? =
        database.confederationDao().getSigning(sessionId, userPublicKey)?.refusal

    /** Whether [sessionId] is a session over a confederation statement. */
    suspend fun isStatementSession(database: GizaDatabase, sessionId: String, userPublicKey: HexKey): Boolean =
        database.confederationDao().getSigning(sessionId, userPublicKey)?.rumorJson != null

    /** The tags a resent proposal has to carry again, so a member who missed it can check it. */
    suspend fun carriedTagsFor(database: GizaDatabase, sessionId: String, userPublicKey: HexKey): Array<Array<String>> =
        database.confederationDao().getSigning(sessionId, userPublicKey)?.let { Carried.from(it).toTags() } ?: emptyArray()
}
