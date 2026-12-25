package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.copied
import mobi.giza.compose.resources.copy
import mobi.giza.compose.resources.copy_npub
import mobi.giza.compose.resources.npub_copied
import mobi.giza.compose.resources.public_key
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Duration.Companion.seconds

private const val NPUB_PREFIX = "npub1"
private const val NPUB_GROUP_SIZE = 4

/**
 * Splits a bech32 `npub` into readable fixed groups, keeping the 5-character `npub1`
 * HRP intact as the first group and chunking the payload into 4-character blocks.
 *
 * Used only for visual presentation: clipboard copy always writes the raw `npub`.
 */
fun formatNpubGroups(npub: String): List<String> {
    val trimmed = npub.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed.startsWith(NPUB_PREFIX, ignoreCase = true) && trimmed.length > NPUB_PREFIX.length) {
        val prefix = trimmed.substring(0, NPUB_PREFIX.length)
        val payload = trimmed.substring(NPUB_PREFIX.length)
        return listOf(prefix) + payload.chunked(NPUB_GROUP_SIZE)
    }
    return trimmed.chunked(NPUB_GROUP_SIZE)
}

/** Space-delimited grouped representation matching what [annotatedNpub] renders. */
fun formatNpubForDisplay(npub: String): String = formatNpubGroups(npub).joinToString(" ")

/**
 * Formats an `npub` into space-delimited chunks with alternating high/medium contrast so
 * long keys can be visually compared across screens without running off narrow layouts.
 */
@Composable
fun annotatedNpub(
    npub: String,
    primaryColor: Color = MaterialTheme.colorScheme.onSurface,
    secondaryColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
): AnnotatedString = remember(npub, primaryColor, secondaryColor) {
    val groups = formatNpubGroups(npub)
    buildAnnotatedString {
        groups.forEachIndexed { index, group ->
            if (index > 0) append(' ')
            val color = if (index % 2 == 0) primaryColor else secondaryColor
            withStyle(SpanStyle(color = color)) {
                append(group)
            }
        }
    }
}

/**
 * Structured card displaying a public key (`npub`) in grouped, alternating-contrast monospace
 * alongside a one-tap Copy action that writes the raw unformatted `npub` to the clipboard.
 */
@Composable
fun NpubKeyCard(
    npub: String,
    modifier: Modifier = Modifier,
    label: String = stringResource(Res.string.public_key),
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val notify = rememberNotifier(rememberCoroutineScope())
    val copyNpubDescription = stringResource(Res.string.copy_npub)
    val copiedMessage = stringResource(Res.string.npub_copied)
    var copied by remember(npub) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2.seconds)
            copied = false
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.spacing.containerPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Key,
                        contentDescription = Decorative,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                TextButton(
                    modifier = Modifier.semantics { contentDescription = copyNpubDescription },
                    onClick = {
                        clipboardManager.setText(AnnotatedString(npub))
                        copied = true
                        notify(copiedMessage)
                    },
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = Decorative,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(MaterialTheme.spacing.space75))
                    Text(text = stringResource(if (copied) Res.string.copied else Res.string.copy))
                }
            }

            Text(
                text = annotatedNpub(npub),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@ConformancePreviews
@Composable
private fun NpubKeyCardPreview() {
    GizaTheme {
        ProvideSnackbarHost {
            Surface(modifier = Modifier.padding(MaterialTheme.spacing.containerPadding)) {
                NpubKeyCard(
                    npub = "npub16kay00mnamdm2qx3ajzqgepgn9s6usuxjht7dcmkn5ylx45znc8s4fa5v5",
                )
            }
        }
    }
}
