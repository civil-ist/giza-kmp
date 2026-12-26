package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.metadata.UserMetadata
import kotlin.time.Clock
import mobi.giza.compose.database.GizaDatabase
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import mobi.giza.compose.nostr.confederation.ConfederationCharterEvent
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements.Change
import mobi.giza.compose.nostr.inbox.InboxSeal

/**
 * What a member's device refuses to sign for its group about what a confederation would sign, out
 * loud (docs/confederation-profile.md, Phase 2; docs/confederation-proposals.md).
 * `ConfederationRefusal` routes a session here when the statement it carries is a proposal, an
 * endorsement or an objection.
 *
 * A signer reads what it signs, as for the formation's statements: it holds the group's inbox key,
 * every seal holds the carried statement, to exactly the confederation's other groups. Then the
 * statement itself: a proposal is this group's, of something that can be shown -- a profile that
 * can be read and edits the newest one this device holds, a post with words in it, or a charter that
 * names exactly the confederation's groups; an answer answers a proposal this device can read and
 * that is still open; and a proposal or an endorsement comes with one voucher for exactly its event,
 * which is what the confederation's role holders will act on (D5). An objection carries none.
 */
object ConfederationChangeRefusal {
    const val UNKNOWN_CONFEDERATION = "Declined: this device holds no record of that confederation"
    const val NOT_MEMBER = "Declined: the statement is not addressed to exactly the confederation's groups"
    const val THRESHOLD = "Declined: the change states a threshold the confederation was not formed with"
    const val UNREADABLE = "Declined: the proposed profile is one nothing could show"
    const val BLANK_POST = "Declined: the proposed post has nothing in it"
    const val UNTRUE_CHARTER = "Declined: the proposed charter does not name exactly the confederation's groups, under its name"
    const val CHARTERED = "Declined: the confederation has already signed its charter"
    const val STALE = "Declined: the confederation's profile has changed since this was written"
    const val EXPIRY = "Declined: the change has expired, or stays open longer than seven days"
    const val UNKNOWN_CHANGE = "Declined: this device has not seen the change being answered"
    const val CLOSED = "Declined: the change is no longer open"
    const val ANSWERED = "Declined: this group has already answered the change"
    const val NOT_PROPOSER = "Declined: only the group that proposed a change can withdraw it"
    const val VOUCHER = "Declined: the endorsement it signs beside the seals is not for exactly this change"

    /** Leeway on the seven-day ceiling, for a proposer whose clock runs ahead of this one's. */
    private const val CLOCK_SLACK_SECONDS = 60L * 60

