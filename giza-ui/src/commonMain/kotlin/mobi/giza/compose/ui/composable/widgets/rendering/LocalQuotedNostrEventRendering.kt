package mobi.giza.compose.ui.composable.widgets.rendering

import mobi.giza.compose.ui.theme.spacing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.QuotedRelation
import mobi.giza.compose.database.model.intermdiate.LocalQuotedNostrEvent
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.ui.composable.widgets.content.RichContent
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.GizaTheme

// The composables that used to be members of `LocalQuotedNostrEvent`, which is a database model and belongs
// to the engine (docs/giza-library.md, Phase 2). Callers are unchanged: `x.RenderNotePreview()`
// reads the same as an extension.

@Composable
fun LocalQuotedNostrEvent.RenderNotePreview(
    onNavigateToEvent: (HexKey) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(MaterialTheme.spacing.space125)
//                    .clickable(
//                    onClick = {
//                        onNavigateToEvent.invoke(profile.nostrEventId)
//                    }
//                )
            ,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125, Alignment.Start),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ProfileAvatar(
                publicKey = nostrEvent.pubKey,
                profile = profile
            )

            Column(
                modifier = Modifier.weight(1f)
            ){
                Text(
                    text = profile?.humanReadableNameOrPubkey() ?: nostrEvent.pubKey,
                    style = MaterialTheme.typography.bodyMedium
                )

                profile?.staticIdentifier()?.let { staticIdentifier ->
                    Text(
                        text = staticIdentifier,
                        style = MaterialTheme.typography.bodySmall,
                        color = mobi.giza.compose.ui.composable.widgets.profile.ProfileColor.fromProfile(profile ?: return@let)
                    )
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(
                horizontal = MaterialTheme.spacing.space125
            )
        ) {
            RichContent(
                nostrEvent = nostrEvent,
                localQuotedNostrEvent = null,
                mentionedProfiles = mentionedProfiles,
                onNavigateToEvent = onNavigateToEvent
            )
        }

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

@ConformancePreviews
@Composable
private fun LocalQuotedNostrEventPreview() {
    GizaTheme {
        Surface(
            modifier = Modifier.padding(MaterialTheme.spacing.space250)
        ) {
            LocalQuotedNostrEvent(
                nostrEvent = NostrEvent(
                    id = "1c7213118d4e17c6bad5c6b11125f005619bc3e43374affb9cd6483f665fd5e6",
                    content = "God is not in the habit of coming down from heaven to solve people’s problems on earth.",
                    pubKey = "e5e3ad0272d1fbeead8e439a4ad3453374ca4969c8d2be84025ba4ef8ae5a522",
                    kind = 0,
                    sig = "hexsig",
                    tags = emptyArray()
                ),
                quotedRelation = QuotedRelation(
                    quotingNostrEventId = "e5e3ad0272d1fbeead8e439a4ad3453374ca4969c8d2be84025ba4ef8ae5a520",
                    quotedProfilePublicKey = "e5e3ad0272d1fbeead8e439a4ad3453374ca4969c8d2be84025ba4ef8ae5a522",
                    quotedNostrEventId = "1c7213118d4e17c6bad5c6b11125f005619bc3e43374affb9cd6483f665fd5e6"
                ),
                profile = Profile(
                    publicKey = "e5e3ad0272d1fbeead8e439a4ad3453374ca4969c8d2be84025ba4ef8ae5a522",
                    nostrEventId = "referenced",
                    displayName = "Steve Biko"
                ),
            ).RenderNotePreview(
                onNavigateToEvent = {}
            )
        }
    }
}
