package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.database.model.voiceNote
import mobi.giza.compose.media.audio.OggOpusReader
import mobi.giza.compose.media.audio.OpusPcmSource
import mobi.giza.compose.media.audio.Waveform
import mobi.giza.compose.nostr.media.TorrentProgress
import mobi.giza.compose.nostr.media.voice.VoiceNoteMeta
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.file_waiting_for_sender
import mobi.giza.compose.resources.now_playing
import mobi.giza.compose.resources.pause_voice_message
import mobi.giza.compose.resources.play_voice_message
import mobi.giza.compose.resources.playback_speed
import mobi.giza.compose.resources.speed_times
import mobi.giza.compose.resources.stop_playback
import mobi.giza.compose.resources.try_again
import mobi.giza.compose.resources.voice_message
import mobi.giza.compose.resources.voice_message_could_not_play
import mobi.giza.compose.resources.voice_message_described
import mobi.giza.compose.resources.voice_message_described_not_played
import mobi.giza.compose.resources.voice_message_position
import mobi.giza.compose.ui.audio.VoicePlayback
import mobi.giza.compose.ui.audio.VoicePlayer
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.platform.audio.platformAudio
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * A voice message, or any audio file, in a bubble: play, the waveform to seek on, the time, and the
 * speed. docs/voice-messages.md, D6.
 *
 * Before the file is here, the waveform and duration its message carried are drawn in place, the
 * play button carries the fetch as a ring, and the states are a file's (media D13). A message whose
 * waveform did not come with it gets one worked out once the file has been decoded.
 */
