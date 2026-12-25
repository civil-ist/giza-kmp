package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * One stored secret: for an nsec, its proposals and what it signed; for anything else, its
 * recoveries (docs/group-stored-secrets.md).
 */
@Serializable
data class GroupSecretRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
    val secretId: String,
): Route()
