package mobi.giza.compose.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import mobi.giza.compose.bunker.BunkerSanitizer
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.nostr.confederation.ConfederationChangeAnswer
import mobi.giza.compose.nostr.confederation.ConfederationChangeState
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.about
import mobi.giza.compose.resources.answer_endorsed
import mobi.giza.compose.resources.answer_objected
import mobi.giza.compose.resources.answer_proposed
import mobi.giza.compose.resources.answer_waiting
import mobi.giza.compose.resources.being_signed_waiting_on
import mobi.giza.compose.resources.confederation_groups
import mobi.giza.compose.resources.confederation_proposed_by
import mobi.giza.compose.resources.could_not_ask_the_group_to_answer
import mobi.giza.compose.resources.endorse
import mobi.giza.compose.resources.endorsing_lets_the_confederation_sign
import mobi.giza.compose.resources.n_of_m_endorsements
import mobi.giza.compose.resources.name
import mobi.giza.compose.resources.no_field_changes
import mobi.giza.compose.resources.nostr_address
import mobi.giza.compose.resources.object_to_the_change
import mobi.giza.compose.resources.open_the_signing_session
import mobi.giza.compose.resources.open_until
import mobi.giza.compose.resources.picture_url
import mobi.giza.compose.resources.proposal
import mobi.giza.compose.resources.proposal_overline
import mobi.giza.compose.resources.proposal_charter_explained
import mobi.giza.compose.resources.what_it_would_sign
import mobi.giza.compose.nostr.confederation.ConfederationKinds
import mobi.giza.compose.resources.profile_field_becomes
import mobi.giza.compose.resources.profile_field_empty
import mobi.giza.compose.resources.profile_field_was
import mobi.giza.compose.resources.reason_optional
import mobi.giza.compose.resources.this_device_does_not_hold_that_proposal
import mobi.giza.compose.resources.waiting_for_the_group_to_sign_its_answer
import mobi.giza.compose.resources.website
import mobi.giza.compose.resources.withdraw_the_proposal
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
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ConfederationChangeViewModel
import mobi.giza.compose.ui.view.state.ConfederationChangeUIState
import mobi.giza.compose.ui.view.state.ConfederationChangeUIState.FieldName
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.managers.ConfederationName

