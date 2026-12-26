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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.calls.CallState

/**
 * Keeps a call alive while the app is in the background: a foreground service of type
 * `phoneCall|microphone`, with an ongoing call notification and Hang up. docs/p2p-voice-calls.md,
 * D5. It stops itself when the call ends.
 */
class CallService : Service() {
    private val logger = Logger.withTag("CallService")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = GizaRuntime.current() ?: run { stopSelf(); return START_NOT_STICKY }
        val state = runtime.calls.state.value as? CallState.Active ?: run { stopSelf(); return START_NOT_STICKY }
        val words = runBlocking { runtime.presentation.callStrings() }
        val name = runBlocking { runtime.callerName(state.peer) }
        AndroidCallRinger.ensureChannel(this, words)

        val caller = Person.Builder().setName(name).build()
        val hangUp = CallActionReceiver.pendingIntent(this, CallActionReceiver.ACTION_HANG_UP)
        val open = PendingIntent.getActivity(
            this, 0, runtime.gizaGlobal.platformContext.launchIntent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, AndroidCallRinger.CHANNEL)
            .setSmallIcon(runtime.gizaGlobal.platformContext.notificationIcon)
            .setContentTitle(name)
            .setContentText(words.ongoing)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(open)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, hangUp))
            .addPerson(caller)
            .build()
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundTypes())
        } catch (e: Exception) {
            // Android refuses a microphone service started from the background without a user
            // action; the call goes on while the app is in front.
            logger.w(throwable = e) { "the call could not hold a foreground service" }
            stopSelf()
            return START_NOT_STICKY
        }
        scope.launch {
            runtime.calls.state.first { it !is CallState.Active }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun foregroundTypes(): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        else -> 0
    }

    companion object {
        private const val NOTIFICATION_ID = 42

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, CallService::class.java)) }
                .onFailure { Logger.withTag("CallService").w(throwable = it) { "could not start" } }
        }
    }
}
