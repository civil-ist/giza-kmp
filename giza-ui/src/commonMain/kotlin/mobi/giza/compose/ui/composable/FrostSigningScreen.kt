package mobi.giza.compose.ui.composable

import mobi.giza.compose.managers.WalletRefusal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.bunker.BunkerSanitizer
import mobi.giza.compose.bunker.Nip34RepositoryState
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.ask_again
import mobi.giza.compose.resources.asked_again
import mobi.giza.compose.resources.asked_again_recently
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import mobi.giza.compose.resources.asked_again_to_sign
import mobi.giza.compose.resources.declined_to_sign
import mobi.giza.compose.resources.device_auth_confirm_remote_subtitle
import mobi.giza.compose.resources.device_auth_confirm_remote_title
import mobi.giza.compose.resources.device_remote_signing_status_approved
import mobi.giza.compose.resources.device_remote_signing_status_awaiting_confirm
import mobi.giza.compose.resources.device_remote_signing_status_declined
import mobi.giza.compose.resources.device_remote_signing_status_expired
import mobi.giza.compose.resources.device_remote_signing_status_offline
import mobi.giza.compose.resources.device_remote_signing_status_rejected
import mobi.giza.compose.resources.device_remote_signing_status_sent
import mobi.giza.compose.resources.don_t_sign
import mobi.giza.compose.resources.events_signed_together
import mobi.giza.compose.resources.everyone_has_answered_this_session
import mobi.giza.compose.resources.everyone_has_signed_this_session
import mobi.giza.compose.resources.frost_anchor_confirm_remote_approve
import mobi.giza.compose.resources.frost_anchor_confirm_remote_decline
import mobi.giza.compose.resources.frost_anchor_pending_approve_body
import mobi.giza.compose.resources.frost_anchor_pending_decline_body
import mobi.giza.compose.resources.frost_anchor_pending_request_title
import mobi.giza.compose.resources.frost_anchor_reject_remote_request
import mobi.giza.compose.resources.frost_remote_action_failed
import mobi.giza.compose.resources.frost_remote_approve_via_anchor
import mobi.giza.compose.resources.frost_remote_custody_held_on
import mobi.giza.compose.resources.frost_remote_decline_via_anchor
import mobi.giza.compose.resources.has_not_taken_part_yet
import mobi.giza.compose.resources.members
import mobi.giza.compose.resources.members_have_not_answered
import mobi.giza.compose.resources.nip34_advisory_notice
import mobi.giza.compose.resources.nip34_checking_relays
import mobi.giza.compose.resources.nip34_copy_sha
import mobi.giza.compose.resources.nip34_direct_push_warning
import mobi.giza.compose.resources.nip34_hide_raw_event
import mobi.giza.compose.resources.nip34_inspect_raw_event
import mobi.giza.compose.resources.nip34_known_group_attestation
import mobi.giza.compose.resources.nip34_known_group_notice
import mobi.giza.compose.resources.nip34_matched_attestations
import mobi.giza.compose.resources.nip34_matched_patches
import mobi.giza.compose.resources.nip34_matched_prs
import mobi.giza.compose.resources.nip34_no_previous_state
import mobi.giza.compose.resources.nip34_open_commit
import mobi.giza.compose.resources.nip34_open_repo
import mobi.giza.compose.resources.nip34_partial_direct_push_warning
import mobi.giza.compose.resources.nip34_ref_added
import mobi.giza.compose.resources.nip34_ref_changes
import mobi.giza.compose.resources.nip34_ref_deleted
import mobi.giza.compose.resources.nip34_ref_force_push
import mobi.giza.compose.resources.nip34_ref_unchanged
import mobi.giza.compose.resources.nip34_ref_updated
import mobi.giza.compose.resources.nip34_ref_updated_unverified_ancestry
import mobi.giza.compose.resources.nip34_retry_lookup
import mobi.giza.compose.resources.nip34_sha_copied
import mobi.giza.compose.resources.nip34_unexpected_content_warning
import mobi.giza.compose.resources.nip34_unsafe_identifier_warning
import mobi.giza.compose.resources.one_member_has_not_answered
import mobi.giza.compose.resources.one_signer_has_not_signed
import mobi.giza.compose.resources.read_to_the_end_of_the_list_to_sign
import mobi.giza.compose.resources.ready_to_sign
import mobi.giza.compose.resources.sign
import mobi.giza.compose.resources.sign_with_the_group_s_key
import mobi.giza.compose.resources.signed_their_part
import mobi.giza.compose.resources.signers_have_not_signed
import mobi.giza.compose.resources.stored_secret_signing_footer_many
import mobi.giza.compose.resources.stored_secret_signing_footer_one
import mobi.giza.compose.resources.stored_secret_signs_as
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.managers.FrostSigningManager
import mobi.giza.compose.managers.RemoteFrostSigningDecision
import mobi.giza.compose.managers.RemoteFrostSigningStatus
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.ConfederationRepository
import mobi.giza.compose.repository.FrostSigningRepository
import mobi.giza.compose.security.LocalDeviceAuthorizer
import mobi.giza.compose.text.ProposedEvent
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.FrostSigningViewModel
import mobi.giza.compose.ui.view.state.DeviceGroupGateway
import mobi.giza.compose.ui.view.state.FrostSigningUIState
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import org.jetbrains.compose.resources.stringResource

