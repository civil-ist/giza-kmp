package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * A formed confederation, seen from one of its member groups: its profile, its groups and the
 * changes to its profile (docs/confederation-profile.md, D1). [chatRoomId] is the group's room it
 * was opened from, which is the group a change made here is proposed from.
 */
@Serializable
data class ConfederationRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
    val confederationId: String,
): Route()

/** The form for a change to a confederation's profile, proposed by one of its groups (D2). */
@Serializable
data class EditConfederationProfileRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
    val confederationId: String,
): Route()

/** One proposed change to a confederation's profile, and this group's answer to it (D3). */
@Serializable
data class ConfederationProfileChangeRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
    val changeId: String,
): Route()
