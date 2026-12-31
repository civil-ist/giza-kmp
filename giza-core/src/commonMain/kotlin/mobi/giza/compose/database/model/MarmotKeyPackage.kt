package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import mobi.giza.compose.database.model.traits.BroadcastableEntity
import mobi.giza.compose.database.model.traits.LocalStoreEntity
import mobi.giza.compose.database.model.traits.SoftDeletableEntity
import mobi.giza.compose.database.model.traits.TimestampedEntity
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.MarmotProfile
import kotlin.time.Clock
import kotlin.time.Instant

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = Profile::class,
            parentColumns = ["publicKey"],
            childColumns = ["publicKey"],
            onDelete = ForeignKey.CASCADE,
        ),
    ]
)
data class MarmotKeyPackage(
    @PrimaryKey
    val id: HexKey,

    val publicKey: HexKey,

    val tlsEncodedMarmotKeyPackage: ByteArray,

    /**
     * [MarmotProfile.wireName] of the kind:30443 this came from, filled at ingest
     * from `KeyPackageEvent.isCurrentProfile()`; null for a row from before the
     * column, which is legacy. What lets a room pick a peer's package by profile
     * with a query rather than a decode -- see docs/marmot-v2.md, Phase 3.
     */
    val profile: String? = null,

    /**
     * The KeyPackage's MLS ciphersuite id, filled at ingest. Null for a row from before the
     * column: read it through [ciphersuiteOrDecoded], never as `0x0001`, because an MDK device
     * already published `0x0020` packages that such rows may hold
     * (docs/post-quantum-ciphersuites.md, Phase 0).
     */
    val ciphersuite: Int? = null,

    /**
     * The kind:30443's `d` tag: the publication slot. A device keeps `0x0001` in its primary
     * slot and each further suite in a slot derived from it, so this is what pairs them into
     * one logical device. Null for a row from before the column.
     */
    val dTag: String? = null,

    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = Clock.System.now(),
    override val savedAt: Instant = Clock.System.now(),
    override val deletedAt: Instant? = null,
    override val broadcastedAt: Instant? = null,
): TimestampedEntity, LocalStoreEntity, BroadcastableEntity, SoftDeletableEntity {
    val profileOrLegacy: MarmotProfile get() = MarmotProfile.fromWireName(profile)

    /** [ciphersuite], or the suite decoded from the bytes for a row from before the column; null when they do not decode. */
    fun ciphersuiteOrDecoded(): Int? =
        ciphersuite ?: runCatching { KeyPackageUtils.decodeKeyPackage(tlsEncodedMarmotKeyPackage).cipherSuite }.getOrNull()

    /** Whether this package is of [suite], or of no suite this device can read, which `addMember` refuses on its own. */
    fun fitsSuite(suite: Int): Boolean = ciphersuiteOrDecoded().let { it == null || it == suite }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as MarmotKeyPackage

        if (id != other.id) return false
        if (publicKey != other.publicKey) return false
        if (!tlsEncodedMarmotKeyPackage.contentEquals(other.tlsEncodedMarmotKeyPackage)) return false
        if (profile != other.profile) return false
        if (ciphersuite != other.ciphersuite) return false
        if (dTag != other.dTag) return false
        if (createdAt != other.createdAt) return false
        if (updatedAt != other.updatedAt) return false
        if (savedAt != other.savedAt) return false
        if (deletedAt != other.deletedAt) return false
        if (broadcastedAt != other.broadcastedAt) return false

        return true
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + publicKey.hashCode()
        result = 31 * result + tlsEncodedMarmotKeyPackage.contentHashCode()
        result = 31 * result + (profile?.hashCode() ?: 0)
        result = 31 * result + (ciphersuite ?: 0)
        result = 31 * result + (dTag?.hashCode() ?: 0)
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        result = 31 * result + savedAt.hashCode()
        result = 31 * result + (deletedAt?.hashCode() ?: 0)
        result = 31 * result + (broadcastedAt?.hashCode() ?: 0)
        return result
    }

}