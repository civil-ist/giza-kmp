package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * @param withBackup whether the profile is made of a recovery code -- a backup to write
 *   down, attached to the profile -- or of a bare key. True from Landing, where the first
 *   profile on a device is the one with a backup to write down; false from the switcher,
 *   where wanting another profile is not wanting another thing to write down. See
 *   docs/multiple-profiles.md, Phase 5, and docs/recovery-code-v3.md, Phase 7.
 */
@Serializable
data class CreateProfileRoute(
    val withBackup: Boolean,
): Route()
