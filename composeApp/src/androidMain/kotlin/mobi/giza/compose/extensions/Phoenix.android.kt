package mobi.giza.compose.extensions

import mobi.giza.android.GizaApplication
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import kotlinx.coroutines.flow.Flow

actual fun getShowIntroFlow(phoenixGlobal: PhoenixGlobal): Flow<Boolean> {
    val machankuraApplication = phoenixGlobal.ctx.applicationContext as GizaApplication
    return machankuraApplication.getGlobalPrefs().getShowIntro
}

actual fun getGlobalPrefs(phoenixGlobal: PhoenixGlobal): GlobalPrefs {
    val machankuraApplication = phoenixGlobal.ctx.applicationContext as GizaApplication
    return machankuraApplication.getGlobalPrefs()
}