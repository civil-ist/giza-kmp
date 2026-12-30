package mobi.giza.android

import android.app.Application
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.launch
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.utils.PlatformContext
import fr.acinq.phoenix.utils.preferences.GlobalPrefs
import mobi.giza.android.background.BackgroundSyncWorker
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.GizaGlobal
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.identity.AndroidGlobalPrefs
import mobi.giza.compose.identity.remote.Nip55AndroidBridge
import mobi.giza.compose.network.startPlatformNat64PrefixMonitoring

class GizaApplication: Application() {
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

        // Outside a debug build, warnings and errors only. Every debug line otherwise builds its
        // string and goes to logcat on whatever thread wrote it, the main one included
        // (docs/android-performance.md, Phase 1.1).
        if (!BuildConfig.DEBUG) Logger.setMinSeverity(Severity.Warn)

        // Nobody is looking until an activity says so. A process started for the background sync
        // has no activity at all, and the pass declines to run while the app is "visible".
        AppLifecycle.enteredBackground()
        Nip55AndroidBridge.init(applicationContext)
        val gizaPlatformContext = mobi.giza.compose.PlatformContext(
            applicationContext = applicationContext,
            notificationIcon = R.drawable.ic_launcher_monochrome,
        )
        startPlatformNat64PrefixMonitoring(gizaPlatformContext)

        phoenixGlobal = PhoenixGlobal(PlatformContext(applicationContext))

        runtime = GizaRuntime.getOrCreate {
            GizaRuntime(
                gizaGlobal = GizaGlobal(
                    platformContext = gizaPlatformContext
                ),
                phoenixGlobal = phoenixGlobal,
                host = mobi.giza.app.GizaAppHost,
                presentation = mobi.giza.compose.ui.platform.ComposePresentationServices,
            )
        }

        // Every launch, so a schedule lost to a cleared app or a reinstall comes back. KEEP leaves
        // one already there alone. docs/notifications-and-background-sync.md, Phase 10. Off the
        // main thread: the first `WorkManager.getInstance` builds WorkManager and its database,
        // which is time the first frame waited for (docs/android-performance.md, Phase 4).
        runtime.ioScope.launch { BackgroundSyncWorker.schedule(this@GizaApplication) }
    }

    fun getGlobalPrefs(): GlobalPrefs = AndroidGlobalPrefs.of(this)

    fun getPhoenixGlobal(): PhoenixGlobal {
        return phoenixGlobal
    }
}
