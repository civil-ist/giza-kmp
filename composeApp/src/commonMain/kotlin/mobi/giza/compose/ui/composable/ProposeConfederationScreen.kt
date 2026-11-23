package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.add_group
import mobi.giza.compose.resources.confederation_groups
import mobi.giza.compose.resources.confederation_name
import mobi.giza.compose.resources.confederation_name_supporting
import mobi.giza.compose.resources.could_not_propose_the_confederation
import mobi.giza.compose.resources.fewer_groups_needed
import mobi.giza.compose.resources.group_npub
import mobi.giza.compose.resources.group_npub_supporting
import mobi.giza.compose.resources.groups_needed_to_act
import mobi.giza.compose.resources.groups_needed_to_act_supporting
import mobi.giza.compose.resources.longer
import mobi.giza.compose.resources.looking_for_its_public_profile
import mobi.giza.compose.resources.more_groups_needed
import mobi.giza.compose.resources.no_public_profile_found
import mobi.giza.compose.resources.of
import mobi.giza.compose.resources.only_an_admin_can_propose_a_confederation
import mobi.giza.compose.resources.open_for_days
import mobi.giza.compose.resources.propose_a_confederation
import mobi.giza.compose.resources.propose_confederation
import mobi.giza.compose.resources.remove_group
import mobi.giza.compose.resources.shorter
import mobi.giza.compose.resources.that_group_is_already_on_the_proposal
import mobi.giza.compose.resources.that_is_not_an_npub
import mobi.giza.compose.resources.this_group_cannot_take_part_in_a_confederation
import mobi.giza.compose.resources.this_group_discloses_its_admins
import mobi.giza.compose.resources.this_group_has_no_public_profile
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.resources.proposing_shows_admins_to_the_groups
import mobi.giza.compose.resources.too_many_groups_for_a_confederation
import mobi.giza.compose.resources.this_group_has_no_inbox
import mobi.giza.compose.resources.no_inbox_announced
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.ErrorState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.buttons.ExtendedFab
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ProposeConfederationViewModel
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.GroupLookup
import mobi.giza.compose.ui.view.state.ProposeConfederationUIState.Lookup
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.managers.ConfederationName

