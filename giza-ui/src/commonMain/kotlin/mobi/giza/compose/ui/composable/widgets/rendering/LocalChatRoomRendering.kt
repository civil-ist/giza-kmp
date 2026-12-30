package mobi.giza.compose.ui.composable.widgets.rendering

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.title
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.voice_message
import mobi.giza.compose.resources.chat_room_left_label
import mobi.giza.compose.resources.chat_room_no_messages_yet
import mobi.giza.compose.resources.notes_to_self
import mobi.giza.compose.resources.notes_to_self_preview_empty
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

// The composables that used to be members of `LocalChatRoom`, which is a database model and belongs
// to the engine (docs/giza-library.md, Phase 2). Callers are unchanged: `x.RenderChatRoomTitleText()`
// reads the same as an extension.

internal const val MAX_UNNAMED_TITLE_NAMES = 3
internal const val COMPACT_UNNAMED_TITLE_NAMES = 2

internal data class UnnamedRoomTitlePart(
    val text: String,
    val publicKey: HexKey? = null,
    val isResolved: Boolean,
)

/**
 * Computes deterministic, compact title segments for an unnamed room:
 * resolved participants come first alphabetically, followed by unresolved shortened keys.
 * Rooms with more than [MAX_UNNAMED_TITLE_NAMES] other participants collapse to the first
 * [COMPACT_UNNAMED_TITLE_NAMES] names plus a ` +N` suffix.
 */
internal fun unnamedRoomTitleParts(room: LocalChatRoom): List<UnnamedRoomTitlePart> {
    val others = room.accountParticipants
        .filterNot { it.participant.participantPublicKey.equals(room.chatRoom.userPublicKey, ignoreCase = true) }
        .distinctBy { it.participant.participantPublicKey.lowercase() }
        .map { participant ->
            val key = participant.participant.participantPublicKey
            val resolved = participant.profile?.isResolved() == true
            val label = if (resolved) participant.profile!!.humanReadableNameOrPubkey() else key.shortened()
            UnnamedRoomTitlePart(text = label, publicKey = key, isResolved = resolved)
        }
        .sortedWith(
            compareByDescending<UnnamedRoomTitlePart> { it.isResolved }
                .thenBy { it.text.lowercase() }
                .thenBy { it.publicKey?.lowercase().orEmpty() }
        )

    if (others.size <= MAX_UNNAMED_TITLE_NAMES) return others
    val shown = others.take(COMPACT_UNNAMED_TITLE_NAMES)
    val overflow = others.size - COMPACT_UNNAMED_TITLE_NAMES
    return shown + UnnamedRoomTitlePart(text = " +$overflow", publicKey = null, isResolved = false)
}

@Composable
fun LocalChatRoom.RenderChatRoomTitleText() {
    val isLeft = chatRoom.leftGroupAt != null
    val title = chatRoom.title
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
    ) {
        if (title != null) {
            Text(
                modifier = Modifier.weight(1f, fill = false),
                text = title,
                color = if (isLeft) MaterialTheme.colorScheme.onSurfaceVariant else ProfileColor.fromPublicKey(chatRoom.id),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (isNotesToSelf) {
            Text(
                modifier = Modifier.weight(1f, fill = false),
                text = stringResource(Res.string.notes_to_self),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            val parts = unnamedRoomTitleParts(this@RenderChatRoomTitleText)
            val isDirectMessage = parts.size == 1 && parts.first().publicKey != null
            val resolvedColor = if (isLeft) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
            val unresolvedColor = MaterialTheme.colorScheme.onSurfaceVariant
            Text(
                modifier = Modifier.weight(1f, fill = false),
                text = buildAnnotatedString {
                    parts.forEachIndexed { index, part ->
                        if (index > 0 && part.publicKey != null) {
                            withStyle(SpanStyle(color = unresolvedColor)) {
                                append(", ")
                            }
                        }
                        val color = when {
                            isLeft -> unresolvedColor
                            isDirectMessage && part.isResolved && part.publicKey != null ->
                                ProfileColor.fromPublicKey(part.publicKey)
                            part.isResolved -> resolvedColor
                            else -> unresolvedColor
                        }
                        withStyle(SpanStyle(color = color)) {
                            append(part.text)
                        }
                    }
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isLeft) {
            Text(
                text = stringResource(Res.string.chat_room_left_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun LocalChatRoom.RenderChatRoomLastMessageText() {
    RenderChatRoomLastMessageText(extraProfiles = emptyMap())
}

@Composable
fun LocalChatRoom.RenderChatRoomLastMessageText(extraProfiles: Map<HexKey, Profile>) {
    Text(
        text = lastChatMessagePreviewText(extraProfiles, voiceMessageWord = stringResource(Res.string.voice_message))
            ?: if (isNotesToSelf) stringResource(Res.string.notes_to_self_preview_empty) else stringResource(Res.string.chat_room_no_messages_yet),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
