package mobi.giza.compose.ui.composable.widgets.chat

import mobi.giza.compose.ui.platform.appName
import mobi.giza.compose.nostr.DeliveryReceipt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.nostr.DeliveryStatus
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.notes_to_self_info_explanation
import mobi.giza.compose.resources.message_delivered
import mobi.giza.compose.resources.message_delivered_to_n_of_m
import mobi.giza.compose.resources.message_info
import mobi.giza.compose.resources.message_info_explanation
import mobi.giza.compose.resources.message_info_no_recipients
import mobi.giza.compose.resources.message_info_received_at
import mobi.giza.compose.resources.message_info_recipients
import mobi.giza.compose.resources.message_info_sent_at
import mobi.giza.compose.resources.message_info_when
import mobi.giza.compose.resources.message_not_sent
import mobi.giza.compose.resources.message_sending
import mobi.giza.compose.resources.message_sent
import mobi.giza.compose.resources.recipient_cited_it
import mobi.giza.compose.resources.recipient_inbox_unknown
import mobi.giza.compose.resources.recipient_reacted
import mobi.giza.compose.resources.recipient_sent_receipt
import mobi.giza.compose.resources.recipient_received_nearby
import mobi.giza.compose.resources.recipient_replied
import mobi.giza.compose.resources.relay_accepted
import mobi.giza.compose.resources.relay_no_answer
import mobi.giza.compose.resources.relay_refused
import mobi.giza.compose.resources.relay_sending
import mobi.giza.compose.resources.relays
import mobi.giza.compose.resources.send_again
import mobi.giza.compose.ui.composable.widgets.EmptyState
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * When a message was sent, and when it reached this device if that was later
 * (docs/message-timestamps.md, Phase 4); and, for one this device sent, where it has got to, for
 * each person it was for and each relay it went to (docs/delivery-receipts.md, Phase 5).
 * Everything it shows is already in [message], so it has no loading or error state of its own: it
 * is loaded, or it has no recipients to show.
 */
@Composable
fun MessageInfoSheet(
    message: LocalChatMessage,
    nameFor: (HexKey) -> String,
    onSendAgain: () -> Unit,
    onDismiss: () -> Unit,
    isNotesToSelf: Boolean = false,
    /** Recipients whose inbox this device has not found (docs/nip17-inbox-routing.md, Phase 6). */
    recipientsWithoutInbox: Set<HexKey> = emptySet(),
) {
    ModalBottomSheet(onDismiss = onDismiss) {
        MessageInfoSheetContent(
            message = message,
            nameFor = nameFor,
            onSendAgain = onSendAgain,
            isNotesToSelf = isNotesToSelf,
            recipientsWithoutInbox = recipientsWithoutInbox,
        )
    }
}

