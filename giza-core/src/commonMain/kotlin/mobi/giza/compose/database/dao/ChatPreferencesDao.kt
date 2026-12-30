package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.ChatPreferences

@Dao
interface ChatPreferencesDao {
    @Query("SELECT * FROM ChatPreferences WHERE userPublicKey = :userPublicKey")
    fun observe(userPublicKey: HexKey): Flow<ChatPreferences?>

    @Query("SELECT * FROM ChatPreferences WHERE userPublicKey = :userPublicKey")
    suspend fun get(userPublicKey: HexKey): ChatPreferences?

    @Upsert
    suspend fun upsert(preferences: ChatPreferences)

    @Query(
        """
        INSERT INTO ChatPreferences (userPublicKey, generateLinkPreviews, linkPreviewNoticeAnswered)
        VALUES (:userPublicKey, :on, 0)
        ON CONFLICT(userPublicKey) DO UPDATE SET generateLinkPreviews = :on
        """
    )
    suspend fun setGenerate(userPublicKey: HexKey, on: Boolean)

    @Query(
        """
        INSERT INTO ChatPreferences (userPublicKey, generateLinkPreviews, linkPreviewNoticeAnswered)
        VALUES (:userPublicKey, CASE WHEN :turnOff THEN 0 ELSE 1 END, 1)
        ON CONFLICT(userPublicKey) DO UPDATE SET
            linkPreviewNoticeAnswered = 1,
            generateLinkPreviews = CASE WHEN :turnOff THEN 0 ELSE generateLinkPreviews END
        """
    )
    suspend fun answerNotice(userPublicKey: HexKey, turnOff: Boolean)

    @Query(
        """
        INSERT INTO ChatPreferences (userPublicKey, generateLinkPreviews, linkPreviewNoticeAnswered, voicePlaybackSpeed)
        VALUES (:userPublicKey, 1, 0, :speed)
        ON CONFLICT(userPublicKey) DO UPDATE SET voicePlaybackSpeed = :speed
        """
    )
    suspend fun setVoicePlaybackSpeed(userPublicKey: HexKey, speed: Float)
}
