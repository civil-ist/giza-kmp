package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** A confederation's key ceremony, by the proposal it forms. docs/confederation.md, Phase 11. */
@Serializable
data class ConfederationRitualRoute(
    val activeUserPublicKey: String,
    val proposalId: String,
): Route()
