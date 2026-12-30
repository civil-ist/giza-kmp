package mobi.giza.android.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.LegacyPreferenceCarryOver
import mobi.giza.compose.identity.DefaultIdentity
import mobi.giza.compose.identity.Identity

/**
 * Stay connected: the live subscriptions, held open while the app is closed, for as long as the
 * user leaves this on. docs/notifications-and-background-sync.md, D10 and Phase 10.
 *
 * It starts nothing of its own. It keeps `AppLifecycle.holdConnections` true, and if no screen has
 * set an identity it activates the default profile in the runtime, as the background pass does --
 * after which the app's own engines are what run.
 */
class StayConnectedService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var activatedHere: Identity? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) foregroundTypes() else 0,
        )
        AppLifecycle.keepConnected(AppLifecycle.KEEP_STAY_CONNECTED)

        val runtime = GizaRuntime.current() ?: run { stopSelf(); return START_NOT_STICKY }
        scope.launch {
            runtime.synchronization
            runtime.notary
            runtime.notifications
            runtime.disappearing
            runtime.files
            runtime.calling
            runtime.mesh
            if (runtime.activeIdentity.value == null) {
                DefaultIdentity.load(runtime.phoenixGlobal)?.let { identity ->
                    if (runtime.compareAndTransitionActiveIdentity(null, identity)) {
                        activatedHere = identity
                    }
                }
            }
        }
        return START_STICKY
    }

    /**
     * Special use always; connected device too once a Bluetooth permission is granted, so the mesh
     * keeps running with the app in the background (docs/bluetooth-mesh.md, D11). Asking for
     * connectedDevice without one makes startForeground throw (Phase 0, check 7).
     */
    private fun foregroundTypes(): Int {
        val bluetooth = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            listOf(android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_ADVERTISE)
                .any { checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
            (if (bluetooth) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
    }

    override fun onDestroy() {
        AppLifecycle.release(AppLifecycle.KEEP_STAY_CONNECTED)
        val runtime = GizaRuntime.current()
        if (runtime != null) activatedHere?.let { identity ->
            if (!AppLifecycle.isVisible.value) runtime.compareAndTransitionActiveIdentity(identity, null)
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(): android.app.Notification {
        // Read once, here, before startForeground's deadline; a resource read is not slow.
        val runtime = GizaRuntime.current()
        val (channelName, text) = runBlocking {
            runtime?.presentation?.stayConnectedStrings() ?: ("" to "")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, channelName, NotificationManager.IMPORTANCE_MIN)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, runtime?.gizaGlobal?.platformContext?.launchIntent() ?: Intent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(runtime?.gizaGlobal?.platformContext?.notificationIcon ?: applicationInfo.icon)
            .setContentTitle(applicationInfo.loadLabel(packageManager).toString())
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "connection"
        private const val NOTIFICATION_ID = 2
        private const val PREFERENCES = "giza_background"
        private const val KEY_STAY_CONNECTED = "stay_connected"

        /**
         * Whether the user turned it on. A device's choice, not a profile's.
         *
         * A host whose earlier release kept the choice in a file of another name lists it in
         * `HostLegacyNames.androidBackgroundPreferences`, and the choice is carried over once
         * rather than silently reset to off.
         */
        fun isOn(context: Context): Boolean = LegacyPreferenceCarryOver.read(
            files = SharedPreferenceFiles(context),
            file = PREFERENCES,
            legacyFiles = GizaRuntime.current()?.host?.legacyNames?.androidBackgroundPreferences.orEmpty(),
            key = KEY_STAY_CONNECTED,
            default = false,
        )

        fun set(context: Context, on: Boolean) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_STAY_CONNECTED, on).apply()
            if (on) start(context) else stop(context)
        }

        /** From the foreground only: Android refuses a foreground service started from the background. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, StayConnectedService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StayConnectedService::class.java))
        }
    }

    private class SharedPreferenceFiles(private val context: Context) : LegacyPreferenceCarryOver.BooleanFiles {
        override fun get(file: String, key: String): Boolean? {
            val prefs = context.getSharedPreferences(file, Context.MODE_PRIVATE)
            return if (prefs.contains(key)) prefs.getBoolean(key, false) else null
        }

        override fun put(file: String, key: String, value: Boolean) {
            // commit, not apply: the carried-over value is on disk before anything reads the file again.
            context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().putBoolean(key, value).commit()
        }
    }
}
