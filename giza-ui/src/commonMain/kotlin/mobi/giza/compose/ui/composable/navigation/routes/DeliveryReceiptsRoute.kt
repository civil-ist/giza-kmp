package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable

/** An identity's delivery receipts switch. docs/delivery-receipts.md, Phase 7e. */
@Serializable
data class DeliveryReceiptsRoute(
    val activeUserPublicKey: String,
): Route()
