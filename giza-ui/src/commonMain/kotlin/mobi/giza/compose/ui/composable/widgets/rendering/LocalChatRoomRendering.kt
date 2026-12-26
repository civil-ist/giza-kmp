package mobi.giza.compose.ui.composable.widgets.rendering

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.title
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.notes_to_self
import mobi.giza.compose.resources.notes_to_self_preview_empty
import mobi.giza.compose.resources.chat_room_no_messages_yet
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import org.jetbrains.compose.resources.stringResource

// The composables that used to be members of `LocalChatRoom`, which is a database model and belongs
// to the engine (docs/giza-library.md, Phase 2). Callers are unchanged: `x.RenderChatRoomTitleText()`
// reads the same as an extension.

@Composable
fun LocalChatRoom.RenderChatRoomTitleText() {
    val title = chatRoom.title
    if (title != null) {
        Text(
            text = title,
            color = ProfileColor.fromPublicKey(chatRoom.id),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    } else {
        if (isNotesToSelf) {
            Text(
                text = stringResource(Res.string.notes_to_self),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            // Remove the active user publicKey from participants...
            val participantNames = accountParticipants.filter { it.participant.participantPublicKey != chatRoom.userPublicKey }.map { buildAnnotatedString {
                withStyle(style = SpanStyle(color = ProfileColor.fromPublicKey(it.participant.participantPublicKey))) {
                    append(it.profile?.humanReadableNameOrPubkey() ?: "unknown participant")
                }
            } }

            Text(
                text = buildAnnotatedString {
                    participantNames.forEachIndexed { index, participantName ->
                        if (index != 0) {
                            append(", ")
                        }
                        append(participantName)
                    }
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun LocalChatRoom.RenderChatRoomLastMessageText() {
    Text(
        text = lastChatMessagePreviewText()
            ?: if (isNotesToSelf) stringResource(Res.string.notes_to_self_preview_empty) else stringResource(Res.string.chat_room_no_messages_yet),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}
