package mobi.giza.compose.ui.composable.calls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mobi.giza.compose.calls.AudioRoute
import mobi.giza.compose.calls.CallOption
import mobi.giza.compose.calls.CallPresenceStore
import mobi.giza.compose.calls.CallState
import mobi.giza.compose.calls.CallTarget
import mobi.giza.compose.calls.CallTargets
import mobi.giza.compose.calls.CallTitle
import mobi.giza.compose.calls.CallTitles
import mobi.giza.compose.calls.Calls
import mobi.giza.compose.calls.EndReason
import mobi.giza.compose.calls.ParticipantState
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.call_add_person
import mobi.giza.compose.resources.call_answer
import mobi.giza.compose.resources.call_answered_elsewhere
import mobi.giza.compose.resources.call_busy
import mobi.giza.compose.resources.call_calling
import mobi.giza.compose.resources.call_connecting
import mobi.giza.compose.resources.call_could_not_add
import mobi.giza.compose.resources.call_could_not_start
import mobi.giza.compose.resources.call_decline
import mobi.giza.compose.resources.call_declined
import mobi.giza.compose.resources.call_declined_elsewhere
import mobi.giza.compose.resources.call_ended
import mobi.giza.compose.resources.call_group_notice_body
import mobi.giza.compose.resources.call_group_notice_title
import mobi.giza.compose.resources.call_hang_up
import mobi.giza.compose.resources.call_in_progress
import mobi.giza.compose.resources.call_in_progress_count
import mobi.giza.compose.resources.call_incoming
import mobi.giza.compose.resources.call_incoming_group
import mobi.giza.compose.resources.call_join
import mobi.giza.compose.resources.call_microphone_needed
import mobi.giza.compose.resources.call_mute
import mobi.giza.compose.resources.call_no_answer
import mobi.giza.compose.resources.call_notice_body
import mobi.giza.compose.resources.call_notice_continue
import mobi.giza.compose.resources.call_notice_title
import mobi.giza.compose.resources.call_on_hold
import mobi.giza.compose.resources.call_others_invited
import mobi.giza.compose.resources.call_participant_busy
import mobi.giza.compose.resources.call_participant_connected
import mobi.giza.compose.resources.call_participant_connecting
import mobi.giza.compose.resources.call_participant_declined
import mobi.giza.compose.resources.call_participant_invited
import mobi.giza.compose.resources.call_participant_left
import mobi.giza.compose.resources.call_participant_no_answer
import mobi.giza.compose.resources.call_participant_ringing
import mobi.giza.compose.resources.call_participant_unreachable
import mobi.giza.compose.resources.call_speaker
import mobi.giza.compose.resources.call_start
import mobi.giza.compose.resources.call_start_group
import mobi.giza.compose.resources.call_unreachable
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.platform.callAudioRoutesAvailable
import mobi.giza.compose.ui.platform.rememberLocalNetworkPermission
import mobi.giza.compose.ui.platform.rememberMicrophonePermission
import mobi.giza.compose.ui.theme.Breakpoint
import mobi.giza.compose.ui.theme.breakpoint
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Whether the network-address notice was agreed to in this run (docs/p2p-voice-calls.md, D4). The
 * lasting answer is the device's call history: once a call has left its line, the notice is done.
 * This covers the moment between agreeing and that first line being written.
 */
private object CallNotice {
    var seen = false

    /** The group notice, agreed to in this run (docs/p2p-group-calls.md, G9); lasting in the settings. */
    var groupSeen = false
}

/**
 * Asks for what a call needs before it starts or is answered -- the notice, before this device's
 * first call, then the microphone -- and runs [action] if all is well.
 *
 * On Android 17 the local network is asked for once the microphone's answer is in, never beside
 * it: Android drops a second permission dialog requested while one is showing. It is advisory --
 * without it a call loses only its candidates on the same network, and goes on over STUN.
 */
