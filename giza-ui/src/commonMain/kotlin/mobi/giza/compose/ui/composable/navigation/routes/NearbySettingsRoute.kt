package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** An identity's nearby-messaging settings. docs/bluetooth-mesh.md, Phase 7. */
@Serializable
data class NearbySettingsRoute(
    val activeUserPublicKey: String,
): Route()
