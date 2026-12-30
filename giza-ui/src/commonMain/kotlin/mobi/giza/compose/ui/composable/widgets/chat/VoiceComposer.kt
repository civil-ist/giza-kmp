package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.calls.CallState
import mobi.giza.compose.media.audio.RecordedVoice
import mobi.giza.compose.resources.cannot_record_during_call
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.before_you_send_a_voice_message
import mobi.giza.compose.resources.cancel
import mobi.giza.compose.resources.could_not_send_voice_message
import mobi.giza.compose.resources.delete_voice_message
import mobi.giza.compose.resources.discard
import mobi.giza.compose.resources.discard_voice_message_body
import mobi.giza.compose.resources.discard_voice_message_question
import mobi.giza.compose.resources.hold_to_record_release_to_send
import mobi.giza.compose.resources.keep
import mobi.giza.compose.resources.microphone_not_allowed
import mobi.giza.compose.resources.no_microphone
import mobi.giza.compose.resources.pause_voice_message
import mobi.giza.compose.resources.peer_to_peer_files_ip
import mobi.giza.compose.resources.peer_to_peer_files_offline
import mobi.giza.compose.resources.play_voice_message
import mobi.giza.compose.resources.record_voice_message
import mobi.giza.compose.resources.recording_voice_message
import mobi.giza.compose.resources.send_voice_message
import mobi.giza.compose.resources.slide_to_cancel
import mobi.giza.compose.resources.slide_up_to_lock
import mobi.giza.compose.resources.stop_recording
import mobi.giza.compose.resources.voice_disclosure_continue
import mobi.giza.compose.resources.voice_message_could_not_be_recorded
import mobi.giza.compose.ui.audio.VoicePlayback
import mobi.giza.compose.ui.audio.VoiceRecorder
import mobi.giza.compose.ui.audio.VoiceRecorder.Effect
import mobi.giza.compose.ui.audio.VoiceRecorder.Event
import mobi.giza.compose.ui.audio.VoiceRecorder.State
import mobi.giza.compose.ui.audio.VoiceRecordingSession
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.platform.appName
import mobi.giza.compose.ui.platform.audio.PlatformAudio
import mobi.giza.compose.ui.theme.reducedMotion
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * The composer's voice message: the recording, its draft, and what each gesture does to them.
 * docs/voice-messages.md, D4. [VoiceRecorder.reduce] decides; this carries out its effects.
 */
