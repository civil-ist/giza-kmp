package mobi.giza.compose.calls

import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import mobi.giza.compose.PlatformContext

actual fun platformCallRinger(context: PlatformContext): CallRinger = DesktopCallRinger

/**
 * Rings on desktop: the system's alert sound, every two seconds, while a call rings. The window's
 * own incoming-call screen is what answers it (docs/p2p-voice-calls.md, D5).
 */
object DesktopCallRinger : CallRinger {
    override suspend fun follow(calls: Calls, titleOf: suspend (CallState.Active) -> CallTitle, strings: suspend () -> CallStrings) {
        if (GraphicsEnvironment.isHeadless()) return
        calls.state.collectLatest { state ->
            // A call shown quietly is the window's alone (docs/p2p-group-calls.md, G6).
            while (state is CallState.Incoming && !state.quiet) {
                runCatching { Toolkit.getDefaultToolkit().beep() }
                delay(2.seconds)
            }
        }
    }
}
