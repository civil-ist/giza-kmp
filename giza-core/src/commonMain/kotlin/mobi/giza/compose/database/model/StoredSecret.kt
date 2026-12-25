package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * A secret a member stored with the group, as this device knows it
 * (docs/group-stored-secrets.md).
 *
 * [id] is also the id of the dealt key's [DkgSession], whose share this device holds, and the
 * `frost_key` a signing proposal names it by. Only holders have a row: the deal is sealed to
 * them, and a member who is not one sees a line in the transcript and nothing else.
 *
 * Nothing secret is here. The share is on the `DkgSession`, encrypted at rest with every other
 * share; [ciphertext] opens only under a point `t` holders compute together.
 */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = ChatRoom::class,
            parentColumns = ["id"],
            childColumns = ["chatRoomId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("chatRoomId")],
)
data class StoredSecret(
    @PrimaryKey
    val id: HexKey,

    /** The room whose key decides about it, and whose admins hold it. */
    val chatRoomId: String,

    /** Whose device this row belongs to. */
    val userPublicKey: HexKey,

    val type: StoredSecretType,

    /** The only name the secret has on screen, as the dealer gave it. */
    val label: String,

    /** The dealt key's point, 33-byte compressed hex. */
    val thresholdPublicKey: HexKey,

    /** For an nsec, its npub as x-only hex: what the group signs as. */
    val npub: HexKey? = null,

    /** For anything else, the capsule's `R`. */
    val capsule: HexKey? = null,

    /** For anything else, the sealed secret. */
    val ciphertext: String? = null,

    val threshold: Int,

    val dealerPublicKey: HexKey,

    /** The deal's inner event, and the hash of the plaintext every holder opened from it. */
    val dealEventId: HexKey,
    val dealHash: HexKey,

    val state: StoredSecretState = StoredSecretState.DEALING,

    /** The signing session the record is being signed in, once the dealer proposes it. */
    val recordSessionId: String? = null,

    val failureReason: String? = null,

    /** True after terminal share erasure until [GizaDatabase.scrubFreedPagesVerified] confirms WAL truncation. */
    val walScrubPending: Boolean = false,

    /** Monotonic counter bumped on each erasure commit so concurrent scrubs cannot clear a newer marker. */
    val walScrubGeneration: Long = 0L,

    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = createdAt,
    override val savedAt: Instant = createdAt,
) : mobi.giza.compose.database.model.traits.TimestampedEntity, mobi.giza.compose.database.model.traits.LocalStoreEntity {
    val isHeld: Boolean get() = state == StoredSecretState.HELD
}

/**
 * One holder of a stored secret: their participant id in the dealt key, and whether they
 * have checked their share.
 */
@Entity(
    primaryKeys = ["secretId", "participantId"],
    foreignKeys = [
        ForeignKey(
            entity = StoredSecret::class,
            parentColumns = ["id"],
            childColumns = ["secretId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("secretId")],
)
data class StoredSecretHolder(
    val secretId: HexKey,
    val participantId: Int,
    val memberPublicKey: HexKey,
    val hostPublicKey: HexKey,
    /** When their `ACK` arrived, with a proof by their share. */
    val ackedAt: Instant? = null,
    val declinedAt: Instant? = null,
    val declineReason: String? = null,
)

/** A request to open a stored secret for one holder (docs/group-stored-secrets.md, D9). */
@Entity(
    foreignKeys = [
        ForeignKey(
            entity = StoredSecret::class,
            parentColumns = ["id"],
            childColumns = ["secretId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("secretId")],
)
data class StoredSecretRecovery(
    @PrimaryKey
    val id: HexKey,
    val secretId: HexKey,
    val requesterPublicKey: HexKey,
    val requesterHostKey: HexKey,
    /** In the requester's own words. */
    val reason: String,
    val state: mobi.giza.compose.database.model.types.StoredSecretRecoveryState =
        mobi.giza.compose.database.model.types.StoredSecretRecoveryState.REQUESTED,
    val openedAt: Instant? = null,
    /** True after partial deletion until [GizaDatabase.scrubFreedPagesVerified] confirms WAL truncation. */
    val walScrubPending: Boolean = false,

    /** Monotonic counter bumped on each partial deletion so concurrent scrubs cannot clear a newer marker. */
    val walScrubGeneration: Long = 0L,
    val createdAt: Instant = Clock.System.now(),
    val updatedAt: Instant = createdAt,
)

/** One holder's answer to a request: a partial sent, or a no. */
@Entity(
    primaryKeys = ["requestId", "holderPublicKey"],
    foreignKeys = [
        ForeignKey(
            entity = StoredSecretRecovery::class,
            parentColumns = ["id"],
            childColumns = ["requestId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("requestId")],
)
data class StoredSecretRecoveryAnswer(
    val requestId: HexKey,
    val holderPublicKey: HexKey,
    val approved: Boolean,
    val reason: String? = null,
    val answeredAt: Instant = Clock.System.now(),
)
