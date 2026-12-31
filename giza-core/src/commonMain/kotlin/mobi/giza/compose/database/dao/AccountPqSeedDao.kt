package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.AccountPqSeed

@Dao
interface AccountPqSeedDao {
    @Query("SELECT * FROM AccountPqSeed WHERE publicKey = :publicKey LIMIT 1")
    suspend fun get(publicKey: HexKey): AccountPqSeed?

    @Upsert
    suspend fun upsert(row: AccountPqSeed)

    @Query("DELETE FROM AccountPqSeed WHERE publicKey = :publicKey")
    suspend fun delete(publicKey: HexKey)
}
