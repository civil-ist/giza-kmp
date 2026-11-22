package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A confederation this device holds a part of, once its key ceremony has finished
 * (docs/confederation.md, Phase 12).
 *
 * Its descriptors are kept as upstream's canonical bytes -- roster, key state, certified genesis --
 * so nothing depends on the build that wrote them, with the `(configSeq, rpdHash, ksdHash)` triple
 * upstream says an application must persist to accept only a direct successor later. This
 * device's shares are kept only as their recovery packages: "a share has no canonical encoding".
 *
 * The id is the confederation's room id, derived from its key the way every keyed room's is (D10),
 * whether or not that room exists yet.
 */
@Entity(indices = [Index("proposalId")])
data class Confederation(
    @PrimaryKey
    val id: HexKey,
    /** The confederation's key X, x-only. */
    val publicKey: HexKey,
    val proposalId: HexKey,
    val ceremonyId: String,
    val name: String,
    val roster: String,
    val keyState: String,
    val genesis: String,
    val configSeq: Long,
    val rosterHash: HexKey,
    val keyStateHash: HexKey,
    /** This device's roles, by group: each one's recovery package. */
    val recoveryPackages: String,
    val createdAt: Instant = Clock.System.now(),
    /**
     * Whose MLS group this device holds as the confederation's room: its own, if it made it, or
     * the one whose welcome it joined. Null while it holds none. A welcome from someone earlier in
     * the order replaces it (docs/confederation-without-coordinator.md, D11).
     */
    val roomCreator: HexKey? = null,
)

/** A group that is part of a confederation, so a group's screen can find its confederations. */
@Entity(primaryKeys = ["confederationId", "groupPublicKey"], indices = [Index("groupPublicKey")])
data class ConfederationMember(
    val confederationId: HexKey,
    val groupPublicKey: HexKey,
)
