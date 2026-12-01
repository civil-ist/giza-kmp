package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.resources.new_group_with_these_members
import mobi.giza.compose.resources.waiting_for_its_room
import mobi.giza.compose.resources.key_ceremony_in_progress
import mobi.giza.compose.resources.an_unnamed_group
import mobi.giza.compose.resources.no_groups_have_been_made_in_this_conversation_yet
import mobi.giza.compose.resources.groups
import mobi.giza.compose.ui.composable.navigation.routes.DkgRitualRoute
import mobi.giza.compose.repository.GroupMadeHere
import mobi.giza.compose.managers.roomRelays
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import mobi.giza.compose.ui.composable.navigation.routes.HermesProfilesRoute
import mobi.giza.compose.resources.disappearing_messages
import mobi.giza.compose.resources.disappearing_messages_room_supporting
import mobi.giza.compose.resources.hermes_agents
import mobi.giza.compose.resources.hermes_agents_room_supporting
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.foundation.clickable
import androidx.compose.material3.minimumInteractiveComponentSize
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.resources.propose_event
import mobi.giza.compose.ui.composable.navigation.routes.ProposeGroupEventRoute
import androidx.compose.material.icons.filled.DataObject
import mobi.giza.compose.resources.n_posts
import mobi.giza.compose.resources.one_post
import mobi.giza.compose.resources.no_posts_yet
import mobi.giza.compose.resources.posts
import mobi.giza.compose.ui.composable.navigation.routes.GroupPostsRoute
import mobi.giza.compose.resources.inbox
import mobi.giza.compose.resources.set_up_an_inbox
import mobi.giza.compose.resources.no_new_messages
import mobi.giza.compose.resources.one_new_message
import mobi.giza.compose.resources.n_new_messages
import mobi.giza.compose.resources.the_admins_are_making_the_inbox_key
import mobi.giza.compose.resources.let_anyone_on_nostr_write_to_the_group_privately
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxSettingsRoute
import mobi.giza.compose.ui.view.state.InboxRowSummary
import androidx.compose.material.icons.filled.Mail
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationsRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupDmSetupRoute
import mobi.giza.compose.ui.view.state.GroupDmRow
import mobi.giza.compose.resources.open_the_groups_messages
import mobi.giza.compose.resources.group_messages
import mobi.giza.compose.resources.this_group_receives_direct_messages
import mobi.giza.compose.resources.nobody_can_write_to_the_group_yet
import mobi.giza.compose.resources.nothing_unread
import mobi.giza.compose.resources.n_unread
import mobi.giza.compose.resources.only_its_admins_read_them
import mobi.giza.compose.ExperimentalFeatures
import androidx.compose.material.icons.filled.Hub
import mobi.giza.compose.resources.confederations
import mobi.giza.compose.resources.member_of_confederation
import mobi.giza.compose.resources.open_the_confederation
import mobi.giza.compose.resources.no_confederations_yet
import mobi.giza.compose.resources.one_confederation_proposal
import mobi.giza.compose.resources.n_confederation_proposals
import androidx.compose.material.icons.filled.Campaign
import mobi.giza.compose.resources.not_described_yet
import mobi.giza.compose.resources.no_name_on_this_profile
import mobi.giza.compose.resources.nostr_profile
import mobi.giza.compose.ui.composable.navigation.routes.GroupNostrProfileRoute
import mobi.giza.compose.nostr.GroupNostrProfile
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material3.ListItem
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import mobi.giza.compose.managers.MarmotGroupCreation
import androidx.compose.material3.CardDefaults
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Unsubscribe
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.ChatRoom
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.ProfilePreviewRoute
import mobi.giza.compose.ui.composable.navigation.routes.MemberActionUnavailableRoute
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.CreateSharedKeyRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.navigation.routes.SearchMemberToAddToChatRoomRoute
import mobi.giza.compose.extensions.inComparableGroups
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.ChatRoomDetailViewModel
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.resources.couldn_t_leave_the_group
import mobi.giza.compose.resources.admin_change_requested
import mobi.giza.compose.resources.stepping_down_to_leave
import mobi.giza.compose.resources.change_proposed
import mobi.giza.compose.resources.step_down_requested
import mobi.giza.compose.resources.admin_offer_sent
import mobi.giza.compose.resources.promotion_accepted
import mobi.giza.compose.ui.view.state.GovernanceStatus
import mobi.giza.compose.resources.holds_a_share
import mobi.giza.compose.ui.view.state.AdminLeave
import mobi.giza.compose.ui.view.state.MemberAction
import mobi.giza.compose.resources.every_member_of_this_group_administers_it_there
import mobi.giza.compose.resources.admin_room
import mobi.giza.compose.resources.run_by_alone
import mobi.giza.compose.resources.founding_members_have_no_key_package
import mobi.giza.compose.resources.founding_members_invited
import mobi.giza.compose.resources.invite_them
import mobi.giza.compose.resources.s_took_part_in_the_key_ceremony_but_were_not_invited
import mobi.giza.compose.resources.not_every_founding_member_was_invited
import mobi.giza.compose.resources.admin
import mobi.giza.compose.resources.view_profile
import mobi.giza.compose.resources.run_by_members
import mobi.giza.compose.resources.parent_group
import mobi.giza.compose.resources.a_subgroup
import mobi.giza.compose.resources.created_you_are_not_a_member
import mobi.giza.compose.resources.certified_not_yet_created
import mobi.giza.compose.resources.no_subgroups_have_been_made_by_this_group
import mobi.giza.compose.resources.add_subgroup
import mobi.giza.compose.resources.subgroups
import mobi.giza.compose.resources.subgroups_of_this_group_need_a_wallet
import mobi.giza.compose.ui.composable.navigation.routes.SelectSubgroupAdminsRoute
import mobi.giza.compose.ui.composable.navigation.routes.NostrEventDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomDetailRoute
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.mute_notifications
import mobi.giza.compose.resources.mute_notifications_supporting
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.delete_group
import mobi.giza.compose.resources.direct_message_detail
import mobi.giza.compose.resources.direct_message_functionality_will_be_here
import mobi.giza.compose.resources.invite_new_member
import mobi.giza.compose.resources.leave_group
import mobi.giza.compose.resources.remove_from_group
import mobi.giza.compose.resources.shares_action_sent
import mobi.giza.compose.resources.pending_repair_help
import mobi.giza.compose.resources.pending_rotation_deal
import mobi.giza.compose.resources.abandon
import mobi.giza.compose.resources.approve
import mobi.giza.compose.resources.ask_to_be_brought_back
import mobi.giza.compose.resources.shares_rotation_caveat
import mobi.giza.compose.resources.share_standing_you
import mobi.giza.compose.resources.share_standing_retired
import mobi.giza.compose.resources.share_standing_stale
import mobi.giza.compose.resources.share_standing_live
import mobi.giza.compose.resources.share_generation
import mobi.giza.compose.resources.shares
import mobi.giza.compose.ui.view.state.SharesSummary
import mobi.giza.compose.database.model.types.ShareStanding
import androidx.compose.foundation.layout.Row
import mobi.giza.compose.resources.share_rotation_requested
import mobi.giza.compose.resources.not_now
import mobi.giza.compose.resources.rotate_shares
import mobi.giza.compose.resources.rotation_held_running
import mobi.giza.compose.resources.rotate_shares_confirm_title
import mobi.giza.compose.resources.rotation_held_awaiting_signatures
import mobi.giza.compose.resources.rotation_held_behind
import mobi.giza.compose.resources.rotation_held_admin_change
import mobi.giza.compose.resources.rotation_held_enrolling
import mobi.giza.compose.resources.rotation_held_after_removal
import mobi.giza.compose.resources.ask_the_group_to_sign_the_new_shares
import mobi.giza.compose.resources.key_state_requested
import mobi.giza.compose.resources.see_the_proposal
import mobi.giza.compose.resources.rotate_shares_without_body
import mobi.giza.compose.resources.rotate_shares_without_title
import mobi.giza.compose.resources.rotation_cannot_start
import mobi.giza.compose.resources.rotation_left_out_for_good
import mobi.giza.compose.resources.rotation_left_out_until_brought_back
import mobi.giza.compose.resources.rotation_proposing_is_taking_part
import mobi.giza.compose.resources.rotation_taking_part
import mobi.giza.compose.resources.rotation_no_key
import mobi.giza.compose.ui.view.state.RotationPreview
import mobi.giza.compose.resources.waiting_on_s_since_s
import mobi.giza.compose.resources.rotation_ended
import mobi.giza.compose.resources.abandon_rotation_body
import mobi.giza.compose.resources.abandon_rotation_question
import mobi.giza.compose.resources.abandon_rotation
import mobi.giza.compose.resources.rotation_abandon_explainer
import mobi.giza.compose.resources.rotation_step_signing
import mobi.giza.compose.resources.rotation_step_storing
import mobi.giza.compose.resources.rotation_step_dealing
import mobi.giza.compose.resources.rotation_running
import mobi.giza.compose.resources.pending_rotation_commits
import mobi.giza.compose.resources.rotation_withheld_for_good
import mobi.giza.compose.resources.rotation_withheld_until_back
import mobi.giza.compose.resources.pending_rotation_without
import mobi.giza.compose.resources.pending_rotation_everyone
import androidx.compose.material3.AlertDialog
import mobi.giza.compose.resources.disband_group
import mobi.giza.compose.resources.disband_group_explainer
import mobi.giza.compose.resources.group_disbanded
import mobi.giza.compose.resources.member_removal_requested
import mobi.giza.compose.resources.members_2
import mobi.giza.compose.resources.proposals
import mobi.giza.compose.resources.reindex_events
import mobi.giza.compose.resources.shared_key
import mobi.giza.compose.resources.signing_key
import mobi.giza.compose.resources.the_key_this_room_signs_as
import mobi.giza.compose.resources.what_the_group_signed
import mobi.giza.compose.resources.this_room_signs_as
import mobi.giza.compose.resources.derivation_path
import mobi.giza.compose.resources.key_ceremony
import mobi.giza.compose.resources.agreed_on
import mobi.giza.compose.resources.the_signed_event
import mobi.giza.compose.resources.copy_the_signed_event
import mobi.giza.compose.resources.copied_the_signed_event
import mobi.giza.compose.resources.this_device_does_not_hold_the_event
import mobi.giza.compose.resources.event_s_still_unreadable
import mobi.giza.compose.resources.recovered_of_event_s
import mobi.giza.compose.resources.recovered_of_still_unreadable
import mobi.giza.compose.resources.rotation_taking_away
import mobi.giza.compose.resources.share_being_rotated_away
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.theme.ConformancePreviews
import kotlin.time.Instant
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.collectAsState
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.managers.MarmotGroupName
import mobi.giza.compose.resources.group_bunker_connected_apps
import mobi.giza.compose.resources.group_bunker_copy_uri
import mobi.giza.compose.resources.group_bunker_description
import mobi.giza.compose.resources.group_bunker_start
import mobi.giza.compose.resources.group_bunker_stop
import mobi.giza.compose.resources.group_bunker_title
import mobi.giza.compose.resources.group_bunker_uri_copied

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ChatRoomDetailScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    initialChatRoomDetailUIState: ChatRoomDetailUIState = ChatRoomDetailUIState.Loading,
    nostrRepository: NostrRepository,
    chatRepository: ChatRepository,
    groupBunkerManager: GroupBunkerManager? = null,
    onNavigateToRoute: (Route) -> Unit,
    onPopBackToRoute: (Route) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val chatRoomDetailViewModel: ChatRoomDetailViewModel = viewModel(
        factory = ChatRoomDetailViewModel.factory(
            chatRoomId = chatRoomId,
            relayHint = relayHint,
            initialChatRoomDetailUIState = initialChatRoomDetailUIState,
            nostrRepository = nostrRepository,
            chatRepository = chatRepository,
            activeUserPublicKey = activeUserPublicKey,
        )
    )

    // Read outside the click handlers: stringResource and rememberNotifier are both
    // composable, and a lambda passed to onClick is not.
    // Read here rather than in the list's DSL, which is not composable: whether the
    // identity can sign at all, for the one write entrance below that is not its own
    // screen. docs/npub-sign-in.md.
    val identityCanSign = LocalCanSign.current
    val notify = rememberNotifier(rememberCoroutineScope())
    val removalRequested = stringResource(Res.string.member_removal_requested)
    val couldNotLeave = stringResource(Res.string.couldn_t_leave_the_group)
    val adminChangeRequested = stringResource(Res.string.admin_change_requested)
    val steppingDownToLeave = stringResource(Res.string.stepping_down_to_leave)
    val changeProposed = stringResource(Res.string.change_proposed)
    val stepDownRequested = stringResource(Res.string.step_down_requested)
    val adminOfferSent = stringResource(Res.string.admin_offer_sent)
    val promotionAccepted = stringResource(Res.string.promotion_accepted)
    val adminLabel = stringResource(Res.string.admin)
    val viewProfile = stringResource(Res.string.view_profile)
    val shareLabel = stringResource(Res.string.holds_a_share)
    val shareBeingRotatedAwayLabel = stringResource(Res.string.share_being_rotated_away)
    val rotationRequested = stringResource(Res.string.share_rotation_requested)
    val sharesActionSent = stringResource(Res.string.shares_action_sent)
    val noKeyToRotate = stringResource(Res.string.rotation_no_key)
    val keyStateRequested = stringResource(Res.string.key_state_requested)
    val rotationHeldAfterRemoval = stringResource(Res.string.rotation_held_after_removal)
    val foundersInvited = stringResource(Res.string.founding_members_invited)
    val foundersHaveNoKeyPackage = stringResource(Res.string.founding_members_have_no_key_package)

    // Offered after removing a member who still holds a share of the room's key:
    // the removal took them out of the room, not out of the key
    // (docs/frost-share-refresh.md, Phase 9).
    chatRoomDetailViewModel.rotationOffer?.let { offer ->
        AlertDialog(
            onDismissRequest = { chatRoomDetailViewModel.dismissRotationOffer() },
            title = { Text(stringResource(Res.string.rotate_shares_without_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(stringResource(Res.string.rotate_shares_without_body))
                    // The removed member is named by the title; the others it would leave out are not.
                    offer.preview?.let { RotationLeftOut(it.copy(forGood = emptyList())) }
                    offer.preview?.refusal?.let { Text(stringResource(Res.string.rotation_cannot_start, it), color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = offer.preview?.refusal == null,
                    onClick = { chatRoomDetailViewModel.rotateSharesWithout(offer) { failure -> notify(failure ?: rotationRequested) } }
                ) {
                    Text(stringResource(Res.string.rotate_shares))
                }
            },
            dismissButton = {
                TextButton(onClick = { chatRoomDetailViewModel.dismissRotationOffer() }) {
                    Text(stringResource(Res.string.not_now))
                }
            },
        )
    }

    var abandoningRotation by remember { mutableStateOf<String?>(null) }
    abandoningRotation?.let { sessionId ->
        AlertDialog(
            onDismissRequest = { abandoningRotation = null },
            title = { Text(stringResource(Res.string.abandon_rotation_question)) },
            text = { Text(stringResource(Res.string.abandon_rotation_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        abandoningRotation = null
                        (chatRoomDetailViewModel.chatRoomDetailUIState as? ChatRoomDetailUIState.Loaded)?.let { loaded ->
                            chatRoomDetailViewModel.abandonRotation(loaded.localChatRoom, sessionId) { failure -> notify(failure ?: sharesActionSent) }
                        }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(Res.string.abandon_rotation))
                }
            },
            dismissButton = {
                TextButton(onClick = { abandoningRotation = null }) {
                    Text(stringResource(Res.string.not_now))
                }
            },
        )
    }

    // The proposer's one approval: the rotation as it will be proposed, with
    // everyone it leaves out named (docs/rotate-shares-single-approval.md, Phase 4).
    chatRoomDetailViewModel.rotationProposal?.let { proposal ->
        AlertDialog(
            onDismissRequest = { chatRoomDetailViewModel.dismissRotationProposal() },
            title = { Text(stringResource(Res.string.rotate_shares_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(stringResource(Res.string.shares_rotation_caveat))
                    Text(stringResource(Res.string.rotation_taking_part, proposal.preview.takingPart.joinToString(", ")))
                    RotationLeftOut(proposal.preview)
                    val refusal = proposal.preview.refusal
                    if (refusal != null) {
                        Text(stringResource(Res.string.rotation_cannot_start, refusal), color = MaterialTheme.colorScheme.error)
                    } else {
                        Text(stringResource(Res.string.rotation_proposing_is_taking_part))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = proposal.preview.refusal == null,
                    onClick = { chatRoomDetailViewModel.rotateShares(proposal) { failure -> notify(failure ?: rotationRequested) } }
                ) {
                    Text(stringResource(Res.string.rotate_shares))
                }
            },
            dismissButton = {
                TextButton(onClick = { chatRoomDetailViewModel.dismissRotationProposal() }) {
                    Text(stringResource(Res.string.not_now))
                }
            },
        )
    }

    ScreenStateTransition(chatRoomDetailViewModel.chatRoomDetailUIState) { uiState ->
    when (val chatRoomDetailUIState = uiState) {
            is ChatRoomDetailUIState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(
                        modifier = Modifier.height(MaterialTheme.spacing.space600)
                    )
                    Text(
                        text = chatRoomDetailUIState.message,
                    )
                }
            }
            is ChatRoomDetailUIState.Loaded -> {
                // The change a member row's menu asked for, while its dialog asks first.
                var confirmingAdminChange by remember { mutableStateOf<Pair<MemberAction, HexKey>?>(null) }
                var isLeavingAsAdmin by remember { mutableStateOf(false) }
                val nameOf = { publicKey: HexKey ->
                    chatRoomDetailUIState.localChatRoom.localParticipants
                        .firstOrNull { it.participant.participantPublicKey == publicKey }
                        ?.profile?.humanReadableNameOrPubkey()
                        ?: publicKey.take(8)
                }

                confirmingAdminChange?.let { (action, memberPublicKey) ->
                    ConfirmAdminChangeDialog(
                        action = action,
                        memberName = nameOf(memberPublicKey),
                        keyed = chatRoomDetailUIState.governance is GovernanceStatus.Governed,
                        rotatesFirst = chatRoomDetailUIState.shares?.generation == 0,
                        onDismiss = { confirmingAdminChange = null },
                        onConfirm = {
                            confirmingAdminChange = null
                            val room = chatRoomDetailUIState.localChatRoom
                            val governed = chatRoomDetailUIState.governance is GovernanceStatus.Governed
                            val onDone = { failure: String? ->
                                notify(
                                    failure ?: when {
                                        governed && action == MemberAction.MAKE_ADMIN -> adminOfferSent
                                        governed && action == MemberAction.STEP_DOWN -> stepDownRequested
                                        governed -> changeProposed
                                        else -> adminChangeRequested
                                    }
                                )
                            }
                            when (action) {
                                MemberAction.MAKE_ADMIN -> chatRoomDetailViewModel.makeAdmin(room, memberPublicKey, onDone)
                                MemberAction.REMOVE_AS_ADMIN, MemberAction.STEP_DOWN ->
                                    chatRoomDetailViewModel.removeAsAdmin(room, memberPublicKey, onDone)
                                MemberAction.REMOVE_FROM_GROUP -> Unit
                            }
                        },
                    )
                }

                chatRoomDetailUIState.adminLeave?.takeIf { isLeavingAsAdmin }?.let { adminLeave ->
                    LeaveAsAdminDialog(
                        adminLeave = adminLeave,
                        candidates = chatRoomDetailUIState.localChatRoom.localParticipants
                            .map { it.participant.participantPublicKey }
                            .filter { it != chatRoomDetailUIState.localChatRoom.chatRoom.userPublicKey }
                            .map { it to nameOf(it) },
                        onDismiss = { isLeavingAsAdmin = false },
                        onDisband = {
                            isLeavingAsAdmin = false
                            chatRoomDetailViewModel.disbandGroup(
                                localChatRoom = chatRoomDetailUIState.localChatRoom,
                                onPopBackToRoute = onPopBackToRoute,
                                onFailed = { failure -> notify(failure ?: couldNotLeave) },
                            )
                        },
                        onStepDownAndLeave = { heir ->
                            isLeavingAsAdmin = false
                            chatRoomDetailViewModel.stepDownAndLeave(
                                localChatRoom = chatRoomDetailUIState.localChatRoom,
                                heir = heir,
                                onPopBackToRoute = { route ->
                                    notify(steppingDownToLeave)
                                    onPopBackToRoute(route)
                                },
                                onFailed = { failure -> notify(failure ?: couldNotLeave) },
                            )
                        },
                    )
                }

                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        TopAppBar(
                            title = {
                                chatRoomDetailUIState.localChatRoom.RenderChatRoomTitleText()
                            },
                            navigationIcon = { NavigateBackButton(onNavigateBack) },
                        )
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier.padding(innerPadding).readableContent().fillMaxSize()
                    ) {
                        var isShowingGroupKeyState by rememberSaveable { mutableStateOf(false) }

                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth().padding(MaterialTheme.spacing.space250),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                        ) {
                            // First on the screen, because it is the fact the rest
                            // of the room's signed work stands on: which key the
                            // room signs as decides whether anything it has signed
                            // will be believed anywhere.
                            //
                            // Absent rather than empty on a room the group has said
                            // nothing about. There is no half state to report -- a
                            // room either has one a quorum signed or has none -- and
                            // the shared key entry further down is where somebody
                            // goes to make one.
                            chatRoomDetailUIState.groupKeyState?.let { groupKeyState ->
                                item {
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { isShowingGroupKeyState = true }
                                    ) {
                                        ListItem(
                                            leadingContent = {
                                                Icon(Icons.Default.Key, contentDescription = Decorative)
                                            },
                                            trailingContent = {
                                                Icon(
                                                    Icons.Default.ChevronRight,
                                                    contentDescription = Decorative
                                                )
                                            },
                                            headlineContent = {
                                                Text(text = stringResource(Res.string.signing_key))
                                            },
                                            supportingContent = {
                                                // The identity, not the group's root
                                                // key: this is the pubkey a reader
                                                // sees on everything the room signs,
                                                // and the room's own id. Truncated
                                                // here and whole in the sheet, where
                                                // it can be compared.
                                                Text(
                                                    text = groupKeyState.announcedBy
                                                        .take(16)
                                                        .inComparableGroups(),
                                                    fontFamily = FontFamily.Monospace,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.MiddleEllipsis
                                                )
                                            }
                                        )
                                    }
                                }

                                if (groupBunkerManager != null && identityCanSign) {
                                    item(key = "group-nip46-bunker") {
                                        val bunkers by groupBunkerManager.activeBunkers.collectAsState()
                                        val activeBunker = bunkers[chatRoomId]
                                        val bunkerScope = rememberCoroutineScope()
                                        val clipboard = LocalClipboardManager.current
                                        val bunkerNotifier = rememberNotifier(bunkerScope)
                                        val copiedMsg = stringResource(Res.string.group_bunker_uri_copied)
                                        var bunkerError by remember { mutableStateOf<String?>(null) }

                                        Card(modifier = Modifier.fillMaxWidth()) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(MaterialTheme.spacing.space200),
                                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                            ) {
                                                Text(
                                                    text = stringResource(Res.string.group_bunker_title),
                                                    style = MaterialTheme.typography.titleSmall,
                                                )
                                                Text(
                                                    text = stringResource(Res.string.group_bunker_description),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                                if (activeBunker == null) {
                                                    bunkerError?.let { err ->
                                                        Text(
                                                            text = err,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.error,
                                                        )
                                                    }
                                                    OutlinedButton(
                                                        onClick = {
                                                            bunkerError = null
                                                            bunkerScope.launch {
                                                                groupBunkerManager.startBunker(chatRoomId)
                                                                    .onFailure { bunkerError = it.message }
                                                            }
                                                        },
                                                    ) {
                                                        Text(text = stringResource(Res.string.group_bunker_start))
                                                    }
                                                } else {
                                                    Text(
                                                        text = activeBunker.bunkerUri,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = listOfNotNull(
                                                            stringResource(Res.string.group_bunker_connected_apps, activeBunker.pairedClientCount),
                                                            activeBunker.lastStatus,
                                                        ).joinToString(" · "),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                                    ) {
                                                        OutlinedButton(
                                                            onClick = {
                                                                clipboard.setText(AnnotatedString(activeBunker.bunkerUri))
                                                                bunkerNotifier(copiedMsg)
                                                            },
                                                        ) {
                                                            Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
                                                            Spacer(Modifier.width(MaterialTheme.spacing.space100))
                                                            Text(text = stringResource(Res.string.group_bunker_copy_uri))
                                                        }
                                                        TextButton(
                                                            onClick = { groupBunkerManager.stopBunker(chatRoomId) },
                                                        ) {
                                                            Text(text = stringResource(Res.string.group_bunker_stop))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Muting is about this device and this person, not about the
                            // group, so it sits apart from everything the group signed.
                            // docs/notifications-and-background-sync.md, Phase 7.
                            item(key = "mute") {
                                val room = chatRoomDetailUIState.localChatRoom.chatRoom
                                val muteScope = rememberCoroutineScope()
                                // Held here as well as stored: this screen reads the room once,
                                // so the stored value would not come back to the switch.
                                var isMuted by rememberSaveable(room.id) {
                                    mutableStateOf(room.notifications == ChatRoom.NOTIFICATIONS_MUTED)
                                }
                                SwitchRow(
                                    headline = stringResource(Res.string.mute_notifications),
                                    supporting = stringResource(Res.string.mute_notifications_supporting),
                                    checked = isMuted,
                                    enabled = true,
                                ) { muted ->
                                    isMuted = muted
                                    muteScope.launch {
                                        chatRepository.setChatRoomNotifications(
                                            room.id,
                                            if (muted) ChatRoom.NOTIFICATIONS_MUTED else ChatRoom.NOTIFICATIONS_ALL,
                                        )
                                    }
                                }
                            }

                            // How long what the user writes here lasts. Local, like muting, and only in
                            // a NIP-17 room: an MLS room follows the group's own retention.
                            // docs/disappearing-messages.md, D4.
                            if (chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState == null) item(key = "disappearing") {
                                val room = chatRoomDetailUIState.localChatRoom.chatRoom
                                ListItem(
                                    modifier = Modifier.minimumInteractiveComponentSize().clickable {
                                        onNavigateToRoute.invoke(DisappearingMessagesRoute(activeUserPublicKey, room.id))
                                    },
                                    leadingContent = { Icon(Icons.Default.HourglassBottom, contentDescription = Decorative) },
                                    headlineContent = { Text(stringResource(Res.string.disappearing_messages)) },
                                    // The fixed description, not the current length: this screen reads the
                                    // room once, so a length shown here would be stale after a change.
                                    supportingContent = { Text(stringResource(Res.string.disappearing_messages_room_supporting)) },
                                    trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
                                )
                            }

                            if (ExperimentalFeatures.hermesProfiles && chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState != null) {
                                item(key = "hermes-agents") {
                                    if (!LocalCanSign.current) return@item
                                    val localRoom = chatRoomDetailUIState.localChatRoom
                                    val room = localRoom.chatRoom
                                    val prefillUsers = localRoom.localParticipants
                                        .map { it.participant.participantPublicKey }
                                        .distinct()
                                        .joinToString("\n")
                                    val prefillRelays = runCatching { room.toMlsGroup() }
                                        .getOrNull()
                                        ?.roomRelays()
                                        .orEmpty()
                                        .joinToString("\n")
                                    ListItem(
                                        modifier = Modifier.minimumInteractiveComponentSize().clickable {
                                            onNavigateToRoute.invoke(
                                                HermesProfilesRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    groupChatRoomId = room.id,
                                                    prefillAllowedUsersCsv = prefillUsers,
                                                    prefillRelaysCsv = prefillRelays,
                                                    relayHint = relayHint,
                                                )
                                            )
                                        },
                                        leadingContent = { Icon(Icons.Default.SmartToy, contentDescription = Decorative) },
                                        headlineContent = { Text(stringResource(Res.string.hermes_agents)) },
                                        supportingContent = { Text(stringResource(Res.string.hermes_agents_room_supporting)) },
                                        trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
                                    )
                                }
                            }

                            // Directly under the signing key, because between them
                            // they are what the room *is*: the identity it signs as
                            // and whose child it is. Absent on a group that is
                            // nobody's child, and absent -- rather than guessed --
                            // on a subgroup this device holds no key state for,
                            // since an unverified lineage is not one worth showing.
                            chatRoomDetailUIState.parentChatRoomId?.let { parentChatRoomId ->
                                item {
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                ChatRoomDetailRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = parentChatRoomId,
                                                    relayHint = relayHint
                                                )
                                            )
                                        }
                                    ) {
                                        ListItem(
                                            leadingContent = {
                                                Icon(
                                                    Icons.Default.AccountTree,
                                                    contentDescription = Decorative
                                                )
                                            },
                                            trailingContent = {
                                                Icon(
                                                    Icons.Default.ChevronRight,
                                                    contentDescription = Decorative
                                                )
                                            },
                                            headlineContent = {
                                                Text(text = stringResource(Res.string.parent_group))
                                            },
                                            supportingContent = {
                                                Column {
                                                    Text(
                                                        text = parentChatRoomId
                                                            .take(16)
                                                            .inComparableGroups(),
                                                        fontFamily = FontFamily.Monospace,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.MiddleEllipsis
                                                    )
                                                }
                                            }
                                        )
                                    }
                                }
                            }

                            // The founding members the founding invite never
                            // reached. Under the key and the parent, because it is
                            // about the same thing -- who the group that made this
                            // room is. docs/robust-group-admins.md, Phase 5.
                            if (chatRoomDetailUIState.uninvitedFounders.isNotEmpty()) {
                                item {
                                    FoundingMembersCard(
                                        title = stringResource(Res.string.not_every_founding_member_was_invited),
                                        body = stringResource(
                                            Res.string.s_took_part_in_the_key_ceremony_but_were_not_invited,
                                            chatRoomDetailUIState.founderNamesFor(chatRoomDetailUIState.uninvitedFounders),
                                        ),
                                        actionLabel = stringResource(Res.string.invite_them),
                                        isActionPending = chatRoomDetailViewModel.isActionPending.value,
                                        onAction = {
                                            chatRoomDetailViewModel.inviteFounders(chatRoomId) { invite ->
                                                notify(
                                                    when (invite) {
                                                        is MarmotGroupCreation.FoundingInvite.BlockedOn -> foundersHaveNoKeyPackage
                                                        is MarmotGroupCreation.FoundingInvite.Failed -> invite.reason
                                                        else -> foundersInvited
                                                    }
                                                )
                                            }
                                        },
                                    )
                                }
                            }

                            // A NIP-17 room has no admins of its own, and it is not a
                            // group either: it is where the groups its members have
                            // made had their ceremonies, and the same people share one
                            // however many they make. Each group is listed with where
                            // it stands; one with a room opens it, where its members
                            // are admins. docs/nip17-multiple-ceremonies.md, Phase 5.
                            if (chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState == null) {
                                item(key = "groups-made-here") {
                                    GroupsMadeHere(
                                        groups = chatRoomDetailUIState.groups,
                                        onOpen = { group ->
                                            onNavigateToRoute.invoke(
                                                when (val status = group.status) {
                                                    is GroupMadeHere.Status.Ready -> ChatRoomDetailRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = status.chatRoomId,
                                                        relayHint = relayHint
                                                    )
                                                    // The ladder says what a group without
                                                    // its room is still waiting on.
                                                    else -> DkgRitualRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = chatRoomId,
                                                        dkgSessionId = group.dkgSessionId
                                                    )
                                                }
                                            )
                                        }
                                    )
                                }
                            }
                            item {
                                chatRoomDetailUIState.localChatRoom.chatRoom.description?.let {
                                    Text(
                                        text = it,
                                        textAlign = TextAlign.Center,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                }
                            }

                            item {
                                HorizontalDivider()
                            }

                            // What the group says about itself on nostr and what it has
                            // posted, as the group signed them
                            // (docs/group-nostr-profile-and-posts.md). A
                            // Marmot room only: the room's id is the key it signs as,
                            // and a NIP-17 room has no key of its own to describe.
                            // Shown to every member -- the profile is worth reading
                            // without a share -- and the screen behind it is where a
                            // member who holds one finds the editor.
                            if (chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState != null) {
                                item {
                                    GroupNostrProfileRow(
                                        groupNostrProfile = chatRoomDetailUIState.groupNostrProfile,
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                GroupNostrProfileRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    relayHint = relayHint
                                                )
                                            )
                                        }
                                    )
                                }

                                // What the group has said publicly, as itself.
                                item {
                                    GroupPostsRow(
                                        postCount = chatRoomDetailUIState.groupPosts.size,
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                GroupPostsRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    relayHint = relayHint
                                                )
                                            )
                                        }
                                    )
                                }

                                // The group's inbox (docs/group-inbox.md, D9): on a device that
                                // holds its key, or whose identity could set one up. A member
                                // who is not an admin sees no row at all.
                                chatRoomDetailUIState.inbox?.let { inbox ->
                                    item {
                                        GroupInboxRow(
                                            inbox = inbox,
                                            onClick = {
                                                onNavigateToRoute.invoke(
                                                    if (inbox.holdsKey) {
                                                        GroupInboxRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, relayHint = relayHint)
                                                    } else {
                                                        GroupInboxSettingsRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, relayHint = relayHint)
                                                    }
                                                )
                                            }
                                        )
                                    }
                                }

                                // The confederations naming this group, and the way into
                                // proposing one (docs/confederation.md). Every member can
                                // read them; the screen behind it gates proposing.
                                // Each formed confederation this group is in, which opens it: its
                                // profile, its groups, and the changes to its profile.
                                // docs/confederation-profile.md, D1.
                                chatRoomDetailUIState.memberConfederations.forEach { (confederationId, name) ->
                                    item {
                                        MemberConfederationRow(
                                            name = name,
                                            onClick = {
                                                onNavigateToRoute.invoke(
                                                    ConfederationRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = chatRoomId,
                                                        confederationId = confederationId,
                                                    )
                                                )
                                            },
                                        )
                                    }
                                }

                                if (ExperimentalFeatures.confederation) {
                                    item {
                                        ConfederationsRow(
                                            proposalCount = chatRoomDetailUIState.confederationProposalCount,
                                            onClick = {
                                                onNavigateToRoute.invoke(
                                                    ConfederationsRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = chatRoomId,
                                                    )
                                                )
                                            }
                                        )
                                    }
                                }

                                // The group's direct messages: the way to open them for an
                                // admin, the way in once open, and for anyone else only that
                                // the group receives them. docs/group-threshold-ecdh.md.
                                chatRoomDetailUIState.groupDmRow?.let { row ->
                                    item {
                                        GroupDmRowCard(
                                            row = row,
                                            onClick = {
                                                onNavigateToRoute.invoke(
                                                    if (row is GroupDmRow.Messages) {
                                                        mobi.giza.compose.ui.composable.navigation.routes.GroupDmListRoute(
                                                            activeUserPublicKey = activeUserPublicKey,
                                                            chatRoomId = chatRoomId,
                                                        )
                                                    } else {
                                                        GroupDmSetupRoute(
                                                            activeUserPublicKey = activeUserPublicKey,
                                                            chatRoomId = chatRoomId,
                                                        )
                                                    }
                                                )
                                            }
                                        )
                                    }
                                }

                                // The untyped way in: an unsigned event, pasted. It
                                // lands on its kind's screen above once the quorum
                                // signs. Behind the same gate as the editors, and the
                                // identity's: an npub-only profile cannot propose.
                                // docs/group-nostr-profile-and-posts.md, D9.
                                if (chatRoomDetailUIState.canProposeAsGroup && identityCanSign) {
                                    item {
                                        TextButton(
                                            onClick = {
                                                onNavigateToRoute.invoke(
                                                    ProposeGroupEventRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = chatRoomId,
                                                        relayHint = relayHint
                                                    )
                                                )
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.DataObject,
                                                contentDescription = Decorative
                                            )

                                            Spacer(
                                                modifier = Modifier.width(
                                                    MaterialTheme.spacing.space125
                                                )
                                            )

                                            Text(stringResource(Res.string.propose_event))
                                        }
                                    }
                                }

                                item {
                                    HorizontalDivider()
                                }
                            }

                            // The room's key, share by share (docs/frost-share-refresh.md,
                            // Phase 11): which generation the group signs with, who
                            // holds what, what this device is being asked, and the two
                            // things it may start. Absent where the room has no key.
                            chatRoomDetailUIState.shares?.let { shares ->
                                item {
                                    Text(
                                        text = stringResource(Res.string.shares),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                                item {
                                    Text(
                                        text = stringResource(Res.string.share_generation, shares.generation),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                // Above the members: with nothing left to approve, this is
                                // where a member who took part sees a rotation stall, and the
                                // only way out of one (docs/rotate-shares-single-approval.md).
                                shares.running?.let { running ->
                                    item(key = "rotation-running") {
                                        RotationRunningCard(
                                            running = running,
                                            onAbandon = { abandoningRotation = running.sessionId },
                                        )
                                    }
                                }
                                if (shares.running == null) {
                                    shares.lastFailure?.let { reason ->
                                        item(key = "rotation-ended") {
                                            Text(
                                                text = stringResource(Res.string.rotation_ended, reason),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                                items(items = shares.members, key = { member -> "share-${member.publicKey}" }) { member ->
                                    ListItem(
                                        headlineContent = {
                                            Text(if (member.isSelf) stringResource(Res.string.share_standing_you, member.name) else member.name)
                                        },
                                        supportingContent = {
                                            Text(
                                                stringResource(
                                                    when (member.standing) {
                                                        ShareStanding.LIVE -> Res.string.share_standing_live
                                                        ShareStanding.STALE -> Res.string.share_standing_stale
                                                        ShareStanding.RETIRED -> Res.string.share_standing_retired
                                                    }
                                                )
                                            )
                                        }
                                    )
                                }
                                items(items = shares.pending, key = { approval -> "pending-${approval.sessionId}-${approval.kind}" }) { approval ->
                                    ListItem(
                                        headlineContent = {
                                            Text(
                                                stringResource(
                                                    when (approval.kind) {
                                                        SharesSummary.PendingApproval.Kind.REFRESH_DEAL -> Res.string.pending_rotation_deal
                                                        SharesSummary.PendingApproval.Kind.REPAIR_HELP -> Res.string.pending_repair_help
                                                    }
                                                )
                                            )
                                        },
                                        // Taking part is agreeing to who is left out, and it is the
                                        // only thing this rotation will ask: so the row says both.
                                        supportingContent = if (approval.kind == SharesSummary.PendingApproval.Kind.REFRESH_DEAL) {
                                            { RotationTakingPart(approval.withheld) }
                                        } else {
                                            null
                                        },
                                        trailingContent = {
                                            Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                                                if (approval.kind != SharesSummary.PendingApproval.Kind.REPAIR_HELP) {
                                                    TextButton(
                                                        enabled = !chatRoomDetailViewModel.isActionPending.value,
                                                        onClick = {
                                                            chatRoomDetailViewModel.abandonRotation(chatRoomDetailUIState.localChatRoom, approval.sessionId) { failure ->
                                                                notify(failure ?: sharesActionSent)
                                                            }
                                                        }
                                                    ) {
                                                        Text(stringResource(Res.string.abandon))
                                                    }
                                                }
                                                FilledTonalButton(
                                                    enabled = !chatRoomDetailViewModel.isActionPending.value,
                                                    onClick = {
                                                        chatRoomDetailViewModel.approveShares(chatRoomDetailUIState.localChatRoom, approval) { failure ->
                                                            notify(failure ?: sharesActionSent)
                                                        }
                                                    }
                                                ) {
                                                    Text(stringResource(Res.string.approve))
                                                }
                                            }
                                        }
                                    )
                                }
                                val rotation = shares.rotation
                                val actionPending = chatRoomDetailViewModel.isActionPending.value
                                if (rotation != SharesSummary.Rotation.Unavailable || shares.canAskToBeRepaired) {
                                    item {
                                        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                                            Text(
                                                text = stringResource(Res.string.shares_rotation_caveat),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            if (rotation != SharesSummary.Rotation.Unavailable) {
                                                // Disabled rather than hidden while the last rotation is
                                                // unfinished, with the reason beneath it
                                                // (docs/rotation-waits-for-key-state.md, Phase 2).
                                                FilledTonalButton(
                                                    enabled = rotation == SharesSummary.Rotation.Available && !actionPending,
                                                    onClick = {
                                                        chatRoomDetailViewModel.previewRotation(chatRoomDetailUIState.localChatRoom) {
                                                            notify(noKeyToRotate)
                                                        }
                                                    }
                                                ) {
                                                    Text(stringResource(Res.string.rotate_shares))
                                                }
                                            }
                                            if (rotation is SharesSummary.Rotation.Held) {
                                                Text(
                                                    text = when (rotation.reason) {
                                                        SharesSummary.Rotation.Reason.ROTATION_RUNNING -> stringResource(Res.string.rotation_held_running)
                                                        SharesSummary.Rotation.Reason.AWAITING_SIGNATURES -> stringResource(Res.string.rotation_held_awaiting_signatures)
                                                        SharesSummary.Rotation.Reason.BEHIND -> stringResource(Res.string.rotation_held_behind)
                                                        SharesSummary.Rotation.Reason.ADMIN_CHANGE -> stringResource(Res.string.rotation_held_admin_change)
                                                        SharesSummary.Rotation.Reason.ENROLLING -> stringResource(Res.string.rotation_held_enrolling, rotation.who.orEmpty())
                                                    },
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                if (rotation.canAskForSignature) {
                                                    // Nobody is asking for the key state the group owes:
                                                    // the coordinator's proposal failed, or its device is
                                                    // gone. Anyone may ask again (frost-share-refresh.md, Phase 8).
                                                    TextButton(
                                                        enabled = !actionPending,
                                                        onClick = {
                                                            chatRoomDetailViewModel.proposeKeyState(chatRoomDetailUIState.localChatRoom) { failure ->
                                                                notify(failure ?: keyStateRequested)
                                                            }
                                                        }
                                                    ) {
                                                        Text(stringResource(Res.string.ask_the_group_to_sign_the_new_shares))
                                                    }
                                                } else if (rotation.reason == SharesSummary.Rotation.Reason.AWAITING_SIGNATURES) {
                                                    TextButton(
                                                        onClick = {
                                                            onNavigateToRoute.invoke(
                                                                ProposalListRoute(
                                                                    activeUserPublicKey = activeUserPublicKey,
                                                                    chatRoomId = chatRoomId
                                                                )
                                                            )
                                                        }
                                                    ) {
                                                        Text(stringResource(Res.string.see_the_proposal))
                                                    }
                                                }
                                            }
                                            if (shares.canAskToBeRepaired) {
                                                TextButton(
                                                    enabled = !actionPending,
                                                    onClick = {
                                                        chatRoomDetailViewModel.askToBeRepaired(chatRoomDetailUIState.localChatRoom) { failure ->
                                                            notify(failure ?: sharesActionSent)
                                                        }
                                                    }
                                                ) {
                                                    Text(stringResource(Res.string.ask_to_be_brought_back))
                                                }
                                            }
                                        }
                                    }
                                }
                                item {
                                    HorizontalDivider()
                                }
                            }

                            item {
                                Text(
                                    text = stringResource(Res.string.subgroups),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }

                            if (chatRoomDetailUIState.subgroups.isEmpty()) {
                                item {
                                    Text(stringResource(Res.string.no_subgroups_have_been_made_by_this_group))
                                }
                            } else {
                                items(
                                    items = chatRoomDetailUIState.subgroups,
                                    key = { subgroup -> subgroup.chatRoomId }
                                ) { subgroup ->
                                    SubgroupCard(
                                        subgroup = subgroup,
                                        onOpen = {
                                            // Into the child where this device has
                                            // it; at the certificate where it does
                                            // not, since that is the whole of what
                                            // is known and it is checkable.
                                            onNavigateToRoute.invoke(
                                                subgroup.room?.let {
                                                    ChatRoomDetailRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        chatRoomId = it.chatRoom.id,
                                                        relayHint = relayHint
                                                    )
                                                } ?: NostrEventDetailRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    nostrEventId = subgroup.certificate.id
                                                )
                                            )
                                        }
                                    )
                                }
                            }

                            // Offered only where it can work: this device holds a
                            // share of the group's key, so it can open the
                            // certificate session, and the room is a Marmot one, so
                            // there is a group with admins to be a parent. Hidden
                            // rather than disabled, the way the shared key entry is.
                            // A guarded group's subgroups have to be guarded, which Giza
                            // cannot do: a Bennu signer refuses an unguarded child of a
                            // guarded parent, so the ceremony could never finish. Said
                            // rather than hidden, since the reason is not obvious.
                            // docs/giza-wallet-removal.md, W5.
                            if (chatRoomDetailUIState.subgroupsNeedAWallet) {
                                item {
                                    Text(
                                        text = stringResource(Res.string.subgroups_of_this_group_need_a_wallet),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else if (chatRoomDetailUIState.canAddSubgroup) {
                                item {
                                    TextButton(
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                SelectSubgroupAdminsRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    parentChatRoomId = chatRoomId,
                                                    relayHint = relayHint
                                                )
                                            )
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.AccountTree,
                                            contentDescription = Decorative
                                        )

                                        Spacer(
                                            modifier = Modifier.width(MaterialTheme.spacing.space125)
                                        )

                                        Text(stringResource(Res.string.add_subgroup))
                                    }
                                }
                            }


                            item {
                                Text(
                                    text = stringResource(Res.string.members_2),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }

                            // Offering a ceremony to a room is offering it a key of
                            // its own, and only a NIP-17 room is in a position to
                            // want one: a Marmot room's id is derived from a key it
                            // already has, so a second ceremony there would produce
                            // a key the room could never answer to.
                            //
                            // A Marmot room does host ceremonies -- its subgroups'
                            // -- and those are reached from the transcript line that
                            // names the ceremony they are about, never from here,
                            // which has no way to say which.
                            //
                            // To the creation screen: the room's first group, or another
                            // made by the same people beside the ones listed above
                            // (docs/nip17-multiple-ceremonies.md). The ceremony screen
                            // only shows a ceremony it is named, and this button has
                            // none to name. See docs/ceremony-creation.md.
                            if (chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState == null) {
                                item {
                                    TextButton(
                                        onClick = {
                                            onNavigateToRoute.invoke(
                                                CreateSharedKeyRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId
                                                )
                                            )
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.Key,
                                            contentDescription = Decorative
                                        )

                                        Spacer(
                                            modifier = Modifier.width(MaterialTheme.spacing.space125)
                                        )

                                        Text(
                                            if (chatRoomDetailUIState.groups.isEmpty()) {
                                                stringResource(Res.string.shared_key)
                                            } else {
                                                stringResource(Res.string.new_group_with_these_members)
                                            }
                                        )
                                    }
                                }
                            }

                            // Every room, not only the one that holds the key. Most
                            // of what a group signs it signs in its Marmot room --
                            // its subgroups' certificates and key states included --
                            // so that is the last place this should be missing from.
                            //
                            // The transcript carries a proposal past as it happens;
                            // this is where a member goes to find one that has scrolled
                            // away, or to see what the group has signed.
                            item {
                                TextButton(
                                    onClick = {
                                        onNavigateToRoute.invoke(
                                            ProposalListRoute(
                                                activeUserPublicKey = activeUserPublicKey,
                                                chatRoomId = chatRoomId
                                            )
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Draw,
                                        contentDescription = "Proposals"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.proposals))
                                }
                            }

                            // A group run by one person, which Giza no longer makes: said
                            // above its members, because nothing else here explains why it
                            // behaves unlike every other group the member is in.
                            chatRoomDetailUIState.soleAdminName?.let { soleAdminName ->
                                item {
                                    Text(
                                        text = stringResource(Res.string.run_by_alone, soleAdminName),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            if (chatRoomDetailUIState.canInvite) item {
                                TextButton(
                                    onClick = {
                                        // Navigate to the invite user screen...
                                        onNavigateToRoute.invoke(
                                            SearchMemberToAddToChatRoomRoute(
                                                chatRoomId = chatRoomId,
                                                activeUserPublicKey = activeUserPublicKey,
                                                relayHint = relayHint
                                            )
                                        )
                                    }
                                ) {

                                    Icon(
                                        Icons.Default.PersonAdd,
                                        contentDescription = "Invite new member"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.invite_new_member))
                                }
                            }

                            items(
                                items = chatRoomDetailUIState.localChatRoom.localParticipants,
                                key = { localParticipant -> localParticipant.participant.participantPublicKey}
                            ) { localParticipant ->

                                // The preview, not the profile detail: the detail is
                                // keyed by a kind 0's event id, and a member whose
                                // profile has not arrived yet -- the "LOADING..." row
                                // the sync exists for -- has none. The preview is
                                // keyed by the public key, which is the one thing
                                // every row here has, and it shows the cached
                                // profile at once while the relays refresh it.
                                val openProfile = {
                                    onNavigateToRoute.invoke(
                                        ProfilePreviewRoute(
                                            activeUserPublicKey = activeUserPublicKey,
                                            profilePublicKey = localParticipant.participant.participantPublicKey
                                        )
                                    )
                                }
                                Card(
                                    // The chevron that said so is gone from every other
                                    // member's row; the label keeps saying it to anyone
                                    // who cannot see the row. docs/member-row-actions.md, D7.
                                    modifier = Modifier.semantics {
                                        onClick(label = viewProfile) { openProfile(); true }
                                    },
                                    onClick = openProfile,
                                ) {
                                    ListItem(
                                        leadingContent = {
                                            ProfileAvatar(
                                                publicKey = localParticipant.participant.participantPublicKey,
                                                profile = localParticipant.profile
                                            )
                                        },
                                        trailingContent = {
                                            val memberPublicKey = localParticipant.participant.participantPublicKey
                                            val options = chatRoomDetailUIState.memberActions[memberPublicKey].orEmpty()
                                            if (options.isNotEmpty()) {
                                                // Every action that fits this member, open or not, decided by
                                                // the view model from the group's state: every other member's
                                                // row has the menu whoever is looking, and this device's own
                                                // only when stepping down is open. An open action is a commit
                                                // through the publish gate, applied when a relay accepts it,
                                                // which is why the row stays as it is until then; one that is
                                                // not opens the screen that says why. See
                                                // docs/member-row-actions.md, D1 to D3.
                                                MemberActionsMenu(
                                                    options = options,
                                                    onExplain = { action ->
                                                        onNavigateToRoute.invoke(
                                                            MemberActionUnavailableRoute(
                                                                activeUserPublicKey = activeUserPublicKey,
                                                                chatRoomId = chatRoomId,
                                                                memberPublicKey = memberPublicKey,
                                                                action = action,
                                                            )
                                                        )
                                                    },
                                                ) { action ->
                                                    if (action == MemberAction.REMOVE_FROM_GROUP) {
                                                        chatRoomDetailViewModel.removeMember(
                                                            localChatRoom = chatRoomDetailUIState.localChatRoom,
                                                            memberPublicKey = memberPublicKey,
                                                        ) { failure, rotationHeld ->
                                                            // In a governed room the removal is a proposal
                                                            // the group still has to sign.
                                                            val governed = chatRoomDetailUIState.governance is GovernanceStatus.Governed
                                                            notify(
                                                                failure ?: when {
                                                                    governed -> changeProposed
                                                                    rotationHeld -> rotationHeldAfterRemoval
                                                                    else -> removalRequested
                                                                }
                                                            )
                                                        }
                                                    } else {
                                                        confirmingAdminChange = action to memberPublicKey
                                                    }
                                                }
                                            } else {
                                                // This device's own row, with nothing open on it.
                                                Icon(
                                                    Icons.Default.ChevronRight,
                                                    contentDescription = viewProfile
                                                )
                                            }
                                        },
                                        headlineContent = {
                                            Text(
                                                text = localParticipant.profile?.humanReadableNameOrPubkey() ?: localParticipant.participant.participantPublicKey
                                            )
                                        },
                                        supportingContent = {
                                            // Two facts, shown apart: when they disagree, a share is
                                            // still owed or still to be rotated away
                                            // (docs/member-admin-promotion.md, D2). Admin from the
                                            // group's policy, through `AdminFlags` --
                                            // docs/robust-group-admins.md.
                                            val memberPublicKey = localParticipant.participant.participantPublicKey
                                            // A share a running rotation is taking away says so, so the
                                            // window D10 names reads as closing, not only open
                                            // (docs/admin-change-rotation.md, Phase 7).
                                            val beingRotatedAway = chatRoomDetailUIState.shares?.running?.takingAway?.containsKey(memberPublicKey) == true
                                            val roles = listOfNotNull(
                                                adminLabel.takeIf { localParticipant.participant.adminAt != null },
                                                (if (beingRotatedAway) shareBeingRotatedAwayLabel else shareLabel)
                                                    .takeIf { memberPublicKey in chatRoomDetailUIState.shareHolders },
                                            )
                                            Column {
                                                if (roles.isNotEmpty()) {
                                                    Text(
                                                        text = roles.joinToString(" · "),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = MaterialTheme.colorScheme.primary,
                                                    )
                                                }
                                                localParticipant.profile?.about?.let {
                                                    Text(
                                                        text = it
                                                    )
                                                }
                                            }
                                        }

                                    )
                                }

                            }


                            item {
                                HorizontalDivider()
                            }

                            // Whether the room's changes need the group's signature, and the
                            // switch that makes them. docs/member-admin-promotion.md, Phase 4b.
                            // An offer to this account to become an admin, with its one
                            // decision. docs/member-admin-promotion.md, Phase 8.
                            chatRoomDetailUIState.promotionOffer?.let { (offerId, from) ->
                                item {
                                    PromotionOfferCard(fromName = nameOf(from)) {
                                        chatRoomDetailViewModel.acceptPromotion(chatRoomDetailUIState.localChatRoom, offerId) { failure ->
                                            notify(failure ?: promotionAccepted)
                                        }
                                    }
                                }
                            }

                            chatRoomDetailUIState.governance?.let { governance ->
                                item {
                                    GovernanceSection(governance = governance)
                                }
                            }

                            if (chatRoomDetailUIState.isDisbanded) {
                                item {
                                    Text(
                                        text = stringResource(Res.string.group_disbanded),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            horizontal = MaterialTheme.spacing.containerPadding,
                                            vertical = MaterialTheme.spacing.compactPadding,
                                        )
                                    )
                                }
                            }

                            if (chatRoomDetailUIState.canGovern) {
                                item {
                                    TextButton(
                                        colors = ButtonDefaults.textButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error
                                        ),
                                        onClick = {
                                            chatRoomDetailViewModel.disbandGroup(
                                                localChatRoom = chatRoomDetailUIState.localChatRoom,
                                                onPopBackToRoute = onPopBackToRoute,
                                                onFailed = { failure -> notify(failure ?: "Couldn't disband the group") },
                                            )
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = stringResource(Res.string.disband_group)
                                        )

                                        Spacer(
                                            modifier = Modifier.width(MaterialTheme.spacing.space125)
                                        )

                                        Text(stringResource(Res.string.disband_group))
                                    }

                                    Text(
                                        text = stringResource(Res.string.disband_group_explainer),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            start = MaterialTheme.spacing.space600,
                                            end = MaterialTheme.spacing.containerPadding,
                                            bottom = MaterialTheme.spacing.compactPadding,
                                        )
                                    )
                                }
                            }

                            item {

                                TextButton(
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.secondary
                                    ),
                                    // Disabled after we leave, and after the group ends.
                                    enabled = chatRoomDetailUIState.localChatRoom.chatRoom.leftGroupAt == null && !chatRoomDetailUIState.isDisbanded,
                                    onClick = {
                                        // An admin cannot simply leave; they step down first, and
                                        // the only admin hands over. A keyed room's admin has no way
                                        // to yet, and is told so by the refusal leaveGroup reports.
                                        when (chatRoomDetailUIState.adminLeave) {
                                            AdminLeave.STEP_DOWN_FIRST, AdminLeave.PICK_HEIR -> isLeavingAsAdmin = true
                                            else -> chatRoomDetailViewModel.leaveGroup(
                                                localChatRoom = chatRoomDetailUIState.localChatRoom,
                                                onPopBackToRoute = onPopBackToRoute,
                                                onFailed = { failure -> notify(failure ?: couldNotLeave) },
                                            )
                                        }
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Unsubscribe,
                                        contentDescription = "Leave group"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.leave_group))
                                }

                                // What it actually does: sets leftGroupAt and posts a line to
                                // the room. Said here because the button fires immediately --
                                // there is no confirmation step to say it in.
                                Text(
                                    text = "Posts a line to the room saying you left, and " +
                                        "lets you delete it from this device afterwards.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(
                                        start = MaterialTheme.spacing.space600,
                                        end = MaterialTheme.spacing.containerPadding,
                                        bottom = MaterialTheme.spacing.compactPadding,
                                    )
                                )
                            }

                            item {
                                TextButton(
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    ),
                                    enabled = chatRoomDetailUIState.localChatRoom.chatRoom.leftGroupAt != null,
                                    onClick = {
                                        chatRoomDetailViewModel.softDeleteGroup(
                                            localChatRoom = chatRoomDetailUIState.localChatRoom,
                                            onPopBackToRoute = onPopBackToRoute
                                        )
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.DeleteForever,
                                        contentDescription = "Delete group"
                                    )

                                    Spacer(
                                        modifier = Modifier.width(MaterialTheme.spacing.space125)
                                    )

                                    Text(stringResource(Res.string.delete_group))
                                }

                                // A soft delete: it sets deletedAt on the local row. Saying
                                // "delete" without saying where would leave somebody believing
                                // the messages are gone from the relays and from the other
                                // members, which is the opposite of true.
                                Text(
                                    text = "Removes the room from this device. The messages " +
                                        "stay on the relays and with the other members.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(
                                        start = MaterialTheme.spacing.space600,
                                        end = MaterialTheme.spacing.containerPadding,
                                        bottom = MaterialTheme.spacing.compactPadding,
                                    )
                                )
                            }

                            // Only MLS rooms have group events to read again. A NIP-17
                            // room's messages are gift wraps, which carry no ordering
                            // for anything to go wrong with.
                            if (chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState != null) {
                                item {
                                    HorizontalDivider()
                                }

                                item {
                                    ReindexMarmotGroupEventsButton(
                                        reindexState = chatRoomDetailViewModel.reindexState,
                                        onReindex = chatRoomDetailViewModel::reindexMarmotGroupEvents
                                    )
                                }
                            }
                        }

                        if (isShowingGroupKeyState) {
                            chatRoomDetailUIState.groupKeyState?.let { groupKeyState ->
                                GroupKeyStateSheet(
                                    groupKeyState = groupKeyState,
                                    signedEvent = chatRoomDetailUIState.signedGroupKeyStateEvent,
                                    onDismiss = { isShowingGroupKeyState = false }
                                )
                            }
                        }
                    }
                }
            }
            ChatRoomDetailUIState.Loading -> {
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
        if (initialChatRoomDetailUIState == ChatRoomDetailUIState.Loading) {
            chatRoomDetailViewModel.initiateChatRoomDetail()
        }
    }
}

