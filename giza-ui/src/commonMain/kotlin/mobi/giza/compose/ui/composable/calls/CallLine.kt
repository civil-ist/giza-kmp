package mobi.giza.compose.ui.composable.calls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import mobi.giza.compose.calls.CallLines
import mobi.giza.compose.calls.EndReason
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.call_line_answered_elsewhere
import mobi.giza.compose.resources.call_line_busy
import mobi.giza.compose.resources.call_line_cancelled
import mobi.giza.compose.resources.call_line_could_not_connect
import mobi.giza.compose.resources.call_line_declined
import mobi.giza.compose.resources.call_line_declined_elsewhere
import mobi.giza.compose.resources.call_line_group
import mobi.giza.compose.resources.call_line_group_could_not_connect
import mobi.giza.compose.resources.call_line_group_missed
import mobi.giza.compose.resources.call_line_group_not_answered
import mobi.giza.compose.resources.call_line_group_not_joined
import mobi.giza.compose.resources.call_line_incoming
import mobi.giza.compose.resources.call_line_missed
import mobi.giza.compose.resources.call_line_no_answer
import mobi.giza.compose.resources.call_line_outgoing
import mobi.giza.compose.resources.call_line_you_declined
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * A call's line in the transcript (docs/p2p-voice-calls.md, D7): which way it went, how it ended,
 * and how long it lasted, in the reader's language. Not anybody's words, so not a bubble: it sits
 * across the transcript as the other system lines do, and a missed call is in the error colour.
 */
@Composable
fun CallLine(chatMessage: ChatMessage) {
    val line = CallLines.decode(chatMessage.content)
    val tint = if (line?.missed == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    val icon = when {
        line == null || line.outgoing -> Icons.AutoMirrored.Filled.CallMade
        line.connected -> Icons.AutoMirrored.Filled.CallReceived
        else -> Icons.AutoMirrored.Filled.CallMissed
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.spacing.space250, vertical = MaterialTheme.spacing.space125),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = Decorative, tint = tint)
        Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25)) {
            Text(text = textOf(line), style = MaterialTheme.typography.bodySmall, color = tint)
            Text(
                text = chatMessage.createdAt.toFormattedTimeAndDateString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun textOf(line: CallLines.Line?): String {
    if (line == null) return stringResource(Res.string.call_line_outgoing, "")
    if (line.group) return groupTextOf(line)
    line.durationSeconds?.let { seconds ->
        val duration = CallLines.formatDuration(seconds)
        return stringResource(if (line.outgoing) Res.string.call_line_outgoing else Res.string.call_line_incoming, duration)
    }
    if (line.missed) return stringResource(Res.string.call_line_missed)
    return stringResource(
        if (line.outgoing) {
            when (line.reason) {
                EndReason.PEER_REJECTED -> Res.string.call_line_declined
                EndReason.PEER_BUSY -> Res.string.call_line_busy
                EndReason.TIMEOUT -> Res.string.call_line_no_answer
                EndReason.CONNECTION_FAILED, EndReason.ERROR -> Res.string.call_line_could_not_connect
                else -> Res.string.call_line_cancelled
            }
        } else {
            when (line.reason) {
                EndReason.REJECTED -> Res.string.call_line_you_declined
                EndReason.ANSWERED_ELSEWHERE -> Res.string.call_line_answered_elsewhere
                EndReason.REJECTED_ELSEWHERE -> Res.string.call_line_declined_elsewhere
                else -> Res.string.call_line_could_not_connect
            }
        },
    )
}

/** A group call's line (docs/p2p-group-calls.md, G8): how long, or why this person was not in it. */
@Composable
private fun groupTextOf(line: CallLines.Line): String {
    line.durationSeconds?.let { return stringResource(Res.string.call_line_group, CallLines.formatDuration(it)) }
    if (line.missed) return stringResource(Res.string.call_line_group_missed)
    return stringResource(
        when {
            line.outgoing && line.reason in setOf(EndReason.CONNECTION_FAILED, EndReason.ERROR) -> Res.string.call_line_group_could_not_connect
            line.outgoing -> Res.string.call_line_group_not_answered
            line.reason == EndReason.ANSWERED_ELSEWHERE -> Res.string.call_line_answered_elsewhere
            else -> Res.string.call_line_group_not_joined
        },
    )
}

