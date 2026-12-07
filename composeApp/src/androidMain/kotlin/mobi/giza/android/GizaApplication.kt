package mobi.giza.android

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.utils.PlatformContext
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import mobi.giza.android.background.BackgroundSyncWorker
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.ExperimentalFeatures
import mobi.giza.compose.GizaGlobal
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.identity.remote.Nip55AndroidBridge
import mobi.giza.compose.network.startPlatformNat64PrefixMonitoring

/** This datastore persists preferences across node ids. */
val Context.globalPrefs: DataStore<Preferences> by preferencesDataStore(name = "globalprefs")

class GizaApplication: Application() {
    private lateinit var globalPrefs: GlobalPrefs
    private lateinit var phoenixGlobal: PhoenixGlobal

    /**
     * The process's runtime. Here rather than in `MainActivity` because a process can start with
     * no activity -- a background sync, a notification's action -- and every one of those has to
     * find the same database and relay pool the screens use. Nothing in it starts until it is read.
     * docs/notifications-and-background-sync.md, D4.
     */
    lateinit var runtime: GizaRuntime
        private set

    override fun onCreate() {
        super.onCreate()

        // Nobody is looking until an activity says so. A process started for the background sync
        // has no activity at all, and the pass declines to run while the app is "visible".
        AppLifecycle.enteredBackground()
        Nip55AndroidBridge.init(applicationContext)
        val gizaPlatformContext = mobi.giza.compose.PlatformContext(applicationContext = applicationContext)
        startPlatformNat64PrefixMonitoring(gizaPlatformContext)

        phoenixGlobal = PhoenixGlobal(PlatformContext(applicationContext))
        globalPrefs = GlobalPrefs(applicationContext.globalPrefs)

        runtime = GizaRuntime.getOrCreate {
            GizaRuntime(
                gizaGlobal = GizaGlobal(
                    platformContext = gizaPlatformContext
                ),
                phoenixGlobal = phoenixGlobal,
            )
        }

        // Every launch, so a schedule lost to a cleared app or a reinstall comes back. KEEP leaves
        // one already there alone. docs/notifications-and-background-sync.md, Phase 10.
        if (ExperimentalFeatures.backgroundSync) {
            BackgroundSyncWorker.schedule(this)
        } else {
            BackgroundSyncWorker.cancel(this)
        }
    }

    fun getGlobalPrefs(): GlobalPrefs {
        return globalPrefs
    }

    fun getPhoenixGlobal(): PhoenixGlobal {
        return phoenixGlobal
    }
}
