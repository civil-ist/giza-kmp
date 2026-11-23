package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeState
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeStatus
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.ProfileChangeProblem
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.change_declined
import mobi.giza.compose.resources.change_endorsed
import mobi.giza.compose.resources.change_expired
import mobi.giza.compose.resources.change_open
import mobi.giza.compose.resources.change_published
import mobi.giza.compose.resources.change_superseded
import mobi.giza.compose.resources.change_withdrawn
import mobi.giza.compose.resources.confederation_groups
import mobi.giza.compose.resources.confederation_groups_to_act
import mobi.giza.compose.resources.confederation_has_no_profile_yet
import mobi.giza.compose.resources.confederation_profile
import mobi.giza.compose.resources.confederation_proposed_by
import mobi.giza.compose.resources.edit_the_confederations_profile
import mobi.giza.compose.resources.how_it_was_formed
import mobi.giza.compose.resources.n_admins_hold_its_key
import mobi.giza.compose.resources.n_of_m_endorsements
import mobi.giza.compose.resources.no_name_on_this_profile
import mobi.giza.compose.resources.no_profile_changes_yet
import mobi.giza.compose.resources.only_admins_see_profile_changes
import mobi.giza.compose.resources.open_the_signing_session
import mobi.giza.compose.resources.profile_changes
import mobi.giza.compose.resources.profile_problem_cannot_sign
import mobi.giza.compose.resources.profile_problem_group_without_inbox
import mobi.giza.compose.resources.profile_problem_no_inbox
import mobi.giza.compose.resources.profile_problem_no_record
import mobi.giza.compose.resources.profile_problem_not_admin
import mobi.giza.compose.resources.profile_problem_not_member
import mobi.giza.compose.resources.this_device_knows_nothing_of_that_confederation
import mobi.giza.compose.resources.waiting_for_the_group_to_sign_its_answer
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationProfileChangeRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationProposalRoute
import mobi.giza.compose.ui.composable.navigation.routes.EditConfederationProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ConfederationViewModel
import mobi.giza.compose.ui.view.state.ConfederationUIState
import mobi.giza.compose.database.model.ConfederationSigningStage
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.nostr.GroupPost
import androidx.compose.runtime.rememberCoroutineScope
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.AddGroupPostRoute
import mobi.giza.compose.resources.could_not_propose_the_charter
import mobi.giza.compose.resources.signing_failed
import mobi.giza.compose.resources.signing_complete
import mobi.giza.compose.resources.signing_in_progress
import mobi.giza.compose.resources.waiting_for_your_answer
import mobi.giza.compose.resources.nothing_is_being_signed
import mobi.giza.compose.resources.confederation_signing_attempts
import mobi.giza.compose.resources.propose_the_charter
import mobi.giza.compose.resources.the_charter_names_the_groups
import mobi.giza.compose.resources.confederation_charter_none
import mobi.giza.compose.resources.confederation_charter_signed
import mobi.giza.compose.resources.confederation_charter
import mobi.giza.compose.resources.confederation_has_posted_nothing
import mobi.giza.compose.resources.add_post
import mobi.giza.compose.resources.posts
import org.jetbrains.compose.resources.stringResource

