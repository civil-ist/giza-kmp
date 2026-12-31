package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.model.MarmotKeyPackage
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow

@Dao
interface MarmotKeyPackageDao {
    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey ORDER BY createdAt DESC")
    suspend fun getMarmotKeyPackageForPublicKey(publicKey: HexKey): MarmotKeyPackage?

    /**
     * Observable counterpart. The chat gates used to read the key package once, before the
     * relay round-trip that fetches it could possibly have finished, and latch a terminal
     * error — so a peer whose key package arrived a second later stayed unreachable until
     * the screen was rebuilt.
     */
    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey ORDER BY createdAt DESC LIMIT 1")
    fun observeMarmotKeyPackageForPublicKey(publicKey: HexKey): Flow<MarmotKeyPackage?>

    /**
     * The newest package of one profile. A current-profile room can only add a
     * current-profile leaf, so it asks for that rather than for the newest of any --
     * which, while a peer publishes both, is deliberately the legacy one. Rows from
     * before the column have a null profile and are legacy, so they never answer for
     * "current". See docs/marmot-v2.md, Phase 3.
     */
    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey AND profile = :profile ORDER BY createdAt DESC")
    suspend fun getMarmotKeyPackageForPublicKeyAndProfile(publicKey: HexKey, profile: String): MarmotKeyPackage?

    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey AND profile = :profile ORDER BY createdAt DESC LIMIT 1")
    fun observeMarmotKeyPackageForPublicKeyAndProfile(publicKey: HexKey, profile: String): Flow<MarmotKeyPackage?>

    /**
     * The newest packages of one profile, newest first, for a caller that picks among them by
     * suite: an MDK device publishes a `0x0001` and a `0x0020` package into two slots, and the
     * newer of the two is whichever its startup jitter published last
     * (docs/post-quantum-ciphersuites.md, Phase 0).
     */
    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey AND profile = :profile ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getRecentMarmotKeyPackagesForPublicKeyAndProfile(publicKey: HexKey, profile: String, limit: Int): List<MarmotKeyPackage>

    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey AND profile = :profile ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecentMarmotKeyPackagesForPublicKeyAndProfile(publicKey: HexKey, profile: String, limit: Int): Flow<List<MarmotKeyPackage>>

    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getRecentMarmotKeyPackagesForPublicKey(publicKey: HexKey, limit: Int): List<MarmotKeyPackage>

    @Query("SELECT * FROM MarmotKeyPackage WHERE publicKey = :publicKey ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecentMarmotKeyPackagesForPublicKey(publicKey: HexKey, limit: Int): Flow<List<MarmotKeyPackage>>

    @Query("SELECT * FROM MarmotKeyPackage WHERE id = :id ORDER BY createdAt DESC")
    suspend fun getMarmotKeyPackageById(id: HexKey): MarmotKeyPackage?

    @Query("SELECT * FROM MarmotKeyPackage WHERE id = :id AND publicKey = :publicKey AND profile = :profile LIMIT 1")
    fun observeMarmotKeyPackageByIdAndProfile(id: HexKey, publicKey: HexKey, profile: String): Flow<MarmotKeyPackage?>

    @Query("SELECT * FROM MarmotKeyPackage WHERE id = :id AND publicKey = :publicKey LIMIT 1")
    fun observeMarmotKeyPackageById(id: HexKey, publicKey: HexKey): Flow<MarmotKeyPackage?>

    @Query("SELECT DISTINCT publicKey FROM MarmotKeyPackage WHERE profile = :profile")
    suspend fun getPublicKeysWithKeyPackageForProfile(profile: String): List<HexKey>

    @Query("SELECT DISTINCT publicKey FROM MarmotKeyPackage")
    suspend fun getPublicKeysWithKeyPackage(): List<HexKey>

    /**
     * How many key packages this device holds, as a signal that one arrived.
     * `CeremonyFollowThrough` watches it to retry a room that was blocked on a
     * member's missing package; it reads the packages themselves when it does.
     */
    @Query("SELECT COUNT(*) FROM MarmotKeyPackage")
    fun observeCount(): Flow<Int>

    @Upsert
    suspend fun upsert(marmotKeyPackage: MarmotKeyPackage)
}