/** The sheet's body, apart from the sheet, so it can be rendered on its own. */
@Composable
internal fun MessageInfoSheetContent(
    message: LocalChatMessage,
    nameFor: (HexKey) -> String,
    onSendAgain: () -> Unit,
    isNotesToSelf: Boolean = false,
    recipientsWithoutInbox: Set<HexKey> = emptySet(),
) {
    val status = message.deliveryStatus
    val line = message.chatMessage
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
    ) {
        Text(stringResource(Res.string.message_info), style = MaterialTheme.typography.titleMedium)

        // The bubble shows the one time, the sent time; this is where arriving late is said.
        Text(stringResource(Res.string.message_info_when), style = MaterialTheme.typography.titleSmall)
        ListItem(
            headlineContent = { Text(stringResource(Res.string.message_info_sent_at, line.createdAt.toFormattedTimeAndDateString())) },
            supportingContent = if (MessageTime.arrivedLate(line.createdAt, line.savedAt)) {
                { Text(stringResource(Res.string.message_info_received_at, line.savedAt.toFormattedTimeAndDateString())) }
            } else {
                null
            },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        )

        // Somebody else's message has no delivery for this device to follow.
        if (!line.isUserMessage) return@Column

        ListItem(
            headlineContent = { Text(if (isNotesToSelf) notesStatusText(status) else statusText(status)) },
            supportingContent = (status as? DeliveryStatus.Sent)?.takeIf { it.total > 1 }?.let { sent ->
                { Text(stringResource(Res.string.message_delivered_to_n_of_m, sent.confirmed, sent.total)) }
            },
            leadingContent = { DeliveryStatusIcon(status, isNotesToSelf = isNotesToSelf) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        )
        if (status == DeliveryStatus.NotSent) {
            FilledTonalButton(onClick = onSendAgain) { Text(stringResource(Res.string.send_again)) }
        }

        // A note to self has nobody to list: where it is saved is the relays below (D6).
        if (!isNotesToSelf) Text(stringResource(Res.string.message_info_recipients), style = MaterialTheme.typography.titleSmall)
        val legs = message.recipientLegs
        if (isNotesToSelf) {
            // Nothing: the relays say it all.
        } else if (legs.isEmpty()) {
            EmptyState(message = stringResource(Res.string.message_info_no_recipients, appName()))
        } else {
            legs.forEach { (recipient, leg) ->
                ListItem(
                    headlineContent = { Text(nameFor(recipient.recipientPublicKey)) },
                    supportingContent = {
                        Column {
                            Text(legText(leg, recipient.confirmedByKind))
                            // Sent to the default DM relays alone, and on to their inbox once found.
                            if (recipient.recipientPublicKey in recipientsWithoutInbox) {
                                Text(
                                    stringResource(Res.string.recipient_inbox_unknown),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    trailingContent = { DeliveryStatusIcon(leg.asStatus()) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                )
            }
        }

        val relayRows = relayRows(message.recipientAttempts)
        if (relayRows.isNotEmpty()) {
            Text(stringResource(Res.string.relays), style = MaterialTheme.typography.titleSmall)
            relayRows.forEach { (relay, attempt) ->
                ListItem(
                    headlineContent = { Text(relay) },
                    supportingContent = { Text(attemptText(attempt)) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                )
            }
        }

        Text(
            stringResource(if (isNotesToSelf) Res.string.notes_to_self_info_explanation else Res.string.message_info_explanation, appName()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * One row a relay: what the best of its attempts came to. A relay that took one recipient's copy
 * and is still trying another's reads as accepted -- the sheet's recipient rows say who is waiting.
 */
internal fun relayRows(attempts: List<BroadcastNostrEventRequest>): List<Pair<String, String>> =
    attempts.groupBy { it.relayURL }
        .map { (relay, tried) -> relay to tried.map { it.status }.maxBy(::rank) }
        .sortedWith(compareByDescending<Pair<String, String>> { rank(it.second) }.thenBy { it.first })

private fun rank(status: String): Int = when (status) {
    BroadcastStatus.PUBLISHED -> 3
    BroadcastStatus.PENDING, BroadcastStatus.PROCESSING -> 2
    BroadcastStatus.FAILED -> 1
    else -> 0
}

@Composable
private fun statusText(status: DeliveryStatus): String = when (status) {
    DeliveryStatus.Sending -> stringResource(Res.string.message_sending)
    is DeliveryStatus.Sent -> stringResource(Res.string.message_sent)
    DeliveryStatus.Delivered -> stringResource(Res.string.message_delivered)
    DeliveryStatus.NotSent -> stringResource(Res.string.message_not_sent)
}

@Composable
private fun legText(leg: DeliveryStatus.Leg, confirmedByKind: Int?): String = when (leg) {
    DeliveryStatus.Leg.SENDING -> stringResource(Res.string.message_sending)
    DeliveryStatus.Leg.SENT -> stringResource(Res.string.message_sent)
    DeliveryStatus.Leg.NOT_SENT -> stringResource(Res.string.message_not_sent)
    DeliveryStatus.Leg.CONFIRMED -> when (confirmedByKind) {
        7 -> stringResource(Res.string.recipient_reacted)
        9, 14, 15 -> stringResource(Res.string.recipient_replied)
        DeliveryReceipt.KIND -> stringResource(Res.string.recipient_sent_receipt)
        mobi.giza.compose.mesh.carrier.MeshCarrier.ACK_EVIDENCE_KIND -> stringResource(Res.string.recipient_received_nearby)
        else -> stringResource(Res.string.recipient_cited_it)
    }
}

@Composable
private fun attemptText(status: String): String = when (status) {
    BroadcastStatus.PUBLISHED -> stringResource(Res.string.relay_accepted)
    BroadcastStatus.PENDING, BroadcastStatus.PROCESSING -> stringResource(Res.string.relay_sending)
    BroadcastStatus.FAILED -> stringResource(Res.string.relay_no_answer)
    else -> stringResource(Res.string.relay_refused)
}

private fun DeliveryStatus.Leg.asStatus(): DeliveryStatus = when (this) {
    DeliveryStatus.Leg.SENDING -> DeliveryStatus.Sending
    DeliveryStatus.Leg.SENT -> DeliveryStatus.Sent(confirmed = 0, total = 1)
    DeliveryStatus.Leg.CONFIRMED -> DeliveryStatus.Delivered
    DeliveryStatus.Leg.NOT_SENT -> DeliveryStatus.NotSent
}
