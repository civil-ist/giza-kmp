package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.MarmotConvergenceWindow

@Dao
interface MarmotConvergenceWindowDao {
    @Query("SELECT * FROM MarmotConvergenceWindow WHERE chatRoomId = :chatRoomId")
    suspend fun forChatRoomId(chatRoomId: HexKey): MarmotConvergenceWindow?

    /** The library hands over the whole window each time it moves; it replaces the last one. */
    @Upsert
    suspend fun upsert(marmotConvergenceWindow: MarmotConvergenceWindow)

    @Query("DELETE FROM MarmotConvergenceWindow WHERE chatRoomId = :chatRoomId")
    suspend fun deleteForChatRoomId(chatRoomId: HexKey)
}
