package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.composable.navigation.routes.DevicesRoute
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import androidx.compose.material.icons.filled.Link
import mobi.giza.compose.resources.link_previews
import mobi.giza.compose.ui.composable.navigation.routes.LinkPreviewSettingsRoute
import mobi.giza.compose.ui.composable.navigation.routes.DeliveryReceiptsRoute
import mobi.giza.compose.ui.composable.navigation.routes.HermesProfilesRoute
import mobi.giza.compose.resources.disappearing_messages
import mobi.giza.compose.resources.delivery_receipts
import mobi.giza.compose.resources.hermes_agents
import mobi.giza.compose.resources.linked_devices
import mobi.giza.compose.resources.pending_device_links_badge
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Badge
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bento
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import mobi.giza.compose.ui.extension.supportingTextFor
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.intermdiate.LocalNostrEvent
import mobi.giza.compose.extensions.hexToNpubHrp
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.ImplementationPendingRoute
import mobi.giza.compose.ui.composable.navigation.routes.KeyPackageManagementRoute
import mobi.giza.compose.ui.composable.navigation.routes.KeyRecoveryRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.ShareProfileRoute
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.extension.HostProfileAction
import mobi.giza.compose.ui.view.model.ActiveProfileViewModel
import mobi.giza.compose.ui.view.state.ActiveProfileUIState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.nearby_settings
import androidx.compose.material.icons.filled.Bluetooth
import mobi.giza.compose.resources.call_settings
import mobi.giza.compose.resources.notifications
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Call
import mobi.giza.compose.ui.composable.navigation.routes.NotificationSettingsRoute
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.edit_profile
import mobi.giza.compose.resources.key_package_management
import mobi.giza.compose.resources.network_relays
import mobi.giza.compose.resources.profile
import mobi.giza.compose.resources.key_recovery
import mobi.giza.compose.resources.share_profile
import mobi.giza.compose.resources.sign_out
import mobi.giza.compose.resources.switch_profile
import mobi.giza.compose.ui.composable.navigation.routes.ProfilesRoute
import mobi.giza.compose.resources.sign_out_of_this_profile_question
import mobi.giza.compose.resources.could_not_sign_out_please_try_again
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.IdentityWriter
import mobi.giza.compose.ui.composable.widgets.dialogs.SignOutOfReadOnlyDialog
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.view.model.SignOutViewModel
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import mobi.giza.compose.resources.we_couldn_t_find_the_local_profile_please
import mobi.giza.compose.ui.composable.widgets.ErrorState
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ButtonDefaults
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.ConformancePreviews

/** The signature from before the Nearby row, for code built against it (D13). */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
@Composable
fun ActiveProfileScreen(
    initialActiveProfileUIState: ActiveProfileUIState = ActiveProfileUIState.Loading,
    activeUserPublicKey: HexKey,
    nostrEventId: HexKey,
    onNavigateBack: () -> Unit,
    onNavigateToRoute: (Route) -> Unit,
    nostrRepository: NostrRepository,
    supportsDeviceGroups: Boolean = true,
    pendingDeviceLinks: Int = 0,
    hostProfileActions: List<HostProfileAction> = emptyList(),
    onNavigateToHostRoute: (Any) -> Unit = {},
    signOut: SignOutDependencies? = null,
) = ActiveProfileScreen(
    initialActiveProfileUIState = initialActiveProfileUIState,
    activeUserPublicKey = activeUserPublicKey,
    nostrEventId = nostrEventId,
    onNavigateBack = onNavigateBack,
    onNavigateToRoute = onNavigateToRoute,
    nostrRepository = nostrRepository,
    supportsDeviceGroups = supportsDeviceGroups,
    pendingDeviceLinks = pendingDeviceLinks,
    hostProfileActions = hostProfileActions,
    onNavigateToHostRoute = onNavigateToHostRoute,
    signOut = signOut,
    nearbyAvailable = false,
)


