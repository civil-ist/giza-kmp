package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/**
 * Provision and manage Hermes agents through `hermes-profiles-http` (NIP-98 authenticated).
 * When opened from a group room, [groupChatRoomId] pre-populates the creation form with
 * that room's ID and enables direct "Invite to group" actions on provisioned agents.
 */
@Serializable
data class HermesProfilesRoute(
    val activeUserPublicKey: String,
    val groupChatRoomId: String? = null,
    val prefillAllowedUsersCsv: String = "",
    val prefillRelaysCsv: String = "",
    val relayHint: String? = null,
) : Route()