/**
 * Proposing that this group and others form a confederation (docs/confederation.md, Phase 6).
 *
 * Says before anything else what proposing means for the member doing it: they coordinate the
 * key ceremony, and every group that accepts discloses its admins to them. Every group is shown
 * by the profile the relays returned for it, since only a group with a public profile can take
 * part (D2). Proposing opens the group's own signing session, and the screen hands over to it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProposeConfederationScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    initialProposeConfederationUIState: ProposeConfederationUIState = ProposeConfederationUIState.Loading,
    chatRepository: ChatRepository,
    nostrRepository: NostrRepository,
    confederationRepository: ConfederationRepository,
    onNavigateToRouteAndPopUpInclusive: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: ProposeConfederationViewModel = viewModel(
        factory = ProposeConfederationViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            chatRoomId = chatRoomId,
            initialProposeConfederationUIState = initialProposeConfederationUIState,
            chatRepository = chatRepository,
            nostrRepository = nostrRepository,
            confederationRepository = confederationRepository,
        )
    )

    LaunchedEffect(true) {
        if (initialProposeConfederationUIState == ProposeConfederationUIState.Loading) viewModel.initiate()
    }

    // Read out here: both are composable and an onClick lambda is not.
    val notify = rememberNotifier(rememberCoroutineScope())
    val couldNotPropose = stringResource(Res.string.could_not_propose_the_confederation)
    val notAnNpub = stringResource(Res.string.that_is_not_an_npub)
    val alreadyOnIt = stringResource(Res.string.that_group_is_already_on_the_proposal)
    val tooMany = stringResource(Res.string.too_many_groups_for_a_confederation, ConfederationKinds.MAX_SUPERGROUP_GROUPS)

    val nameField = rememberTextFieldState()
    val npubField = rememberTextFieldState()
    val state by viewModel.uiState.collectAsState()
    val identityCanSign = LocalCanSign.current

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(Res.string.propose_a_confederation), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
        floatingActionButton = {
            val loaded = state as? ProposeConfederationUIState.Loaded
            if (loaded != null) {
                ExtendedFab(
                    label = stringResource(Res.string.propose_confederation),
                    icon = { Icon(Icons.Default.Hub, contentDescription = Decorative) },
                    enabled = identityCanSign && loaded.canPropose(nameField.text.toString()),
                    onClick = {
                        viewModel.propose(
                            name = nameField.text.toString(),
                            onSuccess = { sessionId ->
                                // Onto the session: nothing is proposed to anyone until the
                                // group signs, and the session is where that happens.
                                onNavigateToRouteAndPopUpInclusive(
                                    FrostSigningRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, sessionId = sessionId)
                                )
                            },
                            onFailure = { notify(couldNotPropose) },
                        )
                    },
                )
            }
        },
    ) { padding ->
        ScreenStateTransition(state) { uiState ->
            when (val current = uiState) {
                is ProposeConfederationUIState.Error -> ErrorState(modifier = Modifier.padding(padding), message = current.message, onRetry = null)

                ProposeConfederationUIState.Loading -> LoadingDataIndicator(modifier = Modifier.padding(padding))

                is ProposeConfederationUIState.Loaded -> Column(
                    modifier = Modifier.padding(padding).readableContent().fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(MaterialTheme.spacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                ) {
                    Text(
                        text = stringResource(Res.string.proposing_shows_admins_to_the_groups),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!current.isAdmin) {
                        Text(
                            text = stringResource(Res.string.only_an_admin_can_propose_a_confederation),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (current.adminCount != null && current.groupThreshold != null) {
                        Text(
                            text = stringResource(Res.string.this_group_discloses_its_admins, current.adminCount, current.groupThreshold),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = stringResource(Res.string.this_group_cannot_take_part_in_a_confederation),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        state = nameField,
                        // Drawn around the field, never stored: the name proposed is what
                        // is typed (docs/group-name-braces.md, D10).
                        prefix = { Text(ConfederationName.PREFIX) },
                        suffix = { Text(ConfederationName.SUFFIX) },
                        label = { Text(stringResource(Res.string.confederation_name)) },
                        supportingText = { Text(stringResource(Res.string.confederation_name_supporting)) },
                        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
                    )

                    Text(text = stringResource(Res.string.confederation_groups), style = MaterialTheme.typography.titleSmall)
                    GroupLookupRow(group = current.ownGroup, isThisGroup = true, onRemove = null)
                    if (current.isAdmin && !current.hasInbox) {
                        Text(
                            text = stringResource(Res.string.this_group_has_no_inbox),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (current.ownGroup.lookup is Lookup.NotFound) {
                        Text(
                            text = stringResource(Res.string.this_group_has_no_public_profile),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    current.invitees.forEach { invitee ->
                        GroupLookupRow(group = invitee, isThisGroup = false, onRemove = { viewModel.removeGroup(invitee.publicKey) })
                    }

                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        state = npubField,
                        label = { Text(stringResource(Res.string.group_npub)) },
                        supportingText = { Text(stringResource(Res.string.group_npub_supporting)) },
                        lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
                    )
                    TextButton(
                        onClick = {
                            when (viewModel.addGroup(npubField.text.toString())) {
                                ProposeConfederationViewModel.AddResult.ADDED -> npubField.clearText()
                                ProposeConfederationViewModel.AddResult.NOT_AN_NPUB -> notify(notAnNpub)
                                ProposeConfederationViewModel.AddResult.ALREADY_ON_IT -> notify(alreadyOnIt)
                                ProposeConfederationViewModel.AddResult.TOO_MANY -> notify(tooMany)
                            }
                        }
                    ) {
                        Icon(Icons.Default.Add, contentDescription = Decorative)
                        Text(text = stringResource(Res.string.add_group))
                    }

                    Stepper(
                        title = stringResource(Res.string.groups_needed_to_act),
                        value = stringResource(Res.string.of, current.threshold, current.groupCount),
                        supporting = stringResource(Res.string.groups_needed_to_act_supporting, current.threshold, current.groupCount),
                        canDecrease = current.threshold > 2,
                        canIncrease = current.threshold < current.groupCount,
                        decrease = stringResource(Res.string.fewer_groups_needed),
                        increase = stringResource(Res.string.more_groups_needed),
                        onChange = { viewModel.setThreshold(current.threshold + it) },
                    )

                    Stepper(
                        title = stringResource(Res.string.open_for_days, current.expiryDays),
                        value = current.expiryDays.toString(),
                        supporting = null,
                        canDecrease = current.expiryDays > 1,
                        canIncrease = current.expiryDays < ProposeConfederationViewModel.MAX_EXPIRY_DAYS,
                        decrease = stringResource(Res.string.shorter),
                        increase = stringResource(Res.string.longer),
                        onChange = { viewModel.setExpiryDays(current.expiryDays + it) },
                    )
                }
            }
        }
    }
}

/** A group on the proposal, by the profile the relays returned, or what is still being asked. */
@Composable
private fun GroupLookupRow(group: GroupLookup, isThisGroup: Boolean, onRemove: (() -> Unit)?) {
    val found = group.lookup as? Lookup.Found
    val noInbox = group.lookup as? Lookup.NoInbox
    val npub = group.publicKey.hexToByteArray().toNpub()
    ListItem(
        leadingContent = {
            ProfileAvatar(size = MaterialTheme.spacing.space500, publicKey = group.publicKey, picture = found?.picture ?: noInbox?.picture, name = found?.name ?: noInbox?.name)
        },
        headlineContent = { Text(text = found?.name ?: noInbox?.name ?: npub, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            when (group.lookup) {
                Lookup.Looking -> Text(stringResource(Res.string.looking_for_its_public_profile))
                Lookup.NotFound -> Text(stringResource(Res.string.no_public_profile_found), color = MaterialTheme.colorScheme.error)
                is Lookup.NoInbox -> Text(stringResource(Res.string.no_inbox_announced), color = MaterialTheme.colorScheme.error)
                is Lookup.Found -> Text(text = npub, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        trailingContent = if (onRemove != null && !isThisGroup) {
            {
                IconButton(onClick = onRemove) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.remove_group))
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun Stepper(
    title: String,
    value: String,
    supporting: String?,
    canDecrease: Boolean,
    canIncrease: Boolean,
    decrease: String,
    increase: String,
    onChange: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
        Text(text = title, style = MaterialTheme.typography.titleSmall)
        Row(
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledIconButton(onClick = { onChange(-1) }, enabled = canDecrease) {
                Icon(Icons.Default.Remove, contentDescription = decrease)
            }
            Text(text = value, style = MaterialTheme.typography.titleMedium)
            FilledIconButton(onClick = { onChange(1) }, enabled = canIncrease) {
                Icon(Icons.Default.Add, contentDescription = increase)
            }
        }
        if (supporting != null) {
            Text(text = supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
