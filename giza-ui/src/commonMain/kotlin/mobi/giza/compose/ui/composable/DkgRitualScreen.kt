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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.resources.the_ceremony_has_stalled
import mobi.giza.compose.resources.open_the_room
import mobi.giza.compose.resources.waiting_for_coordinator_multi_device_hint
import mobi.giza.compose.resources.waiting_for_coordinator_to_invite_device
import mobi.giza.compose.resources.waiting_on_s_since_s
import mobi.giza.compose.resources.if_they_have_stopped_answering_any_member_can_abandon
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import mobi.giza.compose.resources.abandon
import mobi.giza.compose.resources.abandon_ceremony
import mobi.giza.compose.resources.abandon_this_key_ceremony_question
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.it_ends_for_everyone_in_it_no_key_is_created
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.extensions.memberName
import mobi.giza.compose.managers.CeremonyLeadership
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.ui.composable.widgets.LoadingDataIndicator
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.ui.composable.navigation.routes.DkgJoinApprovalRoute
import mobi.giza.compose.ui.composable.navigation.routes.FrostSigningRoute
import mobi.giza.compose.ui.composable.navigation.routes.SelectSubgroupAdminsRoute
import mobi.giza.compose.ui.composable.navigation.routes.CreateSharedKeyRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.view.model.DkgRitualViewModel
import mobi.giza.compose.ui.view.state.DkgRitualUIState
import mobi.giza.compose.ui.view.state.KeyStateSigningProgress
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.identity.Identity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.ceremony_handled_on_another_device
import mobi.giza.compose.resources.ceremony_handled_on_device
import mobi.giza.compose.resources.ceremony_handled_on_device_detail
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.create_the_admin_room
import androidx.compose.material.icons.filled.AccountTree
import mobi.giza.compose.resources.create_the_subgroup
import mobi.giza.compose.resources.ask_the_parent_group_to_certify
import mobi.giza.compose.resources.before_the_subgroup_exists_its_parent_signs
import mobi.giza.compose.resources.the_parent_group_is_certifying_this_subgroup
import mobi.giza.compose.resources.the_parent_group_could_not_certify_this_subgroup
import mobi.giza.compose.resources.the_parent_group_has_certified_this_subgroup
import mobi.giza.compose.resources.key
import mobi.giza.compose.resources.members
import mobi.giza.compose.resources.nothing_was_created_and_no_key_exists_it_is
import mobi.giza.compose.resources.review_and_join
import mobi.giza.compose.resources.once_everyone_has_joined_each_member_s_device_commits
import mobi.giza.compose.resources.each_member_s_device_checks_the_combined_result_against
import mobi.giza.compose.resources.shared_key
import mobi.giza.compose.resources.the_ceremony_was_abandoned
import mobi.giza.compose.resources.the_group_has_a_shared_key
import mobi.giza.compose.resources.s_has_a_shared_key
import mobi.giza.compose.resources.the_group_has_agreed_what_the_admin_room
import mobi.giza.compose.resources.the_group_could_not_agree_what_the_admin
import mobi.giza.compose.resources.the_group_is_agreeing_what_the_admin_room
import mobi.giza.compose.resources.agree_the_groups_signing_key
import mobi.giza.compose.resources.before_the_room_exists_the_group_signs
import mobi.giza.compose.resources.collecting_nonces_of
import mobi.giza.compose.resources.collecting_signatures_of
import mobi.giza.compose.resources.finishing_signing_key_agreement
import mobi.giza.compose.resources.view_signing_request
import mobi.giza.compose.resources.waiting_on
import mobi.giza.compose.resources.try_again
import mobi.giza.compose.resources.your_share_of_it_is_on_this_device_only_your
import mobi.giza.compose.resources.of
import mobi.giza.compose.resources.of_members_will_be_needed_to_sign_with_this
import mobi.giza.compose.resources.shared_key_for
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.NavigateBackButton
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.composable.widgets.ScreenStateTransition
import mobi.giza.compose.ui.composable.widgets.buttons.ExtendedFab
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.managers.MarmotGroupName

