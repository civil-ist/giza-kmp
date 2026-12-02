package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.title
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.getPlatform
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.clear_search
import mobi.giza.compose.resources.currently_no_contacts_please_search_and_chat
import mobi.giza.compose.resources.invite_contact_ready
import mobi.giza.compose.resources.invite_contacts_count
import mobi.giza.compose.resources.invite_contacts_count_ready
import mobi.giza.compose.resources.invite_contacts_n_matches
import mobi.giza.compose.resources.invite_contacts_one_match
import mobi.giza.compose.resources.invite_contacts_showing_of
import mobi.giza.compose.resources.invite_new_member_to
import mobi.giza.compose.resources.invite_new_member_to_chat
import mobi.giza.compose.resources.no_matching_contacts
import mobi.giza.compose.resources.ready_to_invite
import mobi.giza.compose.resources.search
import mobi.giza.compose.resources.search_member_functionality
import mobi.giza.compose.resources.search_message_functionality_will_be_here
import mobi.giza.compose.resources.search_name_nip05_or_npub
import mobi.giza.compose.resources.show_all_contacts
import mobi.giza.compose.ui.composable.navigation.routes.AddMemberToChatRoomConfirmationRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.VerticalLazyListScrollbar
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.SearchMemberToAddToChatRoomViewModel
import mobi.giza.compose.ui.view.state.SearchMemberToAddToChatRoomUIState
import org.jetbrains.compose.resources.stringResource

/**
 * Picks the clearest disambiguating subtitle for a contact row:
 * NIP-05 identifier first, then bio summary, then a shortened `npub1…` fallback.
 */
