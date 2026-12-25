package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import androidx.compose.material3.Icon
import mobi.giza.compose.ui.composable.widgets.Decorative
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.PersonSearch
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.checking_whether_s_can_receive_messages_here
import mobi.giza.compose.resources.looking_for_this_profile_on_the_relays
import mobi.giza.compose.resources.open_chat
import mobi.giza.compose.resources.profile
import mobi.giza.compose.resources.s_hasn_t_set_up_encrypted_messaging_yet
import mobi.giza.compose.resources.start_new_chat
import mobi.giza.compose.resources.try_again
import mobi.giza.compose.resources.we_could_not_find_a_profile_for_this_key
import mobi.giza.compose.resources.you_already_have_a_chat_with_s
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.extensions.hexToNpubHrp
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomMessagingRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.buttons.ExtendedFab
import mobi.giza.compose.ui.composable.widgets.profile.NpubKeyCard
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ProfilePreviewViewModel
import mobi.giza.compose.ui.view.state.ProfilePreviewUIState
import mobi.giza.compose.ui.view.state.ProfilePreviewUIState.Readiness

/**
 * The person behind a pasted npub, and the one thing to do about them.
 *
 * Reached from the new-chat dialog by public key, before anything is created: the
 * profile block is the confirmation the flow never had, and "Start new chat" hands
 * over to `ChatRoomMessagingRoute` exactly as the dialog used to -- the room is made
 * where it has always been made, and this screen is popped under it, as the profile
 * detail is under a chat started from it.
 *
 * The action is the app's extended FAB, in the bottom bar where every screen's
 * primary action goes, and it reads the state's readiness: a chat that exists opens,
 * one that can be started starts, and one that cannot yet is disabled with the
 * reason in the body above it rather than twenty seconds into the next screen. Hidden
 * altogether, bar and all, for a read-only identity: a message is a gift wrap sealed
 * with the sender's key, and there is nothing such an identity can do here but look.
 * See docs/npub-profile-preview.md.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ProfilePreviewScreen(
    activeUserPublicKey: HexKey,
    profilePublicKey: HexKey,
    initialProfilePreviewUIState: ProfilePreviewUIState = ProfilePreviewUIState.Loading,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    onStartChat: (Route) -> Unit,
    onNavigateBack: () -> Unit,
    onNavigateToRoute: (Route) -> Unit = {},
) {
    val profilePreviewViewModel: ProfilePreviewViewModel = viewModel(
        factory = ProfilePreviewViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            profilePublicKey = profilePublicKey,
            initialProfilePreviewUIState = initialProfilePreviewUIState,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
        ),
    )

    // Sixty-three characters of bech32, remembered once: they are what the user
    // pasted, and the block is not a confirmation without them.
    val npub = remember(profilePublicKey) { profilePublicKey.hexToNpubHrp() }

    val canSign = LocalCanSign.current

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.profile)) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
        bottomBar = {
            // Read straight off the view model rather than inside the transition below:
            // the bar is a slot of the scaffold, not of the content, and it exists only
            // once there is a person to act on.
            val state = profilePreviewViewModel.profilePreviewUIState
            if (canSign && state is ProfilePreviewUIState.Loaded) {
                BottomAppBar(
                    floatingActionButton = {
                        ChatAction(
                            readiness = state.readiness,
                            onOpenChat = { chatRoomId, relayHint ->
                                onStartChat(
                                    ChatRoomMessagingRoute(
                                        activeUserPublicKey = activeUserPublicKey,
                                        chatRoomId = chatRoomId,
                                        relayHint = relayHint,
                                    )
                                )
                            },
                            onStartChat = {
                                onStartChat(
                                    ChatRoomMessagingRoute(
                                        activeUserPublicKey = activeUserPublicKey,
                                        chatRoomId = profilePublicKey,
                                        relayHint = null,
                                    )
                                )
                            },
                        )
                    },
                    actions = {},
                )
            }
        },
    ) { innerPadding ->
        // The bars are constant, so the transition wraps the content alone. None of the
        // branches needs `ColumnScope`, which is the one thing that costs.
        ScreenStateTransition(profilePreviewViewModel.profilePreviewUIState) { uiState ->
            when (val state = uiState) {
                ProfilePreviewUIState.Loading -> {
                    Column(
                        modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize()
                            .padding(MaterialTheme.spacing.screenMargin),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
                    ) {
                        NpubKeyCard(npub = npub)
                        LoadingDataIndicator(
                            fillScreen = false,
                            text = stringResource(Res.string.looking_for_this_profile_on_the_relays),
                        )
                    }
                }

                is ProfilePreviewUIState.Loaded -> {
                    Column(
                        modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(MaterialTheme.spacing.screenMargin),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        ProfileBlock(profile = state.profile, publicKey = profilePublicKey, npub = npub)

                        // Why the button in the bar below is or is not pressable. Nothing
                        // for a read-only identity: there is no button to explain.
                        if (canSign) {
                            ReadinessLine(
                                name = state.profile.humanReadableNameOrPubkey(),
                                readiness = state.readiness,
                                onRetry = { profilePreviewViewModel.retry() },
                            )
                        }
                    }
                }

                ProfilePreviewUIState.NotFound -> {
                    // Nothing went wrong: the search came back empty, and that is the one
                    // absence this screen has to name. Asking again is the action.
                    EmptyState(
                        modifier = Modifier.padding(innerPadding).readableContent(),
                        message = stringResource(Res.string.we_could_not_find_a_profile_for_this_key),
                        icon = Icons.Default.PersonSearch,
                        action = {
                            TextButton(onClick = { profilePreviewViewModel.retry() }) {
                                Text(stringResource(Res.string.try_again))
                            }
                        },
                    )
                }

                ProfilePreviewUIState.Error -> {
                    // The queue refused, so nothing was asked; asking again is the retry.
                    ErrorState(
                        modifier = Modifier.padding(innerPadding).readableContent(),
                        onRetry = { profilePreviewViewModel.retry() },
                    )
                }
            }
        }
    }

    LaunchedEffect(true) {
        if (initialProfilePreviewUIState == ProfilePreviewUIState.Loading) {
            profilePreviewViewModel.initiate()
        }
    }
}

/**
 * Who this is: an identity card holding the avatar, display name, distinct handle,
 * verified address badge, bio and website, followed by the structured public-key card.
 */
