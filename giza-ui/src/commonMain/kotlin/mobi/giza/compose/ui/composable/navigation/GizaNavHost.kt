package mobi.giza.compose.ui.composable.navigation

import mobi.giza.compose.ui.extension.GizaUiExtensions
import com.vitorpamplona.quartz.nip46RemoteSigner.signer.NostrSignerRemote
import mobi.giza.compose.ui.platform.rememberPlatformLocalAuthorizer
import mobi.giza.compose.ui.composable.DevicesScreen
import mobi.giza.compose.ui.composable.LinkDeviceScreen
import mobi.giza.compose.ui.composable.navigation.routes.DevicesRoute
import mobi.giza.compose.ui.composable.navigation.routes.LinkDeviceRoute
import mobi.giza.compose.ui.view.model.DevicesViewModel
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import mobi.giza.compose.ui.composable.navigation.routes.DeliveryReceiptsRoute
import mobi.giza.compose.ui.composable.DeliveryReceiptsScreen
import mobi.giza.compose.database.repository.DeliveryReceiptSettingsStore
import mobi.giza.compose.ui.composable.DisappearingMessagesScreen
import mobi.giza.compose.database.repository.LinkPreviewSettingsStore
import mobi.giza.compose.ui.composable.navigation.routes.LinkPreviewSettingsRoute
import mobi.giza.compose.ui.composable.LinkPreviewSettingsScreen
import mobi.giza.compose.ui.composable.navigation.routes.HermesProfilesRoute
import mobi.giza.compose.ui.composable.HermesProfilesScreen
import mobi.giza.compose.ui.view.model.HermesProfilesViewModel
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.ui.composable.navigation.routes.ProposeGroupEventRoute
import mobi.giza.compose.ui.composable.ProposeGroupEventScreen
import mobi.giza.compose.ui.composable.navigation.routes.BroadcastGroupSignedEventRoute
import mobi.giza.compose.ui.composable.BroadcastGroupSignedEventScreen
import mobi.giza.compose.ui.composable.navigation.routes.AddGroupPostRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationsRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationProposalRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRoute
import mobi.giza.compose.ui.composable.navigation.routes.EditConfederationProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationChangeRoute
import mobi.giza.compose.ui.composable.ConfederationScreen
import mobi.giza.compose.ui.composable.EditConfederationProfileScreen
import mobi.giza.compose.ui.composable.ConfederationChangeScreen
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRitualRoute
import mobi.giza.compose.ui.composable.ConfederationRitualScreen
import mobi.giza.compose.ui.composable.ConfederationProposalScreen
import mobi.giza.compose.ui.composable.navigation.routes.ProposeConfederationRoute
import mobi.giza.compose.ui.composable.ConfederationsScreen
import mobi.giza.compose.ui.composable.ProposeConfederationScreen
import mobi.giza.compose.ui.composable.navigation.routes.GroupPostsRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxConversationRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxSettingsRoute
import mobi.giza.compose.ui.composable.GroupInboxScreen
import mobi.giza.compose.ui.composable.GroupInboxConversationScreen
import mobi.giza.compose.ui.composable.GroupInboxSettingsScreen
import mobi.giza.compose.ui.composable.AddGroupPostScreen
import mobi.giza.compose.ui.composable.GroupPostsScreen
import mobi.giza.compose.ui.composable.navigation.routes.EditGroupNostrProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupNostrProfileRoute
import mobi.giza.compose.ui.composable.EditGroupNostrProfileScreen
import mobi.giza.compose.ui.composable.GroupNostrProfileScreen
import mobi.giza.compose.ui.composable.navigation.routes.EditGroupRelaysRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupRelaysRoute
import mobi.giza.compose.ui.composable.EditGroupRelaysScreen
import mobi.giza.compose.ui.composable.GroupRelaysScreen
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import mobi.giza.compose.AppLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import mobi.giza.compose.GizaGlobal
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseDkgRepository
import mobi.giza.compose.database.repository.DatabaseConfederationRepository
import mobi.giza.compose.database.repository.DatabaseGroupInboxRepository
import mobi.giza.compose.database.repository.DatabaseFrostSigningRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.database.repository.DatabaseSearchRepository
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.bunker.GroupBunkerNostrConnectUri
import mobi.giza.compose.bunker.NostrConnectDeepLinks
import mobi.giza.compose.bunker.PendingNostrConnectLink
import mobi.giza.compose.notifications.NotificationTaps
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.group_bunker_paste_invalid
import mobi.giza.compose.ui.composable.widgets.dialogs.InvalidNostrConnectDialog
import mobi.giza.compose.ui.composable.widgets.dialogs.NostrConnectApprovalDialog
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.notifications.NotificationSettingsStore
import mobi.giza.compose.ui.composable.NotificationSettingsScreen
import mobi.giza.compose.ui.composable.navigation.routes.CallSettingsRoute
import mobi.giza.compose.ui.composable.navigation.routes.NotificationSettingsRoute
import mobi.giza.compose.ui.composable.ActiveProfileScreen
import mobi.giza.compose.ui.composable.AddMemberToChatRoomConfirmationScreen
import mobi.giza.compose.ui.composable.ChatRoomCreationScreen
import mobi.giza.compose.ui.composable.ChatRoomDetailScreen
import mobi.giza.compose.ui.composable.ChatRoomMessagingScreen
import mobi.giza.compose.ui.composable.CreateProfileScreen
import mobi.giza.compose.ui.composable.DkgJoinApprovalScreen
import mobi.giza.compose.ui.composable.CreateSharedKeyScreen
import mobi.giza.compose.ui.composable.DkgRitualScreen
import mobi.giza.compose.ui.composable.HomeScreen
import mobi.giza.compose.ui.composable.ImplementationPendingScreen
import mobi.giza.compose.ui.composable.KeyPackageManagementScreen
import mobi.giza.compose.ui.composable.KeyRecoveryScreen
import mobi.giza.compose.ui.composable.LandingScreen
import mobi.giza.compose.ui.composable.LoadingScreen
import mobi.giza.compose.ui.composable.NostrEventDetailScreen
import mobi.giza.compose.ui.composable.NostrSecretScreen
import mobi.giza.compose.ui.composable.RecoveryPhraseScreen
import mobi.giza.compose.ui.composable.SearchMemberToAddToChatRoomScreen
import mobi.giza.compose.ui.composable.SearchResultScreen
import mobi.giza.compose.ui.composable.SearchScreen
import mobi.giza.compose.ui.composable.SelectChatRoomMembersScreen
import mobi.giza.compose.ui.composable.SelectQuorumScreen
import mobi.giza.compose.ui.composable.ShareProfileScreen
import mobi.giza.compose.ui.composable.SignInToProfileScreen
import mobi.giza.compose.ui.composable.SocialPreconditionScreen
import mobi.giza.compose.ui.composable.SovereignWalletStartupScreen
import mobi.giza.compose.ui.composable.StorageIntegrityErrorScreen
import mobi.giza.compose.ui.composable.UnannouncedProfileScreen
import mobi.giza.compose.ui.composable.UnindexedProfileScreen
import mobi.giza.compose.ui.composable.UnqueuedProfileScreen
import mobi.giza.compose.ui.composable.UnqueuedProfileSynchronizationScreen
import mobi.giza.compose.ui.composable.UnsignedProfileScreen
import mobi.giza.compose.ui.composable.UnsyncedProfileScreen
import mobi.giza.compose.ui.composable.WriteNewNoteScreen
import mobi.giza.compose.ui.composable.navigation.routes.ActiveProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.AddMemberToChatRoomConfirmationRoute
import mobi.giza.compose.ui.composable.navigation.routes.BlankRoute
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomCreationRoute
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupSharesRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupSecretsRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupSecretRoute
import mobi.giza.compose.ui.composable.navigation.routes.StoreGroupSecretRoute
import mobi.giza.compose.ui.composable.GroupSecretsScreen
import mobi.giza.compose.ui.composable.GroupSecretScreen
import mobi.giza.compose.ui.composable.StoreGroupSecretScreen
import mobi.giza.compose.ui.composable.GroupSharesScreen
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute
import mobi.giza.compose.ui.composable.navigation.routes.CreateProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.DkgJoinApprovalRoute
import mobi.giza.compose.ui.composable.navigation.routes.CreateSharedKeyRoute
import mobi.giza.compose.ui.composable.navigation.routes.DkgRitualRoute
import mobi.giza.compose.ui.composable.navigation.routes.HomeRoute
import mobi.giza.compose.ui.composable.navigation.routes.ImplementationPendingRoute
import mobi.giza.compose.ui.composable.navigation.routes.MemberActionUnavailableRoute
import mobi.giza.compose.ui.composable.MemberActionUnavailableScreen
import mobi.giza.compose.ui.composable.navigation.routes.KeyPackageManagementRoute
import mobi.giza.compose.ui.composable.navigation.routes.KeyRecoveryRoute
import mobi.giza.compose.ui.composable.navigation.routes.LandingRoute
import mobi.giza.compose.ui.composable.navigation.routes.LoadingRoute
import mobi.giza.compose.ui.composable.navigation.routes.NostrEventDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.NostrSecretRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProfilePreviewRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProfilesRoute
import mobi.giza.compose.ui.composable.navigation.routes.RecoveryCodeRoute
import mobi.giza.compose.ui.composable.navigation.routes.RecoveryPhraseRoute
import mobi.giza.compose.ui.composable.RecoveryCodeScreen
import mobi.giza.compose.ui.composable.ProfilePreviewScreen
import mobi.giza.compose.ui.composable.ProfilesScreen
import mobi.giza.compose.ui.view.model.ProfilesViewModel
import mobi.giza.compose.identity.getAvailableWalletsMeta
import mobi.giza.compose.ui.view.model.bareKeyProfileWriter
import mobi.giza.compose.ui.view.model.recoveryCodeProfileWriter
import mobi.giza.compose.ui.composable.navigation.routes.SearchMemberToAddToChatRoomRoute
import mobi.giza.compose.ui.composable.navigation.routes.SearchResultRoute
import mobi.giza.compose.ui.composable.navigation.routes.SearchRoute
import mobi.giza.compose.ui.composable.navigation.routes.SelectChatRoomMembersRoute
import mobi.giza.compose.ui.composable.navigation.routes.SelectSubgroupAdminsRoute
import mobi.giza.compose.ui.composable.SelectSubgroupAdminsScreen
import mobi.giza.compose.ui.composable.navigation.routes.SelectQuorumRoute
import mobi.giza.compose.ui.composable.navigation.routes.ShareProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.SignInRoute
import mobi.giza.compose.ui.composable.navigation.routes.SocialPreconditionRoute
import mobi.giza.compose.ui.composable.navigation.routes.SovereignWalletStartupRoute
import mobi.giza.compose.ui.composable.navigation.routes.StorageIntegrityErrorRoute
import mobi.giza.compose.ui.composable.navigation.routes.UnannouncedProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.UnindexedProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.UnqueuedProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.UnqueuedProfileSynchronizationRoute
import mobi.giza.compose.ui.composable.navigation.routes.UnsignedProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.UnsyncedProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.WriteNewNoteRoute
import mobi.giza.compose.ui.view.model.NavigationViewModel
import mobi.giza.compose.managers.NotaryEngine
import mobi.giza.compose.ui.view.model.SovereignWalletViewModel
import mobi.giza.compose.managers.SynchronizationEngine
import mobi.giza.compose.ui.view.state.NavigationUIState
import mobi.giza.compose.ui.view.state.NostrEventDetailUIState
import mobi.giza.compose.ui.view.state.SearchUIState
import mobi.giza.compose.ui.view.state.StorageIntegrityFailure
import mobi.giza.compose.ui.view.state.classifyStorageIntegrityFailure
import mobi.giza.compose.ui.theme.NavigationMotion
import mobi.giza.compose.ui.composable.SignOutDependencies
import mobi.giza.compose.ui.composable.widgets.ProvideSigningCapability
import mobi.giza.compose.ui.theme.breakpoint
import co.touchlab.kermit.Logger
import fr.acinq.phoenix.PhoenixGlobal
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.FrostSigningScreen
import mobi.giza.compose.ui.composable.ProposalListScreen

