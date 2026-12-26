package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.launch
import mobi.giza.compose.nostr.ChatMarkdown
import mobi.giza.compose.nostr.ChatMentions
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.code_copied
import mobi.giza.compose.resources.copy_code
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Pure Material 3 Compose renderer for chat messages containing Markdown and NIP-27 `@mentions`.
 *
 * Supports headings, paragraphs, bold/italic/strikethrough, tinted monospace inline-code pills,
 * clickable `http(s)` links, bullet and ordered lists, blockquotes, horizontal rules, and
 * horizontally scrollable fenced code blocks with one-tap copy (plus +/- diff coloring).
 */
@Composable
fun ChatMarkdownText(
    content: String,
    resolveName: (HexKey) -> String,
    modifier: Modifier = Modifier,
    mentionColor: (HexKey) -> Color = { ProfileColor.fromPublicKey(it) },
    onCopyText: ((String) -> Unit)? = null,
) {
    val blocks = remember(content) { ChatMarkdown.parse(content) }
    if (blocks.isEmpty()) return

    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val inlineCodeFg = MaterialTheme.colorScheme.onSurface
    val linkColor = MaterialTheme.colorScheme.primary

    // Single plain paragraph with no code/list/heading chrome: render directly with zero extra layout nodes.
    if (blocks.size == 1 && blocks[0] is ChatMarkdown.Block.Paragraph) {
        val para = blocks[0] as ChatMarkdown.Block.Paragraph
        Text(
            text = buildMarkdownAnnotatedString(
                inlines = para.inlines,
                resolveName = resolveName,
                mentionColor = mentionColor,
                inlineCodeBg = inlineCodeBg,
                inlineCodeFg = inlineCodeFg,
                linkColor = linkColor,
            ),
            style = MaterialTheme.typography.bodyMedium,
            modifier = modifier,
        )
        return
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
    ) {
        for (block in blocks) {
            when (block) {
                is ChatMarkdown.Block.Heading -> {
                    val headingStyle = when (block.level) {
                        1 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        2 -> MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                        else -> MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = buildMarkdownAnnotatedString(
                            inlines = block.inlines,
                            resolveName = resolveName,
                            mentionColor = mentionColor,
                            inlineCodeBg = inlineCodeBg,
                            inlineCodeFg = inlineCodeFg,
                            linkColor = linkColor,
                        ),
                        style = headingStyle,
                    )
                }

                is ChatMarkdown.Block.Paragraph -> {
                    Text(
                        text = buildMarkdownAnnotatedString(
                            inlines = block.inlines,
                            resolveName = resolveName,
                            mentionColor = mentionColor,
                            inlineCodeBg = inlineCodeBg,
                            inlineCodeFg = inlineCodeFg,
                            linkColor = linkColor,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                is ChatMarkdown.Block.BulletList -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
                    ) {
                        for (item in block.items) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    text = "•",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = buildMarkdownAnnotatedString(
                                        inlines = item,
                                        resolveName = resolveName,
                                        mentionColor = mentionColor,
                                        inlineCodeBg = inlineCodeBg,
                                        inlineCodeFg = inlineCodeFg,
                                        linkColor = linkColor,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                is ChatMarkdown.Block.OrderedList -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
                    ) {
                        for (item in block.items) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    text = "${item.number}.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = buildMarkdownAnnotatedString(
                                        inlines = item.inlines,
                                        resolveName = resolveName,
                                        mentionColor = mentionColor,
                                        inlineCodeBg = inlineCodeBg,
                                        inlineCodeFg = inlineCodeFg,
                                        linkColor = linkColor,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                is ChatMarkdown.Block.BlockQuote -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space100),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    shape = MaterialTheme.shapes.extraSmall,
                                ),
                        )
                        Text(
                            text = buildMarkdownAnnotatedString(
                                inlines = block.inlines,
                                resolveName = resolveName,
                                mentionColor = mentionColor,
                                inlineCodeBg = inlineCodeBg,
                                inlineCodeFg = inlineCodeFg,
                                linkColor = linkColor,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is ChatMarkdown.Block.CodeBlock -> {
                    MarkdownCodeBlock(
                        language = block.language,
                        code = block.code,
                        onCopyText = onCopyText,
                    )
                }

                ChatMarkdown.Block.HorizontalRule -> {
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun MarkdownCodeBlock(
    language: String?,
    code: String,
    onCopyText: ((String) -> Unit)? = null,
) {
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = LocalSnackbarHostState.current
    val coroutineScope = rememberCoroutineScope()
    val copiedLabel = stringResource(Res.string.code_copied)
    val isDiff = language.equals("diff", ignoreCase = true)

    val addedColor = MaterialTheme.colorScheme.primary
    val removedColor = MaterialTheme.colorScheme.error
    val defaultCodeColor = MaterialTheme.colorScheme.onSurface

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = MaterialTheme.spacing.space125,
                        end = MaterialTheme.spacing.space50,
                        top = MaterialTheme.spacing.space25,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = language?.lowercase().orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(
                    onClick = {
                        if (onCopyText != null) {
                            onCopyText(code)
                        } else {
                            clipboardManager.setText(AnnotatedString(code))
                        }
                        coroutineScope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(copiedLabel)
                        }
                    },
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = stringResource(Res.string.copy_code),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            val styledCode = remember(code, isDiff, addedColor, removedColor, defaultCodeColor) {
                if (!isDiff) {
                    AnnotatedString(code)
                } else {
                    buildAnnotatedString {
                        val lines = code.split('\n')
                        lines.forEachIndexed { idx, line ->
                            val lineColor = when {
                                line.startsWith("+") && !line.startsWith("+++") -> addedColor
                                line.startsWith("-") && !line.startsWith("---") -> removedColor
                                else -> defaultCodeColor
                            }
                            withStyle(SpanStyle(color = lineColor)) {
                                append(line)
                            }
                            if (idx < lines.lastIndex) append('\n')
                        }
                    }
                }
            }

            Text(
                text = styledCode,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = defaultCodeColor,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(
                        start = MaterialTheme.spacing.space125,
                        end = MaterialTheme.spacing.space125,
                        bottom = MaterialTheme.spacing.space125,
                    ),
            )
        }
    }
}

internal fun buildMarkdownAnnotatedString(
    inlines: List<ChatMarkdown.Inline>,
    resolveName: (HexKey) -> String,
    mentionColor: (HexKey) -> Color,
    inlineCodeBg: Color,
    inlineCodeFg: Color,
    linkColor: Color,
): AnnotatedString = buildAnnotatedString {
    fun appendInlines(nodes: List<ChatMarkdown.Inline>) {
        for (node in nodes) {
            when (node) {
                is ChatMarkdown.Inline.Text -> {
                    appendTextWithMentions(node.text, resolveName, mentionColor)
                }
                is ChatMarkdown.Inline.Bold -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        appendInlines(node.children)
                    }
                }
                is ChatMarkdown.Inline.Italic -> {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendInlines(node.children)
                    }
                }
                is ChatMarkdown.Inline.Strikethrough -> {
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        appendInlines(node.children)
                    }
                }
                is ChatMarkdown.Inline.Code -> {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = inlineCodeBg,
                            color = inlineCodeFg,
                        )
                    ) {
                        append(node.code)
                    }
                }
                is ChatMarkdown.Inline.Link -> {
                    withLink(
                        LinkAnnotation.Url(
                            url = node.url,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = linkColor,
                                    textDecoration = TextDecoration.Underline,
                                )
                            ),
                        )
                    ) {
                        append(node.label)
                    }
                    // Surface the link destination host whenever the label hides a different domain.
                    val host = ChatMarkdown.extractUrlHostOrNull(node.url)
                    if (host != null && !node.label.contains(host, ignoreCase = true)) {
                        withStyle(SpanStyle(color = inlineCodeFg.copy(alpha = 0.7f))) {
                            append(" ($host)")
                        }
                    }
                }
            }
        }
    }
    appendInlines(inlines)
}

private fun AnnotatedString.Builder.appendTextWithMentions(
    text: String,
    resolveName: (HexKey) -> String,
    mentionColor: (HexKey) -> Color,
) {
    val spans = ChatMentions.findMentionSpans(text)
    if (spans.isEmpty()) {
        append(text)
        return
    }
    var cursor = 0
    for (span in spans) {
        if (span.startIndex > cursor) {
            append(text.substring(cursor, span.startIndex))
        }
        withStyle(mentionSpanStyle(span.pubkeyHex, mentionColor)) {
            append("@")
            append(resolveName(span.pubkeyHex))
        }
        cursor = span.endIndexExclusive
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}
