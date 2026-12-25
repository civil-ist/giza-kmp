package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** The composer that stores a secret with the group (docs/group-stored-secrets.md). */
@Serializable
data class StoreGroupSecretRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
): Route()