@Stable
internal class VoiceComposer(
    private val audio: PlatformAudio,
    private val scope: CoroutineScope,
    /** Sends a recording, calling back with null once it is queued or the reason it is not. */
    private val send: (RecordedVoice, (String?) -> Unit) -> Unit,
    /** Whether a file is already going, so a recording waits as a draft rather than being lost. */
    private val isBusy: () -> Boolean,
    private val onProblem: (Problem) -> Unit,
    private val onFeedback: (Effect) -> Unit,
    /** Whether a call is going on, during which nothing is recorded (D4). */
    private val inCall: () -> Boolean = { false },
) {
    sealed interface Problem {
        data object NoMicrophone : Problem
        data object InCall : Problem
        data object NotRecorded : Problem
        class NotSent(val reason: String) : Problem
    }

    var state: State by mutableStateOf(State.Idle)
        private set
    var draft: RecordedVoice? by mutableStateOf(null)
        private set
    var progress: VoiceRecordingSession.Progress by mutableStateOf(VoiceRecordingSession.Progress())
        private set

    /** "Hold to record, release to send", shown for a moment after a tap. */
    var hintShowing: Boolean by mutableStateOf(false)
        private set

    private var session: VoiceRecordingSession? = null
    private var watching: Job? = null
    private var hint: Job? = null

    /**
     * A recording that came back unsent while the composer was busy with another: it becomes the
     * draft as soon as the composer is idle again, rather than being lost. One send is in flight
     * at a time, since a recording waits as a draft while a file is going ([isBusy]).
     */
    private var returned: RecordedVoice? = null

    /** How long what there is to send runs: the recording so far, or the draft. */
    val elapsedMillis: Long get() = draft?.durationMillis ?: progress.elapsedMillis

    fun dispatch(event: Event) {
        val transition = VoiceRecorder.reduce(state, event, elapsedMillis)
        var next = transition.state
        // Sent only once the state is committed: a send that fails at once calls back into a
        // composer that already knows the recording left, and can bring it back as a draft.
        var toSend: RecordedVoice? = null
        when (transition.effect) {
            Effect.None -> Unit
            Effect.Start -> {
                if (inCall()) {
                    onProblem(Problem.InCall)
                    return
                }
                val started = VoiceRecordingSession(audio)
                if (!started.start()) {
                    onProblem(Problem.NoMicrophone)
                    return
                }
                session = started
                progress = VoiceRecordingSession.Progress()
                VoicePlayback.player?.pause()
                watching = scope.launch {
                    started.progress.collect { now ->
                        progress = now
                        // The cap, or a failed encoder: stop where it is (D4).
                        if (now.full || now.failed || now.interrupted) dispatch(Event.Interrupted)
                    }
                }
            }
            Effect.StopAndSend -> {
                val recorded = finishSession()
                when {
                    recorded == null -> onProblem(Problem.NotRecorded)
                    isBusy() -> {
                        draft = recorded
                        next = State.Draft
                    }
                    else -> toSend = recorded
                }
            }
            Effect.StopToDraft -> {
                val recorded = finishSession()
                if (recorded == null) {
                    onProblem(Problem.NotRecorded)
                    next = State.Idle
                } else {
                    draft = recorded
                }
            }
            Effect.StopAndDiscard -> cancelSession()
            Effect.StopAndHint -> {
                cancelSession()
                showHint()
            }
            Effect.SendDraft -> {
                val recorded = draft
                stopDraftPlayback()
                draft = null
                if (recorded != null) {
                    if (isBusy()) {
                        draft = recorded
                        next = State.Draft
                    } else {
                        toSend = recorded
                    }
                }
            }
            Effect.DiscardDraft -> {
                stopDraftPlayback()
                draft = null
            }
        }
        if (transition.effect != Effect.None || next != state) onFeedback(transition.effect)
        state = next
        toSend?.let(::sendOrKeep)
        restoreReturned()
    }

    private fun sendOrKeep(recorded: RecordedVoice) {
        send(recorded) { reason ->
            if (reason != null) {
                // Not sent: it comes back as a draft, to try again or delete; after whatever the
                // composer is doing now, if it is doing anything.
                returned = recorded
                restoreReturned()
                onProblem(Problem.NotSent(reason))
            }
        }
    }

    private fun restoreReturned() {
        val recording = returned ?: return
        if (state != State.Idle || draft != null) return
        returned = null
        draft = recording
        state = State.Draft
    }

    fun showHint() {
        hint?.cancel()
        hintShowing = true
        hint = scope.launch {
            delay(HINT_MILLIS)
            hintShowing = false
        }
    }

    fun playDraft() {
        val recorded = draft ?: return
        val player = VoicePlayback.player ?: return
        val playing = player.state.value
        if (playing.key == VoicePlayback.DRAFT_KEY && playing.playing) player.pause() else player.play(VoicePlayback.DRAFT_KEY) { recorded.bytes }
    }

    private fun stopDraftPlayback() {
        val player = VoicePlayback.player ?: return
        if (player.state.value.key == VoicePlayback.DRAFT_KEY) player.stop()
    }

    private fun finishSession(): RecordedVoice? {
        watching?.cancel()
        watching = null
        val recorded = session?.stop()
        session = null
        return recorded
    }

    private fun cancelSession() {
        watching?.cancel()
        watching = null
        session?.cancel()
        session = null
        progress = VoiceRecordingSession.Progress()
    }

    /** The composer went away: nothing it was recording outlives it. */
    fun dispose() {
        cancelSession()
        stopDraftPlayback()
        draft = null
        returned = null
        state = State.Idle
    }

    companion object {
        const val HINT_MILLIS = 2_500L

        /** A draft longer than this asks before back throws it away. */
        const val CONFIRM_DISCARD_MILLIS = 3_000L
    }
}

/**
 * A [VoiceComposer] for this composition, or null where the platform cannot record. It turns into
 * a draft when the app goes to the background, and is let go when the composer leaves.
 */
