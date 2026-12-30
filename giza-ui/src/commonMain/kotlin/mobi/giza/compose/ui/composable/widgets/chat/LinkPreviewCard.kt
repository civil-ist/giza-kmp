package mobi.giza.compose.ui.composable.widgets.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.link_preview_description
import mobi.giza.compose.resources.link_preview_ip_notice
import mobi.giza.compose.resources.link_preview_ok
import mobi.giza.compose.resources.link_preview_turn_off
import mobi.giza.compose.resources.loading_link_preview
import mobi.giza.compose.resources.remove_link_preview
import kotlin.time.Instant
import mobi.giza.compose.database.model.ChatLinkPreview
import mobi.giza.compose.extensions.toFormattedDateString
import mobi.giza.compose.nostr.LinkPreviews
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.theme.reducedMotion
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.state.LinkPreviewDraft
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.stringResource

/**
 * A link preview under a chat message, or above the composer while one is being written.
 * docs/link-previews.md, Phase 4 and D9.
 *
 * The domain is the URL's own host, never anything the sender said (D5.4). Two layouts, as
 * Signal has: a wide image across the top when the picture is a banner, otherwise a small
 * square beside the text. The thumbnail is decoded from the bytes stored with the message;
 * nothing here touches the network.
 */
@Composable
internal fun LinkPreviewCard(
    url: String,
    title: String,
    description: String?,
    publishedAt: Long?,
    image: LinkPreviews.Image?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val host = remember(url) { LinkPreviews.displayHost(url).orEmpty() }
    // Decoded off the main thread: this ran in composition, for every preview a transcript drew
    // (docs/android-performance.md, Phase 3.3). The card draws without its picture for the frame
    // or two the decode takes.
    val decoded = produceState<ImageBitmap?>(null, image) {
        // produceState keeps its value across a change of key: drop the last picture first.
        value = null
        value = image?.let { withContext(Dispatchers.Default) { runCatching { it.bytes.decodeToImageBitmap() }.getOrNull() } }
    }
    val bitmap: ImageBitmap? = decoded.value
    val wide = image != null && bitmap != null &&
        image.width >= WIDE_MIN_WIDTH_PX && image.width >= image.height * WIDE_MIN_ASPECT
    val date = remember(publishedAt) { publishedAt?.let { Instant.fromEpochSeconds(it).toFormattedDateString() } }
    val label = stringResource(Res.string.link_preview_description, title, host)
    val shape = MaterialTheme.shapes.medium

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .minimumInteractiveComponentSize()
                    .clickable(onClick = onOpen)
                    .semantics(mergeDescendants = true) { contentDescription = label },
            ) {
                if (wide && bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = Decorative,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(image!!.width.toFloat() / image.height.toFloat()),
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(MaterialTheme.spacing.compactPadding),
                ) {
                    if (!wide && bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = Decorative,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(COMPACT_IMAGE_SIZE)
                                .clip(MaterialTheme.shapes.small),
                        )
                    }
                    Column(
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        description?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = if (date != null) "$host · $date" else host,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (onDismiss != null) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.remove_link_preview))
                }
            }
        }
    }
}

/** The card for a preview stored with a message. */
@Composable
internal fun LinkPreviewCard(preview: ChatLinkPreview, onOpen: () -> Unit, modifier: Modifier = Modifier) =
    LinkPreviewCard(
        url = preview.url,
        title = preview.title,
        description = preview.description,
        publishedAt = preview.publishedAt,
        image = preview.image,
        onOpen = onOpen,
        modifier = modifier,
    )

/** A banner: at least this wide in pixels, and at least this many times wider than tall. */
private const val WIDE_MIN_WIDTH_PX = 300
private const val WIDE_MIN_ASPECT = 1.6f

/** The compact layout's square, a dimension and not spacing. */
private val COMPACT_IMAGE_SIZE = 56.dp

/**
 * The composer's link preview: a progress line while the page is read, then the card with its
 * ✕, and under the first card an identity ever sees, the one-time notice of what a preview
 * costs. docs/link-previews.md, D7 and D9. Shows nothing when there is nothing to show.
 */
@Composable
internal fun LinkPreviewComposerSection(
    draft: LinkPreviewDraft,
    noticeDue: Boolean,
    onDismiss: () -> Unit,
    onAnswerNotice: (turnOff: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Kept so the card can fade out as itself rather than as nothing.
    var shown by remember { mutableStateOf<LinkPreviewDraft>(LinkPreviewDraft.None) }
    if (draft !is LinkPreviewDraft.None) shown = draft
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val uriHandler = LocalUriHandler.current

    AnimatedVisibility(
        visible = draft !is LinkPreviewDraft.None,
        enter = if (MaterialTheme.reducedMotion) fadeIn(effects) else fadeIn(effects) + expandVertically(),
        exit = if (MaterialTheme.reducedMotion) fadeOut(effects) else fadeOut(effects) + shrinkVertically(),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = MaterialTheme.spacing.containerPadding,
                    vertical = MaterialTheme.spacing.space75,
                ),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            when (val current = shown) {
                is LinkPreviewDraft.Loading -> {
                    val host = LinkPreviews.displayHost(current.url).orEmpty()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        ) {
                            Text(
                                text = host,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val loading = stringResource(Res.string.loading_link_preview, host)
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics { contentDescription = loading },
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.remove_link_preview))
                        }
                    }
                }
                is LinkPreviewDraft.Ready -> {
                    val preview = current.preview
                    LinkPreviewCard(
                        url = preview.url,
                        title = preview.title,
                        description = preview.description,
                        publishedAt = preview.publishedAt,
                        image = preview.image,
                        onOpen = { uriHandler.openUri(preview.url) },
                        onDismiss = onDismiss,
                    )
                    if (noticeDue) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                        ) {
                            Text(
                                text = stringResource(Res.string.link_preview_ip_notice),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { onAnswerNotice(true) }) {
                                Text(stringResource(Res.string.link_preview_turn_off))
                            }
                            TextButton(onClick = { onAnswerNotice(false) }) {
                                Text(stringResource(Res.string.link_preview_ok))
                            }
                        }
                    }
                }
                LinkPreviewDraft.None -> Unit
            }
        }
    }
}
