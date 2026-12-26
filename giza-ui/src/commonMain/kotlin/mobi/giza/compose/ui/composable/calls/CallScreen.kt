package mobi.giza.compose.ui.composable.calls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconButton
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
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mobi.giza.compose.calls.AudioRoute
import mobi.giza.compose.calls.CallState
import mobi.giza.compose.calls.Calls
import mobi.giza.compose.calls.EndReason
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.call_answer
import mobi.giza.compose.resources.call_answered_elsewhere
import mobi.giza.compose.resources.call_busy
import mobi.giza.compose.resources.call_calling
import mobi.giza.compose.resources.call_connecting
import mobi.giza.compose.resources.call_could_not_start
import mobi.giza.compose.resources.call_decline
import mobi.giza.compose.resources.call_declined
import mobi.giza.compose.resources.call_declined_elsewhere
import mobi.giza.compose.resources.call_ended
import mobi.giza.compose.resources.call_hang_up
import mobi.giza.compose.resources.call_incoming
import mobi.giza.compose.resources.call_microphone_needed
import mobi.giza.compose.resources.call_mute
import mobi.giza.compose.resources.call_no_answer
import mobi.giza.compose.resources.call_notice_body
import mobi.giza.compose.resources.call_on_hold
import mobi.giza.compose.resources.call_notice_continue
import mobi.giza.compose.resources.call_notice_title
import mobi.giza.compose.resources.call_speaker
import mobi.giza.compose.resources.call_start
import mobi.giza.compose.resources.call_unreachable
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.platform.callAudioRoutesAvailable
import mobi.giza.compose.ui.platform.rememberLocalNetworkPermission
import mobi.giza.compose.ui.platform.rememberMicrophonePermission
import mobi.giza.compose.ui.theme.readableContent
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Whether the network-address notice was agreed to in this run (docs/p2p-voice-calls.md, D4). The
 * lasting answer is the device's call history: once a call has left its line, the notice is done.
 * This covers the moment between agreeing and that first line being written.
 */
private object CallNotice {
    var seen = false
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
private fun rememberCallGate(calls: Calls): (action: () -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    val microphone = rememberMicrophonePermission()
    val localNetwork = rememberLocalNetworkPermission()
    val notify = rememberNotifier(rememberCoroutineScope())
    val microphoneNeeded = stringResource(Res.string.call_microphone_needed)
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }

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
    return remember(calls) {
        { action ->
            scope.launch {
                if (CallNotice.seen || calls.hasCalledBefore()) proceed(action) else pending = action
            }
        }
    }
}

/** The app bar's call button, for a one-to-one conversation (docs/p2p-voice-calls.md, D6). */
@Composable
fun CallButton(calls: Calls, peer: HexKey) {
    val available by calls.available.collectAsState()
    if (!available) return
    val scope = rememberCoroutineScope()
    val notify = rememberNotifier(scope)
    val couldNotStart = stringResource(Res.string.call_could_not_start)
    val gate = rememberCallGate(calls)
    IconButton(onClick = { gate { scope.launch { if (!calls.startCall(peer)) notify(couldNotStart) } } }) {
        Icon(Icons.Default.Call, contentDescription = stringResource(Res.string.call_start))
    }
}

/**
 * The call, over whatever screen is showing, from the moment it rings or is placed until shortly
 * after it ends (docs/p2p-voice-calls.md, Phase 5).
 */
@Composable
fun CallOverlay(calls: Calls, nameOf: suspend (HexKey) -> String) {
    val state by calls.state.collectAsState()
    val shown = state as? CallState.Active ?: (state as? CallState.Ended)
    AnimatedVisibility(
        visible = shown != null,
        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
        exit = fadeOut(MaterialTheme.motionScheme.defaultEffectsSpec()),
    ) {
        val current = shown ?: return@AnimatedVisibility
        val peer = when (current) {
            is CallState.Active -> current.peer
            is CallState.Ended -> current.peer
            else -> return@AnimatedVisibility
        }
        val name by produceState(initialValue = peer.take(8), peer) { value = nameOf(peer) }
        CallScreen(calls, current, name)
    }
}

@Composable
private fun CallScreen(calls: Calls, state: CallState, name: String) {
    val scope = rememberCoroutineScope()
    val muted by calls.muted.collectAsState()
    val held by calls.held.collectAsState()
    val gate = rememberCallGate(calls)
    var speaker by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Box(modifier = Modifier.fillMaxSize().padding(MaterialTheme.spacing.screenMargin), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.readableContent(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.sectionGap),
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    // Another call took the device (Telecom on Android): this one waits, silent both ways.
                    text = if (held && state is CallState.Connected) stringResource(Res.string.call_on_hold) else statusOf(state),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.emphasisGap)) {
                    when (state) {
                        is CallState.Incoming -> {
                            CallActionButton(Icons.Default.CallEnd, stringResource(Res.string.call_decline), destructive = true) {
                                scope.launch { calls.reject() }
                            }
                            CallActionButton(Icons.Default.Call, stringResource(Res.string.call_answer)) {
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