/**
 * One signing session, and the member's decision about it.
 *
 * A ceremony gets three approval screens because it asks three different
 * questions. Signing asks one — sign this or do not — so there is one screen,
 * and it has to carry the whole case for the answer: what is being signed, who
 * else has agreed, and what the group is still waiting on.
 *
 * It stays useful after the decision. A session cannot finish until enough
 * members take part, so a member who has already signed still needs to see
 * whose door to knock on, and the ladder is the only place that says.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FrostSigningScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    sessionId: String,
    initialFrostSigningUIState: FrostSigningUIState = FrostSigningUIState.Loading,
    chatRepository: ChatRepository,
    frostSigningRepository: FrostSigningRepository,
    confederationRepository: ConfederationRepository,
    deviceGroupGateway: DeviceGroupGateway? = null,
    authorizer: LocalDeviceAuthorizer? = null,
    onNavigateBack: () -> Unit,
) {
    val frostSigningViewModel: FrostSigningViewModel = viewModel(
        factory = FrostSigningViewModel.factory(
            chatRoomId = chatRoomId,
            sessionId = sessionId,
            activeUserPublicKey = activeUserPublicKey,
            initialFrostSigningUIState = initialFrostSigningUIState,
            chatRepository = chatRepository,
            frostSigningRepository = frostSigningRepository,
            confederationRepository = confederationRepository,
            deviceGroupGateway = deviceGroupGateway,
        )
    )

    // Nothing loads the room or starts watching the session until this runs.
    LaunchedEffect(true) {
        if (initialFrostSigningUIState == FrostSigningUIState.Loading) {
            frostSigningViewModel.initiate()
        }
    }

    // Both of these are composable and an onClick lambda is not, so they are
    // read here rather than in the handler. The notifier takes the caller's
    // scope on purpose -- see rememberNotifier.
    val notify = rememberNotifier(rememberCoroutineScope())

    // Four messages for two outcomes, because the knock is not for the same
    // thing at every stage: before the signers are chosen it asks members who
    // have said nothing to answer, and after it asks the chosen signers for the
    // one part nobody else can send. All four are read here, before it is known
    // which stage the session is at, because `stringResource` is composable and
    // an onClick lambda is not.
    val askedAgain = stringResource(Res.string.asked_again)
    val askedAgainToSign = stringResource(Res.string.asked_again_to_sign)
    val everyoneAnswered = stringResource(Res.string.everyone_has_answered_this_session)
    val everyoneSigned = stringResource(Res.string.everyone_has_signed_this_session)

    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(Res.string.sign_with_the_group_s_key),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = { NavigateBackButton(onNavigateBack) }
            )
        }
    ) { padding ->
        when (val state = frostSigningViewModel.frostSigningUIState) {
            is FrostSigningUIState.Loading -> Loading(padding)

            is FrostSigningUIState.Error -> Column(
                modifier = Modifier.fillMaxWidth().padding(padding).readableContent().padding(MaterialTheme.spacing.space250),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(MaterialTheme.spacing.space600))
                Text(text = state.message, textAlign = TextAlign.Center)
            }

            is FrostSigningUIState.Loaded -> {
                // Loaded means the room is loaded, not the session: initiate() sets
                // this state and only then starts collecting, so the first emission
                // always has a null session. Reading that as "no such session" would
                // flash an error on the way in.
                val session = state.session ?: return@Scaffold Loading(padding)

                // A Bennu peer's transaction or sweep: declined on arrival, never put
                // to this device, and said as what it is rather than read.
                val isWallet = session.subject != FrostSigningSubject.EVENTS
                val proposed = if (isWallet) emptyList() else frostSigningViewModel.proposedEvents(state.items)

                // Every event of the batch has to be readable before any of it can
                // be signed. A member cannot check what they cannot see, and a
                // batch is all-or-nothing: agreeing to the two that rendered would
                // be agreeing to the third as well.
                val readable = !isWallet && state.items.isNotEmpty() && proposed.size == state.items.size

                // What has to be scrolled past before signing: each event of a batch.
                val listed = if (isWallet) 1 else proposed.size

                val scrollState = rememberScrollState()
                val visibleRawInspectionIds = remember { mutableStateMapOf<HexKey, Boolean>() }

                Column(
                    modifier = Modifier
                        .padding(padding)
                        .readableContent()
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(MaterialTheme.spacing.space250),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space200)
                ) {
                    when {
                        isWallet -> Text(text = WalletRefusal.REASON, color = MaterialTheme.colorScheme.error)
                        else -> WhatIsBeingSigned(
                            events = proposed,
                            expected = state.items.size,
                            signsAs = state.signsAs,
                            signsAsPubKey = state.signsAsPubKey,
                            nip34Previews = state.nip34Previews,
                            currentMediaPolicy = { state.localChatRoom.chatRoom.toMlsGroup()?.currentGroupState()?.encryptedMedia },
                            onRefreshNip34 = { frostSigningViewModel.refreshNip34Context() },
                            onRawInspectionVisibilityChanged = { eventId, visible ->
                                if (visible) visibleRawInspectionIds[eventId] = true
                                else visibleRawInspectionIds.remove(eventId)
                            },
                            onNotify = notify,
                        )
                    }

                    // A confederation event's terms and what this device could not check
                    // about it, for the member to weigh. docs/confederation.md, D6.
                    state.proposalNotes.forEach { note ->
                        Text(text = BunkerSanitizer.clean(note), style = MaterialTheme.typography.bodySmall)
                    }

                    HorizontalDivider()

                    Text(
                        text = statusOf(session, declined = state.declined.size),
                        style = MaterialTheme.typography.bodyMedium
                    )

                    session.failureReason?.let { reason ->
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    HorizontalDivider()

                    Text(
                        text = stringResource(Res.string.members),
                        style = MaterialTheme.typography.labelMedium
                    )

                    // Named rather than counted, for the same reason the ceremony's
                    // ladder names people: "1 of 2" does not tell anyone whose door
                    // to knock on, and a session stalls until somebody knocks.
                    //
                    // The share holders, not the room. A member added to the room
                    // after its key was made holds no share, and so can neither
                    // sign nor refuse -- listing them would name a door that cannot
                    // answer. See FrostSigningUIState.Loaded.members.
                    state.members.forEach { localParticipant ->
                        val member = localParticipant.participant.participantPublicKey

                        Card {
                            ListItem(
                                leadingContent = {
                                    ProfileAvatar(
                                        publicKey = member,
                                        profile = localParticipant.profile
                                    )
                                },
                                trailingContent = {
                                    when {
                                        member in state.signed -> Icon(
                                            Icons.Default.CheckCircle,
                                            contentDescription = "Signed",
                                            tint = MaterialTheme.colorScheme.primary
                                        )

                                        member in state.offeredNonce -> Icon(
                                            Icons.Default.HourglassEmpty,
                                            contentDescription = "Ready to sign"
                                        )

                                        // Quiet rather than red: a refusal the
                                        // session survives is not an error, and
                                        // the one it does not survive ends the
                                        // session, which the status line says.
                                        member in state.declined -> Icon(
                                            Icons.Default.Block,
                                            contentDescription = "Declined",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )

                                        else -> Icon(
                                            Icons.Default.RadioButtonUnchecked,
                                            contentDescription = "Not yet",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                headlineContent = {
                                    Text(
                                        text = localParticipant.profile
                                            ?.humanReadableNameOrPubkey()
                                            ?: member
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        text = when {
                                            member in state.signed -> stringResource(Res.string.signed_their_part)
                                            member in state.offeredNonce -> stringResource(Res.string.ready_to_sign)
                                            member in state.declined -> stringResource(Res.string.declined_to_sign)
                                            else -> stringResource(Res.string.has_not_taken_part_yet)
                                        }
                                    )
                                }
                            )
                        }
                    }

                    // The coordinator's knock, under the list of doors it is for.
                    //
                    // A session can wait forever on a member whose copy of the
                    // proposal never arrived -- MLS dropped the generation it came
                    // in at, or a disappearing-message group expired it off the
                    // relay -- and neither heals on its own. Repeating the proposal
                    // is the only thing that reaches them, and it also names them,
                    // so that a member whose own answer went missing on the way
                    // here says it again.
                    if (state.canResend) {
                        HorizontalDivider()

                        // What they are short of, which is not the same thing at
                        // both stages: past the nonces the members named here
                        // have answered once already, and the rows above say so.
                        val collectingPartials =
                            session.stage == FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES

                        Text(
                            text = when {
                                collectingPartials && state.silent.size == 1 ->
                                    stringResource(Res.string.one_signer_has_not_signed)

                                collectingPartials -> stringResource(
                                    Res.string.signers_have_not_signed,
                                    state.silent.size
                                )

                                state.silent.size == 1 ->
                                    stringResource(Res.string.one_member_has_not_answered)

                                else -> stringResource(
                                    Res.string.members_have_not_answered,
                                    state.silent.size
                                )
                            },
                            style = MaterialTheme.typography.bodySmall
                        )

                        // Disabled rather than hidden while the cooldown runs. A
                        // control that vanishes after a tap reads as one that
                        // failed, and what happened is that it worked.
                        val waiting = state.resendAvailableAt != null

                        if (waiting) {
                            Text(
                                text = stringResource(Res.string.asked_again_recently),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Button(
                            enabled = !waiting && !frostSigningViewModel.isActionPending.value,
                            onClick = {
                                frostSigningViewModel.resend { sent ->
                                    notify(
                                        when {
                                            sent && collectingPartials -> askedAgainToSign
                                            sent -> askedAgain
                                            collectingPartials -> everyoneSigned
                                            else -> everyoneAnswered
                                        }
                                    )
                                }
                            }
                        ) {
                            Icon(Icons.Default.Campaign, contentDescription = Decorative)
                            Spacer(modifier = Modifier.width(MaterialTheme.spacing.space125))
                            Text(stringResource(Res.string.ask_again))
                        }
                    }

                    // Asked rather than re-derived: the manager owns when a session
                    // is still waiting on its owner, and a second copy of that rule
                    // here is a second copy to keep in step.
                    if (FrostSigningManager.isAwaitingApproval(session, state.items)) {
                        HorizontalDivider()

                        Text(
                            text = "Nothing has been published from this device yet. Signing " +
                                "puts your share behind " +
                                (if (proposed.size > 1) "all ${proposed.size} of these events" else "this event") +
                                "; it cannot be taken back.",
                            style = MaterialTheme.typography.bodySmall
                        )

                        // A batch (or an event whose summary truncates or omits fields)
                        // can hide content below the fold: the Sign button waits until
                        // any required raw inspection is visible and scrolled to the end.
                        val requiredRawEvents = proposed.filter { ev ->
                            if (ev.kind == Nip34RepositoryState.KIND_REPO_STATE) {
                                val preview = state.nip34Previews[ev.id]
                                preview == null || Nip34RepositoryState.requiresMandatoryRawInspection(ev, preview.state)
                            } else {
                                ProposedEvent.hasHiddenDetails(ev)
                            }
                        }
                        val allRequiredRawVisible = requiredRawEvents.all { ev ->
                            visibleRawInspectionIds[ev.id] == true
                        }
                        val requiresScrollInspection =
                            listed > 1 || requiredRawEvents.isNotEmpty()
                        val seenEverything = !requiresScrollInspection ||
                            (scrollState.maxValue != Int.MAX_VALUE && scrollState.value >= scrollState.maxValue)

                        if (readable && (!seenEverything || !allRequiredRawVisible)) {
                            Text(
                                text = stringResource(Res.string.read_to_the_end_of_the_list_to_sign),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        val remoteFailureMessage = stringResource(Res.string.frost_remote_action_failed)
                        val pendingRemoteRequest = state.pendingAnchorRemoteRequest
                        if (pendingRemoteRequest != null) {
                            val confirmAuthTitle = stringResource(Res.string.device_auth_confirm_remote_title)
                            val confirmAuthSubtitle = stringResource(
                                Res.string.device_auth_confirm_remote_subtitle,
                                pendingRemoteRequest.senderLabel,
                            )
                            val isRemoteApprove = pendingRemoteRequest.decision == RemoteFrostSigningDecision.APPROVE
                            val canConfirmRemote = authorizer != null &&
                                !frostSigningViewModel.isActionPending.value &&
                                (!isRemoteApprove || (readable && seenEverything && allRequiredRawVisible))
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(UiTestTags.FROST_ANCHOR_PENDING_REMOTE_CARD),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(MaterialTheme.spacing.containerPadding),
                                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.frost_anchor_pending_request_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Text(
                                        text = if (isRemoteApprove) {
                                            stringResource(
                                                Res.string.frost_anchor_pending_approve_body,
                                                pendingRemoteRequest.senderLabel,
                                            )
                                        } else {
                                            stringResource(
                                                Res.string.frost_anchor_pending_decline_body,
                                                pendingRemoteRequest.senderLabel,
                                            )
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Button(
                                            enabled = canConfirmRemote,
                                            onClick = {
                                                frostSigningViewModel.confirmPendingRemoteRequest(
                                                    requestId = pendingRemoteRequest.requestId,
                                                    authorizer = authorizer,
                                                    authTitle = confirmAuthTitle,
                                                    authSubtitle = confirmAuthSubtitle,
                                                    failureMessage = remoteFailureMessage,
                                                    onResult = { ok -> if (ok) onNavigateBack() },
                                                )
                                            },
                                            modifier = Modifier.testTag(UiTestTags.FROST_ANCHOR_CONFIRM_REMOTE_BUTTON),
                                        ) {
                                            Text(
                                                text = if (isRemoteApprove) {
                                                    stringResource(Res.string.frost_anchor_confirm_remote_approve)
                                                } else {
                                                    stringResource(Res.string.frost_anchor_confirm_remote_decline)
                                                },
                                            )
                                        }
                                        OutlinedButton(
                                            enabled = !frostSigningViewModel.isActionPending.value,
                                            onClick = {
                                                frostSigningViewModel.rejectPendingRemoteRequest(
                                                    requestId = pendingRemoteRequest.requestId,
                                                    failureMessage = remoteFailureMessage,
                                                )
                                            },
                                            modifier = Modifier.testTag(UiTestTags.FROST_ANCHOR_REJECT_REMOTE_BUTTON),
                                        ) {
                                            Text(stringResource(Res.string.frost_anchor_reject_remote_request))
                                        }
                                    }
                                }
                            }
                        }

                        val remoteCustodian = state.remoteCustodianLabel
                        if (remoteCustodian != null) {
                            val outbound = state.outboundRemoteSigningRequest
                            val canSubmitRemote = outbound == null || (
                                outbound.status.isTerminal &&
                                    outbound.status != RemoteFrostSigningStatus.EXECUTED_APPROVED &&
                                    outbound.status != RemoteFrostSigningStatus.EXECUTED_DECLINED
                                )
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(UiTestTags.FROST_REMOTE_SIGNING_CARD),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(MaterialTheme.spacing.containerPadding),
                                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                                ) {
                                    Text(
                                        text = stringResource(Res.string.frost_remote_custody_held_on, remoteCustodian),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    if (outbound != null) {
                                        val statusLabel = when (outbound.status) {
                                            RemoteFrostSigningStatus.SENT_AWAITING_ANCHOR -> stringResource(
                                                Res.string.device_remote_signing_status_sent,
                                                outbound.targetDeviceLabel,
                                            )
                                            RemoteFrostSigningStatus.ANCHOR_OFFLINE -> stringResource(
                                                Res.string.device_remote_signing_status_offline,
                                                outbound.targetDeviceLabel,
                                            )
                                            RemoteFrostSigningStatus.AWAITING_ANCHOR_CONFIRMATION -> stringResource(
                                                Res.string.device_remote_signing_status_awaiting_confirm,
                                                outbound.targetDeviceLabel,
                                            )
                                            RemoteFrostSigningStatus.EXECUTED_APPROVED -> stringResource(
                                                Res.string.device_remote_signing_status_approved,
                                                outbound.targetDeviceLabel,
                                            )
                                            RemoteFrostSigningStatus.EXECUTED_DECLINED -> stringResource(
                                                Res.string.device_remote_signing_status_declined,
                                                outbound.targetDeviceLabel,
                                            )
                                            RemoteFrostSigningStatus.REJECTED_EXPIRED,
                                            RemoteFrostSigningStatus.EXPIRED -> stringResource(
                                                Res.string.device_remote_signing_status_expired,
                                                outbound.targetDeviceLabel,
                                            )
                                            RemoteFrostSigningStatus.REJECTED_POLICY,
                                            RemoteFrostSigningStatus.REJECTED_BY_ANCHOR_USER,
                                            RemoteFrostSigningStatus.REJECTED_UNTRUSTED_SENDER,
                                            RemoteFrostSigningStatus.REJECTED_UNKNOWN_SESSION,
                                            RemoteFrostSigningStatus.REJECTED_NOT_CUSTODIAN,
                                            RemoteFrostSigningStatus.REJECTED_DIGEST_MISMATCH,
                                            RemoteFrostSigningStatus.REJECTED_ALREADY_DECIDED,
                                            RemoteFrostSigningStatus.REJECTED_REPLAY -> stringResource(
                                                Res.string.device_remote_signing_status_rejected,
                                                outbound.targetDeviceLabel,
                                            )
                                        }
                                        Text(
                                            text = statusLabel,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        outbound.statusDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                                            Text(
                                                text = detail,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Button(
                                            enabled = readable && seenEverything && allRequiredRawVisible &&
                                                canSubmitRemote && !frostSigningViewModel.isActionPending.value,
                                            onClick = {
                                                frostSigningViewModel.requestRemoteDecision(
                                                    decision = RemoteFrostSigningDecision.APPROVE,
                                                    failureMessage = remoteFailureMessage,
                                                )
                                            },
                                            modifier = Modifier.testTag(UiTestTags.FROST_REMOTE_APPROVE_BUTTON),
                                        ) {
                                            Icon(Icons.Default.Draw, contentDescription = Decorative)
                                            Spacer(modifier = Modifier.width(MaterialTheme.spacing.space125))
                                            Text(stringResource(Res.string.frost_remote_approve_via_anchor, remoteCustodian))
                                        }
                                        TextButton(
                                            colors = ButtonDefaults.textButtonColors(
                                                contentColor = MaterialTheme.colorScheme.error,
                                            ),
                                            enabled = canSubmitRemote && !frostSigningViewModel.isActionPending.value,
                                            onClick = {
                                                frostSigningViewModel.requestRemoteDecision(
                                                    decision = RemoteFrostSigningDecision.DECLINE,
                                                    failureMessage = remoteFailureMessage,
                                                )
                                            },
                                            modifier = Modifier.testTag(UiTestTags.FROST_REMOTE_DECLINE_BUTTON),
                                        ) {
                                            Text(stringResource(Res.string.frost_remote_decline_via_anchor, remoteCustodian))
                                        }
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    enabled = readable && seenEverything && allRequiredRawVisible &&
                                        !frostSigningViewModel.isActionPending.value,
                                    onClick = { frostSigningViewModel.approve(onNavigateBack) },
                                    modifier = Modifier.testTag(UiTestTags.FROST_APPROVE_BUTTON),
                                ) {
                                    Icon(Icons.Default.Draw, contentDescription = Decorative)
                                    Spacer(modifier = Modifier.width(MaterialTheme.spacing.space125))
                                    Text(stringResource(Res.string.sign))
                                }

                                // Declining stays available whatever the screen could
                                // not show. A member who cannot check what they are
                                // being asked to sign should still be able to say no,
                                // and saying nothing is indistinguishable from a phone
                                // in a pocket -- which leaves the group waiting.
                                TextButton(
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    ),
                                    enabled = !frostSigningViewModel.isActionPending.value,
                                    onClick = { frostSigningViewModel.decline(onNavigateBack) },
                                    modifier = Modifier.testTag(UiTestTags.FROST_DECLINE_BUTTON),
                                ) {
                                    Text(stringResource(Res.string.don_t_sign))
                                }
                            }
                        }

                        state.remoteActionFeedback?.takeIf { it.isNotBlank() }?.let { feedback ->
                            Text(
                                text = feedback,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Loading(padding: androidx.compose.foundation.layout.PaddingValues) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(padding).readableContent().padding(MaterialTheme.spacing.space250),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(MaterialTheme.spacing.space600))
        CircularProgressIndicator()
    }
}

/**
 * What the group is being asked to put its name to.
 *
 * One entry per event, each said as the thing it is rather than as an event --
 * see [ProposedEvent], which the room's list of proposals says it the same way
 * from. Nothing is described here that could not be read: a batch is
 * all-or-nothing, so a member who cannot see one of its events is being asked to
 * sign something they cannot check.
 */
