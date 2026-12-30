package mobi.giza.android.calls

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import mobi.giza.compose.PlatformContext
import mobi.giza.compose.calls.CallRinger
import mobi.giza.compose.calls.CallState
import mobi.giza.compose.calls.CallStrings
import mobi.giza.compose.calls.CallTitle
import mobi.giza.compose.calls.Calls

/**
 * Rings on Android. docs/p2p-voice-calls.md, D5 and Phase 4.
 *
 * While a call rings: a call-style notification with Answer and Decline, a full-screen intent that
 * opens the app over the lock screen where the platform allows it (Play grants it to calling apps;
 * otherwise it shows as a heads-up notification, which still rings), and the device's ringtone,
 * looping, with vibration. Once a call is under way, [CallService] keeps it alive.
 *
 * Answer opens [CallAnswerActivity] rather than a receiver: an activity in front is what lets a
 * foreground service of type `microphone` start when the call arrived with the app closed.
 */
class AndroidCallRinger(private val platformContext: PlatformContext) : CallRinger {
    private val logger = Logger.withTag("AndroidCallRinger")
    private val context: Context get() = platformContext.applicationContext
    private var ringtone: Ringtone? = null

    override suspend fun follow(calls: Calls, titleOf: suspend (CallState.Active) -> CallTitle, strings: suspend () -> CallStrings) = coroutineScope {
        // Telecom's view of the same call: routing, hold, a car or watch answering.
        launch { TelecomCallBridge.follow(context, calls, titleOf) }
        try {
            calls.state.collect { state ->
                // A ringer that fails -- no vibrator, a refused notification -- must not stop calls.
                try {
                    onState(state, titleOf, strings)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.w(throwable = e) { "could not show the call" }
                }
            }
        } finally {
            stopRinging()
            cancelIncoming()
        }
    }

    /** The ringing call last posted, so a group call's changing participants do not re-post it. */
    private var posted: Pair<String, CallTitle>? = null

    private suspend fun onState(state: CallState, titleOf: suspend (CallState.Active) -> CallTitle, strings: suspend () -> CallStrings) {
        when (state) {
            is CallState.Incoming -> {
                val words = strings()
                val title = titleOf(state)
                CallService.remember(words)
                CallService.remember(state.callId, title.title)
                if (posted != state.callId to title) {
                    ensureChannel(context, words)
                    post(state, title, words)
                    posted = state.callId to title
                }
                // A group call shown quietly -- a muted room, or group calls set not to ring -- is
                // a notification with no ringtone (docs/p2p-group-calls.md, G6).
                if (state.quiet) stopRinging() else startRinging()
            }
            is CallState.Offering, is CallState.Connecting, is CallState.Connected -> {
                stopRinging()
                cancelIncoming()
                CallService.remember(strings())
                CallService.start(context, state.callId, titleOf(state).title)
            }
            else -> {
                posted = null
                stopRinging()
                cancelIncoming()
            }
        }
    }

    private fun post(state: CallState.Incoming, title: CallTitle, words: CallStrings) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            logger.i { "notifications not allowed: the call rings only in the app" }
            return
        }
        val caller = Person.Builder().setName(title.title).setImportant(true).build()
        val answer = PendingIntent.getActivity(
            context, REQUEST_ANSWER,
            CallIntents.bind(Intent(context, CallAnswerActivity::class.java), state.callId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val decline = CallActionReceiver.pendingIntent(context, CallActionReceiver.ACTION_DECLINE, state.callId)
        val open = PendingIntent.getActivity(
            context, REQUEST_OPEN, platformContext.launchIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = title.caller?.let { words.incomingGroupFrom(it) } ?: words.incoming
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(platformContext.notificationIcon)
            .setContentTitle(title.title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(if (state.quiet) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setContentIntent(open)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
            .addPerson(caller)
        // A quiet call takes no screen and does not insist (G6).
        if (!state.quiet) builder.setFullScreenIntent(open, true)
        val notification = builder.build().apply { if (!state.quiet) flags = flags or Notification.FLAG_INSISTENT }
        manager.notify(INCOMING_ID, notification)
    }

    private fun cancelIncoming() {
        context.getSystemService(NotificationManager::class.java)?.cancel(INCOMING_ID)
    }

    private fun startRinging() {
        if (ringtone?.isPlaying == true) return
        ringtone = runCatching {
            RingtoneManager.getRingtone(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
                play()
            }
        }.onFailure { logger.w(throwable = it) { "no ringtone" } }.getOrNull()
        vibrator()?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0))
    }

    private fun stopRinging() {
        runCatching { ringtone?.stop() }
        ringtone = null
        vibrator()?.cancel()
    }

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator? = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    companion object {
        internal const val CHANNEL = "calls"
        internal const val INCOMING_ID = 41
        private const val REQUEST_ANSWER = 4101
        private const val REQUEST_OPEN = 4102

        /** The calls channel: high importance, and silent, since the ringer plays the ringtone itself. */
        internal fun ensureChannel(context: Context, words: CallStrings) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL, words.channelName, NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
    }
}
