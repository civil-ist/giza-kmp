package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A confederation statement this device holds: a proposal, or an answer to one, as a rumor one
 * of its groups' inboxes opened (docs/confederation-without-coordinator.md, D3 and Phase 5); or a
 * confederation's public charter, signed by the confederation's key (docs/confederation.md,
 * Phase 15); or, for a formed confederation, a proposed change to its profile, an answer to one, a
 * group's voucher, and the kind:0 it signed (docs/confederation-profile.md).
 *
 * A statement is filed only once the seal that carried it verified as its author's, and the seal
 * is kept beside it as the evidence: a rumor alone is unsigned. A charter is a signed event and
 * verified as one.
 *
 * One table for every kind, because the only question asked of them is "what has been said
 * about this proposal", and a proposal's state is computed from the answer to it rather than
 * stored (D8).
 *
 * No foreign key to `ChatRoom`. A proposal names groups this device is not in, and an answer
 * comes from one; a dangling reference is the normal state, as it is for `parentChatRoomId`
 * (docs/subgroups.md). And never a `NostrEvent` row: that would put a group's confederation
 * event in the home feed and make it a `Profile` (docs/group-nostr-profile-and-posts.md, D7).
 */
@Entity(indices = [Index("proposalId"), Index("kind"), Index("publishedAt"), Index("confederationId")])
data class ConfederationEvent(
    @PrimaryKey
    val id: HexKey,
    val kind: Kind,
    /** The group that said it: the rumor's author, which its seal's signature vouches for. */
    val pubKey: HexKey,
    /** The proposal it is about: its own id, for a proposal. */
    val proposalId: HexKey,
    val eventCreatedAt: Long,
    /** The rumor, for a statement; the signed event, for a charter. */
    val eventJson: String,
    val receivedAt: Instant = Clock.System.now(),
    /**
     * A charter this device's confederation signing proposed: this device is the one that sends
     * it to relays. Statements are owed through the inbox's publications instead.
     */
    val ownSessionId: String? = null,
    /** When a relay first accepted it from this device. Null while it is still owed. */
    val publishedAt: Instant? = null,
    /**
     * The signed seal that carried a statement to this device, opened with [inboxRoomId]'s inbox
     * key. Null for a charter, and for a statement this device's own group signed, which the
     * signing session itself vouches for.
     */
    val sealJson: String? = null,
    /** Which of this device's groups' inboxes opened it, or signed it. Null for a charter. */
    val inboxRoomId: String? = null,
    /**
     * The formed confederation a profile change, an answer to one, a voucher or the signed kind:0
     * is about (docs/confederation-profile.md): what its screen looks them up by. For those,
     * [proposalId] is the change's rumor id. Null for the formation's statements and the charter.
     */
    val confederationId: HexKey? = null,
) {
    fun toEvent(): Event = Event.fromJson(eventJson)
}

/**
 * A group a proposal invites, so a room can find the proposals that name it without parsing
 * every proposal on the device.
 */
@Entity(primaryKeys = ["proposalId", "groupPublicKey"], indices = [Index("groupPublicKey")])
data class ConfederationInvitee(
    val proposalId: HexKey,
    val groupPublicKey: HexKey,
)

/**
 * What a device needs to remember about a signing session over a confederation statement, past
 * the moment its proposal arrived (docs/confederation-without-coordinator.md, D6).
 *
 * - [rumorJson]: the statement the seals carry, in the clear inside the room's encryption, so
 *   every member sees what the group is being asked to say.
 * - [invitationJson]: for an answer, the signed seal that brought the proposal to this group, so
 *   a signer does not depend on its own inbox having opened it.
 * - [refusal]: why this device declined, said in the decline it publishes.
 */
@Entity(
    primaryKeys = ["sessionId", "userPublicKey"],
    foreignKeys = [
        androidx.room3.ForeignKey(
            entity = FrostSigningSession::class,
            parentColumns = ["id", "userPublicKey"],
            childColumns = ["sessionId", "userPublicKey"],
            onDelete = androidx.room3.ForeignKey.CASCADE,
        )
    ],
)
data class ConfederationSigning(
    val sessionId: String,
    /** The [FrostSigningSession] row's owner: a refusal is one profile's. */
    val userPublicKey: String,
    val rumorJson: String? = null,
    val invitationJson: String? = null,
    val refusal: String? = null,
    val createdAt: Instant = Clock.System.now(),
)
