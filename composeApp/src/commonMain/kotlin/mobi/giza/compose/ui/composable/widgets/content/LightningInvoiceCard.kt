package mobi.giza.compose.ui.composable.widgets.content

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.lightning_invoice
import mobi.giza.compose.resources.open_in_a_wallet_app
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * A Lightning invoice in a note, handed to the device's own wallet app.
 *
 * Giza keeps no wallet (docs/giza-wallet-removal.md, W3), so it neither decodes an
 * invoice nor pays one: decoding needs lightning-kmp, which Giza no longer depends on
 * for anything else, and paying from the card was never wired up. What it can do is
 * say this is an invoice rather than a run of letters, and open it as a `lightning:`
 * link for whatever wallet the device has.
 */
@Composable
internal fun LightningInvoiceCard(invoice: String) {
    val uriHandler = LocalUriHandler.current

    OutlinedCard(modifier = Modifier.fillMaxWidth().padding(vertical = MaterialTheme.spacing.space50)) {
        Row(
            modifier = Modifier.padding(horizontal = MaterialTheme.spacing.space150, vertical = MaterialTheme.spacing.space125),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Bolt, contentDescription = Decorative, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(MaterialTheme.spacing.space125))
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(Res.string.lightning_invoice),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = invoice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
            // No wallet app is a normal state on a desktop, and not an error worth more
            // than doing nothing.
            TextButton(onClick = { runCatching { uriHandler.openUri("lightning:$invoice") } }) {
                Text(stringResource(Res.string.open_in_a_wallet_app))
            }
        }
    }
}
