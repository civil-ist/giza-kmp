package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

@Serializable
data class ChatRoomMessagingRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String, // TODO: have this as a publicKey
    val relayHint: String?,
    /** A thread to open on top of the room, whose back returns to the room (docs/thread-screen.md, D5). */
    val threadRootEventId: String? = null,
): Route()