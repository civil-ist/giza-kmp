package mobi.giza.compose.extensions

import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import kotlinx.coroutines.flow.Flow


expect fun getShowIntroFlow(phoenixGlobal: PhoenixGlobal): Flow<Boolean>

expect fun getGlobalPrefs(phoenixGlobal: PhoenixGlobal): GlobalPrefs