/**
 * What the group signed to say what this room signs with, and a way to take it
 * somewhere else.
 *
 * The fields first, because they are what a member came to read: the identity
 * the room signs as, the key behind it, the path between them, and which
 * ceremony made it. Then the event itself, which is the only part that can be
 * *checked* -- a signature by that same identity over those same fields -- and
 * so the only part worth copying.
 *
 * Whole values throughout, monospaced and wrapping. These exist to be compared
 * character by character, against another member's screen or against what a
 * relay reports, and a truncated key cannot be compared.
 *
 * [signedEvent] can be missing while [groupKeyState] is not -- a device that
 * kept the reading and lost the statement -- and the sheet says so rather than
 * showing the fields as though they were signed. It never happens the other way
 * round: a state is only ever written from an event that passed both checks.
 */
@Composable
private fun GroupKeyStateSheet(
    groupKeyState: GroupKeyState,
    signedEvent: GroupSignedEvent?,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismiss = onDismiss) {
        GroupKeyStateSheetContent(groupKeyState = groupKeyState, signedEvent = signedEvent)
    }
}

/**
 * The sheet's body, apart from the sheet.
 *
 * Split out so it can be rendered and measured on its own -- a bottom sheet is a
 * popup with its own window, which a layout test cannot reach into. See
 * `GroupKeyStateSheetLayoutJvmTest`, which is checking the one thing that is not
 * obvious from reading this: that a 500-character line of JSON with almost no
 * spaces in it wraps inside the sheet rather than running off the side of it.
 */
