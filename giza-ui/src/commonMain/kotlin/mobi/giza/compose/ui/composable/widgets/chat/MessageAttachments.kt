package mobi.giza.compose.ui.composable.widgets.chat

import mobi.giza.compose.ui.platform.appName
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import mobi.giza.compose.nostr.media.ThumbHash
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFileSaverLauncher
import io.github.vinceglb.filekit.write
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.ChatAttachment
import mobi.giza.compose.nostr.media.TorrentProgress
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.could_not_save_file
import mobi.giza.compose.resources.file_did_not_match
import mobi.giza.compose.resources.file_fetching
import mobi.giza.compose.resources.file_not_in_this_version
import mobi.giza.compose.resources.file_peers_connected
import mobi.giza.compose.resources.file_saved
import mobi.giza.compose.resources.file_server_copy
import mobi.giza.compose.resources.file_server_copy_failed
import mobi.giza.compose.resources.file_waiting_for_sender
import mobi.giza.compose.resources.save_file
import mobi.giza.compose.resources.try_again
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.database.model.isOggOpus
import mobi.giza.compose.database.model.voiceNote
import mobi.giza.compose.ui.audio.VoicePlayback
import mobi.giza.compose.ui.platform.audio.rememberPlatformAudio
import mobi.giza.compose.ui.composable.widgets.rememberNotifier
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * A message's files, as each stands. docs/p2p-media-webtorrent.md, D13 and Phase 8.
 *
 * The receiver sees the file once it is here, and until then that it is being fetched, with how
 * far it has got when the torrent knows; with no source to fetch from, that it is waiting for the
 * sender, which is not an error and is asked again on its own. The sender sees how many peers are
 * connected to its torrent, a count and not a list (peers are WebRTC connections, not members),
 * and whether its server copy is there or failed. A file that arrived but did not hash or decrypt
 * to what the message said is never shown.
 */
@Composable
internal fun MessageAttachments(
    attachments: List<ChatAttachment>,
    progress: Map<String, TorrentProgress>,
    read: suspend (ChatAttachment) -> ByteArray?,
    onRetry: (ChatAttachment) -> Unit,
    modifier: Modifier = Modifier,
    /** Whether files are fetched in this build: with the feature off, nothing will fetch one. */
    transfersRun: Boolean = true,
    /** How fast voice messages play, and what a tap on the speed does (docs/voice-messages.md, D6). */
    voiceSpeed: Float = 1f,
    onVoiceSpeed: () -> Unit = {},
    /** A voice message was listened to on this device. */
    onPlayed: (ChatAttachment) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val notify = rememberNotifier(scope)
    val saved = stringResource(Res.string.file_saved)
    val couldNotSave = stringResource(Res.string.could_not_save_file)
    var saving by remember { mutableStateOf<ChatAttachment?>(null) }
    val saver = rememberFileSaverLauncher(dialogSettings = FileKitDialogSettings.createDefault()) { target ->
        val attachment = saving
        saving = null
        if (target == null || attachment == null) return@rememberFileSaverLauncher
        scope.launch {
            val bytes = read(attachment)
            val ok = bytes != null && runCatching { target.write(bytes) }.isSuccess
            notify(if (ok) saved else couldNotSave)
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap)) {
        attachments.forEach { attachment ->
            AttachmentItem(
                attachment = attachment,
                transfersRun = transfersRun,
                progress = attachment.infoHash?.let { progress[it] },
                read = read,
                onRetry = { onRetry(attachment) },
                voiceSpeed = voiceSpeed,
                onVoiceSpeed = onVoiceSpeed,
                onPlayed = onPlayed,
                onSave = {
                    saving = attachment
                    saver.launch(
                        suggestedName = attachment.filename.substringBeforeLast('.'),
                        extension = attachment.filename.substringAfterLast('.', missingDelimiterValue = "").ifEmpty { null },
                    )
                },
            )
        }
    }
}