@Composable
private fun WhatIsBeingSigned(
    events: List<Event>,
    expected: Int,
    signsAs: String? = null,
    signsAsPubKey: HexKey? = null,
    nip34Previews: Map<HexKey, Nip34RepositoryState.Nip34SigningPreview> = emptyMap(),
    /** The group's media policy as it stands, for a change to it to be said as on or off. */
    currentMediaPolicy: (() -> com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2?)? = null,
    onRefreshNip34: () -> Unit = {},
    onRawInspectionVisibilityChanged: (HexKey, Boolean) -> Unit = { _, _ -> },
    onNotify: (String) -> Unit = {},
) {
    if (expected == 0 || events.size != expected) {
        Text(
            text = if (expected <= 1) {
                "This session's event could not be read, so there is nothing to check " +
                    "before signing. Don't sign it."
            } else {
                "Only ${events.size} of this session's $expected events could be read, so " +
                    "there is no way to check what you would be signing. Don't sign it."
            },
            color = MaterialTheme.colorScheme.error
        )
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space200)) {
        if (signsAs != null) {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
                Text(
                    text = stringResource(Res.string.stored_secret_signs_as, signsAs),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                val signerKey = signsAsPubKey ?: events.map { it.pubKey }.distinct().singleOrNull()
                if (!signerKey.isNullOrEmpty()) {
                    Text(
                        text = formatStoredSecretNpub(signerKey),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (events.size > 1) {
            Text(
                text = stringResource(Res.string.events_signed_together, events.size),
                style = MaterialTheme.typography.labelMedium
            )
        }

        events.forEachIndexed { index, event ->
            if (index > 0) HorizontalDivider()

            OneThingBeingSigned(
                event = event,
                currentMediaPolicy = currentMediaPolicy,
                nip34Preview = nip34Previews[event.id],
                onRefreshNip34 = onRefreshNip34,
                onRawInspectionVisibilityChanged = onRawInspectionVisibilityChanged,
                onNotify = onNotify,
            )
        }

        Text(
            text = if (signsAs != null) {
                stringResource(
                    if (events.size > 1) Res.string.stored_secret_signing_footer_many
                    else Res.string.stored_secret_signing_footer_one,
                    signsAs,
                )
            } else {
                "Signed by the group, not by you. Once enough members sign, " +
                    (if (events.size > 1) "these are" else "this is") +
                    " published under the group's shared key."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** Full signed tag text: summaries are bounded separately, but inspection never drops a suffix. */
internal fun fullTagText(tag: List<String>): String = JsonArray(tag.map(::JsonPrimitive)).toString()

/** One event of the batch, described as the thing it is plus full sanitized event inspection. */
@Composable
private fun OneThingBeingSigned(
    event: Event,
    currentMediaPolicy: (() -> com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2?)? = null,
    nip34Preview: Nip34RepositoryState.Nip34SigningPreview? = null,
    onRefreshNip34: () -> Unit = {},
    onRawInspectionVisibilityChanged: (HexKey, Boolean) -> Unit = { _, _ -> },
    onNotify: (String) -> Unit = {},
) {
    val summary = ProposedEvent.summarize(event, currentMediaPolicy = currentMediaPolicy)
    val inspection = remember(event.id) { ProposedEvent.inspect(event) }
    val hasStructuredNip34 = nip34Preview != null
    val mandatoryRaw = if (event.kind == Nip34RepositoryState.KIND_REPO_STATE) {
        nip34Preview == null || Nip34RepositoryState.requiresMandatoryRawInspection(event, nip34Preview.state)
    } else {
        ProposedEvent.hasHiddenDetails(event)
    }
    var showFullEvent by remember(event.id) { mutableStateOf(mandatoryRaw) }
    val rawVisible = mandatoryRaw || showFullEvent
    DisposableEffect(event.id, rawVisible) {
        onRawInspectionVisibilityChanged(event.id, rawVisible)
        onDispose {
            onRawInspectionVisibilityChanged(event.id, false)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50)) {
        Text(text = summary.label, style = MaterialTheme.typography.labelMedium)

        Text(text = summary.detail, style = MaterialTheme.typography.titleMedium)

        if (nip34Preview != null) {
            Nip34RepoStateSection(
                preview = nip34Preview,
                onRefresh = onRefreshNip34,
                onNotify = onNotify,
            )
        }

        if (!mandatoryRaw) {
            TextButton(onClick = { showFullEvent = !showFullEvent }) {
                Text(
                    if (hasStructuredNip34) {
                        stringResource(
                            if (showFullEvent) Res.string.nip34_hide_raw_event
                            else Res.string.nip34_inspect_raw_event,
                        )
                    } else {
                        if (showFullEvent) "Hide full event" else "Inspect full event"
                    },
                )
            }
        }

        if (rawVisible) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
            ) {
                Column(
                    modifier = Modifier.padding(MaterialTheme.spacing.space150),
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
                ) {
                    Text(
                        text = "Full event · kind ${inspection.kind} · created_at ${inspection.createdAt}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (inspection.pubKey.isNotEmpty()) {
                        Text(
                            text = "Author: ${inspection.pubKey}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (inspection.sanitizedTags.isNotEmpty()) {
                        Text(
                            text = "Tags (${inspection.sanitizedTags.size}):",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        inspection.sanitizedTags.forEach { tag ->
                            Text(
                                text = fullTagText(tag),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    val hideEmptyContent = event.kind in Nip34RepositoryState.EMPTY_CONTENT_KINDS &&
                        event.content.isEmpty()
                    if (!hideEmptyContent) {
                        Text(
                            text = "Content:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = inspection.sanitizedContent.ifEmpty { "(empty)" },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Nip34RepoStateSection(
    preview: Nip34RepositoryState.Nip34SigningPreview,
    onRefresh: () -> Unit,
    onNotify: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    val shaCopiedMsg = stringResource(Res.string.nip34_sha_copied)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
    ) {
        if (preview.state.hasNonEmptyContent) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                Row(
                    modifier = Modifier.padding(MaterialTheme.spacing.space125),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = Decorative,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = stringResource(Res.string.nip34_unexpected_content_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }

        if (preview.state.hasUnsafeIdentifiers) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                Row(
                    modifier = Modifier.padding(MaterialTheme.spacing.space125),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = Decorative,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = stringResource(Res.string.nip34_unsafe_identifier_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }

        // Layer 1: Repository metadata & ref diff card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small,
        ) {
            Column(
                modifier = Modifier.padding(MaterialTheme.spacing.space150),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
            ) {
                preview.repoMetadata?.let { meta ->
                    val title = meta.name?.takeIf { it != preview.state.displayRepoId && it != preview.state.repoId }
                    if (title != null) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    meta.description?.let { desc ->
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Text(
                    text = stringResource(Res.string.nip34_ref_changes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!preview.previousStateFound) {
                    Text(
                        text = stringResource(Res.string.nip34_no_previous_state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val primarySha = preview.refDiffs.firstOrNull { it.isHead }?.newSha
                    ?: preview.refDiffs.firstOrNull { it.newSha != null }?.newSha

                preview.refDiffs.forEach { diff ->
                    val changeLabel = when (diff.changeType) {
                        Nip34RepositoryState.RefChangeType.ADDED ->
                            if (preview.previousStateFound) stringResource(Res.string.nip34_ref_added) else null
                        Nip34RepositoryState.RefChangeType.UPDATED ->
                            if (diff.hasUnverifiedAncestry) {
                                stringResource(Res.string.nip34_ref_updated_unverified_ancestry)
                            } else {
                                stringResource(Res.string.nip34_ref_updated)
                            }
                        Nip34RepositoryState.RefChangeType.DELETED -> stringResource(Res.string.nip34_ref_deleted)
                        Nip34RepositoryState.RefChangeType.POSSIBLE_FORCE_PUSH -> stringResource(Res.string.nip34_ref_force_push)
                        Nip34RepositoryState.RefChangeType.UNCHANGED -> stringResource(Res.string.nip34_ref_unchanged)
                    }
                    val headSuffix = if (diff.isHead) " (HEAD)" else ""
                    // Read once: the diff is giza-core's, whose properties cannot be smart-cast here.
                    val previousSha = diff.previousSha
                    val newSha = diff.newSha
                    val shaSummary = when {
                        previousSha != null && newSha != null && previousSha != newSha ->
                            "${previousSha} → ${newSha}"
                        newSha != null -> newSha
                        previousSha != null -> "${previousSha} → deleted"
                        else -> ""
                    }
                    val badgeColor = when (diff.changeType) {
                        Nip34RepositoryState.RefChangeType.POSSIBLE_FORCE_PUSH,
                        Nip34RepositoryState.RefChangeType.DELETED,
                        -> MaterialTheme.colorScheme.error
                        Nip34RepositoryState.RefChangeType.UPDATED,
                        Nip34RepositoryState.RefChangeType.ADDED,
                        -> MaterialTheme.colorScheme.primary
                        Nip34RepositoryState.RefChangeType.UNCHANGED,
                        -> MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${diff.shortRef}$headSuffix",
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                            if (changeLabel != null) {
                                Text(
                                    text = changeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = badgeColor,
                                )
                            }
                        }
                        if (shaSummary.isNotEmpty()) {
                            Text(
                                text = shaSummary,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (primarySha != null || preview.repoWebUrl != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
                    ) {
                        if (primarySha != null) {
                            OutlinedButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(primarySha))
                                    onNotify(shaCopiedMsg)
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = Decorative,
                                    modifier = Modifier.size(MaterialTheme.spacing.space200),
                                )
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space75))
                                Text(stringResource(Res.string.nip34_copy_sha))
                            }
                        }
                        val commitUrl = primarySha?.let { preview.commitWebUrl(it) }
                        if (commitUrl != null) {
                            OutlinedButton(
                                onClick = { runCatching { uriHandler.openUri(commitUrl) } },
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = Decorative,
                                    modifier = Modifier.size(MaterialTheme.spacing.space200),
                                )
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space75))
                                Text(stringResource(Res.string.nip34_open_commit))
                            }
                        }
                        val repoUrl = preview.repoWebUrl
                        if (repoUrl != null && repoUrl != commitUrl) {
                            OutlinedButton(
                                onClick = { runCatching { uriHandler.openUri(repoUrl) } },
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = Decorative,
                                    modifier = Modifier.size(MaterialTheme.spacing.space200),
                                )
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space75))
                                Text(stringResource(Res.string.nip34_open_repo))
                            }
                        }
                    }
                }
            }
        }

        // Layer 2: Advisory relay lookup (matching PRs, patches, quorum attestations)
        val lookup = preview.lookup
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small,
        ) {
            Column(
                modifier = Modifier.padding(MaterialTheme.spacing.space150),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
            ) {
                when {
                    lookup.isLoading -> {
                        Text(
                            text = stringResource(Res.string.nip34_checking_relays),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    lookup.hasAnyMatch -> {
                        if (preview.hasUnmatchedChangedRefs) {
                            val unmatchedSummary = preview.unmatchedChangedRefs.joinToString(", ") { diff ->
                                val shaPrefix = diff.newSha?.take(7).orEmpty()
                                if (shaPrefix.isNotEmpty()) "${diff.shortRef} ($shaPrefix)" else diff.shortRef
                            }
                            Text(
                                text = stringResource(Res.string.nip34_partial_direct_push_warning, unmatchedSummary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        if (lookup.matchedPrs.isNotEmpty()) {
                            Text(
                                text = stringResource(Res.string.nip34_matched_prs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            lookup.matchedPrs.forEach { pr ->
                                val prTitle = pr.subject ?: "PR ${pr.eventId.take(8)}"
                                val metaLine = listOfNotNull(
                                    pr.branchName,
                                    pr.commitSha.take(7),
                                    "by ${pr.authorPubKey.take(8)}",
                                ).joinToString(" · ")
                                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
                                    Text(text = prTitle, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        text = metaLine,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        if (lookup.matchedPatches.isNotEmpty()) {
                            Text(
                                text = stringResource(Res.string.nip34_matched_patches),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            lookup.matchedPatches.forEach { patch ->
                                val patchTitle = patch.subject ?: "Patch ${patch.eventId.take(8)}"
                                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
                                    Text(text = patchTitle, style = MaterialTheme.typography.bodyMedium)
                                    patch.previewSnippet?.let { snippet ->
                                        Text(
                                            text = snippet,
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        if (lookup.matchedAttestations.isNotEmpty()) {
                            Text(
                                text = stringResource(Res.string.nip34_matched_attestations),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            lookup.matchedAttestations.forEach { att ->
                                val targetLabel = listOfNotNull(
                                    att.repo,
                                    att.pr?.let { "#$it" },
                                    att.commitSha.take(7),
                                ).joinToString(" ")
                                Text(
                                    text = stringResource(
                                        Res.string.nip34_known_group_attestation,
                                        targetLabel,
                                        att.signerPubKey.take(8),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = stringResource(Res.string.nip34_known_group_notice),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Text(
                            text = stringResource(Res.string.nip34_advisory_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    else -> {
                        Text(
                            text = stringResource(Res.string.nip34_direct_push_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val errorMessage = lookup.errorMessage
                        if (errorMessage != null) {
                            Text(
                                text = errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(onClick = onRefresh) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = Decorative,
                                modifier = Modifier.size(MaterialTheme.spacing.space200),
                            )
                            Spacer(modifier = Modifier.width(MaterialTheme.spacing.space75))
                            Text(stringResource(Res.string.nip34_retry_lookup))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Where the session has got to, and -- once anybody has refused -- how many
 * refusals it has left in it. A t-of-n session is abandoned only when fewer
 * than t members could still sign, so "2 could still sign" beside "it takes 2"
 * is the reader being told the next refusal ends it.
 */
private fun statusOf(session: FrostSigningSession, declined: Int): String {
    val declinedHere = session.signDeclinedAt != null
    val willing = session.participantCount - declined

    return when (session.stage) {
        FrostSigningStage.COLLECTING_NONCES -> when {
            declinedHere ->
                "You declined to sign. It takes ${session.threshold} of ${session.participantCount} " +
                    "members, and $willing could still sign."

            declined > 0 ->
                "Waiting for ${session.threshold} of ${session.participantCount} members to take " +
                    "part. $declined declined, and $willing could still sign."

            else ->
                "Waiting for ${session.threshold} of ${session.participantCount} members to take part."
        }

        FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES -> when {
            session.isSigner() -> "You are one of the signers. Waiting on the rest of them."
            declinedHere -> "You declined to sign. Enough members took part without you. Waiting on them to sign."
            else -> "Enough members took part without needing you. Waiting on them to sign."
        }

        FrostSigningStage.COMPLETE -> "Signed."

        FrostSigningStage.FAILED -> "Abandoned. Nothing was signed, and it is safe to ask again."
    }
}

@ConformancePreviews
@Composable
private fun FrostSigningScreenPreview() {
    GizaTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            FrostSigningScreen(
                activeUserPublicKey = "",
                chatRoomId = "chatRoomId",
                sessionId = "sessionId",
                initialFrostSigningUIState = FrostSigningUIState.Loaded(
                    localChatRoom = LocalChatRoom(
                        chatRoom = ChatRoom(
                            id = "chatRoomId",
                            userPublicKey = "",
                            subject = "Ekklesia",
                            description = null,
                            initialGiftWrapPayloadId = "sdfaer",
                            mlsGroupState = null
                        )
                    )
                ),
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                frostSigningRepository = FrostSigningRepository.NO_OP_FROST_SIGNING_REPOSITORY,
                confederationRepository = ConfederationRepository.NO_OP_CONFEDERATION_REPOSITORY,
                onNavigateBack = {}
            )
        }
    }
}