@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ActiveProfileScreen(
    initialActiveProfileUIState: ActiveProfileUIState = ActiveProfileUIState.Loading,
    activeUserPublicKey: HexKey,
    nostrEventId: HexKey,
    onNavigateBack: () -> Unit,
    onNavigateToRoute: (Route) -> Unit,
    nostrRepository: NostrRepository,
    supportsDeviceGroups: Boolean = true,
    pendingDeviceLinks: Int = 0,
    hostProfileActions: List<HostProfileAction> = emptyList(),
    onNavigateToHostRoute: (Any) -> Unit = {},
    // Sign out is real for a read-only identity only -- there is nothing on the device
    // to lose -- and these are what it takes. Null where the screen is composed without
    // an identity to sign out of (previews, tests), in which case the button keeps its
    // pending route for every kind.
    signOut: SignOutDependencies? = null,
    /** Whether this platform has a Bluetooth radio for nearby messaging (docs/bluetooth-mesh.md, D9). */
    nearbyAvailable: Boolean = false,
) {

    // Whether this identity can sign, which decides which rows below exist.
    val canSign = LocalCanSign.current

    val signOutViewModel: SignOutViewModel? = signOut?.let {
        viewModel(
            factory = SignOutViewModel.factory(
                activeIdentityStateFlow = it.activeIdentityStateFlow,
                nostrRepository = nostrRepository,
                forgetNostrCredential = it.forgetNostrCredential,
                hideIdentityMetadata = it.hideIdentityMetadata,
                logoutRemoteSigner = it.logoutRemoteSigner,
            ),
        )
    }
    val signOutState = signOutViewModel?.state?.collectAsState()?.value
    if (signOutViewModel != null && signOut != null && signOutState is SignOutViewModel.State.Confirming) {
        SignOutOfReadOnlyDialog(
            title = Res.string.sign_out_of_this_profile_question,
            nostrPublicKey = signOutViewModel.nostrPublicKey,
            onConfirm = { signOutViewModel.signOut(onSignedOut = signOut.onSignedOut) },
            onDismiss = { signOutViewModel.cancel() },
        )
    }
    // The failure is short and needs no action: the button is still there to try again.
    val notify = rememberNotifier(rememberCoroutineScope())
    val couldNotSignOut = stringResource(Res.string.could_not_sign_out_please_try_again)
    LaunchedEffect(signOutState) {
        if (signOutState is SignOutViewModel.State.Failed) notify(couldNotSignOut)
    }

    val activeProfileViewModel: ActiveProfileViewModel = viewModel(
        factory = ActiveProfileViewModel.factory(
            nostrEventId = nostrEventId,
            initialActiveProfileUIState = initialActiveProfileUIState,
            nostrRepository = nostrRepository,
            activeUserPublicKey = activeUserPublicKey
        ),
    )

    ScreenStateTransition(activeProfileViewModel.activeProfileUIState) { uiState ->
    when (val activeProfileUIState = uiState) {
            ActiveProfileUIState.Error -> {
                ErrorState()
            }
            is ActiveProfileUIState.Loaded -> {
                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = stringResource(Res.string.profile)
                                )
                            },
                            navigationIcon = { NavigateBackButton(onNavigateBack) }
                        )
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier.padding(innerPadding)
                        .readableContent()
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space125),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                                ) {
                                    ProfileAvatar(
                                        profile = activeProfileUIState.localNostrEvent.profile,
                                        publicKey = activeUserPublicKey
                                    )

                                    Column {
                                        activeProfileUIState.localNostrEvent.profile?.humanReadableNameOrPubkey()?.let { humanReadableNameOrPubkey ->
                                            Text(
                                                text = humanReadableNameOrPubkey,
                                                style = MaterialTheme.typography.titleLarge
                                            )
                                        }
                                        activeProfileUIState.localNostrEvent.profile?.about?.let {
                                            Text(
                                                text = it,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        }

                                        Spacer(
                                            modifier = Modifier.height(MaterialTheme.spacing.space125)
                                        )

                                        Text(
                                            text = activeUserPublicKey.hexToNpubHrp(),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                            }

                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space125)
                                ) {
                                    Spacer(
                                        modifier = Modifier.weight(1f)
                                    )

                                    TextButton(
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                ImplementationPendingRoute("Edit profile")
                                            )
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.Edit,
                                            contentDescription = "Edit profile"
                                        )

                                        Spacer(
                                            modifier = Modifier.width(MaterialTheme.spacing.space125)
                                        )

                                        Text(
                                            stringResource(Res.string.edit_profile)
                                        )
                                    }

                                    Spacer(
                                        modifier = Modifier.weight(1f)
                                    )

                                    // The list this sits in is otherwise TextButtons --
                                    // edit profile, key packages, change account, profile
                                    // keys, network relays. Two of the seven were filled
                                    // Buttons, which is M3's highest emphasis and is meant
                                    // for one action per screen. Sharing is the useful one,
                                    // so it keeps medium emphasis rather than maximum.
                                    FilledTonalButton(
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                ShareProfileRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    nostrEventId = nostrEventId
                                                )
                                            )
                                        },
                                    ) {
                                        Icon(
                                            Icons.Default.QrCode,
                                            contentDescription = "QR code"
                                        )

                                        Spacer(
                                            modifier = Modifier.width(MaterialTheme.spacing.space125)
                                        )
                                        Text(
                                            stringResource(Res.string.share_profile)
                                        )
                                    }

                                    Spacer(
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }

                            // Key packages are signed, and there is nothing to recover for
                            // an identity the device holds no secret for: neither row for a
                            // read-only identity.
                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            KeyPackageManagementRoute(
                                                activeUserPublicKey = activeUserPublicKey,
                                                nostrEventId = nostrEventId
                                            )
                                        )
                                    }
                                ) {

                                    Icon(
                                        Icons.Default.Bento,
                                        contentDescription = "Key packages"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(
                                        stringResource(Res.string.key_package_management)
                                    )
                                }
                            }


                            // For every kind: a read-only identity can leave for another
                            // profile the same way a signing one can.
                            item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(ProfilesRoute)
                                    }
                                ) {

                                    Icon(
                                        Icons.Default.ImportExport,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(
                                        stringResource(Res.string.switch_profile)
                                    )
                                }
                            }


                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            KeyRecoveryRoute(
                                                activeUserPublicKey = activeUserPublicKey
                                            )
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Key,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.key_recovery))
                                }
                            }

                            hostProfileActions
                                .filter { !it.requiresSigning || canSign }
                                .forEach { action ->
                                    item(key = "host_profile_action_${action.key}") {
                                        TextButton(
                                            modifier = Modifier.testTag("host_profile_action_${action.key}"),
                                            onClick = {
                                                onNavigateToHostRoute(action.route(activeUserPublicKey))
                                            }
                                        ) {
                                            Icon(
                                                action.icon,
                                                contentDescription = Decorative
                                            )

                                            Spacer(
                                                modifier = Modifier.width(MaterialTheme.spacing.space125)
                                            )

                                            val supportingText = remember(action, activeUserPublicKey) {
                                                action.supportingTextFor(activeUserPublicKey)
                                            }.collectAsState(null).value
                                            if (supportingText.isNullOrBlank()) {
                                                Text(action.label())
                                            } else {
                                                Column {
                                                    Text(action.label())
                                                    Text(
                                                        text = supportingText,
                                                        modifier = Modifier.testTag("host_profile_action_${action.key}_supporting"),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                            // A profile that cannot sign can open nothing, so is told about
                            // nothing. docs/notifications-and-background-sync.md, Phase 7.
                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            NotificationSettingsRoute(activeUserPublicKey = activeUserPublicKey)
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Notifications,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.notifications))
                                }
                            }

                            // Nearby messaging over Bluetooth (docs/bluetooth-mesh.md, Phase 7):
                            // absent where the platform has no radio.
                            if (nearbyAvailable) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            mobi.giza.compose.ui.composable.navigation.routes.NearbySettingsRoute(
                                                activeUserPublicKey = activeUserPublicKey,
                                            )
                                        )
                                    }
                                ) {
                                    Icon(
                                        androidx.compose.material.icons.Icons.Default.Bluetooth,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.nearby_settings))
                                }
                            }

                            // Who can call this profile, and the servers its calls use
                            // (docs/p2p-voice-calls.md, D1 and D4).
                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            mobi.giza.compose.ui.composable.navigation.routes.CallSettingsRoute(
                                                activeUserPublicKey = activeUserPublicKey,
                                            )
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Call,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.call_settings))
                                }
                            }

                            // How long what this profile writes in NIP-17 conversations lasts.
                            // docs/disappearing-messages.md, Phase 6.
                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            DisappearingMessagesRoute(activeUserPublicKey = activeUserPublicKey)
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.HourglassBottom,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.disappearing_messages))
                                }
                            }

                            // Whether what this profile writes carries a preview of its first
                            // link. docs/link-previews.md, Phase 5.
                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            LinkPreviewSettingsRoute(activeUserPublicKey = activeUserPublicKey)
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Link,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.link_previews))
                                }
                            }

                            // Receipts between Giza devices, off until turned on.
                            // docs/delivery-receipts.md, Phase 7e.
                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            DeliveryReceiptsRoute(activeUserPublicKey = activeUserPublicKey)
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.DoneAll,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.delivery_receipts))
                                }
                            }

                            if (canSign && supportsDeviceGroups) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            DevicesRoute(activeUserPublicKey = activeUserPublicKey)
                                        )
                                    },
                                    modifier = Modifier.testTag(UiTestTags.LINKED_DEVICES_ENTRY),
                                ) {
                                    Icon(
                                        Icons.Default.Devices,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.linked_devices))

                                    if (pendingDeviceLinks > 0) {
                                        val badgeDescription = stringResource(
                                            Res.string.pending_device_links_badge,
                                            pendingDeviceLinks,
                                        )
                                        Spacer(
                                            modifier = Modifier.width(MaterialTheme.spacing.space100)
                                        )
                                        Badge(
                                            modifier = Modifier.clearAndSetSemantics {
                                                contentDescription = badgeDescription
                                            },
                                        ) {
                                            Text(pendingDeviceLinks.toString())
                                        }
                                    }
                                }
                            }

                            if (canSign) item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            HermesProfilesRoute(activeUserPublicKey = activeUserPublicKey)
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.SmartToy,
                                        contentDescription = Decorative
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.hermes_agents))
                                }
                            }

                            item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            ImplementationPendingRoute("Network relays")
                                        )

                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Hub,
                                        contentDescription = "Network relays"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(
                                        stringResource(Res.string.network_relays)
                                    )
                                }
                            }

                            item {
                                // Signing out was the *other* filled Button -- the most
                                // prominent control on the screen given to its most
                                // destructive action. It now matches how leaving and
                                // deleting a group are already treated in
                                // ChatRoomDetailScreen: a TextButton in the error colour.
                                //
                                // For a read-only identity it does what its colour has been
                                // promising: a confirmation naming the npub, then the
                                // identity leaves the device. For the other two kinds it
                                // keeps routing to the pending screen -- removing a seed is
                                // a wallet question, and an nsec has its own forget under
                                // key recovery.
                                val activeKind = signOut?.activeIdentityStateFlow?.collectAsState()?.value?.kind
                                val canSignOut = !canSign || activeKind == IdentityKind.RemoteSigner
                                TextButton(
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    ),
                                    enabled = signOutState !is SignOutViewModel.State.InProgress,
                                    onClick = {
                                        if (canSignOut && signOutViewModel != null) {
                                            signOutViewModel.askToSignOut()
                                        } else {
                                            onNavigateToRoute.invoke(
                                                ImplementationPendingRoute("Sign out")
                                            )
                                        }
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Logout,
                                        contentDescription = "Logout"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(
                                        stringResource(Res.string.sign_out)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            ActiveProfileUIState.Loading -> {
                LoadingDataIndicator()

                LaunchedEffect(true) {
                    activeProfileViewModel.loadNostrFeed()
                }
            }
            ActiveProfileUIState.NotFound -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(stringResource(Res.string.we_couldn_t_find_the_local_profile_please))
                }
            }
        }
    }
}