@Composable
fun GizaNavHost(
    runtime: GizaRuntime,
    navController: NavHostController,
    /** The host's screens and navigation items (docs/giza-library.md, Phase 5). */
    ui: GizaUiExtensions = GizaUiExtensions.NONE,
) {
    val logger = Logger.withTag("GizaNavHost")

    // Off the main thread: building the database unwraps its key through the platform key store
    // and takes the key directory's lock, which on a phone is long enough to stop the loading
    // animation it would otherwise run beneath (docs/android-performance.md, Phase 1.0).
    val storageOpen by produceState<StorageOpen?>(null, runtime) {
        value = withContext(Dispatchers.IO) {
            StorageOpen(runCatching { runtime.auxDatabaseManager.auxDatabase }.exceptionOrNull())
        }
    }
    val opened = storageOpen
    if (opened == null) {
        LoadingDataIndicator()
        return
    }
    val initStorageError = opened.error?.let { err ->
        classifyStorageIntegrityFailure(err) ?: throw err
    }
    if (initStorageError != null) {
        StorageIntegrityErrorScreen(failure = initStorageError)
        return
    }

    val phoenixGlobal = runtime.phoenixGlobal

    // The process's, not this composition's: a screen's coroutine that outlives the screen is
    // the point of using it. docs/notifications-and-background-sync.md, Phase 2.
    val applicationIOScope = runtime.ioScope
    val applicationMainScope = remember { CoroutineScope(Dispatchers.Main) }

    val lifecycleOwner = LocalLifecycleOwner.current

    // Before the repositories are read: they all follow the identity this view model writes,
    // through the flow the runtime owns.
    val sovereignWalletViewModel: SovereignWalletViewModel = viewModel(
        factory = SovereignWalletViewModel.factory(
            phoenixGlobal = phoenixGlobal,
            activeIdentityState = runtime.activeIdentity,
            remoteSignerPool = runtime.remoteSignerPool,
            identityTransition = runtime::transitionActiveIdentity,
            beforeForgetIdentity = { runtime.nostrRepository.prepareForgetLocalAccount(it) },
        )
    )

    val databaseNostrRepository = runtime.nostrRepository
    val databaseChatRepository = runtime.chatRepository
    val databaseDkgRepository = runtime.dkgRepository
    val databaseFrostSigningRepository = runtime.frostSigningRepository
    val databaseConfederationRepository = runtime.confederationRepository
    val databaseGroupDmRepository = runtime.groupDmRepository
    val databaseGroupInboxRepository = runtime.groupInboxRepository
    val databaseMarmotRepository = runtime.marmotRepository
    val searchRepository = runtime.searchRepository
    val deviceGroupGateway = remember(runtime) {
        mobi.giza.compose.ui.view.state.RuntimeDeviceGroupGateway(runtime)
    }

    val navigationViewModel: NavigationViewModel =  viewModel (
        factory = NavigationViewModel.factory(
            activeIdentity = sovereignWalletViewModel.activeIdentity,
            initialNavigationUIState = NavigationUIState.Loading(),
            nostrRepository = databaseNostrRepository,
            scope = applicationIOScope
        )
    )

    // One of each per process, started on first read and never cleared.
    val notaryViewModel: NotaryEngine = runtime.notary
    val synchronizationViewModel: SynchronizationEngine = runtime.synchronization
    remember(runtime) { runtime.notifications }
    remember(runtime) { runtime.disappearing }
    remember(runtime) { runtime.files }
    remember(runtime) { runtime.calling }
    remember(runtime) { runtime.mesh }

    // TODO: Produce a synchronization UI element...

    // The one place in the app that knows whether it is on screen. Everything that holds a
    // relay connection open reads AppLifecycle rather than a lifecycle owner, because those
    // consumers are application-scoped coroutines that outlive any composition.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> runtime.enteredForeground()
                Lifecycle.Event.ON_STOP -> runtime.enteredBackground()
                else -> Unit
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(lifecycleOwner) {
        navigationViewModel.navigationUIState.collect { state ->
            when (state) {
                is NavigationUIState.Error -> {
                    navController.navigate(
                        route = ImplementationPendingRoute(
                            "Error screen"
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.StorageIntegrityError -> {
                    navController.navigate(
                        route = StorageIntegrityErrorRoute(
                            kind = state.failure.kind,
                            detail = state.failure.detail,
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.StartupPhoenix -> {
                    navController.navigate(
                        route = SovereignWalletStartupRoute
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.Loading -> {
                    navController.navigate(
                        route = LoadingRoute(
                            text = state.text
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.Landing -> {
                    navController.navigate(
                        route = LandingRoute
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.UnsignedProfile -> {
                    navController.navigate(
                        route = UnsignedProfileRoute(
                            state.unsignedNostrEvent.id
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.UnsyncedProfile -> {
                    navController.navigate(
                        route = UnsyncedProfileRoute(
                            state.unsignedNostrEvent.pubKey
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.UnqueuedProfileSynchronization -> {
                    navController.navigate(
                        route = UnqueuedProfileSynchronizationRoute(
                            unsignedNostrEventId = state.unsignedNostrEvent.id,
                            publicKey = state.unsignedNostrEvent.pubKey
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.UnindexedProfile -> {
                    navController.navigate(
                        route = UnindexedProfileRoute(
                            state.nostrEvent.id
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.UnqueuedProfile -> {
                    navController.navigate(
                        route = UnqueuedProfileRoute(
                            state.profile.nostrEventId
                        )
                    )
                }
                is NavigationUIState.UnannouncedProfile -> {
                    navController.navigate(
                        route = UnannouncedProfileRoute(
                            state.broadcastNostrEventRequest.nostrEventId
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                is NavigationUIState.ProfileLoaded -> {
                    navController.navigate(
                        route = SocialPreconditionRoute(
                            activeUserPubkey = state.publicKey
                        )
                    ) {
                        popUpTo(0)
                    }
                }
                else -> {
                    navController.navigate(
                        route = ImplementationPendingRoute(
                            "Unsupported $state"
                        )
                    ) {
                        popUpTo(0)
                    }
                }
            }
        }
    }

    // The navigation component's three items, and the two facts it needs to build their
    // routes.
    //
    // `activeUserPublicKey` is read off whichever top-level route is current -- all three
    // carry it -- rather than held here, so it cannot drift from the screen underneath.
    // The profile's metadata event id has no such source: `ActiveProfileRoute` is addressed
    // by event id and only the home screen ever knew one, so it is observed here for as
    // long as a key is signed in. One flow, cancelled and restarted when the key changes.
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val activeUserPublicKey = currentBackStackEntry?.destination?.let { destination ->
        when (TopLevelDestination.of(destination)) {
            TopLevelDestination.Messages -> currentBackStackEntry?.toRoute<HomeRoute>()?.activeUserPublicKey
            TopLevelDestination.Search -> currentBackStackEntry?.toRoute<SearchRoute>()?.activeUserPublicKey
            TopLevelDestination.Profile -> currentBackStackEntry?.toRoute<ActiveProfileRoute>()?.activeUserPublicKey
            // A host's own top-level screen carries the key too, and says where.
            null -> ui.topLevelDestinations.firstOrNull { it.isCurrent(destination) }
                ?.let { host -> currentBackStackEntry?.let(host.activeUserPublicKeyOf) }
        }
    }

    var activeProfileNostrEventId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(activeUserPublicKey) {
        val publicKey = activeUserPublicKey ?: return@LaunchedEffect
        databaseNostrRepository.observeProfileWithFollowing(publicKey).collect { profile ->
            activeProfileNostrEventId = profile?.nostrEvent?.id
        }
    }

    // What signing out of a read-only identity takes, for the two screens that offer it.
    // The tail is the nsec forget's: the device no longer holds anything for the
    // identity, so re-list -- the selector drops it -- then clear the active identity,
    // and the navigation observer sends a null identity to startup, which shows the
    // selector or, if this was the last one, Landing.
    val signOutOfReadOnlyIdentity = remember(sovereignWalletViewModel) {
        SignOutDependencies(
            activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
            forgetNostrCredential = { identity -> sovereignWalletViewModel.forgetNostrCredential(identity) },
            hideIdentityMetadata = { identity -> sovereignWalletViewModel.hideIdentityMetadata(identity) },
            logoutRemoteSigner = { identity -> (identity.remoteSigner as? NostrSignerRemote)?.logout() },
            onSignedOut = {
                sovereignWalletViewModel.forgetDefaultIdentity()
                sovereignWalletViewModel.listIdentities {
                    sovereignWalletViewModel.resetToSelector()
                }
            },
        )
    }

    // Once, above every screen: what a read-only identity may not be offered is decided
    // where the control is drawn, and this is how the control finds out.
    // The rooms with something unread, muted ones left out: a muted room counts on its own row
    // and stays off the tab. docs/notifications-and-background-sync.md, Phase 4.
    val unreadConversations by remember(activeUserPublicKey) {
        activeUserPublicKey
            ?.let { publicKey -> databaseChatRepository.observeUnreadCounts(publicKey) }
            ?.map { unread -> unread.values.count { !it.isMuted } }
            ?: flowOf(0)
    }.collectAsState(0)

    val pendingDeviceLinks by remember(activeUserPublicKey) {
        activeUserPublicKey
            ?.let { publicKey -> runtime.observePendingDeviceLinkCount(publicKey) }
            ?: flowOf(0)
    }.collectAsState(0)

    // A tapped notification's room, opened once the identity it is for is the one running.
    // One for another profile waits for that profile. docs/notifications-and-background-sync.md, Phase 6.
    LaunchedEffect(activeUserPublicKey) {
        val publicKey = activeUserPublicKey ?: return@LaunchedEffect
        NotificationTaps.pending.collect { tap ->
            if (tap == null || tap.userPublicKey != publicKey) return@collect
            NotificationTaps.consumed(tap)
            navController.navigate(
                ChatRoomMessagingRoute(activeUserPublicKey = publicKey, chatRoomId = tap.chatRoomId, relayHint = null)
            )
        }
    }

    // Incoming `nostrconnect://` deep links from Android/iOS OS intent handling wait until an
    // active signing identity is unlocked, then prompt for explicit group selection and approval.
    val activeIdentity by sovereignWalletViewModel.activeIdentity.collectAsState()
    val invalidNostrConnectFallback = stringResource(Res.string.group_bunker_paste_invalid)
    var activeDeepLink by remember { mutableStateOf<PendingNostrConnectLink?>(null) }
    var parsedDeepLinkUri by remember { mutableStateOf<GroupBunkerNostrConnectUri?>(null) }
    var deepLinkError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(activeIdentity) {
        val signedIn = activeIdentity?.takeIf { it.canSign } ?: return@LaunchedEffect
        NostrConnectDeepLinks.pending.collect { link ->
            if (link == null || activeDeepLink?.id == link.id) return@collect
            activeDeepLink = link
            GroupBunkerNostrConnectUri.parse(link.rawUri)
                .onSuccess { parsed ->
                    deepLinkError = null
                    parsedDeepLinkUri = parsed
                }
                .onFailure { err ->
                    parsedDeepLinkUri = null
                    deepLinkError = err.message ?: invalidNostrConnectFallback
                }
        }
    }

    val currentDeepLink = activeDeepLink
    val currentDeepLinkUser = activeIdentity?.takeIf { it.canSign }?.nostrPublicKey
    if (currentDeepLink != null && currentDeepLinkUser != null) {
        val parsed = parsedDeepLinkUri
        val error = deepLinkError
        when {
            parsed != null -> {
                NostrConnectApprovalDialog(
                    parsedUri = parsed,
                    groupBunkerManager = runtime.groupBunkerManager,
                    fixedChatRoomId = null,
                    activeUserPublicKey = currentDeepLinkUser,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    onConnected = {
                        NostrConnectDeepLinks.consumed(currentDeepLink)
                        activeDeepLink = null
                        parsedDeepLinkUri = null
                        deepLinkError = null
                    },
                    onDismiss = {
                        NostrConnectDeepLinks.consumed(currentDeepLink)
                        activeDeepLink = null
                        parsedDeepLinkUri = null
                        deepLinkError = null
                    },
                )
            }
            error != null -> {
                InvalidNostrConnectDialog(
                    reason = error,
                    onDismiss = {
                        NostrConnectDeepLinks.consumed(currentDeepLink)
                        activeDeepLink = null
                        parsedDeepLinkUri = null
                        deepLinkError = null
                    },
                )
            }
        }
    }

    androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {
    ProvideSigningCapability(sovereignWalletViewModel.activeIdentity) {
    GizaNavigationSuite(
        navController = navController,
        breakpoint = MaterialTheme.breakpoint,
        activeUserPublicKey = activeUserPublicKey,
        activeProfileNostrEventId = activeProfileNostrEventId,
        unreadConversations = unreadConversations,
        pendingDeviceLinks = pendingDeviceLinks,
        hostDestinations = ui.topLevelDestinations,
    ) {
        NavHost(
            navController = navController,
            startDestination = LoadingRoute(),
            // All 43 routes at once, which is the point: navigation-compose's default is
            // `fadeIn(tween(700))` in its own internals, so before this the app's
            // transitions were a library's literal rather than a decision, and roughly
            // three times M3's duration for a full-screen change. These come from the
            // theme's MotionScheme and collapse to a fade when the platform asks for
            // reduced motion.
            enterTransition = NavigationMotion.enter(),
            exitTransition = NavigationMotion.exit(),
            popEnterTransition = NavigationMotion.popEnter(),
            popExitTransition = NavigationMotion.popExit(),
        ) {
            // The host's screens, beside the library's.
            ui.destinations(this, navController)

            composable<SovereignWalletStartupRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SovereignWalletStartupRoute>()

                SovereignWalletStartupScreen(
                    sovereignWalletViewModel = sovereignWalletViewModel,
                    nostrRepository = databaseNostrRepository,
                    // No seed on this device, so there is no wallet to start: the user has to make or
                    // restore one, and that lives behind the landing screen. This used to park them on
                    // a loading screen with nothing left to load.
                    onNavigateToWalletLandingPage = {
                        navController.navigate(
                            route = LandingRoute
                        ) {
                            popUpTo(0)
                        }
                    },
                    onSuccessfulStartup = {
                        applicationIOScope.launch {
                            navigationViewModel.loadNostrProfile(route)
                        }
                    },
                    onNavigateToSignIn = {
                        navController.navigate(route = SignInRoute)
                    },
                    onNavigateToCreateProfile = {
                        navController.navigate(route = CreateProfileRoute(withBackup = false))
                    },
                    forceWalletId = null,
                    onStorageIntegrityError = navigationViewModel::reportStorageIntegrityError,
                )
            }
            composable<StorageIntegrityErrorRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<StorageIntegrityErrorRoute>()
                StorageIntegrityErrorScreen(
                    failure = StorageIntegrityFailure(
                        kind = route.failureKind,
                        detail = route.detail,
                    ),
                )
            }
            composable<LoadingRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<LoadingRoute>()

                LoadingScreen(
                    text = route.text
                )
            }
            composable<LandingRoute> {
                LandingScreen(
                    onNavigateToLearnMore = {
                        navController.navigate(
                            route = ImplementationPendingRoute(
                                "Learn more"
                            )
                        )
                    },
                    onNavigateToSignIn = {
                        navController.navigate(
                            route = SignInRoute
                        )
                    },
                    // The first profile on a device is the one with a backup to write down.
                    onNavigateToCreateProfile = {
                        navController.navigate(
                            route = CreateProfileRoute(withBackup = true)
                        )
                    }
                )
            }
            composable<CreateProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<CreateProfileRoute>()
                CreateProfileScreen(
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    nostrRepository = databaseNostrRepository,
                    marmotRepository = databaseMarmotRepository,
                    // A recovery code from Landing, a bare key from inside: the screen does not
                    // know which. See docs/multiple-profiles.md, Phase 5, and
                    // docs/recovery-code-v3.md, Phase 7.
                    newProfile = if (route.withBackup) sovereignWalletViewModel.recoveryCodeProfileWriter() else sovereignWalletViewModel.bareKeyProfileWriter(),
                    // The sign-in tail, with the popUpTo(0) it always had there: back from the
                    // new profile's startup must not return to a form whose secret is already
                    // on disk. The account rows are in the database before this runs, so the
                    // machine finds them the moment the identity is activated.
                    onProfileCreated = { walletId ->
                        sovereignWalletViewModel.loadSovereignData(walletId)
                        sovereignWalletViewModel.listIdentities {
                            sovereignWalletViewModel.switchToIdentity(walletId)
                            navController.navigate(
                                route = SovereignWalletStartupRoute
                            ) {
                                popUpTo(0)
                            }
                        }
                    },
                )
            }
            composable<ChatRoomCreationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ChatRoomCreationRoute>()

                ChatRoomCreationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    onNavigateToRoute = { selectMembersRoute ->
                        navController.navigate(
                            selectMembersRoute
                        )
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<SelectChatRoomMembersRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SelectChatRoomMembersRoute>()

                SelectChatRoomMembersScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    name = route.name,
                    description = route.description,
                    nostrRepository = databaseNostrRepository,
                    onNavigateToRoute = { selectQuorumRoute ->
                        navController.navigate(
                            selectQuorumRoute
                        )
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<SelectSubgroupAdminsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SelectSubgroupAdminsRoute>()

                SelectSubgroupAdminsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    parentChatRoomId = route.parentChatRoomId,
                    retrying = route.retrying,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    chatRepository = databaseChatRepository,
                    dkgRepository = databaseDkgRepository,
                    onNavigateToRoute = { nextRoute ->
                        navController.navigate(route = nextRoute)
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<CreateSharedKeyRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<CreateSharedKeyRoute>()

                CreateSharedKeyScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    chatRepository = databaseChatRepository,
                    dkgRepository = databaseDkgRepository,
                    // Replaces this screen with the ceremony, whether it was just
                    // opened or one running under the same name was handed back, so
                    // back from the ceremony goes
                    // wherever the member came from rather than to a second offer.
                    onCeremonyOpened = { dkgSessionId ->
                        navController.navigate(
                            DkgRitualRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                chatRoomId = route.chatRoomId,
                                dkgSessionId = dkgSessionId
                            )
                        ) {
                            popUpTo<CreateSharedKeyRoute> { inclusive = true }
                        }
                    },
                    onNavigateBack = { navController.popBackStack() },
                    retrying = route.retrying,
                )
            }
            composable<DkgRitualRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<DkgRitualRoute>()

                DkgRitualScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    dkgSessionId = route.dkgSessionId,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    chatRepository = databaseChatRepository,
                    dkgRepository = databaseDkgRepository,
                    onNavigateToRoute = { approvalRoute ->
                        navController.navigate(route = approvalRoute)
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<DkgJoinApprovalRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<DkgJoinApprovalRoute>()

                DkgJoinApprovalScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    dkgSessionId = route.dkgSessionId,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    chatRepository = databaseChatRepository,
                    dkgRepository = databaseDkgRepository,
                    onDone = { navController.popBackStack() }
                )
            }
            composable<SelectQuorumRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SelectQuorumRoute>()

                SelectQuorumScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    name = route.name,
                    description = route.description,
                    memberPublicKeys = route.memberPublicKeys,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    dkgRepository = databaseDkgRepository,
                    onNavigateToRoute = { chatRoomResultRoute ->
                        navController.navigate(
                            chatRoomResultRoute
                        ) {
                            // Drop every creation step: backing out of the new chat should land
                            // on whatever the user was doing before, not back in the form.
                            popUpTo(
                                ChatRoomCreationRoute(
                                    activeUserPublicKey = route.activeUserPublicKey
                                )
                            ) {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<WriteNewNoteRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<WriteNewNoteRoute>()
                WriteNewNoteScreen(
                    replyToNostrEventId = route.inReplyToEventId,
                    activeUserPublicKey = route.activeUserPublicKey,
                    quotedNostrEventId = route.quotedEventId,
                    onNostrEventPublished = {
                        applicationMainScope.launch {
                            navController.popBackStack()
                        }
                    },
                    onNavigateToNostrEvent = { hexKey ->
                        navController.navigate(
                            route = NostrEventDetailRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                nostrEventId = hexKey
                            )
                        )
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    nostrRepository = databaseNostrRepository
                )
            }
            composable<SignInRoute> {
                SignInToProfileScreen(
                    nostrRepository = databaseNostrRepository,
                    writeNostrKey = { privateKey -> sovereignWalletViewModel.writeNostrKey(privateKey) },
                    writeNostrPublicKey = { publicKey -> sovereignWalletViewModel.writeNostrPublicKey(publicKey) },
                    writeRecoveryPhrase = { words, onWritten, onError ->
                        sovereignWalletViewModel.writeSeed(
                            words,
                            isRestoringWallet = true,
                            onSeedWritten = onWritten,
                            onSeedWriteError = onError,
                        )
                    },
                    writeRecoveryCode = { code -> sovereignWalletViewModel.writeRecoveryCode(code) },
                    writeRemoteSigner = { config -> sovereignWalletViewModel.writeRemoteSigner(config) },
                    connectBunkerUri = { uri -> runtime.remoteSignerPool.connectBunkerUri(uri) },
                    startNostrConnectPairing = { relays -> runtime.remoteSignerPool.startNostrConnectPairing(relays) },
                    connectNip55Signer = if (mobi.giza.compose.identity.remote.isNip55SignerAvailable()) {
                        { mobi.giza.compose.identity.remote.connectNip55Signer() }
                    } else {
                        null
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    // The tail the create flow uses after writeSeed: re-list, select, go to
                    // startup. Startup finds the new identity, activates it, and the navigation
                    // machine takes it from the placeholder account the sign-in planted. The
                    // form is popped so that back does not return to a field holding a secret.
                    //
                    // The navigate here looks redundant with the observer's -- switching clears
                    // the identity, and a null identity is StartupPhoenix, which the observer
                    // above navigates to with the same popUpTo(0). It is not: the navigation
                    // state is a StateFlow, and an update to a state equal to the current one
                    // emits nothing. This is what guarantees the stack moves even on the day
                    // the state does not. Leave both.
                    onSignedIn = { walletId ->
                        sovereignWalletViewModel.loadSovereignData(walletId)
                        sovereignWalletViewModel.listIdentities {
                            sovereignWalletViewModel.switchToIdentity(walletId)
                            navController.navigate(
                                route = SovereignWalletStartupRoute
                            ) {
                                popUpTo(0)
                            }
                        }
                    },
                )
            }
            composable<UnsignedProfileRoute> { backStackEntry ->
                backStackEntry.toRoute<UnsignedProfileRoute>()

                UnsignedProfileScreen()
            }
            composable<UnsyncedProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<UnsyncedProfileRoute>()
                val identities by sovereignWalletViewModel.availableIdentities.collectAsState()
                UnsyncedProfileScreen(
                    unsyncedProfilePublicKey = route.publicKey,
                    nostrRepository = databaseNostrRepository,
                    signOut = signOutOfReadOnlyIdentity,
                    // Another profile to go to, when there is one; the switcher has a back
                    // button, so this screen is still there if the user changes their mind.
                    onSwitchProfile = if (identities.size > 1) {
                        { navController.navigate(route = ProfilesRoute) }
                    } else null,
                )
            }
            composable<UnqueuedProfileSynchronizationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<UnqueuedProfileSynchronizationRoute>()
                UnqueuedProfileSynchronizationScreen(
                    unsignedNostrEventId = route.unsignedNostrEventId,
                    profilePublicKey = route.publicKey,
                    nostrRepository = databaseNostrRepository
                )
            }
            composable<UnindexedProfileRoute> {
                UnindexedProfileScreen()
            }
            composable<UnqueuedProfileRoute> {
                UnqueuedProfileScreen()
            }
            composable<UnannouncedProfileRoute> { backStackEntry ->
                backStackEntry.toRoute<UnannouncedProfileRoute>()

                UnannouncedProfileScreen()
            }
            composable<SocialPreconditionRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SocialPreconditionRoute>()
                SocialPreconditionScreen(
                    onNavigateToSkipForNow = {
                        navController.skipInviteForNow(route.activeUserPubkey)
                    },
                    onNavigateToInviteFriend = {
                        navController.navigate(
                            route = ImplementationPendingRoute(
                                "Invite friend"
                            )
                        )
                    },
                    onNavigateToViewInvites = {
                        navController.navigate(
                            route = ImplementationPendingRoute(
                                "View invites"
                            )
                        )
                    }
                )
            }
            composable<HomeRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<HomeRoute>()
                HomeScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    onNavigateToRoute = { eventRoute ->
                        navController.navigate(
                            route = eventRoute
                        )
                    },
                    onNavigateToChatRoomCreation = {
                        navController.navigate(
                            route = ChatRoomCreationRoute(
                                activeUserPublicKey = route.activeUserPublicKey
                            )
                        )
                    },
                    onNavigateToDirectMessageDetail = { chatRoomDetailRoute ->
                        navController.navigate(
                            route = chatRoomDetailRoute
                        )
                    },
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    dkgRepository = databaseDkgRepository,
                )
            }
            composable<BlankRoute> {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    // Nothing is drawn on it, so this is a backdrop rather than a surface
                    // carrying content. `scrim` is the role for that, and is #000000 in every
                    // one of this app's schemes -- so the pixels are unchanged and the value
                    // now moves with the theme instead of standing outside it.
                    color = MaterialTheme.colorScheme.scrim
                ) {

                }
            }
            composable<ActiveProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ActiveProfileRoute>()

                val activeIdentityState by sovereignWalletViewModel.activeIdentity.collectAsState()
                ActiveProfileScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    nostrEventId = route.nostrEventId,
                    nostrRepository = databaseNostrRepository,
                    supportsDeviceGroups = activeIdentityState?.supportsDeviceGroups == true,
                    pendingDeviceLinks = pendingDeviceLinks,
                    nearbyAvailable = runtime.mesh.status.collectAsState().value != mobi.giza.compose.mesh.MeshStatus.Unavailable,
                    hostProfileActions = ui.profileActions,
                    onNavigateToHostRoute = { navController.navigate(it) },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToRoute = { route ->
                        navController.navigate(
                            route = route
                        )
                    },
                    signOut = signOutOfReadOnlyIdentity,
                )
            }
            composable<ShareProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ShareProfileRoute>()

                ShareProfileScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    nostrEventId = route.nostrEventId,
                    nostrRepository = databaseNostrRepository,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToRoute = { route ->
                        navController.navigate(
                            route = route
                        )
                    }
                )
            }
            composable<KeyPackageManagementRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<KeyPackageManagementRoute>()

                KeyPackageManagementScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    nostrEventId = route.nostrEventId,
                    marmotRepository = databaseMarmotRepository,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToRoute = { route ->
                        navController.navigate(
                            route = route
                        )
                    }
                )
            }
            composable<ProfilesRoute> {
                val profilesViewModel: ProfilesViewModel = viewModel(
                    factory = ProfilesViewModel.factory(
                        listWalletState = sovereignWalletViewModel.listWalletState,
                        availableIdentities = sovereignWalletViewModel.availableIdentities,
                        activeIdentity = sovereignWalletViewModel.activeIdentity,
                        walletsMetadata = getAvailableWalletsMeta(phoenixGlobal),
                        nostrRepository = databaseNostrRepository,
                    ),
                )
                ProfilesScreen(
                    viewModel = profilesViewModel,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    // The switch is the whole of it: the observer above sends the null
                    // identity to startup, and startup opens the one named.
                    onSwitch = { walletId ->
                        sovereignWalletViewModel.switchToIdentity(walletId)
                    },
                    onRetry = {
                        sovereignWalletViewModel.listIdentities {}
                    },
                    onSignIn = {
                        navController.navigate(route = SignInRoute)
                    },
                    onCreateProfile = {
                        navController.navigate(route = CreateProfileRoute(withBackup = false))
                    },
                )
            }
            composable<NotificationSettingsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<NotificationSettingsRoute>()
                NotificationSettingsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    store = remember(runtime) { NotificationSettingsStore(runtime.auxDatabaseManager.auxDatabase) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<DeliveryReceiptsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<DeliveryReceiptsRoute>()
                DeliveryReceiptsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    store = remember(runtime) { DeliveryReceiptSettingsStore(runtime.auxDatabaseManager.auxDatabase) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<mobi.giza.compose.ui.composable.navigation.routes.NearbySettingsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.NearbySettingsRoute>()
                val identity by runtime.activeIdentity.collectAsState()
                mobi.giza.compose.ui.composable.nearby.NearbySettingsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    store = runtime.meshSettings,
                    status = runtime.mesh.status,
                    remoteSigner = identity?.let { !it.hasLocalSecret } ?: false,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenPeople = { navController.navigate(mobi.giza.compose.ui.composable.navigation.routes.NearbyPeopleRoute(route.activeUserPublicKey)) },
                    persistenceScope = runtime.ioScope,
                )
            }
            composable<mobi.giza.compose.ui.composable.navigation.routes.NearbyPeopleRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.NearbyPeopleRoute>()
                mobi.giza.compose.ui.composable.nearby.NearbyPeopleScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    mesh = runtime.mesh,
                    onOpenConversation = { fingerprint ->
                        navController.navigate(mobi.giza.compose.ui.composable.navigation.routes.BitchatConversationRoute(route.activeUserPublicKey, fingerprint))
                    },
                    onOpenPublicRoom = { navController.navigate(mobi.giza.compose.ui.composable.navigation.routes.NearbyRoomRoute(route.activeUserPublicKey)) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<mobi.giza.compose.ui.composable.navigation.routes.BitchatConversationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.BitchatConversationRoute>()
                mobi.giza.compose.ui.composable.nearby.BitchatConversationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    fingerprint = route.fingerprint,
                    mesh = runtime.mesh,
                    onNavigateBack = { navController.popBackStack() },
                    persistenceScope = runtime.ioScope,
                )
            }
            composable<mobi.giza.compose.ui.composable.navigation.routes.NearbyRoomRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.NearbyRoomRoute>()
                mobi.giza.compose.ui.composable.nearby.NearbyRoomScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    mesh = runtime.mesh,
                    onNavigateBack = { navController.popBackStack() },
                    persistenceScope = runtime.ioScope,
                )
            }
            composable<CallSettingsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<CallSettingsRoute>()
                mobi.giza.compose.ui.composable.calls.CallSettingsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    store = runtime.callSettings,
                    onNavigateBack = { navController.popBackStack() },
                    persistenceScope = runtime.ioScope,
                )
            }
            composable<LinkPreviewSettingsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<LinkPreviewSettingsRoute>()
                LinkPreviewSettingsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    store = remember(runtime) { LinkPreviewSettingsStore(runtime.auxDatabaseManager.auxDatabase) },
                    onNavigateBack = { navController.popBackStack() },
                    persistenceScope = runtime.ioScope,
                )
            }
            composable<DisappearingMessagesRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<DisappearingMessagesRoute>()
                DisappearingMessagesScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    store = remember(runtime) { DisappearingSettingsStore(runtime.auxDatabaseManager.auxDatabase) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<KeyRecoveryRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<KeyRecoveryRoute>()

                KeyRecoveryScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToRoute = { route ->
                        navController.navigate(
                            route = route
                        )
                    }
                )
            }
            composable<RecoveryPhraseRoute> {
                RecoveryPhraseScreen(
                    phoenixGlobal = phoenixGlobal,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<RecoveryCodeRoute> {
                RecoveryCodeScreen(
                    phoenixGlobal = phoenixGlobal,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    // Every code profile is also its 24 words, which the phrase screen reads
                    // from seed.dat when the codes file cannot be.
                    onShowRecoveryPhrase = {
                        navController.navigate(RecoveryPhraseRoute)
                    },
                )
            }
            composable<NostrSecretRoute> {
                NostrSecretScreen(
                    phoenixGlobal = phoenixGlobal,
                    activeIdentityStateFlow = sovereignWalletViewModel.activeIdentity,
                    nostrRepository = databaseNostrRepository,
                    forgetNostrCredential = { identity -> sovereignWalletViewModel.forgetNostrCredential(identity) },
                    hideIdentityMetadata = { identity -> sovereignWalletViewModel.hideIdentityMetadata(identity) },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    // The device no longer holds the key. Re-list so the selector drops it,
                    // then clear the active identity: the navigation observer sends a null
                    // identity to startup, which shows the selector -- or Landing, if this
                    // was the last one.
                    onForgotten = {
                        sovereignWalletViewModel.forgetDefaultIdentity()
                        sovereignWalletViewModel.listIdentities {
                            sovereignWalletViewModel.resetToSelector()
                        }
                    },
                )
            }
            composable<ChatRoomMessagingRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ChatRoomMessagingRoute>()

                ChatRoomMessagingScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    initialThreadRootEventId = route.threadRootEventId,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    dkgRepository = databaseDkgRepository,
                    onNavigateToRouteAndPopUpInclusive = { chatRoomDetailRoute ->
                        navController.navigate(
                            route = chatRoomDetailRoute
                        ) {
                            popUpTo(route) {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateToRoute = { actionRoute ->
                        navController.navigate(
                            route = actionRoute
                        )
                    },
                    // A pushed route, unlike the same screen inside the home screen's
                    // detail pane, so there is something to pop.
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<ChatRoomDetailRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ChatRoomDetailRoute>()

                ChatRoomDetailScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    groupBunkerManager = runtime.groupBunkerManager,
                    onNavigateToRoute = { actionRoute ->
                        navController.navigate(
                            route = actionRoute
                        )
                    },
                    onPopBackToRoute = { popRoute ->
                        navController.popBackStack(
                            route = popRoute,
                            inclusive = false
                        )
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            // Secrets stored with the group: docs/group-stored-secrets.md, Phases 8 and 9.
            composable<GroupSecretsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupSecretsRoute>()

                GroupSecretsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    storedSecretRepository = runtime.storedSecretRepository,
                    groupBunkerManager = runtime.groupBunkerManager,
                    onNavigateToRoute = { next -> navController.navigate(route = next) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<StoreGroupSecretRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<StoreGroupSecretRoute>()

                StoreGroupSecretScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    nostrRepository = databaseNostrRepository,
                    storedSecretRepository = runtime.storedSecretRepository,
                    onNavigateToRouteAndPopUpInclusive = { next ->
                        // Replace the composer, so back returns to the list rather than to a
                        // secret already sent.
                        navController.navigate(route = next) {
                            popUpTo<StoreGroupSecretRoute> { inclusive = true }
                        }
                    },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<GroupSecretRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupSecretRoute>()

                GroupSecretScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    secretId = route.secretId,
                    chatRepository = databaseChatRepository,
                    nostrRepository = databaseNostrRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    storedSecretRepository = runtime.storedSecretRepository,
                    groupBunkerManager = runtime.groupBunkerManager,
                    onNavigateToRoute = { next -> navController.navigate(route = next) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<GroupSharesRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupSharesRoute>()

                GroupSharesScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { actionRoute ->
                        navController.navigate(
                            route = actionRoute
                        )
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<SearchMemberToAddToChatRoomRoute> {  backStackEntry ->
                val route = backStackEntry.toRoute<SearchMemberToAddToChatRoomRoute>()

                SearchMemberToAddToChatRoomScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { chatRoomDetailRoute ->
                        navController.navigate(
                            route = chatRoomDetailRoute
                        )
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                )
            }
            composable<AddMemberToChatRoomConfirmationRoute> {  backStackEntry ->
                val route = backStackEntry.toRoute<AddMemberToChatRoomConfirmationRoute>()

                AddMemberToChatRoomConfirmationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    profilePublicKey = route.profilePublicKey,
                    relayHint = route.relayHint,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    onInviteSent = {
                        navController.popBackStack(
                            route = SearchMemberToAddToChatRoomRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                chatRoomId = route.chatRoomId,
                                relayHint = route.relayHint
                            ),
                            inclusive = true
                        )
                    },
                    // Back is to the search, not past it: a member who picked the wrong
                    // person wants the list again, not the room.
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                )
            }
            composable<FrostSigningRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<FrostSigningRoute>()
                val authorizer = rememberPlatformLocalAuthorizer(
                    platformContext = runtime.gizaGlobal.platformContext,
                    currentAccountPublicKey = { runtime.activeIdentity.value?.nostrPublicKey },
                )

                FrostSigningScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    sessionId = route.sessionId,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    confederationRepository = databaseConfederationRepository,
                    deviceGroupGateway = deviceGroupGateway,
                    authorizer = authorizer,
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<ProposalListRoute>(typeMap = routeTypeMap) { backStackEntry ->
                val route = backStackEntry.toRoute<ProposalListRoute>()

                ProposalListScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToRoute = { signingRoute ->
                        navController.navigate(route = signingRoute)
                    },
                    initialFilter = route.filter,
                    keyId = route.keyId,
                )
            }
            composable<SearchRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SearchRoute>()

                SearchScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    initialSearchUIState = SearchUIState.Prompt,
                    nostrRepository = databaseNostrRepository,
                    searchRepository = searchRepository,
                    onNavigateToProfile = { route ->
                        navController.navigate(
                            route = route
                        )
                    },
                    onNavigateToSearchResult = { route ->
                        navController.navigate(
                            route = route
                        )
                    }
                )
            }
            composable<SearchResultRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<SearchResultRoute>()

                SearchResultScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    searchQuery = route.query,
                    nostrRepository = databaseNostrRepository,
                    searchRepository = searchRepository,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToEvent = { route ->
                        navController.navigate(
                            route = route
                        )
                    }
                )
            }
            composable<NostrEventDetailRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<NostrEventDetailRoute>()

                NostrEventDetailScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    initialNostrEventDetailUIState = NostrEventDetailUIState.Loading,
                    nostrEventId = route.nostrEventId,
                    nostrRepository = databaseNostrRepository,
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                    onNavigateToEvent = { route ->
                        navController.navigate(
                            route = route
                        )
                    },
                    onNavigateToWriteAReply = { nostrEventId ->
                        navController.navigate(
                            route = WriteNewNoteRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                inReplyToEventId = nostrEventId
                            )
                        )
                    },
                    onNavigateToEditProfile = {
                        navController.navigate(
                            route = ImplementationPendingRoute(
                                "Edit profile"
                            )
                        )
                    },
                    onNavigateToQuoteNostrEvent = { nostrEventId ->
                        navController.navigate(
                            route = WriteNewNoteRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                quotedEventId = nostrEventId
                            )
                        )
                    },
                    onNavigateToDirectMessage = { chatRoom ->
                        navController.navigate(
                            route = chatRoom
                        ) {
                            popUpTo(route) {
                                inclusive = true
                            }
                        }
                    },
                )
            }
            composable<ProfilePreviewRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ProfilePreviewRoute>()

                ProfilePreviewScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    profilePublicKey = route.profilePublicKey,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    // The room replaces the preview, as it replaces the profile detail
                    // above: back from a chat is the list, not the person it was started
                    // from.
                    onStartChat = { chatRoom ->
                        navController.navigate(
                            route = chatRoom
                        ) {
                            popUpTo(route) {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                )
            }
            composable<MemberActionUnavailableRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<MemberActionUnavailableRoute>()

                MemberActionUnavailableScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    memberPublicKey = route.memberPublicKey,
                    action = route.memberAction,
                    nostrRepository = databaseNostrRepository,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                )
            }
            // The group's nostr profile: docs/group-nostr-profile-and-posts.md.
            composable<GroupNostrProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupNostrProfileRoute>()

                GroupNostrProfileScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { actionRoute ->
                        navController.navigate(route = actionRoute)
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<EditGroupNostrProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<EditGroupNostrProfileRoute>()

                EditGroupNostrProfileScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        // Replace the form so back returns to the profile rather
                        // than to an edit whose proposal has already gone out.
                        navController.navigate(route = signingRoute) {
                            popUpTo<EditGroupNostrProfileRoute> {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            // The group's relay lists: docs/group-nostr-profile-and-posts.md, D1.
            composable<GroupRelaysRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupRelaysRoute>()

                GroupRelaysScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { actionRoute ->
                        navController.navigate(route = actionRoute)
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<EditGroupRelaysRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<EditGroupRelaysRoute>()

                EditGroupRelaysScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        // Replace the form so back returns to the lists rather than
                        // to an edit whose proposal has already gone out.
                        navController.navigate(route = signingRoute) {
                            popUpTo<EditGroupRelaysRoute> {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            // Where a group receives direct messages: docs/group-threshold-ecdh.md, D8.
            composable<mobi.giza.compose.ui.composable.navigation.routes.GroupDmSetupRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.GroupDmSetupRoute>()

                mobi.giza.compose.ui.composable.GroupDmSetupScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    groupDmRepository = databaseGroupDmRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        navController.navigate(route = signingRoute) {
                            popUpTo(route) { inclusive = true }
                        }
                    },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            // A group's direct messages: docs/group-threshold-ecdh.md, Phase 8.
            composable<mobi.giza.compose.ui.composable.navigation.routes.GroupDmListRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.GroupDmListRoute>()

                mobi.giza.compose.ui.composable.GroupDmListScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    groupDmRepository = databaseGroupDmRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<mobi.giza.compose.ui.composable.navigation.routes.GroupDmConversationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<mobi.giza.compose.ui.composable.navigation.routes.GroupDmConversationRoute>()

                mobi.giza.compose.ui.composable.GroupDmConversationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    conversationId = route.conversationId,
                    recipients = route.recipients,
                    chatRepository = databaseChatRepository,
                    groupDmRepository = databaseGroupDmRepository,
                    onNavigateBack = { navController.popBackStack() },
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                )
            }
            // A group's confederations: docs/confederation.md.
            composable<ConfederationsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ConfederationsRoute>()

                ConfederationsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<ConfederationProposalRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ConfederationProposalRoute>()

                ConfederationProposalScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    proposalId = route.proposalId,
                    chatRepository = databaseChatRepository,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<ConfederationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ConfederationRoute>()

                ConfederationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    confederationId = route.confederationId,
                    chatRepository = databaseChatRepository,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<EditConfederationProfileRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<EditConfederationProfileRoute>()

                EditConfederationProfileScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    confederationId = route.confederationId,
                    chatRepository = databaseChatRepository,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        // Replace the form so back returns to the confederation rather than to
                        // an edit whose proposal has already gone to the group.
                        navController.navigate(route = signingRoute) {
                            popUpTo<EditConfederationProfileRoute> { inclusive = true }
                        }
                    },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<ConfederationChangeRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ConfederationChangeRoute>()

                ConfederationChangeScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    changeId = route.changeId,
                    chatRepository = databaseChatRepository,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<ConfederationRitualRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ConfederationRitualRoute>()

                ConfederationRitualScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    proposalId = route.proposalId,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable<ProposeConfederationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ProposeConfederationRoute>()

                ProposeConfederationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    chatRepository = databaseChatRepository,
                    nostrRepository = databaseNostrRepository,
                    confederationRepository = databaseConfederationRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        // Replace the form: back from the session returns to the list, not
                        // to a proposal that has already gone out.
                        navController.navigate(route = signingRoute) {
                            popUpTo<ProposeConfederationRoute> { inclusive = true }
                        }
                    },
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            // The group's posts: docs/group-nostr-profile-and-posts.md.
            composable<GroupPostsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupPostsRoute>()

                GroupPostsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    onNavigateToRoute = { actionRoute ->
                        navController.navigate(route = actionRoute)
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            // The group's inbox (docs/group-inbox.md, Phase 7).
            composable<GroupInboxRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupInboxRoute>()
                GroupInboxScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    inboxRepository = databaseGroupInboxRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<GroupInboxConversationRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupInboxConversationRoute>()
                GroupInboxConversationScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    conversationId = route.conversationId,
                    chatRepository = databaseChatRepository,
                    inboxRepository = databaseGroupInboxRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<GroupInboxSettingsRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<GroupInboxSettingsRoute>()
                GroupInboxSettingsScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    chatRepository = databaseChatRepository,
                    inboxRepository = databaseGroupInboxRepository,
                    onNavigateToRoute = { actionRoute -> navController.navigate(route = actionRoute) },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<AddGroupPostRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<AddGroupPostRoute>()

                AddGroupPostScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    confederationId = route.confederationId,
                    signAs = route.signAs,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        // Replace the composer so back returns to the posts rather
                        // than to a draft whose proposal has already gone out.
                        navController.navigate(route = signingRoute) {
                            popUpTo<AddGroupPostRoute> {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            // A group-signed event, sent to relays: docs/group-nostr-profile-and-posts.md.
            composable<BroadcastGroupSignedEventRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<BroadcastGroupSignedEventRoute>()

                BroadcastGroupSignedEventScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    signedEventId = route.signedEventId,
                    chatRepository = databaseChatRepository,
                    // Handed the pool itself rather than a queue to write to: a
                    // group-signed event must not become a `NostrEvent` row, and
                    // the queue hangs off one (D7). See
                    // `BroadcastGroupSignedEventViewModel`.
                    publishTransport = synchronizationViewModel.relaysSocketManager,
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            // An unsigned event, pasted for the group to sign: D9 of
            // docs/group-nostr-profile-and-posts.md.
            composable<ProposeGroupEventRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<ProposeGroupEventRoute>()

                ProposeGroupEventScreen(
                    activeUserPublicKey = route.activeUserPublicKey,
                    chatRoomId = route.chatRoomId,
                    relayHint = route.relayHint,
                    signAs = route.signAs,
                    chatRepository = databaseChatRepository,
                    frostSigningRepository = databaseFrostSigningRepository,
                    onNavigateToRouteAndPopUpInclusive = { signingRoute ->
                        // Replace the paste so back returns to the group rather
                        // than to an event whose proposal has already gone out.
                        navController.navigate(route = signingRoute) {
                            popUpTo<ProposeGroupEventRoute> {
                                inclusive = true
                            }
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    }
                )
            }
            composable<HermesProfilesRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<HermesProfilesRoute>()
                val hermesViewModel: HermesProfilesViewModel = viewModel(
                    factory = HermesProfilesViewModel.factory(
                        signerProvider = { runtime.activeIdentity.value?.signer },
                        transport = runtime.hermesClient,
                        endpointStore = runtime.hermesEndpointStore,
                        initialAllowedUsers = route.prefillAllowedUsersCsv.ifBlank { route.activeUserPublicKey },
                        initialAllowedGroups = route.groupChatRoomId.orEmpty(),
                        initialRelays = route.prefillRelaysCsv,
                    )
                )

                HermesProfilesScreen(
                    viewModel = hermesViewModel,
                    groupChatRoomId = route.groupChatRoomId,
                    onStartDirectMessage = { agentPubkey ->
                        navController.navigate(
                            ProfilePreviewRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                profilePublicKey = agentPubkey,
                            )
                        )
                    },
                    onInviteToGroup = route.groupChatRoomId?.let { roomId ->
                        { agentPubkey ->
                            navController.navigate(
                                AddMemberToChatRoomConfirmationRoute(
                                    activeUserPublicKey = route.activeUserPublicKey,
                                    chatRoomId = roomId,
                                    profilePublicKey = agentPubkey,
                                    relayHint = route.relayHint,
                                )
                            )
                        }
                    },
                    onNavigateBack = {
                        navController.popBackStack()
                    },
                )
            }
            composable<DevicesRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<DevicesRoute>()
                val devicesViewModel: DevicesViewModel = viewModel(
                    factory = DevicesViewModel.factory(route.activeUserPublicKey, runtime),
                )
                val authorizer = rememberPlatformLocalAuthorizer(
                    platformContext = runtime.gizaGlobal.platformContext,
                    currentAccountPublicKey = { runtime.activeIdentity.value?.nostrPublicKey },
                )

                DevicesScreen(
                    viewModel = devicesViewModel,
                    authorizer = authorizer,
                    onOpenLinkDevice = {
                        navController.navigate(
                            LinkDeviceRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                incomingSessionId = null,
                            ),
                        )
                    },
                    onOpenIncomingRequest = { sessionId ->
                        navController.navigate(
                            LinkDeviceRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                incomingSessionId = sessionId,
                            ),
                        )
                    },
                    onOpenRotateRoomShares = { chatRoomId ->
                        navController.navigate(
                            GroupSharesRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                chatRoomId = chatRoomId,
                                relayHint = null,
                            ),
                        )
                    },
                    onOpenReviewRemoteSigning = { chatRoomId, sessionId ->
                        navController.navigate(
                            FrostSigningRoute(
                                activeUserPublicKey = route.activeUserPublicKey,
                                chatRoomId = chatRoomId,
                                sessionId = sessionId,
                            ),
                        )
                    },
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<LinkDeviceRoute> { backStackEntry ->
                val route = backStackEntry.toRoute<LinkDeviceRoute>()
                val parentDevicesEntry = remember(backStackEntry, route.activeUserPublicKey) {
                    runCatching { navController.getBackStackEntry<DevicesRoute>() }
                        .getOrNull()
                        ?.takeIf {
                            it.toRoute<DevicesRoute>().activeUserPublicKey.equals(route.activeUserPublicKey, ignoreCase = true)
                        }
                }
                val devicesViewModel: DevicesViewModel = if (parentDevicesEntry != null) {
                    viewModel(
                        viewModelStoreOwner = parentDevicesEntry,
                        factory = DevicesViewModel.factory(route.activeUserPublicKey, runtime),
                    )
                } else {
                    viewModel(
                        factory = DevicesViewModel.factory(route.activeUserPublicKey, runtime),
                    )
                }
                val authorizer = rememberPlatformLocalAuthorizer(
                    platformContext = runtime.gizaGlobal.platformContext,
                    currentAccountPublicKey = { runtime.activeIdentity.value?.nostrPublicKey },
                )

                LinkDeviceScreen(
                    viewModel = devicesViewModel,
                    authorizer = authorizer,
                    incomingSessionId = route.incomingSessionId,
                    onNavigateBack = { navController.popBackStack() },
                )
            }
            composable<ImplementationPendingRoute> { backStackEntry ->
                val route: ImplementationPendingRoute = backStackEntry.toRoute()

                // Pushed from a "learn more" or an "edit profile", and also where the
                // navigation observer above lands with `popUpTo(0)` on an error. Whether
                // there is anything under this entry is what decides the back button, and
                // it is remembered because the answer is read again while the screen is
                // leaving, when the stack has already moved on.
                val hasSomethingToReturnTo = remember {
                    navController.previousBackStackEntry != null
                }

                ImplementationPendingScreen(
                    text = route.name,
                    onNavigateBack = if (hasSomethingToReturnTo) {
                        { navController.popBackStack() }
                    } else {
                        null
                    }
                )
            }
        }
    }
    }
    // A call, over whatever is showing (docs/p2p-voice-calls.md, Phase 5).
    mobi.giza.compose.ui.composable.calls.CallOverlay(runtime.calls, nameOf = runtime::callerName)
    }

}

/** Whether the database could be built, read once off the main thread; [error] is null when it could. */
private class StorageOpen(val error: Throwable?)
