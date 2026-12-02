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
 * Highlight style for a registered NIP-27 `@mention` token in both the composer
 * and chat bubbles, distinguishing resolved pubkey mentions from plain `@text`.
 */
fun mentionSpanStyle(
    pubkeyHex: HexKey,
    mentionColor: (HexKey) -> Color = { ProfileColor.fromPublicKey(it) },
): SpanStyle {
    val tint = mentionColor(pubkeyHex)
    return SpanStyle(
        color = tint,
        background = if (tint == Color.Unspecified) Color.Unspecified else tint.copy(alpha = 0.14f),
        fontWeight = FontWeight.SemiBold,
    )
}

/**
 * Formats a chat message's plain text for clipboard copying: NIP-27 profile tokens
 * (`nostr:npub1…` / `nostr:nprofile1…`) resolve to human-readable `@name` mentions
 * while code blocks and JSON payloads are preserved verbatim.
 */
fun formatChatMessageForClipboard(
    content: String,
    resolveName: (HexKey) -> String,
): String = ChatMentions.replaceMentionsPlainText(content, resolveName)

/**
 * Formats chat message text by rendering NIP-27 profile tokens (`nostr:npub1…` /
 * `nostr:nprofile1…`) as styled `@name` mention pills using [resolveName].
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
            withStyle(mentionSpanStyle(span.pubkeyHex, mentionColor)) {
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
