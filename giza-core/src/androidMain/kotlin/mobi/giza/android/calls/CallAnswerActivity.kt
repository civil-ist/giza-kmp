package mobi.giza.android.calls

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.calls.CallState

/**
 * Answer, from the ringing notification: an activity with no window of its own, because only an
 * app in front may start the microphone's foreground service when the call came in with the app
 * closed. It starts [CallService] while it is in front, answers off the main thread -- if the
 * microphone is already allowed; otherwise the app's own screen asks -- opens the app, and goes.
 * docs/p2p-voice-calls.md, D5.
 */
class CallAnswerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val runtime = GizaRuntime.current()
        val ringing = runtime?.calls?.state?.value as? CallState.Incoming
        val callId = intent.getStringExtra(EXTRA_CALL_ID)
        val micAllowed = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (runtime != null && ringing != null && ringing.callId == callId && micAllowed) {
            CallService.start(this, ringing.callId)
            // The runtime's scope, not this activity's: it finishes at once, and the answer must not go with it.
            runtime.ioScope.launch { runtime.calls.accept() }
        }
        runtime?.gizaGlobal?.platformContext?.launchIntent()?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        finish()
    }

    companion object {
        const val EXTRA_CALL_ID = "mobi.giza.calls.CALL_ID"
    }
}