@Composable
internal fun VoiceNoteBubble(
    attachment: ChatAttachment,
    player: VoicePlayer,
    progress: TorrentProgress?,
    transfersRun: Boolean,
    speed: Float,
    read: suspend (ChatAttachment) -> ByteArray?,
    onRetry: () -> Unit,
    onPlayed: (ChatAttachment) -> Unit,
    onSpeed: () -> Unit,
) {
    val key = VoicePlayback.keyOf(attachment)
    val playing by player.state.collectAsState()
    val isThis = playing.key == key
    val sent = attachment.voiceNote
    var decoded by remember(key) { mutableStateOf(VoicePlayback.decoded(key)) }
    val available = attachment.state == ChatAttachment.State.AVAILABLE

    // Audio that came without a waveform: worked out once it is here, then remembered.
    LaunchedEffect(key, available, sent) {
        if (!available || sent != null || decoded != null) return@LaunchedEffect
        val audio = platformAudio ?: return@LaunchedEffect
        val worked = withContext(Dispatchers.Default) {
            runCatching {
                // Read inside the catch: a file that cannot be read keeps the flat waveform.
                val bytes = read(attachment) ?: return@runCatching null
                OpusPcmSource(OggOpusReader.read(bytes), audio.codecs::decoder).use { source ->
                    VoicePlayback.DecodedAudio(
                        Waveform.fromPeaks(source.framePeaks(), VoiceNoteMeta.WAVEFORM_SLICES),
                        source.durationMillis,
                    )
                }
            }.getOrNull()
        }
        if (worked != null) {
            VoicePlayback.remember(key, worked)
            decoded = worked
        }
    }

    // On screen: a small player in the chat takes over once this scrolls away.
    DisposableEffect(key) {
        VoicePlayback.shown(key)
        onDispose { VoicePlayback.hidden(key) }
    }

    val durationMillis = when {
        isThis && playing.durationMillis > 0 -> playing.durationMillis
        decoded != null -> decoded!!.durationMillis
        sent != null -> sent.durationSeconds * 1000L
        else -> 0L
    }
    val position = if (isThis) playing.positionMillis else 0L
    val fraction = if (durationMillis > 0) (position.toFloat() / durationMillis).coerceIn(0f, 1f) else 0f

    // Played once it has run two seconds, or to the end of a shorter one. Never sent.
    LaunchedEffect(isThis, position, durationMillis) {
        if (isThis && !attachment.isOwn && attachment.playedAt == null && durationMillis > 0 &&
            position >= minOf(PLAYED_AFTER_MILLIS, durationMillis)
        ) {
            onPlayed(attachment)
        }
    }

    val play = {
        player.speed = speed
        if (isThis && playing.playing) player.pause() else player.play(key) { read(attachment) }
    }
    val unplayed = sent != null && !attachment.isOwn && attachment.playedAt == null

    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Box(contentAlignment = Alignment.Center) {
                FilledTonalIconButton(onClick = play, enabled = available) {
                    if (isThis && playing.playing) {
                        Icon(Icons.Default.Pause, contentDescription = stringResource(Res.string.pause_voice_message))
                    } else {
                        Icon(Icons.Default.PlayArrow, contentDescription = stringResource(Res.string.play_voice_message))
                    }
                }
                val fetching = transfersRun &&
                    (attachment.state == ChatAttachment.State.PENDING || attachment.state == ChatAttachment.State.FETCHING)
                if (fetching) {
                    val total = progress?.bytesTotal ?: 0L
                    if (total > 0) {
                        CircularProgressIndicator(
                            progress = { (progress!!.bytesDone.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.size(MaterialTheme.spacing.space500),
                        )
                    } else {
                        CircularProgressIndicator(modifier = Modifier.size(MaterialTheme.spacing.space500))
                    }
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                VoiceWaveform(
                    values = sent?.waveform ?: decoded?.waveform.orEmpty(),
                    progress = fraction,
                    playedColor = MaterialTheme.colorScheme.primary,
                    restColor = MaterialTheme.colorScheme.outline,
                    seekLabel = stringResource(Res.string.voice_message_position),
                    onSeek = if (available && durationMillis > 0) {
                        { to ->
                            val millis = (to * durationMillis).toLong()
                            if (isThis) player.seek(key, millis) else {
                                player.speed = speed
                                player.play(key, fromMillis = millis) { read(attachment) }
                            }
                        }
                    } else {
                        null
                    },
                )
                val timeText = formatVoiceDuration(if (isThis && position > 0) position else durationMillis)
                val described = if (unplayed) {
                    stringResource(Res.string.voice_message_described_not_played, formatVoiceDuration(durationMillis))
                } else {
                    stringResource(Res.string.voice_message_described, formatVoiceDuration(durationMillis))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        modifier = Modifier.clearAndSetSemantics { contentDescription = described },
                    ) {
                        if (sent != null) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = Decorative,
                                tint = if (unplayed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(MaterialTheme.spacing.space200),
                            )
                        }
                        Text(timeText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (unplayed) {
                            Box(Modifier.size(MaterialTheme.spacing.space100).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (available) SpeedButton(speed, onSpeed)
                }
            }
        }
        when {
            attachment.state == ChatAttachment.State.UNAVAILABLE -> {
                VoiceStatus(stringResource(Res.string.file_waiting_for_sender))
                TextButton(onClick = onRetry) { Text(stringResource(Res.string.try_again)) }
            }
            isThis && playing.failed -> VoiceStatus(stringResource(Res.string.voice_message_could_not_play), isError = true)
        }
    }
}

@Composable
private fun SpeedButton(speed: Float, onSpeed: () -> Unit) {
    val label = stringResource(Res.string.speed_times, speedLabel(speed))
    val described = stringResource(Res.string.playback_speed, label)
    TextButton(onClick = onSpeed, modifier = Modifier.semantics { contentDescription = described }) {
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

/** 1, 1.5, 2: no trailing zeros. */
internal fun speedLabel(speed: Float): String =
    if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString()

@Composable
private fun VoiceStatus(text: String, isError: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
        Icon(
            Icons.Default.CloudOff,
            contentDescription = Decorative,
            tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(MaterialTheme.spacing.space200),
        )
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * At the top of a chat while a voice message plays whose bubble has scrolled away: play or pause,
 * the time, and stop (D6).
 */
@Composable
internal fun VoiceMiniPlayer(modifier: Modifier = Modifier) {
    val player = VoicePlayback.player ?: return
    val playing by player.state.collectAsState()
    val key = playing.key ?: return
    if (key == VoicePlayback.DRAFT_KEY || key in VoicePlayback.visibleKeys || (!playing.playing && playing.positionMillis == 0L)) return
    if (!playing.playing && playing.positionMillis >= playing.durationMillis) return
    Surface(modifier = modifier, color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            IconButton(onClick = { if (playing.playing) player.pause() else player.play(key) { null } }) {
                if (playing.playing) {
                    Icon(Icons.Default.Pause, contentDescription = stringResource(Res.string.pause_voice_message))
                } else {
                    Icon(Icons.Default.PlayArrow, contentDescription = stringResource(Res.string.play_voice_message))
                }
            }
            Text(
                text = stringResource(Res.string.now_playing) + " · " + stringResource(Res.string.voice_message),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatVoiceDuration(playing.positionMillis) + " / " + formatVoiceDuration(playing.durationMillis),
                style = MaterialTheme.typography.labelMedium,
            )
            IconButton(onClick = { player.stop() }) {
                Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.stop_playback))
            }
        }
    }
}

/** Two seconds of listening, as a "played" mark, or the end of a shorter message. */
private const val PLAYED_AFTER_MILLIS = 2_000L