@Composable
internal fun GroupKeyStateSheetContent(
    groupKeyState: GroupKeyState,
    signedEvent: GroupSignedEvent?
) {
    val clipboardManager = LocalClipboardManager.current

    // Read out here rather than in the click handler: both of these are
    // composable, and an onClick lambda is not.
    val notify = rememberNotifier(rememberCoroutineScope())
    val copied = stringResource(Res.string.copied_the_signed_event)

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(Res.string.what_the_group_signed),
            style = MaterialTheme.typography.titleMedium
        )

        Spacer(modifier = Modifier.height(MaterialTheme.spacing.relatedGap))

        Text(
            text = stringResource(Res.string.the_key_this_room_signs_as),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(MaterialTheme.spacing.sectionGap))

        // The identity every reader will see on this room's signed events, which
        // is also the room's own id -- see SharedKeyDerivation.marmotGroupId,
        // where those are one value.
        GroupKeyStateField(
            label = stringResource(Res.string.this_room_signs_as),
            value = groupKeyState.announcedBy.inComparableGroups()
        )

        GroupKeyStateField(
            label = stringResource(Res.string.shared_key),
            value = groupKeyState.thresholdPublicKey.inComparableGroups()
        )

        GroupKeyStateField(
            label = stringResource(Res.string.derivation_path),
            value = groupKeyState.derivationPath
        )

        GroupKeyStateField(
            label = stringResource(Res.string.key_ceremony),
            value = groupKeyState.dkgSessionId.inComparableGroups()
        )

        GroupKeyStateField(
            label = stringResource(Res.string.agreed_on),
            value = groupKeyState.announcedAt.toFormattedTimeAndDateString(),
            isMonospaced = false
        )

        Spacer(modifier = Modifier.height(MaterialTheme.spacing.sectionGap))

        Text(
            text = stringResource(Res.string.the_signed_event),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(MaterialTheme.spacing.relatedGap))

        if (signedEvent == null) {
            Text(
                text = stringResource(Res.string.this_device_does_not_hold_the_event),
                style = MaterialTheme.typography.bodySmall
            )
            return@Column
        }

        // As the group signed it, byte for byte. What is copied is exactly what
        // is shown, because the point of copying it is to hand somebody
        // something they can verify -- and a prettier rendering would be a
        // different string to the one whose id was hashed.
        val json = signedEvent.toEvent().toJson()

        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small
        ) {
            Text(
                text = json,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(MaterialTheme.spacing.containerPadding)
            )
        }

        Spacer(modifier = Modifier.height(MaterialTheme.spacing.itemGap))

        FilledTonalButton(
            onClick = {
                clipboardManager.setText(AnnotatedString(json))
                notify(copied)
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.ContentCopy, contentDescription = Decorative)
            Spacer(modifier = Modifier.width(MaterialTheme.spacing.space100))
            Text(text = stringResource(Res.string.copy_the_signed_event))
        }
    }
}

