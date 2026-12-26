package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** The form for proposing a confederation of groups. docs/confederation.md, Phase 6. */
@Serializable
data class ProposeConfederationRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
): Route()
