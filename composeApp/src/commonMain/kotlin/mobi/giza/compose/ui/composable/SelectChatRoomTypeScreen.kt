package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.managers.Quorum
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.create_group
import mobi.giza.compose.resources.creating_the_group_starts_a_key_ceremony
import mobi.giza.compose.resources.all_of_you_administer_this_group_together
import mobi.giza.compose.resources.fewer_approvals
import mobi.giza.compose.resources.how_many_of_you_have_to_agree
import mobi.giza.compose.resources.more_approvals
import mobi.giza.compose.resources.of
import mobi.giza.compose.resources.open_chat
import mobi.giza.compose.resources.start_the_key_ceremony
import mobi.giza.compose.resources.was_created_but_its_shared_key_ceremony
import mobi.giza.compose.resources.a_group_needs_at_least_people
import mobi.giza.compose.resources.you_and_others
import mobi.giza.compose.ui.composable.navigation.routes.CreateSharedKeyRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.buttons.ExtendedFab
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.SelectChatRoomTypeViewModel
import mobi.giza.compose.ui.view.state.SelectChatRoomTypeUIState
import org.jetbrains.compose.resources.stringResource

/**
 * Last step of group creation: how many of the group have to agree to a change,
 * and then build the group. Every group is robust -- docs/remove-convenient-groups.md.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SelectChatRoomTypeScreen(
    activeUserPublicKey: HexKey,
    name: String,
    description: String?,
    memberPublicKeys: List<HexKey>,
    initialSelectChatRoomTypeUIState: SelectChatRoomTypeUIState = SelectChatRoomTypeUIState.Loading,
    activeIdentityStateFlow: StateFlow<Identity?>,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    dkgRepository: DkgRepository,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val selectChatRoomTypeViewModel: SelectChatRoomTypeViewModel = viewModel(
        factory = SelectChatRoomTypeViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            name = name,
            description = description,
            memberPublicKeys = memberPublicKeys,
            initialSelectChatRoomTypeUIState = initialSelectChatRoomTypeUIState,
            activeIdentityStateFlow = activeIdentityStateFlow,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            dkgRepository = dkgRepository
        )
    )

    ScreenStateTransition(selectChatRoomTypeViewModel.selectChatRoomTypeUIState) { uiState ->
    when (val selectChatRoomTypeUIState = uiState) {
            is SelectChatRoomTypeUIState.Error -> {
                ErrorState(
                    message = selectChatRoomTypeUIState.message,
                    // Nothing to retry here: the keys could not be read, and going
                    // back is the way to try again.
                    onRetry = null,
                )
            }
            SelectChatRoomTypeUIState.TooFewPeople -> {
                ErrorState(
                    message = stringResource(Res.string.a_group_needs_at_least_people, Quorum.MINIMUM_GROUP_SIZE),
                    // The fix is picking more people, which is the screen behind this one.
                    onRetry = null,
                )
            }
            is SelectChatRoomTypeUIState.Loaded -> {
                val isActionPending = selectChatRoomTypeViewModel.isActionPending.value
                val keyCeremonyNotStarted = selectChatRoomTypeViewModel.keyCeremonyNotStarted.value
                val adminCount = selectChatRoomTypeViewModel.adminCount

                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            navigationIcon = { NavigateBackButton(onNavigateBack) },
                        )
                    },
                    bottomBar = {
                        BottomAppBar(
                            floatingActionButton = {
                                val label = if (selectChatRoomTypeViewModel.createdChatRoomId.value != null) {
                                    stringResource(Res.string.open_chat)
                                } else {
                                    stringResource(Res.string.create_group)
                                }

                                ExtendedFab(
                                    label = label,
                                    icon = {
                                        if (isActionPending) {
                                            CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                        } else {
                                            Icon(Icons.Default.Check, contentDescription = label)
                                        }
                                    },
                                    onClick = {
                                        selectChatRoomTypeViewModel.createGroup(
                                            onNavigateToRoute = onNavigateToRoute
                                        )
                                    }
                                )
                            },
                            actions = {
                                Text(
                                    modifier = Modifier.padding(start = MaterialTheme.spacing.space200),
                                    text = stringResource(Res.string.you_and_others, selectChatRoomTypeViewModel.memberPublicKeys.size),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        )
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .padding(innerPadding)
                            .readableContent()
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(MaterialTheme.spacing.containerPadding),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)
                    ) {
                        if (keyCeremonyNotStarted) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                                )
                            ) {
                                Text(
                                    modifier = Modifier.padding(MaterialTheme.spacing.space200),
                                    text = stringResource(Res.string.was_created_but_its_shared_key_ceremony, name),
                                    style = MaterialTheme.typography.bodyMedium
                                )

                                // Straight to the one screen that starts a group's own
                                // ceremony, rather than leaving the member to find it
                                // through the group's details.
                                selectChatRoomTypeViewModel.createdChatRoomId.value?.let { createdChatRoomId ->
                                    TextButton(
                                        modifier = Modifier.padding(horizontal = MaterialTheme.spacing.space100),
                                        onClick = {
                                            onNavigateToRoute(
                                                CreateSharedKeyRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = createdChatRoomId,
                                                )
                                            )
                                        }
                                    ) {
                                        Text(stringResource(Res.string.start_the_key_ceremony))
                                    }
                                }
                            }
                        }

                        Text(
                            text = stringResource(Res.string.all_of_you_administer_this_group_together, adminCount),
                            style = MaterialTheme.typography.bodyLarge
                        )

                        QuorumPicker(
                            quorum = selectChatRoomTypeViewModel.quorum.value,
                            adminCount = adminCount,
                            quorumRange = selectChatRoomTypeViewModel.quorumRange,
                            explanation = selectChatRoomTypeViewModel.quorumExplanation(),
                            onQuorumChange = selectChatRoomTypeViewModel::setQuorum
                        )

                        // Says what tapping create actually does, because it is the one
                        // thing here that asks something of everybody else: the group's
                        // first act is a ceremony each member takes part in before there
                        // is a key. Claims only what the key enforces.
                        Text(
                            text = stringResource(Res.string.creating_the_group_starts_a_key_ceremony),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            SelectChatRoomTypeUIState.Loading -> {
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
                        text = name,
                        style = MaterialTheme.typography.bodyLarge,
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
        if (initialSelectChatRoomTypeUIState == SelectChatRoomTypeUIState.Loading) {
            selectChatRoomTypeViewModel.initiate()
        }
    }
}

/**
 * Asks how many admins have to sign off on a change. Stepped rather than typed:
 * the range is small, both ends are bounded, and the caption has to keep up.
 */
