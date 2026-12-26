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
import mobi.giza.compose.bunker.BunkerSanitizer
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatus
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.ChangeProblem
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
import mobi.giza.compose.resources.open_the_signing_session
import mobi.giza.compose.resources.profile_problem_cannot_sign
import mobi.giza.compose.resources.profile_problem_group_without_inbox
import mobi.giza.compose.resources.profile_problem_no_inbox
import mobi.giza.compose.resources.profile_problem_no_record
import mobi.giza.compose.resources.profile_problem_not_admin
import mobi.giza.compose.resources.profile_problem_not_member
import mobi.giza.compose.resources.this_device_knows_nothing_of_that_confederation
import mobi.giza.compose.resources.waiting_for_the_group_to_sign_its_answer
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationChangeRoute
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
import mobi.giza.compose.nostr.GroupPost
import androidx.compose.runtime.rememberCoroutineScope
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.composable.navigation.routes.AddGroupPostRoute
import mobi.giza.compose.resources.could_not_propose_the_charter
import mobi.giza.compose.resources.propose_the_charter
import mobi.giza.compose.resources.the_charter_names_the_groups
import mobi.giza.compose.resources.confederation_charter_none
import mobi.giza.compose.resources.confederation_charter_signed
import mobi.giza.compose.resources.confederation_charter
import mobi.giza.compose.resources.confederation_has_posted_nothing
import mobi.giza.compose.resources.add_post
import mobi.giza.compose.resources.posts
import mobi.giza.compose.resources.proposals
import mobi.giza.compose.resources.only_admins_see_proposals
import mobi.giza.compose.resources.no_proposals_yet
import mobi.giza.compose.resources.confederation_charter_proposed
import mobi.giza.compose.resources.change_posted
import mobi.giza.compose.resources.change_superseded_charter
import mobi.giza.compose.resources.proposal_kind_profile
import mobi.giza.compose.resources.proposal_kind_post
import mobi.giza.compose.resources.proposal_kind_charter
import mobi.giza.compose.resources.proposal_charter_headline
import mobi.giza.compose.resources.proposal_overline
import mobi.giza.compose.nostr.confederation.ConfederationChangeStatements
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip10Notes.TextNoteEvent
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.ui.graphics.vector.ImageVector
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.managers.ConfederationName

