package mobi.giza.compose.ui.composable

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Clears a copied secret from the clipboard after a while, if it is still there.
 *
 * The wait runs in a scope of its own rather than the screen's: a screen's scope is cancelled
 * the moment it is left, which is usually right after the copy, and the secret would then sit
 * on the clipboard for good. A process that is killed first still leaves it there; that is the
 * platform's to clear.
 */
object ClipboardExpiry {
    internal val DEFAULT_AFTER: Duration = 60.seconds
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal val defaultScope: CoroutineScope
        get() = processScope

    fun clearLater(
        clipboard: ClipboardManager,
        text: String,
        after: Duration = DEFAULT_AFTER,
        scope: CoroutineScope = processScope,
    ) {
        scope.launch {
            delay(after)
            if (clipboard.getText()?.text == text) clipboard.setText(AnnotatedString(""))
        }
    }
}
