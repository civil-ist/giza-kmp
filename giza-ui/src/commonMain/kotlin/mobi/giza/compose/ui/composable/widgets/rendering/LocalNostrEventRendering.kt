package mobi.giza.compose.ui.composable.widgets.rendering

import mobi.giza.compose.ui.theme.spacing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.intermdiate.LocalNostrEvent
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.ui.composable.widgets.content.RichContent
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar

// The composables that used to be members of `LocalNostrEvent`, which is a database model and belongs
// to the engine (docs/giza-library.md, Phase 2). Callers are unchanged: `x.RenderNotePreview()`
// reads the same as an extension.

@Composable
fun LocalNostrEvent.RenderNotePreview(
    onNavigateToEvent: (HexKey) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space150),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val profile = profile

            ProfileAvatar(
                profile = profile,
                publicKey = nostrEvent.pubKey
            )

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = profile?.displayName ?: profile?.userName ?: nostrEvent.pubKey,
                    style = MaterialTheme.typography.labelLarge
                )

                profile?.nip05?.let {
                    Text(
                        text = profile.nip05 ?: "",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
        RichContent(
            modifier = Modifier.fillMaxWidth().padding(
                horizontal = MaterialTheme.spacing.space250
            ),
            style = MaterialTheme.typography.labelSmall,
            nostrEvent = nostrEvent,
            localQuotedNostrEvent = localQuotedNostrEvent,
            mentionedProfiles = mentionedProfiles,
            onNavigateToEvent = onNavigateToEvent
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space250),
            horizontalArrangement = Arrangement.Start
        ) {
            Text(
                text = nostrEvent.createdAt.toFormattedTimeAndDateString(),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}
