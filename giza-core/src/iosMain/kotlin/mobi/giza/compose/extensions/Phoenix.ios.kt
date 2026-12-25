package mobi.giza.compose.extensions

import fr.acinq.bitcoin.Chain
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.DataStoreManager
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import kotlinx.coroutines.flow.Flow

actual fun getShowIntroFlow(phoenixGlobal: PhoenixGlobal): Flow<Boolean> {
    return DataStoreManager(
        phoenixGlobal.ctx,
        Chain.Mainnet
    ).loadGlobalPrefsForWallet().getShowIntro
}

actual fun getGlobalPrefs(phoenixGlobal: PhoenixGlobal): GlobalPrefs {
    return DataStoreManager(
        phoenixGlobal.ctx,
        Chain.Mainnet
    ).loadGlobalPrefsForWallet()
}