/**
 * One subgroup, as the parent's record and this device's rooms together have it.
 *
 * **The title comes from the room where there is one, and only otherwise from the
 * certificate.** The certificate's name and `p` tags are what the parent approved
 * at founding, frozen: the child may since have been renamed or have gained
 * members, and none of that reaches a signature already made. So where this
 * device holds the room, the room is the live answer; where it does not, the
 * certificate is all there is and the supporting line says which of the two
 * absences this is.
 */
@Composable
private fun SubgroupCard(
    subgroup: SubgroupManager.Subgroup,
    onOpen: () -> Unit
) {
    Card(onClick = onOpen) {
        ListItem(
            leadingContent = {
                Icon(Icons.Default.AccountTree, contentDescription = Decorative)
            },
            trailingContent = {
                Icon(Icons.Default.ChevronRight, contentDescription = Decorative)
            },
            headlineContent = {
                Text(
                    text = (subgroup.room?.chatRoom?.subject ?: subgroup.name)
                        ?.let(MarmotGroupName::display)
                        ?: stringResource(Res.string.a_subgroup)
                )
            },
            supportingContent = {
                Column {
                    Text(
                        text = when {
                            subgroup.isJoined -> stringResource(
                                Res.string.run_by_members,
                                subgroup.adminPublicKeys.size.toString()
                            )
                            // The room does not exist anywhere yet: the parent has
                            // certified it and nobody has created it. Between steps 2
                            // and 4 of docs/subgroups.md this is every member's view.
                            subgroup.keyState == null -> stringResource(Res.string.certified_not_yet_created)
                            else -> stringResource(Res.string.created_you_are_not_a_member)
                        }
                    )
                }
            }
        )
    }
}