/**
 * What signing out of a read-only identity needs, bundled so that the screen's parameter
 * list gains one line rather than four, and so a caller that has none of them passes
 * nothing rather than three lambdas that throw.
 */
class SignOutDependencies(
    val activeIdentityStateFlow: StateFlow<Identity?>,
    val forgetNostrCredential: suspend (Identity) -> IdentityWriter.ForgetNostrCredentialResult,
    val hideIdentityMetadata: suspend (Identity) -> Unit,
    val logoutRemoteSigner: suspend (Identity) -> Unit = {},
    /** The nav host's tail: re-list, and clear the active identity so startup shows the selector or Landing. */
    val onSignedOut: () -> Unit,
)

@ConformancePreviews
@Composable
private fun UnannouncedProfileScreenPreview() {
    mobi.giza.compose.ui.theme.GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            ActiveProfileScreen(
                initialActiveProfileUIState = ActiveProfileUIState.Loaded(
                    localNostrEvent = LocalNostrEvent(
                        nostrEvent = NostrEvent(
                            id = "eventId",
                            pubKey = "84dee6e676e5bb67b4ad4e042cf70cbd8681155db535942fcc6a0533858a7240",
                            content = """Lorem Ipsum is simply dummy text of the printing and typesetting industry. 
                                
Lorem Ipsum has been the industry's standard dummy text ever since the 1500s, when an unknown printer took a galley of type and scrambled it to make a type specimen book. 
                                
It has survived not only five centuries, but also the leap into electronic typesetting, remaining essentially unchanged. It was popularised in the 1960s with the release of Letraset sheets containing Lorem Ipsum passages, and more recently with desktop publishing software like Aldus PageMaker including versions of Lorem Ipsum.""".trimIndent(),
                            tags = emptyArray(),
                            sig = "",
                            kind = MetadataEvent.KIND
                        ),
                        profile = mobi.giza.compose.database.model.Profile(
                            publicKey = "84dee6e676e5bb67b4ad4e042cf70cbd8681155db535942fcc6a0533858a7240",
                            displayName = "John Doe",
                            nostrEventId = "nostrEventId",
                            about = "I been here, there and everywhere."
                        )

                    )
                ),
                activeUserPublicKey = "84dee6e676e5bb67b4ad4e042cf70cbd8681155db535942fcc6a0533858a7240",
                nostrEventId = "",
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                onNavigateToRoute = {},
                onNavigateBack = {}
            )
        }
    }
}