package mobi.giza.compose.ui.view.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import fr.acinq.phoenix.PhoenixGlobal
import kotlinx.coroutines.flow.Flow


class SovereignWalletStartupViewModel(
    val phoenixGlobal: PhoenixGlobal
): ViewModel() {
    fun getShowIntroFlow(): Flow<Boolean> {
        return mobi.giza.compose.extensions.getShowIntroFlow(phoenixGlobal)
    }

    companion object {
        fun factory(
            phoenixGlobal: PhoenixGlobal,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SovereignWalletStartupViewModel(
                    phoenixGlobal = phoenixGlobal,
                )
            }
        }
    }


}