/** One labelled value of a key state, whole and comparable. */
@Composable
private fun GroupKeyStateField(
    label: String,
    value: String,
    isMonospaced: Boolean = true
) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Text(
        text = value,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = if (isMonospaced) FontFamily.Monospace else null,
        // Stated rather than inherited: the label above is deliberately quieter,
        // and the value is the thing that was come for.
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(modifier = Modifier.height(MaterialTheme.spacing.itemGap))
}

/**
 * Reads the room's stored marmot group events again.
 *
 * Sits at the very bottom, below leaving and deleting, because it is a repair
 * rather than something anyone should need in the ordinary course of using the
 * group. It says what it found afterwards -- a replay that recovered nothing
 * looks identical to one that was never pressed, and the difference between
 * "nothing was broken" and "nothing could be fixed" is worth telling.
 */
@Composable
private fun ReindexMarmotGroupEventsButton(
    reindexState: ChatRoomDetailViewModel.ReindexState,
    onReindex: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50)
    ) {
        TextButton(
            enabled = reindexState !is ChatRoomDetailViewModel.ReindexState.Running,
            onClick = onReindex
        ) {
            if (reindexState is ChatRoomDetailViewModel.ReindexState.Running) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Icon(
                    Icons.Default.Autorenew,
                    contentDescription = "Reindex group events"
                )
            }

            Spacer(
                modifier = Modifier.width(MaterialTheme.spacing.space125)
            )

            Text(stringResource(Res.string.reindex_events))
        }

        when (reindexState) {
            is ChatRoomDetailViewModel.ReindexState.Done -> {
                val report = reindexState.report
                // What was published before this member joined is named rather
                // than counted as read. Their epoch keys were never on this
                // device, so "all read" would be a claim about messages nobody
                // here can open -- and a room that is mostly older than the
                // member is the ordinary case for anyone invited into one.
                val beforeJoining =
                    if (report.predatingMembership > 0) {
                        " · ${report.predatingMembership} from before you joined"
                    } else {
                        ""
                    }
                Text(
                    text = when {
                        report.isNoOp ->
                            "Nothing to reindex · ${report.stored - report.predatingMembership} " +
                                "event(s) all read$beforeJoining"
                        report.recovered > 0 && report.failed > 0 ->
                            stringResource(Res.string.recovered_of_still_unreadable, report.recovered, report.unresolved, report.failed, beforeJoining)
                        report.recovered > 0 ->
                            stringResource(Res.string.recovered_of_event_s, report.recovered, report.unresolved, beforeJoining)
                        else -> stringResource(Res.string.event_s_still_unreadable, report.failed, beforeJoining)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }

            is ChatRoomDetailViewModel.ReindexState.Failed -> {
                Text(
                    text = reindexState.message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }

            else -> Unit
        }
    }
}

@ConformancePreviews
@Composable
private fun ChatRoomMessagingScreenPreview() {
    GizaTheme {
        Surface(
            modifier = Modifier.fillMaxSize()
        ) {
            ChatRoomDetailScreen(
                activeUserPublicKey = "",
                chatRoomId = "publicKey",
                relayHint = null,
                initialChatRoomDetailUIState = ChatRoomDetailUIState.Loaded(
                    localChatRoom = LocalChatRoom(
                        chatRoom = ChatRoom(
                            id = "",
                            userPublicKey = "",
                            subject = "Message title",
                            description = "Description of a chat room so that members now why they are here.",
                            initialGiftWrapPayloadId = "sdfaer",
                            // A Marmot room, so the signed-work block renders at
                            // all -- it is hidden in a NIP-17 one, which has no key
                            // to sign with.
                            mlsGroupState = "state"
                        ),
                        localParticipants = listOf(
                            LocalParticipant(
                                participant = Participant(
                                    id = 2,
                                    participantPublicKey = "gex",
                                    chatRoomId = "chatRoomId",
                                    relayHint = null
                                ),
                                profile = Profile(
                                    publicKey = "gex",
                                    displayName = "Gexie",
                                    nostrEventId = "nosrtEventId"
                                )
                            )
                        )
                    ),
                    // A room that has one, so the signing key row renders under
                    // all five conditions rather than only in a group that has
                    // held a ceremony. Not a real key: nothing here derives.
                    groupKeyState = GroupKeyState(
                        chatRoomId = "publicKey",
                        dkgSessionId = "c".repeat(64),
                        thresholdPublicKey = "02".padEnd(66, 'a'),
                        derivationPath = "m/9420/0/0",
                        announcedBy = "d".repeat(64),
                        announcedAt = Instant.fromEpochSeconds(1_700_000_000)
                    ),
                ),
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                onNavigateToRoute = {},
                onPopBackToRoute = {},
                onNavigateBack = {},
            )
        }
    }
}

/** Who a rotation leaves out, a line per standing, nothing when it leaves out nobody. */
@Composable
private fun RotationLeftOut(preview: RotationPreview) {
    if (preview.untilBroughtBack.isNotEmpty()) {
        Text(stringResource(Res.string.rotation_left_out_until_brought_back, preview.untilBroughtBack.joinToString(", ")))
    }
    if (preview.forGood.isNotEmpty()) {
        Text(stringResource(Res.string.rotation_left_out_for_good, preview.forGood.joinToString(", ")))
    }
}

/** What taking part in a rotation agrees to: who it leaves out, and that nothing more will be asked. */
@Composable
private fun RotationTakingPart(withheld: List<SharesSummary.Withheld>) {
    val leftOut = withheld.map { entry ->
        stringResource(
            if (entry.standing == ShareStanding.RETIRED) Res.string.rotation_withheld_for_good else Res.string.rotation_withheld_until_back,
            entry.name
        )
    }
    Column {
        Text(
            if (leftOut.isEmpty()) stringResource(Res.string.pending_rotation_everyone)
            else stringResource(Res.string.pending_rotation_without, leftOut.joinToString(", "))
        )
        Text(stringResource(Res.string.pending_rotation_commits))
    }
}

/**
 * A rotation past its one approval: the step it is on, who it waits on and since
 * when, and abandon for a member taking part. Shown whether or not it has
 * stalled -- unlike a ceremony, a rotation has no screen of its own to show it.
 */
@Composable
private fun RotationRunningCard(running: SharesSummary.Running, onAbandon: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)
        ) {
            Text(stringResource(Res.string.rotation_running), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(
                    when (running.step) {
                        SharesSummary.Running.Step.DEALING -> Res.string.rotation_step_dealing
                        SharesSummary.Running.Step.STORING -> Res.string.rotation_step_storing
                        SharesSummary.Running.Step.SIGNING -> Res.string.rotation_step_signing
                    }
                ),
                style = MaterialTheme.typography.bodyMedium
            )
            if (running.takingAway.isNotEmpty()) {
                Text(
                    stringResource(Res.string.rotation_taking_away, running.takingAway.values.sorted().joinToString(", ")),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (running.waitingOn.isNotEmpty()) {
                Text(
                    stringResource(Res.string.waiting_on_s_since_s, running.waitingOn.joinToString(", "), running.since.toFormattedTimeAndDateString()),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            if (running.canAbandon) {
                Text(stringResource(Res.string.rotation_abandon_explainer), style = MaterialTheme.typography.bodyMedium)
                TextButton(
                    onClick = onAbandon,
                    modifier = Modifier.align(Alignment.End),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(Res.string.abandon_rotation))
                }
            }
        }
    }
}

/**
 * Something about this room's founding members that is not as the ceremony
 * left it -- founders its invite never reached -- and, where this device can,
 * the one action that repairs it.
 *
 * On the error container: the room works, but not as the group that made it
 * agreed, and that is worth more than a supporting line. docs/robust-group-admins.md,
 * Phase 5.
 */
@Composable
private fun FoundingMembersCard(
    title: String,
    body: String,
    actionLabel: String?,
    isActionPending: Boolean,
    onAction: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
            ) {
                Icon(Icons.Default.AdminPanelSettings, contentDescription = Decorative)
                Text(text = title, style = MaterialTheme.typography.titleSmall)
            }

            Text(text = body, style = MaterialTheme.typography.bodyMedium)

            actionLabel?.let { label ->
                TextButton(
                    onClick = onAction,
                    enabled = !isActionPending,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                ) {
                    Text(label)
                }
            }
        }
    }
}

