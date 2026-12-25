package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.StoredSecretRepository
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.ui.view.state.GroupSecretUIState
import mobi.giza.compose.ui.view.state.ProposalState

/**
 * One stored secret (docs/group-stored-secrets.md, Phase 9): for an nsec, every proposal made
 * with it and everything it signed; for anything else, its recoveries, and the plaintext once one
 * of them opens it -- held here only while the screen is open, and forgotten when it closes.
 */
class GroupSecretViewModel(
    val chatRoomId: String,
    val secretId: String,
    initialUIState: GroupSecretUIState,
    val chatRepository: ChatRepository,
    val nostrRepository: NostrRepository,
    val frostSigningRepository: FrostSigningRepository,
    val storedSecretRepository: StoredSecretRepository,
) : ViewModel() {
    var uiState: GroupSecretUIState by mutableStateOf(initialUIState)
        private set

    /** The opened plaintext, by request id. Never written anywhere else. */
    var revealed: Pair<String, String>? by mutableStateOf(null)
        private set

    private var revealJob: Job? = null
    private var actionJob: Job? = null
    private var revealGeneration: Long = 0L

    // ON_STOP and disposal both cancel UI work. Erasure must outlive either callback.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val touchedRecoveryIds = mutableSetOf<String>()

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    private val names = mutableMapOf<HexKey, String>()

    private suspend fun nameOf(key: HexKey): String = names.getOrPut(key) {
        runCatching { nostrRepository.getProfileWithPublicKey(key) }.getOrNull()?.humanReadableNameOrPubkey() ?: key.shortened()
    }

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            if (localChatRoom == null) {
                uiState = GroupSecretUIState.Error("Couldn't find the group")
                return@launch
            }
            val me = storedSecretRepository.activeUserPublicKey
            val secretAndHolders = combine(
                storedSecretRepository.observeSecret(secretId),
                storedSecretRepository.observeHolders(secretId),
            ) { secret, holders -> secret to holders }
            val history = combine(
                storedSecretRepository.observeRecoveries(secretId),
                storedSecretRepository.observeAnswers(secretId),
            ) { recoveries, answers -> recoveries to answers }
            combine(
                secretAndHolders,
                history,
                storedSecretRepository.observeSigned(secretId),
                frostSigningRepository.observeSessionsForChatRoom(chatRoomId),
            ) { (secret, holders), (recoveries, answers), signed, sessions ->
                if (secret == null) return@combine GroupSecretUIState.Error("This device holds no such secret")
                // Who holds it against who holds the group's key now: an admin change does not
                // carry a stored secret with it yet, so the page says when they differ.
                val roomHolders = storedSecretRepository.holdersNow(chatRoomId)?.first?.map { it.member }?.toSet()
                val secretHolders = holders.map { it.memberPublicKey }.toSet()
                GroupSecretUIState.Loaded(
                    localChatRoom = localChatRoom,
                    secret = secret,
                    dealerName = nameOf(secret.dealerPublicKey),
                    holders = holders.map { GroupSecretUIState.Holder(it, nameOf(it.memberPublicKey)) },
                    proposals = sessions.filter { it.session.dkgSessionId == secretId }.map { local ->
                        val items = local.items
                        val lead = items.firstOrNull()?.let { Event.fromJsonOrNull(it.unsignedEventJson) }
                        GroupSecretUIState.ProposalRow(
                            sessionId = local.session.id,
                            summary = lead?.let { ProposedEvent.summarize(it) },
                            state = when {
                                FrostSigningManager.isAwaitingApproval(local.session, items) -> ProposalState.NEEDS_YOU
                                local.session.stage == FrostSigningStage.COLLECTING_NONCES -> ProposalState.WAITING_ON_MEMBERS
                                local.session.stage == FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES -> ProposalState.BEING_SIGNED
                                local.session.stage == FrostSigningStage.COMPLETE -> ProposalState.SIGNED
                                else -> ProposalState.ABANDONED
                            },
                        )
                    },
                    signed = signed,
                    recoveries = recoveries.map { recovery ->
                        GroupSecretUIState.Recovery(
                            recovery = recovery,
                            requesterName = nameOf(recovery.requesterPublicKey),
                            answers = answers.filter { it.requestId == recovery.id },
                            awaitsMe = storedSecretRepository.isAwaitingAnswer(recovery),
                            isMine = recovery.requesterPublicKey == me,
                        )
                    },
                    canPropose = frostSigningRepository.canSignAs(chatRoomId, secretId),
                    isDealer = secret.dealerPublicKey == me,
                    me = me,
                    formerAdmins = roomHolders?.let { (secretHolders - it).map { key -> nameOf(key) } }.orEmpty(),
                    adminsWithoutShare = roomHolders?.let { (it - secretHolders).map { key -> nameOf(key) } }.orEmpty(),
                )
            }.collect { uiState = it }
        }
    }

    private fun act(block: suspend (GroupSecretUIState.Loaded) -> Result<*>, onDone: (Boolean) -> Unit) {
        val loaded = uiState as? GroupSecretUIState.Loaded ?: return
        if (isActionPending.value) return
        isActionPending.value = true
        actionJob = viewModelScope.launch(Dispatchers.IO) {
            val ok = block(loaded).isSuccess
            viewModelScope.launch(Dispatchers.Main) { onDone(ok) }
            isActionPending.value = false
        }
    }

    fun requestRecovery(reason: String, onDone: (Boolean) -> Unit) =
        act({ storedSecretRepository.requestRecovery(it.localChatRoom, secretId, reason) }, onDone)

    fun approve(requestId: String, onDone: (Boolean) -> Unit) =
        act({ storedSecretRepository.approveRecovery(it.localChatRoom, requestId) }, onDone)

    fun decline(requestId: String, onDone: (Boolean) -> Unit) =
        act({ storedSecretRepository.declineRecovery(it.localChatRoom, requestId) }, onDone)

    /** Asks the group to stop holding it; [onDone] gets the signing session, or null. */
    fun retire(onDone: (String?) -> Unit) {
        val loaded = uiState as? GroupSecretUIState.Loaded ?: return
        if (isActionPending.value) return
        isActionPending.value = true
        actionJob = viewModelScope.launch(Dispatchers.IO) {
            val session = storedSecretRepository.retire(loaded.localChatRoom, secretId).getOrNull()
            viewModelScope.launch(Dispatchers.Main) { onDone(session) }
            isActionPending.value = false
        }
    }

    /**
     * Opens [requestId], once. The partials that open it are deleted as it is read, so this
     * view model holds the only copy, and a hide or a back is the end of it (D11).
     */
    fun reveal(requestId: String) {
        touchedRecoveryIds += requestId
        revealJob?.cancel()
        val generation = ++revealGeneration
        revealJob = viewModelScope.launch(Dispatchers.IO) {
            val plaintext = storedSecretRepository.reveal(requestId) ?: return@launch
            withContext(Dispatchers.Main) {
                if (revealGeneration == generation) {
                    revealed = requestId to plaintext
                }
            }
        }
    }

    fun hide() {
        val explicitIds = buildSet {
            revealed?.first?.let(::add)
            addAll(touchedRecoveryIds)
            (uiState as? GroupSecretUIState.Loaded)?.recoveries.orEmpty()
                .filter {
                    it.isMine && (it.recovery.state == StoredSecretRecoveryState.REQUESTED ||
                        it.recovery.state == StoredSecretRecoveryState.OPENED)
                }
                .forEach { add(it.recovery.id) }
        }
        revealGeneration++
        val pendingReveal = revealJob
        val pendingAction = actionJob
        pendingReveal?.cancel()
        revealJob = null
        revealed = null
        cleanupScope.launch {
            runCatching { storedSecretRepository.forgetForSecret(secretId) }
            explicitIds.forEach { requestId ->
                runCatching { storedSecretRepository.forget(requestId) }
            }
            runCatching { pendingReveal?.join() }
            runCatching { pendingAction?.join() }
            runCatching { storedSecretRepository.forgetForSecret(secretId) }
        }
    }

    override fun onCleared() {
        hide()
        super.onCleared()
    }

    companion object {
        fun factory(
            chatRoomId: String,
            secretId: String,
            initialUIState: GroupSecretUIState = GroupSecretUIState.Loading,
            chatRepository: ChatRepository,
            nostrRepository: NostrRepository,
            frostSigningRepository: FrostSigningRepository,
            storedSecretRepository: StoredSecretRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                GroupSecretViewModel(chatRoomId, secretId, initialUIState, chatRepository, nostrRepository, frostSigningRepository, storedSecretRepository)
            }
        }
    }
}
