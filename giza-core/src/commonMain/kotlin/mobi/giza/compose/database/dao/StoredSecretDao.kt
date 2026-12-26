package mobi.giza.compose.database.dao

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Upsert
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.StoredSecretRecoveryAnswer
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState

/** The secrets stored with a group, as this device holds them (docs/group-stored-secrets.md). */
@Dao
interface StoredSecretDao {
    @Upsert
    suspend fun upsert(secret: StoredSecret)

    @Query("SELECT * FROM StoredSecret WHERE id = :id")
    suspend fun getById(id: String): StoredSecret?

    @Query("SELECT * FROM StoredSecret WHERE id = :id")
    fun observeById(id: String): Flow<StoredSecret?>

    @Query("SELECT * FROM StoredSecret WHERE chatRoomId = :chatRoomId ORDER BY createdAt DESC")
    suspend fun getForChatRoom(chatRoomId: String): List<StoredSecret>

    @Query("SELECT * FROM StoredSecret WHERE chatRoomId = :chatRoomId ORDER BY createdAt DESC")
    fun observeForChatRoom(chatRoomId: String): Flow<List<StoredSecret>>

    /** Every secret on this device for [userPublicKey], for the resume sweep. */
    @Query("SELECT * FROM StoredSecret WHERE userPublicKey = :userPublicKey ORDER BY createdAt ASC")
    suspend fun getForUser(userPublicKey: String): List<StoredSecret>

    @Upsert
    suspend fun upsertHolders(holders: List<StoredSecretHolder>)

    @Query("SELECT * FROM StoredSecretHolder WHERE secretId = :secretId ORDER BY participantId ASC")
    suspend fun getHolders(secretId: String): List<StoredSecretHolder>

    @Query("SELECT * FROM StoredSecretHolder WHERE secretId = :secretId ORDER BY participantId ASC")
    fun observeHolders(secretId: String): Flow<List<StoredSecretHolder>>

    @Upsert
    suspend fun upsert(recovery: StoredSecretRecovery)

    @Query("SELECT * FROM StoredSecretRecovery WHERE id = :id")
    suspend fun getRecovery(id: String): StoredSecretRecovery?

    @Query("SELECT * FROM StoredSecretRecovery WHERE secretId = :secretId ORDER BY createdAt DESC")
    suspend fun getRecoveries(secretId: String): List<StoredSecretRecovery>

    @Query("SELECT * FROM StoredSecretRecovery WHERE secretId = :secretId ORDER BY createdAt DESC")
    fun observeRecoveries(secretId: String): Flow<List<StoredSecretRecovery>>

    @Upsert
    suspend fun upsert(answer: StoredSecretRecoveryAnswer)

    @Query("SELECT * FROM StoredSecretRecoveryAnswer WHERE requestId = :requestId ORDER BY answeredAt ASC")
    suspend fun getAnswers(requestId: String): List<StoredSecretRecoveryAnswer>

    @Query(
        "SELECT a.* FROM StoredSecretRecoveryAnswer a JOIN StoredSecretRecovery r ON a.requestId = r.id " +
            "WHERE r.secretId = :secretId ORDER BY a.answeredAt ASC"
    )
    fun observeAnswersForSecret(secretId: String): Flow<List<StoredSecretRecoveryAnswer>>

    @Query(
        "UPDATE StoredSecret SET walScrubPending = 0 " +
            "WHERE id = :id AND walScrubPending = 1 AND walScrubGeneration = :expectedGeneration"
    )
    suspend fun clearWalScrubPendingIfGeneration(id: String, expectedGeneration: Long): Int

    @Query(
        "UPDATE StoredSecretRecovery SET walScrubPending = 0 " +
            "WHERE id = :id AND walScrubPending = 1 AND walScrubGeneration = :expectedGeneration"
    )
    suspend fun clearRecoveryWalScrubPendingIfGeneration(id: String, expectedGeneration: Long): Int

    @Query(
        "UPDATE StoredSecretRecovery SET walScrubGeneration = walScrubGeneration + 1 " +
            "WHERE id = :id AND walScrubPending = 1"
    )
    suspend fun bumpPendingRecoveryWalScrubGeneration(id: String): Int

