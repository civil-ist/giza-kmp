package mobi.giza.android.calls

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.calls.CallState

/**
 * Decline and Hang up, from a call's notifications. docs/p2p-voice-calls.md, D5. Each is bound to the
 * call it was posted for ([CallIntents]); one with no call, or another call's, does nothing.
 */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runtime = GizaRuntime.current() ?: return
        val callId = CallIntents.callIdOf(intent) ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val current = runtime.calls.state.value as? CallState.Active
                if (current?.callId == callId) {
                    when (intent.action) {
                        ACTION_DECLINE -> runtime.calls.reject()
                        ACTION_HANG_UP -> runtime.calls.hangup()
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_DECLINE = "mobi.giza.calls.DECLINE"
        const val ACTION_HANG_UP = "mobi.giza.calls.HANG_UP"

        fun pendingIntent(context: Context, action: String, callId: String): PendingIntent = PendingIntent.getBroadcast(
            context,
            action.hashCode(),
            CallIntents.bind(Intent(context, CallActionReceiver::class.java).setAction(action), callId),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
