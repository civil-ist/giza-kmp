package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** An identity's link preview switch. docs/link-previews.md, Phase 5. */
@Serializable
data class LinkPreviewSettingsRoute(
    val activeUserPublicKey: String,
): Route()