    @Query(
        "UPDATE StoredSecret SET state = :awaitingRecordState, updatedAt = :now, savedAt = :now " +
            "WHERE id = :id AND state = :dealingState"
    )
    suspend fun markAwaitingRecordIfDealing(
        id: String,
        now: Instant,
        awaitingRecordState: StoredSecretState = StoredSecretState.AWAITING_RECORD,
        dealingState: StoredSecretState = StoredSecretState.DEALING,
    ): Int

    @Query(
        "UPDATE StoredSecret SET recordSessionId = :sessionId, updatedAt = :now, savedAt = :now " +
            "WHERE id = :id AND recordSessionId IS NULL AND state IN (:dealingState, :awaitingRecordState)"
    )
    suspend fun setRecordSessionIfUnset(
        id: String,
        sessionId: String,
        now: Instant,
        dealingState: StoredSecretState = StoredSecretState.DEALING,
        awaitingRecordState: StoredSecretState = StoredSecretState.AWAITING_RECORD,
    ): Int

    @Query(
        "UPDATE StoredSecret SET state = :heldState, recordSessionId = COALESCE(recordSessionId, :sessionId), " +
            "updatedAt = :now, savedAt = :now " +
            "WHERE id = :id AND dealHash = :dealHash AND state IN (:dealingState, :awaitingRecordState)"
    )
    suspend fun markHeldIfDealing(
        id: String,
        dealHash: String,
        sessionId: String,
        now: Instant,
        heldState: StoredSecretState = StoredSecretState.HELD,
        dealingState: StoredSecretState = StoredSecretState.DEALING,
        awaitingRecordState: StoredSecretState = StoredSecretState.AWAITING_RECORD,
    ): Int

    @Query(
        "UPDATE StoredSecretRecovery SET state = :openedState, openedAt = :now, updatedAt = :now " +
            "WHERE id = :id AND state = :requestedState"
    )
    suspend fun markRecoveryOpenedIfRequested(
        id: String,
        now: Instant,
        openedState: StoredSecretRecoveryState = StoredSecretRecoveryState.OPENED,
        requestedState: StoredSecretRecoveryState = StoredSecretRecoveryState.REQUESTED,
    ): Int

    @Query(
        "UPDATE StoredSecretRecovery SET state = :closedState, walScrubPending = 1, " +
            "walScrubGeneration = walScrubGeneration + 1, updatedAt = :now " +
            "WHERE id = :id AND requesterPublicKey = :requesterPublicKey AND state IN (:requestedState, :openedState)"
    )
    suspend fun closeRecoveryForRevealIfRevealable(
        id: String,
        requesterPublicKey: String,
        now: Instant,
        closedState: StoredSecretRecoveryState = StoredSecretRecoveryState.CLOSED,
        requestedState: StoredSecretRecoveryState = StoredSecretRecoveryState.REQUESTED,
        openedState: StoredSecretRecoveryState = StoredSecretRecoveryState.OPENED,
    ): Int

    @Query(
        "UPDATE StoredSecretRecovery SET state = :declinedState, updatedAt = :now " +
            "WHERE id = :id AND state = :requestedState"
    )
    suspend fun markRecoveryDeclinedIfRequested(
        id: String,
        now: Instant,
        declinedState: StoredSecretRecoveryState = StoredSecretRecoveryState.DECLINED,
        requestedState: StoredSecretRecoveryState = StoredSecretRecoveryState.REQUESTED,
    ): Int

    @Query(
        "UPDATE StoredSecretRecovery SET state = :closedState, updatedAt = :now " +
            "WHERE secretId = :secretId AND state NOT IN (:closedState, :declinedState)"
    )
    suspend fun closeOpenRecoveriesForSecret(
        secretId: String,
        now: Instant,
        closedState: StoredSecretRecoveryState = StoredSecretRecoveryState.CLOSED,
        declinedState: StoredSecretRecoveryState = StoredSecretRecoveryState.DECLINED,
    ): Int
}
