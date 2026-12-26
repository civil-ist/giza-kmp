package mobi.giza.compose.ui.composable.navigation.routes

import kotlinx.serialization.Serializable
import mobi.giza.compose.ui.view.state.StorageIntegrityFailureKind

/**
 * Multiplatform `navigation-compose` has no built-in `NavType` for enum arguments, so [kindName]
 * travels as a `String` (matching `MemberActionUnavailableRoute`) and decodes back via [failureKind].
 */
@Serializable
data class StorageIntegrityErrorRoute(
    val kindName: String,
    val detail: String? = null,
) : Route() {
    constructor(
        kind: StorageIntegrityFailureKind,
        detail: String? = null,
    ) : this(kindName = kind.name, detail = detail)

    val failureKind: StorageIntegrityFailureKind
        get() = StorageIntegrityFailureKind.entries.firstOrNull { it.name == kindName }
            ?: StorageIntegrityFailureKind.STATE_ROLLBACK
}
