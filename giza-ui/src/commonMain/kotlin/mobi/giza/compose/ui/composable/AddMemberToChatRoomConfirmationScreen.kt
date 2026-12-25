package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.AddMemberToChatRoomConfirmationViewModel
import mobi.giza.compose.ui.view.state.AddMemberToChatRoomConfirmationUIState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.resources.Res
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.direct_message_detail
import mobi.giza.compose.resources.direct_message_functionality_will_be_here
import mobi.giza.compose.resources.invite
import mobi.giza.compose.resources.invite_2
import mobi.giza.compose.resources.invite_new_member
import mobi.giza.compose.resources.once_invited_will_be_able_to_receive_and
import mobi.giza.compose.resources.to_join_the_chat_room
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.buttons.ExtendedFab
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.database.model.title

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun AddMemberToChatRoomConfirmationScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: HexKey,
    profilePublicKey: HexKey,
    relayHint: String?,
    initialChatRoomDetailUIState: AddMemberToChatRoomConfirmationUIState = AddMemberToChatRoomConfirmationUIState.Loading,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    onInviteSent: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val addMemberToChatRoomConfirmationViewModel: AddMemberToChatRoomConfirmationViewModel = viewModel(
        factory = AddMemberToChatRoomConfirmationViewModel.factory(
            chatRoomId = chatRoomId,
            profilePublicKey = profilePublicKey,
            relayHint = relayHint,
            initialAddMemberToChatRoomConfirmationUIState = initialChatRoomDetailUIState,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            activeUserPublicKey = activeUserPublicKey
        )
    )

    ScreenStateTransition(addMemberToChatRoomConfirmationViewModel.addMemberToChatRoomConfirmationUIState) { uiState ->
    when (val addMemberToChatRoomConfirmationUIState = uiState) {
            is AddMemberToChatRoomConfirmationUIState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space250),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(
                        modifier = Modifier.height(MaterialTheme.spacing.space600)
                    )
                    Text(
                        text = addMemberToChatRoomConfirmationUIState.message,
                        textAlign = TextAlign.Center
                    )
                }
            }
            is AddMemberToChatRoomConfirmationUIState.Loaded -> {
                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        // The body already names who is being invited to which room,
                        // so the bar says only what the screen is for.
                        TopAppBar(
                            title = { Text(stringResource(Res.string.invite_new_member)) },
                            navigationIcon = { NavigateBackButton(onNavigateBack) },
                        )
                    },
                    bottomBar = {
                        BottomAppBar(
                            floatingActionButton = {
                                ExtendedFab(
                                    label = stringResource(
                                        Res.string.invite_2,
                                        addMemberToChatRoomConfirmationUIState.profile.humanReadableNameOrPubkey()
                                    ),
                                    icon = { Icon(Icons.Default.Add, contentDescription = "Invite new member") },
                                    onClick = {
                                        addMemberToChatRoomConfirmationViewModel.inviteToChatRoom(
                                            localChatRoom = addMemberToChatRoomConfirmationUIState.localChatRoom,
                                            peerPublicKey = addMemberToChatRoomConfirmationUIState.profile.publicKey,
                                            peerKeyPackage = addMemberToChatRoomConfirmationUIState.marmotKeyPackage,
                                            onInviteSent = onInviteSent
                                        )
                                    }
                                )
                            },
                            actions = {

                            }
                        )
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize()
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(MaterialTheme.spacing.space250),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                        ) {
                            Spacer(
                                modifier = Modifier.weight(1f)
                            )

                            Text(stringResource(Res.string.invite))

                            Text(
                                text = addMemberToChatRoomConfirmationUIState.profile.humanReadableNameOrPubkey()
                            )

                            Text(
                                text = stringResource(Res.string.to_join_the_chat_room, addMemberToChatRoomConfirmationUIState.localChatRoom.chatRoom.title ?: "")
                            )

                            Text(
                                text = stringResource(Res.string.once_invited_will_be_able_to_receive_and, addMemberToChatRoomConfirmationUIState.localChatRoom.accountParticipants.size),
                                textAlign = TextAlign.Center
                            )

                            Spacer(
                                modifier = Modifier.weight(3f)
                            )
                        }
                    }
                }
            }
            AddMemberToChatRoomConfirmationUIState.Loading -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(
                        MaterialTheme.spacing.space250
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space250)
                ) {

                    Spacer(
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = stringResource(Res.string.direct_message_detail),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = stringResource(Res.string.direct_message_functionality_will_be_here),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )

                    LoadingDataIndicator(
                        fillScreen = false
                    )

                    Spacer(
                        modifier = Modifier.weight(2f)
                    )
                }
            }
        }
    }

    LaunchedEffect(true) {
        if (initialChatRoomDetailUIState == AddMemberToChatRoomConfirmationUIState.Loading) {
            addMemberToChatRoomConfirmationViewModel.initiate()
        }
    }
}

@ConformancePreviews
@Composable
private fun ChatRoomDetailScreenPreview() {
    GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            AddMemberToChatRoomConfirmationScreen(
                activeUserPublicKey = "",
                profilePublicKey = "hex",
                chatRoomId = "publicKey",
                relayHint = null,
                initialChatRoomDetailUIState =
//                    AddMemberToChatRoomConfirmationUIState.Error("Profile missing key package event.\n\nTry again later or tell Person to use Giza."),
                    AddMemberToChatRoomConfirmationUIState.Loaded(
                    localChatRoom = LocalChatRoom(
                        chatRoom = ChatRoom(
                            id = "hex",
                            userPublicKey = "hex",
                            subject = "Room title",
                            description = "See something... say something.",
                            initialGiftWrapPayloadId = "sdfaer",
                            mlsGroupState = null
                        ),
                    ),
                        profile = Profile(
                            publicKey = "hex",
                            nostrEventId = "hex",
                            displayName = "Person"
                        ),
                        marmotKeyPackage = MarmotKeyPackage(
                            id = "keypackage",
                            publicKey = "hex",
                            tlsEncodedMarmotKeyPackage = ByteArray(0)
                        )
                ),
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                onInviteSent = {},
                onNavigateBack = {},
            )
        }
    }
}