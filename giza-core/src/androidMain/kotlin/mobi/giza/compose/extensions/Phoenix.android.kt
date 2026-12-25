package mobi.giza.compose.extensions

import mobi.giza.compose.identity.AndroidGlobalPrefs
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import kotlinx.coroutines.flow.Flow

actual fun getShowIntroFlow(phoenixGlobal: PhoenixGlobal): Flow<Boolean> {
    return AndroidGlobalPrefs.of(phoenixGlobal.ctx.applicationContext).getShowIntro
}

actual fun getGlobalPrefs(phoenixGlobal: PhoenixGlobal): GlobalPrefs {
    return AndroidGlobalPrefs.of(phoenixGlobal.ctx.applicationContext)
}