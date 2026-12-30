package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.CallPreferences

/**
 * Each setting is written by a column of its own, so two saves in flight cannot undo each other:
 * a whole-row read-copy-write would let a slow server save put back the "who can call" it read
 * before the person chose nobody.
 */
@Dao
interface CallPreferencesDao {
    @Query("SELECT * FROM CallPreferences WHERE userPublicKey = :userPublicKey")
    fun observe(userPublicKey: HexKey): Flow<CallPreferences?>

    @Query("SELECT * FROM CallPreferences WHERE userPublicKey = :userPublicKey")
    suspend fun get(userPublicKey: HexKey): CallPreferences?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDefaults(preferences: CallPreferences)

    @Query("UPDATE CallPreferences SET whoCanCall = :who WHERE userPublicKey = :userPublicKey")
    suspend fun updateWhoCanCall(userPublicKey: HexKey, who: String)

    @Query(
        "UPDATE CallPreferences SET stunServer = :stun, turnServer = :turn, turnUsername = :turnUsername, " +
            "turnCredential = :turnCredential WHERE userPublicKey = :userPublicKey",
    )
    suspend fun updateServers(userPublicKey: HexKey, stun: String?, turn: String?, turnUsername: String?, turnCredential: String?)

    @Query("UPDATE CallPreferences SET ringForGroupCalls = :ring WHERE userPublicKey = :userPublicKey")
    suspend fun updateRingForGroupCalls(userPublicKey: HexKey, ring: Boolean)

    @Query("UPDATE CallPreferences SET groupNoticeSeen = 1 WHERE userPublicKey = :userPublicKey")
    suspend fun updateGroupNoticeSeen(userPublicKey: HexKey)

    @Transaction
    suspend fun setGroupNoticeSeen(userPublicKey: HexKey) {
        insertDefaults(CallPreferences(userPublicKey))
        updateGroupNoticeSeen(userPublicKey)
    }

    @Transaction
    suspend fun setRingForGroupCalls(userPublicKey: HexKey, ring: Boolean) {
        insertDefaults(CallPreferences(userPublicKey))
        updateRingForGroupCalls(userPublicKey, ring)
    }

    @Transaction
    suspend fun setWhoCanCall(userPublicKey: HexKey, who: String) {
        insertDefaults(CallPreferences(userPublicKey))
        updateWhoCanCall(userPublicKey, who)
    }

    @Transaction
    suspend fun setServers(userPublicKey: HexKey, stun: String?, turn: String?, turnUsername: String?, turnCredential: String?) {
        insertDefaults(CallPreferences(userPublicKey))
        updateServers(userPublicKey, stun, turn, turnUsername, turnCredential)
    }
}