/**
 * One shared-key ceremony: a ChillDKG ritual, shown as a ladder of rounds so
 * members can see it is moving and who it is waiting on.
 *
 * A DKG needs *everyone* present, which is unusual for a chat feature and the
 * main thing this screen has to communicate — hence a count against every step
 * rather than an indeterminate spinner.
 *
 * It shows a ceremony and never starts one. It used to do both, from the same
 * slot in the bottom bar the approvals use, and a member coming back from
 * approving a subgroup's ceremony found "Start key ceremony" where "Review and
 * join" had been. Starting lives in `CreateSharedKeyScreen` and the subgroup
 * picker, which know what a ceremony is for -- see docs/ceremony-creation.md.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DkgRitualScreen(
    activeUserPublicKey: HexKey,
    chatRoomId: String,
    /** Which of the room's ceremonies to show -- see `DkgRitualRoute.dkgSessionId`. */
    dkgSessionId: String,
    initialDkgRitualUIState: DkgRitualUIState = DkgRitualUIState.Loading,
    activeIdentityStateFlow: StateFlow<Identity?>,
    chatRepository: ChatRepository,
    dkgRepository: DkgRepository,
    onNavigateToRoute: (Route) -> Unit = {},
    onNavigateBack: () -> Unit,
) {
    val dkgRitualViewModel: DkgRitualViewModel = viewModel(
        factory = DkgRitualViewModel.factory(
            chatRoomId = chatRoomId,
            activeUserPublicKey = activeUserPublicKey,
            dkgSessionId = dkgSessionId,
            initialDkgRitualUIState = initialDkgRitualUIState,
            activeIdentityStateFlow = activeIdentityStateFlow,
            chatRepository = chatRepository,
            dkgRepository = dkgRepository
        )
    )

    ScreenStateTransition(dkgRitualViewModel.dkgRitualUIState) { uiState ->
    when (val dkgRitualUIState = uiState) {
            is DkgRitualUIState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space250),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(MaterialTheme.spacing.space600))
                    Text(text = dkgRitualUIState.message, textAlign = TextAlign.Center)
                }
            }
            is DkgRitualUIState.Loaded -> {
                val session = dkgRitualUIState.session
                val participantCount = dkgRitualUIState.participantCount
                var isConfirmingAbandon by remember { mutableStateOf(false) }
                val isActionPending = dkgRitualViewModel.isActionPending.value

                Scaffold(
                    snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    // The ceremony's name, not the room's: a subgroup's
                                    // runs in its parent's room, and "Shared key for
                                    // {Checkers}" over Tapscript's ceremony names the
                                    // one group it is not for.
                                    text = stringResource(
                                        Res.string.shared_key_for,
                                        (session.subject ?: dkgRitualUIState.localChatRoom.chatRoom.subject)
                                            ?.let(MarmotGroupName::display)
                                            ?: "this group"
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            navigationIcon = { NavigateBackButton(onNavigateBack) },
                        )
                    },
                    bottomBar = {
                        // The ceremony is stopped, waiting on this member, and will stay
                        // stopped until they act -- so this outranks everything else the
                        // bar could offer. Joining is the only thing a ceremony asks, so
                        // it is the only thing this can be (docs/automatic-key-ceremony.md).
                        if (dkgRitualUIState.pendingApproval == DkgApprovalStep.HOST_KEY) {
                            BottomAppBar(
                                floatingActionButton = {
                                    ExtendedFab(
                                        label = stringResource(Res.string.review_and_join),
                                        icon = { Icon(Icons.Default.Key, contentDescription = Decorative) },
                                        onClick = {
                                            onNavigateToRoute(
                                                DkgJoinApprovalRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    dkgSessionId = session.id
                                                )
                                            )
                                        }
                                    )
                                },
                                actions = {}
                            )

                            return@Scaffold
                        }

                        // A failed ceremony is tried again from the screen that knows what
                        // it was for, never from here: this screen only shows a ceremony.
                        if (session.stage == DkgRitualStage.FAILED && dkgRitualUIState.ceremonyLeadership.isLeader) {
                            BottomAppBar(
                                floatingActionButton = {
                                    ExtendedFab(
                                        label = stringResource(Res.string.try_again),
                                        icon = { Icon(Icons.Default.Key, contentDescription = Decorative) },
                                        onClick = {
                                            onNavigateToRoute(
                                                retryRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    chatRoomId = chatRoomId,
                                                    session = session,
                                                )
                                            )
                                        }
                                    )
                                },
                                actions = {}
                            )
                        }
                    }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .padding(innerPadding)
                            .readableContent()
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(MaterialTheme.spacing.space125),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
                    ) {
                            // Re-read once a minute, so a screen left open notices the
                            // day go by rather than waiting for a message that, being
                            // stalled, is not coming.
                            val now by produceState(Clock.System.now()) {
                                while (true) {
                                    delay(60_000)
                                    value = Clock.System.now()
                                }
                            }

                            val passiveLeadership = dkgRitualUIState.ceremonyLeadership as? CeremonyLeadership.Passive
                            if (passiveLeadership != null && session.stage != DkgRitualStage.COMPLETE && session.stage != DkgRitualStage.FAILED) {
                                PassiveCeremonyDeviceCard(leaderLabel = passiveLeadership.leaderLabel)
                            }

                            dkgRitualUIState.stalledSince(now)?.let { since ->
                                StalledCeremonyCard(
                                    waitingOn = dkgRitualUIState.waitingOn
                                        .sorted()
                                        .map { it.memberName(dkgRitualUIState.ritualMembers, activeUserPublicKey) },
                                    since = since,
                                    isActionPending = isActionPending,
                                    onAbandon = { isConfirmingAbandon = true },
                                )
                            }

                            RitualProgress(
                                session = session,
                                participantCount = participantCount,
                                activeUserPublicKey = activeUserPublicKey,
                                members = dkgRitualUIState.ritualMembers,
                                hostKeyParticipants = dkgRitualUIState.hostKeyParticipants,
                                round1Participants = dkgRitualUIState.round1Participants,
                                round2Participants = dkgRitualUIState.round2Participants,
                                isActionPending = isActionPending,
                                adminGroupBlockedOn = dkgRitualUIState.adminGroupBlockedOn,
                                keyStateSession = dkgRitualUIState.keyStateSession,
                                keyStateSigningProgress = dkgRitualUIState.keyStateSigningProgress,
                                isKeyStateSigned = dkgRitualUIState.isKeyStateSigned,
                                isRoomCreated = dkgRitualUIState.isRoomCreated,
                                parentChatRoomId = dkgRitualUIState.parentChatRoomId,
                                isCertified = dkgRitualUIState.isCertified,
                                certificateSession = dkgRitualUIState.certificateSession,
                                onProposeBirthCertificate = dkgRitualViewModel::proposeBirthCertificate,
                                onProposeKeyState = dkgRitualViewModel::proposeKeyState,
                                onOpenSigningSession = { signingSession ->
                                    onNavigateToRoute(
                                        FrostSigningRoute(
                                            activeUserPublicKey = activeUserPublicKey,
                                            chatRoomId = signingSession.chatRoomId,
                                            sessionId = signingSession.id,
                                        )
                                    )
                                },
                                onCreateAdminGroup = {
                                    dkgRitualViewModel.createAdminGroup(onNavigateToRoute)
                                }
                            )

                            // Here rather than on the approval screens, where the
                            // consequence can be read against the whole ceremony:
                            // it ends for everyone, not just for this member.
                            if (dkgRitualUIState.canAbandon) {
                                TextButton(
                                    onClick = { isConfirmingAbandon = true },
                                    enabled = !isActionPending,
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Text(stringResource(Res.string.abandon_ceremony))
                                }
                            }
                    }

                    if (isConfirmingAbandon) {
                        AlertDialog(
                            onDismissRequest = { isConfirmingAbandon = false },
                            title = { Text(stringResource(Res.string.abandon_this_key_ceremony_question)) },
                            text = { Text(stringResource(Res.string.it_ends_for_everyone_in_it_no_key_is_created)) },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        isConfirmingAbandon = false
                                        dkgRitualViewModel.abandon()
                                    }
                                ) {
                                    Text(stringResource(Res.string.abandon))
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { isConfirmingAbandon = false }) {
                                    Text(stringResource(Res.string.cancel))
                                }
                            },
                        )
                    }
                }
            }
            DkgRitualUIState.Loading -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space250),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space250)
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = stringResource(Res.string.shared_key),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center
                    )
                    LoadingDataIndicator(fillScreen = false)
                    Spacer(modifier = Modifier.weight(2f))
                }
            }
        }
    }

    LaunchedEffect(true) {
        if (initialDkgRitualUIState == DkgRitualUIState.Loading) {
            dkgRitualViewModel.initiate()
        }
    }
}

