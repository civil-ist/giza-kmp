package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

@Serializable
data class KeyPackageManagementRoute(
    val activeUserPublicKey: String,
    val nostrEventId: String,
): Route()