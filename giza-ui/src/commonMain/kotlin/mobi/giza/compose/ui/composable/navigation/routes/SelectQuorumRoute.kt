package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * Final step of group creation: how many of the group have to agree. Everything
 * the earlier steps collected rides along, because the quorum is the ceremony's
 * threshold and the room is made together with the ceremony, so nothing can be
 * persisted before it is chosen.
 */
@Serializable
data class SelectQuorumRoute(
    val activeUserPublicKey: String,
    val name: String,
    val description: String? = null,
    val memberPublicKeys: List<String> = emptyList()
): Route()