/** The founders [publicKeys] names, as the screen calls them, in a stable order. */
private fun ChatRoomDetailUIState.Loaded.founderNamesFor(publicKeys: Set<HexKey>): String =
    publicKeys.map { founderNames[it] ?: it }.sorted().joinToString(", ")

/**
 * The row on the group's screen that leads to its nostr profile: what the group is
 * called and its nostr address, or that this device holds no profile for it. The
 * signing-key card's shape, since both are the group's identity rather than its
 * members' business.
 */
@Composable
private fun GroupNostrProfileRow(
    groupNostrProfile: GroupNostrProfile?,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick
    ) {
        ListItem(
            leadingContent = {
                Icon(Icons.Default.Badge, contentDescription = Decorative)
            },
            trailingContent = {
                Icon(Icons.Default.ChevronRight, contentDescription = Decorative)
            },
            headlineContent = {
                Text(text = stringResource(Res.string.nostr_profile))
            },
            supportingContent = {
                Text(
                    text = groupNostrProfile?.let { profile ->
                        listOfNotNull(
                            profile.name() ?: stringResource(Res.string.no_name_on_this_profile),
                            profile.nip05()
                        ).joinToString(" · ")
                    } ?: stringResource(Res.string.not_described_yet),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        )
    }
}

/**
 * The row on the group's screen that leads to its posts, counting them. A count
 * rather than the newest post: the posts screen is where they are read whole, and
 * a quote here would be the words twice with the second copy cut short.
 */
@Composable
private fun GroupPostsRow(
    postCount: Int,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick
    ) {
        ListItem(
            leadingContent = {
                Icon(Icons.Default.Campaign, contentDescription = Decorative)
            },
            trailingContent = {
                Icon(Icons.Default.ChevronRight, contentDescription = Decorative)
            },
            headlineContent = {
                Text(text = stringResource(Res.string.posts))
            },
            supportingContent = {
                Text(
                    text = when (postCount) {
                        0 -> stringResource(Res.string.no_posts_yet)
                        1 -> stringResource(Res.string.one_post)
                        else -> stringResource(Res.string.n_posts, postCount)
                    }
                )
            }
        )
    }
}