/**
 * A formed confederation, seen from one of its member groups (docs/confederation-profile.md, D1;
 * docs/confederation-proposals.md): its profile, the groups it is made of, the proposals for it to
 * sign something, its posts and its charter.
 *
 * Whatever the confederation signs -- a new profile, a post, its charter -- goes one way: an admin
 * proposes it from their group, the group's quorum signs the proposal to every member group, the
 * others endorse or object by theirs, and the confederation signs once enough have endorsed. So every
 * way to propose here is open to the same people, and leads to the group's signing session.
 *
 * Every member of a member group can open it. Members who are not admins hold none of the groups'
 * statements, so for them it shows what is public -- the charter's groups, the signed profile and
 * posts -- and says why the proposals are missing rather than showing none.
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
    val toSession: (String) -> Unit = { sessionId -> onNavigateToRoute(FrostSigningRoute(activeUserPublicKey, chatRoomId, sessionId)) }

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { Text(text = (state as? ConfederationUIState.Loaded)?.name?.let(ConfederationName::display) ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis) },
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

                    // What it has been asked to sign, of every kind: only the groups' admins hold them.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.proposals), style = MaterialTheme.typography.titleSmall)
                    // A proposal this group is signing now, of whatever kind: one at a time.
                    current.pendingSessionId?.let { sessionId ->
                        Text(text = stringResource(Res.string.waiting_for_the_group_to_sign_its_answer))
                        TextButton(onClick = { toSession(sessionId) }) {
                            Text(stringResource(Res.string.open_the_signing_session))
                        }
                    }
                    when {
                        !current.readsChanges -> EmptyState(message = stringResource(Res.string.only_admins_see_proposals))
                        current.changes.isEmpty() -> EmptyState(message = stringResource(Res.string.no_proposals_yet))
                        else -> current.changes.forEach { change ->
                            ProposalCard(
                                status = change,
                                proposer = current.names[change.change.proposingGroup] ?: change.change.proposingGroup.take(12),
                                onClick = { onNavigateToRoute(ConfederationChangeRoute(activeUserPublicKey, chatRoomId, change.change.id)) },
                            )
                        }
                    }

                    // Its posts, and the way to propose one: a proposal from this group like any other.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.posts), style = MaterialTheme.typography.titleSmall)
                    if (current.readsChanges) {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = current.canEdit && identityCanSign,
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

                    // Its charter: the public statement of the groups it is made of, proposed like the rest.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.confederation_charter), style = MaterialTheme.typography.titleSmall)
                    when {
                        current.charterSigned -> Text(stringResource(Res.string.confederation_charter_signed))
                        current.charterProposed -> Text(stringResource(Res.string.confederation_charter_proposed))
                        current.readsChanges -> {
                            Text(
                                text = stringResource(Res.string.the_charter_names_the_groups),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                enabled = current.canEdit && identityCanSign,
                                onClick = { viewModel.proposeCharter(onSuccess = toSession, onFailure = { notify(couldNotProposeCharter) }) },
                            ) {
                                Text(stringResource(Res.string.propose_the_charter))
                            }
                        }
                        else -> Text(stringResource(Res.string.confederation_charter_none))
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
private fun ConfederationProfileCard(state: ConfederationUIState.Loaded) {
    val profile = state.profile
    Card(modifier = Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = { ProfileAvatar(publicKey = state.confederationId, picture = profile?.picture(), name = profile?.name() ?: state.name) },
            headlineContent = {
                Text(
                    text = profile?.let { it.name() ?: stringResource(Res.string.no_name_on_this_profile) } ?: ConfederationName.display(state.name),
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

/** One proposal: what it would have the confederation sign, where it stands, who proposed it and how far it has got. */
@Composable
private fun ProposalCard(status: ConfederationChangeStatus, proposer: String, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        ListItem(
            leadingContent = { Icon(proposalIcon(status.change.kind), contentDescription = Decorative) },
            headlineContent = { Text(text = proposalHeadline(status.change), maxLines = 2, overflow = TextOverflow.Ellipsis) },
            overlineContent = { Text(stringResource(Res.string.proposal_overline, proposalKindLabel(status.change.kind), changeStateLabel(status))) },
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
internal fun changeStateLabel(status: ConfederationChangeStatus): String = stringResource(
    when (status.state) {
        ConfederationChangeState.OPEN -> Res.string.change_open
        ConfederationChangeState.ENDORSED -> Res.string.change_endorsed
        ConfederationChangeState.PUBLISHED -> if (status.change.kind == TextNoteEvent.KIND) Res.string.change_posted else Res.string.change_published
        ConfederationChangeState.SUPERSEDED ->
            if (status.change.kind == ConfederationKinds.CHARTER) Res.string.change_superseded_charter else Res.string.change_superseded
        ConfederationChangeState.DECLINED -> Res.string.change_declined
        ConfederationChangeState.WITHDRAWN -> Res.string.change_withdrawn
        ConfederationChangeState.EXPIRED -> Res.string.change_expired
    }
)

/** What kind of thing a proposal would have the confederation sign. */
@Composable
internal fun proposalKindLabel(kind: Int): String = stringResource(
    when (kind) {
        MetadataEvent.KIND -> Res.string.proposal_kind_profile
        ConfederationKinds.CHARTER -> Res.string.proposal_kind_charter
        else -> Res.string.proposal_kind_post
    }
)

internal fun proposalIcon(kind: Int): ImageVector = when (kind) {
    MetadataEvent.KIND -> Icons.Default.AccountCircle
    ConfederationKinds.CHARTER -> Icons.Default.Groups
    else -> Icons.Default.Edit
}

/** A proposal in a line: a profile by the name it would give, a post by its words, the charter as itself. */
@Composable
internal fun proposalHeadline(change: ConfederationChangeStatements.Change): String = BunkerSanitizer.clean(
    when (change.kind) {
        MetadataEvent.KIND -> mobi.giza.compose.managers.ConfederationChangeRefusal.metadataOf(change.event)?.anyName()?.takeIf { it.isNotBlank() }
            ?: stringResource(Res.string.no_name_on_this_profile)
        ConfederationKinds.CHARTER -> stringResource(Res.string.proposal_charter_headline)
        else -> change.event.content
    }
)

@Composable
internal fun problemText(problem: ChangeProblem): String = when (problem) {
    ChangeProblem.NoRecord -> stringResource(Res.string.profile_problem_no_record)
    ChangeProblem.NotMember -> stringResource(Res.string.profile_problem_not_member)
    ChangeProblem.CannotSign -> stringResource(Res.string.profile_problem_cannot_sign)
    ChangeProblem.NotAdmin -> stringResource(Res.string.profile_problem_not_admin)
    ChangeProblem.NoInbox -> stringResource(Res.string.profile_problem_no_inbox)
    is ChangeProblem.GroupWithoutInbox -> stringResource(Res.string.profile_problem_group_without_inbox, problem.name)
}
