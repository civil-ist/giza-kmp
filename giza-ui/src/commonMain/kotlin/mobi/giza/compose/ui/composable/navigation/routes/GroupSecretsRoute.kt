package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** The secrets stored with a group, for its holders (docs/group-stored-secrets.md). */
@Serializable
data class GroupSecretsRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
): Route()
