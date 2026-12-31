package mobi.giza.compose.ui.composable

import mobi.giza.compose.ui.platform.appName
import mobi.giza.compose.ui.composable.widgets.rendering.RenderChatRoomTitleText
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.HourglassBottom
import mobi.giza.compose.resources.notes_to_self_empty
import mobi.giza.compose.resources.notes_to_self_storage_supporting
import mobi.giza.compose.resources.notes_to_self_storage
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Unsubscribe
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Instant
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.inComparableGroups
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.managers.AccountDevicesActivationResult
import mobi.giza.compose.managers.MarmotGroupCreation
import mobi.giza.compose.managers.MarmotGroupName
import mobi.giza.compose.managers.SubgroupManager
import mobi.giza.compose.managers.roomRelays
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.GroupMadeHere
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.a_subgroup
import mobi.giza.compose.resources.abandon_rotation
import mobi.giza.compose.resources.abandon_rotation_body
import mobi.giza.compose.resources.abandon_rotation_question
import mobi.giza.compose.resources.add_subgroup
import mobi.giza.compose.resources.admin
import mobi.giza.compose.resources.admin_change_requested
import mobi.giza.compose.resources.admin_offer_sent
import mobi.giza.compose.resources.agreed_on
import mobi.giza.compose.resources.an_unnamed_group
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.certified_not_yet_created
import mobi.giza.compose.resources.change_proposed
import mobi.giza.compose.resources.confederations
import mobi.giza.compose.resources.copied_the_signed_event
import mobi.giza.compose.resources.copy_the_signed_event
import mobi.giza.compose.resources.couldn_t_leave_the_group
import mobi.giza.compose.resources.created_you_are_not_a_member
import mobi.giza.compose.resources.delete_group
import mobi.giza.compose.resources.delete_group_confirm_title
import mobi.giza.compose.resources.delete_group_explainer
import mobi.giza.compose.resources.derivation_path
import mobi.giza.compose.resources.direct_message_detail
import mobi.giza.compose.resources.direct_message_functionality_will_be_here
import mobi.giza.compose.resources.disappearing_messages
import mobi.giza.compose.resources.disappearing_messages_room_supporting
import mobi.giza.compose.resources.allow_peer_to_peer_files
import mobi.giza.compose.resources.allow_peer_to_peer_files_supporting
import mobi.giza.compose.resources.allow_peer_to_peer_files_supporting_signed
import mobi.giza.compose.resources.peer_to_peer_files_changed
import androidx.compose.material.icons.filled.Cloud
import mobi.giza.compose.nostr.media.BlossomServerCheck
import mobi.giza.compose.ui.composable.widgets.chat.FileServerDialog
import mobi.giza.compose.resources.file_server
import mobi.giza.compose.resources.file_server_none
import mobi.giza.compose.resources.file_server_saved
import mobi.giza.compose.resources.disband_group
import mobi.giza.compose.resources.disband_group_confirm_title
import mobi.giza.compose.resources.disband_group_explainer
import mobi.giza.compose.resources.event_s_still_unreadable
import mobi.giza.compose.resources.every_member_of_this_group_administers_it_there
import mobi.giza.compose.resources.founding_members_have_no_key_package
import mobi.giza.compose.resources.founding_members_invited
import mobi.giza.compose.resources.frost_governed_badge
import mobi.giza.compose.resources.read_only_signing_device_badge
import mobi.giza.compose.resources.read_only_signing_device_body
import mobi.giza.compose.resources.read_only_signing_device_title
import mobi.giza.compose.resources.group_disbanded
import mobi.giza.compose.resources.group_messages
import mobi.giza.compose.resources.groups
import mobi.giza.compose.resources.hermes_agents
import mobi.giza.compose.resources.hermes_agents_room_supporting
import mobi.giza.compose.resources.holds_a_share
import mobi.giza.compose.resources.inbox
import mobi.giza.compose.resources.invite_new_member
import mobi.giza.compose.resources.invite_them
import mobi.giza.compose.resources.key_ceremony
import mobi.giza.compose.resources.key_ceremony_in_progress
import mobi.giza.compose.resources.leave_group
import mobi.giza.compose.resources.leave_group_confirm_title
import mobi.giza.compose.resources.leave_group_explainer
import mobi.giza.compose.resources.let_anyone_on_nostr_write_to_the_group_privately
import mobi.giza.compose.resources.member_of_confederation
import mobi.giza.compose.resources.member_removal_requested
import mobi.giza.compose.resources.member_inbox_unknown
import mobi.giza.compose.resources.members_count
import mobi.giza.compose.resources.multi_device_enable_action
import mobi.giza.compose.resources.multi_device_enable_confirm_body
import mobi.giza.compose.resources.multi_device_enable_confirm_body_governed
import mobi.giza.compose.resources.multi_device_enable_confirm_title
import mobi.giza.compose.resources.multi_device_enable_failed
import mobi.giza.compose.resources.multi_device_enabled_snackbar
import mobi.giza.compose.resources.multi_device_propose_action
import mobi.giza.compose.resources.multi_device_proposed_snackbar
import mobi.giza.compose.resources.multi_device_support
import mobi.giza.compose.resources.multi_device_support_active
import mobi.giza.compose.resources.multi_device_support_device_limit
import mobi.giza.compose.resources.multi_device_support_eligible
import mobi.giza.compose.resources.multi_device_support_eligible_governed
import mobi.giza.compose.resources.multi_device_support_legacy
import mobi.giza.compose.resources.multi_device_support_members_not_ready
import mobi.giza.compose.resources.multi_device_support_not_admin
import mobi.giza.compose.resources.mute_notifications
import mobi.giza.compose.resources.mute_notifications_supporting
import mobi.giza.compose.resources.n_confederation_proposals
import mobi.giza.compose.resources.n_new_messages
import mobi.giza.compose.resources.n_posts
import mobi.giza.compose.resources.n_unread
import mobi.giza.compose.resources.new_group_with_these_members
import mobi.giza.compose.resources.no_confederations_yet
import mobi.giza.compose.resources.no_groups_have_been_made_in_this_conversation_yet
import mobi.giza.compose.resources.no_name_on_this_profile
import mobi.giza.compose.resources.no_new_messages
import mobi.giza.compose.resources.no_posts_yet
import mobi.giza.compose.resources.no_subgroups_have_been_made_by_this_group
import mobi.giza.compose.resources.nobody_can_write_to_the_group_yet
import mobi.giza.compose.resources.nostr_profile
import mobi.giza.compose.resources.not_described_yet
import mobi.giza.compose.resources.not_every_founding_member_was_invited
import mobi.giza.compose.resources.not_now
import mobi.giza.compose.resources.nothing_unread
import mobi.giza.compose.resources.one_confederation_proposal
import mobi.giza.compose.resources.one_new_message
import mobi.giza.compose.resources.one_post
import mobi.giza.compose.resources.only_its_admins_read_them
import mobi.giza.compose.resources.open_the_groups_messages
import mobi.giza.compose.resources.parent_group
import mobi.giza.compose.resources.posts
import mobi.giza.compose.resources.relays
import mobi.giza.compose.resources.n_of_m_relay_lists_agreed
import mobi.giza.compose.resources.promotion_accepted
import mobi.giza.compose.resources.proposals
import mobi.giza.compose.resources.propose_event
import mobi.giza.compose.resources.recovered_of_event_s
import mobi.giza.compose.resources.recovered_of_still_unreadable
import mobi.giza.compose.resources.reindex_events
import mobi.giza.compose.resources.resync_events
import mobi.giza.compose.resources.new_event_s_from_the_relays
import mobi.giza.compose.resources.nothing_new_on_the_relays
import mobi.giza.compose.resources.new_event_s_so_far_still_checking
import mobi.giza.compose.resources.nothing_new_yet_still_checking
import mobi.giza.compose.resources.rotate_shares
import mobi.giza.compose.resources.rotate_shares_without_body
import mobi.giza.compose.resources.rotate_shares_without_title
import mobi.giza.compose.resources.rotation_cannot_start
import mobi.giza.compose.resources.rotation_ended
import mobi.giza.compose.resources.rotation_held_after_removal
import mobi.giza.compose.resources.run_by_alone
import mobi.giza.compose.resources.run_by_members
import mobi.giza.compose.resources.s_took_part_in_the_key_ceremony_but_were_not_invited
import mobi.giza.compose.resources.section_danger_zone
import mobi.giza.compose.resources.section_governance
import mobi.giza.compose.resources.section_needs_attention
import mobi.giza.compose.resources.section_preferences
import mobi.giza.compose.resources.section_public_presence
import mobi.giza.compose.resources.set_up_an_inbox
import mobi.giza.compose.resources.share_being_rotated_away
import mobi.giza.compose.resources.share_generation
import mobi.giza.compose.resources.share_rotation_requested
import mobi.giza.compose.resources.share_standing_retired
import mobi.giza.compose.resources.share_standing_stale
import mobi.giza.compose.resources.shared_key
import mobi.giza.compose.resources.shares
import mobi.giza.compose.resources.stored_secrets
import mobi.giza.compose.resources.shares_action_sent
import mobi.giza.compose.resources.shares_summary_action_needed
import mobi.giza.compose.resources.shares_summary_live
import mobi.giza.compose.resources.shares_summary_rotating
import mobi.giza.compose.resources.signing_key
import mobi.giza.compose.resources.step_down_requested
import mobi.giza.compose.resources.stepping_down_to_leave
import mobi.giza.compose.resources.subgroups
import mobi.giza.compose.resources.subgroups_of_this_group_need_a_wallet
import mobi.giza.compose.resources.the_admins_are_making_the_inbox_key
import mobi.giza.compose.resources.the_key_this_room_signs_as
import mobi.giza.compose.resources.the_signed_event
import mobi.giza.compose.resources.this_device_does_not_hold_the_event
import mobi.giza.compose.resources.this_group_receives_direct_messages
import mobi.giza.compose.resources.this_room_signs_as
import mobi.giza.compose.resources.view_profile
import mobi.giza.compose.resources.waiting_for_its_room
import mobi.giza.compose.resources.what_the_group_signed
import mobi.giza.compose.ui.composable.navigation.routes.ChatRoomDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationRoute
import mobi.giza.compose.ui.composable.navigation.routes.ConfederationsRoute
import mobi.giza.compose.ui.composable.navigation.routes.CreateSharedKeyRoute
import mobi.giza.compose.ui.composable.navigation.routes.DisappearingMessagesRoute
import mobi.giza.compose.ui.composable.navigation.routes.DkgRitualRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupDmListRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupDmSetupRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupInboxSettingsRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupNostrProfileRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupPostsRoute
import mobi.giza.compose.ui.extension.LocalHostRoomDetailRows
import mobi.giza.compose.ui.composable.navigation.routes.GroupRelaysRoute
import mobi.giza.compose.nostr.GroupRelaySet
import mobi.giza.compose.ui.composable.navigation.routes.GroupSharesRoute
import mobi.giza.compose.ui.composable.navigation.routes.GroupSecretsRoute
import mobi.giza.compose.ui.composable.navigation.routes.HermesProfilesRoute
import mobi.giza.compose.ui.composable.navigation.routes.MemberActionUnavailableRoute
import mobi.giza.compose.ui.composable.navigation.routes.NostrEventDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProfilePreviewRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposeGroupEventRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.SearchMemberToAddToChatRoomRoute
import mobi.giza.compose.ui.composable.navigation.routes.SelectSubgroupAdminsRoute
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.LocalCanSign
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.composable.widgets.QrCodeScannerSheet
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.view.state.MultiDeviceRoomStatus
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.composable.widgets.dialogs.NostrConnectApprovalDialog
import mobi.giza.compose.ui.composable.widgets.dialogs.PasteNostrConnectDialog
import mobi.giza.compose.ui.composable.widgets.isQrCodeScannerAvailable
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.Breakpoint
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.bunker.GroupBunkerManager
import mobi.giza.compose.bunker.GroupBunkerNostrConnectUri
import mobi.giza.compose.resources.group_bunker_connect_success
import mobi.giza.compose.resources.group_bunker_connected_apps
import mobi.giza.compose.resources.group_bunker_copy_uri
import mobi.giza.compose.resources.group_bunker_description
import mobi.giza.compose.resources.group_bunker_paste_connect
import mobi.giza.compose.resources.group_bunker_paste_invalid
import mobi.giza.compose.resources.group_bunker_revoke_app
import mobi.giza.compose.resources.group_bunker_scan_qr
import mobi.giza.compose.resources.group_bunker_start
import mobi.giza.compose.resources.group_bunker_stop
import mobi.giza.compose.resources.group_bunker_title
import mobi.giza.compose.resources.group_bunker_unnamed_app
import mobi.giza.compose.resources.group_bunker_uri_copied
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.breakpoint
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ChatRoomDetailViewModel
import mobi.giza.compose.repository.model.AdminLeave
import mobi.giza.compose.ui.view.state.ChatRoomDetailUIState
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.repository.model.GroupDmRow
import mobi.giza.compose.repository.model.MemberAction
import org.jetbrains.compose.resources.stringResource

