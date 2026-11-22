package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * One attempt by a confederation to sign one event (docs/confederation.md, Phase 14).
 *
 * Unlike a FROST signing session, an attempt cannot outlive a restart once its nonces are out:
 * upstream's signer state lives in memory only and must never be persisted, because a restored
 * nonce can reveal the share. So this row holds what the attempt is about and what this device has
 * said, and a device that comes back to an attempt it was signing in ends it, out loud; the
 * proposer starts a new one under a new session id.
 *
 * Hangs off the confederation's record, not a room (docs/confederation-room-removal.md, D8): only a
 * device that holds the record signs, so every attempt has one to hang from.
 */
@Entity(
    foreignKeys = [
        ForeignKey(entity = Confederation::class, parentColumns = ["id"], childColumns = ["confederationId"], onDelete = ForeignKey.CASCADE)
    ],
    indices = [Index("confederationId")],
)
data class ConfederationSigningAttempt(
    /** The signing session id, 32 bytes of hex: hashed into D_sign. */
    @PrimaryKey
    val id: String,
    /** The confederation: its id, which is also the npub it signs as. */
    val confederationId: HexKey,
    val proposerPublicKey: HexKey,
    val userPublicKey: HexKey,
    /** The unsigned event, authored by the room, with its id. */
    val eventJson: String,
    val stage: ConfederationSigningStage = ConfederationSigningStage.AWAITING_APPROVAL,
    val approvedAt: Instant? = null,
    val declinedAt: Instant? = null,
    /** The event, signed, once it is. */
    val signedEventJson: String? = null,
    val failureReason: String? = null,
    val createdAt: Instant = Clock.System.now(),
    val updatedAt: Instant = createdAt,
) {
    val isRunning: Boolean
        get() = stage != ConfederationSigningStage.COMPLETE && stage != ConfederationSigningStage.FAILED
}

enum class ConfederationSigningStage {
    AWAITING_APPROVAL,
    SELECTING,
    NONCES,
    CONFIRMING,
    SIGNING,
    COMPLETE,
    FAILED,
}

@Entity(
    primaryKeys = ["attemptId", "senderPublicKey", "kind"],
    foreignKeys = [
        ForeignKey(entity = ConfederationSigningAttempt::class, parentColumns = ["id"], childColumns = ["attemptId"], onDelete = ForeignKey.CASCADE)
    ],
)
data class ConfederationSigningMessage(
    val attemptId: String,
    val senderPublicKey: HexKey,
    val kind: Kind,
    val payload: String,
    val receivedAt: Instant = Clock.System.now(),
)

/**
 * A signing message this device has heard for a confederation, by whatever path it came
 * (docs/confederation-room-removal.md, Phase 1): what an attempt is rebuilt from when its proposal
 * arrives after some of its rounds, as messages come through several rooms and inboxes rather than
 * one. Kept until its attempt ends, or for the signing floor when this device holds no attempt for
 * it, by [mobi.giza.compose.managers.DisappearingMessageSweeper].
 *
 * No foreign key: a round can arrive before the attempt it belongs to.
 */
@Entity(indices = [Index("confederationId"), Index("sessionId"), Index("heardAt")])
data class ConfederationSigningHeard(
    /** The message's own id. */
    @PrimaryKey
    val id: HexKey,
    val confederationId: HexKey,
    /** The attempt it belongs to; null for one that names none, which nothing replays. */
    val sessionId: String?,
    val kind: Kind,
    val pubKey: HexKey,
    val eventJson: String,
    val heardAt: Instant = Clock.System.now(),
)
