package mobi.giza.compose.database.model

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * One device's part in a confederation's key ceremony (docs/confederation.md, Phase 11), made when
 * its owner joins (docs/confederation-without-coordinator.md, D8).
 *
 * Inputs, never protocol state, as `DkgSession` keeps them: every step of the DKG is a pure
 * function of what is stored here and in [ConfederationCeremonyMessage], so a device that dies
 * between rounds recomputes the step on the next message. The stage is a label for screens; what
 * runs next is decided by which messages exist.
 *
 * What upstream's storage contract (docs/confederation-upstream.md) says to keep, and when to let
 * go of it, is followed column by column: the dealer seeds are erased once this device's dealings
 * are stored, and the key state is written before the acknowledgment that promises it is kept.
 */
@Entity(indices = [Index("proposalId")])
data class ConfederationCeremony(
    @PrimaryKey
    val id: String,
    // No room: the rounds travel through the groups' own rooms and inboxes
    // (docs/confederation-dkg-inboxes.md, Phase 5), so nothing about a ceremony hangs off one.
    val proposalId: HexKey,
    val userPublicKey: HexKey,
    /**
     * What the ceremony is built from on this device: the proposal and every acceptance, as its
     * inboxes opened them (`ConfederationRitualEvents.Basis`). The roster's plan is rebuilt from it
     * on every step. Nobody sent it: there is no coordinator (docs/confederation-without-coordinator.md, D8).
     */
    val basisJson: String,
    /** Which try at this roster it is: a failed or abandoned one is tried again as the next (D10). */
    @ColumnInfo(defaultValue = "1")
    val attempt: Int = 1,
    /** The roster's attestation, as this device built it: what every 30381 has to match (D3). */
    val attestationRef: HexKey? = null,
    /** This person's part of the session seed, sent in its 30381 (D9). Fresh per attempt. */
    val seedContribution: HexKey? = null,
    val stage: ConfederationCeremonyStage = ConfederationCeremonyStage.WAITING_TO_JOIN,
    /** When this device's owner joined: the only thing they are asked. */
    val approvedAt: Instant? = null,
    /** Per role, by group: fresh, single use, erased once the dealings are stored. */
    val dealerSeeds: String? = null,
    /** Per role, by group: the randomness each recovery package is issued with. */
    val recoveryNonces: String? = null,
    /** This device's own derivation of the key state, kept before it acknowledges. */
    val keyState: String? = null,
    val transitionHash: HexKey? = null,
    /** The certified genesis transition, assembled here from everybody's evidence. */
    val genesis: String? = null,
    /** Per role, by group: the 269-byte recovery package the share is kept as. */
    val recoveryPackages: String? = null,
    /** The confederation's key X, x-only, once it exists. */
    val confederationPublicKey: HexKey? = null,
    val failureReason: String? = null,
    val culprit: HexKey? = null,
    val createdAt: Instant = Clock.System.now(),
    val updatedAt: Instant = createdAt,
) {
    val isRunning: Boolean
        get() = stage != ConfederationCeremonyStage.COMPLETE && stage != ConfederationCeremonyStage.FAILED

    override fun toString(): String =
        "ConfederationCeremony(id=${id.take(8)}…, proposal=${proposalId.take(8)}…, attempt=$attempt, stage=$stage, secrets=<secret>)"
}

/** Where a ceremony has got to, as a label. */
enum class ConfederationCeremonyStage {
    WAITING_TO_JOIN,
    COLLECTING_HOST_KEYS,
    DEALING,
    AUTHORIZING,
    ACKNOWLEDGING,
    COMPLETE,
    FAILED,
}

/** One message a ceremony has received or sent, written once per sender and kind. */
@Entity(
    primaryKeys = ["sessionId", "senderPublicKey", "kind"],
    foreignKeys = [
        ForeignKey(entity = ConfederationCeremony::class, parentColumns = ["id"], childColumns = ["sessionId"], onDelete = ForeignKey.CASCADE)
    ],
)
data class ConfederationCeremonyMessage(
    val sessionId: String,
    val senderPublicKey: HexKey,
    val kind: Kind,
    val payload: String,
    val receivedAt: Instant = Clock.System.now(),
)
