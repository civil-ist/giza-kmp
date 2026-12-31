package mobi.giza.compose.ui.view.model

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.retryWhen
import mobi.giza.compose.nostr.MarmotProfile
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import mobi.giza.compose.nostr.DirectMessagePeerSync
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.view.state.ChatRoomMessagingUIState
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import kotlin.time.Duration.Companion.seconds

class ChatRoomMessagingViewModel(
    val chatRoomId: String,
    val activeUserPublicKey: HexKey,
    val relayHint: String?,
    initialChatRoomMessagingUIState: ChatRoomMessagingUIState,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository
): ViewModel() {

    var chatRoomMessagingUIState: ChatRoomMessagingUIState by mutableStateOf(initialChatRoomMessagingUIState)
        private set



    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    fun initiateChatRoomDetail() {
        logger.d("compressed (most likely chat room): $chatRoomId")
        // Get ChatRoomById
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)

            // Loaded as soon as the room is read. The promotion offer arrives from the flow below:
            // working it out reaches the Marmot engine, whose restore and writer lock a sync can
            // hold for seconds, and the room used to wait on it before showing anything
            // (docs/android-performance.md, Phase 1.4).
            chatRoomMessagingUIState = if (localChatRoom == null) {
                // Initiate new chat... and navigate to new chat...
                ChatRoomMessagingUIState.InitiatingNewChat
            } else {
                ChatRoomMessagingUIState.Loaded(localChatRoom = localChatRoom, promotionOffer = null)
            }
            if (localChatRoom != null) {
                // A failure tries again with a growing pause, rather than ending the offer's updates
                // (and leaving a stale one showing) for as long as the room is open.
                chatRepository.observePendingPromotion(localChatRoom.chatRoom.id).retryWhen { e, attempt ->
                    if (e is CancellationException) return@retryWhen false
                    logger.w("Could not work out a pending promotion; trying again", e)
                    kotlinx.coroutines.delay(ChatMessageListViewModel.retryBackoffMillis(attempt))
                    true
                }.collect { offer ->
                    val current = chatRoomMessagingUIState
                    if (current is ChatRoomMessagingUIState.Loaded) {
                        chatRoomMessagingUIState = current.copy(promotionOffer = offer)
                    }
                }
            }
        }
    }

    fun acceptPromotion(localChatRoom: LocalChatRoom, offerId: HexKey, onDone: (String?) -> Unit) {
        if (isActionPending.value) return
        isActionPending.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { chatRepository.acceptPromotion(localChatRoom, offerId) }
                .fold(onSuccess = { it }, onFailure = { it.message ?: it::class.simpleName ?: "Unknown error" })
            withContext(Dispatchers.Main) {
                isActionPending.value = false
                onDone(result)
            }
        }
    }

    fun initiateNewChat(
        onNavigateToChat: (Route) -> Unit
    ) {
        logger.d("initiateNewChat: $chatRoomId")
        // Get ChatRoomById
        viewModelScope.launch(Dispatchers.IO) {

            // A conversation with this person that already exists is the one to open. The
            // rule -- the two of us and nobody else, or yourself alone -- is the
            // repository's now, and the profile preview reads the same one.
            chatRepository.findDirectMessageRoom(
                userPublicKey = activeUserPublicKey,
                peerPublicKey = chatRoomId
            )?.let { localChatRoom ->
                viewModelScope.launch(Dispatchers.Main) {
                    onNavigateToChat.invoke(
                        ChatRoomMessagingRoute(
                            activeUserPublicKey = activeUserPublicKey,
                            chatRoomId = localChatRoom.chatRoom.id,
                            relayHint = relayHint
                        )
                    )
                }
                return@launch
            }

            // Observe BOTH halves of what we need. Watching only the profile meant a key
            // package arriving later never re-triggered the check (indexing a kind-30443
            // touches MarmotKeyPackage, not Profile), so a lost race latched permanently.
            var creationStarted = false

            // Keep waiting (the collect below stays live, so a late arrival still works) but
            // stop looking like nothing is happening if the peer's key package never shows up.
            val lookupTimeout = viewModelScope.launch {
                delay(RELAY_LOOKUP_TIMEOUT)
                chatRoomMessagingUIState = ChatRoomMessagingUIState.Error(
                    "Couldn't find this profile's chat details on the relays yet. They may not have finished setting up encrypted messaging."
                )
            }

            combine(
                nostrRepository.observeProfileWithPublicKey(chatRoomId),
                chatRepository.observeMarmotKeyPackageForPublicKey(chatRoomId, MarmotProfile.DEFAULT_FOR_NEW_ROOMS)
            ) { profile, keyPackage -> profile to keyPackage }
                .distinctUntilChanged()
                .collect { (profile, keyPackageEvent) ->
                    val profileIsResolved = profile?.isResolved() == true

                    if (!profileIsResolved || keyPackageEvent == null) {
                        // Whatever is missing, ask the relays for it. This used to be queued
                        // only when the Profile row was entirely absent, so the far more common
                        // "we have a placeholder / we have the profile but not the key package"
                        // cases sat there showing an error while nothing was being fetched.
                        scheduleProfileAndKeyPackageSync()
                        return@collect
                    }

                    lookupTimeout.cancel()
                    if (creationStarted) return@collect
                    creationStarted = true

                    logger.d("Create chat with: $profile")
                    try {
                        val newChatRoomId = chatRepository.createMlsDirectMessage(
                            userPublicKey = activeUserPublicKey,
                            peerPublicKey = chatRoomId,
                            peerKeyPackage = keyPackageEvent,
                        )

                        viewModelScope.launch(Dispatchers.Main) {
                            onNavigateToChat.invoke(
                                ChatRoomMessagingRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = newChatRoomId,
                                    relayHint = relayHint
                                )
                            )
                        }
                    } catch (e: Throwable) {
                        creationStarted = false
                        logger.e("Failed to create chat", e)
                        chatRoomMessagingUIState = ChatRoomMessagingUIState.Error("Failed to create chat")
                    }
                    return@collect
                }
        }
    }

    /**
     * Ask for everything needed to start a chat with [chatRoomId] (a pubkey here): the peer's
     * metadata, their MLS key package and their DM relay list, the last also wherever else they
     * announced it (docs/nip17-inbox-routing.md, Phase 1). The filter and
     * the reasons behind it live in `DirectMessagePeerSync`, which the profile preview
     * queues too.
     */
    private suspend fun scheduleProfileAndKeyPackageSync() {
        DirectMessagePeerSync.queue(nostrRepository, chatRoomId)
    }


    companion object {
        private const val TAG = "ChatRoomMessagingViewModel"

        /** How long to wait on the relays before telling the user we came up empty. */
        private val RELAY_LOOKUP_TIMEOUT = 20.seconds

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            relayHint: String?,
            initialChatRoomMessagingUIState: ChatRoomMessagingUIState = ChatRoomMessagingUIState.Loading,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ChatRoomMessagingViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    relayHint = relayHint,
                    initialChatRoomMessagingUIState = initialChatRoomMessagingUIState,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository
                )
            }
        }
    }
}