@Composable
internal fun rememberVoiceComposer(
    audio: PlatformAudio?,
    send: (RecordedVoice, (String?) -> Unit) -> Unit,
    isBusy: () -> Boolean,
    notify: (String) -> Unit,
): VoiceComposer? {
    audio ?: return null
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val currentSend by rememberUpdatedState(send)
    val currentBusy by rememberUpdatedState(isBusy)
    val currentNotify by rememberUpdatedState(notify)
    val calls = remember { GizaRuntime.current()?.calls }
    val voice = remember(audio) {
        VoiceComposer(
            audio = audio,
            scope = scope,
            send = { recorded, done -> currentSend(recorded, done) },
            isBusy = { currentBusy() },
            onProblem = { problem ->
                scope.launch {
                    currentNotify(
                        when (problem) {
                            VoiceComposer.Problem.NoMicrophone -> getString(Res.string.no_microphone)
                            VoiceComposer.Problem.InCall -> getString(Res.string.cannot_record_during_call)
                            VoiceComposer.Problem.NotRecorded -> getString(Res.string.voice_message_could_not_be_recorded)
                            is VoiceComposer.Problem.NotSent -> getString(Res.string.could_not_send_voice_message, problem.reason)
                        },
                    )
                }
            },
            inCall = { calls?.state?.value is CallState.Active },
            onFeedback = { effect ->
                when (effect) {
                    Effect.Start, Effect.StopAndSend, Effect.SendDraft -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    else -> haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
            },
        )
    }
    // A call stops a recording where it is, and pauses whatever was playing (D4, D6).
    LaunchedEffect(calls, voice) {
        calls?.state?.collect { state ->
            if (state is CallState.Active) {
                voice.dispatch(Event.Interrupted)
                VoicePlayback.player?.pause()
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, voice) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) voice.dispatch(Event.Interrupted)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            voice.dispose()
        }
    }
    return voice
}

/**
 * The microphone in the composer. On a touch screen: hold to record, slide to cancel or to lock.
 * With a mouse, or through a screen reader's double tap, a click records hands-free (D4).
 *
 * [gate] runs what the press would do once the person has seen the disclosure and granted the
 * microphone; it calls back at once when both are already done.
 */
@Composable
internal fun VoiceMicButton(
    voice: VoiceComposer,
    holdToRecord: Boolean,
    cancelDistance: Dp,
    lockDistance: Dp,
    gate: (then: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val label = stringResource(Res.string.record_voice_message)
    val currentGate by rememberUpdatedState(gate)
    var fingerDown by remember { mutableStateOf(false) }
    val cancelPx = with(androidx.compose.ui.platform.LocalDensity.current) { cancelDistance.toPx() }
    val lockPx = with(androidx.compose.ui.platform.LocalDensity.current) { lockDistance.toPx() }
    val click = { currentGate { voice.dispatch(Event.Click) } }
    val recording = voice.state is State.Holding
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(if (recording) MaterialTheme.colorScheme.errorContainer else androidx.compose.ui.graphics.Color.Transparent)
            .then(
                if (holdToRecord) {
                    Modifier.pointerInput(rtl, cancelPx, lockPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            fingerDown = true
                            // Already allowed, this records at once; asked now, the person presses again.
                            currentGate { if (fingerDown) voice.dispatch(Event.Press) }
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val dx = (change.position.x - down.position.x) * if (rtl) 1f else -1f
                                val dy = down.position.y - change.position.y
                                if (voice.state is State.Holding) voice.dispatch(Event.Drag(dx / cancelPx, dy / lockPx))
                                change.consume()
                            }
                            fingerDown = false
                            if (voice.state is State.Holding) voice.dispatch(Event.Release)
                        }
                    }
                } else {
                    Modifier.clickable(role = Role.Button, onClickLabel = label, onClick = click).minimumInteractiveComponentSize()
                },
            )
            .semantics {
                contentDescription = label
                role = Role.Button
                onClick(label) {
                    click()
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Default.Mic,
            contentDescription = Decorative,
            tint = if (recording) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Above the microphone while it is held: the lock to slide up to (D4). */
@Composable
internal fun VoiceLockChip(lockProgress: Float, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = MaterialTheme.spacing.space25,
    ) {
        Column(
            modifier = Modifier.padding(vertical = MaterialTheme.spacing.compactPadding, horizontal = MaterialTheme.spacing.space75),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Icon(Icons.Default.Lock, contentDescription = stringResource(Res.string.slide_up_to_lock))
            Icon(
                Icons.Default.KeyboardArrowUp,
                contentDescription = Decorative,
                modifier = Modifier.padding(bottom = MaterialTheme.spacing.space50 * (1f - lockProgress)),
            )
        }
    }
}

/**
 * What covers the text field while there is a voice message: the time and "Slide to cancel" while
 * the microphone is held; delete, stop and send once locked; and the draft, to hear before sending.
 */
@Composable
internal fun VoiceRecordingBar(voice: VoiceComposer, modifier: Modifier = Modifier) {
    Surface(modifier = modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.extraLarge) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.compactPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            when (val state = voice.state) {
                is State.Holding -> {
                    RecordingTime(voice)
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "‹ " + stringResource(Res.string.slide_to_cancel),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = MaterialTheme.spacing.space400 * state.cancelProgress),
                    )
                }
                State.Locked -> {
                    IconButton(onClick = { voice.dispatch(Event.Delete) }) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(Res.string.delete_voice_message))
                    }
                    RecordingTime(voice)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { voice.dispatch(Event.Stop) }) {
                        Icon(Icons.Default.Stop, contentDescription = stringResource(Res.string.stop_recording))
                    }
                    FilledIconButton(onClick = { voice.dispatch(Event.Send) }) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(Res.string.send_voice_message))
                    }
                }
                State.Draft -> {
                    val draft = voice.draft
                    val player = VoicePlayback.player
                    val playing = player?.state?.collectAsState()?.value
                    val isDraft = playing?.key == VoicePlayback.DRAFT_KEY
                    IconButton(onClick = { voice.dispatch(Event.Delete) }) {
                        Icon(Icons.Default.Delete, contentDescription = stringResource(Res.string.delete_voice_message))
                    }
                    IconButton(onClick = { voice.playDraft() }, enabled = player != null) {
                        if (isDraft && playing?.playing == true) {
                            Icon(Icons.Default.Pause, contentDescription = stringResource(Res.string.pause_voice_message))
                        } else {
                            Icon(Icons.Default.PlayArrow, contentDescription = stringResource(Res.string.play_voice_message))
                        }
                    }
                    val duration = draft?.durationMillis ?: 0
                    val position = if (isDraft) playing?.positionMillis ?: 0 else 0
                    VoiceWaveform(
                        values = draft?.meta?.waveform.orEmpty(),
                        progress = if (duration > 0) position.toFloat() / duration else 0f,
                        playedColor = MaterialTheme.colorScheme.primary,
                        restColor = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatVoiceDuration(if (isDraft && position > 0) position else duration),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledIconButton(onClick = { voice.dispatch(Event.Send) }) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(Res.string.send_voice_message))
                    }
                }
                State.Idle -> Unit
            }
        }
    }
}