@Composable
private fun AttachmentItem(
    attachment: ChatAttachment,
    transfersRun: Boolean,
    progress: TorrentProgress?,
    read: suspend (ChatAttachment) -> ByteArray?,
    onRetry: () -> Unit,
    onSave: () -> Unit,
    voiceSpeed: Float = 1f,
    onVoiceSpeed: () -> Unit = {},
    onPlayed: (ChatAttachment) -> Unit = {},
) {
    // Ogg Opus plays in place where the platform can play it (docs/voice-messages.md, D6); other
    // audio, a file that did not check out, or one this build will never fetch, is shown as any
    // file is.
    rememberPlatformAudio()
    val player = VoicePlayback.player
    val playable = player != null && attachment.isOggOpus && attachment.state != ChatAttachment.State.FAILED &&
        (transfersRun || attachment.state == ChatAttachment.State.AVAILABLE)
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.widthIn(max = MAX_WIDTH),
    ) {
        Column(
            modifier = Modifier.padding(MaterialTheme.spacing.compactPadding),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            if (playable && player != null) {
                VoiceNoteBubble(
                    attachment = attachment,
                    player = player,
                    progress = progress,
                    transfersRun = transfersRun,
                    speed = voiceSpeed,
                    read = read,
                    onRetry = onRetry,
                    onPlayed = onPlayed,
                    onSpeed = onVoiceSpeed,
                )
                // An audio file someone chose to send can still be saved; a voice message is heard.
                if (attachment.voiceNote == null && attachment.state == ChatAttachment.State.AVAILABLE) FileRow(attachment, onSave)
            } else when (attachment.state) {
                ChatAttachment.State.AVAILABLE -> {
                    if (attachment.mediaType.startsWith("image/")) ImagePreview(attachment, read)
                    FileRow(attachment, onSave)
                }
                ChatAttachment.State.PENDING, ChatAttachment.State.FETCHING -> if (!transfersRun) {
                    if (attachment.mediaType.startsWith("image/")) ThumbHashPreview(attachment)
                    StatusRow(Icons.Default.CloudOff, stringResource(Res.string.file_not_in_this_version, appName()), attachment.filename)
                } else {
                    if (attachment.mediaType.startsWith("image/")) ThumbHashPreview(attachment)
                    StatusRow(Icons.Default.HourglassEmpty, stringResource(Res.string.file_fetching), attachment.filename)
                    val total = progress?.bytesTotal ?: 0L
                    if (total > 0) {
                        LinearProgressIndicator(
                            progress = { (progress!!.bytesDone.toFloat() / total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                ChatAttachment.State.UNAVAILABLE -> {
                    if (attachment.mediaType.startsWith("image/")) ThumbHashPreview(attachment)
                    StatusRow(Icons.Default.CloudOff, stringResource(Res.string.file_waiting_for_sender), attachment.filename)
                    TextButton(onClick = onRetry) { Text(stringResource(Res.string.try_again)) }
                }
                ChatAttachment.State.FAILED -> {
                    StatusRow(Icons.Default.ErrorOutline, stringResource(Res.string.file_did_not_match), attachment.filename, isError = true)
                }
            }

            if (attachment.isOwn) SenderStatus(attachment, progress)
        }
    }
}

@Composable
private fun ImagePreview(attachment: ChatAttachment, read: suspend (ChatAttachment) -> ByteArray?) {
    var bytes by remember(attachment.localPath) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(attachment.localPath) { bytes = read(attachment) }
    // Until the file is read off the disk, the same preview it had while it was fetched.
    if (bytes == null) ThumbHashPreview(attachment)
    bytes?.let { image ->
        AsyncImage(
            model = image,
            // The file's own name is what the person chose to send, and all it says about itself.
            contentDescription = attachment.filename,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = MAX_IMAGE_HEIGHT)
                .clip(MaterialTheme.shapes.small),
        )
    }
}

/**
 * The image's ThumbHash, when the message carried one: a few dozen bytes drawn as a 32-pixel
 * picture and scaled up smoothly, which is what makes it a blur. Sized by the message's `dim` when
 * it has one, and by the hash's own shape otherwise. Nothing is drawn for a hash that does not
 * decode; it is a hint, and the status below says what is happening either way.
 */
@Composable
private fun ThumbHashPreview(attachment: ChatAttachment) {
    val thumbhash = attachment.thumbhash ?: return
    // A hint from a peer: one that does not decode, or will not draw, draws nothing.
    val preview = remember(thumbhash) { runCatching { ThumbHash.decode(thumbhash)?.toImageBitmap() }.getOrNull() } ?: return
    val ratio = remember(attachment.dim, preview) {
        (aspectRatioOf(attachment.dim) ?: (preview.width.toFloat() / preview.height)).takeIf { it.isFinite() && it > 0f }
    } ?: return
    Image(
        bitmap = preview,
        contentDescription = Decorative,
        contentScale = ContentScale.Crop,
        filterQuality = FilterQuality.High,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = MAX_IMAGE_HEIGHT)
            .aspectRatio(ratio)
            .clip(MaterialTheme.shapes.small),
    )
}

/** `dim`'s `<width>x<height>` as a ratio, or null when it is not one. */
internal fun aspectRatioOf(dim: String?): Float? {
    val (w, h) = dim?.split('x')?.takeIf { it.size == 2 }?.map { it.trim().toIntOrNull() } ?: return null
    if (w == null || h == null || w <= 0 || h <= 0) return null
    return (w.toFloat() / h).takeIf { it in 0.05f..20f }
}

/** The decoded pixels as a bitmap, one point each, for the image to scale. */
internal fun ThumbHash.Image.toImageBitmap(): ImageBitmap {
    val bitmap = ImageBitmap(width, height)
    val canvas = Canvas(bitmap)
    val paint = Paint()
    for (y in 0 until height) {
        for (x in 0 until width) {
            val i = (y * width + x) * 4
            // m3-color-exempt: these are the pixels of a picture of the image being fetched,
            // decoded from its hash; no role in the scheme stands for a photograph's colours.
            paint.color = Color(rgba[i].toInt() and 0xFF, rgba[i + 1].toInt() and 0xFF, rgba[i + 2].toInt() and 0xFF, rgba[i + 3].toInt() and 0xFF)
            canvas.drawRect(Rect(x.toFloat(), y.toFloat(), x + 1f, y + 1f), paint)
        }
    }
    return bitmap
}

@Composable
private fun FileRow(attachment: ChatAttachment, onSave: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
    ) {
        Icon(Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = Decorative)
        Text(
            text = attachment.filename,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onSave) { Text(stringResource(Res.string.save_file)) }
    }
}

@Composable
private fun StatusRow(icon: androidx.compose.ui.graphics.vector.ImageVector, status: String, filename: String, isError: Boolean = false) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
    ) {
        Icon(
            icon,
            contentDescription = Decorative,
            tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = filename, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What the sender sees: who is connected to its torrent now, and its server copy (D13, D8). */
@Composable
private fun SenderStatus(attachment: ChatAttachment, progress: TorrentProgress?) {
    val lines = buildList {
        if (attachment.infoHash != null && attachment.seedingEndsAt != null) {
            add(Icons.Default.CloudDone to stringResource(Res.string.file_peers_connected, progress?.peers ?: 0))
        }
        when {
            attachment.blossomFailed -> add(Icons.Default.CloudOff to stringResource(Res.string.file_server_copy_failed))
            attachment.blossomUrl != null -> add(Icons.Default.CloudDone to stringResource(Res.string.file_server_copy))
        }
    }
    lines.forEach { (icon, text) ->
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
        ) {
            Icon(icon, contentDescription = Decorative, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text = text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A bubble's file is no wider than a phone's column of text, and an image no taller than half a screen. */
private val MAX_WIDTH = 320.dp
private val MAX_IMAGE_HEIGHT = 320.dp
