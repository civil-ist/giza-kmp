package mobi.giza.compose.ui.view.model

import mobi.giza.compose.ui.composable.widgets.rendering.RenderChatRoomLastMessageText
import mobi.giza.compose.ui.composable.widgets.rendering.RenderChatRoomTitleText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.extensions.toChatListTimestampString
import mobi.giza.compose.nostr.NotesToSelf
import mobi.giza.compose.nostr.Nip17Filters
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.ChatRoomListUIState
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.nostr.MemberProfileSync
import mobi.giza.compose.ui.composable.notifications.UnreadBadge
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.resources.Res
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.loading
import mobi.giza.compose.resources.no_messages_go_to_a_profile_and_send_them_a
import mobi.giza.compose.resources.something_went_wrong
import mobi.giza.compose.ui.composable.widgets.ErrorState

class ChatRoomListViewModel(
    initialChatRoomListUIState: ChatRoomListUIState,
    val publicKey: String,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository
): ViewModel() {
    val logger = Logger.withTag(TAG)
    var chatRoomListUIState: ChatRoomListUIState by mutableStateOf(initialChatRoomListUIState)
        private set

    private var initiated: Boolean = false
    private var feedObserver: kotlinx.coroutines.Job? = null
    private val mentionSyncMutex = Mutex()
    private val requestedMentionProfileKeys = mutableSetOf<String>()
    private val inFlightMentionProfileKeys = mutableSetOf<String>()

    fun initiate() {
        if (initiated) return
        initiated = true
        logger.d("init")
        ensureNotesToSelf()
        observeChatRoomFeed()
    }

    /**
     * Stands up this profile's notes room, so the list always has it to pin (docs/notes-to-self.md,
     * D10). Local only: creating a NIP-17 room sends nothing, and it is idempotent, so the room a
     * second device or an earlier version already made is the one reused.
     */
    private fun ensureNotesToSelf() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { chatRepository.createNip17ChatRoom(publicKey, emptyList()) }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.w("Could not stand up the notes room", it)
                }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeChatRoomFeed() {
        if (feedObserver?.isActive == true) return
        logger.d("observeChatRoomFeed")
        feedObserver = viewModelScope.launch(Dispatchers.IO) {
            val selfJob = currentCoroutineContext()[Job]
            try {
                chatRepository.observeChatRoomSummaryListByPublicKey(
                    publicKey
                ).combine(chatRepository.observeUnreadCounts(publicKey)) { chatRooms, unread ->
                    NotesToSelf.pinnedFirst(chatRooms) to unread
                }
                    // Room re-runs the query on every write to the tables it reads, which during
                    // a sync is most of them, and most of those runs change nothing on this list
                    // (docs/android-performance.md, Phase 1.3).
                    .distinctUntilChanged()
                    .flatMapLatest { (pinnedRooms, unread) ->
                    val resolvedParticipantKeys = pinnedRooms
                        .flatMap { it.accountParticipants }
                        .filter { it.profile?.isResolved() == true }
                        .mapTo(mutableSetOf()) { it.participant.participantPublicKey.lowercase() }
                    val mentionedKeys = pinnedRooms
                        .mapNotNull { it.lastChatMessage?.content }
                        .flatMap { ChatMentions.extractMentionedPubKeys(it) }
                        .map { it.lowercase() }
                        .filter { it != publicKey.lowercase() && it !in resolvedParticipantKeys }
                        .distinct()
                        .sorted()

                    if (mentionedKeys.isEmpty()) {
                        flowOf(ChatRoomListUIState.Loaded(chatRoomList = pinnedRooms, unread = unread))
                    } else {
                        nostrRepository.observeProfilesByPublicKeys(mentionedKeys)
                            .catch { e ->
                                if (e is CancellationException) throw e
                                logger.w("Could not observe mentioned profiles", e)
                                emit(emptyList())
                            }
                            .map { profiles ->
                                val profileMap = profiles.associateBy { it.publicKey.lowercase() }
                                val unresolvedMentions = mentionedKeys.filter { key ->
                                    profileMap[key]?.isResolved() != true
                                }
                                if (unresolvedMentions.isNotEmpty()) {
                                    requestMentionProfiles(unresolvedMentions)
                                }
                                ChatRoomListUIState.Loaded(
                                    chatRoomList = pinnedRooms,
                                    unread = unread,
                                    mentionedProfiles = profileMap,
                                )
                            }
                    }
                }.collect { loaded ->
                    logger.d("ChatRoomList: ${loaded.chatRoomList.size} room(s), ${loaded.unread.size} unread")
                    chatRoomListUIState = loaded
                }
            } finally {
                if (feedObserver === selfJob) {
                    feedObserver = null
                }
            }
        }
    }

    private fun requestMentionProfiles(pubkeys: List<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            val toQueue = mentionSyncMutex.withLock {
                pubkeys
                    .map { it.lowercase() }
                    .distinct()
                    .filter { it !in requestedMentionProfileKeys && inFlightMentionProfileKeys.add(it) }
            }
            if (toQueue.isEmpty()) return@launch
            val toQueueSet = toQueue.toSet()
            try {
                val relays = (chatRepository.getDmRelaysForPublicKey(publicKey) + Relays.DefaultDMRelayList)
                    .distinctBy { it.url }
                nostrRepository.queueNegentropySynchronizeRequest(
                    MemberProfileSync.requests(toQueue, relays)
                )
                nostrRepository.queueSynchronizeNostrEvent(
                    MemberProfileSync.profileRequests(toQueue)
                )
                mentionSyncMutex.withLock {
                    requestedMentionProfileKeys.addAll(toQueueSet)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Could not queue profile sync for mentioned pubkeys", t)
            } finally {
                withContext(NonCancellable) {
                    mentionSyncMutex.withLock {
                        inFlightMentionProfileKeys.removeAll(toQueueSet)
                    }
                }
            }
        }
    }

    /**
     * Reconciles this account's chat history against the relays: gift wraps addressed to us,
     * and group events for every group we are in.
     *
     * No longer called on open. LiveSubscriptionManager holds both of those subscriptions
     * open for as long as the app is in the foreground and runs exactly this reconciliation
     * when it returns from the background, so opening the list is no longer a reason to ask.
     * This stays for an explicit user-initiated refresh — the one case the live tier does not
     * answer, because it is the user saying they believe something is missing.
     */
    fun scheduleSynchronization() {
        logger.d("scheduleSynchronization")
        viewModelScope.launch(Dispatchers.IO) {
            // Our DM relays, and those our inbox dropped lately (docs/nip17-inbox-routing.md, Phase 5).
            val dmRelays = (chatRepository.getDmRelaysForPublicKey(publicKey) + chatRepository.getRetiredInboxRelays(publicKey))
                .distinctBy { it.url }
            // Sync Notifications... might want to also run this in the background
            val chatRequestFilter = Nip17Filters.inbox(publicKey)
            nostrRepository.queueNegentropySynchronizeRequest(
                dmRelays.shuffled().map { normalizedRelayUrl ->
                    NegentropySynchronizeRequest(
                        id = NegentropySynchronizeRequest.computeId(
                            relayURL = normalizedRelayUrl.url,
                            synchronizationFilter = chatRequestFilter
                        ),
                        purpose = "chat",
                        synchronizationFilter = chatRequestFilter,
                        relayURL = normalizedRelayUrl.url,
                        level = 0
                    )
                }
            )

            // Get/observe groupIds for publicKey
            // The full rows: the relays a group announces are read off its MLS state, which a
            // summary row does not carry.
            val chatRooms = chatRepository.getChatRoomListByPublicKey(publicKey)
            // The addresses the rooms' traffic travels under, not their ids: a relay
            // indexes the `h` tag, and on the current profile that is the routing id.
            val allRoutingIds = chatRooms.flatMap { localChatRoom -> localChatRoom.routingIds }.distinct()
            val relayChatRoomMaps = if (allRoutingIds.isEmpty()) {
                emptyList()
            } else {
                mobi.giza.compose.managers.LiveSubscriptionManager
                    .groupRelaysFrom(chatRooms, dmRelays)
                    .map { relayUrl -> relayUrl to allRoutingIds }
            }

            val negentropySyncRequests = relayChatRoomMaps.map { relayChatRoomMap ->
                val mlsGroupMessageFilter = SynchronizationFilter(
                    kinds = arrayOf(GroupEvent.KIND),
                    tags = mapOf("h" to relayChatRoomMap.second),
                )
                logger.d("mlsGroupMessageFilter: $mlsGroupMessageFilter")

                NegentropySynchronizeRequest(
                    id = NegentropySynchronizeRequest.computeId(
                        relayURL = relayChatRoomMap.first,
                        synchronizationFilter = mlsGroupMessageFilter
                    ),
                    purpose = "mlsMessages",
                    synchronizationFilter = mlsGroupMessageFilter,
                    relayURL = relayChatRoomMap.first,
                    level = 0
                )
            }

            logger.d("negentropySyncRequests: ${negentropySyncRequests.map { it.synchronizationFilter }}")
            nostrRepository.queueNegentropySynchronizeRequest(
                negentropySyncRequests
            )
        }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    @Composable
    fun RenderFeed(
        onNavigateToDirectMessageDetail: (mobi.giza.compose.ui.composable.navigation.routes.Route) -> Unit
    ) {
        // The chat list is what a cold start is for: its first rows are "fully drawn".
        mobi.giza.compose.ui.platform.ReportDrawnWhen { chatRoomListUIState !is ChatRoomListUIState.Loading }
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            when (val chatRoomListUIState = chatRoomListUIState) {
                ChatRoomListUIState.Error -> {
                    ErrorState()
                }
                is ChatRoomListUIState.Loaded -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                    ) {

                        if (chatRoomListUIState.chatRoomList.isEmpty()) {
                            Text(
                                text = stringResource(Res.string.no_messages_go_to_a_profile_and_send_them_a)
                            )
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                            ) {
                                items(
                                    items = chatRoomListUIState.chatRoomList,
                                    key = { it.chatRoom.id }
                                ) { localChatRoom ->
                                    Card(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag(UiTestTags.chatRoomItem(localChatRoom.chatRoom.id)),
                                        onClick = {
                                            onNavigateToDirectMessageDetail.invoke(
                                                mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute(
                                                    activeUserPublicKey = publicKey,
                                                    chatRoomId = localChatRoom.chatRoom.id,
                                                    relayHint = localChatRoom.localParticipants.firstOrNull { it.participant.participantPublicKey != localChatRoom.chatRoom.userPublicKey }?.participant?.relayHint
                                                )
                                            )
                                        }
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space250),
                                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            // Both lines are clipped to one, so the name
                                            // and the preview keep their width whatever
                                            // was said -- a long message must not push
                                            // the clock off the row.
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)
                                            ) {
                                                localChatRoom.RenderChatRoomTitleText()
                                                localChatRoom.RenderChatRoomLastMessageText(
                                                    extraProfiles = chatRoomListUIState.mentionedProfiles
                                                )
                                            }

                                            // Absent rather than blank for a room with
                                            // nothing in it: there is no time to show,
                                            // and the room's own creation -- which is
                                            // what it sorts on -- is not one the user
                                            // has any reason to read here.
                                            Column(
                                                horizontalAlignment = Alignment.End,
                                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)
                                            ) {
                                                localChatRoom.lastChatMessage?.let { lastChatMessage ->
                                                    Text(
                                                        text = lastChatMessage.createdAt.toChatListTimestampString(),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1
                                                    )
                                                }

                                                // What has not been read, said beside the time
                                                // it was said. docs/notifications-and-background-sync.md, Phase 4.
                                                chatRoomListUIState.unread[localChatRoom.chatRoom.id]?.let { roomUnread ->
                                                    UnreadBadge(count = roomUnread.unread, muted = roomUnread.isMuted)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                ChatRoomListUIState.Loading -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    )  {
                        Spacer(
                            modifier = Modifier.height(MaterialTheme.spacing.space600)
                        )
                        Text(
                            text = stringResource(Res.string.loading),
                            textAlign = TextAlign.Center
                        )
                        Spacer(
                            modifier = Modifier.height(MaterialTheme.spacing.space600)
                        )

                        LoadingIndicator()
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "ChatRoomListViewModel"

        fun factory(
            initialChatRoomListUIState: ChatRoomListUIState = ChatRoomListUIState.Loading,
            publicKey: String,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ChatRoomListViewModel(
                    initialChatRoomListUIState = initialChatRoomListUIState,
                    publicKey = publicKey,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository
                )
            }
        }
    }
}