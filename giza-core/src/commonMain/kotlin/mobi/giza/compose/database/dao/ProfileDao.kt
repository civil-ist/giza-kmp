package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Upsert
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.model.Profile
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlin.time.Instant

@Dao
interface ProfileDao {
    @Query("SELECT * FROM Profile WHERE createdAt > :createdAt LIMIT :limit")
    suspend fun  getAllProfiles(limit: Int = 21, createdAt: Instant = GENESIS_AT): List<Profile>

    @Query("SELECT * FROM Profile WHERE publicKey NOT IN (:excludedPublicKeys) AND createdAt > :createdAt ORDER BY createdAt DESC LIMIT :limit")
    suspend fun  getAllProfilesExcludingOnesWithThesePublicKeys(
        excludedPublicKeys: Array<HexKey>,
        limit: Int = 200, createdAt: Instant = GENESIS_AT
    ): List<Profile>


    @Query("SELECT * FROM NostrEvent WHERE kind = 0 AND content LIKE '%' || :searchTerm || '%' ORDER BY createdAt DESC LIMIT :limit")
    suspend fun  filterProfiles(searchTerm: String, limit: Int = 50): List<mobi.giza.compose.database.model.intermdiate.LocalProfile>

    @Query("SELECT * FROM Profile WHERE publicKey = :publicKey")
    suspend fun getProfileByPublicKey(publicKey: String): Profile?

    @Query("SELECT * FROM Profile WHERE publicKey = :publicKey")
    fun observeProfileByPublicKey(publicKey: String): Flow<Profile?>

    @Query("SELECT * FROM Profile WHERE publicKey IN (:publicKeys)")
    suspend fun getProfileByPublicKeys(publicKeys: List<String>): List<Profile>

    @Query("SELECT * FROM Profile WHERE publicKey IN (:publicKeys)")
    fun observeProfilesByPublicKeys(publicKeys: List<String>): Flow<List<Profile>>

    @Query("SELECT * FROM NostrEvent WHERE kind = 0 AND pubKey = :publicKey")
    fun observeProfileWithFollowersByPublicKey(publicKey: String): Flow<mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowers?>

    @Query("SELECT * FROM NostrEvent WHERE kind = 0 AND pubKey = :publicKey")
    fun observeProfileWithFollowingByPublicKey(publicKey: String): Flow<mobi.giza.compose.database.model.intermdiate.LocalProfileWithFollowing?>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPlaceholderProfile(profile: Profile)

    @Query(
        "UPDATE Profile SET nostrEventId = :anchorEventId " +
            "WHERE publicKey = :publicKey AND createdAt = :genesisAt AND nostrEventId != :anchorEventId"
    )
    suspend fun reanchorPlaceholderProfile(publicKey: String, genesisAt: Instant, anchorEventId: String): Int

    @Upsert
    suspend fun upsert(profile: Profile)

}