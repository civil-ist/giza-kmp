package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

@Serializable
data class DevicesRoute(
    val activeUserPublicKey: String,
) : Route()

@Serializable
data class LinkDeviceRoute(
    val activeUserPublicKey: String,
    val incomingSessionId: String? = null,
) : Route()
