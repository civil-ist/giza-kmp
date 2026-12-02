package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
    val trimmed = content.trim()
    if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
        val isRawJsonObject = runCatching { Json.parseToJsonElement(trimmed) is JsonObject }
            .getOrDefault(false)
        if (isRawJsonObject) return content
    }

    val spans = ChatMentions.findMentionSpans(content)
    if (spans.isEmpty()) return content

    val protectedRanges = protectedClipboardRanges(content)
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

private fun protectedClipboardRanges(content: String): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    val n = content.length
    var i = 0
    while (i < n) {
        val atLineStart = i == 0 || content[i - 1] == '\n'
        if (atLineStart) {
            var indent = 0
            while (i + indent < n && indent < 3 && content[i + indent] == ' ') {
                indent++
            }
            val fenceStart = i + indent
            if (fenceStart < n && (content[fenceStart] == '`' || content[fenceStart] == '~')) {
                val fenceChar = content[fenceStart]
                var fenceLen = 0
                while (fenceStart + fenceLen < n && content[fenceStart + fenceLen] == fenceChar) {
                    fenceLen++
                }
                if (fenceLen >= 3) {
                    var lineEnd = content.indexOf('\n', fenceStart + fenceLen)
                    if (lineEnd == -1) lineEnd = n
                    val info = content.substring(fenceStart + fenceLen, lineEnd)
                    val validFence = fenceChar != '`' || !info.contains('`')
                    if (validFence) {
                        var cursor = if (lineEnd < n) lineEnd + 1 else n
                        var blockEnd = n
                        while (cursor < n) {
                            var closeIndent = 0
                            while (cursor + closeIndent < n && closeIndent < 3 && content[cursor + closeIndent] == ' ') {
                                closeIndent++
                            }
                            val closeStart = cursor + closeIndent
                            var closeLen = 0
                            while (closeStart + closeLen < n && content[closeStart + closeLen] == fenceChar) {
                                closeLen++
                            }
                            var nextNl = content.indexOf('\n', closeStart + closeLen)
                            if (nextNl == -1) nextNl = n
                            val trailing = content.substring(closeStart + closeLen, nextNl)
                            if (closeLen >= fenceLen && trailing.all { it == ' ' || it == '\t' || it == '\r' }) {
                                blockEnd = if (nextNl < n) nextNl + 1 else n
                                break
                            }
                            cursor = if (nextNl < n) nextNl + 1 else n
                        }
                        ranges.add(i until blockEnd)
                        i = blockEnd
                        continue
                    }
                }
            }
        }

        if (content[i] == '`') {
            var tickLen = 0
            while (i + tickLen < n && content[i + tickLen] == '`') {
                tickLen++
            }
            val delimiter = "`".repeat(tickLen)
            var searchFrom = i + tickLen
            var closeIndex = -1
            while (searchFrom < n) {
                val found = content.indexOf(delimiter, searchFrom)
                if (found == -1) break
                val beforeOk = found == i + tickLen || content[found - 1] != '`'
                val afterOk = found + tickLen >= n || content[found + tickLen] != '`'
                if (beforeOk && afterOk) {
                    closeIndex = found
                    break
                }
                var runEnd = found + tickLen
                while (runEnd < n && content[runEnd] == '`') runEnd++
                searchFrom = runEnd
            }
            if (closeIndex != -1) {
                val spanEnd = closeIndex + tickLen
                ranges.add(i until spanEnd)
                i = spanEnd
                continue
            } else {
                i += tickLen
                continue
            }
        }
        i++
    }
    return ranges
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