/**
 * Where a failed ceremony is tried again: the screen that starts that kind.
 *
 * A group's own goes back to `CreateSharedKeyScreen`, filled in from the one that
 * failed -- its name above all, since the room may hold other groups and its own
 * name is the first one's (docs/nip17-multiple-ceremonies.md). A subgroup's goes back to
 * the picker, filled in from the ceremony that failed, because trying again is a
 * new ceremony over choices the member may want to change -- an admin who never
 * showed up, say.
 */
internal fun retryRoute(activeUserPublicKey: HexKey, chatRoomId: String, session: DkgSession): Route =
    session.parentChatRoomId
        ?.let { parent ->
            SelectSubgroupAdminsRoute(
                activeUserPublicKey = activeUserPublicKey,
                parentChatRoomId = parent,
                retrying = session.id,
            )
        }
        ?: CreateSharedKeyRoute(activeUserPublicKey = activeUserPublicKey, chatRoomId = chatRoomId, retrying = session.id)

/** The ladder, and the members it is climbing. */
/**
 * Says a ceremony has stopped moving, on whom, and that abandoning it is how it
 * ends.
 *
 * Once everyone has joined the rounds run themselves, so a ceremony that sits
 * still is waiting on a device that is not answering -- a member who never
 * joined, or one whose phone has not been opened since. Nothing on this device
 * can make that member answer. What it can do is put the way out beside the
 * name, rather than leave it at the foot of the screen for a member to wonder
 * whether it is too soon to use. The button opens the same confirmation the
 * other one does.
 */
