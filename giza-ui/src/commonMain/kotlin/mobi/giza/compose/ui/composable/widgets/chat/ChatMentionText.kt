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
 * Formats a chat message's plain text for clipboard copying: resolves NIP-27
 * profile tokens (`nostr:npub1…` / `nostr:nprofile1…`) in prose to human-readable
 * `@name` mentions while preserving fenced code blocks, inline code spans, and
 * standalone JSON objects verbatim so signed payloads are never altered.
 */
fun formatChatMessageForClipboard(
    content: String,
    resolveName: (HexKey) -> String,
): String {
    if (ChatMentions.isStandaloneJsonObject(content)) return content

    val spans = ChatMentions.findMentionSpans(content)
    if (spans.isEmpty()) return content

    val protectedRanges = ChatMentions.protectedCodeRanges(content)
    val replaceableSpans = if (protectedRanges.isEmpty()) {
        spans
    } else {
        spans.filter { span ->
            protectedRanges.none { range ->
                span.startIndex <= range.last && (span.endIndexExclusive - 1) >= range.first
            }
        }
    }
    if (replaceableSpans.isEmpty()) return content

    return buildString(content.length) {
        var cursor = 0
        for (span in replaceableSpans) {
            if (span.startIndex > cursor) {
                append(content, cursor, span.startIndex)
            }
            append('@')
            append(resolveName(span.pubkeyHex))
            cursor = span.endIndexExclusive
        }
        if (cursor < content.length) {
            append(content, cursor, content.length)
        }
    }
}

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
