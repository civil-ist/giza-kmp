package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** An identity's call settings. docs/p2p-voice-calls.md, D1 and D4. */
@Serializable
data class CallSettingsRoute(
    val activeUserPublicKey: String,
): Route()