/**
 * A formed confederation, seen from one of its member groups (docs/confederation-profile.md, D1):
 * its profile, the groups it is made of, and the changes to its profile, with the way to propose one.
 *
 * Every member of a member group can open it. Members who are not admins hold none of the groups'
 * statements, so for them it shows what is public -- the charter's groups and the signed profile --
 * and says why the changes are missing rather than showing none.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfederationScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    confederationId: HexKey,
    initialConfederationUIState: ConfederationUIState = ConfederationUIState.Loading,
    chatRepository: ChatRepository,
    confederationRepository: ConfederationRepository,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: ConfederationViewModel = viewModel(
        factory = ConfederationViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            chatRoomId = chatRoomId,
            confederationId = confederationId,
            initialConfederationUIState = initialConfederationUIState,
            chatRepository = chatRepository,
            confederationRepository = confederationRepository,
        )
    )
    LaunchedEffect(true) {
        if (initialConfederationUIState == ConfederationUIState.Loading) viewModel.initiate()
    }
    val state by viewModel.uiState.collectAsState()
    val identityCanSign = LocalCanSign.current
    // Read out here: both are composable and an onClick lambda is not.
    val notify = rememberNotifier(rememberCoroutineScope())
    val couldNotProposeCharter = stringResource(Res.string.could_not_propose_the_charter)

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(text = (state as? ConfederationUIState.Loaded)?.name ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { padding ->
        ScreenStateTransition(state) { uiState ->
            when (val current = uiState) {
                is ConfederationUIState.Error -> ErrorState(modifier = Modifier.padding(padding), message = current.message, onRetry = null)

                ConfederationUIState.Loading -> LoadingDataIndicator(modifier = Modifier.padding(padding))

                ConfederationUIState.NotHeld -> EmptyState(
                    modifier = Modifier.padding(padding),
                    message = stringResource(Res.string.this_device_knows_nothing_of_that_confederation),
                )

                is ConfederationUIState.Loaded -> Column(
                    modifier = Modifier.padding(padding).readableContent().fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(MaterialTheme.spacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                ) {
                    // The profile, as the confederation signed it.
                    Text(text = stringResource(Res.string.confederation_profile), style = MaterialTheme.typography.titleSmall)
                    ConfederationProfileCard(current)

                    current.pendingSessionId?.let { sessionId ->
                        Text(text = stringResource(Res.string.waiting_for_the_group_to_sign_its_answer))
                        TextButton(onClick = { onNavigateToRoute(FrostSigningRoute(activeUserPublicKey, chatRoomId, sessionId)) }) {
                            Text(stringResource(Res.string.open_the_signing_session))
                        }
                    }
                    if (current.readsChanges) {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = current.canEdit && identityCanSign,
                            onClick = { onNavigateToRoute(EditConfederationProfileRoute(activeUserPublicKey, chatRoomId, confederationId)) },
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = Decorative)
                            Text(text = stringResource(Res.string.edit_the_confederations_profile), modifier = Modifier.padding(start = MaterialTheme.spacing.relatedGap))
                        }
                        current.problem?.let { problem ->
                            Text(
                                text = problemText(problem),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // The groups it is made of.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.confederation_groups), style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = stringResource(Res.string.confederation_groups_to_act, current.threshold, current.groups.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    current.groups.forEach { group ->
                        ListItem(
                            leadingContent = { Icon(Icons.Default.Groups, contentDescription = Decorative) },
                            headlineContent = { Text(text = group.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = if (group.roleHolders.isEmpty()) null else {
                                {
                                    Column {
                                        Text(stringResource(Res.string.n_admins_hold_its_key, group.roleHolders.size))
                                        Text(
                                            text = group.roleHolders.joinToString(", "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            },
                        )
                    }

                    // The changes to its profile: only the groups' admins hold them.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.profile_changes), style = MaterialTheme.typography.titleSmall)
                    when {
                        !current.readsChanges -> EmptyState(message = stringResource(Res.string.only_admins_see_profile_changes))
                        current.changes.isEmpty() -> EmptyState(message = stringResource(Res.string.no_profile_changes_yet))
                        else -> current.changes.forEach { change ->
                            ProfileChangeCard(
                                status = change,
                                proposer = current.names[change.change.proposingGroup] ?: change.change.proposingGroup.take(12),
                                onClick = { onNavigateToRoute(ConfederationProfileChangeRoute(activeUserPublicKey, chatRoomId, change.change.id)) },
                            )
                        }
                    }

                    // Its posts, and the way to propose one for a member who holds a seat
                    // (docs/confederation-room-removal.md, D9).
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.posts), style = MaterialTheme.typography.titleSmall)
                    if (current.holdsSeat) {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = identityCanSign,
                            onClick = { onNavigateToRoute(AddGroupPostRoute(activeUserPublicKey, chatRoomId, relayHint = null, confederationId = confederationId)) },
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = Decorative)
                            Text(text = stringResource(Res.string.add_post), modifier = Modifier.padding(start = MaterialTheme.spacing.relatedGap))
                        }
                    }
                    if (current.posts.isEmpty()) {
                        EmptyState(message = stringResource(Res.string.confederation_has_posted_nothing))
                    } else {
                        current.posts.forEach { post -> ConfederationPostCard(post) }
                    }

                    // Its charter: the public statement of the groups it is made of.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.confederation_charter), style = MaterialTheme.typography.titleSmall)
                    when {
                        current.charterSigned -> Text(stringResource(Res.string.confederation_charter_signed))
                        current.holdsSeat -> {
                            Text(
                                text = stringResource(Res.string.the_charter_names_the_groups),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                enabled = identityCanSign,
                                onClick = {
                                    viewModel.proposeCharter(
                                        onSuccess = { attemptId -> onNavigateToRoute(ConfederationSigningRoute(activeUserPublicKey = activeUserPublicKey, attemptId = attemptId)) },
                                        onFailure = { notify(couldNotProposeCharter) },
                                    )
                                },
                            ) {
                                Text(stringResource(Res.string.propose_the_charter))
                            }
                        }
                        else -> Text(stringResource(Res.string.confederation_charter_none))
                    }

                    // What it is signing, and what it asked this person: a seat's work.
                    if (current.holdsSeat) {
                        HorizontalDivider()
                        Text(text = stringResource(Res.string.confederation_signing_attempts), style = MaterialTheme.typography.titleSmall)
                        if (current.attempts.isEmpty()) {
                            EmptyState(message = stringResource(Res.string.nothing_is_being_signed))
                        } else {
                            current.attempts.forEach { attempt ->
                                SigningAttemptCard(
                                    attempt = attempt,
                                    onClick = { onNavigateToRoute(ConfederationSigningRoute(activeUserPublicKey = activeUserPublicKey, attemptId = attempt.id)) },
                                )
                            }
                        }
                    }

                    HorizontalDivider()
                    current.formingProposalId?.let { proposalId ->
                        TextButton(onClick = { onNavigateToRoute(ConfederationProposalRoute(activeUserPublicKey, chatRoomId, proposalId)) }) {
                            Text(stringResource(Res.string.how_it_was_formed))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfederationPostCard(post: GroupPost) {
    Card(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = { Text(text = post.content, maxLines = 6, overflow = TextOverflow.Ellipsis) },
            supportingContent = {
                Text(
                    text = post.postedAt.toFormattedTimeAndDateString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }
}

@Composable
private fun SigningAttemptCard(attempt: ConfederationUIState.Attempt, onClick: () -> Unit) {
    val summary = attempt.event?.let { ProposedEvent.summarize(it) }
    Card(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        ListItem(
            overlineContent = {
                Text(
                    stringResource(
                        when {
                            attempt.stage == ConfederationSigningStage.COMPLETE -> Res.string.signing_complete
                            attempt.stage == ConfederationSigningStage.FAILED -> Res.string.signing_failed
                            attempt.awaitingYou -> Res.string.waiting_for_your_answer
                            else -> Res.string.signing_in_progress
                        }
                    )
                )
            },
            headlineContent = { Text(text = summary?.label.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = summary?.detail?.let { detail -> { Text(text = detail, maxLines = 2, overflow = TextOverflow.Ellipsis) } },
            trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
        )
    }
}

@Composable
private fun ConfederationProfileCard(state: ConfederationUIState.Loaded) {
    val profile = state.profile
    Card(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = { ProfileAvatar(publicKey = state.confederationId, picture = profile?.picture(), name = profile?.name() ?: state.name) },
            headlineContent = {
                Text(
                    text = profile?.let { it.name() ?: stringResource(Res.string.no_name_on_this_profile) } ?: state.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    if (profile == null) {
                        Text(stringResource(Res.string.confederation_has_no_profile_yet))
                    } else {
                        profile.nip05()?.let { Text(text = it, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        profile.about()?.let { Text(text = it, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                        profile.website()?.let { Text(text = it, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    Text(
                        text = state.confederationId.hexToByteArray().toNpub(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
        )
    }
}

@Composable
private fun ProfileChangeCard(status: ConfederationProfileChangeStatus, proposer: String, onClick: () -> Unit) {
    val name = mobi.giza.compose.managers.ConfederationProfileRefusal.metadataOf(status.change.profile)?.anyName()?.takeIf { it.isNotBlank() }
    Card(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        ListItem(
            headlineContent = { Text(text = name ?: stringResource(Res.string.no_name_on_this_profile), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            overlineContent = { Text(changeStateLabel(status.state)) },
            supportingContent = {
                Column {
                    Text(stringResource(Res.string.confederation_proposed_by, proposer))
                    Text(
                        text = stringResource(Res.string.n_of_m_endorsements, status.endorsers.size, status.change.threshold),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = kotlin.time.Instant.fromEpochSeconds(status.change.createdAt).toFormattedTimeAndDateString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
        )
    }
}

@Composable
internal fun changeStateLabel(state: ConfederationProfileChangeState): String = stringResource(
    when (state) {
        ConfederationProfileChangeState.OPEN -> Res.string.change_open
        ConfederationProfileChangeState.ENDORSED -> Res.string.change_endorsed
        ConfederationProfileChangeState.PUBLISHED -> Res.string.change_published
        ConfederationProfileChangeState.SUPERSEDED -> Res.string.change_superseded
        ConfederationProfileChangeState.DECLINED -> Res.string.change_declined
        ConfederationProfileChangeState.WITHDRAWN -> Res.string.change_withdrawn
        ConfederationProfileChangeState.EXPIRED -> Res.string.change_expired
    }
)

@Composable
internal fun problemText(problem: ProfileChangeProblem): String = when (problem) {
    ProfileChangeProblem.NoRecord -> stringResource(Res.string.profile_problem_no_record)
    ProfileChangeProblem.NotMember -> stringResource(Res.string.profile_problem_not_member)
    ProfileChangeProblem.CannotSign -> stringResource(Res.string.profile_problem_cannot_sign)
    ProfileChangeProblem.NotAdmin -> stringResource(Res.string.profile_problem_not_admin)
    ProfileChangeProblem.NoInbox -> stringResource(Res.string.profile_problem_no_inbox)
    is ProfileChangeProblem.GroupWithoutInbox -> stringResource(Res.string.profile_problem_group_without_inbox, problem.name)
}
