package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** Every confederation proposal naming a group, and the way into proposing one. docs/confederation.md, Phase 6. */
@Serializable
data class ConfederationsRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
): Route()
