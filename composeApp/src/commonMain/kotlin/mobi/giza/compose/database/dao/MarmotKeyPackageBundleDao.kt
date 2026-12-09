package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow

@Dao
interface MarmotKeyPackageBundleDao {
    /**
     * Every bundle still publishable for [publicKey], any profile. A list rather than
     * the first row, because there is one active bundle per profile and the notary
     * republishes whichever profile has none.
     */
    @Query("SELECT * FROM MarmotKeyPackageBundle WHERE publicKey = :publicKey AND consumed = false AND rotated = false ORDER BY createdAt DESC")
    fun observeActiveMarmotKeyPackageBundles(publicKey: String): Flow<List<MarmotKeyPackageBundle>>

    @Query("SELECT * FROM MarmotKeyPackageBundle WHERE publicKey = :publicKey ORDER BY createdAt DESC")
    fun observeAllMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>>

    @Query("SELECT * FROM MarmotKeyPackageBundle WHERE publicKey = :publicKey ORDER BY createdAt DESC")
    suspend fun getAllMarmotKeyPackageBundles(publicKey: HexKey): List<MarmotKeyPackageBundle>

    @Query("SELECT * FROM MarmotKeyPackageBundle WHERE id = :id ORDER BY createdAt DESC")
    suspend fun getMarmotKeyPackageBundleById(id: String): MarmotKeyPackageBundle?

    /**
     * Marks older unrotated bundles in the same NIP-01 addressable [dTag] slot as rotated
     * when [keepId] replaces them on relays.
     */
    @Query(
        """
        UPDATE MarmotKeyPackageBundle
        SET rotated = 1
        WHERE publicKey = :publicKey
          AND dTag = :dTag
          AND id != :keepId
          AND rotated = 0
        """
    )
    suspend fun retireBundlesInSlot(publicKey: HexKey, dTag: String, keepId: HexKey): Int

    /**
     * Self-heals existing rows where a newer bundle in the same `(publicKey, dTag)` slot
     * has already superseded an older unrotated bundle on relays.
     */
    @Query(
        """
        UPDATE MarmotKeyPackageBundle
        SET rotated = 1
        WHERE publicKey = :publicKey
          AND rotated = 0
          AND dTag IS NOT NULL
          AND EXISTS (
              SELECT 1 FROM MarmotKeyPackageBundle newer
              WHERE newer.publicKey = MarmotKeyPackageBundle.publicKey
                AND newer.dTag = MarmotKeyPackageBundle.dTag
                AND (
                    newer.createdAt > MarmotKeyPackageBundle.createdAt
                    OR (newer.createdAt = MarmotKeyPackageBundle.createdAt AND newer.id < MarmotKeyPackageBundle.id)
                )
          )
        """
    )
    suspend fun retireSupersededBundles(publicKey: HexKey): Int

    @Upsert
    suspend fun upsert(marmotKeyPackageBundle: MarmotKeyPackageBundle)
}