@Composable
private fun rememberCallGate(calls: Calls, group: Boolean = false): (action: () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    val microphone = rememberMicrophonePermission()
    val localNetwork = rememberLocalNetworkPermission()
    val notify = rememberNotifier(rememberCoroutineScope())
    val microphoneNeeded = stringResource(Res.string.call_microphone_needed)
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingGroup by remember { mutableStateOf<(() -> Unit)?>(null) }

    val proceed by rememberUpdatedState { action: () -> Unit ->
        microphone.request { granted ->
            if (granted) {
                if (!localNetwork.granted) localNetwork.request()
                action()
            } else {
                notify(microphoneNeeded)
            }
        }
    }

    // Before a group call: everyone in it, not just the person called, sees the address (G9).
    pendingGroup?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingGroup = null },
            title = { Text(stringResource(Res.string.call_group_notice_title)) },
            text = { Text(stringResource(Res.string.call_group_notice_body)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingGroup = null
                    CallNotice.groupSeen = true
                    CallNotice.seen = true
                    scope.launch { calls.seeGroupNotice() }
                    proceed(action)
                }) { Text(stringResource(Res.string.call_notice_continue)) }
            },
            dismissButton = { TextButton(onClick = { pendingGroup = null }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
    pending?.let { action ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(Res.string.call_notice_title)) },
            text = { Text(stringResource(Res.string.call_notice_body)) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    CallNotice.seen = true
                    proceed(action)
                }) { Text(stringResource(Res.string.call_notice_continue)) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
    return remember(calls, group) {
        { action ->
            scope.launch {
                when {
                    group && !(CallNotice.groupSeen || calls.hasSeenGroupNotice()) -> pendingGroup = action
                    group || CallNotice.seen || calls.hasCalledBefore() -> proceed(action)
                    else -> pending = action
                }
            }
        }
    }
}

/**
 * The app bar's call button (docs/p2p-voice-calls.md, D6; docs/p2p-group-calls.md, Phase 5): the
 * other person of a one-to-one conversation, everyone in a group, or -- in a group larger than a
 * call holds -- a picker of who to ring (G3). Nothing where no call is: notes to self, a room left.
 */
@Composable
fun CallButton(calls: Calls, room: LocalChatRoom) {
    val available by calls.available.collectAsState()
    if (!available) return
    val option = remember(room) { CallTargets.optionFor(room) }
    if (option == CallOption.None) return
    val scope = rememberCoroutineScope()
    val notify = rememberNotifier(scope)
    val couldNotStart = stringResource(Res.string.call_could_not_start)
    val group = option !is CallOption.Direct
    val gate = rememberCallGate(calls, group)
    var picking by remember { mutableStateOf(false) }
    val start: (CallTarget) -> Unit = { target -> gate { scope.launch { if (!calls.startCall(target)) notify(couldNotStart) } } }
    IconButton(onClick = {
        when (option) {
            is CallOption.Picker -> picking = true
            else -> CallTargets.targetOf(option)?.let(start)
        }
    }) {
        Icon(Icons.Default.Call, contentDescription = stringResource(if (group) Res.string.call_start_group else Res.string.call_start))
    }
    if (picking && option is CallOption.Picker) {
        val members = remember(room) { membersOf(room, option.members) }
        GroupCallPicker(
            members = members,
            onDismiss = { picking = false },
            onStart = { chosen ->
                picking = false
                start(CallTarget.Group(option.roomId, chosen, option.members))
            },
        )
    }
}

/**
 * A Marmot group's call that is going on without this person (docs/p2p-group-calls.md, Phase 7):
 * who said they are in it, and Join, which offers to each of them. Nothing while a call is under
 * way here, or in a room that is not a Marmot group.
 */
