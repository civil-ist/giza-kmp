package mobi.giza.compose.ui.view.state

import mobi.giza.compose.database.model.MarmotKeyPackageBundle

sealed interface KeyPackageManagementUIState {
    data class Loaded(
        val keyPackageBundles: List<MarmotKeyPackageBundle>
    ): KeyPackageManagementUIState

    data object Error: KeyPackageManagementUIState
    data object NotFound: KeyPackageManagementUIState
    data object Loading: KeyPackageManagementUIState
}