@Composable
private fun PassiveCeremonyDeviceCard(leaderLabel: String?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.containerPadding),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(Icons.Default.Devices, contentDescription = Decorative)
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50)) {
                Text(
                    text = leaderLabel?.takeIf { it.isNotBlank() }?.let {
                        stringResource(Res.string.ceremony_handled_on_device, it)
                    } ?: stringResource(Res.string.ceremony_handled_on_another_device),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(Res.string.ceremony_handled_on_device_detail),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun StalledCeremonyCard(
    waitingOn: List<String>,
    since: Instant,
    isActionPending: Boolean,
    onAbandon: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space200),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.HourglassEmpty, contentDescription = Decorative)
                Text(
                    text = stringResource(Res.string.the_ceremony_has_stalled),
                    style = MaterialTheme.typography.titleSmall
                )
            }

            Text(
                text = stringResource(
                    Res.string.waiting_on_s_since_s,
                    waitingOn.joinToString(", "),
                    since.toFormattedTimeAndDateString()
                ),
                style = MaterialTheme.typography.bodyMedium
            )

            Text(
                text = stringResource(Res.string.if_they_have_stopped_answering_any_member_can_abandon),
                style = MaterialTheme.typography.bodyMedium
            )

            TextButton(
                onClick = onAbandon,
                enabled = !isActionPending,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(Res.string.abandon_ceremony))
            }
        }
    }
}

