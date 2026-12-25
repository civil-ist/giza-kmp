package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

@Serializable
data class GroupSharesRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
    val relayHint: String? = null,
) : Route()
