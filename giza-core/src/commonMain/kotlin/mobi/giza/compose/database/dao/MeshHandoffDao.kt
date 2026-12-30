package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.MeshHandoff
import kotlin.time.Instant

@Dao
interface MeshHandoffDao {
    /** A row already there for the same event and addressee stays as it is. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(handoffs: List<MeshHandoff>)

    /**
     * What is still owed to [recipientPublicKey] and has not expired, oldest first, leaving out what
     * was handed to a session since [resendAfter]: those wait anyway, and in the window they would
     * hide newer rows behind them.
     */
    @Query(
        "SELECT * FROM MeshHandoff WHERE recipientPublicKey = :recipientPublicKey AND state != 'delivered' " +
            "AND expiresAt > :now AND NOT (state = 'sent' AND lastAttemptAt IS NOT NULL AND lastAttemptAt > :resendAfter) " +
            "ORDER BY createdAt ASC LIMIT :limit"
    )
    suspend fun owedTo(recipientPublicKey: HexKey, now: Instant, resendAfter: Instant, limit: Int = 64): List<MeshHandoff>

    /** Everything still owed to anyone, oldest first: the gateway's candidates (D10). */
    @Query("SELECT * FROM MeshHandoff WHERE state != 'delivered' AND expiresAt > :now ORDER BY createdAt ASC LIMIT :limit")
    suspend fun allOwed(now: Instant, limit: Int = 64): List<MeshHandoff>

    /** Every addressee something is still owed to, so the dispatcher knows whom to look for. */
    @Query("SELECT DISTINCT recipientPublicKey FROM MeshHandoff WHERE state != 'delivered' AND expiresAt > :now")
    fun observeOwedRecipients(now: Instant): Flow<List<HexKey>>

    @Query(
        "UPDATE MeshHandoff SET state = 'sent', attempts = attempts + 1, lastAttemptAt = :at " +
            "WHERE nostrEventId = :nostrEventId AND recipientPublicKey = :recipientPublicKey AND state != 'delivered'"
    )
    suspend fun markSent(nostrEventId: HexKey, recipientPublicKey: HexKey, at: Instant): Int

    /** Returns the number of rows changed: zero when it was not owed to them, or already delivered. */
    @Query(
        "UPDATE MeshHandoff SET state = 'delivered', deliveredAt = :at, deliveredBy = :peerId " +
            "WHERE nostrEventId = :nostrEventId AND recipientPublicKey = :recipientPublicKey AND state != 'delivered'"
    )
    suspend fun markDelivered(nostrEventId: HexKey, recipientPublicKey: HexKey, peerId: String, at: Instant): Int

    @Query("SELECT * FROM MeshHandoff WHERE nostrEventId = :nostrEventId AND recipientPublicKey = :recipientPublicKey")
    suspend fun get(nostrEventId: HexKey, recipientPublicKey: HexKey): MeshHandoff?

    @Query("SELECT * FROM MeshHandoff WHERE chatMessageId = :chatMessageId")
    suspend fun forChatMessage(chatMessageId: Long): List<MeshHandoff>

    /** A handoff that can never travel, such as one too large for any peer to take. */
    @Query("DELETE FROM MeshHandoff WHERE nostrEventId = :nostrEventId AND recipientPublicKey = :recipientPublicKey")
    suspend fun delete(nostrEventId: HexKey, recipientPublicKey: HexKey): Int

    /** The sweeper's: what can no longer be delivered goes. */
    @Query("DELETE FROM MeshHandoff WHERE expiresAt <= :now")
    suspend fun deleteExpired(now: Instant): Int

    /** Turning the mesh off, or the privacy teardown. */
    @Query("DELETE FROM MeshHandoff")
    suspend fun deleteAll()
}
