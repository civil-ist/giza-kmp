package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.a_change_goes_to_every_group
import mobi.giza.compose.resources.could_not_propose_the_change
import mobi.giza.compose.resources.edit_confederation_profile
import mobi.giza.compose.resources.propose_from
import mobi.giza.compose.resources.propose_to_the_groups
import mobi.giza.compose.resources.this_device_knows_nothing_of_that_confederation
import mobi.giza.compose.resources.what_the_confederation_says_about_itself
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.NostrProfileFields
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.buttons.ExtendedFab
import mobi.giza.compose.ui.composable.widgets.rememberNostrProfileFieldStates
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.EditConfederationProfileViewModel
import mobi.giza.compose.ui.view.state.EditConfederationProfileUIState
import org.jetbrains.compose.resources.stringResource

/**
 * The form for a change to a confederation's profile (docs/confederation-profile.md, D2): the same
 * fields as a group's, seeded from the confederation's newest profile. Pressing the button asks a
 * group -- the member's own, or one they pick when they are an admin of more than one -- to propose
 * it, sealed to every other group's inbox. Nothing about the profile has changed when this closes:
 * it changes once enough groups have endorsed it and the confederation has signed it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditConfederationProfileScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    confederationId: HexKey,
    initialUIState: EditConfederationProfileUIState = EditConfederationProfileUIState.Loading,
    chatRepository: ChatRepository,
    confederationRepository: ConfederationRepository,
    onNavigateToRouteAndPopUpInclusive: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: EditConfederationProfileViewModel = viewModel(
        factory = EditConfederationProfileViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            chatRoomId = chatRoomId,
            confederationId = confederationId,
            initialUIState = initialUIState,
            chatRepository = chatRepository,
            confederationRepository = confederationRepository,
        )
    )
    LaunchedEffect(true) {
        if (initialUIState == EditConfederationProfileUIState.Loading) viewModel.initiate()
    }

    val notify = rememberNotifier(rememberCoroutineScope())
    val couldNotPropose = stringResource(Res.string.could_not_propose_the_change)
    val identityCanSign = LocalCanSign.current
    val state by viewModel.uiState.collectAsState()

    ScreenStateTransition(state) { uiState ->
        when (val current = uiState) {
            EditConfederationProfileUIState.Loading -> LoadingDataIndicator()

            EditConfederationProfileUIState.NotHeld -> EmptyState(message = stringResource(Res.string.this_device_knows_nothing_of_that_confederation))

            is EditConfederationProfileUIState.Loaded -> {
                val fields = rememberNostrProfileFieldStates(current.profile)
                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    modifier = Modifier.imePadding(),
                    topBar = {
                        TopAppBar(
                            title = { Text(text = stringResource(Res.string.edit_confederation_profile), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            navigationIcon = { NavigateBackButton(onNavigateBack) },
                        )
                    },
                    bottomBar = {
                        BottomAppBar(
                            actions = {},
                            floatingActionButton = {
                                ExtendedFab(
                                    label = stringResource(Res.string.propose_to_the_groups),
                                    icon = { Icon(Icons.Default.Draw, contentDescription = Decorative) },
                                    enabled = current.selectedGroup != null && !current.isActing && identityCanSign,
                                    onClick = {
                                        viewModel.propose(
                                            fields = fields,
                                            // Onto the group's signing session: the profile changes only
                                            // once enough groups endorse it, so going back to the
                                            // confederation would read as a failure.
                                            onSuccess = { groupId, sessionId ->
                                                onNavigateToRouteAndPopUpInclusive(
                                                    FrostSigningRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = groupId, sessionId = sessionId)
                                                )
                                            },
                                            onFailure = { reason -> notify(reason ?: couldNotPropose) },
                                        )
                                    },
                                )
                            },
                        )
                    },
                ) { innerPadding ->
                    Column(
                        modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(MaterialTheme.spacing.screenMargin),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        Text(text = current.name, style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(Res.string.what_the_confederation_says_about_itself))
                        Text(
                            text = stringResource(Res.string.a_change_goes_to_every_group, current.threshold, current.groupCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        current.problem?.let { problem ->
                            Text(text = problemText(problem), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }

                        // Only an admin of more than one member group has a choice to make.
                        if (current.proposingGroups.size > 1) {
                            Text(text = stringResource(Res.string.propose_from), style = MaterialTheme.typography.titleSmall)
                            current.proposingGroups.forEach { group ->
                                ListItem(
                                    modifier = Modifier.selectable(
                                        selected = group == current.selectedGroup,
                                        role = Role.RadioButton,
                                        onClick = { viewModel.select(group) },
                                    ),
                                    leadingContent = { RadioButton(selected = group == current.selectedGroup, onClick = null) },
                                    headlineContent = { Text(text = current.names[group] ?: group.take(12), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                )
                            }
                        }

                        NostrProfileFields(fields)
                    }
                }
            }
        }
    }
}
