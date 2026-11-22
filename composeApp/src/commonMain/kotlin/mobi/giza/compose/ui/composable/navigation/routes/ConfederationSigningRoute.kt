package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** One attempt by a confederation to sign an event. docs/confederation.md, Phase 15. */
@Serializable
data class ConfederationSigningRoute(
    val activeUserPublicKey: String,
    val attemptId: String,
): Route()
