package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import mobi.giza.compose.network.RemoteMediaPolicy
import mobi.giza.compose.network.RemoteMediaPreferences
import mobi.giza.compose.ui.theme.ConformancePreviews
import mobi.giza.compose.ui.theme.spacing

@Composable
fun ProfileAvatar(
    size: Dp = 55.dp,
    shape: Shape = CircleShape,
    profile: mobi.giza.compose.database.model.Profile
) {
    ProfileAvatar(
        size = size,
        shape = shape,
        profile = profile,
        publicKey = profile.publicKey
    )
}

@Composable
fun ProfileAvatar(
    size: Dp = 55.dp,
    shape: Shape = CircleShape,
    publicKey: String,
    profile: mobi.giza.compose.database.model.Profile?
) {
    ProfileAvatar(
        size = size,
        shape = shape,
        publicKey = publicKey,
        picture = profile?.picture,
        name = profile?.displayName
    )
}

internal fun resolveProfilePictureUrl(
    picture: String?,
    prefs: RemoteMediaPreferences,
): String? = if (prefs.autoLoadProfileAvatars) {
    RemoteMediaPolicy.validateRemoteMediaUrlOrNull(picture)
} else {
    null
}

/**
 * The same avatar for a subject that has no `Profile` row.
 *
 * The picture and the name are all this ever wanted from a profile, so they are
 * what it takes.
 *
 * [name] only reaches the content description. Valid HTTPS profile photos load by default;
 * the deterministic Jdenticon identicon derived from [publicKey] renders as the fallback
 * when no picture is set, while loading, on load failure, or when `autoLoadProfileAvatars`
 * is turned off.
 */
@Composable
fun ProfileAvatar(
    size: Dp = 55.dp,
    shape: Shape = CircleShape,
    publicKey: String,
    picture: String?,
    name: String? = null
) {
    val modifier = Modifier.size(size).clip(shape = shape)
    val identiconPainter = rememberIdenticonPainter(seed = publicKey)
    val contentDescription = when {
        !name.isNullOrBlank() -> "Profile picture for $name"
        publicKey.isNotBlank() -> "Profile picture for $publicKey"
        else -> "Profile picture"
    }

    val mediaPrefs by RemoteMediaPolicy.preferences.collectAsState()
    val safePicture = resolveProfilePictureUrl(picture, mediaPrefs)

    if (safePicture == null) {
        Image(
            painter = identiconPainter,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    } else {
        AsyncImage(
            model = safePicture,
            modifier = modifier,
            contentDescription = contentDescription,
            placeholder = identiconPainter,
            fallback = identiconPainter,
            error = identiconPainter,
            contentScale = ContentScale.Crop
        )
    }
    // TODO: Show if we follow user...
    // TODO: Show cards...
}

@ConformancePreviews
@Composable
fun ProfileAvatarPreview() {
    mobi.giza.compose.ui.theme.GizaTheme {
        Surface(
            modifier = Modifier.padding(MaterialTheme.spacing.space250)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
            ) {
                ProfileAvatar(
                    publicKey = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d",
                    picture = null,
                    name = "Frank Talk",
                )
                ProfileAvatar(
                    publicKey = "82341f882b6eabcd2ba7f1ef90aad961cf074af15b9ef44a09f9d2a8fbfbe6a2",
                    picture = null,
                )
                ProfileAvatar(
                    publicKey = "fa984bd7dbb282f07e16e7ae87b26a2a7b9b90b7246a44771f0cf5ae58018f52",
                    picture = null,
                )
            }
        }
    }
}