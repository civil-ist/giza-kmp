package mobi.giza.compose.ui.view.model

import kotlinx.coroutines.flow.retryWhen
import mobi.giza.compose.database.model.voiceNote
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.firstOrNull
import com.vitorpamplona.marmot.groups.currentGroupState

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.nostr.ChatReplies
import mobi.giza.compose.nostr.ChatThreads
import mobi.giza.compose.nostr.MemberProfileSync
import mobi.giza.compose.nostr.Nip17Filters
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.ui.view.state.ChatMessageListUIState

class ChatMessageListViewModel(
    initialChatMessageListUIState: ChatMessageListUIState,
    val localChatRoom: LocalChatRoom,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository,
    val frostSigningRepository: FrostSigningRepository,
    val dkgRepository: DkgRepository,
    /** Files in chat, or null where none run: a preview, or the feature off (docs/p2p-media-webtorrent.md, Phase 8). */
    val transfers: mobi.giza.compose.nostr.media.AttachmentTransfers? = null,
): ViewModel() {
    val logger = Logger.withTag(TAG)

    /** Each message's files, by the message's event id ([ChatReactions.targetEventIdFor]), in their order. */
    var attachmentsByEventId: Map<HexKey, List<mobi.giza.compose.database.model.ChatAttachment>> by mutableStateOf(emptyMap())
        private set

    /** What each running torrent is doing, by infohash: peers, and how far a fetch has got (D13). */
    var transferProgress: Map<String, mobi.giza.compose.nostr.media.TorrentProgress> by mutableStateOf(emptyMap())
        private set

    /** Whether a file is being sent from this screen, so the composer can say so and not take a second. */
    var isSendingFile: Boolean by mutableStateOf(false)
        private set

    /** Whether files can be sent from this screen: they run in this build, for this identity. */
    val canSendFiles: Boolean get() = transfers != null

    /**
     * Whether this person has sent a file in this chat: until they have, the composer says what
     * peer to peer costs before the picker opens (D12).
     */
    /** [message]'s files, keyed as its reactions are: the inner event id, or the rumor's. */
    fun attachmentsOf(message: LocalChatMessage): List<mobi.giza.compose.database.model.ChatAttachment> =
        ChatReactions.targetEventIdFor(message.chatMessage)?.let { attachmentsByEventId[it.lowercase()] }.orEmpty()

    /** [message]'s voice message, when it is one, for a quote of it to name (docs/voice-messages.md, Phase 6). */
    fun voiceNoteOf(message: LocalChatMessage): mobi.giza.compose.nostr.media.voice.VoiceNoteMeta? =
        attachmentsOf(message).firstNotNullOfOrNull { it.voiceNote }

    /** Whether [message] is files with no words of its own, which have nothing to show but the files. */
    fun isFileMessageWithoutCaption(message: LocalChatMessage): Boolean =
        message.chatMessage.content.isBlank() && attachmentsOf(message).isNotEmpty()

    val hasSentAFileHere: Boolean get() = attachmentsByEventId.values.any { files -> files.any { it.isOwn } }
    var chatMessageListUIState: ChatMessageListUIState by mutableStateOf(initialChatMessageListUIState)
        private set

    val isReceiverChatMessageRelayListMissing: MutableState<Boolean> = mutableStateOf(false)

    /**
     * The member the next message goes to privately, or null to send it to the room.
     *
     * Held here rather than on the composer because it survives recomposition and is read
     * by both the input and the send call. It is cleared on send: a private message is a
     * deliberate act each time, and leaving the composer armed after one is how somebody
     * sends the room's next message to one person, or one person's to the room.
     */
    var directMessageRecipient: Participant? by mutableStateOf(null)
        private set

    /** The message whose actions are open, or null. One at a time. */
    var openMessageActionsFor: Long? by mutableStateOf(null)
        private set

    /** The message whose info sheet is open, or null (docs/delivery-receipts.md, Phase 5). */
    var deliveryInfoFor: Long? by mutableStateOf(null)
        private set

    /** The note to self waiting on the person to confirm its deletion (docs/notes-to-self.md, D8). */
    var confirmingDeletionOf: ChatMessage? by mutableStateOf(null)
        private set

    /** The root `marmotInnerEventId` of the currently open Slack-style thread pane, or null. */
    var activeThreadRootEventId: HexKey? by mutableStateOf(null)
        private set

    /** Stored reactions for this room, keyed by lowercase target protocol event ID. */
    var reactionsByTargetEventId: Map<HexKey, List<ChatReactions.ReactionEntry>> by mutableStateOf(emptyMap())
        private set

    /** Message and optional initial emoji filter for the open reaction details sheet, or null. */
    var reactionDetailsTarget: Pair<ChatMessage, String?>? by mutableStateOf(null)
        private set

    /** Message for which the full emoji picker sheet is open, or null. */
    var emojiPickerTargetMessage: ChatMessage? by mutableStateOf(null)
        private set

    /** Message for which the inline quoted-reply composer banner is active, or null. */
    var replyingToMessage: LocalChatMessage? by mutableStateOf(null)
        private set

    /**
     * The preview of the first link in the draft, made by this device and sent inside the
     * message. docs/link-previews.md, D9. Nothing is fetched unless the identity generates
     * previews and the platform can fetch them safely (D7, D8).
     */
    val linkPreviewComposer = mobi.giza.compose.ui.view.state.LinkPreviewComposer(
        scope = viewModelScope,
        fetch = { url -> mobi.giza.compose.network.LinkPreviewFetcher.shared.fetch(url) },
    )

    /** The thread pane's own, so a draft in each keeps its own preview (Phase 6). */
    val threadLinkPreviewComposer = mobi.giza.compose.ui.view.state.LinkPreviewComposer(
        scope = viewModelScope,
        fetch = { url -> mobi.giza.compose.network.LinkPreviewFetcher.shared.fetch(url) },
    )

    /** Whether the one-time notice that the site sees this device's IP address is still due (D7). */
    var linkPreviewNoticeDue: Boolean by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            chatRepository.observeChatPreferences(localChatRoom.chatRoom.userPublicKey).collect { preferences ->
                val canFetch = mobi.giza.compose.network.LinkPreviewFetcher.availability() ==
                    mobi.giza.compose.network.LinkPreviewFetcher.Availability.Available
                linkPreviewComposer.setEnabled(preferences.generateLinkPreviews && canFetch)
                threadLinkPreviewComposer.setEnabled(preferences.generateLinkPreviews && canFetch)
                linkPreviewNoticeDue = !preferences.linkPreviewNoticeAnswered
            }
        }
    }

    /** The notice's two buttons: *Turn off* ([turnOff]) or *OK*. Either way it is not shown again. */
    fun answerLinkPreviewNotice(turnOff: Boolean) {
        linkPreviewNoticeDue = false
        if (turnOff) {
            linkPreviewComposer.setEnabled(false)
            threadLinkPreviewComposer.setEnabled(false)
        }
        val persistenceScope = GizaRuntime.current()?.ioScope ?: viewModelScope
        persistenceScope.launch(Dispatchers.IO + NonCancellable) {
            try {
                chatRepository.answerLinkPreviewNotice(localChatRoom.chatRoom.userPublicKey, turnOff)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.w(t) { "Failed to persist link preview notice decision" }
            }
        }
    }

    /** Session-recent emojis picked in this conversation, newest first. */
    var recentEmojis: List<String> by mutableStateOf(emptyList())
        private set

    /** Maps canonical NIP-59 rumor IDs -> local `GiftWrapPayload.id` for inbound NIP-17 chat lines. */
    var nip17RumorToPayloadId: Map<HexKey, HexKey> by mutableStateOf(emptyMap())
        private set

    /** In-room message search panel open state and current query. */
    var isSearchOpen: Boolean by mutableStateOf(false)
        private set
    var searchQuery: String by mutableStateOf("")
        private set

    /**
     * One proposal this member still owes an answer to, as the transcript's
     * standing notice has to say it.
     *
     * Summarised here rather than at render because the summary is parsed out of
     * stored JSON, and the notice sits in a scrolling list. Named after the first
     * event it signs, the way the proposal list names its rows -- a batch's later
     * items hang off its first, so that is what the proposal is about.
     */
    data class AwaitingProposal(
        val sessionId: String,

        /** The first of its events that could be read, if any could. */
        val lead: ProposedEvent.Summary?,

        /** The batch's size, readable or not. */
        val eventCount: Int,
    )

    /**
     * The sessions still waiting on this member to agree to sign.
     *
     * Held rather than asked for, because both its readers want it already
     * there: the transcript's standing notice renders off it, and
     * [hidesOtherDecisions] is consulted at the moment of a tap, which is not a
     * moment that can wait on a query.
     */
    var proposalsAwaitingYou: List<AwaitingProposal> by mutableStateOf(emptyList())
        private set

    /**
     * One ceremony in this room that still wants something from this member.
     *
     * The counterpart to [AwaitingProposal], for the other thing a room can be
     * waiting on somebody for. A NIP-17 room is where ceremonies happen, and
     * before this the only way to find one that wanted you was to scroll the
     * transcript to its request line -- which for a subgroup means scrolling past
     * whatever else the room has been used for.
     *
     * [ask] says what it wants.
     */
    data class AwaitingCeremony(
        val sessionId: String,

        val ask: Ask,

        /** Whether this ceremony is making a subgroup, for what the notice says. */
        val isSubgroup: Boolean,

        /**
         * The group it makes, or null for a ceremony from before names were carried.
         * The same people may run more than one in a room, and "the key ceremony
         * needs you" beside a second one names neither
         * (docs/nip17-multiple-ceremonies.md).
         */
        val subject: String? = null,
    )

    /** What a ceremony wants of this member. */
    sealed interface Ask {
        /** One of the shared key ceremony's approval gates. */
        data class SharedKeyStep(val step: DkgApprovalStep) : Ask

        /**
         * The room the shared key derives, when that room does not exist yet and
         * this member is the one who would make it.
         *
         * A ceremony reaching COMPLETE finishes nothing on its own: the group has
         * a key and somebody still has to get its state signed and create the
         * room. That somebody is whoever opened it, and nothing else in the app
         * would ever tell them so.
         */
        data class RoomCreation(val chatRoomId: String) : Ask
    }

    /**
     * The ceremonies in this room that still want something from this member.
     *
     * Every one of them, not the room's newest: a room holds more than one the
     * moment a subgroup's admins are the whole group, and the one that wants you
     * is routinely not the one that happened last.
     */
    var ceremoniesAwaitingYou: List<AwaitingCeremony> by mutableStateOf(emptyList())
        private set

    /**
     * Whether opening [sessionId] by itself would hide other decisions the room
     * is waiting on this member for.
     *
     * A signing line names one proposal, and opening it is right while that is
     * the only thing being asked of them. It stops being right the moment there
     * are two: the second is not in the transcript beside the first -- it may be
     * pages up, or have arrived while they were reading -- so answering the one
     * they tapped and leaving would look exactly like being done.
     *
     * Only for a proposal that is itself waiting on them. A line about something
     * the group has already signed is history, and a reader who taps one is
     * asking to see that, not to be handed the queue.
     */
    fun hidesOtherDecisions(sessionId: String): Boolean =
        proposalsAwaitingYou.size > 1 &&
            proposalsAwaitingYou.any { it.sessionId == sessionId }

    fun startDirectMessage(participant: Participant) {
        logger.d("Arming a direct message to ${participant.participantPublicKey}")
        directMessageRecipient = participant
        replyingToMessage = null
        openMessageActionsFor = null
    }

    fun cancelDirectMessage() {
        directMessageRecipient = null
    }

    fun startReply(message: LocalChatMessage) {
        if (!ChatReplies.canReplyInline(message.chatMessage)) return
        replyingToMessage = message
        directMessageRecipient = null
        openMessageActionsFor = null
    }

    fun cancelReply() {
        replyingToMessage = null
    }

    fun openSearch() {
        // A search looks through every line, not the window (docs/android-performance.md, 2.1).
        loadWholeTranscript()
        isSearchOpen = true
        openMessageActionsFor = null
    }

    fun closeSearch() {
        isSearchOpen = false
        searchQuery = ""
    }

    fun updateSearchQuery(query: String) {
        searchQuery = query
    }

    /**
     * Resolves the original [LocalChatMessage] quoted by [message] via `replyToMessageId`,
     * direct protocol event ID (`marmotInnerEventId` / `giftWrapPayloadId`), or NIP-17 rumor alias.
     */
    fun resolveQuotedMessage(
        message: ChatMessage,
        allMessages: List<LocalChatMessage>,
    ): LocalChatMessage? {
        message.replyToMessageId?.let { rowId ->
            allMessages.firstOrNull { it.chatMessage.id == rowId }?.let { return it }
        }
        val targetEventId = ChatReplies.normalizeEventIdOrNull(message.replyToEventId)
        val aliasPayloadId = targetEventId?.let { nip17RumorToPayloadId[it] }
        val inWindow = targetEventId?.let {
            allMessages.firstOrNull { candidate ->
                val innerId = ChatReplies.normalizeEventIdOrNull(candidate.chatMessage.marmotInnerEventId)
                val payloadId = ChatReplies.normalizeEventIdOrNull(candidate.chatMessage.giftWrapPayloadId)
                innerId == targetEventId ||
                    payloadId == targetEventId ||
                    (aliasPayloadId != null && payloadId == aliasPayloadId)
            }
        }
        if (inWindow != null) return inWindow
        // Older than the window: read it on its own, once, and draw it when it arrives.
        quotedOutsideWindow[message.id]?.let { return it }
        if (message.replyToMessageId != null || targetEventId != null) lookUpQuoted(message, targetEventId, aliasPayloadId)
        return null
    }

    private fun lookUpQuoted(message: ChatMessage, targetEventId: HexKey?, aliasPayloadId: HexKey?) {
        // Not only when there are older pages: a quoted line in a thread is never in the channel's
        // window, however small the room (docs/android-performance.md, Phase 2.2). One lookup at a
        // time per quoting line; one that finds nothing is let go, so a quoted line that has not
        // synced yet is found by a later emission once it arrives.
        var claimed = false
        quoteLookups.update { inFlight -> claimed = message.id !in inFlight; inFlight + message.id }
        if (!claimed) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val found = chatRepository.findQuotedMessage(
                    chatRoomId = localChatRoom.chatRoom.id,
                    rowId = message.replyToMessageId,
                    eventIds = listOfNotNull(targetEventId, aliasPayloadId),
                )
                if (found != null) quotedOutsideWindow = quotedOutsideWindow + (message.id to found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w("Could not look up a quoted line", e)
            } finally {
                quoteLookups.update { inFlight -> inFlight - message.id }
            }
        }
    }

    fun openMessageActions(chatMessageId: Long?) {
        openMessageActionsFor = chatMessageId
    }

    fun openDeliveryInfo(chatMessageId: Long?) {
        deliveryInfoFor = chatMessageId
        openMessageActionsFor = null
    }

    /**
     * Sends a message's refused copies again, the same signed event (docs/delivery-receipts.md,
     * D7), and tells [onDone] how many attempts were queued or any failure.
     */
    /**
     * Writes [text] as a new note to self (docs/notes-to-self.md, D11). The words only: a reply tag
     * would point at a message in another room, which the notes room can never resolve.
     */
    fun saveToNotes(text: String, onDone: (Result<Unit>) -> Unit) {
        openMessageActionsFor = null
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val notes = checkNotNull(chatRepository.createNip17ChatRoom(localChatRoom.chatRoom.userPublicKey, emptyList())) {
                    "No notes room"
                }
                chatRepository.sendChatMessage(text = text, localChatRoom = notes)
            }.onFailure {
                if (it is CancellationException) throw it
                logger.e("Could not save to notes to self", it)
            }
            onDone(result)
        }
    }

    fun askToDelete(chatMessage: ChatMessage?) {
        confirmingDeletionOf = chatMessage
        openMessageActionsFor = null
    }

    /** Deletes the note being confirmed, on this device and, by a kind 5, on the user's others. */
    fun deleteConfirmedNote(onDone: (Result<Boolean>) -> Unit) {
        val note = confirmingDeletionOf ?: return
        confirmingDeletionOf = null
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { chatRepository.deleteNoteToSelf(localChatRoom, note) }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.e("Could not delete note ${note.id}", it)
                }
            onDone(result)
        }
    }

    fun sendAgain(chatMessageId: Long, onDone: (Result<Int>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { chatRepository.sendAgain(chatMessageId) }
                .onFailure { logger.e("Could not send message $chatMessageId again", it) }
            onDone(result)
        }
    }

    fun openThread(rootEventId: HexKey) {
        val normalized = ChatThreads.normalizeEventIdOrNull(rootEventId) ?: return
        activeThreadRootEventId = normalized
        openMessageActionsFor = null
        observeThread(normalized)
    }

    fun closeThread() {
        activeThreadRootEventId = null
        threadObserver?.cancel()
        threadObserver = null
        threadLookup = null
    }

    /** What the thread query answered for [rootId]: the thread, or null when its root is not here. */
    data class ThreadLookup(val rootId: HexKey, val thread: ChatThreads.ThreadData?)

    /**
     * The open thread, read on its own: the channel holds none of its replies
     * (docs/android-performance.md, Phase 2.2). Null until the query first answers.
     */
    var threadLookup: ThreadLookup? by mutableStateOf(null)
        private set
    private var threadObserver: Job? = null

    private fun observeThread(rootId: HexKey) {
        if (threadLookup?.rootId == rootId && threadObserver?.isActive == true) return
        threadObserver?.cancel()
        threadLookup = null
        threadObserver = viewModelScope.launch(Dispatchers.IO) {
            chatRepository.observeThread(localChatRoom.chatRoom.id, rootId)
                .distinctUntilChanged()
                .map { rows -> ThreadLookup(rootId, ChatThreads.threadFrom(rootId, rows)) }
                .flowOn(Dispatchers.Default)
                .conflate()
                // A failed read leaves the thread loading and tries again, rather than ending its
                // updates for as long as it stays open.
                .retryWhen { cause, attempt ->
                    if (cause is CancellationException) return@retryWhen false
                    logger.w("Could not read the open thread; trying again", cause)
                    kotlinx.coroutines.delay(retryBackoffMillis(attempt))
                    true
                }
                .collect { lookup -> if (activeThreadRootEventId == rootId) threadLookup = lookup }
        }
    }

    /**
     * Resolves the currently open thread (including a brand-new thread with zero replies)
     * from a loaded transcript snapshot.
     */
    fun resolveActiveThread(
        partitioned: ChatThreads.PartitionedTranscript,
    ): ChatThreads.ThreadData? {
        val rootId = activeThreadRootEventId ?: return null
        val lookup = threadLookup?.takeIf { it.rootId == rootId }
        lookup?.thread?.let { return it }
        partitioned.threadsByRootId[rootId]?.let { return it }
        // Until the thread's own query answers, nothing: a root alone would draw "No replies yet"
        // for a thread whose replies are on their way, and a route would settle on it
        // (docs/android-performance.md, Phase 2.2). Once it has answered without the thread, a
        // root in the channel is a thread nobody has replied to yet.
        if (lookup == null) return null
        val root = partitioned.mainMessages.firstOrNull {
            ChatThreads.normalizeEventIdOrNull(it.chatMessage.marmotInnerEventId) == rootId
        } ?: return null
        return ChatThreads.ThreadData(
            root = root,
            replies = emptyList(),
            lastReplyAt = root.chatMessage.createdAt,
        )
    }

    /** Live room membership and profiles, updated while this conversation stays open. */
    var participants: List<LocalParticipant> by mutableStateOf(localChatRoom.accountParticipants)
        private set

    private var initiated: Boolean = false
    private var participantsObserver: Job? = null
    private var feedObserver: Job? = null

    /**
     * How many of the newest main-channel lines the transcript holds, with their threads. It starts
     * at a page and grows by a page as the reader nears the oldest one, so opening a room with
     * years in it reads a page, and so does every change while it is open
     * (docs/android-performance.md, Phase 2.1).
     */
    private val transcriptLimit = kotlinx.coroutines.flow.MutableStateFlow(TRANSCRIPT_PAGE)

    /** The window size a page was last asked for at, so one window asks once. */
    private var olderRequestedAt: Int = -1

    /** Widens the window by a page, when there is more to read. */
    fun loadOlderMessages() {
        val loaded = chatMessageListUIState as? ChatMessageListUIState.Loaded ?: return
        if (!loaded.canLoadOlder) return
        val have = loaded.chatMessageList.size
        if (olderRequestedAt == have) return
        olderRequestedAt = have
        transcriptLimit.update { current -> if (current == Int.MAX_VALUE) current else current + TRANSCRIPT_PAGE }
    }

    /**
     * Reads the whole history: for what has to see every line -- a search, a thread or a route to
     * one whose root is older than the window.
     */
    fun loadWholeTranscript() {
        transcriptLimit.value = Int.MAX_VALUE
    }

    /** Lines quoted by a line in the window but older than it, read on their own: by quoting line. */
    var quotedOutsideWindow: Map<Long, LocalChatMessage> by mutableStateOf(emptyMap())
        private set
    /** Quoting lines whose quoted line is being looked up; read from composition and IO alike. */
    private val quoteLookups = kotlinx.coroutines.flow.MutableStateFlow<Set<Long>>(emptySet())
    private var reactionsObserver: Job? = null
    private var nip17AliasesObserver: Job? = null
    private var proposalsObserver: Job? = null
    private var ceremoniesObserver: Job? = null

    /** The member behind a pubkey, if they are in this room. */
    fun participantFor(publicKey: HexKey?): Participant? =
        publicKey?.let { key ->
            participants
                .map { it.participant }
                .firstOrNull { it.participantPublicKey == key }
        }

    /**
     * What to call somebody, for a line that has to name them.
     *
     * Falls back to the key itself rather than to "unknown": a direct message names a
     * real member of this room, and a line that cannot say which one is worse than an
     * ugly one.
     */
    fun nameFor(publicKey: HexKey?): String {
        if (publicKey == null) return "someone"

        return participants
            .firstOrNull { it.participant.participantPublicKey == publicKey }
            ?.profile
            ?.humanReadableNameOrPubkey()
            ?: publicKey.shortened()
    }

    fun initiate() {
        if (initiated) return
        initiated = true
        logger.d("init")
        scheduleSynchronization()
        observeParticipants()
        observeChatRoomFeed()
        observeReactions()
        observeAttachments()
        observeNip17RumorAliases()
        observeProposalsAwaitingYou()
        observeCeremoniesAwaitingYou()
        askForGroupHistory()
        resumeSigningSessions()
    }

    private fun observeParticipants() {
        if (participantsObserver != null) return
        participantsObserver = viewModelScope.launch(Dispatchers.IO) {
            chatRepository.observeChatRoomSummaryListByPublicKey(localChatRoom.chatRoom.userPublicKey)
                .mapNotNull { rooms ->
                    rooms.firstOrNull { it.chatRoom.id == localChatRoom.chatRoom.id }?.accountParticipants
                }
                .distinctUntilChanged()
                .collect { updated ->
                    participants = updated
                }
        }
    }

    /**
     * Watches which of the room's proposals are waiting on this member.
     *
     * Observed rather than read once: a proposal arrives while the room is
     * open as often as before it is opened, and one answered on another device
     * stops being owed without anything happening here. Asked of the manager,
     * the way the proposal list asks, so the two cannot disagree about which
     * proposals still have a decision in them.
     */
    private fun observeProposalsAwaitingYou() {
        if (proposalsObserver != null) return
        proposalsObserver = viewModelScope.launch(Dispatchers.IO) {
            frostSigningRepository
                .observeSessionsForChatRoom(localChatRoom.chatRoom.id)
                .collect { sessions ->
                    proposalsAwaitingYou = sessions.filter {
                        FrostSigningManager.isAwaitingApproval(it.session, it.items)
                    }.map { local ->
                        AwaitingProposal(
                            sessionId = local.session.id,
                            // The first item that can be read, not the first item:
                            // a batch whose lead is unreadable is still about
                            // something, and the notice should say what.
                            lead = if (local.session.subject != FrostSigningSubject.EVENTS) {
                                // A Bennu peer's wallet, said without reading it.
                                ProposedEvent.WALLET.copy(detail = "")
                            } else {
                                local.items.firstNotNullOfOrNull { item ->
                                    Event.fromJsonOrNull(item.unsignedEventJson)
                                        ?.let { ProposedEvent.summarize(it, currentMediaPolicy = { localChatRoom.chatRoom.toMlsGroup()?.currentGroupState()?.encryptedMedia }) }
                                }
                            },
                            eventCount = local.items.size
                        )
                    }
                }
        }
    }

    /**
     * Watches which of the room's ceremonies are waiting on this member.
     *
     * Two different kinds of waiting, and both belong here. A participant is owed
     * an approval gate -- `pendingApproval` is the same reading the ritual screen
     * makes, so the two cannot disagree. The member who *opened* it is owed
     * something the protocol has no gate for: a finished ceremony still needs its
     * key state signed and its room created, and nothing else in the app would
     * ever say so.
     *
     * A ceremony whose room exists wants nothing from anybody, which is what
     * `roomAwaitingCreation` is asking. That keeps the notice from becoming
     * permanent furniture in every room that has ever held a ceremony.
     */
    private fun observeCeremoniesAwaitingYou() {
        if (ceremoniesObserver != null) return
        val roomId = localChatRoom.chatRoom.id
        ceremoniesObserver = viewModelScope.launch(Dispatchers.IO) {
            dkgRepository.observeSessionsForChatRoom(roomId).collect { sessions ->
                val sharedKey = sessions
                    .filter { it.stage != DkgRitualStage.FAILED }
                    .mapNotNull { session ->
                        val ask = dkgRepository.pendingApproval(session)?.let { Ask.SharedKeyStep(it) }
                            ?: session
                                .takeIf {
                                    it.coordinatorPublicKey == it.userPublicKey &&
                                        dkgRepository.ceremonyLeadership(it.userPublicKey, it.id).isLeader
                                }
                                ?.let { dkgRepository.roomAwaitingCreation(it) }
                                ?.let { Ask.RoomCreation(it) }
                            ?: return@mapNotNull null

                        AwaitingCeremony(
                            sessionId = session.id,
                            ask = ask,
                            isSubgroup = session.parentChatRoomId != null,
                            subject = session.subject,
                        )
                    }

                ceremoniesAwaitingYou = sharedKey
            }
        }
    }

    /**
     * Ask the group for its signed record, if this device holds none of it.
     *
     * Opening the room is the trigger because it is the first moment this device
     * is demonstrably in the group's current epoch -- see
     * docs/member-chronicle.md. A member added after the work was done has no way
     * to see any of it otherwise: MLS gives them no history, and a group-signed
     * event never travels, so every device derives it or does without.
     *
     * Cheap to call every time. It stops at a room that already holds work and
     * at one still waiting on an answer, and a failure is not worth telling
     * anybody about: nothing acknowledges a request, so the next open asks again.
     */
    private fun askForGroupHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                chatRepository.requestGroupHistoryIfMissing(
                    chatRoomId = localChatRoom.chatRoom.id,
                    userPublicKey = localChatRoom.chatRoom.userPublicKey,
                )
            }.onFailure { logger.w(throwable = it) { "Could not ask for this group's history" } }
        }
    }

    /**
     * Lets this room's answered signing sessions take any step they are able to.
     *
     * Everything else in a session moves on a message arriving, and a device
     * killed part way through its own turn is waiting on one that has already
     * been delivered: the signer set is filed, so it will not be processed
     * twice, and the coordinator asking again cannot help, because what it asks
     * a quiet member for is the partial signature this device believes it sent.
     * Opening the room is the next moment the app has.
     *
     * Cheap to call every time, and safe to: the manager publishes nothing that
     * is already on file and touches no session whose owner has yet to answer.
     * See `FrostSigningRepository.resumeAnswered`.
     */
    private fun resumeSigningSessions() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                frostSigningRepository.resumeAnswered(localChatRoom)
            }.onFailure { logger.w(throwable = it) { "Could not resume this room's signing sessions" } }
        }
    }

    fun canReactTo(message: ChatMessage): Boolean =
        localChatRoom.chatRoom.leftGroupAt == null &&
            ChatReactions.targetEventIdFor(message) != null

    fun reactionTalliesFor(message: ChatMessage): List<ChatReactions.ReactionTally> {
        val targetId = ChatReactions.targetEventIdFor(message) ?: return emptyList()
        val entries = reactionsByTargetEventId[targetId].orEmpty()
        return ChatReactions.tallyReactions(entries, localChatRoom.chatRoom.userPublicKey)
    }

    fun reactionsFor(message: ChatMessage): List<ChatReactions.ReactionEntry> {
        val targetId = ChatReactions.targetEventIdFor(message) ?: return emptyList()
        val entries = reactionsByTargetEventId[targetId].orEmpty()
        return ChatReactions.deduplicateParticipants(entries, localChatRoom.chatRoom.userPublicKey)
    }

    fun toggleReaction(
        message: ChatMessage,
        emoji: String,
        onError: (Throwable) -> Unit = {},
    ) {
        if (!canReactTo(message)) return
        openMessageActionsFor = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val added = chatRepository.toggleReaction(
                    localChatRoom = localChatRoom,
                    targetMessage = message,
                    emoji = emoji,
                )
                if (added) {
                    recordRecentEmoji(emoji)
                }
            }.onFailure { err ->
                logger.w("Failed to toggle reaction on message ${message.id}: ${err.message}")
                onError(err)
            }
        }
    }

    fun recordRecentEmoji(emoji: String) {
        recentEmojis = ChatReactions.recordRecentEmoji(recentEmojis, emoji)
    }

    fun openReactionDetails(message: ChatMessage, initialEmoji: String? = null) {
        reactionDetailsTarget = message to initialEmoji
        openMessageActionsFor = null
    }

    fun closeReactionDetails() {
        reactionDetailsTarget = null
    }

    fun openReactionEmojiPicker(message: ChatMessage) {
        emojiPickerTargetMessage = message
        openMessageActionsFor = null
    }

    fun closeReactionEmojiPicker() {
        emojiPickerTargetMessage = null
    }

    private fun observeAttachments() {
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.observeChatAttachments(localChatRoom.chatRoom.id)
                .distinctUntilChanged()
                .collect { rows -> attachmentsByEventId = rows.groupBy { it.messageEventId.lowercase() } }
        }
        val transfers = transfers ?: return
        // The engine has no stream of its own, so the screen asks while it is open, and only
        // while something is moving or being served.
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                val busy = attachmentsByEventId.values.any { files ->
                    files.any { it.state == mobi.giza.compose.database.model.ChatAttachment.State.FETCHING || it.seedingEndsAt != null }
                }
                transferProgress = if (busy) runCatching { transfers.progress() }.getOrDefault(emptyMap()) else emptyMap()
                kotlinx.coroutines.delay(TRANSFER_POLL_MILLIS)
            }
        }
    }

    /**
     * Sends [file] with what is in the composer as its caption. [onDone] gets null once it is
     * queued, or the reason it could not be sent.
     */
    fun sendFile(
        file: mobi.giza.compose.nostr.media.OutgoingFile,
        textFieldState: TextFieldState,
        /** The thread it is sent in, from the thread's own composer; null in the room's. */
        threadRootEventId: HexKey? = null,
        onDone: (String?) -> Unit,
    ) {
        val transfers = transfers ?: return onDone(null)
        if (isSendingFile) return
        // A file is keyed for the whole group (encrypted-media-v2), so one sent to one member
        // would be one every member can open: it is refused rather than sent where it was not
        // meant to go.
        if (threadRootEventId == null && directMessageRecipient != null) return onDone(FILES_ARE_NOT_PRIVATE)
        val replyTarget = if (threadRootEventId == null) replyingToMessage else null
        val replyTo = mobi.giza.compose.nostr.media.AttachmentReply(
            eventId = replyTarget?.let { ChatReactions.targetEventIdFor(it.chatMessage) },
            messageId = replyTarget?.chatMessage?.id,
            threadRootEventId = threadRootEventId?.let { ChatThreads.normalizeEventIdOrNull(it) },
        ).takeIf { it.eventId != null || it.threadRootEventId != null }
        isSendingFile = true
        // The caption is taken now, and the field cleared now: an upload takes a while, and what
        // is typed meanwhile is the next message, not this one's caption to be wiped with it.
        val draft = textFieldState.text.toString()
        val caption = draft.trim()
        textFieldState.clearText()
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching { transfers.send(localChatRoom, file, caption, replyTo) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else logger.w(throwable = it) { "Could not send a file" } }
                .exceptionOrNull()
            withContext(Dispatchers.Main) {
                isSendingFile = false
                if (failure == null) {
                    if (replyTarget != null && replyingToMessage?.chatMessage?.id == replyTarget.chatMessage.id) replyingToMessage = null
                } else if (textFieldState.text.isEmpty()) {
                    // Not sent: the caption comes back, unless something new was typed over it.
                    textFieldState.setTextAndPlaceCursorAtEnd(draft)
                }
                onDone(failure?.let { it.message ?: it::class.simpleName ?: "Unknown error" })
            }
        }
    }

    /**
     * Sends a voice message recorded in the composer (docs/voice-messages.md, D4). It goes as a
     * file does, with no caption: the text field was empty for the microphone to show. [onDone]
     * gets null once it is queued, or the reason it could not be sent.
     */
    fun sendVoice(
        recorded: mobi.giza.compose.media.audio.RecordedVoice,
        threadRootEventId: HexKey? = null,
        onDone: (String?) -> Unit,
    ) {
        val transfers = transfers ?: return onDone(null)
        if (isSendingFile) return onDone(VOICE_ALREADY_SENDING)
        if (threadRootEventId == null && directMessageRecipient != null) return onDone(FILES_ARE_NOT_PRIVATE)
        val replyTarget = if (threadRootEventId == null) replyingToMessage else null
        val replyTo = mobi.giza.compose.nostr.media.AttachmentReply(
            eventId = replyTarget?.let { ChatReactions.targetEventIdFor(it.chatMessage) },
            messageId = replyTarget?.chatMessage?.id,
            threadRootEventId = threadRootEventId?.let { ChatThreads.normalizeEventIdOrNull(it) },
        ).takeIf { it.eventId != null || it.threadRootEventId != null }
        val file = mobi.giza.compose.nostr.media.OutgoingFile(
            bytes = recorded.bytes,
            filename = mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.FILENAME,
            mediaType = mobi.giza.compose.nostr.media.voice.VoiceNoteMeta.MEDIA_TYPE,
            voice = recorded.meta,
        )
        isSendingFile = true
        viewModelScope.launch(Dispatchers.IO) {
            val failure = runCatching { transfers.send(localChatRoom, file, "", replyTo) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else logger.w(throwable = it) { "Could not send a voice message" } }
                .exceptionOrNull()
            withContext(Dispatchers.Main) {
                isSendingFile = false
                if (failure == null && replyTarget != null && replyingToMessage?.chatMessage?.id == replyTarget.chatMessage.id) {
                    replyingToMessage = null
                }
                onDone(failure?.let { it.message ?: it::class.simpleName ?: "Unknown error" })
            }
        }
    }

    /** How fast voice messages play here: this identity's preference (docs/voice-messages.md, D6). */
    var voiceSpeed: Float by mutableStateOf(1f)
        private set

    /** Reads the saved speed; the screen calls this once as it opens. */
    fun loadVoiceSpeed() {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = runCatching { chatRepository.voicePlaybackSpeed(localChatRoom.chatRoom.userPublicKey) }.getOrDefault(1f)
            withContext(Dispatchers.Main) { voiceSpeed = saved }
        }
    }

    /** The next of the offered speeds, saved for every chat. */
    fun cycleVoiceSpeed() {
        val speeds = mobi.giza.compose.media.audio.TimeStretch.SPEEDS
        val next = speeds[(speeds.indexOf(voiceSpeed) + 1).mod(speeds.size)]
        voiceSpeed = next
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { chatRepository.setVoicePlaybackSpeed(localChatRoom.chatRoom.userPublicKey, next) }
        }
    }

    /** Records that a voice message was played on this device; nobody else is told. */
    fun markPlayed(attachment: mobi.giza.compose.database.model.ChatAttachment) {
        if (attachment.isOwn || attachment.playedAt != null) return
        val transfers = transfers ?: return
        viewModelScope.launch(Dispatchers.IO) { runCatching { transfers.markPlayed(attachment) } }
    }

    /**
     * The voice message to play when the one under [key] ends: the next in this chat, if it is
     * someone else's, here, and not yet played (D6). Null otherwise, and playback stops.
     */
    fun nextVoiceAfter(key: String): mobi.giza.compose.database.model.ChatAttachment? {
        val ordered = attachmentsByEventId.values.flatten().sortedWith(compareBy({ it.sentAt }, { it.messageEventId }, { it.position }))
        val index = ordered.indexOfFirst { mobi.giza.compose.ui.audio.VoicePlayback.keyOf(it) == key }
        if (index < 0) return null
        val next = ordered.getOrNull(index + 1) ?: return null
        val playable = next.voiceNote != null && !next.isOwn && next.playedAt == null &&
            next.state == mobi.giza.compose.database.model.ChatAttachment.State.AVAILABLE
        return next.takeIf { playable }
    }

    /** Asks again for a file no source had. */
    fun retryAttachment(attachment: mobi.giza.compose.database.model.ChatAttachment) {
        val transfers = transfers ?: return
        viewModelScope.launch(Dispatchers.IO) { transfers.retry(attachment) }
    }

    /** The decrypted file's bytes, for saving it elsewhere; null when it is not on this device. */
    suspend fun readAttachment(attachment: mobi.giza.compose.database.model.ChatAttachment): ByteArray? =
        withContext(Dispatchers.IO) { transfers?.read(attachment) }

    private fun observeReactions() {
        if (reactionsObserver != null) return
        reactionsObserver = viewModelScope.launch(Dispatchers.IO) {
            chatRepository.observeChatReactionsByChatRoomId(localChatRoom.chatRoom.id)
                .distinctUntilChanged()
                .collect { rows ->
                    val grouped = LinkedHashMap<HexKey, MutableList<ChatReactions.ReactionEntry>>()
                    for (row in rows) {
                        grouped.getOrPut(row.targetEventId) { mutableListOf() }.add(
                            ChatReactions.ReactionEntry(
                                eventId = row.eventId,
                                targetEventId = row.targetEventId,
                                reactorPublicKey = row.reactorPublicKey,
                                emoji = row.emoji,
                                createdAt = row.createdAt,
                            )
                        )
                    }
                    reactionsByTargetEventId = grouped
                }
        }
    }

    private fun observeNip17RumorAliases() {
        if (nip17AliasesObserver != null) return
        if (localChatRoom.chatRoom.mlsGroupState != null) return
        nip17AliasesObserver = viewModelScope.launch(Dispatchers.IO) {
            chatRepository.observeNip17RumorAliasesByChatRoomId(localChatRoom.chatRoom.id)
                .distinctUntilChanged()
                .collect { aliases ->
                    nip17RumorToPayloadId = aliases
                }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeChatRoomFeed() {
        if (feedObserver != null) return
        logger.d("observeChatRoomFeed")
        feedObserver = viewModelScope.launch(Dispatchers.IO) {
            val roomId = localChatRoom.chatRoom.id
            transcriptLimit.flatMapLatest { limit ->
                kotlinx.coroutines.flow.combine(
                    chatRepository.observeChatMessageListByChatRoomId(roomId, limit).distinctUntilChanged(),
                    chatRepository.observeThreadSummaries(roomId),
                    chatRepository.observeApprovalLines(roomId),
                ) { chatMessages, summaries, approvalLines -> Triple(limit, chatMessages, summaries to approvalLines) }
            }
                // Built off the main thread with everything the transcript derives from it, so
                // composition reads the partition and the decisions instead of working them out
                // (docs/android-performance.md, Phase 2.5). Conflated: a burst of writes builds
                // the newest list, not every one in between.
                .map { (limit, chatMessages, threads) ->
                    val (summaries, approvalLines) = threads
                    val partitioned = ChatThreads.partitionTranscript(chatMessages)
                    ChatMessageListUIState.Loaded(
                        chatMessageList = chatMessages,
                        partitioned = partitioned,
                        // A list that holds a thread's replies (a test's, a host's) counts them itself.
                        threadSummaries = partitioned.threadsByRootId.mapValues { (_, thread) -> thread.summary() } + summaries,
                        approvalLines = approvalLines,
                        canLoadOlder = limit != Int.MAX_VALUE && chatMessages.size >= limit,
                    )
                }
                .flowOn(Dispatchers.Default)
                .conflate()
                .collect { loaded ->
                    logger.d("getChatMessageListByChatRoomId: ${loaded.chatMessageList.size} message(s)")
                    chatMessageListUIState = loaded
                }
        }
    }

    /**
     * Finds out who this room's members are, and where they read their messages.
     *
     * This used to schedule the room's message sync as well — gift wraps for a NIP-17 room,
     * group events for an MLS one. Both are now covered by the subscriptions
     * LiveSubscriptionManager holds open for the whole account, so opening a chat no longer
     * asks for its messages; they are already arriving.
     *
     * What is left is discovery, not message sync, and it is worth doing the moment a chat is
     * opened rather than whenever a background pass gets to it:
     *
     *  - Any member still showing as "LOADING..." — every room, not just NIP-17 ones. See
     *    [MemberProfileSync] for why a Marmot group's members otherwise stay that way: the
     *    only ask for their kind:0 was made once, when the Welcome or the commit that added
     *    them arrived, and nothing they subsequently do prompts another.
     *  - A NIP-17 participant's kind-10050, without which we cannot address a message to
     *    them at all. An MLS room needs none: its messages go to the group's own relays.
     */
    fun scheduleSynchronization() {
        logger.d("scheduleSynchronization")

        viewModelScope.launch(Dispatchers.IO) {
            val unnamedMembers = MemberProfileSync.unresolvedMemberPublicKeys(
                rooms = listOf(localChatRoom),
                activeUserPublicKey = localChatRoom.chatRoom.userPublicKey,
            )

            if (unnamedMembers.isNotEmpty()) {
                logger.i("Members of ${localChatRoom.chatRoom.id} we cannot name yet: $unnamedMembers")
                nostrRepository.queueNegentropySynchronizeRequest(
                    MemberProfileSync.requests(unnamedMembers)
                )
                nostrRepository.queueSynchronizeNostrEvent(
                    MemberProfileSync.profileRequests(unnamedMembers)
                )
            }

            if (localChatRoom.isNotesToSelf) {
                // A note to self is kept, so it can be older than anything the inbox's bound
                // reaches on a new device (docs/notes-to-self.md, Phase 0, check 6).
                val userPublicKey = localChatRoom.chatRoom.userPublicKey
                val historyFilter = Nip17Filters.history(userPublicKey)
                nostrRepository.queueNegentropySynchronizeRequest(
                    chatRepository.getDmRelaysForPublicKey(userPublicKey).map { relay ->
                        NegentropySynchronizeRequest(
                            id = NegentropySynchronizeRequest.computeId(
                                relayURL = relay.url,
                                synchronizationFilter = historyFilter,
                            ),
                            purpose = "notes-history",
                            synchronizationFilter = historyFilter,
                            relayURL = relay.url,
                            level = 0,
                        )
                    }
                )
            }

            if (localChatRoom.chatRoom.mlsGroupState == null) {
                val missing = mutableListOf<HexKey>()
                localChatRoom.localParticipants.filter { it.participant.participantPublicKey != localChatRoom.chatRoom.userPublicKey }.forEach { recipients ->

                    val chatMessageRelayListEvent = chatRepository.getChatMessageRelayForPublicKey(recipients.participant.participantPublicKey)

                    // Opening a conversation used to refresh our own inbox here, with
                    // Nip17Filters.inbox on our own DM relays. That is now redundant rather
                    // than wrong: LiveSubscriptionManager holds exactly that filter open for
                    // the whole account and reconciles it on every foreground, so there is
                    // nothing left for opening a chat to ask for.
                    if (chatMessageRelayListEvent != null) return@forEach

                    missing += recipients.participant.participantPublicKey

                    val chatMessageRelayListFilter = SynchronizationFilter(
                        kinds = arrayOf(
                            DmRelayListEvent.KIND,
                        ),
                        authors = arrayOf(
                            recipients.participant.participantPublicKey
                        ),
                        limit = 50
                    )

                    val negentropySynchronizeRequests = Relays.DefaultDMRelayList.map { normalizedRelayUrl ->
                        NegentropySynchronizeRequest(
                            id = NegentropySynchronizeRequest.computeId(
                                relayURL = normalizedRelayUrl.url,
                                synchronizationFilter = chatMessageRelayListFilter
                            ),
                            // Only one case reaches here now, so the purpose is no longer a
                            // question.
                            purpose = "chat-message-relays",
                            synchronizationFilter = chatMessageRelayListFilter,
                            relayURL = normalizedRelayUrl.url,
                            level = 0
                        )
                    }
                    logger.i("negentropySynchronizeRequests: $negentropySynchronizeRequests")

                    nostrRepository.queueNegentropySynchronizeRequest(
                        negentropySynchronizeRequests
                    )
                }

                // Shown while the fetch just queued is out, and taken down when it lands (Curare's
                // fix). It used to be set once on opening and never cleared, so one member's list not
                // yet on this device put the notice up for the life of the screen.
                if (missing.isNotEmpty()) {
                    isReceiverChatMessageRelayListMissing.value = true
                    // A repository that stops watching leaves the notice up rather than taking it down
                    // unanswered; `first` would throw inside this scope instead.
                    val arrived = chatRepository.observeChatMessageRelayListAuthors(missing)
                        .firstOrNull { it.containsAll(missing) }
                    if (arrived != null) isReceiverChatMessageRelayListMissing.value = false
                }
            }
        }
    }


    fun sendMessage(textFieldState: TextFieldState) {
        if (textFieldState.text.isNotBlank()) {
            val text = textFieldState.text.toString()
            // Read and cleared together with the text, before the send suspends, so a
            // second message cannot inherit the first one's audience or quoted reply.
            val recipient = directMessageRecipient
            val replyTarget = if (recipient == null) replyingToMessage else null
            // Only a preview that is ready, and still for the text's first link. Sending
            // never waits for one (docs/link-previews.md, D9).
            val linkPreview = linkPreviewComposer.previewFor(text)
            textFieldState.clearText()
            directMessageRecipient = null
            replyingToMessage = null
            linkPreviewComposer.clear()

            viewModelScope.launch(Dispatchers.IO) {
                chatRepository.sendChatMessage(
                    text = text,
                    localChatRoom = localChatRoom,
                    directMessageRecipientPublicKey = recipient?.participantPublicKey,
                    replyToEventId = replyTarget?.let { ChatReactions.targetEventIdFor(it.chatMessage) },
                    replyToMessageId = replyTarget?.chatMessage?.id,
                    linkPreview = linkPreview,
                )
            }
        }
    }

    fun sendThreadReply(rootEventId: HexKey, textFieldState: TextFieldState) {
        val normalizedRoot = ChatThreads.normalizeEventIdOrNull(rootEventId) ?: return
        if (textFieldState.text.isNotBlank()) {
            val text = textFieldState.text.toString()
            val linkPreview = threadLinkPreviewComposer.previewFor(text)
            textFieldState.clearText()
            threadLinkPreviewComposer.clear()

            viewModelScope.launch(Dispatchers.IO) {
                chatRepository.sendChatMessage(
                    text = text,
                    localChatRoom = localChatRoom,
                    directMessageRecipientPublicKey = null,
                    threadRootEventId = normalizedRoot,
                    replyToEventId = null,
                    replyToMessageId = null,
                    linkPreview = linkPreview,
                )
            }
        }
    }

    fun sendAgentApprovalDecision(
        promptMessage: LocalChatMessage,
        request: mobi.giza.compose.nostr.AgentApprovals.ApprovalRequest,
        choice: mobi.giza.compose.nostr.AgentApprovals.ApprovalChoice,
    ) {
        if (choice !in request.allowedChoices) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                chatRepository.sendAgentApprovalReply(
                    localChatRoom = localChatRoom,
                    request = request,
                    promptEventId = promptMessage.chatMessage.marmotInnerEventId,
                    targetAgentPubkey = promptMessage.chatMessage.senderPublicKey,
                    choice = choice,
                    threadRootEventId = promptMessage.chatMessage.threadRootEventId,
                )
            }.onFailure { err ->
                logger.w("Failed to send agent approval decision for ${request.requestId}: ${err.message}")
            }
        }
    }

    companion object {
        /**
         * A transcript's window grows by this many main-channel lines, each with its thread
         * (docs/android-performance.md, Phase 2.1). A screen shows a dozen or so.
         */
        const val TRANSCRIPT_PAGE = 25

        /** How long to wait before the [attempt]th retry of a failed read: doubling, at most 30 s. */
        internal fun retryBackoffMillis(attempt: Long): Long = (1_000L shl attempt.coerceAtMost(5).toInt()).coerceAtMost(30_000L)

        const val TAG = "ChatMessageListViewModel"

        /** Why a file cannot go to one member: a reason, as a send's failure is. */
        const val FILES_ARE_NOT_PRIVATE = "a file cannot be sent privately to one member yet"

        /** Why a voice message waits: the file before it is still going. */
        const val VOICE_ALREADY_SENDING = "another file is still being sent"

        /** How often the screen asks the engine how its transfers are going. */
        private const val TRANSFER_POLL_MILLIS = 2_000L

        fun factory(
            initialChatMessageListUIState: ChatMessageListUIState = ChatMessageListUIState.Loading,
            localChatRoom: LocalChatRoom,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository,
            frostSigningRepository: FrostSigningRepository,
            dkgRepository: DkgRepository,
            transfers: mobi.giza.compose.nostr.media.AttachmentTransfers? = null,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ChatMessageListViewModel(
                    initialChatMessageListUIState = initialChatMessageListUIState,
                    localChatRoom = localChatRoom,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository,
                    frostSigningRepository = frostSigningRepository,
                    dkgRepository = dkgRepository,
                    transfers = transfers,
                )
            }
        }
    }
}
