package mobi.giza.compose.ui.composable.widgets.profile

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Face5
import androidx.compose.material.icons.filled.FaceRetouchingOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import mobi.giza.compose.network.RemoteMediaPolicy
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.theme.ConformancePreviews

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

/**
 * The same avatar for a subject that has no `Profile` row.
 *
 * The picture and the name are all this ever wanted from a profile, so they are
 * what it takes.
 *
 * [name] only reaches the content description. The tint behind a missing picture
 * comes from [publicKey], which is what keeps the same subject the same colour
 * everywhere it appears.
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

    val tintColor = ProfileColor.fromPublicKey(
        publicKey
    )
    val mediaPrefs by RemoteMediaPolicy.preferences.collectAsState()
    val safePicture = if (mediaPrefs.autoLoadProfileAvatars) {
        RemoteMediaPolicy.validateRemoteMediaUrlOrNull(picture)
    } else {
        null
    }

    if (safePicture == null) {
        Icon(
            modifier = modifier,
            imageVector = Icons.Default.AccountCircle,
            tint = tintColor,
            contentDescription = "Profile picture",
        )
    } else {
        // Load image...
        val placeHolderGraphic =
            mobi.giza.compose.ui.composable.widgets.coil.forwardingPainter(
                painter = rememberVectorPainter(Icons.Default.Face5),
                colorFilter = ColorFilter.tint(tintColor)
            )

        val fallbackGraphic =
            mobi.giza.compose.ui.composable.widgets.coil.forwardingPainter(
                painter = rememberVectorPainter(Icons.Default.Face5),
                colorFilter = ColorFilter.tint(tintColor)
            )
        val errorGraphic =
            mobi.giza.compose.ui.composable.widgets.coil.forwardingPainter(
                painter = rememberVectorPainter(Icons.Default.FaceRetouchingOff),
                colorFilter = ColorFilter.tint(tintColor)
            )

        AsyncImage(
            model = safePicture,
            modifier = modifier,
            contentDescription = "Profile picture for ${name ?: publicKey}",
            placeholder = placeHolderGraphic,
            fallback = fallbackGraphic,
            error = errorGraphic,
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
            ProfileAvatar(
                publicKey = "hwgwefwase",
                profile = mobi.giza.compose.database.model.Profile(
                    publicKey = "",
                    nostrEventId = "referenced",
                    displayName = "Frank Talk",
                    picture = "pictureUrl"
                )
            )
        }
    }
}