private enum class DangerAction {
    LEAVE,
    DISBAND,
    DELETE,
}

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

    val identityCanSign = LocalCanSign.current
    val notify = rememberNotifier(rememberCoroutineScope())
    val removalRequested = stringResource(Res.string.member_removal_requested)
    val couldNotLeave = stringResource(Res.string.couldn_t_leave_the_group)
    val adminChangeRequested = stringResource(Res.string.admin_change_requested)
    val steppingDownToLeave = stringResource(Res.string.stepping_down_to_leave)
    val changeProposed = stringResource(Res.string.change_proposed)
    val peerToPeerFilesChanged = stringResource(Res.string.peer_to_peer_files_changed)
    val stepDownRequested = stringResource(Res.string.step_down_requested)
    val adminOfferSent = stringResource(Res.string.admin_offer_sent)
    val promotionAccepted = stringResource(Res.string.promotion_accepted)
    val adminLabel = stringResource(Res.string.admin)
    val viewProfile = stringResource(Res.string.view_profile)
    val shareLabel = stringResource(Res.string.holds_a_share)
    val shareBeingRotatedAwayLabel = stringResource(Res.string.share_being_rotated_away)
    val shareStaleLabel = stringResource(Res.string.share_standing_stale)
    val shareRetiredLabel = stringResource(Res.string.share_standing_retired)
    val rotationRequested = stringResource(Res.string.share_rotation_requested)
    val sharesActionSent = stringResource(Res.string.shares_action_sent)
    val rotationHeldAfterRemoval = stringResource(Res.string.rotation_held_after_removal)
    val foundersInvited = stringResource(Res.string.founding_members_invited)
    val foundersHaveNoKeyPackage = stringResource(Res.string.founding_members_have_no_key_package)
    val multiDeviceEnabledSnackbar = stringResource(Res.string.multi_device_enabled_snackbar)
    val multiDeviceProposedSnackbar = stringResource(Res.string.multi_device_proposed_snackbar)
    val multiDeviceEnableFailed = stringResource(Res.string.multi_device_enable_failed)
    var confirmingMultiDeviceEnable by remember { mutableStateOf<MultiDeviceRoomStatus.EligibleForAdmin?>(null) }

    // "Allow peer-to-peer files": a commit, or in a governed room a proposal for the group's
    // signature, so what is said afterwards is which one it was. docs/p2p-media-webtorrent.md, D6.
    val onPeerToPeerFilesChange: (ChatRoomDetailUIState.Loaded, Boolean) -> Unit = { state, allowed ->
        chatRoomDetailViewModel.setPeerToPeerFiles(state.localChatRoom, allowed) { failure ->
            notify(failure ?: if (state.settingsNeedGroupSignature) changeProposed else peerToPeerFilesChanged)
        }
    }

    chatRoomDetailViewModel.rotationOffer?.let { offer ->
        AlertDialog(
            onDismissRequest = { chatRoomDetailViewModel.dismissRotationOffer() },
            title = { Text(stringResource(Res.string.rotate_shares_without_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(stringResource(Res.string.rotate_shares_without_body))
                    offer.preview?.let { RotationLeftOut(it.copy(forGood = emptyList())) }
                    offer.preview?.refusal?.let {
                        Text(
                            stringResource(Res.string.rotation_cannot_start, it),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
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
                            chatRoomDetailViewModel.abandonRotation(loaded.localChatRoom, sessionId) { failure ->
                                notify(failure ?: sharesActionSent)
                            }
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

    ScreenStateTransition(chatRoomDetailViewModel.chatRoomDetailUIState) { uiState ->
        when (val chatRoomDetailUIState = uiState) {
            is ChatRoomDetailUIState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(MaterialTheme.spacing.space600))
                    Text(text = chatRoomDetailUIState.message)
                }
            }
            is ChatRoomDetailUIState.Loaded -> {
                // A room of one has nothing to govern: no members, no keys, no ceremonies. What is
                // left is how long notes last and where they are kept (docs/notes-to-self.md, D7).
                if (chatRoomDetailUIState.localChatRoom.isNotesToSelf) {
                    NotesToSelfDetail(
                        localChatRoom = chatRoomDetailUIState.localChatRoom,
                        onOpenDisappearing = {
                            onNavigateToRoute.invoke(DisappearingMessagesRoute(activeUserPublicKey, chatRoomId))
                        },
                        onNavigateBack = onNavigateBack,
                    )
                    return@ScreenStateTransition
                }
                var confirmingAdminChange by remember { mutableStateOf<Pair<MemberAction, HexKey>?>(null) }
                var isLeavingAsAdmin by remember { mutableStateOf(false) }
                var pendingDangerAction by remember { mutableStateOf<DangerAction?>(null) }
                var isShowingGroupKeyState by rememberSaveable { mutableStateOf(false) }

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
                        candidates = chatRoomDetailUIState.localChatRoom.accountParticipants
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

                pendingDangerAction?.let { danger ->
                    DangerConfirmationDialog(
                        action = danger,
                        onDismiss = { pendingDangerAction = null },
                        onConfirm = {
                            pendingDangerAction = null
                            when (danger) {
                                DangerAction.LEAVE -> chatRoomDetailViewModel.leaveGroup(
                                    localChatRoom = chatRoomDetailUIState.localChatRoom,
                                    onPopBackToRoute = onPopBackToRoute,
                                    onFailed = { failure -> notify(failure ?: couldNotLeave) },
                                )
                                DangerAction.DISBAND -> chatRoomDetailViewModel.disbandGroup(
                                    localChatRoom = chatRoomDetailUIState.localChatRoom,
                                    onPopBackToRoute = onPopBackToRoute,
                                    onFailed = { failure -> notify(failure ?: "Couldn't disband the group") },
                                )
                                DangerAction.DELETE -> chatRoomDetailViewModel.softDeleteGroup(
                                    localChatRoom = chatRoomDetailUIState.localChatRoom,
                                    onPopBackToRoute = onPopBackToRoute,
                                )
                            }
                        },
                    )
                }

                val isExpanded = MaterialTheme.breakpoint.isAtLeast(Breakpoint.Expanded)
                val isMarmot = chatRoomDetailUIState.localChatRoom.chatRoom.mlsGroupState != null
                val room = chatRoomDetailUIState.localChatRoom.chatRoom
                val actionPending = chatRoomDetailViewModel.isActionPending.value
                confirmingMultiDeviceEnable?.let { eligible ->
                    AlertDialog(
                        onDismissRequest = { confirmingMultiDeviceEnable = null },
                        title = { Text(stringResource(Res.string.multi_device_enable_confirm_title)) },
                        text = {
                            Text(
                                stringResource(
                                    if (eligible.governed) {
                                        Res.string.multi_device_enable_confirm_body_governed
                                    } else {
                                        Res.string.multi_device_enable_confirm_body
                                    }
                                )
                            )
                        },
                        confirmButton = {
                            TextButton(
                                enabled = !actionPending,
                                onClick = {
                                    confirmingMultiDeviceEnable = null
                                    chatRoomDetailViewModel.activateAccountDevices(
                                        localChatRoom = chatRoomDetailUIState.localChatRoom,
                                        onDone = { outcome ->
                                            notify(
                                                when (outcome) {
                                                    AccountDevicesActivationResult.ACTIVATED -> multiDeviceEnabledSnackbar
                                                    AccountDevicesActivationResult.PROPOSED_FOR_QUORUM -> multiDeviceProposedSnackbar
                                                }
                                            )
                                        },
                                        onFailed = { failure -> notify(failure ?: multiDeviceEnableFailed) },
                                    )
                                },
                            ) {
                                Text(
                                    stringResource(
                                        if (eligible.governed) {
                                            Res.string.multi_device_propose_action
                                        } else {
                                            Res.string.multi_device_enable_action
                                        }
                                    )
                                )
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmingMultiDeviceEnable = null }) {
                                Text(stringResource(Res.string.not_now))
                            }
                        },
                    )
                }
                val shareStandingByKey = remember(chatRoomDetailUIState.shares) {
                    chatRoomDetailUIState.shares?.members?.associate { it.publicKey to it.standing }.orEmpty()
                }

                val hasNeedsAttention = chatRoomDetailUIState.uninvitedFounders.isNotEmpty() ||
                    chatRoomDetailUIState.promotionOffer != null ||
                    chatRoomDetailUIState.shares?.running != null ||
                    (chatRoomDetailUIState.shares?.running == null && chatRoomDetailUIState.shares?.lastFailure != null) ||
                    chatRoomDetailUIState.shares?.pending?.isNotEmpty() == true

                val onInviteFounders = {
                    chatRoomDetailViewModel.inviteFounders(chatRoomId) { invite ->
                        notify(
                            when (invite) {
                                is MarmotGroupCreation.FoundingInvite.BlockedOn -> foundersHaveNoKeyPackage
                                is MarmotGroupCreation.FoundingInvite.Failed -> invite.reason
                                else -> foundersInvited
                            }
                        )
                    }
                }
                val onAcceptPromotion: (String) -> Unit = { offerId ->
                    chatRoomDetailViewModel.acceptPromotion(chatRoomDetailUIState.localChatRoom, offerId) { failure ->
                        notify(failure ?: promotionAccepted)
                    }
                }
                val onAbandonPending: (String) -> Unit = { sessionId ->
                    chatRoomDetailViewModel.abandonRotation(chatRoomDetailUIState.localChatRoom, sessionId) { failure ->
                        notify(failure ?: sharesActionSent)
                    }
                }
                val onApprovePending: (mobi.giza.compose.repository.model.SharesSummary.PendingApproval) -> Unit = { approval ->
                    chatRoomDetailViewModel.approveShares(chatRoomDetailUIState.localChatRoom, approval) { failure ->
                        notify(failure ?: sharesActionSent)
                    }
                }

                val onMemberClick: (LocalParticipant) -> Unit = { localParticipant ->
                    onNavigateToRoute.invoke(
                        ProfilePreviewRoute(
                            activeUserPublicKey = activeUserPublicKey,
                            profilePublicKey = localParticipant.participant.participantPublicKey,
                        )
                    )
                }

                val onMemberAction: (HexKey, MemberAction) -> Unit = { memberPublicKey, action ->
                    if (action == MemberAction.REMOVE_FROM_GROUP) {
                        chatRoomDetailViewModel.removeMember(
                            localChatRoom = chatRoomDetailUIState.localChatRoom,
                            memberPublicKey = memberPublicKey,
                        ) { failure, rotationHeld ->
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

                val onLeaveClicked = {
                    when (chatRoomDetailUIState.adminLeave) {
                        AdminLeave.STEP_DOWN_FIRST, AdminLeave.PICK_HEIR -> isLeavingAsAdmin = true
                        else -> pendingDangerAction = DangerAction.LEAVE
                    }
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
                    if (isExpanded) {
                        Row(
                            modifier = Modifier
                                .padding(innerPadding)
                                .fillMaxSize()
                                .wrapContentWidth(Alignment.CenterHorizontally)
                                .widthIn(max = 1280.dp)
                                .padding(horizontal = MaterialTheme.spacing.space300),
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space300),
                        ) {
                            LazyColumn(
                                modifier = Modifier
                                    .weight(1.15f)
                                    .fillMaxHeight()
                                    .testTag("detail-hub-pane"),
                                contentPadding = PaddingValues(vertical = MaterialTheme.spacing.space200),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space150),
                            ) {
                                item(key = "header-status") {
                                    GroupHeaderAndStatus(
                                        uiState = chatRoomDetailUIState,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }

                                if (hasNeedsAttention) {
                                    item(key = "needs-attention") {
                                        NeedsAttentionBlock(
                                            uiState = chatRoomDetailUIState,
                                            actionPending = actionPending,
                                            nameOf = nameOf,
                                            onInviteFounders = onInviteFounders,
                                            onAcceptPromotion = onAcceptPromotion,
                                            onAbandonRunning = { abandoningRotation = it },
                                            onAbandonPending = onAbandonPending,
                                            onApprovePending = onApprovePending,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                hubSections(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                    uiState = chatRoomDetailUIState,
                                    isMarmot = isMarmot,
                                    room = room,
                                    identityCanSign = identityCanSign,
                                    chatRepository = chatRepository,
                                    groupBunkerManager = groupBunkerManager,
                                    reindexState = chatRoomDetailViewModel.reindexState,
                                    onReindex = chatRoomDetailViewModel::reindexMarmotGroupEvents,
                                    resyncState = chatRoomDetailViewModel.resyncState,
                                    onResync = chatRoomDetailViewModel::resyncMarmotGroupEvents,
                                    canEnableMultiDevice = identityCanSign && !actionPending,
                                    onEnableMultiDevice = { confirmingMultiDeviceEnable = it },
                                    onShowSigningKey = { isShowingGroupKeyState = true },
                                    onNavigateToRoute = onNavigateToRoute,
                                    onLeaveClicked = onLeaveClicked,
                                    onDisbandClicked = { pendingDangerAction = DangerAction.DISBAND },
                                    onDeleteClicked = { pendingDangerAction = DangerAction.DELETE },
                                    onPeerToPeerFilesChange = onPeerToPeerFilesChange,
                                )
                            }

                            LazyColumn(
                                modifier = Modifier
                                    .weight(0.85f)
                                    .fillMaxHeight()
                                    .testTag("detail-members-pane"),
                                contentPadding = PaddingValues(vertical = MaterialTheme.spacing.space200),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                            ) {
                                membersSection(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                    uiState = chatRoomDetailUIState,
                                    shareStandingByKey = shareStandingByKey,
                                    adminLabel = adminLabel,
                                    shareLabel = shareLabel,
                                    shareBeingRotatedAwayLabel = shareBeingRotatedAwayLabel,
                                    shareStaleLabel = shareStaleLabel,
                                    shareRetiredLabel = shareRetiredLabel,
                                    viewProfile = viewProfile,
                                    onNavigateToRoute = onNavigateToRoute,
                                    onMemberClick = onMemberClick,
                                    onMemberAction = onMemberAction,
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .padding(innerPadding)
                                .readableContent()
                                .fillMaxSize()
                        ) {
                            LazyColumn(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(horizontal = MaterialTheme.spacing.space250),
                                contentPadding = PaddingValues(vertical = MaterialTheme.spacing.space200),
                                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space150),
                            ) {
                                item(key = "header-status") {
                                    GroupHeaderAndStatus(
                                        uiState = chatRoomDetailUIState,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }

                                if (hasNeedsAttention) {
                                    item(key = "needs-attention") {
                                        NeedsAttentionBlock(
                                            uiState = chatRoomDetailUIState,
                                            actionPending = actionPending,
                                            nameOf = nameOf,
                                            onInviteFounders = onInviteFounders,
                                            onAcceptPromotion = onAcceptPromotion,
                                            onAbandonRunning = { abandoningRotation = it },
                                            onAbandonPending = onAbandonPending,
                                            onApprovePending = onApprovePending,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }

                                hubSections(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                    uiState = chatRoomDetailUIState,
                                    isMarmot = isMarmot,
                                    room = room,
                                    identityCanSign = identityCanSign,
                                    chatRepository = chatRepository,
                                    groupBunkerManager = groupBunkerManager,
                                    reindexState = chatRoomDetailViewModel.reindexState,
                                    onReindex = chatRoomDetailViewModel::reindexMarmotGroupEvents,
                                    resyncState = chatRoomDetailViewModel.resyncState,
                                    onResync = chatRoomDetailViewModel::resyncMarmotGroupEvents,
                                    canEnableMultiDevice = identityCanSign && !actionPending,
                                    onEnableMultiDevice = { confirmingMultiDeviceEnable = it },
                                    onShowSigningKey = { isShowingGroupKeyState = true },
                                    onNavigateToRoute = onNavigateToRoute,
                                    onLeaveClicked = onLeaveClicked,
                                    onDisbandClicked = { pendingDangerAction = DangerAction.DISBAND },
                                    onDeleteClicked = { pendingDangerAction = DangerAction.DELETE },
                                    onPeerToPeerFilesChange = onPeerToPeerFilesChange,
                                    membersBetweenGovernanceAndPreferences = {
                                        membersSection(
                                            activeUserPublicKey = activeUserPublicKey,
                                            chatRoomId = chatRoomId,
                                            relayHint = relayHint,
                                            uiState = chatRoomDetailUIState,
                                            shareStandingByKey = shareStandingByKey,
                                            adminLabel = adminLabel,
                                            shareLabel = shareLabel,
                                            shareBeingRotatedAwayLabel = shareBeingRotatedAwayLabel,
                                            shareStaleLabel = shareStaleLabel,
                                            shareRetiredLabel = shareRetiredLabel,
                                            viewProfile = viewProfile,
                                            onNavigateToRoute = onNavigateToRoute,
                                            onMemberClick = onMemberClick,
                                            onMemberAction = onMemberAction,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    if (isShowingGroupKeyState) {
                        chatRoomDetailUIState.groupKeyState?.let { groupKeyState ->
                            GroupKeyStateSheet(
                                groupKeyState = groupKeyState,
                                signedEvent = chatRoomDetailUIState.signedGroupKeyStateEvent,
                                isReadOnlyDevice = chatRoomDetailUIState.isReadOnlySigningDevice,
                                onDismiss = { isShowingGroupKeyState = false }
                            )
                        }
                    }
                }
            }
            ChatRoomDetailUIState.Loading -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space250),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space250)
                ) {
                    Spacer(modifier = Modifier.weight(1f))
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
                    LoadingDataIndicator(fillScreen = false)
                    Spacer(modifier = Modifier.weight(2f))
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupHeaderAndStatus(
    uiState: ChatRoomDetailUIState.Loaded,
    modifier: Modifier = Modifier,
) {
    val description = uiState.localChatRoom.chatRoom.description?.takeIf { it.isNotBlank() }
    val hasBadges = uiState.governance != null ||
        uiState.shares != null ||
        uiState.isReadOnlySigningDevice ||
        uiState.soleAdminName != null ||
        uiState.isDisbanded
    if (description == null && !hasBadges) return

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
    ) {
        description?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (hasBadges) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
            ) {
                uiState.governance?.let { governance ->
                    if (governance is GovernanceStatus.Governed) {
                        StatusPill(
                            text = stringResource(Res.string.frost_governed_badge, governance.minimumAdmins),
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
                uiState.shares?.let { shares ->
                    StatusPill(
                        text = stringResource(Res.string.share_generation, shares.generation),
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (uiState.isReadOnlySigningDevice) {
                    StatusPill(
                        text = stringResource(Res.string.read_only_signing_device_badge),
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                uiState.soleAdminName?.let { soleAdminName ->
                    StatusPill(
                        text = stringResource(Res.string.run_by_alone, soleAdminName),
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (uiState.isDisbanded) {
                    StatusPill(
                        text = stringResource(Res.string.group_disbanded),
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(
                horizontal = MaterialTheme.spacing.space125,
                vertical = MaterialTheme.spacing.space50,
            ),
        )
    }
}

@Composable
private fun NeedsAttentionBlock(
    uiState: ChatRoomDetailUIState.Loaded,
    actionPending: Boolean,
    nameOf: (HexKey) -> String,
    onInviteFounders: () -> Unit,
    onAcceptPromotion: (String) -> Unit,
    onAbandonRunning: (String) -> Unit,
    onAbandonPending: (String) -> Unit,
    onApprovePending: (mobi.giza.compose.repository.model.SharesSummary.PendingApproval) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
    ) {
        DetailSectionHeader(title = stringResource(Res.string.section_needs_attention))

        if (uiState.uninvitedFounders.isNotEmpty()) {
            FoundingMembersCard(
                title = stringResource(Res.string.not_every_founding_member_was_invited),
                body = stringResource(
                    Res.string.s_took_part_in_the_key_ceremony_but_were_not_invited,
                    uiState.founderNamesFor(uiState.uninvitedFounders),
                ),
                actionLabel = stringResource(Res.string.invite_them),
                isActionPending = actionPending,
                onAction = onInviteFounders,
            )
        }

        uiState.promotionOffer?.let { (offerId, from) ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
            ) {
                PromotionOfferCard(
                    fromName = nameOf(from),
                    onAccept = { onAcceptPromotion(offerId) },
                )
            }
        }

        uiState.shares?.running?.let { running ->
            RotationRunningCard(
                running = running,
                onAbandon = { onAbandonRunning(running.sessionId) },
            )
        }

        if (uiState.shares?.running == null) {
            uiState.shares?.lastFailure?.let { reason ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Text(
                        text = stringResource(Res.string.rotation_ended, reason),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                    )
                }
            }
        }

        uiState.shares?.pending.orEmpty().forEach { approval ->
            PendingShareApprovalCard(
                approval = approval,
                actionPending = actionPending,
                onAbandon = { onAbandonPending(approval.sessionId) },
                onApprove = { onApprovePending(approval) },
            )
        }
    }
}

private fun LazyListScope.hubSections(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    uiState: ChatRoomDetailUIState.Loaded,
    isMarmot: Boolean,
    room: ChatRoom,
    identityCanSign: Boolean,
    chatRepository: ChatRepository,
    groupBunkerManager: GroupBunkerManager?,
    reindexState: ChatRoomDetailViewModel.ReindexState,
    onReindex: () -> Unit,
    resyncState: ChatRoomDetailViewModel.ResyncState,
    onResync: () -> Unit,
    canEnableMultiDevice: Boolean,
    onEnableMultiDevice: (MultiDeviceRoomStatus.EligibleForAdmin) -> Unit,
    onShowSigningKey: () -> Unit,
    onNavigateToRoute: (Route) -> Unit,
    onLeaveClicked: () -> Unit,
    onDisbandClicked: () -> Unit,
    onDeleteClicked: () -> Unit,
    onPeerToPeerFilesChange: (ChatRoomDetailUIState.Loaded, Boolean) -> Unit,
    membersBetweenGovernanceAndPreferences: (LazyListScope.() -> Unit)? = null,
) {
    if (isMarmot) {
        item(key = "section-public-presence") {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                DetailSectionHeader(title = stringResource(Res.string.section_public_presence))
                DetailSectionCard {
                    DetailNavRow(
                        icon = Icons.Default.Badge,
                        headline = stringResource(Res.string.nostr_profile),
                        supporting = uiState.groupNostrProfile?.let { profile ->
                            listOfNotNull(
                                profile.name() ?: stringResource(Res.string.no_name_on_this_profile),
                                profile.nip05()
                            ).joinToString(" · ")
                        } ?: stringResource(Res.string.not_described_yet),
                        onClick = {
                            onNavigateToRoute.invoke(
                                GroupNostrProfileRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                )
                            )
                        },
                    )
                    SectionDivider()
                    // Directly under the profile, because between them they are the
                    // group's account of itself on nostr: who it says it is, and where
                    // it says it can be found.
                    DetailNavRow(
                        icon = Icons.Default.Dns,
                        headline = stringResource(Res.string.relays),
                        // How many of the four lists the group has agreed, counted
                        // against the sets rather than the entries.
                        supporting = stringResource(
                            Res.string.n_of_m_relay_lists_agreed,
                            uiState.groupRelayLists.count { it.isAgreed },
                            GroupRelaySet.entries.size,
                        ),
                        onClick = {
                            onNavigateToRoute.invoke(
                                GroupRelaysRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                )
                            )
                        },
                    )
                    SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.Campaign,
                        headline = stringResource(Res.string.posts),
                        supporting = when (val count = uiState.groupPosts.size) {
                            0 -> stringResource(Res.string.no_posts_yet)
                            1 -> stringResource(Res.string.one_post)
                            else -> stringResource(Res.string.n_posts, count)
                        },
                        onClick = {
                            onNavigateToRoute.invoke(
                                GroupPostsRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                )
                            )
                        },
                    )
                    // A host's own rows, under the posts: more of what the group signs in its own
                    // name for people outside the room -- Curare's curated lists, say.
                    LocalHostRoomDetailRows.current.forEach { row ->
                        SectionDivider()
                        Box(modifier = Modifier.testTag("hostRoomDetailRow:${row.key}")) {
                            DetailNavRow(
                                icon = row.icon,
                                headline = row.headline(),
                                supporting = row.supporting(chatRoomId),
                                onClick = {
                                    onNavigateToRoute.invoke(row.route(activeUserPublicKey, chatRoomId, relayHint))
                                },
                            )
                        }
                    }
                    uiState.inbox?.let { inbox ->
                        SectionDivider()
                        DetailNavRow(
                            icon = Icons.Default.Mail,
                            headline = stringResource(
                                if (inbox.holdsKey || inbox.ceremonyRunning) Res.string.inbox else Res.string.set_up_an_inbox
                            ),
                            supporting = when {
                                inbox.holdsKey -> when (inbox.unread) {
                                    0 -> stringResource(Res.string.no_new_messages)
                                    1 -> stringResource(Res.string.one_new_message)
                                    else -> stringResource(Res.string.n_new_messages, inbox.unread)
                                }
                                inbox.ceremonyRunning -> stringResource(Res.string.the_admins_are_making_the_inbox_key)
                                else -> stringResource(Res.string.let_anyone_on_nostr_write_to_the_group_privately)
                            },
                            onClick = {
                                onNavigateToRoute.invoke(
                                    if (inbox.holdsKey) {
                                        GroupInboxRoute(
                                            activeUserPublicKey = activeUserPublicKey,
                                            chatRoomId = chatRoomId,
                                            relayHint = relayHint,
                                        )
                                    } else {
                                        GroupInboxSettingsRoute(
                                            activeUserPublicKey = activeUserPublicKey,
                                            chatRoomId = chatRoomId,
                                            relayHint = relayHint,
                                        )
                                    }
                                )
                            },
                        )
                    }
                    uiState.groupDmRow?.let { dmRow ->
                        SectionDivider()
                        val headline = when (dmRow) {
                            GroupDmRow.OpenMessages -> stringResource(Res.string.open_the_groups_messages)
                            is GroupDmRow.Messages -> stringResource(Res.string.group_messages)
                            GroupDmRow.ReceivesMessages -> stringResource(Res.string.this_group_receives_direct_messages)
                        }
                        val supporting = when (dmRow) {
                            GroupDmRow.OpenMessages -> stringResource(Res.string.nobody_can_write_to_the_group_yet)
                            is GroupDmRow.Messages ->
                                if (dmRow.unread == 0) stringResource(Res.string.nothing_unread)
                                else stringResource(Res.string.n_unread, dmRow.unread)
                            GroupDmRow.ReceivesMessages -> stringResource(Res.string.only_its_admins_read_them)
                        }
                        DetailNavRow(
                            icon = Icons.Default.Mail,
                            headline = headline,
                            supporting = supporting,
                            onClick = if (dmRow == GroupDmRow.ReceivesMessages) null else {
                                {
                                    onNavigateToRoute.invoke(
                                        if (dmRow is GroupDmRow.Messages) {
                                            GroupDmListRoute(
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
                            },
                        )
                    }
                }
            }
        }

        if (groupBunkerManager != null && identityCanSign) {
            item(key = "group-nip46-bunker") {
                GroupBunkerCard(
                    chatRoomId = chatRoomId,
                    groupName = room.subject?.let(MarmotGroupName::display),
                    groupBunkerManager = groupBunkerManager,
                )
            }
        }
    } else {
        item(key = "groups-made-here") {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                GroupsMadeHere(
                    groups = uiState.groups,
                    onOpen = { group ->
                        onNavigateToRoute.invoke(
                            when (val status = group.status) {
                                is GroupMadeHere.Status.Ready -> ChatRoomDetailRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = status.chatRoomId,
                                    relayHint = relayHint,
                                )
                                else -> DkgRitualRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    dkgSessionId = group.dkgSessionId,
                                )
                            }
                        )
                    }
                )
                FilledTonalButton(
                    onClick = {
                        onNavigateToRoute.invoke(
                            CreateSharedKeyRoute(
                                activeUserPublicKey = activeUserPublicKey,
                                chatRoomId = chatRoomId,
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Key, contentDescription = Decorative)
                    Spacer(modifier = Modifier.width(MaterialTheme.spacing.space125))
                    Text(
                        if (uiState.groups.isEmpty()) {
                            stringResource(Res.string.shared_key)
                        } else {
                            stringResource(Res.string.new_group_with_these_members)
                        }
                    )
                }
            }
        }
    }

    item(key = "section-governance") {
        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
            DetailSectionHeader(title = stringResource(Res.string.section_governance))
            DetailSectionCard {
                var needsDivider = false

                DetailNavRow(
                    icon = Icons.Default.Draw,
                    headline = stringResource(Res.string.proposals),
                    onClick = {
                        onNavigateToRoute.invoke(
                            ProposalListRoute(
                                activeUserPublicKey = activeUserPublicKey,
                                chatRoomId = chatRoomId,
                            )
                        )
                    },
                )
                needsDivider = true

                uiState.groupKeyState?.let { groupKeyState ->
                    if (needsDivider) SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.Key,
                        headline = stringResource(Res.string.signing_key),
                        supporting = groupKeyState.announcedBy.take(16).inComparableGroups(),
                        supportingMonospace = true,
                        onClick = onShowSigningKey,
                    )
                    needsDivider = true
                    if (uiState.isReadOnlySigningDevice) {
                        SectionDivider()
                        ListItem(
                            modifier = Modifier.testTag("read_only_signing_device_notice"),
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = {
                                Icon(
                                    imageVector = Icons.Default.Devices,
                                    contentDescription = Decorative,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            headlineContent = {
                                Text(
                                    text = stringResource(Res.string.read_only_signing_device_title),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = stringResource(Res.string.read_only_signing_device_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                }

                uiState.shares?.let { shares ->
                    if (needsDivider) SectionDivider()
                    val liveCount = shares.members.count { it.standing == ShareStanding.LIVE }
                    val summaryText = buildString {
                        append(stringResource(Res.string.shares_summary_live, shares.generation, liveCount, shares.members.size))
                        when {
                            shares.pending.isNotEmpty() || shares.canAskToBeRepaired -> {
                                append(" · ")
                                append(stringResource(Res.string.shares_summary_action_needed))
                            }
                            shares.running != null -> {
                                append(" · ")
                                append(stringResource(Res.string.shares_summary_rotating))
                            }
                        }
                    }
                    DetailNavRow(
                        icon = Icons.Default.Security,
                        headline = stringResource(Res.string.shares),
                        supporting = summaryText,
                        onClick = {
                            onNavigateToRoute.invoke(
                                GroupSharesRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                    relayHint = relayHint,
                                )
                            )
                        },
                    )
                    needsDivider = true
                }

                // Secrets stored with the group, for the holders of its key
                // (docs/group-stored-secrets.md, Phase 8).
                if (isMarmot && LocalCanSign.current) {
                    if (needsDivider) SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.Lock,
                        headline = stringResource(Res.string.stored_secrets),
                        onClick = {
                            onNavigateToRoute.invoke(
                                GroupSecretsRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                )
                            )
                        },
                    )
                    needsDivider = true
                }

                uiState.parentChatRoomIds.forEach { parentChatRoomId ->
                    if (needsDivider) SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.AccountTree,
                        headline = stringResource(Res.string.parent_group),
                        supporting = parentChatRoomId.take(16).inComparableGroups(),
                        supportingMonospace = true,
                        onClick = {
                            onNavigateToRoute.invoke(
                                ChatRoomDetailRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = parentChatRoomId,
                                    relayHint = relayHint,
                                )
                            )
                        },
                    )
                    needsDivider = true
                }

                if (isMarmot) {
                    uiState.memberConfederations.forEach { (confederationId, name) ->
                        if (needsDivider) SectionDivider()
                        DetailNavRow(
                            icon = Icons.Default.Hub,
                            headline = stringResource(Res.string.member_of_confederation, name),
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
                        needsDivider = true
                    }

                    if (needsDivider) SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.Hub,
                        headline = stringResource(Res.string.confederations),
                        supporting = when (val count = uiState.confederationProposalCount) {
                            0 -> stringResource(Res.string.no_confederations_yet)
                            1 -> stringResource(Res.string.one_confederation_proposal)
                            else -> stringResource(Res.string.n_confederation_proposals, count)
                        },
                        onClick = {
                            onNavigateToRoute.invoke(
                                ConfederationsRoute(
                                    activeUserPublicKey = activeUserPublicKey,
                                    chatRoomId = chatRoomId,
                                )
                            )
                        },
                    )
                    needsDivider = true

                    if (uiState.canProposeAsGroup && identityCanSign) {
                        if (needsDivider) SectionDivider()
                        DetailNavRow(
                            icon = Icons.Default.DataObject,
                            headline = stringResource(Res.string.propose_event),
                            onClick = {
                                onNavigateToRoute.invoke(
                                    ProposeGroupEventRoute(
                                        activeUserPublicKey = activeUserPublicKey,
                                        chatRoomId = chatRoomId,
                                        relayHint = relayHint,
                                    )
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    item(key = "section-subgroups") {
        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
            DetailSectionHeader(
                title = stringResource(Res.string.subgroups),
                trailingAction = if (!uiState.subgroupsNeedAWallet && uiState.canAddSubgroup) {
                    {
                        TextButton(
                            onClick = {
                                onNavigateToRoute.invoke(
                                    SelectSubgroupAdminsRoute(
                                        activeUserPublicKey = activeUserPublicKey,
                                        parentChatRoomId = chatRoomId,
                                        relayHint = relayHint,
                                    )
                                )
                            }
                        ) {
                            Icon(Icons.Default.AccountTree, contentDescription = Decorative, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(MaterialTheme.spacing.space50))
                            Text(stringResource(Res.string.add_subgroup))
                        }
                    }
                } else null,
            )

            if (uiState.subgroups.isEmpty()) {
                Text(
                    text = stringResource(Res.string.no_subgroups_have_been_made_by_this_group),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    uiState.subgroups.forEach { subgroup ->
                        SubgroupCard(
                            subgroup = subgroup,
                            onOpen = {
                                onNavigateToRoute.invoke(
                                    subgroup.room?.let {
                                        ChatRoomDetailRoute(
                                            activeUserPublicKey = activeUserPublicKey,
                                            chatRoomId = it.chatRoom.id,
                                            relayHint = relayHint,
                                        )
                                    } ?: NostrEventDetailRoute(
                                        activeUserPublicKey = activeUserPublicKey,
                                        nostrEventId = subgroup.certificate.id,
                                    )
                                )
                            }
                        )
                    }
                }
            }

            if (uiState.subgroupsNeedAWallet) {
                Text(
                    text = stringResource(Res.string.subgroups_of_this_group_need_a_wallet, appName()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    membersBetweenGovernanceAndPreferences?.invoke(this)

    item(key = "section-preferences") {
        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
            DetailSectionHeader(title = stringResource(Res.string.section_preferences))
            DetailSectionCard {
                val muteScope = rememberCoroutineScope()
                var isMuted by rememberSaveable(room.id) {
                    mutableStateOf(room.notifications == ChatRoom.NOTIFICATIONS_MUTED)
                }
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.minimumInteractiveComponentSize().clickable {
                        val muted = !isMuted
                        isMuted = muted
                        muteScope.launch {
                            chatRepository.setChatRoomNotifications(
                                room.id,
                                if (muted) ChatRoom.NOTIFICATIONS_MUTED else ChatRoom.NOTIFICATIONS_ALL,
                            )
                        }
                    },
                    headlineContent = { Text(stringResource(Res.string.mute_notifications)) },
                    supportingContent = { Text(stringResource(Res.string.mute_notifications_supporting)) },
                    trailingContent = {
                        androidx.compose.material3.Switch(
                            checked = isMuted,
                            onCheckedChange = null,
                        )
                    },
                )

                // This person's own file server for this chat, or peer to peer only (D8), with what
                // peer to peer costs said where it is chosen (D12). docs/p2p-media-webtorrent.md, Phase 8.
                if (room.leftGroupAt == null) {
                    val fileServerScope = rememberCoroutineScope()
                    val fileServerSaved = stringResource(Res.string.file_server_saved)
                    val notifyFileServer = rememberNotifier(fileServerScope)
                    var fileServer by rememberSaveable(room.id) { mutableStateOf(room.blossomServerUrl) }
                    var showFileServer by remember { mutableStateOf(false) }
                    SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.Cloud,
                        headline = stringResource(Res.string.file_server),
                        supporting = fileServer ?: stringResource(Res.string.file_server_none),
                        onClick = {
                            showFileServer = true
                            // The person's own server list, asked for as the picker opens: it
                            // suggests from it as soon as a relay answers.
                            fileServerScope.launch { chatRepository.requestBlossomServerList(room.userPublicKey) }
                        },
                    )
                    if (showFileServer) {
                        val suggestions by remember(room.userPublicKey) {
                            chatRepository.observeBlossomServersOf(room.userPublicKey)
                        }.collectAsState(initial = emptyList())
                        // The hardened client: a typed address is anyone's, loopback and the LAN included.
                        val http = remember { mobi.giza.compose.network.SafeRemoteMediaHttpClient.createBlossomClient() }
                        androidx.compose.runtime.DisposableEffect(http) { onDispose { http.close() } }
                        FileServerDialog(
                            current = fileServer,
                            suggestions = suggestions,
                            check = { address -> BlossomServerCheck.check(address, http) },
                            onSave = { url ->
                                showFileServer = false
                                fileServer = url
                                fileServerScope.launch {
                                    chatRepository.setChatRoomBlossomServer(room.id, url)
                                    notifyFileServer(fileServerSaved)
                                }
                            },
                            onDismiss = { showFileServer = false },
                        )
                    }
                }

                // The group's signed media policy, not this device's preference: every member
                // reads the same answer, and only an admin changes it. docs/p2p-media-webtorrent.md, D6.
                uiState.peerToPeerFiles?.let { allowed ->
                    SectionDivider()
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.minimumInteractiveComponentSize().clickable(enabled = uiState.canGovern) {
                            onPeerToPeerFilesChange(uiState, !allowed)
                        },
                        headlineContent = { Text(stringResource(Res.string.allow_peer_to_peer_files)) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (uiState.settingsNeedGroupSignature) Res.string.allow_peer_to_peer_files_supporting_signed
                                    else Res.string.allow_peer_to_peer_files_supporting
                                )
                            )
                        },
                        trailingContent = {
                            androidx.compose.material3.Switch(
                                checked = allowed,
                                onCheckedChange = null,
                                enabled = uiState.canGovern,
                            )
                        },
                    )
                }

                if (!isMarmot) {
                    SectionDivider()
                    DetailNavRow(
                        icon = Icons.Default.HourglassBottom,
                        headline = stringResource(Res.string.disappearing_messages),
                        supporting = stringResource(Res.string.disappearing_messages_room_supporting),
                        onClick = {
                            onNavigateToRoute.invoke(
                                DisappearingMessagesRoute(activeUserPublicKey, room.id)
                            )
                        },
                    )
                }

                if (isMarmot && LocalCanSign.current) {
                    SectionDivider()
                    val prefillUsers = uiState.localChatRoom.localParticipants
                        .map { it.participant.participantPublicKey }
                        .distinct()
                        .joinToString("\n")
                    val prefillRelays = runCatching { room.toMlsGroup() }
                        .getOrNull()
                        ?.roomRelays()
                        .orEmpty()
                        .joinToString("\n")
                    DetailNavRow(
                        icon = Icons.Default.SmartToy,
                        headline = stringResource(Res.string.hermes_agents),
                        supporting = stringResource(Res.string.hermes_agents_room_supporting),
                        onClick = {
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
                    )
                }

                if (uiState.multiDeviceStatus !is MultiDeviceRoomStatus.NotApplicable) {
                    SectionDivider()
                    MultiDeviceSupportRow(
                        status = uiState.multiDeviceStatus,
                        canAct = canEnableMultiDevice,
                        onEnableClicked = onEnableMultiDevice,
                    )
                }

                if (isMarmot) {
                    SectionDivider()
                    ReindexMarmotGroupEventsRow(
                        reindexState = reindexState,
                        onReindex = onReindex,
                    )
                    // Beside reindex: reindex works on what this device holds, resync on what it
                    // might not -- a backfill interrupted on a relay without NIP-77 leaves a gap
                    // nothing else revisits (see `GroupBackfill`).
                    ResyncMarmotGroupEventsRow(
                        resyncState = resyncState,
                        onResync = onResync,
                    )
                }
            }
        }
    }

    item(key = "section-danger-zone") {
        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
            DetailSectionHeader(title = stringResource(Res.string.section_danger_zone))
            DetailSectionCard {
                val canLeave = room.leftGroupAt == null && !uiState.isDisbanded
                val canDelete = room.leftGroupAt != null

                if (uiState.canGovern) {
                    DetailDangerRow(
                        icon = Icons.Default.Delete,
                        headline = stringResource(Res.string.disband_group),
                        enabled = true,
                        onClick = onDisbandClicked,
                    )
                    SectionDivider()
                }

                DetailDangerRow(
                    icon = Icons.Default.Unsubscribe,
                    headline = stringResource(Res.string.leave_group),
                    enabled = canLeave,
                    onClick = onLeaveClicked,
                )
                SectionDivider()
                DetailDangerRow(
                    icon = Icons.Default.DeleteForever,
                    headline = stringResource(Res.string.delete_group),
                    enabled = canDelete,
                    onClick = onDeleteClicked,
                )
            }
        }
    }
}

private fun LazyListScope.membersSection(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    relayHint: String?,
    uiState: ChatRoomDetailUIState.Loaded,
    shareStandingByKey: Map<HexKey, ShareStanding>,
    adminLabel: String,
    shareLabel: String,
    shareBeingRotatedAwayLabel: String,
    shareStaleLabel: String,
    shareRetiredLabel: String,
    viewProfile: String,
    onNavigateToRoute: (Route) -> Unit,
    onMemberClick: (LocalParticipant) -> Unit,
    onMemberAction: (HexKey, MemberAction) -> Unit,
) {
    val participants = uiState.localChatRoom.accountParticipants
    item(key = "members-header") {
        DetailSectionHeader(
            title = stringResource(Res.string.members_count, participants.size),
            trailingAction = if (uiState.canInvite) {
                {
                    TextButton(
                        onClick = {
                            onNavigateToRoute.invoke(
                                SearchMemberToAddToChatRoomRoute(
                                    chatRoomId = chatRoomId,
                                    activeUserPublicKey = activeUserPublicKey,
                                    relayHint = relayHint,
                                )
                            )
                        }
                    ) {
                        Icon(Icons.Default.PersonAdd, contentDescription = "Invite new member", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(MaterialTheme.spacing.space50))
                        Text(stringResource(Res.string.invite_new_member))
                    }
                }
            } else null,
        )
    }

    items(
        items = participants,
        key = { localParticipant -> "member-${localParticipant.participant.participantPublicKey}" },
    ) { localParticipant ->
        val memberPublicKey = localParticipant.participant.participantPublicKey
        val openProfile = { onMemberClick(localParticipant) }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    onClick(label = viewProfile) { openProfile(); true }
                },
            onClick = openProfile,
        ) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = {
                    ProfileAvatar(
                        publicKey = memberPublicKey,
                        profile = localParticipant.profile,
                    )
                },
                trailingContent = {
                    val options = uiState.memberActions[memberPublicKey].orEmpty()
                    if (options.isNotEmpty()) {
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
                            onAction = { action -> onMemberAction(memberPublicKey, action) },
                        )
                    } else {
                        Icon(
                            Icons.Default.ChevronRight,
                            contentDescription = viewProfile,
                        )
                    }
                },
                headlineContent = {
                    Text(
                        text = localParticipant.profile?.humanReadableNameOrPubkey() ?: memberPublicKey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                supportingContent = {
                    val beingRotatedAway = uiState.shares?.running?.takingAway?.containsKey(memberPublicKey) == true
                    val holdsShare = memberPublicKey in uiState.shareHolders
                    val standing = shareStandingByKey[memberPublicKey]
                    val shareStatus = when {
                        beingRotatedAway && holdsShare -> shareBeingRotatedAwayLabel
                        holdsShare -> shareLabel
                        standing == ShareStanding.STALE -> shareStaleLabel
                        standing == ShareStanding.RETIRED -> shareRetiredLabel
                        else -> null
                    }
                    val roles = listOfNotNull(
                        adminLabel.takeIf { localParticipant.participant.adminAt != null },
                        shareStatus,
                    )
                    Column {
                        if (roles.isNotEmpty()) {
                            Text(
                                text = roles.joinToString(" · "),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        localParticipant.profile?.about?.takeIf { it.isNotBlank() }?.let { about ->
                            Text(
                                text = about,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        // docs/nip17-inbox-routing.md, Phase 6.
                        if (memberPublicKey in uiState.membersWithoutInbox) {
                            Text(
                                text = stringResource(
                                    Res.string.member_inbox_unknown,
                                    localParticipant.profile?.humanReadableNameOrPubkey() ?: memberPublicKey.take(8),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun DangerConfirmationDialog(
    action: DangerAction,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val (title, body, confirmLabel) = when (action) {
        DangerAction.LEAVE -> Triple(
            stringResource(Res.string.leave_group_confirm_title),
            stringResource(Res.string.leave_group_explainer),
            stringResource(Res.string.leave_group),
        )
        DangerAction.DISBAND -> Triple(
            stringResource(Res.string.disband_group_confirm_title),
            stringResource(Res.string.disband_group_explainer),
            stringResource(Res.string.disband_group),
        )
        DangerAction.DELETE -> Triple(
            stringResource(Res.string.delete_group_confirm_title),
            stringResource(Res.string.delete_group_explainer),
            stringResource(Res.string.delete_group),
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

/**
 * The notes room's details: its disappearing setting and the one fact worth knowing about where
 * notes live (docs/notes-to-self.md, D5 and D7). Every group action is absent rather than disabled,
 * because none of them has a meaning in a room of one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotesToSelfDetail(
    localChatRoom: LocalChatRoom,
    onOpenDisappearing: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        topBar = {
            TopAppBar(
                title = { localChatRoom.RenderChatRoomTitleText() },
                navigationIcon = { NavigateBackButton(onNavigateBack) },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .readableContent()
                .padding(vertical = MaterialTheme.spacing.sectionGap),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            DetailSectionCard {
                DetailNavRow(
                    icon = Icons.Default.HourglassBottom,
                    headline = stringResource(Res.string.disappearing_messages),
                    supporting = stringResource(Res.string.disappearing_messages_room_supporting),
                    onClick = onOpenDisappearing,
                )
                SectionDivider()
                DetailNavRow(
                    icon = Icons.Default.Lock,
                    headline = stringResource(Res.string.notes_to_self_storage),
                    supporting = stringResource(Res.string.notes_to_self_storage_supporting),
                    onClick = null,
                )
            }
            Text(
                text = stringResource(Res.string.notes_to_self_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = MaterialTheme.spacing.compactPadding),
            )
        }
    }
}

@Composable
private fun DetailSectionHeader(
    title: String,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.spacing.space50),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        trailingAction?.invoke()
    }
}

@Composable
private fun DetailSectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = MaterialTheme.spacing.containerPadding))
}

@Composable
private fun DetailNavRow(
    icon: ImageVector,
    headline: String,
    supporting: String? = null,
    supportingMonospace: Boolean = false,
    onClick: (() -> Unit)?,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = if (onClick != null) {
            Modifier.minimumInteractiveComponentSize().clickable(onClick = onClick)
        } else {
            Modifier
        },
        leadingContent = {
            Icon(icon, contentDescription = Decorative)
        },
        trailingContent = if (onClick != null) {
            { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) }
        } else null,
        headlineContent = {
            Text(text = headline, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = supporting?.let {
            {
                Text(
                    text = it,
                    fontFamily = if (supportingMonospace) FontFamily.Monospace else null,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}

@Composable
private fun DetailDangerRow(
    icon: ImageVector,
    headline: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    ListItem(
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent,
            headlineColor = contentColor,
            leadingIconColor = contentColor,
        ),
        modifier = if (enabled) {
            Modifier.minimumInteractiveComponentSize().clickable(onClick = onClick)
        } else {
            Modifier
        },
        leadingContent = {
            Icon(icon, contentDescription = Decorative)
        },
        headlineContent = {
            Text(text = headline)
        },
    )
}

@Composable
private fun MultiDeviceSupportRow(
    status: MultiDeviceRoomStatus,
    canAct: Boolean,
    onEnableClicked: (MultiDeviceRoomStatus.EligibleForAdmin) -> Unit,
) {
    val eligible = status as? MultiDeviceRoomStatus.EligibleForAdmin
    val clickable = eligible != null && canAct
    val supporting = when (status) {
        MultiDeviceRoomStatus.NotApplicable -> null
        MultiDeviceRoomStatus.Active -> stringResource(Res.string.multi_device_support_active)
        MultiDeviceRoomStatus.LegacyUnsynchronized -> stringResource(Res.string.multi_device_support_legacy)
        is MultiDeviceRoomStatus.EligibleForAdmin -> if (status.governed) {
            stringResource(Res.string.multi_device_support_eligible_governed)
        } else {
            stringResource(Res.string.multi_device_support_eligible)
        }
        is MultiDeviceRoomStatus.Unavailable -> when (status.reason) {
            MultiDeviceRoomStatus.Unavailable.Reason.NOT_ADMIN ->
                stringResource(Res.string.multi_device_support_not_admin)
            MultiDeviceRoomStatus.Unavailable.Reason.MEMBERS_NOT_READY ->
                stringResource(Res.string.multi_device_support_members_not_ready)
            MultiDeviceRoomStatus.Unavailable.Reason.DEVICE_LIMIT_EXCEEDED ->
                stringResource(Res.string.multi_device_support_device_limit)
        }
    }

    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .testTag(UiTestTags.CHAT_ROOM_MULTI_DEVICE_ROW)
            .let { base ->
                if (clickable && eligible != null) {
                    base.minimumInteractiveComponentSize().clickable { onEnableClicked(eligible) }
                } else {
                    base
                }
            },
        leadingContent = {
            Icon(Icons.Default.Devices, contentDescription = Decorative)
        },
        trailingContent = if (clickable) {
            { Icon(Icons.Default.ChevronRight, contentDescription = Decorative) }
        } else {
            null
        },
        headlineContent = {
            Text(stringResource(Res.string.multi_device_support))
        },
        supportingContent = supporting?.let { text ->
            { Text(text) }
        },
    )
}

@Composable
private fun ReindexMarmotGroupEventsRow(
    reindexState: ChatRoomDetailViewModel.ReindexState,
    onReindex: () -> Unit,
) {
    val running = reindexState is ChatRoomDetailViewModel.ReindexState.Running
    val supporting: Pair<String, Boolean>? = when (reindexState) {
        is ChatRoomDetailViewModel.ReindexState.Done -> {
            val report = reindexState.report
            val beforeJoining = if (report.predatingMembership > 0) {
                " · ${report.predatingMembership} from before you joined"
            } else {
                ""
            }
            val text = when {
                report.isNoOp ->
                    "Nothing to reindex · ${report.stored - report.predatingMembership} event(s) all read$beforeJoining"
                report.recovered > 0 && report.failed > 0 ->
                    stringResource(Res.string.recovered_of_still_unreadable, report.recovered, report.unresolved, report.failed, beforeJoining)
                report.recovered > 0 ->
                    stringResource(Res.string.recovered_of_event_s, report.recovered, report.unresolved, beforeJoining)
                else -> stringResource(Res.string.event_s_still_unreadable, report.failed, beforeJoining)
            }
            text to false
        }
        is ChatRoomDetailViewModel.ReindexState.Failed -> reindexState.message to true
        else -> null
    }

    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = if (!running) {
            Modifier.minimumInteractiveComponentSize().clickable(onClick = onReindex)
        } else {
            Modifier
        },
        leadingContent = {
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Default.Autorenew, contentDescription = "Reindex group events")
            }
        },
        headlineContent = {
            Text(stringResource(Res.string.reindex_events))
        },
        supportingContent = supporting?.let { (text, isError) ->
            {
                Text(
                    text = text,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
private fun ResyncMarmotGroupEventsRow(
    resyncState: ChatRoomDetailViewModel.ResyncState,
    onResync: () -> Unit,
) {
    val running = resyncState is ChatRoomDetailViewModel.ResyncState.Running
    val supporting: Pair<String, Boolean>? = when (resyncState) {
        is ChatRoomDetailViewModel.ResyncState.Done -> when {
            !resyncState.settled && resyncState.fetched > 0 ->
                stringResource(Res.string.new_event_s_so_far_still_checking, resyncState.fetched)
            !resyncState.settled ->
                stringResource(Res.string.nothing_new_yet_still_checking)
            resyncState.fetched > 0 ->
                stringResource(Res.string.new_event_s_from_the_relays, resyncState.fetched)
            else -> stringResource(Res.string.nothing_new_on_the_relays)
        } to false
        is ChatRoomDetailViewModel.ResyncState.Failed -> resyncState.message to true
        else -> null
    }

    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = if (!running) {
            Modifier.minimumInteractiveComponentSize().clickable(onClick = onResync)
        } else {
            Modifier
        },
        leadingContent = {
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                // The headline beside it says what it does.
                Icon(Icons.Default.Sync, contentDescription = Decorative)
            }
        },
        headlineContent = {
            Text(stringResource(Res.string.resync_events))
        },
        supportingContent = supporting?.let { (text, isError) ->
            {
                Text(
                    text = text,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

/**
 * What the group signed to say what this room signs with, and a way to take it
 * somewhere else.
 */
@Composable
private fun GroupKeyStateSheet(
    groupKeyState: GroupKeyState,
    signedEvent: GroupSignedEvent?,
    isReadOnlyDevice: Boolean = false,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismiss = onDismiss) {
        GroupKeyStateSheetContent(
            groupKeyState = groupKeyState,
            signedEvent = signedEvent,
            isReadOnlyDevice = isReadOnlyDevice,
        )
    }
}

/**
 * The sheet's body, apart from the sheet.
 *
 * Split out so it can be rendered and measured on its own -- see
 * `GroupKeyStateSheetLayoutJvmTest`.
 */
@Composable
internal fun GroupKeyStateSheetContent(
    groupKeyState: GroupKeyState,
    signedEvent: GroupSignedEvent?,
    isReadOnlyDevice: Boolean = false,
) {
    val clipboardManager = LocalClipboardManager.current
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

        if (isReadOnlyDevice) {
            Spacer(modifier = Modifier.height(MaterialTheme.spacing.relatedGap))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    text = stringResource(Res.string.read_only_signing_device_body),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(MaterialTheme.spacing.containerPadding),
                )
            }
        }

        Spacer(modifier = Modifier.height(MaterialTheme.spacing.sectionGap))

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

@Composable
private fun SubgroupCard(
    subgroup: SubgroupManager.Subgroup,
    onOpen: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth(), onClick = onOpen) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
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
                Text(
                    text = when {
                        subgroup.isJoined -> stringResource(
                            Res.string.run_by_members,
                            subgroup.adminPublicKeys.size.toString()
                        )
                        subgroup.keyState == null -> stringResource(Res.string.certified_not_yet_created)
                        else -> stringResource(Res.string.created_you_are_not_a_member)
                    }
                )
            }
        )
    }
}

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
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(modifier = Modifier.height(MaterialTheme.spacing.itemGap))
}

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

private fun ChatRoomDetailUIState.Loaded.founderNamesFor(publicKeys: Set<HexKey>): String =
    publicKeys.map { founderNames[it] ?: it }.sorted().joinToString(", ")

/**
 * The groups a NIP-17 room's members have made in it, each with where it stands.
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
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = {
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

@Composable
private fun GroupBunkerCard(
    chatRoomId: String,
    groupName: String?,
    groupBunkerManager: GroupBunkerManager,
) {
    mobi.giza.compose.ui.composable.widgets.RemoteSignerBunkerCard(
        chatRoomId = chatRoomId,
        groupName = groupName,
        groupBunkerManager = groupBunkerManager,
    )
}

@ConformancePreviews
@Composable
private fun ChatRoomMessagingScreenPreview() {
    GizaTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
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
