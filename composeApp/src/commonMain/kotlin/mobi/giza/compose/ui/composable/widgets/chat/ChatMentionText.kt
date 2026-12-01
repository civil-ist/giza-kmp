package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor

/**
 * Formats chat message text by rendering NIP-27 profile tokens (`nostr:npub1…` /
 * `nostr:nprofile1…`) as styled `@name` mentions using [resolveName].
 */
fun formatChatContentWithMentions(
    content: String,
    resolveName: (HexKey) -> String,
    mentionColor: (HexKey) -> Color = { ProfileColor.fromPublicKey(it) },
): AnnotatedString {
    val spans = ChatMentions.findMentionSpans(content)
    if (spans.isEmpty()) return AnnotatedString(content)

    return buildAnnotatedString {
        var cursor = 0
        for (span in spans) {
            if (span.startIndex > cursor) {
                append(content.substring(cursor, span.startIndex))
            }
            withStyle(
                SpanStyle(
                    color = mentionColor(span.pubkeyHex),
                    fontWeight = FontWeight.Medium,
                )
            ) {
                append("@")
                append(resolveName(span.pubkeyHex))
            }
            cursor = span.endIndexExclusive
        }
        if (cursor < content.length) {
            append(content.substring(cursor))
        }
    }
}
