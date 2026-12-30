package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import mobi.giza.compose.database.model.intermdiate.LocalAccount
import mobi.giza.compose.ui.composable.navigation.routes.SovereignWalletStartupRoute
import mobi.giza.compose.ui.view.state.NavigationUIState
import mobi.giza.compose.ui.view.state.StorageIntegrityFailure
import mobi.giza.compose.ui.view.state.classifyStorageIntegrityFailure
import co.touchlab.kermit.Logger
import mobi.giza.compose.identity.Identity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch

class NavigationViewModel(
    val activeIdentityStateFlow: StateFlow<Identity?>,
    initialNavigationUIState: NavigationUIState,
    val nostrRepository: mobi.giza.compose.repository.NostrRepository,
    val scope: CoroutineScope,
): ViewModel() {

    companion object {
        private const val TAG = "NavigationViewModel"

        /** Broadcast statuses that mean "still on its way to a relay". */
        private val PENDING_BROADCAST_STATUSES = setOf("pending", "processing")

        fun factory(
            activeIdentity: StateFlow<Identity?>,
            initialNavigationUIState: NavigationUIState,
            nostrRepository: mobi.giza.compose.repository.NostrRepository,
            scope: CoroutineScope,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                NavigationViewModel(
                    activeIdentity,
                    initialNavigationUIState = initialNavigationUIState,
                    nostrRepository = nostrRepository,
                    scope = scope
                )
            }
        }
    }

    private val logger = Logger.withTag(TAG)

    private val _navigationUIState = MutableStateFlow(
        initialNavigationUIState
    )
    val navigationUIState = _navigationUIState.asStateFlow()

    init {
        observeProfile()
    }

    fun reportStorageIntegrityError(failure: StorageIntegrityFailure) {
        _navigationUIState.value = NavigationUIState.StorageIntegrityError(failure)
    }

    private fun updateNavigationStateUnlessIntegrityFailed(
        transform: (NavigationUIState) -> NavigationUIState,
    ) {
        _navigationUIState.getAndUpdate { current ->
            if (current is NavigationUIState.StorageIntegrityError) current else transform(current)
        }
    }

    suspend fun loadNostrProfile(startupRoute: SovereignWalletStartupRoute? = null) {
        if (_navigationUIState.value is NavigationUIState.StorageIntegrityError) return
        // Which account is "ours" is the active identity's to say, when there is one: with
        // two identities on the device, the first kind-0 row is the wrong one half the time.
        // Matched on the unsigned event's pubKey, not `profile.publicKey` -- the Profile row is
        // what the notary upserts when it *signs* the kind 0, so an account planted by
        // `signInToProfile` (or one created moments ago and not yet signed) has none, and
        // reading through it answered `Landing` for a key that had just been imported while
        // `observeProfile`, reading the same rows, answered the sync screen. Two writers to
        // one state, in whichever order the coroutines ran, and Landing pops the back stack.
        val accounts = try {
            nostrRepository.getLocalAccounts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val failure = classifyStorageIntegrityFailure(e) ?: throw e
            logger.e("Storage integrity check failed while loading local accounts: ${e.message}", e)
            reportStorageIntegrityError(failure)
            return
        }
        val identity = activeIdentityStateFlow.value
        val account = if (identity != null) {
            accounts.firstOrNull { it.unsignedNostrEvent?.pubKey == identity.nostrPublicKey }
        } else {
            accounts.firstOrNull()
        }
        val activeUserPublicKey = account?.unsignedNostrEvent?.pubKey

        if (activeUserPublicKey == null) {
            // TODO: We can just go directly to startup witout fear...
            updateNavigationStateUnlessIntegrityFailed {
                if (startupRoute != null) {
                    NavigationUIState.Landing
                } else {
                    NavigationUIState.StartupPhoenix
                }
            }
        } else if (startupRoute != null) {
            // This branch was commented out when `observeProfile` was renamed to
            // `observeLocalAccount`, which turned the whole call into a no-op for anyone who
            // already had an account: the caller had navigated to a loading screen first and then
            // nothing ever moved the user off it. Every path out of here must leave the navigation
            // state pointing somewhere. `getLocalAccounts` already joined the relations this
            // reads, so the account goes straight in rather than being fetched a second time.
            processLocalAccount(account)
        } else {
            updateNavigationStateUnlessIntegrityFailed {
                NavigationUIState.StartupPhoenix
            }
        }
    }


    private fun processLocalAccount(localAccount: LocalAccount?) {
        logger.i("processLocalAccount: $localAccount")

        // Read once: LocalAccount is giza-core's, and a property of another module's class cannot be
        // smart-cast where it is read (docs/giza-library.md, Phase 4).
        val unsignedNostrEvent = localAccount?.unsignedNostrEvent
        val broadcastNostrEventRequest = localAccount?.broadcastNostrEventRequest
        // Only a profile read off a kind 0. The indexer plants a "LOADING..." placeholder
        // for the author of any event it sees, so a key the device has met before -- a
        // contact of another profile here, say -- already has one when its nsec signs in.
        // Counted, that placeholder beside the GENESIS_AT account read as ProfileLoaded:
        // the sign-in sync was never queued, and the home screen, finding no kind 0, said
        // "Something went wrong" for good. Unresolved, it is no profile, which is what it is.
        val profile = localAccount?.profile?.takeIf { it.isResolved() }
        val nostrEvent = localAccount?.nostrEvent
        updateNavigationStateUnlessIntegrityFailed {
            if (localAccount == null) {
                logger.i("We need to be on the landing screen so user creates account")
                NavigationUIState.Landing
            } else if (unsignedNostrEvent == null) {
                logger.i("We need to be on the landing screen so user creates account")
                NavigationUIState.Landing
            } else if (localAccount.broadcastNostrEventReceipt != null) {
                logger.i("We have a broadcast receipt: ${profile}")
                NavigationUIState.ProfileLoaded(
                    publicKey = unsignedNostrEvent.pubKey
                )
            } else if (broadcastNostrEventRequest != null &&
                broadcastNostrEventRequest.status in PENDING_BROADCAST_STATUSES
            ) {
                // Must be checked BEFORE the signed-and-indexed branch below. `publishNostrEvent`
                // stamps `signedAt` and upserts the local Profile in the same transaction, so
                // that branch went true the instant the kind-0 was signed and this gate — the one
                // that exists to hold the user until the profile is actually on a relay — was
                // unreachable. A profile that lived only on the device looked fully announced.
                //
                // Deliberately scoped to in-flight statuses: once a broadcast has been marked
                // "failed" we fall through rather than park the user on a screen with no way out.
                logger.i("We have a broadcast request: ${broadcastNostrEventRequest}")
                NavigationUIState.UnannouncedProfile(
                    broadcastNostrEventRequest = broadcastNostrEventRequest
                )
            } else if (unsignedNostrEvent.signedAt != null && profile != null) {
                logger.i("We have successfully synced a profile: ${profile}")
                NavigationUIState.ProfileLoaded(
                    publicKey = unsignedNostrEvent.pubKey
                )
            }  else if (profile != null) {
                logger.i("We have a profile that needs to queued for broadcast: ${profile}")
                NavigationUIState.UnqueuedProfile(
                    profile = profile
                )
            } else if (nostrEvent != null) {
                logger.i("Nostr event with the profile needs to be indexed: ${nostrEvent}")
                NavigationUIState.UnindexedProfile(
                    nostrEvent = nostrEvent
                )
            } else if (unsignedNostrEvent.signedAt != null && localAccount.synchronizeNostrEventRequests.isEmpty()) {
                logger.i("We should request to sync profile: ${unsignedNostrEvent}")
                NavigationUIState.UnqueuedProfileSynchronization(
                    unsignedNostrEvent = unsignedNostrEvent
                )
            // `isNotEmpty`: this branch is the "a sync is already queued" case. It used to repeat
            // the predicate above verbatim, which made it dead code.
            }  else if (unsignedNostrEvent.signedAt != null && localAccount.synchronizeNostrEventRequests.isNotEmpty()) {
                logger.i("We should be syncing the profile: ${unsignedNostrEvent}")
                NavigationUIState.UnsyncedProfile(
                    unsignedNostrEvent = unsignedNostrEvent
                )
            } else {
                logger.i("We have an unsigned profile: ${unsignedNostrEvent}")
                NavigationUIState.UnsignedProfile(
                    unsignedNostrEvent = unsignedNostrEvent
                )
            }
        }
    }


    private suspend fun loadNostrProfile(activeUserPublicKey: String) {
        nostrRepository.observeLocalAccount(
            publicKey = activeUserPublicKey
        ).distinctUntilChanged().collect { localProfile ->
            processLocalAccount(localProfile)
        }
    }

    private fun observeProfile() {
        logger.i("observeProfile")
        scope.launch(Dispatchers.IO) {
            activeIdentityStateFlow.collectLatest { identity ->
                if (_navigationUIState.value is NavigationUIState.StorageIntegrityError) {
                    return@collectLatest
                }
                logger.d("Active identity: $identity")
                if (identity == null) {
                    // Nothing has been started: go and start something.
                    updateNavigationStateUnlessIntegrityFailed {
                        NavigationUIState.StartupPhoenix
                    }
                } else {
                    // The identity carries its own key, so there is no node to wait on and no
                    // "couldn't get the nostrKey" dead end. The branch that used to send a
                    // nodeless identity back to startup went with it: an identity without a
                    // node is now a kind of identity, not a wallet that has not finished
                    // starting.
                    logger.i("Observing: ${identity.nostrPublicKey}")

                    try {
                        loadNostrProfile(identity.nostrPublicKey)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val failure = classifyStorageIntegrityFailure(e) ?: throw e
                        logger.e("Storage integrity check failed while observing profile: ${e.message}", e)
                        reportStorageIntegrityError(failure)
                    }
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        logger.i("AppViewModel cleared")
    }

}