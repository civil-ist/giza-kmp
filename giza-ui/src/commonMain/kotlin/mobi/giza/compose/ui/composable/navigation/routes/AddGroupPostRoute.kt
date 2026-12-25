package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * The composer that proposes a post for the group's quorum to sign as itself; or, with
 * [confederationId], for a confederation the group of [chatRoomId] is in to sign, opened from its
 * screen (docs/confederation-room-removal.md, D9).
 */
@Serializable
data class AddGroupPostRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String, // TODO: have this as a publicKey
    val relayHint: String?,
    val confederationId: String? = null,
    /** A stored nsec to post as, by its secret id (docs/group-stored-secrets.md, D8). */
    val signAs: String? = null,
): Route()