@Composable
internal fun RitualProgress(
    session: DkgSession,
    participantCount: Int,
    activeUserPublicKey: HexKey,
    members: List<LocalParticipant>,
    hostKeyParticipants: Set<HexKey>,
    round1Participants: Set<HexKey>,
    round2Participants: Set<HexKey>,
    isActionPending: Boolean,
    adminGroupBlockedOn: List<String>,
    keyStateSession: FrostSigningSession?,
    isKeyStateSigned: Boolean,
    isRoomCreated: Boolean,
    parentChatRoomId: String?,
    isCertified: Boolean,
    certificateSession: FrostSigningSession?,
    onProposeBirthCertificate: () -> Unit,
    onProposeKeyState: () -> Unit,
    onCreateAdminGroup: () -> Unit,
    keyStateSigningProgress: KeyStateSigningProgress? = null,
    onOpenSigningSession: (FrostSigningSession) -> Unit = {},
) {
    val stage = session.stage
    val hostKeyCount = hostKeyParticipants.size
    val round1Count = round1Participants.size
    val round2Count = round2Participants.size

    // Above the failure branch so it holds in every state. Any member can open a
    // ceremony and it settles the group's signing quorum for good, so who opened
    // this one is worth saying whether it is running, finished or abandoned.
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = ProfileColor.fromPublicKey(session.coordinatorPublicKey))) {
                append(session.coordinatorPublicKey.memberName(members, activeUserPublicKey))
            }
            append(" started this ceremony.")
        },
        style = MaterialTheme.typography.bodyMedium
    )

    if (stage == DkgRitualStage.FAILED) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer
            )
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space200),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.ErrorOutline, contentDescription = Decorative)
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Text(stringResource(Res.string.the_ceremony_was_abandoned), style = MaterialTheme.typography.titleSmall)
                    session.failureReason?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium)
                    }
                    Text(
                        stringResource(Res.string.nothing_was_created_and_no_key_exists_it_is),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
        return
    }

    Text(
        text = stringResource(Res.string.of_members_will_be_needed_to_sign_with_this, session.threshold, participantCount),
        style = MaterialTheme.typography.bodyMedium
    )

    RitualStep(
        title = "Everyone joins",
        detail = "Each member publishes the key they will take part with.",
        count = hostKeyCount,
        total = participantCount,
        isDone = stage != DkgRitualStage.COLLECTING_HOST_KEYS
    )

    // Said as something each device does rather than something each member is
    // waiting to be asked: nobody is asked after joining, and a rung that read as a
    // task would send the reader looking for a button that is not there.
    RitualStep(
        title = "Round one",
        detail = stringResource(Res.string.once_everyone_has_joined_each_member_s_device_commits),
        count = round1Count,
        total = participantCount,
        isDone = stage == DkgRitualStage.COLLECTING_ROUND_2 || stage == DkgRitualStage.COMPLETE
    )

    RitualStep(
        title = "Round two",
        detail = stringResource(Res.string.each_member_s_device_checks_the_combined_result_against),
        count = round2Count,
        total = participantCount,
        isDone = stage == DkgRitualStage.COMPLETE
    )

    if (stage != DkgRitualStage.COMPLETE) {
        RitualRoster(
            members = members,
            activeUserPublicKey = activeUserPublicKey,
            hostKeyParticipants = hostKeyParticipants,
            round1Participants = round1Participants,
            round2Participants = round2Participants
        )
    }

    if (stage == DkgRitualStage.COMPLETE) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            )
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space200),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.CheckCircle, contentDescription = Decorative)
                    // Named, as the transcript's line is: the same people may have made
                    // more than one group in this room (docs/nip17-multiple-ceremonies.md).
                    Text(
                        text = session.subject
                            ?.let { stringResource(Res.string.s_has_a_shared_key, MarmotGroupName.display(it)) }
                            ?: stringResource(Res.string.the_group_has_a_shared_key),
                        style = MaterialTheme.typography.titleSmall
                    )
                }

                session.thresholdPublicKey?.let { thresholdPublicKey ->
                    val clipboardManager = LocalClipboardManager.current

                    Text(text = stringResource(Res.string.key), style = MaterialTheme.typography.labelMedium)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // In full, and wrapping rather than ellipsised. This is the
                        // group's key: it is what members compare out of band to
                        // check every device ended the ceremony on the same one, and
                        // a truncated key cannot be compared. Monospaced so the
                        // comparison is character by character.
                        Text(
                            text = thresholdPublicKey,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f)
                        )

                        FilledIconButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(thresholdPublicKey))
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "Copy the group's key"
                            )
                        }
                    }
                }

                Text(
                    text = stringResource(Res.string.your_share_of_it_is_on_this_device_only_your),
                    style = MaterialTheme.typography.labelMedium
                )

                // What the group has to settle before there is a room: which
                // ceremony's key the admin room signs with. Signed first and
                // filed as the room is created, so the room's founding fact is
                // never something it has to go and ask about afterwards.
                //
                // Shown to every member, not only the coordinator, because every
                // member has to sign it -- the request itself is a line in this
                // chat, which is where they answer it.
                // A subgroup has one more thing to settle than a group does, and
                // it comes first: the parent's signature over this room's id. The
                // key state carries that certificate, so it cannot be proposed
                // until this rung is done -- which is why the order on screen is
                // the order the steps actually happen in rather than a layout
                // choice.
                if (parentChatRoomId != null) {
                    val certificateFailed = certificateSession?.stage == FrostSigningStage.FAILED

                    when {
                        isCertified -> Row(
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.CheckCircle, contentDescription = Decorative)
                            Text(
                                text = stringResource(Res.string.the_parent_group_has_certified_this_subgroup),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        certificateFailed -> RitualErrorCallout(
                            text = stringResource(Res.string.the_parent_group_could_not_certify_this_subgroup),
                        )

                        certificateSession != null -> Text(
                            text = stringResource(
                                Res.string.the_parent_group_is_certifying_this_subgroup,
                                certificateSession.threshold,
                                certificateSession.participantCount
                            ),
                            style = MaterialTheme.typography.labelMedium
                        )

                        else -> Text(
                            text = stringResource(Res.string.before_the_subgroup_exists_its_parent_signs),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }

                    // Offered to whoever holds a share of the parent's key, which
                    // the coordinator does by construction -- being a parent admin
                    // is how they got here. The other subgroup admins answer it in
                    // the parent's room, where the proposal lands, so there is
                    // nothing for them to press here.
                    if (session.isCoordinator() && !isCertified) {
                        Button(
                            onClick = { onProposeBirthCertificate() },
                            enabled = !isActionPending &&
                                (certificateSession == null || certificateFailed),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (isActionPending) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                            } else {
                                Icon(Icons.Default.AccountTree, contentDescription = Decorative)
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space100))
                                Text(text = stringResource(Res.string.ask_the_parent_group_to_certify))
                            }
                        }
                    }
                }

                val keyStateFailed = keyStateSession?.stage == FrostSigningStage.FAILED
                val keyStateActive = keyStateSession != null && !keyStateFailed && !isKeyStateSigned

                when {
                    isKeyStateSigned -> Row(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = Decorative)
                        Text(
                            text = stringResource(Res.string.the_group_has_agreed_what_the_admin_room),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }

                    keyStateFailed -> RitualErrorCallout(
                        text = stringResource(Res.string.the_group_could_not_agree_what_the_admin),
                    )

                    keyStateSession != null -> Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100)
                    ) {
                        Text(
                            text = stringResource(
                                Res.string.the_group_is_agreeing_what_the_admin_room,
                                keyStateSession.threshold,
                                keyStateSession.participantCount
                            ),
                            style = MaterialTheme.typography.labelMedium
                        )

                        when (keyStateSession.stage) {
                            FrostSigningStage.COLLECTING_NONCES -> {
                                val count = (keyStateSigningProgress?.offeredNonce?.size ?: 0)
                                    .coerceAtMost(keyStateSession.threshold)
                                Text(
                                    text = stringResource(Res.string.collecting_nonces_of, count, keyStateSession.threshold),
                                    style = MaterialTheme.typography.labelMedium
                                )
                                LinearProgressIndicator(
                                    progress = {
                                        if (keyStateSession.threshold == 0) 0f else count.toFloat() / keyStateSession.threshold.toFloat()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            FrostSigningStage.COLLECTING_PARTIAL_SIGNATURES -> {
                                val count = (keyStateSigningProgress?.signed?.size ?: 0)
                                    .coerceAtMost(keyStateSession.threshold)
                                Text(
                                    text = stringResource(Res.string.collecting_signatures_of, count, keyStateSession.threshold),
                                    style = MaterialTheme.typography.labelMedium
                                )
                                LinearProgressIndicator(
                                    progress = {
                                        if (keyStateSession.threshold == 0) 0f else count.toFloat() / keyStateSession.threshold.toFloat()
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            FrostSigningStage.COMPLETE -> {
                                Text(
                                    text = stringResource(Res.string.finishing_signing_key_agreement),
                                    style = MaterialTheme.typography.labelMedium
                                )
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }

                            FrostSigningStage.FAILED -> Unit
                        }

                        if (
                            keyStateSigningProgress != null &&
                            keyStateSigningProgress.waitingOn.isNotEmpty() &&
                            keyStateSession.stage != FrostSigningStage.COMPLETE
                        ) {
                            val pendingNames = keyStateSigningProgress.waitingOn
                                .sorted()
                                .map { it.memberName(members, activeUserPublicKey) }
                            Text(
                                text = stringResource(Res.string.waiting_on, pendingNames.joinToString(", ")),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }

                    else -> Text(
                        text = stringResource(Res.string.before_the_room_exists_the_group_signs),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                // Every member can inspect or answer an active signing-key agreement session
                // directly from the ceremony card instead of seeing a dead disabled button.
                if (!isRoomCreated && keyStateActive && keyStateSession != null) {
                    OutlinedButton(
                        onClick = { onOpenSigningSession(keyStateSession) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Key, contentDescription = Decorative)
                        Spacer(modifier = Modifier.width(MaterialTheme.spacing.space100))
                        Text(text = stringResource(Res.string.view_signing_request))
                    }
                }

                // The coordinator's device makes the room on its own once the group
                // has signed (docs/automatic-key-ceremony.md, Phase 6), so the rung
                // usually ends here: a way in, for anyone the room has reached. The
                // same action as creating it -- an existing room is opened.
                if (isRoomCreated) {
                    Button(
                        onClick = { onCreateAdminGroup() },
                        enabled = !isActionPending,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Groups, contentDescription = Decorative)
                        Spacer(modifier = Modifier.width(MaterialTheme.spacing.space100))
                        Text(text = stringResource(Res.string.open_the_room))
                    }
                }

                if (!session.isCoordinator() && !isRoomCreated && isKeyStateSigned) {
                    val coordinatorName = session.coordinatorPublicKey.memberName(members, activeUserPublicKey)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100)
                    ) {
                        Text(
                            text = stringResource(Res.string.waiting_for_coordinator_to_invite_device, coordinatorName),
                            style = MaterialTheme.typography.labelMedium
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = stringResource(Res.string.waiting_for_coordinator_multi_device_hint, coordinatorName),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                // Offered to whoever ran the ceremony, as the way to retry what the
                // device did not manage on its own. Any member's device could derive
                // the same room id and create it, but one of them has to go first,
                // and the coordinator is the member the group already watched do
                // the work.
                if (session.isCoordinator() && !isRoomCreated) {
                    // Nothing is created until every member's key package is in
                    // hand, so this is the whole reason there is no room yet.
                    if (adminGroupBlockedOn.isNotEmpty()) {
                        RitualErrorCallout(
                            text = "Waiting on ${adminGroupBlockedOn.joinToString(", ")} to " +
                                "open the app, so their device can publish the key it needs " +
                                "to be added.",
                        )
                    }

                    // One button, two steps, in the order they have to happen:
                    // ask the group to agree the key, then make the room. The
                    // second is not offered early, because a room made before
                    // the group agreed would be the old order back again.
                    if (isKeyStateSigned) {
                        Button(
                            onClick = { onCreateAdminGroup() },
                            enabled = !isActionPending,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (isActionPending) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                            } else {
                                Icon(Icons.Default.Groups, contentDescription = Decorative)
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space100))
                                Text(
                                    text = if (parentChatRoomId != null) {
                                        stringResource(Res.string.create_the_subgroup)
                                    } else {
                                        stringResource(Res.string.create_the_admin_room)
                                    }
                                )
                            }
                        }
                    } else if (!keyStateActive) {
                        // Offered again after a failure, and only when no active session
                        // is running: a retry has to be a *new* session, never the same
                        // one resumed, because that session's nonce seeds have already been
                        // published against an aggregate. `propose` mints a fresh one
                        // every time, so tapping this is the safe retry by construction.
                        Button(
                            onClick = { onProposeKeyState() },
                            // A subgroup's key state carries the certificate and
                            // is refused without one, so this stays shut until the
                            // rung above it is done rather than opening a session
                            // that would throw.
                            enabled = !isActionPending &&
                                (keyStateSession == null || keyStateFailed) &&
                                (parentChatRoomId == null || isCertified),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            if (isActionPending) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                            } else {
                                Icon(Icons.Default.Key, contentDescription = Decorative)
                                Spacer(modifier = Modifier.width(MaterialTheme.spacing.space100))
                                Text(text = stringResource(Res.string.agree_the_groups_signing_key))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RitualErrorCallout(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(MaterialTheme.spacing.space125),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.ErrorOutline,
                contentDescription = Decorative,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

/**
 * Every member, and how far each has got.
 *
 * The ladder above says "2 of 3", which is the one thing a stalled ceremony never
 * needs explaining — what it needs is a name. A DKG finishes only once every
 * member's device has taken part, so the group's whole recourse when it stops
 * moving is knowing whose door to knock on.
 */
@Composable
private fun RitualRoster(
    members: List<LocalParticipant>,
    activeUserPublicKey: HexKey,
    hostKeyParticipants: Set<HexKey>,
    round1Participants: Set<HexKey>,
    round2Participants: Set<HexKey>,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space200),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125)
        ) {
            Text(text = stringResource(Res.string.members), style = MaterialTheme.typography.titleSmall)

            members
                .sortedBy { it.participant.participantPublicKey }
                .forEach { member ->
                    val publicKey = member.participant.participantPublicKey

                    // Named by the furthest round they have published, since that is
                    // the only thing this device knows about them for certain.
                    val progress = when (publicKey) {
                        in round2Participants -> "confirmed everyone's part"
                        in round1Participants -> "committed their part"
                        in hostKeyParticipants -> "joined"
                        else -> "not here yet"
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Not decorative: the name beside it says who, and only the
                        // icon says whether they have contributed.
                        Icon(
                            imageVector = if (publicKey in hostKeyParticipants) {
                                Icons.Default.CheckCircle
                            } else {
                                Icons.Default.RadioButtonUnchecked
                            },
                            contentDescription = if (publicKey in hostKeyParticipants) {
                                "Contributed"
                            } else {
                                "Not yet contributed"
                            }
                        )

                        Text(
                            modifier = Modifier.weight(1f),
                            text = publicKey.memberName(members, activeUserPublicKey),
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                            color = ProfileColor.fromPublicKey(publicKey),
                            style = MaterialTheme.typography.bodyMedium
                        )

                        Text(
                            text = progress,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
        }
    }
}

@Composable
private fun RitualStep(
    title: String,
    detail: String,
    count: Int,
    total: Int,
    isDone: Boolean,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space200),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Not decorative: the title says which round, the count says how far
                // along, and only the icon says whether it has finished.
                Icon(
                    imageVector = if (isDone) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (isDone) "Complete" else "In progress"
                )
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(Res.string.of, count, total),
                    style = MaterialTheme.typography.labelLarge
                )
            }

            LinearProgressIndicator(
                progress = { if (total == 0) 0f else count.toFloat() / total.toFloat() },
                modifier = Modifier.fillMaxWidth()
            )

            Text(text = detail, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@ConformancePreviews
@Composable
private fun DkgRitualScreenPreview() {
    GizaTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            DkgRitualScreen(
                activeUserPublicKey = "",
                chatRoomId = "chatRoomId",
                dkgSessionId = "session",
                initialDkgRitualUIState = DkgRitualUIState.Loaded(
                    localChatRoom = LocalChatRoom(
                        chatRoom = ChatRoom(
                            id = "chatRoomId",
                            userPublicKey = "",
                            subject = "Group discussions",
                            description = "See something... say something.",
                            initialGiftWrapPayloadId = null,
                            mlsGroupState = null
                        ),
                    ),
                    session = DkgSession(
                        id = "session",
                        chatRoomId = "chatRoomId",
                        coordinatorPublicKey = "",
                        userPublicKey = "",
                        threshold = 2,
                        participantCount = 3,
                        hostPublicKey = "",
                        round1Random = "",
                        round2AuxRandom = "",
                    ),
                ),
                activeIdentityStateFlow = MutableStateFlow(null),
                chatRepository = ChatRepository.NO_OP_CHAT_REPOSITORY,
                dkgRepository = DkgRepository.NO_OP_DKG_REPOSITORY,
                onNavigateBack = {},
            )
        }
    }
}