@Composable
private fun QuorumPicker(
    quorum: Int,
    adminCount: Int,
    quorumRange: IntRange,
    explanation: String,
    onQuorumChange: (Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50)
    ) {
        Text(
            text = stringResource(Res.string.how_many_of_you_have_to_agree),
            style = MaterialTheme.typography.titleMedium
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space200),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledIconButton(
                onClick = { onQuorumChange(quorum - 1) },
                enabled = quorum > quorumRange.first
            ) {
                Icon(
                    Icons.Default.Remove,
                    contentDescription = stringResource(Res.string.fewer_approvals)
                )
            }

            Text(
                text = stringResource(Res.string.of, quorum, adminCount),
                style = MaterialTheme.typography.titleMedium
            )

            FilledIconButton(
                onClick = { onQuorumChange(quorum + 1) },
                enabled = quorum < quorumRange.last
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(Res.string.more_approvals)
                )
            }
        }

        Text(
            text = explanation,
            style = MaterialTheme.typography.labelMedium
        )
    }
}

@ConformancePreviews
@Composable
private fun SelectChatRoomTypeScreenPreview() {
    GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            SelectChatRoomTypeScreen(
                activeUserPublicKey = "",
                name = "#group-discussions",
                description = "See something... say something.",
                memberPublicKeys = listOf("hex", "otherHex", "thirdHex"),
                initialSelectChatRoomTypeUIState = SelectChatRoomTypeUIState.Loaded(
                    members = listOf(
                        Profile(
                            publicKey = "hex",
                            displayName = "Man With A Plan",
                            about = "Making plans and getting things done...",
                            nostrEventId = "nostrEventId"
                        ),
                        Profile(
                            publicKey = "otherHex",
                            displayName = "Woman Of Few Words",
                            about = "Says it once, says it well.",
                            nostrEventId = "otherNostrEventId"
                        ),
                        Profile(
                            publicKey = "thirdHex",
                            displayName = "Ada",
                            about = "Approves things, eventually.",
                            nostrEventId = "thirdNostrEventId"
                        )
                    )
                ),
                activeIdentityStateFlow = MutableStateFlow(null),
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
                onNavigateToRoute = {},
                onNavigateBack = {},
            )
        }
    }
}