/**
 * The row that opens the group's inbox, with how much is unread; or, where this device holds no
 * key yet, the way to set one up or the ceremony making it. docs/group-inbox.md.
 */
@Composable
private fun GroupInboxRow(
    inbox: InboxRowSummary,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick
    ) {
        ListItem(
            leadingContent = {
                Icon(Icons.Default.Mail, contentDescription = Decorative)
            },
            trailingContent = {
                Icon(Icons.Default.ChevronRight, contentDescription = Decorative)
            },
            headlineContent = {
                Text(text = stringResource(if (inbox.holdsKey || inbox.ceremonyRunning) Res.string.inbox else Res.string.set_up_an_inbox))
            },
            supportingContent = {
                Text(
                    text = when {
                        inbox.holdsKey -> when (inbox.unread) {
                            0 -> stringResource(Res.string.no_new_messages)
                            1 -> stringResource(Res.string.one_new_message)
                            else -> stringResource(Res.string.n_new_messages, inbox.unread)
                        }
                        inbox.ceremonyRunning -> stringResource(Res.string.the_admins_are_making_the_inbox_key)
                        else -> stringResource(Res.string.let_anyone_on_nostr_write_to_the_group_privately)
                    }
                )
            }
        )
    }
}

/** The row that opens a group's confederations: how many proposals name it. docs/confederation.md. */
/** A formed confederation this group is a member of. docs/confederation-profile.md, D1. */
@Composable
private fun MemberConfederationRow(
    name: String,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick
    ) {
        ListItem(
            leadingContent = { Icon(Icons.Default.Hub, contentDescription = Decorative) },
            trailingContent = { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) },
            headlineContent = { Text(text = stringResource(Res.string.member_of_confederation, name), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
    }
}

@Composable
private fun ConfederationsRow(
    proposalCount: Int,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick
    ) {
        ListItem(
            leadingContent = {
                Icon(Icons.Default.Hub, contentDescription = Decorative)
            },
            trailingContent = {
                Icon(Icons.Default.ChevronRight, contentDescription = Decorative)
            },
            headlineContent = {
                Text(text = stringResource(Res.string.confederations))
            },
            supportingContent = {
                Text(
                    text = when (proposalCount) {
                        0 -> stringResource(Res.string.no_confederations_yet)
                        1 -> stringResource(Res.string.one_confederation_proposal)
                        else -> stringResource(Res.string.n_confederation_proposals, proposalCount)
                    }
                )
            }
        )
    }
}

