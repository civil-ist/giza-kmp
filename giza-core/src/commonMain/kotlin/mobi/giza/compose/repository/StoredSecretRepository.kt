package mobi.giza.compose.repository

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.StoredSecretRecoveryAnswer
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.nostr.storedsecret.StoredSecretDeal
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/** The secrets stored with a group, for the screens that show them (docs/group-stored-secrets.md). */
interface StoredSecretRepository {
    fun observeSecrets(chatRoomId: String): Flow<List<StoredSecret>>
    fun observeSecret(secretId: String): Flow<StoredSecret?>
    fun observeHolders(secretId: String): Flow<List<StoredSecretHolder>>
    fun observeRecoveries(secretId: String): Flow<List<StoredSecretRecovery>>
    fun observeAnswers(secretId: String): Flow<List<StoredSecretRecoveryAnswer>>
    fun observeSigned(secretId: String): Flow<List<GroupSignedEvent>>

    /** Whether this device can store a secret with the room: the feature, a key, a share of it. */
    suspend fun canStore(chatRoomId: String): Boolean

    /** Who would hold a secret stored now, and how many it takes, or null when nothing can be. */
    suspend fun holdersNow(chatRoomId: String): Pair<List<StoredSecretDeal.Holder>, Int>?

    /** Deals [secret]. A failure is the reason, in words; success the stored row. */
    suspend fun store(localChatRoom: LocalChatRoom, type: StoredSecretType, label: String, secret: String): Result<StoredSecret>

    suspend fun requestRecovery(localChatRoom: LocalChatRoom, secretId: String, reason: String): Result<StoredSecretRecovery>
    suspend fun approveRecovery(localChatRoom: LocalChatRoom, requestId: String): Result<Unit>
    suspend fun declineRecovery(localChatRoom: LocalChatRoom, requestId: String): Result<Unit>
    suspend fun isAwaitingAnswer(recovery: StoredSecretRecovery): Boolean

    /** Asks the group to stop holding [secretId]. Success is the signing session's id. */
    suspend fun retire(localChatRoom: LocalChatRoom, secretId: String): Result<String>

    /**
     * The plaintext, recomputed once and never stored: what opened it is deleted as it is read,
     * so seeing it again takes a new request. Null until `t` holders have answered, and after.
     */
    suspend fun reveal(requestId: String): String?

    /** Forgets this device's OPENED recovery and every partial that could open it again. */
    suspend fun forget(requestId: String)

    /** Forgets every locally requested/opened recovery for [secretId] directly from persistent storage. */
    suspend fun forgetForSecret(secretId: String)

    val activeUserPublicKey: HexKey?

    companion object {
        val NO_OP: StoredSecretRepository = object : StoredSecretRepository {
            override fun observeSecrets(chatRoomId: String): Flow<List<StoredSecret>> = flowOf(emptyList())
            override fun observeSecret(secretId: String): Flow<StoredSecret?> = flowOf(null)
            override fun observeHolders(secretId: String): Flow<List<StoredSecretHolder>> = flowOf(emptyList())
            override fun observeRecoveries(secretId: String): Flow<List<StoredSecretRecovery>> = flowOf(emptyList())
            override fun observeAnswers(secretId: String): Flow<List<StoredSecretRecoveryAnswer>> = flowOf(emptyList())
            override fun observeSigned(secretId: String): Flow<List<GroupSignedEvent>> = flowOf(emptyList())
            override suspend fun canStore(chatRoomId: String): Boolean = false
            override suspend fun holdersNow(chatRoomId: String): Pair<List<StoredSecretDeal.Holder>, Int>? = null
            override suspend fun store(localChatRoom: LocalChatRoom, type: StoredSecretType, label: String, secret: String): Result<StoredSecret> =
                Result.failure(IllegalStateException("Nothing can be stored here"))
            override suspend fun requestRecovery(localChatRoom: LocalChatRoom, secretId: String, reason: String): Result<StoredSecretRecovery> =
                Result.failure(IllegalStateException("Nothing can be recovered here"))
            override suspend fun approveRecovery(localChatRoom: LocalChatRoom, requestId: String): Result<Unit> = Result.success(Unit)
            override suspend fun declineRecovery(localChatRoom: LocalChatRoom, requestId: String): Result<Unit> = Result.success(Unit)
            override suspend fun isAwaitingAnswer(recovery: StoredSecretRecovery): Boolean = false
            override suspend fun retire(localChatRoom: LocalChatRoom, secretId: String): Result<String> =
                Result.failure(IllegalStateException("Nothing can be retired here"))
            override suspend fun reveal(requestId: String): String? = null
            override suspend fun forget(requestId: String) = Unit
            override suspend fun forgetForSecret(secretId: String) = Unit
            override val activeUserPublicKey: HexKey? = null
        }
    }
}
