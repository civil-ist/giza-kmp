package mobi.giza.compose.database.repository

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretHolder
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.StoredSecretRecoveryAnswer
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.ShareGenerations
import mobi.giza.compose.managers.StoredSecretManager
import mobi.giza.compose.managers.StoredSecretRecoveryManager
import mobi.giza.compose.nostr.storedsecret.StoredSecretDeal
import mobi.giza.compose.nostr.storedsecret.StoredSecretType
import mobi.giza.compose.repository.StoredSecretRepository

class DatabaseStoredSecretRepository(
    private val database: GizaDatabase,
    private val activeIdentity: StateFlow<Identity?>,
) : StoredSecretRepository {
    override val activeUserPublicKey: HexKey? get() = activeIdentity.value?.nostrPublicKey

    private fun signer(): Pair<HexKey, ByteArray> {
        val identity = activeIdentity.value ?: throw IllegalStateException("No identity is open")
        val seed = identity.hostKeySeed ?: throw IllegalStateException("This identity can't hold a share")
        return identity.nostrPublicKey to seed
    }

    override fun observeSecrets(chatRoomId: String): Flow<List<StoredSecret>> = database.storedSecretDao().observeForChatRoom(chatRoomId)
    override fun observeSecret(secretId: String): Flow<StoredSecret?> = database.storedSecretDao().observeById(secretId)
    override fun observeHolders(secretId: String): Flow<List<StoredSecretHolder>> = database.storedSecretDao().observeHolders(secretId)
    override fun observeRecoveries(secretId: String): Flow<List<StoredSecretRecovery>> = database.storedSecretDao().observeRecoveries(secretId)
    override fun observeAnswers(secretId: String): Flow<List<StoredSecretRecoveryAnswer>> = database.storedSecretDao().observeAnswersForSecret(secretId)
    override fun observeSigned(secretId: String): Flow<List<GroupSignedEvent>> = database.groupSignedEventDao().observeBySignerKeyId(secretId)

    override suspend fun canStore(chatRoomId: String): Boolean = holdersNow(chatRoomId) != null

    override suspend fun holdersNow(chatRoomId: String): Pair<List<StoredSecretDeal.Holder>, Int>? {
        val me = activeIdentity.value?.takeIf { it.hostKeySeed != null }?.nostrPublicKey ?: return null
        val room = database.chatRoomDao().findChatRoomById(chatRoomId)?.chatRoom ?: return null
        if (room.mlsGroupState == null) return null
        val key = FrostSigningManager.completedKey(database, chatRoomId, me) ?: return null
        if (!ShareGenerations.canSign(database, key)) return null
        val holders = StoredSecretManager.holdersOf(database, key)
        if (holders.none { it.member == me }) return null
        return holders to key.threshold
    }

    override suspend fun store(localChatRoom: LocalChatRoom, type: StoredSecretType, label: String, secret: String): Result<StoredSecret> = runCatching {
        val (me, seed) = signer()
        StoredSecretManager.deal(database, localChatRoom, me, seed, type, label, secret)
    }

    override suspend fun requestRecovery(localChatRoom: LocalChatRoom, secretId: String, reason: String): Result<StoredSecretRecovery> = runCatching {
        val (me, seed) = signer()
        StoredSecretRecoveryManager.request(database, localChatRoom, me, seed, secretId, reason)
    }

    override suspend fun approveRecovery(localChatRoom: LocalChatRoom, requestId: String): Result<Unit> = runCatching {
        val (me, seed) = signer()
        StoredSecretRecoveryManager.approve(database, localChatRoom, me, seed, requestId)
    }

    override suspend fun declineRecovery(localChatRoom: LocalChatRoom, requestId: String): Result<Unit> = runCatching {
        val (me, _) = signer()
        StoredSecretRecoveryManager.decline(database, localChatRoom, me, requestId)
    }

    override suspend fun retire(localChatRoom: LocalChatRoom, secretId: String): Result<String> = runCatching {
        val (me, _) = signer()
        StoredSecretManager.proposeRetire(database, localChatRoom, me, secretId)
    }

    override suspend fun isAwaitingAnswer(recovery: StoredSecretRecovery): Boolean {
        val me = activeUserPublicKey ?: return false
        return StoredSecretRecoveryManager.isAwaitingAnswer(database, recovery, me)
    }

    override suspend fun reveal(requestId: String): String? = runCatching {
        val (me, seed) = signer()
        StoredSecretRecoveryManager.reveal(database, requestId, me, seed)
    }.getOrNull()

    override suspend fun forget(requestId: String) {
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return
        val localOwner = database.storedSecretDao().getById(recovery.secretId)?.userPublicKey ?: return
        StoredSecretRecoveryManager.forget(database, requestId, localOwner)
    }

    override suspend fun forgetForSecret(secretId: String) {
        val localOwner = database.storedSecretDao().getById(secretId)?.userPublicKey ?: return
        StoredSecretRecoveryManager.forgetForSecret(database, secretId, localOwner)
    }
}