/** A group's direct messages, on its screen (docs/group-threshold-ecdh.md, Phases 6 and 8). */
@Composable
private fun GroupDmRowCard(
    row: GroupDmRow,
    onClick: () -> Unit,
) {
    val headline = when (row) {
        GroupDmRow.OpenMessages -> stringResource(Res.string.open_the_groups_messages)
        is GroupDmRow.Messages -> stringResource(Res.string.group_messages)
        GroupDmRow.ReceivesMessages -> stringResource(Res.string.this_group_receives_direct_messages)
    }
    val supporting = when (row) {
        GroupDmRow.OpenMessages -> stringResource(Res.string.nobody_can_write_to_the_group_yet)
        is GroupDmRow.Messages ->
            if (row.unread == 0) stringResource(Res.string.nothing_unread) else stringResource(Res.string.n_unread, row.unread)
        GroupDmRow.ReceivesMessages -> stringResource(Res.string.only_its_admins_read_them)
    }
    val content: @Composable () -> Unit = {
        ListItem(
            leadingContent = { Icon(Icons.Default.Mail, contentDescription = Decorative) },
            trailingContent = if (row == GroupDmRow.ReceivesMessages) null else {
                { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) }
            },
            headlineContent = { Text(text = headline) },
            supportingContent = { Text(text = supporting) },
        )
    }
    if (row == GroupDmRow.ReceivesMessages) {
        Card(modifier = Modifier.fillMaxWidth()) { content() }
    } else {
        Card(modifier = Modifier.fillMaxWidth(), onClick = onClick) { content() }
    }
}

/**
 * The groups a NIP-17 room's members have made in it, each with where it stands.
 *
 * The same people share one NIP-17 room however many groups they make, so the room
 * is not the group: each group is a ceremony held here and, once it has a key, a
 * room of its own. This used to be one admin-room card, which showed the newest
 * group and hid the rest (docs/nip17-multiple-ceremonies.md, Phase 5).
 */
@Composable
internal fun GroupsMadeHere(
    groups: List<GroupMadeHere>,
    onOpen: (GroupMadeHere) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)
    ) {
        Text(
            text = stringResource(Res.string.groups),
            style = MaterialTheme.typography.labelMedium
        )

        if (groups.isEmpty()) {
            EmptyState(
                message = stringResource(Res.string.no_groups_have_been_made_in_this_conversation_yet),
                icon = Icons.Default.AdminPanelSettings,
            )
        }

        val unnamed = stringResource(Res.string.an_unnamed_group)
        groups.forEach { group ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                onClick = { onOpen(group) }
            ) {
                ListItem(
                    leadingContent = {
                        // The status is said beside it, so the icon only echoes it.
                        Icon(
                            imageVector = when (group.status) {
                                is GroupMadeHere.Status.Ready -> Icons.Default.AdminPanelSettings
                                else -> Icons.Default.Key
                            },
                            contentDescription = Decorative
                        )
                    },
                    trailingContent = {
                        Icon(Icons.Default.ChevronRight, contentDescription = Decorative)
                    },
                    headlineContent = {
                        Text(text = group.name?.takeIf { it.isNotBlank() }?.let(MarmotGroupName::display) ?: unnamed)
                    },
                    supportingContent = {
                        Text(
                            text = when (group.status) {
                                GroupMadeHere.Status.KeyCeremonyRunning ->
                                    stringResource(Res.string.key_ceremony_in_progress)
                                GroupMadeHere.Status.WaitingForRoom ->
                                    stringResource(Res.string.waiting_for_its_room)
                                is GroupMadeHere.Status.Ready ->
                                    stringResource(Res.string.every_member_of_this_group_administers_it_there)
                            }
                        )
                    }
                )
            }
        }
    }
}
