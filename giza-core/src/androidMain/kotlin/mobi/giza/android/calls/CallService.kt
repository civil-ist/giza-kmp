package mobi.giza.android.calls

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.calls.CallState
import mobi.giza.compose.calls.CallStrings

/**
 * Keeps a call alive while the app is in the background: a foreground service of type
 * `phoneCall|microphone`, with an ongoing call notification and Hang up. docs/p2p-voice-calls.md,
 * D5. It stops itself when the call ends.
 *
 * Android requires `startForeground` of a service started with `startForegroundService`, even one
 * that finds nothing to do: a call can end between the request and the start. So the notification
 * is built from what [start] was handed -- nothing on the main thread waits on the database -- the
 * service goes to the foreground first, and only then looks at whether there is still a call.
 */
class CallService : Service() {
    private val logger = Logger.withTag("CallService")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val words = lastWords
        val runtime = GizaRuntime.current()
        val active = runtime?.calls?.state?.value as? CallState.Active
        // The call under way, not the one the start was for: a start for a call that has since
        // given way to another must not put the old call's name and Hang up over the new one.
        val callId = active?.callId ?: intent?.getStringExtra(EXTRA_CALL_ID)
        val name = intent?.getStringExtra(EXTRA_NAME)?.takeIf { intent.getStringExtra(EXTRA_CALL_ID) == callId }
            ?: lastName?.takeIf { it.first == callId }?.second
            ?: applicationInfo.loadLabel(packageManager).toString()
        if (words != null) AndroidCallRinger.ensureChannel(this, words) else ensureFallbackChannel()
        if (!goForeground(name, words, callId)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (runtime == null || active == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        watcher?.cancel()
        watcher = scope.launch {
            runtime.calls.state.first { it !is CallState.Active }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun goForeground(name: String, words: CallStrings?, callId: String?): Boolean {
        val caller = Person.Builder().setName(name).build()
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val builder = NotificationCompat.Builder(this, AndroidCallRinger.CHANNEL)
            .setSmallIcon(GizaRuntime.current()?.gizaGlobal?.platformContext?.notificationIcon ?: applicationInfo.icon)
            .setContentTitle(name)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .addPerson(caller)
        // No call to hang up: the service is only going to the foreground, as it must, to stop.
        callId?.let {
            builder.setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, CallActionReceiver.pendingIntent(this, CallActionReceiver.ACTION_HANG_UP, it)))
        }
        words?.let { builder.setContentText(it.ongoing) }
        launch?.let {
            builder.setContentIntent(PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        val notification = builder.build()
        for (types in foregroundTypes()) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
                return true
            } catch (e: Exception) {
                // Android refuses a microphone service started from the background without a user
                // action; a phone-call service alone still keeps the call, and the app in front
                // keeps the microphone.
                logger.w(throwable = e) { "the call could not hold a foreground service of type $types" }
            }
        }
        return false
    }

    private fun ensureFallbackChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(android.app.NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(AndroidCallRinger.CHANNEL) != null) return
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                AndroidCallRinger.CHANNEL,
                applicationInfo.loadLabel(packageManager),
                android.app.NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setSound(null, null)
                enableVibration(false)
            },
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** The types to try, most first: with the microphone, then the call alone. */
    private fun foregroundTypes(): List<Int> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> listOf(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL,
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        else -> listOf(0)
    }

    companion object {
        private const val NOTIFICATION_ID = 42
        private const val EXTRA_NAME = "mobi.giza.calls.NAME"
        private const val EXTRA_CALL_ID = "mobi.giza.calls.CALL_ID"

        @Volatile private var lastWords: CallStrings? = null

        /** A call id and the other person's name, as the user knows them. */
        @Volatile private var lastName: Pair<String, String>? = null

        /** Keeps the words for the next notification, so the service never has to look them up. */
        internal fun remember(words: CallStrings) {
            lastWords = words
        }

        /** Keeps [name] for [callId], for a start that has no time to look it up. */
        internal fun remember(callId: String, name: String) {
            lastName = callId to name
        }

        /**
         * Starts the service for the call [callId]. [name] is the other person as the user knows
         * them; null uses the one remembered for this call, or the app's name.
         */
        fun start(context: Context, callId: String, name: String? = null) {
            if (name != null) remember(callId, name)
            val intent = Intent(context, CallService::class.java).putExtra(EXTRA_CALL_ID, callId)
            name?.let { intent.putExtra(EXTRA_NAME, it) }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Logger.withTag("CallService").w(throwable = it) { "could not start" } }
        }
    }
}