/**
 * One proposal for a confederation to sign something, seen from one of its groups
 * (docs/confederation-profile.md, D3; docs/confederation-proposals.md): what it would sign -- a
 * profile field by field, a post's words, the charter -- how every group has answered, and this
 * group's answer. Answering is a group signature, so each button opens a signing session and the
 * screen goes to it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfederationChangeScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    changeId: HexKey,
    initialUIState: ConfederationChangeUIState = ConfederationChangeUIState.Loading,
    chatRepository: ChatRepository,
    confederationRepository: ConfederationRepository,
    onNavigateToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val viewModel: ConfederationChangeViewModel = viewModel(
        factory = ConfederationChangeViewModel.factory(
            activeUserPublicKey = activeUserPublicKey,
            chatRoomId = chatRoomId,
            changeId = changeId,
            initialUIState = initialUIState,
            chatRepository = chatRepository,
            confederationRepository = confederationRepository,
        )
    )
    LaunchedEffect(true) {
        if (initialUIState == ConfederationChangeUIState.Loading) viewModel.initiate()
    }

    val notify = rememberNotifier(rememberCoroutineScope())
    val couldNotAnswer = stringResource(Res.string.could_not_ask_the_group_to_answer)
    val identityCanSign = LocalCanSign.current
    val reasonField = rememberTextFieldState()
    val state by viewModel.uiState.collectAsState()
    val toSession: (String) -> Unit = { sessionId ->
        onNavigateToRoute(FrostSigningRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, sessionId = sessionId))
    }

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(Res.string.proposal), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { padding ->
        ScreenStateTransition(state) { uiState ->
            when (val current = uiState) {
                is ConfederationChangeUIState.Error -> ErrorState(modifier = Modifier.padding(padding), message = current.message, onRetry = null)

                ConfederationChangeUIState.Loading -> LoadingDataIndicator(modifier = Modifier.padding(padding))

                ConfederationChangeUIState.NotHeld -> EmptyState(
                    modifier = Modifier.padding(padding),
                    message = stringResource(Res.string.this_device_does_not_hold_that_proposal),
                )

                is ConfederationChangeUIState.Loaded -> Column(
                    modifier = Modifier.padding(padding).readableContent().fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(MaterialTheme.spacing.screenMargin),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                ) {
                    val change = current.status.change
                    val nameOf = { key: HexKey -> BunkerSanitizer.clean(current.names[key] ?: key.take(12)) }

                    Text(text = ConfederationName.display(BunkerSanitizer.clean(current.confederationName)), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = stringResource(Res.string.proposal_overline, proposalKindLabel(change.kind), changeStateLabel(current.status)),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(text = stringResource(Res.string.confederation_proposed_by, nameOf(change.proposingGroup)))
                    Text(text = stringResource(Res.string.n_of_m_endorsements, current.status.endorsers.size, change.threshold))
                    Text(
                        text = stringResource(Res.string.open_until, Instant.fromEpochSeconds(change.expiresAt).toFormattedTimeAndDateString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // What it would sign: a profile as a difference from the one it edits, anything
                    // else as itself.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.what_it_would_sign), style = MaterialTheme.typography.titleSmall)
                    when {
                        change.isProfile && current.differences.isEmpty() -> Text(stringResource(Res.string.no_field_changes))
                        change.kind == ConfederationKinds.CHARTER -> ListItem(
                            leadingContent = { Icon(proposalIcon(change.kind), contentDescription = Decorative) },
                            headlineContent = { Text(proposalHeadline(change)) },
                            supportingContent = { Text(stringResource(Res.string.proposal_charter_explained)) },
                        )
                        !change.isProfile -> ListItem(
                            leadingContent = { Icon(proposalIcon(change.kind), contentDescription = Decorative) },
                            headlineContent = { Text(BunkerSanitizer.clean(change.event.content)) },
                        )
                    }
                    current.differences.forEach { field ->
                        val empty = stringResource(Res.string.profile_field_empty)
                        ListItem(
                            leadingContent = { Icon(Icons.Default.Edit, contentDescription = Decorative) },
                            headlineContent = { Text(fieldLabel(field.name)) },
                            supportingContent = {
                                Column {
                                    Text(
                                        text = stringResource(Res.string.profile_field_was, field.before?.let(BunkerSanitizer::clean) ?: empty),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(text = stringResource(Res.string.profile_field_becomes, field.after?.let(BunkerSanitizer::clean) ?: empty))
                                }
                            },
                        )
                    }

                    // How every group has answered.
                    HorizontalDivider()
                    Text(text = stringResource(Res.string.confederation_groups), style = MaterialTheme.typography.titleSmall)
                    change.groups.forEach { group ->
                        val answer = current.status.answerOf(group)
                        ListItem(
                            leadingContent = {
                                Icon(
                                    imageVector = when (answer) {
                                        ConfederationChangeAnswer.PROPOSED, ConfederationChangeAnswer.ENDORSED -> Icons.Default.CheckCircle
                                        ConfederationChangeAnswer.OBJECTED -> Icons.Default.Block
                                        ConfederationChangeAnswer.WAITING -> Icons.Default.HourglassEmpty
                                    },
                                    contentDescription = Decorative,
                                )
                            },
                            headlineContent = { Text(text = nameOf(group), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(
                                    stringResource(
                                        when (answer) {
                                            ConfederationChangeAnswer.PROPOSED -> Res.string.answer_proposed
                                            ConfederationChangeAnswer.ENDORSED -> Res.string.answer_endorsed
                                            ConfederationChangeAnswer.OBJECTED -> Res.string.answer_objected
                                            ConfederationChangeAnswer.WAITING -> Res.string.answer_waiting
                                        }
                                    ) + (current.status.answers[group]?.reason?.takeIf { it.isNotBlank() }?.let { ": ${BunkerSanitizer.clean(it)}" } ?: "")
                                )
                            },
                        )
                    }

                    // Once enough groups have endorsed it: who the signing is still waiting on.
                    if (current.status.state == ConfederationChangeState.ENDORSED) {
                        val unvouched = current.status.endorsers.filter { it !in current.status.vouchers.keys }
                        if (unvouched.isNotEmpty()) {
                            Text(
                                text = stringResource(Res.string.being_signed_waiting_on, unvouched.joinToString { nameOf(it) }),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    current.pendingSessionId?.let { sessionId ->
                        HorizontalDivider()
                        Text(text = stringResource(Res.string.waiting_for_the_group_to_sign_its_answer))
                        TextButton(onClick = { toSession(sessionId) }) { Text(stringResource(Res.string.open_the_signing_session)) }
                    }

                    if (current.canEndorseOrObject && identityCanSign) {
                        HorizontalDivider()
                        Text(
                            text = stringResource(Res.string.endorsing_lets_the_confederation_sign),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !current.isActing,
                            onClick = { viewModel.endorse(onSuccess = toSession, onFailure = { notify(couldNotAnswer) }) },
                        ) { Text(stringResource(Res.string.endorse)) }
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            state = reasonField,
                            label = { Text(stringResource(Res.string.reason_optional)) },
                            lineLimits = TextFieldLineLimits.SingleLine,
                        )
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !current.isActing,
                            onClick = { viewModel.objectTo(reasonField.text.toString(), onSuccess = toSession, onFailure = { notify(couldNotAnswer) }) },
                        ) { Text(stringResource(Res.string.object_to_the_change)) }
                    }

                    if (current.canWithdraw && identityCanSign) {
                        HorizontalDivider()
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !current.isActing,
                            onClick = { viewModel.objectTo("", onSuccess = toSession, onFailure = { notify(couldNotAnswer) }) },
                        ) { Text(stringResource(Res.string.withdraw_the_proposal)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun fieldLabel(field: FieldName): String = stringResource(
    when (field) {
        FieldName.NAME -> Res.string.name
        FieldName.ABOUT -> Res.string.about
        FieldName.PICTURE -> Res.string.picture_url
        FieldName.WEBSITE -> Res.string.website
        FieldName.NIP05 -> Res.string.nostr_address
    }
)
