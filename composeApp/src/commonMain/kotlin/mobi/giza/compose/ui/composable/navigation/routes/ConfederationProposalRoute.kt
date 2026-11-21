package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** One confederation proposal, seen from one of the groups it names. docs/confederation.md, Phase 7. */
@Serializable
data class ConfederationProposalRoute(
    val activeUserPublicKey: String,
    val chatRoomId: String,
    val proposalId: String,
): Route()
