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
 * A confederation event this device holds: a proposal, or an answer to one
 * (docs/confederation.md, Phase 4). Signed by a group's key and verified before it is filed.
 *
 * One table for all four kinds, because the only question asked of them is "what has been said
 * about this proposal", and a proposal's state is computed from the answer to it rather than
 * stored (D8).
 *
 * No foreign key to `ChatRoom`. A proposal names groups this device is not in, and an answer
 * comes from one; a dangling reference is the normal state, as it is for `parentChatRoomId`
 * (docs/subgroups.md). And never a `NostrEvent` row: that would put a group's confederation
 * event in the home feed and make it a `Profile` (docs/group-nostr-profile-and-posts.md, D7).
 */
@Entity(indices = [Index("proposalId"), Index("kind"), Index("publishedAt")])
data class ConfederationEvent(
    @PrimaryKey
    val id: HexKey,
    val kind: Kind,
    /** The group that signed it. */
    val pubKey: HexKey,
    /** The proposal it is about: its own id, for a proposal. */
    val proposalId: HexKey,
    val eventCreatedAt: Long,
    val eventJson: String,
    val receivedAt: Instant = Clock.System.now(),
    /**
     * The signing session this device coordinated to make it, if it did: this device is the
     * one that sends it to relays (D9). Null for everything heard from a relay or signed by
     * another member's session.
     */
    val ownSessionId: String? = null,
    /** When a relay first accepted it from this device. Null while it is still owed. */
    val publishedAt: Instant? = null,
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
 * What a device needs to remember about a signing session over a confederation event, past
 * the moment its proposal arrived (docs/confederation.md, Phases 3 and 4).
 *
 * - [sealSecret]: the ephemeral secret an acceptance is sealed under. The proposer's device
 *   needs it to resend the proposal; every signer's, to check the seal again at approval.
 * - [proposalJson]: the 9430 an answer answers, carried on the signing proposal, so a signer
 *   does not depend on having heard it from a relay.
 * - [refusal]: why this device declined, said in the decline it publishes.
 */
@Entity(
    foreignKeys = [
        androidx.room3.ForeignKey(
            entity = FrostSigningSession::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = androidx.room3.ForeignKey.CASCADE,
        )
    ],
)
data class ConfederationSigning(
    @PrimaryKey
    val sessionId: String,
    val sealSecret: String? = null,
    val proposalJson: String? = null,
    val refusal: String? = null,
    val createdAt: Instant = Clock.System.now(),
)