    /**
     * Why this device declines to sign [seals] and [extras] for [chatRoomId], given the statement
     * [rumor] they carry and the session's [carried] invitation; null if it may be put to its member.
     * [read] is the seals already opened and checked by `ConfederationRefusal`.
     */
    suspend fun of(
        database: GizaDatabase,
        chatRoomId: String,
        userPublicKey: HexKey,
        rumor: Event,
        extras: List<Event>,
        carried: ConfederationRefusal.Carried,
        now: Long = Clock.System.now().epochSeconds,
    ): String? {
        val confederation = ConfederationChangeStatements.confederationOf(rumor) ?: return ConfederationRefusal.SHAPE
        val membership = ConfederationProfileManager.membership(database, confederation) ?: return UNKNOWN_CONFEDERATION
        if (!membership.includes(chatRoomId)) return NOT_MEMBER
        val addressees = rumor.tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1] }.toSet()
        if (addressees != membership.othersThan(chatRoomId).toSet()) return NOT_MEMBER

        return when (rumor.kind) {
            ConfederationKinds.CHANGE -> {
                val change = ConfederationChangeStatements.parseChange(rumor) ?: return ConfederationRefusal.SHAPE
                changeRefusal(database, chatRoomId, membership, change, now) ?: voucherRefusal(chatRoomId, change, extras)
            }
            else -> {
                val answer = ConfederationChangeStatements.parseAnswer(rumor) ?: return ConfederationRefusal.SHAPE
                val change = changeFor(database, chatRoomId, userPublicKey, answer.changeId, carried) ?: return UNKNOWN_CHANGE
                if (!answer.answers(change)) return ConfederationRefusal.SHAPE
                val status = ConfederationProfileManager.status(database, change.id, now) ?: return UNKNOWN_CHANGE
                when {
                    answer.isEndorsement -> when {
                        change.proposingGroup == chatRoomId || status.hasAnswered(chatRoomId) -> ANSWERED
                        status.state != ConfederationChangeState.OPEN && status.state != ConfederationChangeState.ENDORSED -> CLOSED
                        else -> voucherRefusal(chatRoomId, change, extras)
                    }
                    change.proposingGroup == chatRoomId -> when {
                        extras.isNotEmpty() -> ConfederationRefusal.SHAPE
                        status.state != ConfederationChangeState.OPEN && status.state != ConfederationChangeState.ENDORSED -> CLOSED
                        else -> null
                    }
                    else -> when {
                        extras.isNotEmpty() -> ConfederationRefusal.SHAPE
                        status.hasAnswered(chatRoomId) -> ANSWERED
                        status.state != ConfederationChangeState.OPEN && status.state != ConfederationChangeState.ENDORSED -> CLOSED
                        else -> null
                    }
                }
            }
        }
    }

    /** D2's rules for a proposal this group makes, by what it would have the confederation sign. */
    private suspend fun changeRefusal(
        database: GizaDatabase,
        chatRoomId: String,
        membership: ConfederationProfileManager.Membership,
        change: Change,
        now: Long,
    ): String? {
        if (change.proposingGroup != chatRoomId) return NOT_MEMBER
        if (membership.fromRecord && change.threshold != membership.threshold) return THRESHOLD
        if (change.expiresAt <= now) return EXPIRY
        if (change.expiresAt > now + ConfederationKinds.MAX_CHANGE_EXPIRY_SECONDS + CLOCK_SLACK_SECONDS) return EXPIRY
        return when (change.kind) {
            MetadataEvent.KIND -> {
                if (GroupStatementRefusal.isUnreadableProfile(change.event.tags, change.event.content)) return UNREADABLE
                // An edit of anything but the newest profile this device holds would undo it. An unknown
                // base is only a warning: this device may not have heard the newest profile yet.
                val newest = ConfederationProfileManager.profiles(database, change.confederation).newest?.second
                if (newest != null && newest != change.base) STALE else null
            }
            TextNoteEvent.KIND -> if (GroupStatementRefusal.isBlankPost(change.event.content)) BLANK_POST else null
            ConfederationKinds.CHARTER -> {
                val charter = ConfederationCharterEvent.parse(change.event) ?: return UNTRUE_CHARTER
                if (charter.groups.toSet() != membership.groups.toSet() || charter.name != membership.name || charter.threshold != membership.threshold) return UNTRUE_CHARTER
                if (ConfederationProfileManager.signed(database, change.confederation).charter != null) CHARTERED else null
            }
            else -> ConfederationRefusal.SHAPE
        }
    }

    /** Exactly one voucher, last, from this group, for exactly [change]'s event and expiry. */
    private fun voucherRefusal(chatRoomId: String, change: Change, extras: List<Event>): String? {
        val voucher = extras.singleOrNull() ?: return VOUCHER
        if (!voucher.pubKey.equals(chatRoomId, ignoreCase = true)) return VOUCHER
        val parsed = ConfederationChangeStatements.parseVoucher(voucher) ?: return VOUCHER
        return if (parsed.vouchesFor(change)) null else VOUCHER
    }

    /**
     * The change an answer answers: held already, or opened from the invitation the signing proposal
     * carried with this device's own inbox key and verified as its author's -- then filed, as the
     * inbox would have filed it.
     */
    private suspend fun changeFor(database: GizaDatabase, roomId: HexKey, userPublicKey: HexKey, changeId: HexKey, carried: ConfederationRefusal.Carried): Change? {
        ConfederationProfileManager.change(database, changeId)?.let { return it }
        val seal = carried.invitationJson?.let { Event.fromJsonOrNull(it) }?.takeIf { it.kind == InboxSeal.KIND && it.verify() } ?: return null
        val keys = database.inboxKeyDao().getKeys(roomId, userPublicKey).mapNotNull { it.secretKey }
        val opened = keys.firstNotNullOfOrNull { InboxSeal.open(seal, it.hexToByteArray()) } ?: return null
        val change = ConfederationChangeStatements.parseChange(opened.rumor)?.takeIf { it.id == changeId && it.names(roomId) } ?: return null
        ConfederationProfileManager.recordStatement(database, opened.rumor, seal, roomId)
        return change
    }

    /**
     * What a member should read before approving a session over a proposal's statement: what the
     * confederation would sign -- a profile field by field, a post's words, a charter's groups -- and
     * who has endorsed it so far.
     */
    suspend fun notes(database: GizaDatabase, chatRoomId: String, rumor: Event): List<String> {
        val change = ConfederationChangeStatements.parseChange(rumor)
            ?: ConfederationChangeStatements.parseAnswer(rumor)?.let { ConfederationProfileManager.change(database, it.changeId) }
            ?: return emptyList()
        val name = ConfederationProfileManager.membership(database, change.confederation)?.name?.let(ConfederationName::display) ?: "the confederation"
        val notes = mutableListOf(ConfederationProfileManager.whatIsProposed(change.event, name).replaceFirstChar { it.uppercase() })
        when (change.kind) {
            MetadataEvent.KIND -> {
                val base = ConfederationProfileManager.profiles(database, change.confederation).newestProfile?.metadata
                notes += differences(base, metadataOf(change.event)).map { (field, before, after) -> "$field: ${before ?: "(none)"} → ${after ?: "(cleared)"}" }
                    .ifEmpty { listOf("No field changes") }
            }
            ConfederationKinds.CHARTER -> ConfederationCharterEvent.parse(change.event)?.let { charter ->
                notes += "Naming " + charter.groups.map { ConfederationManager.nameOf(database, it, chatRoomId) }.joinToString()
            }
            else -> notes += change.event.content
        }
        notes += "${change.threshold} of ${change.groups.size} groups must endorse it"
        ConfederationProfileManager.status(database, change.id)?.let { status ->
            notes += "Endorsed so far by " + status.endorsers.map { ConfederationManager.nameOf(database, it, chatRoomId) }.joinToString()
        }
        return notes
    }

    fun metadataOf(profile: Event): UserMetadata? =
        MetadataEvent(profile.id, profile.pubKey, profile.createdAt, profile.tags, profile.content, profile.sig).contactMetaData()

    /** The fields a person edits, as (label, before, after), for those that differ. */
    fun differences(before: UserMetadata?, after: UserMetadata?): List<Triple<String, String?, String?>> {
        fun String?.clean() = this?.takeIf { it.isNotBlank() }
        return listOf(
            Triple("Name", before?.anyName().clean(), after?.anyName().clean()),
            Triple("About", before?.about.clean(), after?.about.clean()),
            Triple("Picture", before?.picture.clean(), after?.picture.clean()),
            Triple("Website", before?.website.clean(), after?.website.clean()),
            Triple("Nip05", before?.nip05.clean(), after?.nip05.clean()),
        ).filter { it.second != it.third }
    }
}