@Composable
fun CallInProgressBanner(calls: Calls, room: LocalChatRoom, modifier: Modifier = Modifier) {
    val available by calls.available.collectAsState()
    val state by calls.state.collectAsState()
    if (!available || room.chatRoom.mlsGroupState == null || state is CallState.Active) return
    val me = room.chatRoom.userPublicKey
    val heard by remember(room.chatRoom.id, me) { CallPresenceStore.shared.ongoing(room.chatRoom.id, me) }.collectAsState(initial = null)
    // A word ages out without anything new arriving, so the banner looks again each minute.
    val minute by produceState(0) {
        while (true) {
            delay(PRESENCE_RECHECK)
            value++
        }
    }
    val ongoing = remember(heard, minute) { heard?.let { CallPresenceStore.shared.ongoingNow(room.chatRoom.id, me) } }
    val members = remember(room) { CallTargets.membersOf(room) } ?: return
    // Only members still in the room count: a word from someone since removed joins nobody (G5).
    val current = ongoing?.let { found -> found.copy(present = found.present.filter { it in members }) }?.takeIf { it.present.isNotEmpty() } ?: return
    val scope = rememberCoroutineScope()
    val notify = rememberNotifier(scope)
    val couldNotJoin = stringResource(Res.string.call_could_not_start)
    val gate = rememberCallGate(calls, group = true)
    Surface(modifier = modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            modifier = Modifier.padding(horizontal = MaterialTheme.spacing.screenMargin, vertical = MaterialTheme.spacing.relatedGap),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Call, contentDescription = Decorative, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(Res.string.call_in_progress), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                Text(
                    stringResource(Res.string.call_in_progress_count, current.present.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            FilledTonalButton(onClick = { gate { scope.launch { if (!calls.joinCall(current, members)) notify(couldNotJoin) } } }) {
                Text(stringResource(Res.string.call_join))
            }
        }
    }
}

/** [keys] with their names as [room] knows them, in the room's order. */
private fun membersOf(room: LocalChatRoom, keys: Set<HexKey>): List<Pair<HexKey, String>> =
    room.accountParticipants
        .filter { it.participant.participantPublicKey.lowercase() in keys }
        .map { it.participant.participantPublicKey.lowercase() to (it.profile?.humanReadableNameOrPubkey() ?: it.participant.participantPublicKey.take(8)) }

/**
 * The call, over whatever screen is showing, from the moment it rings or is placed until shortly
 * after it ends (docs/p2p-voice-calls.md, Phase 5; docs/p2p-group-calls.md, Phase 5). A group
 * call is titled with the group's name ([roomTitle]); [inviteesOf] names who of its room may be
 * rung into it.
 */
@Composable
fun CallOverlay(
    calls: Calls,
    nameOf: suspend (HexKey) -> String,
    roomTitle: suspend (roomId: String) -> String? = { null },
    inviteesOf: suspend (roomId: String) -> List<Pair<HexKey, String>> = { emptyList() },
) {
    val state by calls.state.collectAsState()
    val shown = state as? CallState.Active ?: (state as? CallState.Ended)
    AnimatedVisibility(
        visible = shown != null,
        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
        exit = fadeOut(MaterialTheme.motionScheme.defaultEffectsSpec()),
    ) {
        val current = shown ?: return@AnimatedVisibility
        // The title follows the call, not each change of its participants.
        val titleKey = when (current) {
            is CallState.Active -> listOf(current.callId, current.peer, current::class)
            is CallState.Ended -> listOf(current.callId, current.peer, current::class)
            else -> return@AnimatedVisibility
        }
        val title by produceState(initialValue = CallTitle(((current as? CallState.Active)?.peer ?: (current as CallState.Ended).peer).take(8)), titleKey) {
            value = when (current) {
                is CallState.Active -> CallTitles.of(current, roomTitle, nameOf)
                is CallState.Ended -> {
                    val group = if (current.group) current.roomId?.let { roomTitle(it) } else null
                    CallTitle(group ?: nameOf(current.peer))
                }
                else -> value
            }
        }
        CallScreen(calls, current, title, nameOf, inviteesOf)
    }
}

@Composable
private fun CallScreen(
    calls: Calls,
    state: CallState,
    title: CallTitle,
    nameOf: suspend (HexKey) -> String,
    inviteesOf: suspend (roomId: String) -> List<Pair<HexKey, String>>,
) {
    val scope = rememberCoroutineScope()
    val muted by calls.muted.collectAsState()
    val held by calls.held.collectAsState()
    val group = (state as? CallState.Active)?.group == true
    val gate = rememberCallGate(calls, group)
    var speaker by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Box(modifier = Modifier.fillMaxSize().padding(MaterialTheme.spacing.screenMargin), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.readableContent().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
            ) {
                Text(
                    text = title.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    // Another call took the device (Telecom on Android): this one waits, silent both ways.
                    text = when {
                        held && state is CallState.Connected -> stringResource(Res.string.call_on_hold)
                        state is CallState.Incoming && title.caller != null -> stringResource(Res.string.call_incoming_group, title.caller!!)
                        else -> statusOf(state)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (state is CallState.Active && group) {
                    if (state is CallState.Incoming) {
                        val others = state.participants.count { it.key != state.peer }
                        if (others > 0) {
                            Text(
                                text = stringResource(Res.string.call_others_invited, others),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    } else {
                        Participants(calls, state, nameOf)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.emphasisGap)) {
                    when (state) {
                        is CallState.Incoming -> {
                            CallActionButton(Icons.Default.CallEnd, stringResource(Res.string.call_decline), destructive = true) {
                                scope.launch { calls.reject() }
                            }
                            CallActionButton(Icons.Default.Call, stringResource(if (state.quiet) Res.string.call_join else Res.string.call_answer)) {
                                gate { scope.launch { calls.accept() } }
                            }
                        }
                        is CallState.Active -> {
                            FilledTonalIconToggleButton(
                                checked = muted,
                                onCheckedChange = { calls.setMuted(it) },
                                modifier = Modifier.size(CallButtonSize),
                            ) {
                                Icon(
                                    if (muted) Icons.Default.MicOff else Icons.Default.Mic,
                                    contentDescription = stringResource(Res.string.call_mute),
                                )
                            }
                            if (callAudioRoutesAvailable) {
                                FilledTonalIconToggleButton(
                                    checked = speaker,
                                    onCheckedChange = {
                                        speaker = it
                                        calls.setAudioRoute(if (it) AudioRoute.SPEAKER else AudioRoute.EARPIECE)
                                    },
                                    modifier = Modifier.size(CallButtonSize),
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = stringResource(Res.string.call_speaker))
                                }
                            }
                            if (group && state.roomId != null) {
                                FilledTonalIconButton(onClick = { adding = true }, modifier = Modifier.size(CallButtonSize)) {
                                    Icon(Icons.Default.PersonAdd, contentDescription = stringResource(Res.string.call_add_person))
                                }
                            }
                            CallActionButton(Icons.Default.CallEnd, stringResource(Res.string.call_hang_up), destructive = true) {
                                scope.launch { calls.hangup() }
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }
    val active = state as? CallState.Active
    val roomId = active?.roomId
    if (adding && active != null && roomId != null) {
        val notify = rememberNotifier(scope)
        val couldNotAdd = stringResource(Res.string.call_could_not_add)
        val candidates by produceState(initialValue = emptyList<Pair<HexKey, String>>(), roomId, active.participants) {
            val live = active.participants.filterValues { it.live && it != ParticipantState.INVITED }.keys
            value = inviteesOf(roomId).filter { it.first !in live }
        }
        AddPersonSheet(
            candidates = candidates,
            onDismiss = { adding = false },
            onInvite = { key ->
                adding = false
                scope.launch { if (!calls.invite(key)) notify(couldNotAdd) }
            },
        )
    }
}

/**
 * Everyone in a group call and where each is (G2), with a ring round whoever is speaking, read
 * from the connections four times a second (G7). A list on a phone, a grid from
 * [Breakpoint.Medium] up, by the window's width.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Participants(calls: Calls, state: CallState.Active, nameOf: suspend (HexKey) -> String) {
    var levels by remember { mutableStateOf(emptyMap<HexKey, Double>()) }
    LaunchedEffect(state.callId) {
        while (true) {
            levels = calls.audioLevels()
            delay(LEVEL_INTERVAL)
        }
    }
    val names by produceState(initialValue = emptyMap<HexKey, String>(), state.participants.keys) {
        value = state.participants.keys.associateWith { nameOf(it) }
    }
    val wide = MaterialTheme.breakpoint.isAtLeast(Breakpoint.Medium)
    val tiles: @Composable () -> Unit = {
        state.participants.forEach { (key, where) ->
            ParticipantTile(
                publicKey = key,
                name = names[key] ?: key.take(8),
                where = where,
                speaking = (levels[key] ?: 0.0) > SPEAKING_LEVEL,
                wide = wide,
            )
        }
    }
    if (wide) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) { tiles() }
    } else {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) { tiles() }
    }
}

@Composable
private fun ParticipantTile(publicKey: HexKey, name: String, where: ParticipantState, speaking: Boolean, wide: Boolean) {
    val ring = if (speaking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val avatar: @Composable () -> Unit = {
        Box(
            modifier = Modifier.border(SpeakingRingWidth, ring, CircleShape).padding(SpeakingRingWidth),
        ) { ProfileAvatar(size = ParticipantAvatarSize, publicKey = publicKey, profile = null) }
    }
    val label = stringResource(participantLabelOf(where))
    if (wide) {
        Column(
            modifier = Modifier.width(ParticipantTileWidth),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            avatar()
            Text(name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            avatar()
            Column(modifier = Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun participantLabelOf(where: ParticipantState): StringResource = when (where) {
    ParticipantState.INVITED -> Res.string.call_participant_invited
    ParticipantState.RINGING -> Res.string.call_participant_ringing
    ParticipantState.JOINED, ParticipantState.CONNECTING -> Res.string.call_participant_connecting
    ParticipantState.CONNECTED -> Res.string.call_participant_connected
    ParticipantState.DECLINED -> Res.string.call_participant_declined
    ParticipantState.BUSY -> Res.string.call_participant_busy
    ParticipantState.NO_ANSWER -> Res.string.call_participant_no_answer
    ParticipantState.LEFT -> Res.string.call_participant_left
    ParticipantState.UNREACHABLE -> Res.string.call_participant_unreachable
}

@Composable
private fun CallActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    FilledIconButton(
        onClick = onClick,
        modifier = Modifier.size(CallButtonSize),
        colors = if (destructive) {
            IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            )
        } else {
            IconButtonDefaults.filledIconButtonColors()
        },
    ) {
        Icon(icon, contentDescription = label)
    }
}

@Composable
private fun statusOf(state: CallState): String = when (state) {
    is CallState.Offering -> stringResource(Res.string.call_calling)
    is CallState.Incoming -> stringResource(Res.string.call_incoming)
    is CallState.Connecting -> stringResource(Res.string.call_connecting)
    is CallState.Connected -> elapsedSince(state.connectedAt)
    is CallState.Ended -> stringResource(
        when (state.reason) {
            EndReason.HANGUP, EndReason.PEER_HANGUP -> Res.string.call_ended
            EndReason.REJECTED, EndReason.PEER_REJECTED -> Res.string.call_declined
            EndReason.PEER_BUSY -> Res.string.call_busy
            EndReason.TIMEOUT -> Res.string.call_no_answer
            EndReason.ANSWERED_ELSEWHERE -> Res.string.call_answered_elsewhere
            EndReason.REJECTED_ELSEWHERE -> Res.string.call_declined_elsewhere
            EndReason.CONNECTION_FAILED -> Res.string.call_unreachable
            EndReason.ERROR -> Res.string.call_could_not_start
        },
    )
    CallState.Idle -> ""
}

/** Minutes and seconds since [since] (epoch seconds), ticking once a second. */
@Composable
private fun elapsedSince(since: Long): String {
    var now by remember { mutableLongStateOf(Clock.System.now().epochSeconds) }
    LaunchedEffect(since) {
        while (true) {
            now = Clock.System.now().epochSeconds
            delay(1.seconds)
        }
    }
    val total = (now - since).coerceAtLeast(0)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/** The size of a call's buttons: larger than the 48dp minimum, as a phone's call screen is. */
private val CallButtonSize = 72.dp

private val ParticipantAvatarSize = 48.dp
private val ParticipantTileWidth = 112.dp
private val SpeakingRingWidth = 3.dp

/** How often the speaking ring reads the connections' levels (G7). */
private val LEVEL_INTERVAL = 250.milliseconds

/** How often the in-progress banner looks again at words that may have aged out. */
private val PRESENCE_RECHECK = 60.seconds

/** Above this level (0 to 1) someone counts as speaking. */
private const val SPEAKING_LEVEL = 0.05
