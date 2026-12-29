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
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mobi.giza.compose.bunker.Nip34ContextLookup
import mobi.giza.compose.bunker.Nip34RelayEnricher
import mobi.giza.compose.bunker.Nip34RepositoryState
import mobi.giza.compose.bunker.Nip34TrustedGroupKeys
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.managers.DeviceGroupSnapshot
import mobi.giza.compose.managers.RemoteFrostSigningDecision
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.security.DatabaseStateRollbackException
import mobi.giza.compose.security.LocalAuthorizationAction
import mobi.giza.compose.security.LocalAuthorizationRequest
import mobi.giza.compose.security.LocalAuthorizationResult
import mobi.giza.compose.security.LocalDeviceAuthorizer
import mobi.giza.compose.ui.view.state.DeviceGroupGateway
import mobi.giza.compose.ui.view.state.DeviceGroupOperations
import mobi.giza.compose.ui.view.state.FrostSigningUIState

class FrostSigningViewModel(
    val chatRoomId: String,
    val sessionId: String,
    val activeUserPublicKey: HexKey,
    initialFrostSigningUIState: FrostSigningUIState,
    val chatRepository: ChatRepository,
    val frostSigningRepository: FrostSigningRepository,
    val confederationRepository: ConfederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
    private val nip34RelayEnricher: Nip34RelayEnricher = { preview, proposedEvent, trustedAttestationSigners ->
        Nip34ContextLookup.enrichFromRelays(
            preview = preview,
            proposedEvent = proposedEvent,
            trustedAttestationSigners = trustedAttestationSigners,
        )
    },
    private val deviceGroupGateway: DeviceGroupGateway? = null,
): ViewModel() {

    var frostSigningUIState: FrostSigningUIState by mutableStateOf(initialFrostSigningUIState)
        private set

    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    /** Read once, when the session's events are first known: they never change. */
    private var notes: List<String>? = null

    private val nip34PreviewsFlow = MutableStateFlow<Map<HexKey, Nip34RepositoryState.Nip34SigningPreview>>(emptyMap())
    private val remoteActionFeedbackFlow = MutableStateFlow<String?>(null)
    private var nip34LoadedForEventIds: Set<HexKey>? = null
    private var nip34LookupJob: Job? = null

    /**
     * Loads the room, then watches the session for as long as the screen lives.
     *
     * A session moves on messages arriving from other members, so a screen that
     * read it once would sit still while the rest of the group signed around it.
     *
     * Who can take part is read off the ceremony the session names, not off the
     * room: the room can hold members who were added after its key was made and
     * hold no share of it, and the screen is a list of whose door to knock on.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)
            if (localChatRoom == null) {
                frostSigningUIState = FrostSigningUIState.Error("Couldn't find the group")
                return@launch
            }

            frostSigningUIState = FrostSigningUIState.Loaded(localChatRoom = localChatRoom)

            val sessions = frostSigningRepository.observeSessionById(sessionId)
            val shareHolders = sessions.flatMapLatest { session ->
                session?.let { frostSigningRepository.observeShareHolders(it.dkgSessionId, it.generation) }
                    ?: flowOf(emptySet())
            }

            val deviceGroupSnapshots = deviceGroupGateway?.activeOperations?.flatMapLatest { ops ->
                if (ops != null && ops.ownerPublicKey.equals(activeUserPublicKey, ignoreCase = true)) {
                    ops.state
                } else {
                    flowOf<DeviceGroupSnapshot?>(null)
                }
            } ?: flowOf(null)

            val observedFlow = combine(
                sessions,
                frostSigningRepository.observeMessages(sessionId),
                frostSigningRepository.observeItems(sessionId),
                shareHolders
            ) { session, messages, items, holders -> Observed(session, messages, items, holders) }

            combine(
                observedFlow,
                nip34PreviewsFlow,
                deviceGroupSnapshots,
                remoteActionFeedbackFlow,
            ) { observed, nip34Previews, deviceSnapshot, remoteFeedback ->
                CombinedState(observed, nip34Previews, deviceSnapshot, remoteFeedback)
            }.collect { (observed, nip34Previews, deviceSnapshot, remoteFeedback) ->
                val (session, messages, items, holders) = observed
                val proposed = proposedEvents(items)
                if (notes == null && items.isNotEmpty()) {
                    notes = frostSigningRepository.proposalNotes(chatRoomId, sessionId, proposed)
                }
                val repoStateIds = proposed
                    .filter { it.kind == Nip34RepositoryState.KIND_REPO_STATE }
                    .map { it.id }
                    .toSet()
                if (repoStateIds.isNotEmpty() && nip34LoadedForEventIds != repoStateIds) {
                    nip34LoadedForEventIds = repoStateIds
                    launchNip34Lookup(proposed)
                }
                    val storedIdentity = session?.dkgSessionId?.let {
                        frostSigningRepository.storedKeyIdentities(chatRoomId)[it]
                    }
                    val signsAs = storedIdentity?.label ?: session?.dkgSessionId?.let {
                        frostSigningRepository.storedKeyLabels(chatRoomId)[it]
                    }
                    val proposedPubKeys = proposed.map { it.pubKey }.distinct()
                    val signsAsPubKey = if (signsAs != null) {
                        when {
                            storedIdentity != null && (proposedPubKeys.isEmpty() || proposedPubKeys == listOf(storedIdentity.npub)) ->
                                storedIdentity.npub
                            else -> proposedPubKeys.singleOrNull() ?: storedIdentity?.npub
                        }
                    } else {
                        null
                    }
                    // Read per emission rather than derived from `messages`: who
                    // the session is waiting on is the manager's rule, and it is
                    // not the same rule at every stage. See
                    // `FrostSigningRepository.membersOwing`.
                    val owed = session?.let { frostSigningRepository.membersOwing(it) } ?: emptySet()

                    val pendingAnchorRemoteRequest = session?.let { s ->
                        deviceSnapshot?.pendingAnchorRemoteApprovals?.firstOrNull { pending ->
                            pending.sessionId == s.id && pending.chatRoomId == s.chatRoomId
                        }
                    }
                    val remoteCustodianLabel = resolveRemoteCustodianLabel(deviceSnapshot, session)
                    val outboundRemoteSigningRequest = session?.let { s ->
                        deviceSnapshot?.outboundRemoteSigningRequests
                            ?.filter { it.sessionId == s.id && it.chatRoomId == s.chatRoomId }
                            ?.maxByOrNull { it.updatedAt }
                    }

                    frostSigningUIState = FrostSigningUIState.Loaded(
                        localChatRoom = localChatRoom,
                        session = session,
                        items = items,
                        shareHolders = holders,
                        offeredNonce = messages
                            .filter { it.kind == FrostSigningEvents.NONCE }
                            .map { it.signerPublicKey }
                            .toSet(),
                        signed = messages
                            .filter { it.kind == FrostSigningEvents.PARTIAL_SIGNATURE }
                            .map { it.signerPublicKey }
                            .toSet(),
                        declined = messages
                            .filter { it.kind == FrostSigningEvents.DECLINE }
                            .map { it.signerPublicKey }
                            .toSet(),
                        silent = owed,
                        proposalNotes = notes.orEmpty(),
                        signsAs = signsAs,
                        signsAsPubKey = signsAsPubKey,
                        nip34Previews = nip34Previews,
                        pendingAnchorRemoteRequest = pendingAnchorRemoteRequest,
                        remoteCustodianLabel = remoteCustodianLabel,
                        outboundRemoteSigningRequest = outboundRemoteSigningRequest,
                        remoteActionFeedback = remoteFeedback,
                    )
                }
        }
    }

    fun refreshNip34Context() {
        val state = frostSigningUIState as? FrostSigningUIState.Loaded ?: return
        val proposed = proposedEvents(state.items)
        if (proposed.none { it.kind == Nip34RepositoryState.KIND_REPO_STATE }) return
        launchNip34Lookup(proposed)
    }

    private fun launchNip34Lookup(events: List<Event>) {
        val repoStateEvents = events.filter { it.kind == Nip34RepositoryState.KIND_REPO_STATE }
        if (repoStateEvents.isEmpty()) return
        nip34LookupJob?.cancel()
        nip34LookupJob = viewModelScope.launch(Dispatchers.IO) {
            val localPreviews = LinkedHashMap<HexKey, Nip34RepositoryState.Nip34SigningPreview>()
            for (event in repoStateEvents) {
                Nip34ContextLookup.buildLocalPreview(
                    chatRoomId = chatRoomId,
                    proposedEvent = event,
                    frostSigningRepository = frostSigningRepository,
                )?.let { localPreviews[event.id] = it }
            }
            if (localPreviews.isEmpty()) return@launch
            nip34PreviewsFlow.value = localPreviews

            val trustedAttestationSigners = Nip34TrustedGroupKeys.resolve(
                chatRoomId = chatRoomId,
                chatRepository = chatRepository,
                confederationRepository = confederationRepository,
            )
            for (event in repoStateEvents) {
                val basePreview = localPreviews[event.id] ?: continue
                val enriched = nip34RelayEnricher(basePreview, event, trustedAttestationSigners)
                nip34PreviewsFlow.update { current -> current + (event.id to enriched) }
            }
        }
    }

    /** One emission of everything the screen is drawn from -- the fourth flow outgrew `Triple`. */
    private data class Observed(
        val session: FrostSigningSession?,
        val messages: List<FrostSignerMessage>,
        val items: List<FrostSigningItem>,
        val shareHolders: Set<HexKey>,
    )

    /** The events the group is being asked to sign, for showing them before they agree. */
    fun proposedEvents(items: List<FrostSigningItem>): List<Event> =
        items.mapNotNull { Event.fromJsonOrNull(it.unsignedEventJson) }

    fun signedEvents(items: List<FrostSigningItem>): List<Event> =
        frostSigningRepository.signedEvents(items)

    fun approve(onDone: () -> Unit) {
        val state = frostSigningUIState as? FrostSigningUIState.Loaded ?: return
        val sessionId = state.session?.id ?: return

        if (isActionPending.value) return
        isActionPending.value = true

        viewModelScope.launch(Dispatchers.IO) {
            frostSigningRepository.approve(
                localChatRoom = state.localChatRoom,
                sessionId = sessionId
            )

            isActionPending.value = false

            viewModelScope.launch(Dispatchers.Main) { onDone.invoke() }
        }
    }

    /**
     * Asks the members this session has heard nothing from to take another look.
     *
     * Unlike [approve] and [decline] this does not navigate away: the point of
     * pressing it is to go on watching whether anybody answers, and the screen
     * is the only place that says who has. [onResult] is handed whether anything
     * actually went out, so the caller can say which happened -- a resend inside
     * the cooldown, or one where everybody has since answered, publishes nothing
     * and should not claim to have.
     */
    fun resend(onResult: (sent: Boolean) -> Unit) {
        val state = frostSigningUIState as? FrostSigningUIState.Loaded ?: return
        val sessionId = state.session?.id ?: return

        if (isActionPending.value) return
        isActionPending.value = true

        viewModelScope.launch(Dispatchers.IO) {
            val sent = frostSigningRepository.resend(
                localChatRoom = state.localChatRoom,
                sessionId = sessionId
            )

            isActionPending.value = false

            viewModelScope.launch(Dispatchers.Main) { onResult.invoke(sent) }
        }
    }

    fun decline(onDone: () -> Unit) {
        val state = frostSigningUIState as? FrostSigningUIState.Loaded ?: return
        val sessionId = state.session?.id ?: return

        if (isActionPending.value) return
        isActionPending.value = true

        viewModelScope.launch(Dispatchers.IO) {
            frostSigningRepository.decline(
                localChatRoom = state.localChatRoom,
                sessionId = sessionId
            )

            isActionPending.value = false

            viewModelScope.launch(Dispatchers.Main) { onDone.invoke() }
        }
    }

    private data class CombinedState(
        val observed: Observed,
        val nip34Previews: Map<HexKey, Nip34RepositoryState.Nip34SigningPreview>,
        val deviceSnapshot: DeviceGroupSnapshot?,
        val remoteFeedback: String?,
    )

    private fun resolveRemoteCustodianLabel(
        snapshot: DeviceGroupSnapshot?,
        session: FrostSigningSession?,
    ): String? {
        if (snapshot == null || session == null || !snapshot.isLinked || snapshot.isUnlinked) return null
        val ownSlot = snapshot.thisDevice?.slot?.lowercase() ?: return null
        val custody = snapshot.frostCustodyRooms.firstOrNull { it.dkgSessionId == session.dkgSessionId } ?: return null
        if (ownSlot in custody.custodians) return null
        val remoteSlot = custody.custodians.firstOrNull { !it.equals(ownSlot, ignoreCase = true) } ?: return null
        val remoteDevice = snapshot.otherDevices.firstOrNull { it.slot.equals(remoteSlot, ignoreCase = true) }
        return remoteDevice?.label?.takeIf { it.isNotBlank() } ?: remoteSlot.take(8)
    }

    private fun currentMatchingDeviceOperations(): DeviceGroupOperations? {
        val gateway = deviceGroupGateway ?: return null
        val activePubKey = gateway.activeIdentity.value?.nostrPublicKey ?: return null
        if (!activePubKey.equals(activeUserPublicKey, ignoreCase = true)) return null
        val ops = gateway.activeOperations.value ?: return null
        return ops.takeIf { it.ownerPublicKey.equals(activeUserPublicKey, ignoreCase = true) }
    }

    /**
     * Sends an authenticated `frost-remote-sign-v1` decision from this linked thin device to the
     * custodian anchor holding the share for this session.
     */
    fun requestRemoteDecision(
        decision: RemoteFrostSigningDecision,
        failureMessage: String = "",
        onResult: (Boolean) -> Unit = {},
    ) {
        val state = frostSigningUIState as? FrostSigningUIState.Loaded ?: return
        val session = state.session ?: return
        val orderedIds = state.items.sortedBy { it.itemIndex }.map { it.eventId }
        if (orderedIds.isEmpty()) return

        if (isActionPending.value) return
        isActionPending.value = true
        remoteActionFeedbackFlow.value = null

        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                val ops = currentMatchingDeviceOperations()
                if (ops == null) {
                    false
                } else {
                    ops.requestRemoteFrostSigning(
                        sessionId = session.id,
                        chatRoomId = session.chatRoomId,
                        dkgSessionId = session.dkgSessionId,
                        orderedItemEventIds = orderedIds,
                        decision = decision,
                    ) != null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Remote FROST signing request failed for session ${session.id}", t)
                false
            } finally {
                isActionPending.value = false
            }
            if (!ok && failureMessage.isNotBlank()) {
                remoteActionFeedbackFlow.value = failureMessage
            }
            viewModelScope.launch(Dispatchers.Main) { onResult(ok) }
        }
    }

    /**
     * Locally confirms a pending remote signing request on this Anchor device after the owner has
     * inspected the full proposal and completed local device authorization on the main thread.
     */
    fun confirmPendingRemoteRequest(
        requestId: HexKey,
        authorizer: LocalDeviceAuthorizer?,
        authTitle: String,
        authSubtitle: String,
        failureMessage: String = "",
        onResult: (Boolean) -> Unit = {},
    ) {
        if (isActionPending.value) return
        if (authorizer == null) {
            if (failureMessage.isNotBlank()) remoteActionFeedbackFlow.value = failureMessage
            onResult(false)
            return
        }
        isActionPending.value = true
        remoteActionFeedbackFlow.value = null

        viewModelScope.launch(Dispatchers.Main) {
            val ok = try {
                val authResult = try {
                    authorizer.authorize(
                        LocalAuthorizationRequest(
                            action = LocalAuthorizationAction.CONFIRM_REMOTE_SIGNING,
                            accountPublicKey = activeUserPublicKey,
                            title = authTitle,
                            subtitle = authSubtitle,
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DatabaseStateRollbackException) {
                    throw e
                } catch (t: Throwable) {
                    logger.w("Local authorization failed for remote signing $requestId", t)
                    LocalAuthorizationResult.Failed(t.message)
                }
                if (authResult == LocalAuthorizationResult.Authorized) {
                    withContext(Dispatchers.IO) {
                        currentMatchingDeviceOperations()?.confirmPendingRemoteFrostSigning(requestId) == true
                    }
                } else {
                    false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Confirming pending remote signing $requestId failed", t)
                false
            } finally {
                isActionPending.value = false
            }
            if (!ok && failureMessage.isNotBlank()) {
                remoteActionFeedbackFlow.value = failureMessage
            }
            onResult(ok)
        }
    }

    /** Rejects a queued remote signing request on this Anchor device without signing. */
    fun rejectPendingRemoteRequest(
        requestId: HexKey,
        failureMessage: String = "",
        onResult: (Boolean) -> Unit = {},
    ) {
        if (isActionPending.value) return
        isActionPending.value = true
        remoteActionFeedbackFlow.value = null

        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                currentMatchingDeviceOperations()?.rejectPendingRemoteFrostSigning(requestId) == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: DatabaseStateRollbackException) {
                throw e
            } catch (t: Throwable) {
                logger.w("Rejecting pending remote signing $requestId failed", t)
                false
            } finally {
                isActionPending.value = false
            }
            if (!ok && failureMessage.isNotBlank()) {
                remoteActionFeedbackFlow.value = failureMessage
            }
            viewModelScope.launch(Dispatchers.Main) { onResult(ok) }
        }
    }

    companion object {
        private const val TAG = "FrostSigningViewModel"

        fun factory(
            chatRoomId: String,
            sessionId: String,
            activeUserPublicKey: HexKey,
            initialFrostSigningUIState: FrostSigningUIState = FrostSigningUIState.Loading,
            chatRepository: ChatRepository,
            frostSigningRepository: FrostSigningRepository,
            confederationRepository: ConfederationRepository,
            deviceGroupGateway: DeviceGroupGateway? = null,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                FrostSigningViewModel(
                    chatRoomId = chatRoomId,
                    sessionId = sessionId,
                    activeUserPublicKey = activeUserPublicKey,
                    initialFrostSigningUIState = initialFrostSigningUIState,
                    chatRepository = chatRepository,
                    frostSigningRepository = frostSigningRepository,
                    confederationRepository = confederationRepository,
                    deviceGroupGateway = deviceGroupGateway,
                )
            }
        }
    }
}