internal fun inviteContactSubtitle(profile: Profile): String? {
    val nip05 = profile.nip05?.trim()?.takeIf { it.isNotEmpty() }
    if (nip05 != null) return nip05
    val about = profile.about?.trim()?.takeIf { it.isNotEmpty() }
    if (about != null) return about
    val npub = runCatching { profile.publicKey.hexToByteArray().toNpub() }.getOrNull()
    return npub?.let { "${it.take(16)}…${it.takeLast(6)}" } ?: profile.publicKey.shortened()
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SearchMemberToAddToChatRoomScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    initialSearchMemberToAddToChatRoomUIState: SearchMemberToAddToChatRoomUIState = SearchMemberToAddToChatRoomUIState.Loading,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val searchMemberToAddToChatRoomViewModel: SearchMemberToAddToChatRoomViewModel = viewModel(
        factory = SearchMemberToAddToChatRoomViewModel.factory(
            chatRoomId = chatRoomId,
            relayHint = relayHint,
            initialSearchMemberToAddToChatRoomUIState = initialSearchMemberToAddToChatRoomUIState,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            activeUserPublicKey = activeUserPublicKey
        )
    )

    ScreenStateTransition(searchMemberToAddToChatRoomViewModel.searchMemberToAddToChatRoomUIState) { uiState ->
        when (val searchMemberToAddToChatRoomUIState = uiState) {
            is SearchMemberToAddToChatRoomUIState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(
                        modifier = Modifier.height(MaterialTheme.spacing.space600)
                    )
                    Text(
                        text = searchMemberToAddToChatRoomUIState.message,
                    )
                }
            }
            is SearchMemberToAddToChatRoomUIState.Loaded -> {
                val focusRequester = remember { FocusRequester() }
                val isDesktop = remember { getPlatform().isDesktop }
                LaunchedEffect(isDesktop) {
                    if (isDesktop) {
                        runCatching { focusRequester.requestFocus() }
                    }
                }

                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        TopAppBar(
                            title = {
                                val title = searchMemberToAddToChatRoomUIState.localChatRoom.chatRoom.title
                                    ?.let { stringResource(Res.string.invite_new_member_to, it) }
                                    ?: stringResource(Res.string.invite_new_member_to_chat)
                                Text(
                                    text = title,
                                )
                            },
                            navigationIcon = { NavigateBackButton(onNavigateBack) },
                        )
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize()
                    ) {
                        OutlinedTextField(
                            value = searchMemberToAddToChatRoomViewModel.searchQuery,
                            onValueChange = { searchMemberToAddToChatRoomViewModel.updateSearchQuery(it) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .padding(
                                    horizontal = MaterialTheme.spacing.space125,
                                    vertical = MaterialTheme.spacing.space100,
                                ),
                            singleLine = true,
                            placeholder = {
                                Text(text = stringResource(Res.string.search_name_nip05_or_npub))
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = Decorative,
                                )
                            },
                            trailingIcon = if (searchMemberToAddToChatRoomViewModel.searchQuery.isNotEmpty()) {
                                {
                                    IconButton(
                                        onClick = { searchMemberToAddToChatRoomViewModel.updateSearchQuery("") }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = stringResource(Res.string.clear_search),
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                        )

                        val displayedContacts = searchMemberToAddToChatRoomViewModel.visibleContacts(
                            searchMemberToAddToChatRoomUIState
                        )
                        val totalCount = searchMemberToAddToChatRoomUIState.contacts.size
                        val readyCount = searchMemberToAddToChatRoomUIState.contacts.count {
                            it.publicKey.lowercase() in searchMemberToAddToChatRoomUIState.keyPackagePublicKeys
                        }
                        val isSearching = searchMemberToAddToChatRoomViewModel.searchQuery.isNotBlank()

                        if (totalCount > 0 || isSearching) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = MaterialTheme.spacing.space125),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val countLabel = when {
                                    isSearching && displayedContacts.size == 1 ->
                                        stringResource(Res.string.invite_contacts_one_match)
                                    isSearching ->
                                        stringResource(Res.string.invite_contacts_n_matches, displayedContacts.size)
                                    searchMemberToAddToChatRoomViewModel.readyOnly ->
                                        stringResource(Res.string.invite_contacts_showing_of, displayedContacts.size, totalCount)
                                    readyCount > 0 ->
                                        stringResource(Res.string.invite_contacts_count_ready, totalCount, readyCount)
                                    else ->
                                        stringResource(Res.string.invite_contacts_count, totalCount)
                                }
                                Text(
                                    text = countLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                if (readyCount > 0) {
                                    FilterChip(
                                        selected = searchMemberToAddToChatRoomViewModel.readyOnly,
                                        onClick = { searchMemberToAddToChatRoomViewModel.toggleReadyOnly() },
                                        label = {
                                            Text(text = stringResource(Res.string.ready_to_invite))
                                        },
                                    )
                                }
                            }
                        }

                        if (displayedContacts.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(MaterialTheme.spacing.space250),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                            ) {
                                Spacer(modifier = Modifier.height(MaterialTheme.spacing.space250))
                                Text(
                                    text = if (isSearching || searchMemberToAddToChatRoomViewModel.readyOnly) {
                                        stringResource(Res.string.no_matching_contacts)
                                    } else {
                                        stringResource(Res.string.currently_no_contacts_please_search_and_chat)
                                    },
                                    textAlign = TextAlign.Center
                                )
                                if (searchMemberToAddToChatRoomViewModel.readyOnly) {
                                    TextButton(
                                        onClick = { searchMemberToAddToChatRoomViewModel.clearReadyOnly() }
                                    ) {
                                        Text(text = stringResource(Res.string.show_all_contacts))
                                    }
                                }
                                Spacer(modifier = Modifier.height(MaterialTheme.spacing.space250))
                            }
                        } else {
                            val listState = rememberLazyListState()
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(MaterialTheme.spacing.space50),
                                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                ) {
                                    items(
                                        items = displayedContacts,
                                        key = { it.publicKey.lowercase() }
                                    ) { profile ->
                                        val isReady = profile.publicKey.lowercase() in
                                            searchMemberToAddToChatRoomUIState.keyPackagePublicKeys
                                        val subtitle = inviteContactSubtitle(profile)
                                        Card(
                                            onClick = {
                                                searchMemberToAddToChatRoomViewModel.prepareInvite(profile.publicKey)
                                                onNavigateToRoute.invoke(
                                                    AddMemberToChatRoomConfirmationRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = chatRoomId,
                                                        profilePublicKey = profile.publicKey,
                                                        relayHint = relayHint,
                                                    )
                                                )
                                            }
                                        ) {
                                            ListItem(
                                                leadingContent = {
                                                    ProfileAvatar(
                                                        profile = profile
                                                    )
                                                },
                                                headlineContent = {
                                                    Text(
                                                        text = profile.humanReadableNameOrPubkey(),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                },
                                                supportingContent = subtitle?.let { text ->
                                                    {
                                                        Text(
                                                            text = text,
                                                            overflow = TextOverflow.Ellipsis,
                                                            maxLines = 1
                                                        )
                                                    }
                                                },
                                                trailingContent = if (isReady) {
                                                    {
                                                        Text(
                                                            text = stringResource(Res.string.invite_contact_ready),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.primary,
                                                        )
                                                    }
                                                } else {
                                                    null
                                                },
                                            )
                                        }
                                    }
                                }

                                VerticalLazyListScrollbar(
                                    listState = listState,
                                    modifier = Modifier
                                        .align(Alignment.CenterEnd)
                                        .fillMaxHeight(),
                                )
                            }
                        }
                    }
                }
            }
            SearchMemberToAddToChatRoomUIState.Loading -> {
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
                        text = stringResource(Res.string.search_member_functionality),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center
                    )

                    Text(
                        text = stringResource(Res.string.search_message_functionality_will_be_here),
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
        if (initialSearchMemberToAddToChatRoomUIState == SearchMemberToAddToChatRoomUIState.Loading) {
            searchMemberToAddToChatRoomViewModel.initiate()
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
            SearchMemberToAddToChatRoomScreen(
                activeUserPublicKey = "",
                chatRoomId = "publicKey",
                relayHint = null,
                initialSearchMemberToAddToChatRoomUIState = SearchMemberToAddToChatRoomUIState.Loaded(
                    localChatRoom = LocalChatRoom(
                        chatRoom = ChatRoom(
                            id = "",
                            userPublicKey = "",
                            subject = "Message title",
                            description = "See something... say something.",
                            initialGiftWrapPayloadId = "sdfaer",
                            mlsGroupState = null
                        ),
                    ),
                    contacts = listOf(
                        Profile(
                            publicKey = "hex",
                            displayName = "Man With A Plan",
                            nip05 = "plan@civil.ist",
                            about = "Making plans and getting things done...",
                            nostrEventId = "nostrEventId"
                        )
                    ),
                    keyPackagePublicKeys = setOf("hex"),
                ),
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                onNavigateToRoute = {},
                onNavigateBack = {},
            )
        }
    }
}
