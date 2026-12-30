package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** Everyone nearby who is not a contact, and the conversations with them. docs/bluetooth-mesh.md, D14. */
@Serializable
data class NearbyPeopleRoute(
    val activeUserPublicKey: String,
): Route()

/** One conversation with a bitchat user, by fingerprint. docs/bluetooth-mesh.md, D14. */
@Serializable
data class BitchatConversationRoute(
    val activeUserPublicKey: String,
    val fingerprint: String,
): Route()

/** The public channel everyone nearby shares. docs/bluetooth-mesh.md, D15. */
@Serializable
data class NearbyRoomRoute(
    val activeUserPublicKey: String,
): Route()