@Composable
private fun RecordingTime(voice: VoiceComposer) {
    val reduced = MaterialTheme.reducedMotion
    // The dot breathes with the voice; with reduced motion it stays still and the time still runs.
    val level by animateFloatAsState(
        targetValue = if (reduced) 0f else voice.progress.level,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    val recordingLabel = stringResource(Res.string.recording_voice_message)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = recordingLabel },
    ) {
        Box(Modifier.size(MaterialTheme.spacing.space400), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(MaterialTheme.spacing.space150 + MaterialTheme.spacing.space150 * level.coerceIn(0f, 1f))
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error),
            )
        }
        Text(
            text = formatVoiceDuration(voice.progress.elapsedMillis),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** The tooltip-like hint over the composer after a tap on the microphone. */
@Composable
internal fun VoiceHint(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = stringResource(Res.string.hold_to_record_release_to_send),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = MaterialTheme.spacing.compactPadding, vertical = MaterialTheme.spacing.relatedGap),
        )
    }
}

/** The first time in a chat, what peer to peer costs, as for a file (media D12). */
@Composable
internal fun VoiceDisclosureDialog(onContinue: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.before_you_send_a_voice_message)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap)) {
                Text(stringResource(Res.string.peer_to_peer_files_ip))
                Text(stringResource(Res.string.peer_to_peer_files_offline))
            }
        },
        confirmButton = { TextButton(onClick = onContinue) { Text(stringResource(Res.string.voice_disclosure_continue)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** Back with a draft worth keeping asks first (D4). */
@Composable
internal fun DiscardVoiceDialog(onDiscard: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(Res.string.discard_voice_message_question)) },
        text = { Text(stringResource(Res.string.discard_voice_message_body)) },
        confirmButton = { TextButton(onClick = onDiscard) { Text(stringResource(Res.string.discard)) } },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(Res.string.keep)) } },
    )
}

/** Why the microphone could not be used, naming the app (CLAUDE.md: the name comes from the host). */
@Composable
internal fun microphoneNotAllowedMessage(): String = stringResource(Res.string.microphone_not_allowed, appName())
