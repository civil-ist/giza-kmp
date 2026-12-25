package mobi.giza.compose.ui.composable.widgets.rendering

import mobi.giza.compose.ui.theme.spacing
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.ui.composable.navigation.routes.NostrEventDetailRoute
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.GizaTheme

// The composables that used to be members of `Profile`, which is a database model and belongs
// to the engine (docs/giza-library.md, Phase 2). Callers are unchanged: `x.RenderAsListItem()`
// reads the same as an extension.

@Composable
fun Profile.RenderAsListItem(
    activeUserPublicKey: String,
    onNavigateToEvent: (mobi.giza.compose.ui.composable.navigation.routes.Route) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(
            horizontal = MaterialTheme.spacing.space75,
            vertical = MaterialTheme.spacing.space50
        ),
        onClick = {
            onNavigateToEvent.invoke(
                NostrEventDetailRoute(
                    activeUserPublicKey = activeUserPublicKey,
                    nostrEventId
                )
            )
        }
    ) {
        ListItem(
            leadingContent = {
                ProfileAvatar(
                    publicKey = publicKey,
                    profile = this@RenderAsListItem
                )
            },
            headlineContent = {
                Text(
                    text = humanReadableNameOrPubkey(),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            supportingContent = {
                staticIdentifier()?.let { staticIdentifier ->
                    Text(
                        text = staticIdentifier,
                        style = MaterialTheme.typography.labelMedium,
                        color = ProfileColor.fromPublicKey(publicKey)
                    )
                }
            }
        )
    }
}

@ConformancePreviews
@Composable
fun ProfileRenderAsListItemPreview() {
    val profile = Profile(
        publicKey = "pubKey",
        displayName = "John Doe",
        nip05 = "john@doe.com",
        about = "I am the stone that the builder refused.",
        nostrEventId = "nostrEventId"
    )
    GizaTheme {
        Surface(
            modifier = Modifier.padding(MaterialTheme.spacing.space250)
        ) {
            profile.RenderAsListItem(
                activeUserPublicKey = "",
                onNavigateToEvent = {}
            )
        }
    }
}
