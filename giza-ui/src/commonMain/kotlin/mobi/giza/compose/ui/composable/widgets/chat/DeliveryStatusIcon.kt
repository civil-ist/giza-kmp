package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import mobi.giza.compose.nostr.DeliveryStatus
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.notes_to_self_not_saved
import mobi.giza.compose.resources.notes_to_self_saved
import mobi.giza.compose.resources.notes_to_self_saving
import mobi.giza.compose.resources.message_delivered
import mobi.giza.compose.resources.message_not_sent
import mobi.giza.compose.resources.message_sending
import mobi.giza.compose.resources.message_sent
import org.jetbrains.compose.resources.stringResource

/**
 * The mark beside the time of a message this device sent (docs/delivery-receipts.md, D1). The
 * text beside it is only the time, so each mark carries its state as its description.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DeliveryStatusIcon(status: DeliveryStatus, modifier: Modifier = Modifier, isNotesToSelf: Boolean = false) {
    // A change of state fades through; nothing moves, so reduced motion keeps it as it is.
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    AnimatedContent(
        targetState = status,
        modifier = modifier,
        contentKey = { it::class },
        transitionSpec = { fadeIn(effects) togetherWith fadeOut(effects) },
        label = "delivery status",
    ) { shown -> DeliveryStatusMark(shown, isNotesToSelf) }
}

@Composable
private fun DeliveryStatusMark(status: DeliveryStatus, isNotesToSelf: Boolean) {
    val (icon, description) = when (status) {
        DeliveryStatus.Sending -> Icons.Default.Schedule to stringResource(Res.string.message_sending)
        is DeliveryStatus.Sent -> Icons.Default.Done to stringResource(Res.string.message_sent)
        DeliveryStatus.Delivered -> Icons.Default.DoneAll to stringResource(Res.string.message_delivered)
        DeliveryStatus.NotSent -> Icons.Default.ErrorOutline to stringResource(Res.string.message_not_sent)
    }.let { (icon, description) -> icon to if (isNotesToSelf) notesStatusText(status) else description }
    Icon(
        icon,
        contentDescription = description,
        // The size of the hourglass beside it, which follows the time's text size.
        modifier = Modifier.size(MaterialTheme.typography.labelSmall.lineHeight.value.dp),
        tint = if (status == DeliveryStatus.NotSent) MaterialTheme.colorScheme.error else LocalContentColor.current,
    )
}

/**
 * A note to self's state in its own words (docs/notes-to-self.md, D6): there is nobody to deliver it
 * to, so the most it can be is saved -- a relay accepted it.
 */
@Composable
internal fun notesStatusText(status: DeliveryStatus): String = when (status) {
    DeliveryStatus.Sending -> stringResource(Res.string.notes_to_self_saving)
    is DeliveryStatus.Sent, DeliveryStatus.Delivered -> stringResource(Res.string.notes_to_self_saved)
    DeliveryStatus.NotSent -> stringResource(Res.string.notes_to_self_not_saved)
}