@Composable
private fun ProfileBlock(
    profile: Profile,
    publicKey: HexKey,
    npub: String,
) {
    val displayName = profile.humanReadableNameOrPubkey()
    val distinctHandle = profile.userName?.trim()?.takeIf {
        it.isNotEmpty() && !it.equals(displayName, ignoreCase = true)
    }
    val staticIdentifier = profile.staticIdentifier()
    val about = profile.about?.takeIf { it.isNotBlank() }
    val website = profile.website?.takeIf { it.isNotBlank() }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.large,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(MaterialTheme.spacing.containerPadding),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.containerPadding),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProfileAvatar(
                        size = 72.dp,
                        publicKey = publicKey,
                        profile = profile,
                    )

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25),
                    ) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        distinctHandle?.let { handle ->
                            Text(
                                text = "@$handle",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        staticIdentifier?.let { identifier ->
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Text(
                                    text = identifier,
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(
                                        horizontal = MaterialTheme.spacing.space100,
                                        vertical = MaterialTheme.spacing.space25,
                                    ),
                                )
                            }
                        }
                    }
                }

                if (about != null || website != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                // The whole of it. This is the one screen whose job is to let the user read it.
                about?.let { bio ->
                    Text(
                        text = bio,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                website?.let { url ->
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        NpubKeyCard(npub = npub)
    }
}

/**
 * The one thing to do about the person, and whether it can be done yet.
 *
 * The app's extended FAB, so that this screen's primary action is shaped where every
 * other screen's is. Its `enabled` is what the readiness decides, and while the key
 * package is still owed the icon's slot holds the indicator, as the two screens with an
 * action out on the relays do.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ChatAction(
    readiness: Readiness,
    onOpenChat: (chatRoomId: String, relayHint: String?) -> Unit,
    onStartChat: () -> Unit,
) {
    ExtendedFab(
        label = stringResource(
            if (readiness is Readiness.ExistingChat) Res.string.open_chat else Res.string.start_new_chat
        ),
        icon = {
            if (readiness == Readiness.Checking) {
                LoadingIndicator()
            } else {
                Icon(
                    Icons.Default.Mail,
                    // The label is beside it.
                    contentDescription = Decorative,
                )
            }
        },
        enabled = readiness is Readiness.ExistingChat || readiness == Readiness.CanStartChat,
        onClick = {
            when (readiness) {
                is Readiness.ExistingChat -> onOpenChat(readiness.chatRoomId, readiness.relayHint)
                else -> onStartChat()
            }
        },
    )
}

/**
 * The reason the button below is or is not pressable: a supporting card, and nothing at
 * all when the answer is simply yes.
 */
@Composable
private fun ReadinessLine(
    name: String,
    readiness: Readiness,
    onRetry: () -> Unit,
) {
    when (readiness) {
        is Readiness.ExistingChat -> ReadinessCard(
            icon = Icons.Default.ChatBubbleOutline,
            text = stringResource(Res.string.you_already_have_a_chat_with_s, name),
        )
        Readiness.CanStartChat -> Unit
        Readiness.Checking -> ReadinessCard(
            icon = Icons.Default.Schedule,
            text = stringResource(Res.string.checking_whether_s_can_receive_messages_here, name),
        )
        Readiness.NotYetOnGiza -> ReadinessCard(
            icon = Icons.Default.Info,
            text = stringResource(Res.string.s_hasn_t_set_up_encrypted_messaging_yet, name, appName()),
            action = {
                TextButton(onClick = onRetry) {
                    Text(stringResource(Res.string.try_again))
                }
            },
        )
    }
}

@Composable
private fun ReadinessCard(
    icon: ImageVector,
    text: String,
    action: (@Composable () -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = Decorative,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
            action?.invoke()
        }
    }
}

@ConformancePreviews
@Composable
private fun ProfilePreviewScreenPreview() {
    GizaTheme {
        ProvideSnackbarHost {
            Surface(modifier = Modifier.fillMaxSize()) {
                ProfilePreviewScreen(
                    activeUserPublicKey = "a".repeat(64),
                    profilePublicKey = "b".repeat(64),
                    initialProfilePreviewUIState = ProfilePreviewUIState.Loaded(
                        profile = Profile(
                            publicKey = "b".repeat(64),
                            displayName = "John Doe",
                            userName = "johndoe",
                            nip05 = "john@doe.com",
                            about = "I am the stone that the builder refused.",
                            nostrEventId = "nostrEventId",
                        ),
                        readiness = Readiness.CanStartChat,
                    ),
                    nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                    chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                    onStartChat = {},
                    onNavigateBack = {},
                )
            }
        }
    }
}
