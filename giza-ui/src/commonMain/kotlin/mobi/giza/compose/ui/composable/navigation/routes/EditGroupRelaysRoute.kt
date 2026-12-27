package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * The group's relay lists, edited as one sitting and proposed together: one signing
 * session over the lists that changed. Pushed from `GroupRelaysRoute` for a member
 * holding a share of the key; replaced by the session it opens.
 */
@Serializable
data class EditGroupRelaysRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String, // TODO: have this as a publicKey
    val relayHint: String?
): Route()
