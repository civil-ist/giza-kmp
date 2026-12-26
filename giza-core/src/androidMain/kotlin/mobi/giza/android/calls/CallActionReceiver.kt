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
 * Decline and Hang up, from a call's notifications. docs/p2p-voice-calls.md, D5. Each carries the
 * id of the call it was posted for, so a tap that lands late cannot end the next call.
 */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runtime = GizaRuntime.current() ?: return
        val callId = intent.getStringExtra(EXTRA_CALL_ID)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val current = runtime.calls.state.value as? CallState.Active
                if (current != null && (callId == null || current.callId == callId)) {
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
        private const val EXTRA_CALL_ID = "mobi.giza.calls.CALL_ID"

        fun pendingIntent(context: Context, action: String, callId: String?): PendingIntent = PendingIntent.getBroadcast(
            context,
            action.hashCode(),
            Intent(context, CallActionReceiver::class.java).setAction(action).putExtra(EXTRA_CALL_ID, callId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
