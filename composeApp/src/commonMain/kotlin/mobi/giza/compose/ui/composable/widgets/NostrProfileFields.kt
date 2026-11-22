package mobi.giza.compose.ui.composable.widgets

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.BottomAppBarDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import mobi.giza.compose.nostr.GroupNostrProfile
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.about
import mobi.giza.compose.resources.eg_a_group_translating_hard_books
import mobi.giza.compose.resources.eg_group_example_com
import mobi.giza.compose.resources.eg_https_example_com
import mobi.giza.compose.resources.eg_https_example_com_group_png
import mobi.giza.compose.resources.eg_translation_collective
import mobi.giza.compose.resources.name
import mobi.giza.compose.resources.nostr_address
import mobi.giza.compose.resources.picture_url
import mobi.giza.compose.resources.website
import org.jetbrains.compose.resources.stringResource

/**
 * The five fields of a nostr profile a group or a confederation edits here: what the group's form
 * and the confederation's share (docs/confederation-profile.md, D2), so they cannot drift apart.
 *
 * Seeded from the profile already signed, so the form is an edit of it, and saved as typed, so a
 * rotation keeps the edits. [template] turns them into the kind:0 to sign, built on the newest
 * profile so a field this form does not offer is carried across (`GroupNostrProfile.template`).
 */
class NostrProfileFieldStates(
    val name: TextFieldState,
    val about: TextFieldState,
    val picture: TextFieldState,
    val website: TextFieldState,
    val nip05: TextFieldState,
) {
    fun template(latest: GroupNostrProfile?): EventTemplate<MetadataEvent> = GroupNostrProfile.template(
        latest = latest,
        name = name.text.toString().trim(),
        about = about.text.toString().trim(),
        picture = picture.text.toString().trim(),
        website = website.text.toString().trim(),
        nip05 = nip05.text.toString().trim(),
    )
}

@Composable
fun rememberNostrProfileFieldStates(profile: GroupNostrProfile?): NostrProfileFieldStates = NostrProfileFieldStates(
    name = rememberTextFieldState(profile?.name() ?: ""),
    about = rememberTextFieldState(profile?.about() ?: ""),
    picture = rememberTextFieldState(profile?.picture() ?: ""),
    website = rememberTextFieldState(profile?.website() ?: ""),
    nip05 = rememberTextFieldState(profile?.nip05() ?: ""),
)

/** The five fields, in the order a profile reads. Each icon sits beside its label, so it is decorative. */
@Composable
fun NostrProfileFields(states: NostrProfileFieldStates) {
    NostrProfileField(
        state = states.name,
        icon = Icons.Default.Title,
        label = stringResource(Res.string.name),
        placeholder = stringResource(Res.string.eg_translation_collective),
    )
    NostrProfileField(
        state = states.about,
        icon = Icons.AutoMirrored.Filled.Notes,
        label = stringResource(Res.string.about),
        placeholder = stringResource(Res.string.eg_a_group_translating_hard_books),
        // The one field with prose in it, and the only one a single line would truncate while it
        // was being typed.
        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
    )
    NostrProfileField(
        state = states.picture,
        icon = Icons.Default.Image,
        label = stringResource(Res.string.picture_url),
        placeholder = stringResource(Res.string.eg_https_example_com_group_png),
    )
    NostrProfileField(
        state = states.website,
        icon = Icons.Default.Link,
        label = stringResource(Res.string.website),
        placeholder = stringResource(Res.string.eg_https_example_com),
    )
    NostrProfileField(
        state = states.nip05,
        icon = Icons.Default.AlternateEmail,
        label = stringResource(Res.string.nostr_address),
        placeholder = stringResource(Res.string.eg_group_example_com),
    )
}

/**
 * One field of the profile, in the shape the app's other forms use: the borderless outlined field
 * over the bottom bar's tint is four lines of colours apiece, and five copies of that is where a
 * divergence hides.
 */
@Composable
private fun NostrProfileField(
    state: TextFieldState,
    icon: ImageVector,
    label: String,
    placeholder: String,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.SingleLine,
) {
    OutlinedTextField(
        modifier = Modifier.fillMaxWidth().background(BottomAppBarDefaults.containerColor),
        state = state,
        lineLimits = lineLimits,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Color.Transparent,
            unfocusedBorderColor = Color.Transparent,
            disabledBorderColor = Color.Transparent,
        ),
        leadingIcon = { Icon(icon, contentDescription = Decorative) },
        label = { Text(text = label) },
        placeholder = { Text(text = placeholder) },
    )
}
