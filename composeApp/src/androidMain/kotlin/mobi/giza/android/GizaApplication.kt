package mobi.giza.android

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.utils.PlatformContext
import fr.acinq.phoenix.utils.preferences.GlobalPrefs

/** This datastore persists preferences across node ids. */
val Context.globalPrefs: DataStore<Preferences> by preferencesDataStore(name = "globalprefs")

class GizaApplication: Application() {
    private lateinit var globalPrefs: GlobalPrefs
    private lateinit var phoenixGlobal: PhoenixGlobal

    override fun onCreate() {
        super.onCreate()

        phoenixGlobal = PhoenixGlobal(PlatformContext(applicationContext))
        globalPrefs = GlobalPrefs(applicationContext.globalPrefs)
    }

    fun getGlobalPrefs(): GlobalPrefs {
        return globalPrefs
    }

    fun getPhoenixGlobal(): PhoenixGlobal {
        return phoenixGlobal
    }
}